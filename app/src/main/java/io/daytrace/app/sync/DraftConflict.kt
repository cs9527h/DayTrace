package io.daytrace.app.sync

/**
 * 草稿冲突保护（纯 Kotlin，JVM 可测）。
 *
 * 问题：编辑器打开一篇日记后，用户在本机慢慢写；期间另一台设备
 * 修改了同一篇并同步回来（或本机其他路径改了它）。旧行为是保存
 * 时无条件覆盖业务行，远端新版本被静默冲掉。
 *
 * 机制：打开编辑器时记录「基版本」[DraftBase]（实体版本向量 +
 * 打开时载荷摘要），随草稿一起持久化（进程被杀/重启恢复草稿时
 * 基版本不丢）。保存时用 [decideDraftSave] 比对基版本、当前版本
 * 与草稿载荷：
 * - 当前内容与打开时一致 → 正常保存；
 * - 草稿与打开时一致（用户其实没改）→ 不保存，保留当前版本；
 * - 草稿与当前版本恰好一致 → 已是当前内容，无需保存；
 * - 当前版本在打开后被改过（向量推进/并发/被删）且草稿与两者
 *   都不一致 → 冲突：禁止覆盖，把草稿作为一个版本并入现有同步
 *   冲突记录（[mergeDraftConflict]），双方都保留，用户在冲突
 *   界面选保留哪份。未加入同步时由上层保留草稿槽并让用户显式
 *   选择覆盖/放弃，同样禁止静默覆盖。
 *
 * 判定只看版本向量与载荷摘要，墙钟不参与。
 */

/** 打开编辑器时记录的基版本。[payloadDigest] 为打开时载荷的规范摘要。 */
data class DraftBase(
    val entityId: String,
    val vector: VersionVector,
    val payloadDigest: String
) {
    init {
        require(entityId.isNotBlank()) { "entityId 不得为空" }
        require(isSha256Hex(payloadDigest)) { "payloadDigest 必须是 SHA-256 十六进制" }
    }

    companion object {
        /** 由打开时的当前记录生成基版本。 */
        fun of(record: VersionedRecord): DraftBase =
            DraftBase(record.entityId, record.vector, payloadDigest(record.entityId, record.payload))

        /** 无同步记录时（未加入同步）由业务载荷生成基版本，向量为空。 */
        fun ofPayload(entityId: String, payload: SyncPayload?): DraftBase =
            DraftBase(entityId, VersionVector.EMPTY, payloadDigest(entityId, payload))
    }
}

/**
 * 基版本的捕获状态，区分三种调用方语义，避免把「没记录」误判成
 * 「新建」而放行覆盖：
 * - [Unspecified]：调用方未提供基版本（旧路径/测试直存），按旧行为保存；
 * - [Unknown]：草稿恢复时找不到基版本（旧版本遗留草稿），无法证明
 *   草稿源自当前版本，只要草稿与当前不一致就按冲突保留双方；
 * - [Captured]：已捕获，[Captured.base] 为 null 表示打开时实体不存在
 *   （新建日记），保存时若实体已出现且内容不同同样按冲突处理。
 */
sealed interface DraftBaseState {
    data object Unspecified : DraftBaseState
    data object Unknown : DraftBaseState
    data class Captured(val base: DraftBase?) : DraftBaseState
}

/** 草稿保存判定结果。 */
enum class DraftSaveDecision {
    /** 当前版本未在打开后变化，正常保存草稿。 */
    SAVE,

    /** 草稿与当前版本内容一致，无需保存（清草稿即可）。 */
    ALREADY_CURRENT,

    /** 草稿与打开时一致，用户未做修改，保留当前版本不覆盖。 */
    UNCHANGED_FROM_BASE,

    /** 打开后当前版本被改过且草稿与之不一致：保留双方，禁止覆盖。 */
    CONFLICT
}

/** 载荷规范摘要：确定性编码的 SHA-256，墓碑（null）也有稳定摘要。 */
fun payloadDigest(entityId: String, payload: SyncPayload?): String {
    val kind = payload?.kind ?: EntityKind.ENTRY
    val record = VersionedRecord(
        entityId = entityId,
        kind = kind,
        vector = VersionVector.EMPTY,
        payload = payload,
        lastChangeId = "draft-base",
        lastDeviceId = "draft-base",
        wallTimeEpochMilli = 0L
    )
    return sha256Hex(SyncCodec.encodeRecord(record))
}

/**
 * 保存草稿前的判定。
 *
 * @param base 打开编辑器时捕获的基版本状态。
 * @param current 当前主版本记录；实体不存在或已被回收时传 null
 *   （已回收墓碑请传墓碑记录本身，判定更精确）。
 * @param draftPayload 草稿载荷（保存的日记恒非墓碑）。
 * @param conflictVersions 实体当前冲突的全部版本（无冲突传空）。
 *   实体已在冲突中时，编辑保存不得静默解决冲突：草稿与任一版本
 *   一致视为已保留，否则并入冲突。
 */
fun decideDraftSave(
    base: DraftBaseState,
    current: VersionedRecord?,
    draftPayload: SyncPayload,
    conflictVersions: List<VersionedRecord> = emptyList()
): DraftSaveDecision {
    val entityId = current?.entityId
        ?: (base as? DraftBaseState.Captured)?.base?.entityId
        ?: conflictVersions.firstOrNull()?.entityId
        ?: return DraftSaveDecision.SAVE
    val draftDigest = payloadDigest(entityId, draftPayload)
    if (conflictVersions.isNotEmpty()) {
        return if (conflictVersions.any {
                payloadDigest(entityId, it.payload) == draftDigest
            }
        ) {
            DraftSaveDecision.ALREADY_CURRENT
        } else {
            DraftSaveDecision.CONFLICT
        }
    }
    if (current != null && payloadDigest(entityId, current.payload) == draftDigest) {
        return DraftSaveDecision.ALREADY_CURRENT
    }
    return when (base) {
        DraftBaseState.Unspecified -> DraftSaveDecision.SAVE
        DraftBaseState.Unknown ->
            if (current == null) DraftSaveDecision.SAVE else DraftSaveDecision.CONFLICT
        is DraftBaseState.Captured -> {
            val captured = base.base
            when {
                captured == null ->
                    // 打开时不存在，现在却有了不同内容：不能覆盖。
                    if (current == null) DraftSaveDecision.SAVE
                    else DraftSaveDecision.CONFLICT
                draftDigest == captured.payloadDigest ->
                    DraftSaveDecision.UNCHANGED_FROM_BASE
                current == null ->
                    // 打开后被永久删除（且无墓碑记录在手）：草稿与删除
                    // 相遇，保留草稿待用户确认，不静默复活也不丢弃。
                    DraftSaveDecision.CONFLICT
                payloadDigest(entityId, current.payload) == captured.payloadDigest ->
                    // 内容与打开时一致（向量可能因基线补记等推进），
                    // 没有远端新内容会被冲掉，正常保存。
                    DraftSaveDecision.SAVE
                else -> DraftSaveDecision.CONFLICT
            }
        }
    }
}

/**
 * 把草稿载荷做成冲突中的一个版本记录。向量为基向量上本机计数
 * 加一：与打开后到达的远端版本并发（远端设备计数不同），解决
 * 冲突时新变更覆盖全部分支。新建实体的基向量为空。
 */
fun draftVersionRecord(
    entityId: String,
    kind: EntityKind,
    base: DraftBase?,
    draftPayload: SyncPayload?,
    deviceId: String,
    changeId: String,
    wallTimeEpochMilli: Long
): VersionedRecord {
    require(deviceId.isNotBlank()) { "deviceId 不得为空" }
    require(changeId.isNotBlank()) { "changeId 不得为空" }
    return VersionedRecord(
        entityId = entityId,
        kind = kind,
        vector = (base?.vector ?: VersionVector.EMPTY).increment(deviceId),
        payload = draftPayload,
        lastChangeId = changeId,
        lastDeviceId = deviceId,
        wallTimeEpochMilli = wallTimeEpochMilli
    )
}

/**
 * 把草稿版本并入冲突：已有冲突则追加（与已有版本内容相同则
 * 不重复追加）；无冲突则以当前主版本与草稿版本建冲突。
 * 主版本呈现规则与远端冲突一致（删除暂停、呈现编辑一方），
 * 由状态机负责，本函数只构造冲突记录本身。
 */
fun mergeDraftConflict(
    existing: SyncConflict?,
    current: VersionedRecord,
    draft: VersionedRecord
): SyncConflict {
    require(current.entityId == draft.entityId) { "冲突版本必须属于同一实体" }
    if (existing == null) {
        return SyncConflict(
            entityId = current.entityId,
            kind = current.kind,
            local = current,
            remote = draft
        )
    }
    val duplicate = existing.versions.any {
        it.vector == draft.vector &&
            payloadDigest(it.entityId, it.payload) ==
            payloadDigest(draft.entityId, draft.payload)
    }
    return if (duplicate) existing
    else existing.copy(extraVersions = existing.extraVersions + draft)
}
