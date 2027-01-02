package io.daytrace.app.sync

import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * 字节变换钩子（兼容保留）：上传前变换、下载后逆变换，第一个参数是
 * 对象键。注意：钩子模式不是端到端加密的正式路径——附件键仍是明文
 * 哈希、空间加密配置记为 none。正式加密必须用 SyncEngine 的 dataKey
 * 参数：附件键改 HMAC 密钥化标识、索引/变更/附件/设备确认整体加密、
 * 空间指纹写入元数据供写前核对。钩子只适用于明文渠道的额外编码。
 */
typealias ByteTransform = (key: String, bytes: ByteArray) -> ByteArray

/**
 * 一轮同步的计数报告。失败不丢队列：失败的变更仍留在 outbox，
 * 下一轮重试重放同一变更对象（同 ID、同内容）。
 *
 * @property pushed 已确认提交进远端索引（含响应丢失后读回确认）的变更数。
 * @property pulled 成功应用到本地的远端变更数（含进入冲突的）。
 * @property conflicts 本轮新产生的冲突数。
 * @property failures 本轮失败操作数（瞬时/永久/完整性合计，明细见 [errors]）。
 * @property blobsUploaded 本轮实际上传的附件本体数（已存在校验通过跳过的不计）。
 * @property blobsDownloaded 本轮实际下载的附件本体数。
 * @property duplicatesSkipped 因已见/已应用而跳过的重复变更数。
 * @property staleSkipped 因被本地版本支配而跳过的过时变更数。
 * @property state 本轮结束时的引擎状态。
 * @property errors 失败明细，只含错误类别、ID 与计数，不含正文与密钥。
 */
data class SyncReport(
    val pushed: Int = 0,
    val pulled: Int = 0,
    val conflicts: Int = 0,
    val failures: Int = 0,
    val blobsUploaded: Int = 0,
    val blobsDownloaded: Int = 0,
    val duplicatesSkipped: Int = 0,
    val staleSkipped: Int = 0,
    val state: SyncState = SyncState.IDLE,
    val errors: List<String> = emptyList(),
    val problem: SyncProblem? = null,
    /** 本轮只完成一批，仍有增量/迁移待后台续传（不算失败）。 */
    val backgroundPending: Boolean = false,
    val remaining: Int = 0
) {
    /** 本轮是否无失败完成（存在冲突不算失败，冲突是正常事件）。 */
    val succeeded: Boolean get() = failures == 0
}

/** 同步进度阶段（真实计数，不做假进度）。 */
enum class SyncProgressStage { PREPARING, UPLOADING, DOWNLOADING, CONVERTING, FINISHING }

data class SyncProgress(
    val stage: SyncProgressStage,
    val done: Int = 0,
    val total: Int = 0
)

/**
 * 同步引擎：把本地副本的 outbox 推到适配器、把远端增量变更拉回本地。
 *
 * 提交模型（增量索引，见 SyncIndex.kt）：
 * - 写前预检：任何远端写入之前先读 meta/space.sync 核对空间身份、
 *   协议版本、加密配置，再读 index/head.sync 校验完整性与本地防
 *   回滚锚点；任一不符整轮暂停、不写任何对象。空间不匹配、协议
 *   过新、加密配置不一致、索引损坏/回滚都走这条门禁。
 * - 推送：先传附件、再传不可变变更对象（都只是未提交孤儿），最后
 *   以 putConditional CAS 推进索引；只有索引提交确认后才从 outbox
 *   出队。CAS 竞争失败读回合并重试；响应丢失靠读回索引/对象校验
 *   恢复确认。已存在对象必须读回校验摘要/认证与语义一致才算成功，
 *   同 ID 异内容按完整性失败隔离、保留队列。
 * - 拉取：只跟随索引条目（孤儿对象不可见），按条目序号分页处理；
 *   每条先校验对象摘要与附件摘要/认证，再应用；已见条目仍核对
 *   登记摘要，同 ID 异内容不静默跳过。全部成功后才推进锚点。
 * - 加密模式（[dataKey] 非空）：附件键为 HMAC 密钥化标识（明文哈希
 *   只在加密后的变更元数据与本地出现），变更/附件/索引/设备确认
 *   以对象键为 AAD 做 AES-256-GCM 加密；每次加密随机 nonce，重试
 *   重新加密绝不复用 nonce，对象身份由确定性键 + 本地准备日志
 *   持久化。未加密模式附件键为明文哈希（渠道本就能读内容）。
 * - 墓碑：本地回收保留注册表防复活；远端回收只走显式
 *   [garbageCollectRemote] 且设备确认注册表必须完整可靠，引擎
 *   永不自动 GC 远端。
 *
 * 能力门禁：[requireMultiDeviceSafety] 为 true 且适配器能力不满足多设备
 * 写安全时，推送被拒绝（抛 [SyncException.Capability]，状态置
 * [SyncState.BLOCKED]），不静默降级；只读拉取仍可单独调用 [pull]。
 *
 * 全部公开方法同步阻塞且互斥，调用方负责放到后台线程；
 * 同步进行中重入抛 [IllegalStateException]。
 *
 * @param expectedSpaceId 期望的同步空间 ID；null 表示采用本机已绑定
 *   空间，未绑定时首次同步采用远端空间（新设备首次信任）或在空远端
 *   创建新空间。绑定后持久化，之后空间不匹配一律拒绝写入。
 * @param dataKey 同步空间数据密钥（32 字节）；非空即加密模式，钩子
 *   参数被忽略。引擎内部复制一份，调用方仍须清零自己传入的数组。
 * @param indexPageSize 拉取时索引条目分页大小（游标为条目序号）。
 */
class SyncEngine(
    private val replica: SyncReplica,
    private val transform: ByteTransform = IDENTITY,
    private val inverseTransform: ByteTransform = IDENTITY,
    private val requireMultiDeviceSafety: Boolean = true,
    private val expectedSpaceId: String? = null,
    dataKey: ByteArray? = null,
    private val indexPageSize: Int = 128,
    previousDataKey: ByteArray? = null,
    private val keyEpoch: Long = 1L,
    private val parallelism: Int = 6,
    /**
     * 仅预览照片（0.2.8）：拉取时只下载缩略图预览、原图留在网盘，
     * 点开再按需下载；本地不占原图空间。只在明文模式生效——加密
     * 模式缩略图会泄露画面且键须密钥化，一律回退下载原图。
     * 上传时顺带把本地缩略图传到 thumbs/，供其他设备预览；
     * 旧数据没有缩略图时回退下载原图生成预览，不丢图。
     */
    private val previewOnlyPhotos: Boolean = false,
    /** 单轮最多推送/拉取/迁移多少条；剩余由后台续传，首次全量不阻塞。 */
    private val pushBatchLimit: Int = Int.MAX_VALUE,
    private val pullBatchLimit: Int = Int.MAX_VALUE,
    private val migrationBatchLimit: Int = Int.MAX_VALUE
) {

    private val dataKeyCopy: ByteArray? = dataKey?.copyOf()

    /**
     * 上一世代数据密钥（轮换过渡期）：只用于解密旧密文，新写入
     * 一律用当前密钥。旧对象重加密完成且全部设备切换后应移除。
     */
    private val previousDataKeyCopy: ByteArray? = previousDataKey?.copyOf()

    init {
        require(indexPageSize > 0) { "indexPageSize 必须为正数" }
        require(parallelism in 1..8) { "parallelism 必须在 1..8" }
        require(keyEpoch >= 1) { "keyEpoch 必须为正数" }
        require(pushBatchLimit > 0 && pullBatchLimit > 0 && migrationBatchLimit > 0) {
            "同步批次上限必须为正数"
        }
        require(previousDataKeyCopy == null || dataKeyCopy != null) {
            "previousDataKey 只能与 dataKey 同时提供"
        }
        if (previousDataKeyCopy != null &&
            previousDataKeyCopy.size != SyncCrypto.DATA_KEY_BYTES
        ) {
            throw SyncCrypto.SyncCryptoException(
                "previous data key must be ${SyncCrypto.DATA_KEY_BYTES} bytes"
            )
        }
        require(expectedSpaceId == null || expectedSpaceId.isNotBlank()) {
            "expectedSpaceId 不得为空串"
        }
        if (dataKeyCopy != null && dataKeyCopy.size != SyncCrypto.DATA_KEY_BYTES) {
            throw SyncCrypto.SyncCryptoException(
                "data key must be ${SyncCrypto.DATA_KEY_BYTES} bytes"
            )
        }
    }

    /** 是否加密模式。 */
    val encrypted: Boolean get() = dataKeyCopy != null

    /** 当前状态机状态。 */
    var state: SyncState = SyncState.IDLE
        private set

    /** 状态变化回调（在调用线程同步触发），供上层刷新界面。 */
    var onStateChange: ((SyncState) -> Unit)? = null

    /** 真实进度回调（阶段 + 已完成/总数），在工作线程触发。 */
    @Volatile var onProgress: ((SyncProgress) -> Unit)? = null

    private fun reportProgress(stage: SyncProgressStage, done: Int = 0, total: Int = 0) {
        runCatching { onProgress?.invoke(SyncProgress(stage, done, total)) }
    }

    /** 有界并发执行独立对象传输，结果保持输入顺序。 */
    private fun <T, R> parallelMap(
        items: List<T>,
        limit: Int = parallelism,
        block: (T) -> R
    ): List<R> {
        if (items.size <= 1 || limit <= 1) return items.map(block)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(
            minOf(limit, items.size)
        )
        try {
            val futures = items.map { item ->
                pool.submit<R> { block(item) }
            }
            return futures.map { future ->
                try {
                    future.get()
                } catch (e: java.util.concurrent.ExecutionException) {
                    throw e.cause ?: e
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun setState(next: SyncState) {
        if (state == next) return
        state = next
        onStateChange?.invoke(next)
    }

    private fun checkNotRunning() {
        check(state != SyncState.PUSHING && state != SyncState.PULLING) {
            "同步正在进行中，不可重入"
        }
    }

    /**
     * 完整一轮同步：先推后拉，两阶段各自做写前/读前预检。
     * @throws SyncException.Capability 能力不满足多设备写安全且
     *   [requireMultiDeviceSafety] 为 true 时，在任何传输前抛出。
     */
    @Synchronized
    fun sync(adapter: SyncAdapter): SyncReport {
        checkNotRunning()
        requirePushCapability(adapter)
        val counters = Counters()
        try {
            reportProgress(SyncProgressStage.PREPARING)
            setState(SyncState.PUSHING)
            val reusable = pushPhase(adapter, counters)
            setState(SyncState.PULLING)
            pullPhase(adapter, counters, reusable)
            reportProgress(SyncProgressStage.FINISHING)
            // 设备确认尽力而为：只在本轮确有传输时写，避免无变化
            // 同步多花两次请求；失败只推迟墓碑回收。
            if (counters.failures == 0 && counters.pushed + counters.pulled > 0) {
                counters.lastSpaceId?.let { spaceId ->
                    writeDeviceAck(adapter, spaceId, counters.lastIndexGeneration)
                }
            }
            if (counters.failures == 0) migrateReadableNames(adapter, counters)
        } catch (e: Exception) {
            counters.recordFailure(e as? SyncException ?: SyncException.Permanent("同步中断", e))
        }
        return finish(counters)
    }

    /**
     * 只推送 outbox。
     * @throws SyncException.Capability 能力不满足多设备写安全时抛出，不写任何对象。
     */
    @Synchronized
    fun push(adapter: SyncAdapter): SyncReport {
        checkNotRunning()
        requirePushCapability(adapter)
        val counters = Counters()
        try {
            reportProgress(SyncProgressStage.PREPARING)
            setState(SyncState.PUSHING)
            pushPhase(adapter, counters)
            if (counters.failures == 0 && counters.pushed > 0) {
                counters.lastSpaceId?.let { spaceId ->
                    writeDeviceAck(adapter, spaceId, counters.lastIndexGeneration)
                }
            }
            if (counters.failures == 0) migrateReadableNames(adapter, counters)
        } catch (e: Exception) {
            counters.recordFailure(e as? SyncException ?: SyncException.Permanent("推送中断", e))
        }
        return finish(counters)
    }

    /** 只拉取远端增量。只读操作不受多设备写能力门禁限制，也不写设备确认。 */
    @Synchronized
    fun pull(adapter: SyncAdapter): SyncReport {
        checkNotRunning()
        val counters = Counters()
        try {
            reportProgress(SyncProgressStage.PREPARING)
            setState(SyncState.PULLING)
            pullPhase(adapter, counters)
        } catch (e: Exception) {
            counters.recordFailure(e as? SyncException ?: SyncException.Permanent("拉取中断", e))
        }
        return finish(counters)
    }

    private fun requirePushCapability(adapter: SyncAdapter) {
        if (requireMultiDeviceSafety && !adapter.capabilities.supportsMultiDeviceWrite()) {
            setState(SyncState.BLOCKED)
            adapter.capabilities.requireMultiDeviceWrite()
        }
    }

    private fun finish(counters: Counters): SyncReport {
        val finalState = when {
            counters.failures > 0 -> SyncState.FAILED
            replica.hasConflicts() -> SyncState.CONFLICTED
            else -> SyncState.IDLE
        }
        setState(finalState)
        return counters.toReport(finalState)
    }

    // ---- 预检：空间 / 协议 / 加密配置 / 索引 / 回滚 ----

    private class Preflight(
        val meta: SpaceMeta,
        val index: SyncIndex?,
        val indexHeadDigest: String?,
        /** 远端为空且未创建空间（只读拉取时）。 */
        val emptyRemote: Boolean = false,
        /** 检查点内历史条目（已校验摘要），与索引头条目合并使用。 */
        val checkpointEntries: List<IndexEntry> = emptyList()
    ) {
        /** 检查点 + 索引头合并条目（按 seq 排序，完整历史视图）。 */
        val allEntries: List<IndexEntry> = (checkpointEntries + (index?.entries ?: emptyList()))
                .sortedBy { it.seq }

        private val byId = allEntries.associateBy { it.changeId }
        fun entry(changeId: String): IndexEntry? = byId[changeId]
    }

    /**
     * 读空间元数据与索引并完成全部写前检查。抛 [SyncException] 表示
     * 本轮不得写任何对象（[forWrite] 时空远端创建元数据是唯一例外，
     * 且只在确认远端确为空之后）。
     */
    private fun preflight(
        adapter: SyncAdapter,
        forWrite: Boolean,
        tolerateCheckpointDigestMismatch: Boolean = false
    ): Preflight {
        val metaObject = adapter.get(META_KEY)
        if (metaObject == null) {
            if (replica.indexAnchor() != null) {
                throw SyncException.Integrity("已同步空间的元数据缺失，拒绝重新初始化")
            }
            // 无元数据但已有同步对象：来源不明的远端，拒绝接管/覆盖。
            val hasObjects = listOf(CHANGE_PREFIX, INDEX_PREFIX, BLOB_PREFIX, DEVICE_PREFIX)
                .any { adapter.list(it).isNotEmpty() }
            if (hasObjects) {
                throw SyncException.Integrity(
                    "远端缺少空间元数据但存在同步对象，拒绝写入以免接管未知空间"
                )
            }
            if (!forWrite) {
                return Preflight(
                    meta = SpaceMeta(
                        spaceId = expectedSpaceId ?: replica.boundSpaceId() ?: "unbound",
                        protocolVersion = SyncChange.CURRENT_PROTOCOL_VERSION,
                        encryptionConfig = ENCRYPTION_NONE,
                        createdWallTimeEpochMilli = 0L
                    ),
                    index = null,
                    indexHeadDigest = null,
                    emptyRemote = true
                )
            }
            val spaceId = expectedSpaceId ?: replica.boundSpaceId()
                ?: UUID.randomUUID().toString()
            val meta = SpaceMeta(
                spaceId = spaceId,
                protocolVersion = SyncChange.CURRENT_PROTOCOL_VERSION,
                encryptionConfig = encryptionConfigId(spaceId),
                createdWallTimeEpochMilli = System.currentTimeMillis()
            )
            val bytes = SyncIndexCodec.encodeMeta(meta).toByteArray(StandardCharsets.UTF_8)
            checkObjectSize(adapter, bytes.size)
            val created = try {
                adapter.putIfAbsent(META_KEY, bytes)
            } catch (e: SyncException) {
                // 响应丢失：元数据可能已落远端，读回走完整核对恢复。
                if (adapter.get(META_KEY) == null) throw e
                return preflight(adapter, forWrite)
            }
            if (!created) {
                // 并发创建：读回对方元数据走完整核对，不覆盖。
                return preflight(adapter, forWrite)
            }
            replica.bindSpace(spaceId)
            return Preflight(meta, index = null, indexHeadDigest = null)
        }

        val meta = SyncIndexCodec.decodeMeta(
            String(metaObject.bytes, StandardCharsets.UTF_8)
        )
        if (meta.protocolVersion > SyncChange.CURRENT_PROTOCOL_VERSION) {
            throw SyncException.Permanent(
                "同步空间协议版本 ${meta.protocolVersion} 高于本机支持的 " +
                    "${SyncChange.CURRENT_PROTOCOL_VERSION}，暂停同步并提示升级"
            )
        }
        if (expectedSpaceId != null && meta.spaceId != expectedSpaceId) {
            throw SyncException.Permanent("远端同步空间与期望不一致，拒绝写入")
        }
        val bound = replica.boundSpaceId()
        if (bound != null && bound != meta.spaceId) {
            throw SyncException.Permanent("远端同步空间与本机绑定不一致，拒绝写入")
        }
        val currentConfig = encryptionConfigId(meta.spaceId)
        if (meta.encryptionConfig != currentConfig) {
            // 轮换过渡：元数据指纹仍是上一世代而本机已持新密钥时
            // 放行，推送路径顺带修复元数据；反之（本机还是旧密钥、
            // 远端已轮换）拒绝，须凭设备私钥取新密钥后重试。
            val previousConfig = previousDataKeyCopy?.let {
                "aes256gcm-v1:" + SyncCrypto.spaceFingerprint(it, meta.spaceId)
            }
            if (previousConfig == null || meta.encryptionConfig != previousConfig) {
                throw SyncException.Permanent(
                    "远端加密配置与本机不一致（密钥不匹配、已被轮换或加密模式不同），拒绝同步"
                )
            }
            if (forWrite) {
                val repaired = meta.copy(encryptionConfig = currentConfig)
                val bytes = SyncIndexCodec.encodeMeta(repaired)
                    .toByteArray(StandardCharsets.UTF_8)
                checkObjectSize(adapter, bytes.size)
                adapter.putConditional(
                    META_KEY, bytes, sha256Hex(metaObject.bytes)
                ) ?: throw SyncException.Transient(
                    "空间元数据指纹修复竞争，请重试"
                )
            }
        }
        // 全部核对通过后才绑定空间（新设备首次信任在此建立锚点前完成）。
        replica.bindSpace(meta.spaceId)
        // 设备撤销检查：注册表显示本机已撤销即拒绝同步（诚实
        // 客户端停机；安全边界见 SyncKeyLifecycle 文件头）。
        val ownKey = dataKeyCopy
        if (ownKey != null) {
            SyncKeyLifecycle.requireDeviceActive(
                adapter, meta.spaceId, replica.deviceId, ownKey, previousDataKeyCopy
            )
        }

        val indexObject = adapter.get(INDEX_KEY)
            ?: run {
                if (replica.indexAnchor() != null || !recoverableGenesis(adapter)) {
                    throw SyncException.Integrity(
                        "远端存在变更对象但索引缺失，拒绝跟随未知状态"
                    )
                }
                return Preflight(meta, index = null, indexHeadDigest = null)
            }
        val index = decodeIndexObject(indexObject.bytes)
        val checkpointEntries = verifyIndexAgainstMetaAndAnchor(
            adapter, index, meta, sha256Hex(indexObject.bytes),
            tolerateCheckpointDigestMismatch
        )
        return Preflight(
            meta, index, sha256Hex(indexObject.bytes),
            checkpointEntries = checkpointEntries
        )
    }

    // 首次写入可能在上传不可变对象之后、提交索引之前被中断。
    // 只允许恢复本机待提交的原件。陌生对象、版本冲突、缺页一律停下。
    private fun recoverableGenesis(adapter: SyncAdapter): Boolean {
        val objects = adapter.list(CHANGE_PREFIX)
        if (objects.isEmpty()) return true
        val pending = replica.pendingChanges().associateBy { newChangeKey(it.changeId) }
        val journal = replica.pendingCommit()
        if (journal != null && journal.baseGeneration != 0L) return false
        if (objects.any { it.key !in pending }) return false
        for (obj in objects) {
            val stored = adapter.get(obj.key) ?: return false
            verifyChangeObject(obj.key, stored.bytes, pending.getValue(obj.key))
        }
        return true
    }

    /**
     * 索引与空间元数据、本地防回滚锚点的一致性校验。
     * @return 已校验的检查点历史条目（无检查点时为空）。
     */
    private fun verifyIndexAgainstMetaAndAnchor(
        adapter: SyncAdapter,
        index: SyncIndex,
        meta: SpaceMeta,
        headDigest: String,
        tolerateCheckpointDigestMismatch: Boolean = false
    ): List<IndexEntry> {
        if (index.spaceId != meta.spaceId) {
            throw SyncException.Integrity("索引空间与空间元数据不一致，已隔离")
        }
        if (index.protocolVersion > SyncChange.CURRENT_PROTOCOL_VERSION) {
            throw SyncException.Permanent(
                "索引协议版本 ${index.protocolVersion} 高于本机支持，暂停同步并提示升级"
            )
        }
        val checkpointEntries = fetchCheckpointEntries(
            adapter, index, meta, tolerateCheckpointDigestMismatch
        )
        val anchor = replica.indexAnchor()
            ?: return checkpointEntries // 新设备首次信任边界
        if (index.generation < anchor.generation) {
            throw SyncException.Integrity(
                "远端索引世代 ${index.generation} 低于本地锚点 ${anchor.generation}，" +
                    "疑似回滚，暂停同步不跟随"
            )
        }
        if (index.generation == anchor.generation &&
            (headDigest != anchor.headDigest || index.plainDigest != anchor.plainDigest)
        ) {
            throw SyncException.Integrity(
                "远端索引同世代摘要与本地锚点不一致，疑似回滚/分叉，暂停同步"
            )
        }
        if (index.generation == anchor.generation + 1 &&
            index.parentDigest != anchor.plainDigest
        ) {
            throw SyncException.Integrity("远端索引摘要链与本地锚点不连续，暂停同步")
        }
        if (index.checkpointSeq < anchor.checkpointSeq) {
            throw SyncException.Integrity(
                "远端索引检查点倒退，疑似回滚，暂停同步"
            )
        }
        if (index.checkpointSeq == anchor.checkpointSeq &&
            index.checkpointDigest != anchor.checkpointDigest &&
            index.keyEpoch <= anchor.keyEpoch
        ) {
            // 同序号检查点摘要变化仅在密钥世代推进（重加密更新
            // 条目摘要）时合法，与条目摘要规则一致。
            throw SyncException.Integrity(
                "远端索引检查点同序号异摘要，疑似回滚/分叉，暂停同步"
            )
        }
        val collectedEntities = index.collectedTombstones.map { it.entityId }.toSet()
        val mergedByChangeId = (checkpointEntries + index.entries)
            .associateBy { it.changeId }
        for ((changeId, anchorEntry) in anchor.entries) {
            val entry = mergedByChangeId[changeId]
            if (entry == null) {
                // 条目消失只允许墓碑远端回收，且删除注册记录必须在场。
                // 检查点压缩只是搬移条目（合并视图仍在），不算消失。
                if (anchorEntry.entityId !in collectedEntities) {
                    throw SyncException.Integrity(
                        "远端索引缺少已见变更条目，疑似回滚，暂停同步: $changeId"
                    )
                }
            } else if (entry.objectDigest != anchorEntry.objectDigest &&
                index.keyEpoch <= anchor.keyEpoch
            ) {
                // 摘要变化仅在密钥世代推进（重加密）时合法。
                throw SyncException.Integrity(
                    "同一变更 ID 索引摘要变化，已隔离: $changeId"
                )
            }
        }
        if (!collectedEntities.containsAll(anchor.collectedEntityIds)) {
            throw SyncException.Integrity(
                "远端索引缺少已见墓碑注册记录，疑似回滚，暂停同步"
            )
        }
        return checkpointEntries
    }

    /**
     * 拉取并校验检查点对象：摘要必须与索引头登记一致、空间/序号/
     * 条目数自洽。缺失或损坏按完整性失败暂停，不跟随不完整历史。
     */
    private fun fetchCheckpointEntries(
        adapter: SyncAdapter,
        index: SyncIndex,
        meta: SpaceMeta,
        tolerateDigestMismatch: Boolean = false
    ): List<IndexEntry> {
        if (index.checkpointSeq == 0L) return emptyList()
        val key = checkpointKey(index.checkpointSeq)
        val stored = adapter.get(key)
            ?: throw SyncException.Integrity(
                "索引引用的检查点对象缺失，暂停同步: $key"
            )
        val checkpoint = SyncIndexCodec.decodeCheckpoint(
            SyncIndexCompression.unpack(inverseBytes(key, stored.bytes))
        )
        if (checkpoint.spaceId != meta.spaceId ||
            checkpoint.throughSeq != index.checkpointSeq ||
            checkpoint.entries.size != index.checkpointEntryCount ||
            (!tolerateDigestMismatch &&
                checkpoint.plainDigest != index.checkpointDigest)
        ) {
            throw SyncException.Integrity(
                "检查点对象与索引头登记不一致，已隔离"
            )
        }
        if (checkpoint.protocolVersion > SyncChange.CURRENT_PROTOCOL_VERSION) {
            throw SyncException.Permanent(
                "检查点协议版本高于本机支持，暂停同步并提示升级"
            )
        }
        return checkpoint.entries
    }

    private fun encryptionConfigId(spaceId: String): String {
        val key = dataKeyCopy ?: return ENCRYPTION_NONE
        return "aes256gcm-v1:" + SyncCrypto.spaceFingerprint(key, spaceId)
    }

    // ---- 对象变换（加密/钩子） ----

    private fun transformBytes(key: String, plain: ByteArray): ByteArray {
        val dataKey = dataKeyCopy
        return try {
            if (dataKey != null) SyncCrypto.encrypt(dataKey, plain, key)
            else transform(key, plain)
        } catch (e: SyncException) {
            throw e
        } catch (e: Exception) {
            throw SyncException.Integrity("对象变换失败: $key")
        }
    }

    private fun inverseBytes(key: String, bytes: ByteArray): ByteArray {
        val dataKey = dataKeyCopy
        return try {
            if (dataKey != null) {
                try {
                    SyncCrypto.decrypt(dataKey, bytes, key)
                } catch (e: SyncCrypto.SyncCryptoException) {
                    // 轮换过渡：旧世代密文用上一世代密钥回退解密。
                    val previous = previousDataKeyCopy ?: throw e
                    SyncCrypto.decrypt(previous, bytes, key)
                }
            } else inverseTransform(key, bytes)
        } catch (e: SyncException) {
            throw e
        } catch (e: Exception) {
            throw SyncException.Integrity("对象逆变换/认证失败，已隔离: $key")
        }
    }

    /** 附件对象解密：分片容器与单容器都认，含上一世代回退。 */
    private fun inverseBlobBytes(key: String, bytes: ByteArray): ByteArray {
        val dataKey = dataKeyCopy
            ?: return try {
                inverseTransform(key, bytes)
            } catch (e: SyncException) {
                throw e
            } catch (e: Exception) {
                throw SyncException.Integrity("附件逆变换失败，已隔离: $key")
            }
        return try {
            decryptBlobWith(dataKey, key, bytes)
        } catch (e: SyncCrypto.SyncCryptoException) {
            val previous = previousDataKeyCopy
                ?: throw SyncException.Integrity("附件认证失败，已隔离: $key")
            try {
                decryptBlobWith(previous, key, bytes)
            } catch (_: SyncCrypto.SyncCryptoException) {
                throw SyncException.Integrity("附件认证失败，已隔离: $key")
            }
        }
    }

    private fun decryptBlobWith(
        dataKey: ByteArray,
        key: String,
        bytes: ByteArray
    ): ByteArray =
        if (SyncKeyLifecycle.isChunkedContainer(bytes)) {
            SyncChunkedCrypto.decrypt(dataKey, bytes, key)
        } else {
            SyncCrypto.decrypt(dataKey, bytes, key)
        }

    private fun decodeIndexObject(bytes: ByteArray): SyncIndex =
        SyncIndexCodec.decodeIndex(
            SyncIndexCompression.unpack(inverseBytes(INDEX_KEY, bytes))
        )

    private fun encodeIndexObject(adapter: SyncAdapter, index: SyncIndex): ByteArray {
        // 先 gzip 再加密/落盘：plainDigest 仍按未压缩文本算，
        // 摘要链不变；旧未压缩索引靠魔数识别兼容读取。
        val plain = SyncIndexCompression.pack(SyncIndexCodec.encodeIndex(index))
        val bytes = transformBytes(INDEX_KEY, plain)
        checkObjectSize(adapter, bytes.size)
        return bytes
    }

    private fun checkObjectSize(adapter: SyncAdapter, size: Int) {
        if (size.toLong() > adapter.capabilities.maxObjectBytes) {
            throw SyncException.Permanent(
                "对象大小 $size 超过渠道上限 ${adapter.capabilities.maxObjectBytes}"
            )
        }
    }

    /** 附件远端键：加密模式 HMAC 密钥化标识，未加密模式明文哈希。 */
    private fun blobKeyFor(spaceId: String, plaintextHash: String): String {
        val dataKey = dataKeyCopy ?: return blobKey(plaintextHash)
        return BLOB_PREFIX + SyncCrypto.blobObjectId(dataKey, spaceId, plaintextHash)
    }

    /**
     * 是否走网盘可读命名（0.2.12）：真明文（无数据密钥、无变换钩子）
     * 时照片带扩展名、日记为 .md，网盘里可直接预览。加密模式与
     * 钩子模式键名/格式不变（AAD 绑键名，不能动）。
     */
    private val readablePlain: Boolean
        get() = dataKeyCopy == null && transform === IDENTITY &&
            inverseTransform === IDENTITY

    /** 本模式下新变更对象的键：明文 .md，其余 .sync。 */
    private fun newChangeKey(changeId: String): String =
        if (readablePlain) markdownChangeKey(changeId) else changeKey(changeId)

    /**
     * 读变更对象并返回 (实际键, 对象)：明文先 .md 后旧 .sync
     * （迁移未完成/旧设备新写都能读），其余只读 .sync。
     */
    private fun getChangeObject(
        adapter: SyncAdapter,
        changeId: String
    ): Pair<String, StoredObject>? {
        if (readablePlain) {
            adapter.get(markdownChangeKey(changeId))?.let {
                return markdownChangeKey(changeId) to it
            }
        }
        return adapter.get(changeKey(changeId))?.let { changeKey(changeId) to it }
    }

    /**
     * 变更对象与索引登记摘要是否相符。迁移后的 .md 内容与旧
     * .sync 不同、索引摘要仍是旧对象摘要：内嵌 codec 文本的
     * 摘要等于登记摘要即等价（codec 自带校验和，完整性不降）。
     */
    private fun changeDigestMatches(bytes: ByteArray, expectedDigest: String): Boolean {
        if (sha256Hex(bytes) == expectedDigest) return true
        if (!readablePlain) return false
        val codec = SyncCodec.embeddedChangeCodec(
            String(bytes, StandardCharsets.UTF_8)
        ) ?: return false
        return sha256Hex(codec) == expectedDigest
    }

    // ---- 推送 ----

    /**
     * 推送阶段。返回可供拉取复用的预检快照：仅当本轮没有向
     * 远端写任何对象（无待推送、无墓碑发布、索引已存在）时，
     * 拉取不必再读一遍元数据+索引，无变化/只拉取同步少一半
     * 请求。有写入时返回 null，拉取重新预检拿最新索引。
     */
    private fun pushPhase(adapter: SyncAdapter, counters: Counters): Preflight? {
        val pre = try {
            preflight(adapter, forWrite = true)
        } catch (e: SyncException) {
            counters.recordFailure(e)
            return null
        }
        counters.lastSpaceId = pre.meta.spaceId
        counters.lastIndexGeneration = pre.index?.generation ?: 0L
        var index = pre.index
        var indexHeadDigest = pre.indexHeadDigest

        // 恢复确认：未完成提交/响应丢失后，变更已在索引中即出队。
        if (index != null) {
            recoverCommitted(adapter, pre.allEntries, counters)
        }
        // 先应用远端墓碑注册记录：与已回收墓碑并发的本地编辑进冲突，
        // 其待推送变更暂缓上传，待用户解决后以支配版本重新推送。
        if (index != null) {
            applyCollected(index, counters)
        }

        val pending = replica.pendingChanges()
        val heldEntityIds = heldByCollectedTombstone()
        val eligible = pending.filter {
            it.entityId !in heldEntityIds && pre.entry(it.changeId) == null
        }
        val toUpload = eligible.take(pushBatchLimit)
        if (eligible.size > toUpload.size) {
            counters.backgroundPending = true
            counters.remaining += eligible.size - toUpload.size
        }
        reportProgress(SyncProgressStage.UPLOADING, 0, toUpload.size)
        val uploadDone = java.util.concurrent.atomic.AtomicInteger(0)
        // 独立变更对象有界并发上传（附件/变更均为不可变对象，
        // 索引 CAS 仍串行提交）；单条失败保留队列、其余继续。
        // 批内 blob 去重：种子为预检索引已登记的附件，
        // 已知存在的不再重复探测/上传。
        val batchBlobs = BatchBlobs(
            pre.allEntries,
            trustSeed = dataKeyCopy != null || readablePlain
        )
        val outcomes = parallelMap(toUpload) { change ->
            try {
                val entry = uploadChange(
                    adapter, pre.meta.spaceId, change, counters, batchBlobs,
                    checkLegacyChange = pre.index != null
                )
                change to Result.success(entry)
            } catch (e: SyncException) {
                change to Result.failure<IndexEntry>(e)
            } finally {
                reportProgress(
                    SyncProgressStage.UPLOADING,
                    uploadDone.incrementAndGet(), toUpload.size
                )
            }
        }
        val preparedEntries = mutableListOf<IndexEntry>()
        val preparedChanges = mutableListOf<SyncChange>()
        for ((change, outcome) in outcomes) {
            outcome.fold(
                onSuccess = { entry ->
                    preparedEntries += entry
                    preparedChanges += change
                },
                onFailure = { counters.recordFailure(it as SyncException) }
            )
        }

        val collectedToPublish = replica.collectedTombstoneRecords().filter { record ->
            index?.collectedTombstones?.none {
                it.entityId == record.entityId && it.vector.covers(record.vector)
            } ?: true
        }
        val needsGenesis = index == null
        if (preparedEntries.isEmpty() && collectedToPublish.isEmpty() && !needsGenesis) {
            return pre
        }
        try {
            val committed = casIndex(
                adapter, pre.meta, index, indexHeadDigest,
                commitChangeIds = preparedChanges.map { it.changeId }
                    .ifEmpty { listOf("-index-maintenance-") },
                initialCheckpointEntries = pre.checkpointEntries
            ) { base, baseCheckpointEntries ->
                val baseEntries = base?.entries ?: emptyList()
                val existingIds = (baseCheckpointEntries + baseEntries)
                    .map { it.changeId }.toSet()
                var nextSeq = base?.nextSeq ?: 1L
                val generation = (base?.generation ?: 0L) + 1L
                val newEntries = preparedEntries
                    .filter { it.changeId !in existingIds }
                    .map { it.copy(seq = nextSeq++, addedGeneration = generation) }
                val collected = mergeCollected(
                    base?.collectedTombstones ?: emptyList(),
                    collectedToPublish
                )
                nextIndex(
                    spaceId = pre.meta.spaceId,
                    base = base,
                    entries = baseEntries + newEntries,
                    collectedTombstones = collected,
                    nextSeq = nextSeq
                )
            }
            index = committed.first
            indexHeadDigest = committed.second
            counters.lastIndexGeneration = index.generation
            // 索引提交确认后才出队、清日志、推进锚点。
            val committedEntryById = (pre.checkpointEntries + index.entries)
                .associateBy { it.changeId }
            val committedIds = preparedChanges
                .filter { it.changeId in committedEntryById }
                .map { it.changeId }
            counters.pushed += committedIds.size
            replica.batchPersist {
                replica.markPushed(committedIds)
                committedIds.forEach { changeId ->
                    committedEntryById[changeId]?.let {
                        replica.recordRemoteDigest(changeId, it.objectDigest)
                    }
                }
                replica.clearPrepared(
                    preparedEntries.flatMap {
                        listOf(changeKey(it.changeId), markdownChangeKey(it.changeId))
                    } +
                        preparedEntries.flatMap { entry ->
                            entry.blobs.map { BLOB_PREFIX + it.objectId }
                        }
                )
                replica.clearPendingCommit()
                replica.updateIndexAnchor(IndexAnchor.of(index, indexHeadDigest))
            }
        } catch (e: SyncException) {
            counters.recordFailure(e)
            // 未确认提交：全部保留在 outbox，未完成提交对拉取方不可见。
        }
        return null
    }

    /** 与已回收墓碑冲突、须暂缓推送的实体集合。 */
    private fun heldByCollectedTombstone(): Set<String> {
        val collectedChangeIds = replica.collectedTombstoneRecords()
            .map { it.lastChangeId }.toSet()
        if (collectedChangeIds.isEmpty()) return emptySet()
        return replica.conflicts()
            .filter { conflict ->
                conflict.versions.any { it.lastChangeId in collectedChangeIds }
            }
            .map { it.entityId }
            .toSet()
    }

    private fun mergeCollected(
        existing: List<VersionedRecord>,
        additions: List<VersionedRecord>
    ): List<VersionedRecord> {
        val byEntity = existing.associateBy { it.entityId }.toMutableMap()
        for (record in additions) {
            val current = byEntity[record.entityId]
            if (current == null || record.vector.dominates(current.vector)) {
                byEntity[record.entityId] = record
            }
        }
        return byEntity.values.sortedBy { it.entityId }
    }

    /**
     * 恢复确认：outbox 中已出现在远端索引的变更（上次提交响应丢失
     * 或崩溃在出队前），读回校验对象与本地变更语义一致后出队；
     * 不一致按完整性失败保留队列。
     */
    private fun recoverCommitted(
        adapter: SyncAdapter,
        entries: List<IndexEntry>,
        counters: Counters
    ) {
        val entryById = entries.associateBy { it.changeId }
        replica.batchPersist {
        for (change in replica.pendingChanges()) {
            val entry = entryById[change.changeId] ?: continue
            try {
                val (storedKey, stored) = getChangeObject(adapter, change.changeId)
                    ?: throw SyncException.Integrity(
                        "索引引用了不存在的变更对象: ${change.changeId}"
                    )
                if (!changeDigestMatches(stored.bytes, entry.objectDigest)) {
                    throw SyncException.Integrity(
                        "变更对象摘要与索引不一致，已隔离: ${change.changeId}"
                    )
                }
                verifyChangeObject(storedKey, stored.bytes, change)
                replica.recordRemoteDigest(change.changeId, entry.objectDigest)
                replica.markPushed(listOf(change.changeId))
                counters.pushed++
            } catch (e: SyncException) {
                counters.recordFailure(e)
            }
        }
        }
        val pendingCommit = replica.pendingCommit()
        if (pendingCommit != null &&
            pendingCommit.changeIds.all { it in entryById }
        ) {
            replica.clearPendingCommit()
        }
    }

    /** 上传一条变更的附件与变更对象（未提交孤儿），返回待入索引条目。 */
    private fun uploadChange(
        adapter: SyncAdapter,
        spaceId: String,
        change: SyncChange,
        counters: Counters,
        batch: BatchBlobs,
        checkLegacyChange: Boolean = true
    ): IndexEntry {
        val blobRefs = uploadBlobs(adapter, spaceId, change, counters, batch)
        val key = newChangeKey(change.changeId)
        val plain = if (readablePlain) {
            // 照片链接按本次登记的对象名（含扩展名）写，网盘预览可点开。
            val hashes = (change.payload as? EntryPayload)
                ?.photoHashes?.distinct() ?: emptyList()
            val objectIds = hashes.zip(blobRefs.map { it.objectId }).toMap()
            SyncCodec.encodeChangeMarkdown(change, objectIds)
                .toByteArray(StandardCharsets.UTF_8)
        } else {
            SyncCodec.encodeChange(change).toByteArray(StandardCharsets.UTF_8)
        }

        // 直接条件创建：新对象一次请求完成；已存在时
        // putIfAbsentVerified 读回校验语义一致才算幂等成功，
        // 同 ID 异内容隔离。省掉旧版每条变更先 GET 的一轮往返。
        if (readablePlain && checkLegacyChange) {
            // 同 ID 旧式 .sync 若已被人抢先写入异内容，写 .md
            // 前必须拦截，不能两份并存让回退读取读到伪造版。
            val legacyKey = changeKey(change.changeId)
            if (adapter.head(legacyKey) != null) {
                val legacy = adapter.get(legacyKey)
                if (legacy != null) {
                    verifyChangeObject(legacyKey, legacy.bytes, change)
                }
            }
        }
        val bytes = transformBytes(key, plain)
        checkObjectSize(adapter, bytes.size)
        if (dataKeyCopy != null) {
            // 加密模式每次全新 nonce，准备日志在上传前持久化；
            // 明文对象确定性生成，重跑天然幂等，不逐条落盘。
            replica.journalPrepared(
                PreparedObject(key, sha256Hex(bytes), bytes.size.toLong())
            )
        }
        val (digest, storedSize) = putIfAbsentVerifiedSized(adapter, key, bytes) { stored ->
            verifyChangeObject(key, stored, change)
        }
        return IndexEntry(
            seq = 1L,
            addedGeneration = 1L,
            changeId = change.changeId,
            entityId = change.entityId,
            kind = change.kind,
            tombstone = change.isTombstone,
            objectDigest = digest,
            sizeBytes = storedSize,
            blobs = blobRefs
        )
    }

    /** 校验远端变更对象解密/解码后与期望变更逐字段一致。[key] 为实际对象键（AAD）。 */
    private fun verifyChangeObject(key: String, bytes: ByteArray, expected: SyncChange) {
        val text = String(
            inverseBytes(key, bytes),
            StandardCharsets.UTF_8
        )
        val decoded = SyncCodec.decodeChange(text)
        if (decoded != expected) {
            throw SyncException.Integrity(
                "同一变更 ID 内容不一致，已隔离: ${expected.changeId}"
            )
        }
    }

    /**
     * 一批推送内的附件去重注册表：索引已登记（已知远端存在）
     * 或本批已上传/校验确认的 blob 直接复用登记，不再重复
     * HEAD/PUT/读回；同一 blob 被多条变更并发引用时只由
     * 一个线程实际传输，其余等待同一结果。种子只在明文/
     * 加密确定性寻址下可信（变换钩子模式只做批内去重）。
     */
    private class BatchBlobs(seedEntries: List<IndexEntry>, trustSeed: Boolean) {
        private val confirmed =
            java.util.concurrent.ConcurrentHashMap<String, BlobRef>()
        private val confirmedByHash =
            java.util.concurrent.ConcurrentHashMap<String, BlobRef>()
        val inFlight = java.util.concurrent.ConcurrentHashMap<
            String, java.util.concurrent.CompletableFuture<BlobRef>>()
        val previewsSent: MutableSet<String> =
            java.util.concurrent.ConcurrentHashMap.newKeySet()

        init {
            if (trustSeed) {
                for (entry in seedEntries) {
                    for (ref in entry.blobs) {
                        confirmed.putIfAbsent(ref.objectId, ref)
                        val hashPart = ref.objectId.substringBefore('.')
                        if (isSha256Hex(hashPart) &&
                            ref.objectDigest == hashPart
                        ) {
                            confirmedByHash.putIfAbsent(hashPart, ref)
                        }
                    }
                }
            }
        }

        private val confirmedInBatch: MutableSet<String> =
            java.util.concurrent.ConcurrentHashMap.newKeySet()

        fun known(
            hash: String,
            objectId: String,
            allowSeed: Boolean
        ): BlobRef? = if (allowSeed || hash in confirmedInBatch) {
            confirmed[objectId] ?: confirmedByHash[hash]
        } else {
            null
        }

        fun isBatchConfirmed(hash: String): Boolean =
            hash in confirmedInBatch

        fun confirm(hash: String, ref: BlobRef) {
            confirmed[ref.objectId] = ref
            confirmedByHash[hash] = ref
            confirmedInBatch += hash
        }
    }

    /**
     * 先传附件本体：已知/同批已确认的直接复用登记跳过；
     * 其余远端已存在须读回校验认证与明文哈希才跳过。
     * 加密模式大附件（> [CHUNKED_BLOB_THRESHOLD_BYTES]）走分片
     * 容器 + 流式传输，全程不把附件全量载入内存。
     */
    private fun uploadBlobs(
        adapter: SyncAdapter,
        spaceId: String,
        change: SyncChange,
        counters: Counters,
        batch: BatchBlobs
    ): List<BlobRef> {
        val payload = change.payload as? EntryPayload ?: return emptyList()
        val refs = mutableListOf<BlobRef>()
        for (hash in payload.photoHashes.distinct()) {
            val localSize = replica.blobSize(hash)
            // 明文新照片按本地文件头嗅探扩展名；加密/钩子键不变。
            val key = if (readablePlain && localSize != null) {
                blobKey(hash, sniffLocalExtension(hash))
            } else {
                blobKeyFor(spaceId, hash)
            }
            val objectId = key.removePrefix(BLOB_PREFIX)
            // 仅预览（本地无原图）不凭索引登记跳过：必须读回
            // 校验远端原图确实在，否则登记引用会指向不存在的
            // 本体且本地无从补传。本地有原图时已知 blob 跳过。
            val known = batch.known(
                hash, objectId, allowSeed = localSize != null
            )
            if (known != null && batch.isBatchConfirmed(hash)) {
                refs += known
                if (batch.previewsSent.add(hash)) uploadPreview(adapter, hash)
                continue
            }
            if (known != null) {
                // 索引登记只证明曾经传过，不证明远端现在完好：
                // 跳过上传前 HEAD 核对大小与摘要型 etag，远端被
                // 替换/损坏时完整性失败保留队列，不误判成功出队。
                // 对象已消失则落到下方重新上传自愈。
                val meta = adapter.head(BLOB_PREFIX + known.objectId)
                if (meta != null) {
                    if (meta.sizeBytes != known.sizeBytes ||
                        (meta.etag != null && isSha256Hex(meta.etag) &&
                            meta.etag != known.objectDigest)
                    ) {
                        throw SyncException.Integrity(
                            "远端附件与索引登记不一致，已隔离: $hash"
                        )
                    }
                    refs += known
                    if (batch.previewsSent.add(hash)) {
                        uploadPreview(adapter, hash)
                    }
                    continue
                }
            }
            val mine = java.util.concurrent.CompletableFuture<BlobRef>()
            val existing = batch.inFlight.putIfAbsent(hash, mine)
            if (existing != null) {
                // 同批另一条变更正在传同一 blob：等同一结果，
                // 不重复 HEAD/PUT；失败同因保留各自队列。
                refs += try {
                    existing.get()
                } catch (e: java.util.concurrent.ExecutionException) {
                    throw e.cause as? SyncException
                        ?: SyncException.Transient("附件上传失败: $hash", e.cause)
                }
                if (batch.previewsSent.add(hash)) uploadPreview(adapter, hash)
                continue
            }
            try {
                val ref = uploadOneBlob(
                    adapter, hash, key, objectId, localSize, counters
                )
                batch.confirm(hash, ref)
                mine.complete(ref)
                refs += ref
            } catch (e: Throwable) {
                mine.completeExceptionally(e)
                throw e
            } finally {
                batch.inFlight.remove(hash, mine)
            }
            if (batch.previewsSent.add(hash)) uploadPreview(adapter, hash)
        }
        return refs
    }

    /** 上传/校验确认单个附件本体，返回登记引用。 */
    private fun uploadOneBlob(
        adapter: SyncAdapter,
        hash: String,
        key: String,
        objectId: String,
        localSize: Long?,
        counters: Counters
    ): BlobRef {
        if (localSize == null) {
            // 仅预览模式下原图只在网盘、本地只有缩略图：编辑
            // 这篇日记推送时，先读回校验远端原图确实在且哈希
            // 相符，再登记引用；远端也没有才暂停推送，不假成功。
            if (!replica.hasPreview(hash)) {
                throw SyncException.Permanent(
                    "本地缺少附件本体，暂不推送变更: $hash"
                )
            }
            if (readablePlain) {
                // 已带扩展名优先；只有旧无后缀键时读回校验并
                // 嗅探扩展名登记新名，本轮迁移把旧文件复制过去，
                // 下载回退保证迁移完成前也能读到旧键。
                val (remoteKey, digestSize) =
                    resolveRemotePlainBlob(adapter, hash)
                return BlobRef(
                    remoteKey.removePrefix(BLOB_PREFIX),
                    digestSize.first, digestSize.second
                )
            } else {
                val (digest, size) = readBlobObjectVerified(adapter, key, hash)
                return BlobRef(objectId, digest, size)
            }
        }
        val dataKey = dataKeyCopy
        if (dataKey != null && localSize > CHUNKED_BLOB_THRESHOLD_BYTES &&
            adapter.head(key) != null
        ) {
            // 大附件先探测，避免白白分片加密一遍；小/明文附件
            // 直接条件创建，已存在才读回校验，省一次往返。
            val (digest, size) = readBlobObjectVerified(adapter, key, hash)
            return BlobRef(objectId, digest, size)
        }
        if (streamPlain(adapter) && localSize > CHUNKED_BLOB_THRESHOLD_BYTES) {
            fun openLocal() = replica.openBlobStream(hash)
                ?: throw SyncException.Permanent("本地缺少照片原图")
            val (_, actualSize) = plainDigest(openLocal(), hash, "本地")
            if (actualSize != localSize) throw SyncException.Integrity("本地原图大小已改变")
            val digest = putStreamIfAbsentVerified(
                adapter, key, localSize, ::openLocal,
                onUploaded = { counters.blobsUploaded.incrementAndGet() }
            ) { readBlobObjectVerified(adapter, key, hash).first }
            return BlobRef(objectId, digest, actualSize)
        }
        if (dataKey == null || localSize <= CHUNKED_BLOB_THRESHOLD_BYTES) {
            val local = replica.getBlob(hash)
                ?: throw SyncException.Permanent("本地缺少附件本体，暂不推送变更: $hash")
            val bytes = transformBytes(key, local)
            checkObjectSize(adapter, bytes.size)
            if (dataKey != null) replica.journalPrepared(
                PreparedObject(key, sha256Hex(bytes), bytes.size.toLong())
            )
            var uploadedHere = false
            val (digest, storedSize) = putIfAbsentVerifiedSized(
                adapter, key, bytes, onUploaded = { uploadedHere = true }
            ) { stored ->
                verifyBlobObject(key, stored, hash)
            }
            if (uploadedHere) counters.blobsUploaded.incrementAndGet()
            return BlobRef(objectId, digest, storedSize)
        }
        // 大附件流式分片加密：先落临时文件并校验明文哈希，
        // 本地本体损坏时不把坏内容传上远端。
        val temp = java.io.File.createTempFile("daytrace-blob-", ".tmp")
        try {
            val plainDigest = java.security.MessageDigest.getInstance("SHA-256")
            val containerDigest = java.security.MessageDigest.getInstance("SHA-256")
            var containerSize = 0L
            val localStream = replica.openBlobStream(hash)
                ?: throw SyncException.Permanent("本地缺少附件本体，暂不推送变更: $hash")
            localStream.use { input ->
                val tee = TeeInputStream(input, plainDigest)
                java.io.FileOutputStream(temp).use { fileOut ->
                    val counting = CountingDigestOutputStream(fileOut, containerDigest)
                    SyncChunkedCrypto.encryptStream(dataKey, tee, counting, key)
                    containerSize = counting.count
                }
            }
            if (plainDigest.digest().joinToString("") { "%02x".format(it) } != hash) {
                throw SyncException.Integrity("本地附件哈希不符，已损坏: $hash")
            }
            if (containerSize > adapter.capabilities.maxObjectBytes) {
                throw SyncException.Permanent(
                    "附件对象大小 $containerSize 超过渠道上限 " +
                        "${adapter.capabilities.maxObjectBytes}"
                )
            }
            val preparedDigest =
                containerDigest.digest().joinToString("") { "%02x".format(it) }
            replica.journalPrepared(
                PreparedObject(key, preparedDigest, containerSize)
            )
            var uploadedHere = false
            val digest = putStreamIfAbsentVerified(
                adapter, key, containerSize,
                openInput = { java.io.FileInputStream(temp) },
                onUploaded = { uploadedHere = true }
            ) {
                readBlobObjectVerified(adapter, key, hash).first
            }
            if (uploadedHere) counters.blobsUploaded.incrementAndGet()
            val storedSize = if (digest == preparedDigest) {
                containerSize
            } else {
                adapter.head(key)?.sizeBytes ?: containerSize
            }
            return BlobRef(objectId, digest, storedSize)
        } finally {
            temp.delete()
        }
    }

    /** 本地原图文件头嗅探扩展名；读不到头回退 jpg（本体损坏由上传校验拦截）。 */
    private fun sniffLocalExtension(hash: String): String = try {
        val head = ByteArray(12)
        var filled = 0
        replica.openBlobStream(hash)?.use { input ->
            while (filled < head.size) {
                val read = input.read(head, filled, head.size - filled)
                if (read < 0) break
                filled += read
            }
        }
        sniffPhotoExtension(head.copyOf(filled))
    } catch (_: Exception) {
        "jpg"
    }

    /**
     * 仅预览推送时定位远端明文原图：先试带扩展名的新键，全部
     * 没有再读旧无后缀键校验哈希并嗅探文件头，登记新对象名。
     * @return 新键 to (对象摘要 to 大小)。
     */
    private fun resolveRemotePlainBlob(
        adapter: SyncAdapter,
        hash: String
    ): Pair<String, Pair<String, Long>> {
        for (ext in PHOTO_EXTENSIONS) {
            val candidate = blobKey(hash, ext)
            try {
                return candidate to readBlobObjectVerified(adapter, candidate, hash)
            } catch (e: SyncException.Transient) {
                // 该扩展名不存在，继续试下一个；损坏（Integrity）直接抛。
                if (ext == PHOTO_EXTENSIONS.last()) {
                    // 落到旧键回退，不在此抛。
                }
            }
        }
        val oldKey = blobKey(hash)
        val ext = sniffRemoteExtension(adapter, oldKey)
        val digestSize = readBlobObjectVerified(adapter, oldKey, hash)
        return blobKey(hash, ext) to digestSize
    }

    /** 远端对象文件头嗅探（流式只读 12 字节）；读不到回退 jpg。 */
    private fun sniffRemoteExtension(adapter: SyncAdapter, key: String): String {
        val streaming = adapter as? StreamingSyncAdapter
        return try {
            if (streaming != null) {
                val head = ByteArray(12)
                var filled = 0
                streaming.openStream(key)?.use { input ->
                    while (filled < head.size) {
                        val read = input.read(head, filled, head.size - filled)
                        if (read < 0) break
                        filled += read
                    }
                } ?: return "jpg"
                sniffPhotoExtension(head.copyOf(filled))
            } else {
                val stored = adapter.get(key) ?: return "jpg"
                sniffPhotoExtension(stored.bytes.copyOf(minOf(12, stored.bytes.size)))
            }
        } catch (_: SyncException) {
            "jpg"
        }
    }

    /**
     * 顺带上传缩略图预览到 thumbs/（仅明文模式），供其他设备
     * 仅预览拉取。尽力而为：预览传不上不阻断日记同步，拉取侧
     * 没有预览时回退下载原图生成。已存在不覆盖、不读回校验
     * （各设备生成的缩略图字节可略有不同，画面一致即可）。
     */
    private fun uploadPreview(adapter: SyncAdapter, hash: String) {
        // 只在仅预览模式传缩略图：自动下载原图/自建服务器等
        // 不走预览的渠道不往远端多写 thumbs/ 对象。
        if (!previewOnlyPhotos || dataKeyCopy != null) return
        val preview = try {
            replica.getPreview(hash)
        } catch (_: Exception) {
            null
        } ?: return
        if (preview.isEmpty() || preview.size > PREVIEW_LIMIT_BYTES) return
        try {
            adapter.putIfAbsent(thumbKey(hash), preview)
        } catch (_: SyncException) {
            // 预览上传失败下轮编辑/同步再补，不拖慢正文同步。
        }
    }

    /** 校验远端附件对象字节：认证解密后明文哈希必须等于期望哈希。 */
    private fun verifyBlobObject(key: String, bytes: ByteArray, expectedHash: String) {
        val plain = inverseBlobBytes(key, bytes)
        if (sha256Hex(plain) != expectedHash) {
            throw SyncException.Integrity("远端附件内容与期望不一致，已隔离: $key")
        }
    }

    private fun streamPlain(adapter: SyncAdapter) =
        adapter is OneDriveSyncAdapter && dataKeyCopy == null &&
            transform === IDENTITY && inverseTransform === IDENTITY

    private fun plainDigest(
        input: java.io.InputStream, expectedHash: String, source: String
    ): Pair<String, Long> {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val count = java.security.DigestInputStream(input, digest).use {
            it.copyTo(DISCARD, 64 * 1024)
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        if (hash != expectedHash) throw SyncException.Integrity("${source}附件内容不符")
        return hash to count
    }

    /**
     * 流式读回校验远端附件对象：边读边算密文摘要、边解密边算
     * 明文哈希（含上一世代回退），不全量载入内存。
     * @return 密文摘要 to 密文字节数。
     */
    private fun readBlobObjectVerified(
        adapter: SyncAdapter,
        key: String,
        expectedHash: String
    ): Pair<String, Long> {
        val streaming = adapter as? StreamingSyncAdapter
        if (streaming == null) {
            val stored = adapter.get(key)
                ?: throw SyncException.Transient("远端附件对象读取不到: $key")
            verifyBlobObject(key, stored.bytes, expectedHash)
            return sha256Hex(stored.bytes) to stored.bytes.size.toLong()
        }
        var lastFailure: SyncCrypto.SyncCryptoException? = null
        val keys = listOfNotNull(dataKeyCopy, previousDataKeyCopy)
        if (keys.isEmpty()) {
            if (streamPlain(adapter)) {
                val input = streaming.openStream(key)
                    ?: throw SyncException.Transient("远端缺少附件本体")
                return plainDigest(input, expectedHash, "远端")
            }
            val stored = adapter.get(key)
                ?: throw SyncException.Transient("远端附件对象读取不到: $key")
            verifyBlobObject(key, stored.bytes, expectedHash)
            return sha256Hex(stored.bytes) to stored.bytes.size.toLong()
        }
        for (keyMaterial in keys) {
            val cipherDigest = java.security.MessageDigest.getInstance("SHA-256")
            val plainDigest = java.security.MessageDigest.getInstance("SHA-256")
            var cipherSize = 0L
            try {
                val raw = streaming.openStream(key)
                    ?: throw SyncException.Transient("远端附件对象读取不到: $key")
                raw.use { input ->
                    val tee = TeeInputStream(input, cipherDigest) { cipherSize += it }
                    decryptBlobStreamWithKey(keyMaterial, key, tee) { plain ->
                        plainDigest.update(plain)
                    }
                }
            } catch (e: SyncCrypto.SyncCryptoException) {
                lastFailure = e
                continue
            }
            if (plainDigest.digest().joinToString("") { "%02x".format(it) } != expectedHash) {
                throw SyncException.Integrity("远端附件内容与期望不一致，已隔离: $key")
            }
            return cipherDigest.digest()
                .joinToString("") { "%02x".format(it) } to cipherSize
        }
        throw SyncException.Integrity(
            "远端附件认证失败，已隔离: $key", lastFailure
        )
    }

    /** 用指定世代密钥流式解密附件，逐片回调明文（回调后明文清零）。 */
    private fun decryptBlobStreamWithKey(
        keyMaterial: ByteArray,
        key: String,
        input: java.io.InputStream,
        onPlain: (ByteArray) -> Unit
    ) {
        val head = ByteArray(4)
        var filled = 0
        while (filled < head.size) {
            val read = input.read(head, filled, head.size - filled)
            if (read < 0) break
            filled += read
        }
        val combined = java.io.SequenceInputStream(
            head.copyOf(filled).inputStream(), input
        )
        if (filled == 4 && SyncKeyLifecycle.isChunkedContainer(head)) {
            SyncChunkedCrypto.decryptStream(
                keyMaterial, combined,
                object : java.io.OutputStream() {
                    override fun write(b: Int) = onPlain(byteArrayOf(b.toByte()))
                    override fun write(b: ByteArray, off: Int, len: Int) =
                        onPlain(b.copyOfRange(off, off + len))
                },
                key
            )
        } else {
            val plain = SyncCrypto.decrypt(keyMaterial, combined.readBytes(), key)
            try {
                onPlain(plain)
            } finally {
                SyncCrypto.wipe(plain)
            }
        }
    }

    /** 流式 putIfAbsent + 读回校验确认（语义同 [putIfAbsentVerified]）。 */
    private fun putStreamIfAbsentVerified(
        adapter: SyncAdapter,
        key: String,
        sizeBytes: Long,
        openInput: () -> java.io.InputStream,
        onUploaded: () -> Unit = {},
        verifyExisting: () -> String
    ): String {
        val streaming = adapter as? StreamingSyncAdapter
        if (streaming == null) {
            val bytes = openInput().use { it.readBytes() }
            return putIfAbsentVerified(adapter, key, bytes, onUploaded) {
                verifyExisting()
            }
        }
        val written = try {
            streaming.putStreamIfAbsent(key, sizeBytes, openInput)
        } catch (e: SyncException) {
            // 响应丢失：读回校验确认，读不到原样抛出保留队列。
            val digest = try {
                verifyExisting()
            } catch (_: SyncException) {
                throw e
            }
            onUploaded()
            return digest
        }
        if (written) {
            onUploaded()
            // 本次所写摘要由调用方准备日志持有；此处读回校验语义
            // 并返回远端实际摘要，防止渠道静默截断/替换。
            return verifyExisting()
        }
        return verifyExisting()
    }

    /** 边读边喂摘要（可选计数回调）的输入流包装。 */
    private class TeeInputStream(
        private val input: java.io.InputStream,
        private val digest: java.security.MessageDigest,
        private val onRead: (Int) -> Unit = {}
    ) : java.io.InputStream() {
        override fun read(): Int {
            val value = input.read()
            if (value >= 0) {
                digest.update(value.toByte())
                onRead(1)
            }
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val read = input.read(buffer, offset, length)
            if (read > 0) {
                digest.update(buffer, offset, read)
                onRead(read)
            }
            return read
        }

        override fun close() = input.close()
    }

    /** 边写边算摘要与字节数的输出流包装。 */
    private class CountingDigestOutputStream(
        private val output: java.io.OutputStream,
        private val digest: java.security.MessageDigest
    ) : java.io.OutputStream() {
        var count: Long = 0L
            private set

        override fun write(b: Int) {
            output.write(b)
            digest.update(b.toByte())
            count++
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            output.write(buffer, offset, length)
            digest.update(buffer, offset, length)
            count += length
        }

        override fun flush() = output.flush()
        override fun close() = output.close()
    }

    /**
     * putIfAbsent + 校验确认：
     * - 本次写入成功：返回所写字节摘要；
     * - 对象已存在（并发/重试）：读回校验语义，返回既有对象摘要；
     * - 响应丢失（写已落远端但抛错）：读回校验，成功即确认，
     *   读不到则原样抛出保留队列重试。
     */
    private fun putIfAbsentVerified(
        adapter: SyncAdapter,
        key: String,
        bytes: ByteArray,
        onUploaded: () -> Unit = {},
        verify: (ByteArray) -> Unit
    ): String = putIfAbsentVerifiedSized(adapter, key, bytes, onUploaded, verify).first

    private fun putIfAbsentVerifiedSized(
        adapter: SyncAdapter,
        key: String,
        bytes: ByteArray,
        onUploaded: () -> Unit = {},
        verify: (ByteArray) -> Unit
    ): Pair<String, Long> {
        val written = try {
            adapter.putIfAbsent(key, bytes)
        } catch (e: SyncException) {
            val stored = try {
                adapter.get(key)
            } catch (_: SyncException) {
                null
            }
            if (stored == null) throw e
            verify(stored.bytes)
            onUploaded()
            return sha256Hex(stored.bytes) to stored.bytes.size.toLong()
        }
        if (written) {
            onUploaded()
            return sha256Hex(bytes) to bytes.size.toLong()
        }
        val stored = adapter.get(key)
            ?: throw SyncException.Transient("对象已存在但读回失败: $key")
        verify(stored.bytes)
        return sha256Hex(stored.bytes) to stored.bytes.size.toLong()
    }

    /** 构造下一代索引：保留检查点登记，密钥世代取基与本机较大者。 */
    private fun nextIndex(
        spaceId: String,
        base: SyncIndex?,
        entries: List<IndexEntry>,
        collectedTombstones: List<VersionedRecord>,
        nextSeq: Long = base?.nextSeq ?: 1L,
        checkpointSeq: Long = base?.checkpointSeq ?: 0L,
        checkpointDigest: String? = base?.checkpointDigest,
        checkpointEntryCount: Int = base?.checkpointEntryCount ?: 0
    ): SyncIndex = SyncIndex(
        spaceId = spaceId,
        protocolVersion = SyncChange.CURRENT_PROTOCOL_VERSION,
        generation = (base?.generation ?: 0L) + 1L,
        parentDigest = base?.plainDigest ?: "-",
        nextSeq = nextSeq,
        entries = entries.sortedBy { it.seq },
        collectedTombstones = collectedTombstones,
        keyEpoch = maxOf(base?.keyEpoch ?: 1L, keyEpoch),
        checkpointSeq = checkpointSeq,
        checkpointDigest = checkpointDigest,
        checkpointEntryCount = checkpointEntryCount
    )

    /**
     * 索引 CAS 推进：以当前索引为基构建下一代，putConditional 条件写；
     * 竞争失败（返回 null 或响应丢失后发现他人已推进）读回校验锚点后
     * 以新基合并重试。提交日志在首次 CAS 前持久化。
     * @return 新索引与对象摘要。
     */
    private fun casIndex(
        adapter: SyncAdapter,
        meta: SpaceMeta,
        initialIndex: SyncIndex?,
        initialHeadDigest: String?,
        commitChangeIds: List<String>,
        initialCheckpointEntries: List<IndexEntry> = emptyList(),
        build: (SyncIndex?, List<IndexEntry>) -> SyncIndex
    ): Pair<SyncIndex, String> {
        var base = initialIndex
        var baseHeadDigest = initialHeadDigest
        var baseCheckpointEntries = initialCheckpointEntries
        var lastFailure: SyncException? = null
        repeat(MAX_CAS_ATTEMPTS) {
            val next = build(base, baseCheckpointEntries)
            val bytes = encodeIndexObject(adapter, next)
            val nextDigest = sha256Hex(bytes)
            replica.journalPendingCommit(
                PendingCommit(
                    changeIds = commitChangeIds,
                    baseGeneration = base?.generation ?: 0L
                )
            )
            val result = try {
                adapter.putConditional(INDEX_KEY, bytes, baseHeadDigest)
            } catch (e: SyncException) {
                // 响应丢失：读回确认本次提交是否已落远端。
                val stored = try {
                    adapter.get(INDEX_KEY)
                } catch (_: SyncException) {
                    null
                }
                if (stored != null && sha256Hex(stored.bytes) == nextDigest) {
                    return next to nextDigest
                }
                if (stored == null) throw e
                lastFailure = e
                null
            }
            if (result != null) {
                // 确认网盘已保存本次索引后才能出队。旧读、丢写均保留提交日志。
                val confirmed = adapter.get(INDEX_KEY)
                if (confirmed == null || sha256Hex(confirmed.bytes) != nextDigest) {
                    throw SyncException.Transient("索引提交后未确认，请稍后重试")
                }
                return next to nextDigest
            }
            // CAS 竞争失败：读回最新索引，校验后合并重试，绝不覆盖。
            val stored = adapter.get(INDEX_KEY)
                ?: throw SyncException.Transient("索引条件写竞争后读回失败")
            if (sha256Hex(stored.bytes) == nextDigest) {
                return next to nextDigest
            }
            val latest = decodeIndexObject(stored.bytes)
            val latestCheckpoint = verifyIndexAgainstMetaAndAnchor(
                adapter, latest, meta, sha256Hex(stored.bytes)
            )
            if (base != null && latest.generation < base.generation) {
                throw SyncException.Integrity("索引世代倒退，疑似回滚，暂停同步")
            }
            base = latest
            baseHeadDigest = sha256Hex(stored.bytes)
            baseCheckpointEntries = latestCheckpoint
        }
        throw lastFailure
            ?: SyncException.Transient("索引条件写竞争重试耗尽，队列保留待重试")
    }

    // ---- 拉取 ----

    private fun pullPhase(
        adapter: SyncAdapter,
        counters: Counters,
        cachedPreflight: Preflight? = null
    ) {
        val pre = cachedPreflight ?: try {
            preflight(adapter, forWrite = false)
        } catch (e: SyncException) {
            counters.recordFailure(e)
            return
        }
        if (pre.emptyRemote || pre.index == null) return
        val index = pre.index
        val headDigest = pre.indexHeadDigest ?: return
        counters.lastSpaceId = pre.meta.spaceId
        counters.lastIndexGeneration = index.generation

        // 响应丢失恢复在拉取侧同样成立：已入索引的待推送变更出队。
        recoverCommitted(adapter, pre.allEntries, counters)

        var pullFailed = false
        var stopped = false
        // 合并视图：检查点历史 + 索引头增量。持久化游标之前的
        // 条目整段跳过（摘要完整性由锚点/检查点摘要保证），
        // 不再逐条读对象；游标只在整页成功后推进，失败页重拉。
        val (cursorGeneration, cursorSeq) = replica.pullCursor()
        val cursorValid = cursorGeneration in 1..index.generation
        val allEntries = pre.allEntries
        val entries = if (cursorValid) {
            val skipped = allEntries.count { it.seq <= cursorSeq }
            counters.duplicatesSkipped += skipped
            allEntries.filter { it.seq > cursorSeq }
        } else {
            allEntries
        }
        val batchEntries = entries.take(pullBatchLimit)
        if (entries.size > batchEntries.size) {
            counters.backgroundPending = true
            counters.remaining += entries.size - batchEntries.size
        }
        reportProgress(SyncProgressStage.DOWNLOADING, 0, batchEntries.size)
        val downloadDone = java.util.concurrent.atomic.AtomicInteger(0)
        // 批内下载去重：同一 blob 被多条变更引用只下一次。
        val batchDownloads = java.util.concurrent.ConcurrentHashMap<
            String, java.util.concurrent.CompletableFuture<Unit>>()
        for (page in batchEntries.chunked(indexPageSize)) {
            if (stopped) break
            // 并发预取本页变更与附件（不可变对象），再按序号顺序
            // 应用：网络等待并行，版本/冲突语义与串行完全一致。
            val fetched = parallelMap(page) { entry ->
              try {
                if (replica.isSeen(entry.changeId)) {
                    entry to Result.success<SyncChange?>(null)
                } else {
                    try {
                        val (storedKey, stored) =
                            getChangeObject(adapter, entry.changeId)
                                ?: throw SyncException.Transient(
                                    "索引引用的变更对象读取不到: ${entry.changeId}"
                                )
                        if (!changeDigestMatches(stored.bytes, entry.objectDigest)) {
                            throw SyncException.Integrity(
                                "变更对象摘要与索引不一致，已隔离: ${entry.changeId}"
                            )
                        }
                        val text = String(
                            inverseBytes(storedKey, stored.bytes),
                            StandardCharsets.UTF_8
                        )
                        val change = SyncCodec.decodeChange(text)
                        if (change.changeId != entry.changeId ||
                            change.entityId != entry.entityId ||
                            change.kind != entry.kind ||
                            change.isTombstone != entry.tombstone
                        ) {
                            throw SyncException.Integrity(
                                "变更对象与索引条目不一致: ${entry.changeId}"
                            )
                        }
                        // 先备齐并校验附件，再应用变更。
                        downloadBlobs(adapter, pre.meta.spaceId, change, entry, counters, batchDownloads)
                        entry to Result.success<SyncChange?>(change)
                    } catch (e: SyncException) {
                        entry to Result.failure<SyncChange?>(e)
                    }
                }
              } finally {
                reportProgress(
                    SyncProgressStage.DOWNLOADING,
                    downloadDone.incrementAndGet(), batchEntries.size
                )
              }
            }
            // 整页一次落盘：逐条全状态持久化是首次拉取的本地瓶颈。
            try {
                replica.batchPersist {
                    for ((entry, outcome) in fetched) {
                        val change = outcome.getOrElse { error ->
                            counters.recordFailure(error as SyncException)
                            pullFailed = true
                            if (error is SyncException.Permanent) stopped = true
                            null
                        }
                        if (stopped && outcome.isFailure) break
                        if (change == null) {
                            if (outcome.isSuccess) {
                                try {
                                    replica.recordRemoteDigest(
                                        entry.changeId, entry.objectDigest
                                    )
                                    counters.duplicatesSkipped++
                                } catch (e: SyncException) {
                                    counters.recordFailure(e)
                                    pullFailed = true
                                }
                            }
                            continue
                        }
                        try {
                            when (replica.applyRemote(change)) {
                                ApplyOutcome.APPLIED -> counters.pulled++
                                ApplyOutcome.CONFLICT -> {
                                    counters.pulled++
                                    counters.conflicts++
                                }
                                ApplyOutcome.DUPLICATE -> counters.duplicatesSkipped++
                                ApplyOutcome.STALE -> counters.staleSkipped++
                            }
                            replica.recordRemoteDigest(entry.changeId, entry.objectDigest)
                            replica.markSeen(listOf(entry.changeId))
                        } catch (e: SyncException.Permanent) {
                            counters.recordFailure(e)
                            pullFailed = true
                            stopped = true
                            break
                        } catch (e: SyncException) {
                            counters.recordFailure(e)
                            pullFailed = true
                        }
                    }
                    if (!pullFailed) {
                        page.lastOrNull()?.let {
                            replica.recordPullCursor(index.generation, it.seq)
                        }
                    }
                }
            } catch (e: SyncException) {
                counters.recordFailure(e)
                pullFailed = true
            }
        }

        // 墓碑注册记录在变更之后应用：本地并发编辑与已回收墓碑进冲突。
        if (!stopped) {
            applyCollected(index, counters)
        }
        if (!pullFailed) {
            replica.updateIndexAnchor(IndexAnchor.of(index, headDigest))
            // 检查点压缩后修剪已处理集合：游标已越过的检查点条目
            // 不再逐条登记，集合大小只随增量增长（见 pruneProcessed
            // 安全性说明）。
            if (index.checkpointSeq > 0L) {
                val (_, processedSeq) = replica.pullCursor()
                replica.pruneProcessed(
                    pre.checkpointEntries
                        .filter { it.seq <= processedSeq }
                        .map { it.changeId }
                )
            }
            val pendingCommit = replica.pendingCommit()
            if (pendingCommit != null &&
                pendingCommit.changeIds.all { pre.entry(it) != null }
            ) {
                replica.clearPendingCommit()
            }
        }
    }

    private fun applyCollected(index: SyncIndex, counters: Counters) {
        for (record in index.collectedTombstones) {
            val before = replica.conflict(record.entityId)
            when (replica.applyCollectedTombstone(record)) {
                ApplyOutcome.CONFLICT -> if (before == null) counters.conflicts++
                else -> Unit
            }
        }
    }

    /**
     * 下载变更引用的缺失附件，校验对象摘要、认证与明文哈希后才
     * 存入本地。大附件流式解密落临时文件再流式存入，不全量
     * 载入内存；中途失败丢弃临时文件，不留半成品。
     * 轮换后附件键变化时以索引登记的 objectId 为准定位旧对象，
     * 用上一世代密钥回退解密。
     */
    private fun downloadBlobs(
        adapter: SyncAdapter,
        spaceId: String,
        change: SyncChange,
        entry: IndexEntry,
        counters: Counters,
        batch: java.util.concurrent.ConcurrentHashMap<
            String, java.util.concurrent.CompletableFuture<Unit>>
    ) {
        val payload = change.payload as? EntryPayload ?: return
        val distinctHashes = payload.photoHashes.distinct()
        for ((position, hash) in distinctHashes.withIndex()) {
            val mine = java.util.concurrent.CompletableFuture<Unit>()
            val existing = batch.putIfAbsent(hash, mine)
            if (existing != null) {
                try {
                    existing.get()
                } catch (e: java.util.concurrent.ExecutionException) {
                    throw e.cause as? SyncException
                        ?: SyncException.Transient("附件下载失败: $hash", e.cause)
                }
                continue
            }
            try {
                downloadBlobRef(
                    adapter, spaceId, hash, position, distinctHashes, entry, counters
                )
                mine.complete(Unit)
            } catch (e: Throwable) {
                mine.completeExceptionally(e)
                throw e
            } finally {
                batch.remove(hash, mine)
            }
        }
    }

    private fun downloadBlobRef(
        adapter: SyncAdapter,
        spaceId: String,
        hash: String,
        position: Int,
        distinctHashes: List<String>,
        entry: IndexEntry,
        counters: Counters
    ) {
        if (replica.hasBlob(hash)) return
        // 仅预览模式（明文）：先只要缩略图，原图留在网盘。
        // 已有预览直接跳过；网盘有预览只下预览；旧数据没有
        // 预览才回退下载原图（本地生成预览后由上层清原图）。
        if (previewOnlyPhotos && dataKeyCopy == null) {
            if (replica.hasPreview(hash)) return
            if (downloadPreview(adapter, hash)) return
        }
        val computedKey = blobKeyFor(spaceId, hash)
        // 索引 blob 登记与去重后照片哈希同序（上传侧约定）；
        // 轮换后 objectId 变化时靠位置定位旧对象。
        val ref = entry.blobs.firstOrNull {
            it.objectId == computedKey.removePrefix(BLOB_PREFIX)
        } ?: entry.blobs.getOrNull(position)
            ?.takeIf { entry.blobs.size == distinctHashes.size }
        // 优先按索引登记定位（轮换前对象），不存在再按当前键。
        // 明文旧登记（无后缀）迁移后对象在带扩展名的新键：
        // 依次回退试扩展名变体与旧键，内容哈希校验兜底。
        val candidateKeys = if (readablePlain) {
            (listOfNotNull(ref?.let { BLOB_PREFIX + it.objectId }) +
                PHOTO_EXTENSIONS.map { blobKey(hash, it) } +
                blobKey(hash)).distinct()
        } else {
            listOfNotNull(
                ref?.let { BLOB_PREFIX + it.objectId },
                computedKey
            ).distinct()
        }
        var downloaded = false
        var lastMissing: SyncException? = null
        for (key in candidateKeys) {
            try {
                downloadOneBlob(adapter, key, ref, hash)
                downloaded = true
                break
            } catch (e: SyncException.Transient) {
                lastMissing = e
            }
        }
        if (!downloaded) {
            throw lastMissing
                ?: SyncException.Transient("远端缺少附件本体: $computedKey")
        }
        counters.blobsDownloaded.incrementAndGet()
    }

    /**
     * 下载缩略图预览并存入本地。网盘没有预览、预览损坏或过大时
     * 返回 false，调用方回退下载原图；网络瞬时失败也回退原图
     * 路径由其如实报错，不把预览失败伪装成同步成功。
     */
    private fun downloadPreview(adapter: SyncAdapter, hash: String): Boolean {
        val stored = try {
            adapter.get(thumbKey(hash))
        } catch (_: SyncException) {
            return false
        } ?: return false
        val bytes = stored.bytes
        // JPEG 魔数 + 大小上限：坏预览不入本地，回退原图。
        if (bytes.size < 4 || bytes.size > PREVIEW_LIMIT_BYTES ||
            bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()
        ) {
            return false
        }
        return try {
            replica.putPreview(hash, bytes)
            replica.hasPreview(hash)
        } catch (_: Exception) {
            false
        }
    }

    private fun downloadOneBlob(
        adapter: SyncAdapter,
        key: String,
        ref: BlobRef?,
        expectedHash: String
    ) {
        val streaming = adapter as? StreamingSyncAdapter
        if (streaming != null && streamPlain(adapter)) {
            if (ref != null && ref.objectDigest != expectedHash)
                throw SyncException.Integrity("附件对象摘要与索引不一致")
            val input = streaming.openStream(key)
                ?: throw SyncException.Transient("远端缺少附件本体")
            input.use { replica.putBlobStream(it, expectedHash) }
            return
        }
        // 索引已登记对象大小，不再先 HEAD 再 GET 多花一轮往返。
        if (streaming == null || dataKeyCopy == null ||
            (ref?.sizeBytes ?: 0L) <= CHUNKED_BLOB_THRESHOLD_BYTES
        ) {
            val stored = adapter.get(key)
                ?: throw SyncException.Transient("远端缺少附件本体: $key")
            if (ref != null && sha256Hex(stored.bytes) != ref.objectDigest) {
                throw SyncException.Integrity("附件对象摘要与索引不一致，已隔离: $key")
            }
            val plain = inverseBlobBytes(key, stored.bytes)
            if (sha256Hex(plain) != expectedHash) {
                throw SyncException.Integrity("附件哈希不符，已隔离不入本地: $key")
            }
            replica.putBlob(plain)
            return
        }
        // 大附件：流式解密到临时文件（世代回退时丢弃重开），
        // 密文摘要与索引登记核对后流式存入本地并校验明文哈希。
        val temp = java.io.File.createTempFile("daytrace-blob-", ".tmp")
        try {
            var cipherDigestHex: String? = null
            val keys = listOfNotNull(dataKeyCopy, previousDataKeyCopy)
            var lastFailure: SyncCrypto.SyncCryptoException? = null
            var decrypted = false
            for (keyMaterial in keys) {
                val cipherDigest = java.security.MessageDigest.getInstance("SHA-256")
                try {
                    val raw = streaming.openStream(key)
                        ?: throw SyncException.Transient("远端缺少附件本体: $key")
                    raw.use { input ->
                        val tee = TeeInputStream(input, cipherDigest)
                        java.io.FileOutputStream(temp).use { fileOut ->
                            decryptBlobStreamWithKey(keyMaterial, key, tee) { plain ->
                                fileOut.write(plain)
                            }
                        }
                    }
                    cipherDigestHex =
                        cipherDigest.digest().joinToString("") { "%02x".format(it) }
                    decrypted = true
                    break
                } catch (e: SyncCrypto.SyncCryptoException) {
                    lastFailure = e
                    temp.delete()
                    temp.createNewFile()
                }
            }
            if (!decrypted) {
                throw SyncException.Integrity(
                    "附件认证失败，已隔离: $key", lastFailure
                )
            }
            if (ref != null && cipherDigestHex != ref.objectDigest) {
                throw SyncException.Integrity("附件对象摘要与索引不一致，已隔离: $key")
            }
            java.io.FileInputStream(temp).use { input ->
                replica.putBlobStream(input, expectedHash)
            }
        } finally {
            temp.delete()
        }
    }

    /**
     * 旧无后缀文件迁移到可读命名（0.2.12，仅明文）：同步成功后
     * list blobs/ 与 changes/，旧式键（blobs/<64hex>、
     * changes/<id>.sync）复制到新键、读回校验一致后才删旧键，
     * 有界并发 4。任一失败保留旧文件、不阻断本轮同步成功状态、
     * 不写标记，下轮重试；中途崩溃重跑幂等（新键已存在校验
     * 一致后删旧）。索引与登记摘要不动：照片内容不变摘要不变，
     * 日记 .md 内嵌原 codec，摘要等价见 [changeDigestMatches]。
     *
     * 标记按空间命中直接跳过 list：无变化与日常增量同步请求数
     * 不增，不因索引世代推进反复全量列目录。旧设备后来写入的
     * 旧式文件仍可被回退读取，下次换空间/新设备时再迁移。
     */
    private fun migrateReadableNames(adapter: SyncAdapter, counters: Counters) {
        if (!readablePlain) return
        val spaceId = counters.lastSpaceId ?: return
        val mark = spaceId
        if (replica.readableMigrationMark()?.substringBefore(':') == mark) return
        var migrationPending = false
        try {
            val blobMetas = adapter.list(BLOB_PREFIX)
            val changeMetas = adapter.list(CHANGE_PREFIX)
            // 照片先迁：日记 .md 里的照片链接按迁移后对象名写。
            val objectIdByHash = mutableMapOf<String, String>()
            blobMetas.forEach { meta ->
                val name = meta.key.removePrefix(BLOB_PREFIX)
                val hash = name.substringBefore('.')
                if (isSha256Hex(hash) && '.' in name) {
                    objectIdByHash[hash] = name
                }
            }
            val allOldBlobs = blobMetas.map { it.key }.filter {
                isSha256Hex(it.removePrefix(BLOB_PREFIX))
            }
            val oldBlobs = allOldBlobs.take(migrationBatchLimit)
            if (allOldBlobs.size > oldBlobs.size) {
                migrationPending = true
                counters.backgroundPending = true
                counters.remaining += allOldBlobs.size - oldBlobs.size
            }
            val migratedHashes = parallelMap(oldBlobs, limit = 4) { oldKey ->
                migrateOldBlob(adapter, oldKey)
            }
            migratedHashes.forEach { (hash, objectId) ->
                if (objectId != null) objectIdByHash[hash] = objectId
            }
            if (migratedHashes.any { it.second == null }) return
            val allOldChanges = changeMetas.map { it.key }.filter {
                it.endsWith(CHANGE_SUFFIX)
            }
            val oldChanges = allOldChanges.take(
                if (migrationBatchLimit >= Int.MAX_VALUE / 2) Int.MAX_VALUE
                else migrationBatchLimit * 2
            )
            if (allOldChanges.size > oldChanges.size) {
                migrationPending = true
                counters.backgroundPending = true
                counters.remaining += allOldChanges.size - oldChanges.size
            }
            val results = parallelMap(oldChanges, limit = 4) { oldKey ->
                migrateOldChange(adapter, oldKey, objectIdByHash)
            }
            if (results.any { !it }) return
            if (migrationPending) return
            replica.recordReadableMigrationMark(mark)
        } catch (_: Exception) {
            // 迁移失败不丢数据、不改同步结果；标记未写，下轮重试。
        }
    }

    /**
     * 迁移一张旧照片：读回校验内容哈希与旧键一致、嗅探扩展名，
     * putIfAbsent 到新键并读回校验摘要一致后删旧键。
     * @return 哈希 to 新对象名；失败返回 哈希 to null 且旧文件保留。
     */
    private fun migrateOldBlob(
        adapter: SyncAdapter,
        oldKey: String
    ): Pair<String, String?> {
        val hash = oldKey.removePrefix(BLOB_PREFIX)
        // 流式渠道（OneDrive 大图）：落临时文件边读边校验，
        // 不把整张原图载入内存；读回校验新键后才删旧键。
        val streaming = adapter as? StreamingSyncAdapter
        if (streaming != null && streamPlain(adapter)) {
            val temp = java.io.File.createTempFile("daytrace-migrate-", ".tmp")
            try {
                val input = streaming.openStream(oldKey) ?: return hash to null
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                val head = ByteArray(12)
                var headFilled = 0
                var size = 0L
                input.use { stream ->
                    java.io.FileOutputStream(temp).use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = stream.read(buffer)
                            if (read < 0) break
                            digest.update(buffer, 0, read)
                            if (headFilled < head.size) {
                                val take = minOf(read, head.size - headFilled)
                                buffer.copyInto(head, headFilled, 0, take)
                                headFilled += take
                            }
                            out.write(buffer, 0, read)
                            size += read
                        }
                    }
                }
                val actual = digest.digest()
                    .joinToString("") { "%02x".format(it) }
                if (actual != hash) return hash to null
                val ext = sniffPhotoExtension(head.copyOf(headFilled))
                val newKey = blobKey(hash, ext)
                putStreamIfAbsentVerified(
                    adapter, newKey, size,
                    openInput = { java.io.FileInputStream(temp) }
                ) { readBlobObjectVerified(adapter, newKey, hash).first }
                adapter.delete(oldKey)
                return hash to "$hash.$ext"
            } catch (_: Exception) {
                return hash to null
            } finally {
                temp.delete()
            }
        }
        return try {
            val stored = adapter.get(oldKey) ?: return hash to null
            if (sha256Hex(stored.bytes) != hash) return hash to null
            val ext = sniffPhotoExtension(
                stored.bytes.copyOf(minOf(12, stored.bytes.size))
            )
            val newKey = blobKey(hash, ext)
            checkObjectSize(adapter, stored.bytes.size)
            putIfAbsentVerified(adapter, newKey, stored.bytes) { existing ->
                if (sha256Hex(existing) != hash) {
                    throw SyncException.Integrity("迁移目标内容不一致: $newKey")
                }
            }
            // 新键已确认是同一内容，才删旧键；删失败下轮重跑收尾。
            adapter.delete(oldKey)
            hash to "$hash.$ext"
        } catch (_: Exception) {
            hash to null
        }
    }

    /**
     * 迁移一条旧变更：解码旧 codec、生成 .md（内嵌原 codec）、
     * putIfAbsent 并读回校验解码一致且内嵌摘要等于旧对象摘要
     * 后删旧 .sync。旧内容解不出（损坏/异物）保留原文件不删。
     */
    private fun migrateOldChange(
        adapter: SyncAdapter,
        oldKey: String,
        objectIdByHash: Map<String, String>
    ): Boolean = try {
        val changeId = oldKey.removePrefix(CHANGE_PREFIX)
            .removeSuffix(CHANGE_SUFFIX)
        val stored = adapter.get(oldKey)
        if (stored == null) {
            true // 已被并发迁移删掉，视为完成
        } else {
            val change = SyncCodec.decodeChange(
                String(stored.bytes, StandardCharsets.UTF_8)
            )
            if (change.changeId != changeId) {
                false
            } else {
                val markdown = SyncCodec.encodeChangeMarkdown(
                    change, objectIdByHash
                ).toByteArray(StandardCharsets.UTF_8)
                checkObjectSize(adapter, markdown.size)
                putIfAbsentVerified(
                    adapter, markdownChangeKey(changeId), markdown
                ) { existing ->
                    val decoded = SyncCodec.decodeChange(
                        String(existing, StandardCharsets.UTF_8)
                    )
                    if (decoded != change ||
                        !changeDigestMatches(existing, sha256Hex(stored.bytes))
                    ) {
                        throw SyncException.Integrity(
                            "迁移目标内容不一致: $changeId"
                        )
                    }
                }
                adapter.delete(oldKey)
                true
            }
        }
    } catch (_: Exception) {
        false
    }

    // ---- 设备确认与墓碑远端回收 ----

    /** 尽力写设备确认（已应用索引世代）；失败只推迟墓碑回收。 */
    private fun writeDeviceAck(adapter: SyncAdapter, spaceId: String, generation: Long) {
        if (generation <= 0L) return
        try {
            val key = deviceKey(replica.deviceId)
            val existing = adapter.get(key)
            if (existing != null) {
                val ack = try {
                    SyncIndexCodec.decodeAck(
                        String(inverseBytes(key, existing.bytes), StandardCharsets.UTF_8)
                    )
                } catch (_: SyncException) {
                    null
                }
                if (ack != null && ack.spaceId == spaceId &&
                    ack.indexGeneration >= generation
                ) {
                    return
                }
            }
            val ack = DeviceAck(
                spaceId = spaceId,
                deviceId = replica.deviceId,
                indexGeneration = generation,
                wallTimeEpochMilli = System.currentTimeMillis()
            )
            val bytes = transformBytes(
                key,
                SyncIndexCodec.encodeAck(ack).toByteArray(StandardCharsets.UTF_8)
            )
            checkObjectSize(adapter, bytes.size)
            adapter.putConditional(
                key,
                bytes,
                existing?.let { sha256Hex(it.bytes) }
            )
        } catch (_: SyncException) {
            // 确认记录不是数据路径，失败不影响同步结果。
        }
    }

    /**
     * 显式墓碑远端回收：把满足条件的墓碑条目移出索引、留下删除注册
     * 记录，再删除其变更对象。引擎永不自动调用本方法。
     *
     * 可靠性门禁（任一不满足抛 [SyncException.Permanent] 且不写远端）：
     * - 写前预检全部通过（空间/协议/加密/索引/回滚）；
     * - 设备确认注册表与 [knownDeviceIds] 恰好一致（有未知设备或
     *   已知设备从未确认都拒绝）；
     * - 每台已知设备的确认世代不低于墓碑条目入索引世代；
     * - 本地 [SyncReplica.canCollectTombstone] 双条件（全员确认 +
     *   保留期）满足且无冲突。
     * 附件本体不回收（引用关系跨版本复杂，保留待独立巡检），
     * 删除对象失败留待删日志，下次调用续删孤儿。
     *
     * @return 本次回收的实体 ID 列表。
     */
    @Synchronized
    fun garbageCollectRemote(
        adapter: SyncAdapter,
        knownDeviceIds: Set<String>,
        nowEpochMilli: Long = System.currentTimeMillis(),
        retentionMillis: Long = SyncReplica.DEFAULT_TOMBSTONE_RETENTION_MILLIS
    ): List<String> {
        checkNotRunning()
        requirePushCapability(adapter)
        if (knownDeviceIds.isEmpty()) {
            throw SyncException.Permanent("已知设备集合为空，设备确认不可靠，拒绝远端回收")
        }
        // 先续删上次未删完的孤儿对象（索引已不引用它们）。
        val pendingDeletions = replica.pendingObjectDeletions()
        if (pendingDeletions.isNotEmpty()) {
            val deleted = mutableListOf<String>()
            for (key in pendingDeletions) {
                try {
                    adapter.delete(key)
                    deleted += key
                } catch (_: SyncException) {
                    // 留待下次续删。
                }
            }
            replica.clearObjectDeletions(deleted)
        }

        val pre = preflight(adapter, forWrite = true)
        val index = pre.index
            ?: throw SyncException.Permanent("远端索引不存在，拒绝远端回收")
        val headDigest = pre.indexHeadDigest
            ?: throw SyncException.Permanent("远端索引不存在，拒绝远端回收")

        // 设备确认注册表完整性：分页列举全部设备确认记录。
        val acks = mutableMapOf<String, DeviceAck>()
        var cursor: String? = null
        do {
            val page = adapter.listPage(DEVICE_PREFIX, cursor, indexPageSize)
            for (meta in page.metas) {
                val stored = adapter.get(meta.key)
                    ?: throw SyncException.Permanent(
                        "设备确认记录读取不到，注册表不可靠，拒绝远端回收: ${meta.key}"
                    )
                val ack = try {
                    SyncIndexCodec.decodeAck(
                        String(inverseBytes(meta.key, stored.bytes), StandardCharsets.UTF_8)
                    )
                } catch (e: SyncException) {
                    throw SyncException.Permanent(
                        "设备确认记录损坏，注册表不可靠，拒绝远端回收: ${meta.key}"
                    )
                }
                if (ack.spaceId != pre.meta.spaceId ||
                    meta.key != deviceKey(ack.deviceId)
                ) {
                    throw SyncException.Permanent(
                        "设备确认记录与空间/设备不一致，拒绝远端回收: ${meta.key}"
                    )
                }
                acks[ack.deviceId] = ack
            }
            cursor = page.nextCursor
        } while (cursor != null)
        if (acks.keys != knownDeviceIds) {
            throw SyncException.Permanent(
                "设备确认注册表与已知设备集合不一致，拒绝远端回收"
            )
        }

        val candidates = replica.records()
            .filter { it.isTombstone }
            .filter {
                replica.canCollectTombstone(
                    it.entityId, knownDeviceIds, nowEpochMilli, retentionMillis
                )
            }
            .filter { record ->
                val tombstoneEntry = pre.allEntries.firstOrNull {
                    it.changeId == record.lastChangeId
                } ?: return@filter false
                acks.values.all { it.indexGeneration >= tombstoneEntry.addedGeneration }
            }
        if (candidates.isEmpty()) return emptyList()

        val candidateEntityIds = candidates.map { it.entityId }.toSet()
        // 检查点内条目不可变、无法移除：墓碑注册记录进索引头后，
        // 检查点中的旧条目靠注册表拦截复活，变更对象照常删除。
        val removedEntries = pre.allEntries.filter { it.entityId in candidateEntityIds }
        // 删对象清单先落日志：CAS 后崩溃也能续删孤儿。
        replica.journalObjectDeletions(removedEntries.flatMap {
            listOf(changeKey(it.changeId), markdownChangeKey(it.changeId))
        })
        val committed = casIndex(
            adapter, pre.meta, index, headDigest,
            commitChangeIds = candidates.map { it.lastChangeId },
            initialCheckpointEntries = pre.checkpointEntries
        ) { base, _ ->
            val baseIndex = base ?: index
            nextIndex(
                spaceId = pre.meta.spaceId,
                base = baseIndex,
                entries = baseIndex.entries.filter {
                    it.entityId !in candidateEntityIds
                },
                collectedTombstones = mergeCollected(
                    baseIndex.collectedTombstones,
                    candidates
                )
            )
        }
        replica.updateIndexAnchor(IndexAnchor.of(committed.first, committed.second))
        replica.collectTombstones(knownDeviceIds, nowEpochMilli, retentionMillis)
        replica.clearPendingCommit()
        val deleted = mutableListOf<String>()
        for (entry in removedEntries) {
            // .md 与旧 .sync 两键都删，迁移前后都干净。
            for (key in listOf(
                changeKey(entry.changeId), markdownChangeKey(entry.changeId)
            )) {
                try {
                    adapter.delete(key)
                    deleted += key
                } catch (_: SyncException) {
                    // 孤儿对象不被索引引用，下次回收续删。
                }
            }
        }
        replica.clearObjectDeletions(deleted)
        return candidates.map { it.entityId }
    }

    /**
     * 显式索引检查点压缩：把 seq 不大于 [throughSeq] 的历史条目
     * 移入不可变检查点对象，索引头只保留其后条目 + 检查点登记
     * （序号/摘要/条目数）。墓碑注册记录恒保留在索引头，压缩不
     * 触碰版本关系、防回滚锚点与墓碑；条目只是搬移，合并视图
     * 不变。引擎永不自动调用，调用方按历史规模决定时机。
     *
     * 中断安全：检查点对象先以 putIfAbsent 写入（同序号同内容
     * 幂等，同序号异内容隔离），再 CAS 推进索引头；CAS 前中断
     * 只是多一个未引用孤儿对象，重跑收敛。旧检查点对象在新头
     * 提交后尽力删除，失败留孤儿不影响正确性。
     *
     * @return 本次压缩进检查点的条目数；无可压缩条目返回 0。
     */
    @Synchronized
    fun compactIndex(adapter: SyncAdapter, throughSeq: Long): Int {
        checkNotRunning()
        requirePushCapability(adapter)
        require(throughSeq >= 1) { "throughSeq 必须为正数" }
        val pre = preflight(adapter, forWrite = true)
        val index = pre.index
            ?: throw SyncException.Permanent("远端索引不存在，拒绝压缩")
        val headDigest = pre.indexHeadDigest
            ?: throw SyncException.Permanent("远端索引不存在，拒绝压缩")
        if (throughSeq <= index.checkpointSeq) return 0
        val merged = pre.allEntries
        val toCheckpoint = merged.filter { it.seq <= throughSeq }
        if (toCheckpoint.isEmpty()) return 0
        val effectiveThrough = toCheckpoint.maxOf { it.seq }
        val checkpoint = IndexCheckpoint(
            spaceId = pre.meta.spaceId,
            protocolVersion = SyncChange.CURRENT_PROTOCOL_VERSION,
            throughSeq = effectiveThrough,
            entries = toCheckpoint
        )
        val checkpointKey = checkpointKey(effectiveThrough)
        val checkpointBytes = transformBytes(
            checkpointKey,
            SyncIndexCompression.pack(SyncIndexCodec.encodeCheckpoint(checkpoint))
        )
        checkObjectSize(adapter, checkpointBytes.size)
        replica.journalPrepared(
            PreparedObject(
                checkpointKey, sha256Hex(checkpointBytes),
                checkpointBytes.size.toLong()
            )
        )
        putIfAbsentVerified(adapter, checkpointKey, checkpointBytes) { stored ->
            val decoded = SyncIndexCodec.decodeCheckpoint(
                SyncIndexCompression.unpack(inverseBytes(checkpointKey, stored))
            )
            if (decoded != checkpoint) {
                throw SyncException.Integrity(
                    "同序号检查点内容不一致，已隔离: $checkpointKey"
                )
            }
        }
        val oldCheckpointSeq = index.checkpointSeq
        val committed = casIndex(
            adapter, pre.meta, index, headDigest,
            commitChangeIds = listOf("-index-compact-"),
            initialCheckpointEntries = pre.checkpointEntries
        ) { base, baseCheckpointEntries ->
            val baseIndex = base ?: index
            val baseMerged = (baseCheckpointEntries + baseIndex.entries)
                .sortedBy { it.seq }
            val baseToCheckpoint = baseMerged.filter { it.seq <= effectiveThrough }
            if (baseToCheckpoint.map { it.changeId } !=
                toCheckpoint.map { it.changeId }
            ) {
                // 竞争期间历史已变化：放弃本次压缩，调用方重跑。
                throw SyncException.Transient("压缩期间索引已变化，请重跑压缩")
            }
            nextIndex(
                spaceId = pre.meta.spaceId,
                base = baseIndex,
                entries = baseMerged.filter { it.seq > effectiveThrough },
                collectedTombstones = baseIndex.collectedTombstones,
                checkpointSeq = effectiveThrough,
                checkpointDigest = checkpoint.plainDigest,
                checkpointEntryCount = toCheckpoint.size
            )
        }
        replica.updateIndexAnchor(IndexAnchor.of(committed.first, committed.second))
        replica.clearPrepared(listOf(checkpointKey))
        replica.clearPendingCommit()
        if (oldCheckpointSeq in 1 until effectiveThrough) {
            runCatching { adapter.delete(checkpointKey(oldCheckpointSeq)) }
        }
        return toCheckpoint.size
    }

    /**
     * 显式远端重加密（密钥轮换后）：把索引引用全部变更/附件对象
     * 以当前世代密钥重新加密，附件改到新世代 objectId，索引以
     * 新世代 CAS 推进并更新条目摘要（锚点凭世代推进容忍摘要
     * 变化）。检查点对象同步重加密（明文不变、摘要登记不变）。
     *
     * 中断窗口：对象先逐个覆盖、索引最后推进；窗口内其他设备
     * 拉取会因摘要不一致暂停（不丢数据），本方法重跑幂等收敛
     * 后恢复。旧附件对象在索引提交后尽力删除。
     * 前置：本机须同时持有当前与上一世代密钥（或对象已是当前
     * 世代）；缺旧密钥时旧对象解密失败整轮中止、不写索引。
     *
     * @return 重加密的对象数（变更 + 附件 + 检查点）。
     */

    /**
     * 旧版加密空间转明文（0.2.5）：变更/附件/检查点/索引逐个转换，
     * 索引 CAS 推进（keyEpoch+1 使本地锚点接受摘要变化），最后把
     * 元数据改为 none-v1。中断可重跑：已明文对象直接识别复用，
     * 索引已推进但元数据未改时也能收敛。无可用旧密钥且对象仍为
     * 密文时抛 Permanent（文案含“旧手机”供上层提示），不写远端、
     * 不作废旧数据。仅明文引擎可调用。
     * @return 转换的对象数（变更+附件+检查点）；已是明文返回 0。
     */
    @Synchronized
    fun convertEncryptedRemoteToPlaintext(
        adapter: SyncAdapter,
        legacyKeys: List<ByteArray>
    ): Int {
        checkNotRunning()
        requirePushCapability(adapter)
        check(dataKeyCopy == null) { "明文引擎才能转换旧空间" }
        val metaObject = adapter.get(META_KEY) ?: return 0
        val meta = SyncIndexCodec.decodeMeta(
            String(metaObject.bytes, StandardCharsets.UTF_8)
        )
        if (meta.encryptionConfig == ENCRYPTION_NONE) return 0
        if (meta.protocolVersion > SyncChange.CURRENT_PROTOCOL_VERSION) {
            throw SyncException.Permanent("同步数据版本过新，请升级应用后重试")
        }
        if (expectedSpaceId != null && meta.spaceId != expectedSpaceId) {
            throw SyncException.Permanent("网盘里是另一份同步数据，拒绝覆盖")
        }
        val bound = replica.boundSpaceId()
        if (bound != null && bound != meta.spaceId) {
            throw SyncException.Permanent("网盘里是另一份同步数据，拒绝覆盖")
        }
        val legacyKey = legacyKeys.firstOrNull { key ->
            key.size == SyncCrypto.DATA_KEY_BYTES &&
                meta.encryptionConfig == "aes256gcm-v1:" +
                    SyncCrypto.spaceFingerprint(key, meta.spaceId)
        }
        val indexObject = adapter.get(INDEX_KEY)
        if (indexObject == null) {
            // 只有元数据、尚无索引：能读旧空间才改明文，否则如实提示。
            if (legacyKey == null) throw SyncException.Permanent(
                "请先在旧手机上同步一次，再用这台手机登录同一网盘"
            )
            replica.bindSpace(meta.spaceId)
            writePlainMeta(adapter, meta, metaObject.bytes)
            return 0
        }
        fun decodeMaybeEncrypted(key: String, bytes: ByteArray): ByteArray {
            // 先试明文（中断重跑时对象可能已转换，含 gzip 索引），
            // 再试旧密钥（解密后同样可能是 gzip）。
            if (SyncIndexCompression.isGzip(bytes)) {
                return SyncIndexCompression.unpack(bytes)
                    .toByteArray(StandardCharsets.UTF_8)
            }
            val text = String(bytes, StandardCharsets.UTF_8)
            if (text.startsWith("DT-SYNC-")) return bytes
            if (legacyKey == null) throw SyncException.Permanent(
                "请先在旧手机上同步一次，再用这台手机登录同一网盘"
            )
            val plain = try {
                SyncCrypto.decrypt(legacyKey, bytes, key)
            } catch (e: Exception) {
                throw SyncException.Permanent(
                    "请先在旧手机上同步一次，再用这台手机登录同一网盘", e
                )
            }
            return if (SyncIndexCompression.isGzip(plain)) {
                SyncIndexCompression.unpack(plain)
                    .toByteArray(StandardCharsets.UTF_8)
            } else {
                plain
            }
        }
        val index = SyncIndexCodec.decodeIndex(
            String(decodeMaybeEncrypted(INDEX_KEY, indexObject.bytes), StandardCharsets.UTF_8)
        )
        if (index.spaceId != meta.spaceId) {
            throw SyncException.Integrity("同步数据不一致，已停止同步")
        }
        var checkpointEntries: List<IndexEntry> = emptyList()
        if (index.checkpointSeq > 0L) {
            val key = checkpointKey(index.checkpointSeq)
            val stored = adapter.get(key)
                ?: throw SyncException.Integrity("同步数据不完整，已停止同步")
            val checkpoint = SyncIndexCodec.decodeCheckpoint(
                String(decodeMaybeEncrypted(key, stored.bytes), StandardCharsets.UTF_8)
            )
            if (checkpoint.spaceId != meta.spaceId ||
                checkpoint.throughSeq != index.checkpointSeq ||
                checkpoint.entries.size != index.checkpointEntryCount
            ) throw SyncException.Integrity("同步数据不一致，已停止同步")
            // 摘要不一致只允许出现在转换中断窗口（检查点已重写、
            // 索引未推进）；此时条目应已是明文摘要，后续重写收敛。
            checkpointEntries = checkpoint.entries
        }
        // 本地锚点校验：世代/条目不得倒退；摘要变化仅在 keyEpoch
        // 已推进（转换已提交索引）时容忍。
        replica.indexAnchor()?.let { anchor ->
            if (index.generation < anchor.generation ||
                index.checkpointSeq < anchor.checkpointSeq
            ) throw SyncException.Integrity("同步数据疑似回滚，已停止同步")
            val merged = (checkpointEntries + index.entries).associateBy { it.changeId }
            val collected = index.collectedTombstones.map { it.entityId }.toSet()
            for ((changeId, anchorEntry) in anchor.entries) {
                val entry = merged[changeId]
                if (entry == null) {
                    if (anchorEntry.entityId !in collected) {
                        throw SyncException.Integrity("同步数据疑似回滚，已停止同步")
                    }
                } else if (entry.objectDigest != anchorEntry.objectDigest &&
                    index.keyEpoch <= anchor.keyEpoch
                ) throw SyncException.Integrity("同步数据疑似回滚，已停止同步")
            }
        }
        replica.bindSpace(meta.spaceId)
        val allEntries = (checkpointEntries + index.entries).sortedBy { it.seq }
        val total = allEntries.size + allEntries.sumOf { it.blobs.size } +
            (if (index.checkpointSeq > 0L) 1 else 0) + 2
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        reportProgress(SyncProgressStage.CONVERTING, 0, total)
        val oldBlobKeys = java.util.Collections.synchronizedList(mutableListOf<String>())
        val converted = parallelMap(allEntries) { entry ->
            val newBlobs = entry.blobs.map { ref ->
                val oldKey = BLOB_PREFIX + ref.objectId
                val stored = adapter.get(oldKey)
                    ?: throw SyncException.Transient("网盘缺少附件，请稍后重试")
                val plain: ByteArray
                val plainHash: String
                if (isSha256Hex(ref.objectId) &&
                    sha256Hex(stored.bytes) == ref.objectId
                ) {
                    plain = stored.bytes
                    plainHash = ref.objectId
                } else {
                    if (legacyKey == null) throw SyncException.Permanent(
                        "请先在旧手机上同步一次，再用这台手机登录同一网盘"
                    )
                    plain = try {
                        decryptBlobWith(legacyKey, oldKey, stored.bytes)
                    } catch (e: Exception) {
                        throw SyncException.Permanent(
                            "请先在旧手机上同步一次，再用这台手机登录同一网盘", e
                        )
                    }
                    plainHash = sha256Hex(plain)
                    val expectedId = SyncCrypto.blobObjectId(
                        legacyKey, meta.spaceId, plainHash
                    )
                    if (expectedId != ref.objectId) {
                        throw SyncException.Integrity("附件与同步记录不一致，已停止同步")
                    }
                }
                val newKey = blobKey(plainHash)
                checkObjectSize(adapter, plain.size)
                val digest = putIfAbsentVerified(adapter, newKey, plain) { existing ->
                    if (sha256Hex(existing) != plainHash) {
                        throw SyncException.Integrity("附件与同步记录不一致，已停止同步")
                    }
                }
                if (newKey != oldKey) oldBlobKeys += oldKey
                reportProgress(
                    SyncProgressStage.CONVERTING, done.incrementAndGet(), total
                )
                BlobRef(plainHash, digest, plain.size.toLong())
            }
            val changeKey = changeKey(entry.changeId)
            val storedChange = adapter.get(changeKey)
                ?: throw SyncException.Transient("网盘缺少同步记录，请稍后重试")
            val plainChange = decodeMaybeEncrypted(changeKey, storedChange.bytes)
            val change = SyncCodec.decodeChange(
                String(plainChange, StandardCharsets.UTF_8)
            )
            if (change.changeId != entry.changeId ||
                change.entityId != entry.entityId || change.kind != entry.kind
            ) throw SyncException.Integrity("同步记录不一致，已停止同步")
            val plainBytes = SyncCodec.encodeChange(change)
                .toByteArray(StandardCharsets.UTF_8)
            val finalBytes: ByteArray
            if (storedChange.bytes.contentEquals(plainBytes)) {
                finalBytes = plainBytes
            } else {
                checkObjectSize(adapter, plainBytes.size)
                val written = adapter.putConditional(
                    changeKey, plainBytes, sha256Hex(storedChange.bytes)
                )
                finalBytes = if (written != null) plainBytes else {
                    val latest = adapter.get(changeKey)
                        ?: throw SyncException.Transient("同步记录更新竞争，请重试")
                    val latestPlain = decodeMaybeEncrypted(changeKey, latest.bytes)
                    val latestChange = SyncCodec.decodeChange(
                        String(latestPlain, StandardCharsets.UTF_8)
                    )
                    if (latestChange != change) {
                        throw SyncException.Integrity("同步记录不一致，已停止同步")
                    }
                    if (latest.bytes.contentEquals(plainBytes)) plainBytes
                    else throw SyncException.Transient("同步记录更新竞争，请重试")
                }
            }
            reportProgress(
                SyncProgressStage.CONVERTING, done.incrementAndGet(), total
            )
            entry.copy(
                objectDigest = sha256Hex(finalBytes),
                sizeBytes = finalBytes.size.toLong(),
                blobs = newBlobs
            )
        }
        val newById = converted.associateBy { it.changeId }
        var newCheckpointDigest: String? = null
        if (index.checkpointSeq > 0L) {
            val newCheckpoint = IndexCheckpoint(
                spaceId = meta.spaceId,
                protocolVersion = SyncChange.CURRENT_PROTOCOL_VERSION,
                throughSeq = index.checkpointSeq,
                entries = checkpointEntries.map { newById[it.changeId] ?: it }
            )
            newCheckpointDigest = newCheckpoint.plainDigest
            val key = checkpointKey(index.checkpointSeq)
            val bytes = SyncIndexCompression.pack(
                SyncIndexCodec.encodeCheckpoint(newCheckpoint)
            )
            checkObjectSize(adapter, bytes.size)
            val existing = adapter.get(key)
                ?: throw SyncException.Integrity("同步数据不完整，已停止同步")
            if (!existing.bytes.contentEquals(bytes) &&
                adapter.putConditional(key, bytes, sha256Hex(existing.bytes)) == null
            ) {
                val latest = adapter.get(key)
                    ?: throw SyncException.Transient("同步数据更新竞争，请重试")
                if (!latest.bytes.contentEquals(bytes)) {
                    throw SyncException.Transient("同步数据更新竞争，请重试")
                }
            }
            reportProgress(
                SyncProgressStage.CONVERTING, done.incrementAndGet(), total
            )
        }
        val committed = casIndex(
            adapter, meta, index, sha256Hex(indexObject.bytes),
            commitChangeIds = listOf("-index-plaintext-"),
            initialCheckpointEntries = checkpointEntries
        ) { base, _ ->
            val baseIndex = base ?: index
            if (baseIndex.generation != index.generation) {
                throw SyncException.Transient("同步数据已变化，请重试")
            }
            SyncIndex(
                spaceId = meta.spaceId,
                protocolVersion = SyncChange.CURRENT_PROTOCOL_VERSION,
                generation = baseIndex.generation + 1L,
                parentDigest = baseIndex.plainDigest,
                nextSeq = baseIndex.nextSeq,
                entries = baseIndex.entries.map { newById[it.changeId] ?: it },
                collectedTombstones = baseIndex.collectedTombstones,
                keyEpoch = baseIndex.keyEpoch + 1L,
                checkpointSeq = baseIndex.checkpointSeq,
                checkpointDigest = newCheckpointDigest,
                checkpointEntryCount = baseIndex.checkpointEntryCount
            )
        }
        replica.batchPersist {
            replica.updateIndexAnchor(IndexAnchor.of(committed.first, committed.second))
            converted.forEach { replica.replaceRemoteDigest(it.changeId, it.objectDigest) }
            replica.clearPendingCommit()
        }
        reportProgress(SyncProgressStage.CONVERTING, done.incrementAndGet(), total)
        writePlainMeta(adapter, meta, metaObject.bytes)
        reportProgress(SyncProgressStage.CONVERTING, total, total)
        // 清理旧附件与旧设备确认/钥匙对象：尽力而为，失败不影响同步。
        oldBlobKeys.distinct().forEach { key ->
            runCatching { adapter.delete(key) }
        }
        runCatching {
            adapter.list(DEVICE_PREFIX).forEach { meta ->
                runCatching { adapter.delete(meta.key) }
            }
        }
        runCatching { adapter.delete("meta/key.sync") }
        return converted.size + converted.sumOf { it.blobs.size } +
            (if (index.checkpointSeq > 0L) 1 else 0)
    }

    /** 元数据改明文配置（条件写；竞争时读回确认已是明文即成功）。 */
    private fun writePlainMeta(adapter: SyncAdapter, meta: SpaceMeta, currentBytes: ByteArray) {
        val plainMeta = meta.copy(encryptionConfig = ENCRYPTION_NONE)
        val bytes = SyncIndexCodec.encodeMeta(plainMeta)
            .toByteArray(StandardCharsets.UTF_8)
        checkObjectSize(adapter, bytes.size)
        if (adapter.putConditional(META_KEY, bytes, sha256Hex(currentBytes)) != null) return
        val latest = adapter.get(META_KEY)
            ?: throw SyncException.Transient("同步数据更新竞争，请重试")
        val latestMeta = SyncIndexCodec.decodeMeta(
            String(latest.bytes, StandardCharsets.UTF_8)
        )
        if (latestMeta.spaceId != meta.spaceId ||
            latestMeta.encryptionConfig != ENCRYPTION_NONE
        ) throw SyncException.Transient("同步数据更新竞争，请重试")
    }

    @Synchronized
    fun reencryptRemote(adapter: SyncAdapter): Int {
        checkNotRunning()
        requirePushCapability(adapter)
        val currentKey = dataKeyCopy
            ?: throw SyncException.Permanent("未加密模式无需重加密")
        // 重跑容忍检查点摘要暂时不一致（上次中断在检查点重写与
        // 索引推进之间）；普通同步路径仍严格校验并暂停。
        val pre = preflight(
            adapter, forWrite = true, tolerateCheckpointDigestMismatch = true
        )
        val index = pre.index
            ?: throw SyncException.Permanent("远端索引不存在，拒绝重加密")
        val headDigest = pre.indexHeadDigest
            ?: throw SyncException.Permanent("远端索引不存在，拒绝重加密")
        var reencrypted = 0
        val newEntryById = mutableMapOf<String, IndexEntry>()
        val oldBlobKeys = mutableListOf<String>()
        for (entry in pre.allEntries) {
            // 附件：解密校验明文哈希后以新 objectId 重新上传。
            val newBlobRefs = mutableListOf<BlobRef>()
            for (ref in entry.blobs) {
                val oldKey = BLOB_PREFIX + ref.objectId
                val stored = adapter.get(oldKey)
                    ?: throw SyncException.Transient("远端缺少附件本体: $oldKey")
                val plain = inverseBlobBytes(oldKey, stored.bytes)
                val plainHash = sha256Hex(plain)
                val newObjectId = SyncCrypto.blobObjectId(
                    currentKey, pre.meta.spaceId, plainHash
                )
                val newKey = BLOB_PREFIX + newObjectId
                val newBytes = if (plain.size > CHUNKED_BLOB_THRESHOLD_BYTES) {
                    SyncChunkedCrypto.encrypt(currentKey, plain, newKey)
                } else {
                    SyncCrypto.encrypt(currentKey, plain, newKey)
                }
                SyncCrypto.wipe(plain)
                checkObjectSize(adapter, newBytes.size)
                val digest = putIfAbsentVerified(adapter, newKey, newBytes) { existing ->
                    verifyBlobObject(newKey, existing, plainHash)
                }
                if (newKey != oldKey) oldBlobKeys += oldKey
                newBlobRefs += BlobRef(
                    newObjectId, digest,
                    adapter.head(newKey)?.sizeBytes ?: newBytes.size.toLong()
                )
                reencrypted++
            }
            // 变更对象：同键覆盖重加密（条件写防并发覆盖）。
            val changeKey = changeKey(entry.changeId)
            val storedChange = adapter.get(changeKey)
                ?: throw SyncException.Transient("远端缺少变更对象: $changeKey")
            val plainChange = inverseBytes(changeKey, storedChange.bytes)
            val newChangeBytes = SyncCrypto.encrypt(currentKey, plainChange, changeKey)
            checkObjectSize(adapter, newChangeBytes.size)
            val written = adapter.putConditional(
                changeKey, newChangeBytes, sha256Hex(storedChange.bytes)
            )
            if (written == null) {
                val latest = adapter.get(changeKey)
                    ?: throw SyncException.Transient("变更对象条件写竞争后读回失败")
                // 竞争方可能已重加密：能以当前密钥解开即视为完成。
                SyncCrypto.decrypt(currentKey, latest.bytes, changeKey)
                newEntryById[entry.changeId] = entry.copy(
                    objectDigest = sha256Hex(latest.bytes),
                    sizeBytes = latest.bytes.size.toLong(),
                    blobs = newBlobRefs
                )
            } else {
                newEntryById[entry.changeId] = entry.copy(
                    objectDigest = sha256Hex(newChangeBytes),
                    sizeBytes = newChangeBytes.size.toLong(),
                    blobs = newBlobRefs
                )
            }
            reencrypted++
        }
        // 检查点以新条目摘要重写明文并以当前世代加密，先于索引
        // 推进；窗口内普通拉取因摘要不一致暂停，重跑本方法收敛。
        var newCheckpointDigest: String? = null
        if (index.checkpointSeq > 0L) {
            val newCheckpoint = IndexCheckpoint(
                spaceId = pre.meta.spaceId,
                protocolVersion = SyncChange.CURRENT_PROTOCOL_VERSION,
                throughSeq = index.checkpointSeq,
                entries = pre.checkpointEntries.map {
                    newEntryById[it.changeId] ?: it
                }
            )
            newCheckpointDigest = newCheckpoint.plainDigest
            val key = checkpointKey(index.checkpointSeq)
            val bytes = transformBytes(
                key,
                SyncIndexCompression.pack(
                    SyncIndexCodec.encodeCheckpoint(newCheckpoint)
                )
            )
            checkObjectSize(adapter, bytes.size)
            val existing = adapter.get(key)
                ?: throw SyncException.Integrity("检查点对象缺失，暂停重加密")
            if (adapter.putConditional(
                    key, bytes, sha256Hex(existing.bytes)
                ) == null
            ) {
                val latest = adapter.get(key)
                    ?: throw SyncException.Transient("检查点条件写竞争后读回失败")
                val decoded = SyncIndexCodec.decodeCheckpoint(
                    SyncIndexCompression.unpack(inverseBytes(key, latest.bytes))
                )
                if (decoded != newCheckpoint) {
                    throw SyncException.Transient("检查点重写竞争，请重跑重加密")
                }
            }
            reencrypted++
        }
        val committed = casIndex(
            adapter, pre.meta, index, headDigest,
            commitChangeIds = listOf("-index-reencrypt-"),
            initialCheckpointEntries = pre.checkpointEntries
        ) { base, _ ->
            val baseIndex = base ?: index
            if (baseIndex.generation != index.generation) {
                throw SyncException.Transient("重加密期间索引已变化，请重跑重加密")
            }
            nextIndex(
                spaceId = pre.meta.spaceId,
                base = baseIndex,
                entries = baseIndex.entries.map {
                    newEntryById[it.changeId] ?: it
                },
                collectedTombstones = baseIndex.collectedTombstones,
                checkpointSeq = baseIndex.checkpointSeq,
                checkpointDigest = newCheckpointDigest,
                checkpointEntryCount = baseIndex.checkpointEntryCount
            )
        }
        replica.updateIndexAnchor(IndexAnchor.of(committed.first, committed.second))
        replica.clearPendingCommit()
        oldBlobKeys.distinct().forEach { key ->
            runCatching { adapter.delete(key) }
        }
        return reencrypted
    }

    private class Counters {
        var pushed = 0
        var pulled = 0
        var conflicts = 0
        var failures = 0
        val blobsUploaded = java.util.concurrent.atomic.AtomicInteger(0)
        val blobsDownloaded = java.util.concurrent.atomic.AtomicInteger(0)
        var duplicatesSkipped = 0
        var staleSkipped = 0
        var lastSpaceId: String? = null
        var lastIndexGeneration: Long = 0L
        val errors = mutableListOf<String>()
        var problem: SyncProblem? = null
        var backgroundPending = false
        var remaining = 0

        fun recordFailure(e: SyncException) {
            failures++
            errors += "${e.javaClass.simpleName}"
            val next = SyncProblem.from(e)
            // An auth, local or write failure must veto automatic space changes.
            if (problem == null || !next.incompleteRemote) problem = next
        }

        fun toReport(state: SyncState): SyncReport = SyncReport(
            pushed = pushed,
            pulled = pulled,
            conflicts = conflicts,
            failures = failures,
            blobsUploaded = blobsUploaded.get(),
            blobsDownloaded = blobsDownloaded.get(),
            duplicatesSkipped = duplicatesSkipped,
            staleSkipped = staleSkipped,
            state = state,
            errors = errors.toList(), problem = problem,
            backgroundPending = backgroundPending, remaining = remaining
        )
    }

    companion object {
        /** 远端变更对象键前缀。 */
        const val CHANGE_PREFIX: String = "changes/"

        /** 远端附件对象键前缀。 */
        const val BLOB_PREFIX: String = "blobs/"

        /** 远端索引对象键前缀。 */
        const val INDEX_PREFIX: String = "index/"

        /** 远端设备确认对象键前缀。 */
        const val DEVICE_PREFIX: String = "devices/"

        /** 空间元数据对象键。 */
        const val META_KEY: String = "meta/space.sync"

        /** 增量索引头对象键。 */
        const val INDEX_KEY: String = "index/head.sync"

        private const val CHANGE_SUFFIX = ".sync"
        private const val ENCRYPTION_NONE = "none-v1"
        private const val MAX_CAS_ATTEMPTS = 8

        /** 大附件分片加密阈值：超过此大小走分片容器 + 流式传输。 */
        private val DISCARD = object : java.io.OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) = Unit
        }
        private val IDENTITY: ByteTransform = { _, bytes -> bytes }
        const val CHUNKED_BLOB_THRESHOLD_BYTES: Long = 1024L * 1024L

        /** 检查点对象键：只含序号，不泄露内容信息。 */
        fun checkpointKey(throughSeq: Long): String =
            "${INDEX_PREFIX}checkpoint-$throughSeq$CHANGE_SUFFIX"

        /** 变更对象键：只含 changeId，不泄露内容信息。 */
        fun changeKey(changeId: String): String = "$CHANGE_PREFIX$changeId$CHANGE_SUFFIX"

        /** 明文变更对象键（0.2.12）：.md 可在网盘直接预览日记。 */
        fun markdownChangeKey(changeId: String): String = "$CHANGE_PREFIX$changeId.md"

        /**
         * 未加密模式附件对象键：明文哈希寻址去重。
         * 加密模式禁止使用本键，须用 [encryptedBlobKey]。
         */
        fun blobKey(hash: String): String = "$BLOB_PREFIX$hash"

        /** 明文照片对象键（0.2.12）：哈希 + 真实扩展名，网盘可直接预览。 */
        fun blobKey(hash: String, extension: String): String =
            "$BLOB_PREFIX$hash.$extension"

        /**
         * 明文原图候选键（按需下载用）：带扩展名新键优先
         * （迁移后稳态），旧无后缀键兜底（迁移未完成）。
         */
        fun plainBlobCandidateKeys(hash: String): List<String> =
            PHOTO_EXTENSIONS.map { blobKey(hash, it) } + blobKey(hash)

        /** 加密模式附件对象键：HMAC 密钥化标识，不暴露明文哈希。 */
        fun encryptedBlobKey(
            dataKey: ByteArray,
            spaceId: String,
            plaintextHash: String
        ): String = BLOB_PREFIX + SyncCrypto.blobObjectId(dataKey, spaceId, plaintextHash)

        /** 设备确认对象键：只含随机 deviceId。 */
        fun deviceKey(deviceId: String): String = "$DEVICE_PREFIX$deviceId$CHANGE_SUFFIX"

        /** 缩略图预览对象键前缀（仅明文模式）。 */
        const val THUMB_PREFIX: String = "thumbs/"

        /** 缩略图大小上限：480px JPEG 远小于此，超限视为损坏不入本地。 */
        const val PREVIEW_LIMIT_BYTES: Long = 2L * 1024 * 1024

        /** 缩略图预览对象键：按原图明文哈希寻址（仅明文模式）。 */
        fun thumbKey(hash: String): String = "$THUMB_PREFIX$hash.jpg"
    }
}
