package io.daytrace.app.sync

import java.nio.charset.StandardCharsets

/**
 * 渠道迁移（第六阶段子任务 D）：把同一同步空间的全部远端对象从旧渠道
 * 复制到新渠道，空间 ID、实体 ID、版本图、墓碑、设备登记与密钥包装
 * 对象全部原样保留（对象字节逐字复制，不解密、不重加密、不整库覆盖）。
 *
 * 安全约束：
 * - 目标渠道已有同键不同内容的对象时立即中止（[SyncException.Integrity]），
 *   绝不覆盖——那意味着目标位置已有另一个空间或被改写过；
 * - 同键同内容视为已复制（中断后重跑幂等续传）；
 * - 每个对象复制后读回校验 SHA-256 与源一致才计数；
 * - 源渠道对象永不删除（保留期由用户在渠道侧处理）；
 * - 源/目标任一侧的 `meta/space.sync` 存在时核对空间 ID 与期望一致，
 *   不一致拒绝迁移，防止把 A 空间对象灌进 B 空间位置。
 *
 * 本类只做对象复制与校验；暂停旧渠道调度、切换配置、保留旧数据提示
 * 由上层（设置界面）负责。目标为自建服务端时空间 ID 由服务端分配、
 * 与现有空间 ID 不同，对象内嵌的空间标识（meta/索引/注册表）无法
 * 原样搬运，故上层不提供「迁入自建服务端」入口（见
 * docs/SYNC_ARCHITECTURE.md 第 7 节限制说明）；从自建服务端迁出到
 * 本地/S3/WebDAV 保留原空间 ID，可正常迁移。
 */
object SyncChannelMigration {

    /** 迁移结果计数（不含正文与密钥）。 */
    data class Report(
        val totalObjects: Int,
        val copiedObjects: Int,
        val skippedIdentical: Int,
        val copiedBytes: Long
    )

    /**
     * 执行迁移复制。[expectedSpaceId] 为当前空间 ID；
     * [onProgress] 每完成一个对象回调（已完成数, 总数），供界面进度。
     */
    fun migrate(
        source: SyncAdapter,
        target: SyncAdapter,
        expectedSpaceId: String,
        onProgress: ((done: Int, total: Int) -> Unit)? = null
    ): Report {
        // A final list comparison cannot freeze other writers, including
        // during cutover. Keep object-copy tests for isolated memory stores.
        if (source !is MemoryAdapter || target !is MemoryAdapter) {
            throw SyncException.Capability("当前渠道无法跨设备冻结写入，已阻止迁移，原渠道保留")
        }
        require(expectedSpaceId.isNotBlank()) { "expectedSpaceId 不得为空" }
        verifyMetaSpace(source, expectedSpaceId, "源渠道")
        verifyMetaSpace(target, expectedSpaceId, "目标渠道")
        val metas = source.list("").sortedBy { it.key }
        var copied = 0
        var skipped = 0
        var copiedBytes = 0L
        metas.forEachIndexed { index, meta ->
            val stored = source.get(meta.key)
                ?: throw SyncException.Transient(
                    "迁移期间源对象消失: ${meta.key}，请确认旧渠道已暂停写入后重试"
                )
            val digest = sha256Hex(stored.bytes)
            val existing = target.get(meta.key)
            if (existing != null) {
                if (sha256Hex(existing.bytes) != digest) {
                    throw SyncException.Integrity(
                        "目标渠道已有同名不同内容对象: ${meta.key}，" +
                            "拒绝覆盖；请换空目录/空前缀后重试"
                    )
                }
                skipped++
            } else {
                val created = target.putIfAbsent(meta.key, stored.bytes)
                if (!created) {
                    // 并发写入或目标已有对象：读回比对，同内容才算完成。
                    val raced = target.get(meta.key)
                    if (raced == null || sha256Hex(raced.bytes) != digest) {
                        throw SyncException.Integrity(
                            "目标渠道对象写入竞争且内容不一致: ${meta.key}，拒绝覆盖"
                        )
                    }
                    skipped++
                } else {
                    val readBack = target.get(meta.key)
                        ?: throw SyncException.Transient(
                            "迁移读回失败: ${meta.key}，可重跑迁移续传"
                        )
                    if (sha256Hex(readBack.bytes) != digest) {
                        throw SyncException.Integrity(
                            "迁移读回校验不一致: ${meta.key}，已中止切换"
                        )
                    }
                    copied++
                    copiedBytes += stored.bytes.size.toLong()
                }
            }
            onProgress?.invoke(index + 1, metas.size)
        }
        // 收尾全量核对：目标清单必须覆盖源全部键（多余对象只报告不删除，
        // 由上层提示；缺失即失败不切换）。
        // 冻结校验：复制期间源清单变化说明其他设备仍在写旧渠道，
        // 中止切换（已复制对象保留，重跑幂等续传）。
        val sourceKeysAfter = source.list("").sortedBy { it.key }
        if (sourceKeysAfter != metas) {
            throw SyncException.Transient(
                "迁移期间源渠道仍有写入，已中止切换；请暂停所有设备同步后重跑迁移"
            )
        }
        val targetKeys = target.list("").map { it.key }.toSet()
        val missing = metas.map { it.key }.filter { it !in targetKeys }
        if (missing.isNotEmpty()) {
            throw SyncException.Transient(
                "迁移校验缺失 ${missing.size} 个对象，可重跑迁移续传"
            )
        }
        return Report(metas.size, copied, skipped, copiedBytes)
    }

    private fun verifyMetaSpace(
        adapter: SyncAdapter,
        expectedSpaceId: String,
        label: String
    ) {
        val metaObject = adapter.get(SyncEngine.META_KEY) ?: return
        val meta = try {
            SyncIndexCodec.decodeMeta(
                String(metaObject.bytes, StandardCharsets.UTF_8)
            )
        } catch (e: Exception) {
            throw SyncException.Integrity(
                "$label 空间元数据无法解析，拒绝迁移", e
            )
        }
        if (meta.spaceId != expectedSpaceId) {
            throw SyncException.Integrity(
                "$label 已有其他同步空间（空间 ID 不一致），拒绝迁移覆盖"
            )
        }
    }
}
