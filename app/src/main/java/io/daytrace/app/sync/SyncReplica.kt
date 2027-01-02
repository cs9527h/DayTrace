package io.daytrace.app.sync

import java.io.File
import java.util.UUID

/** 远端变更应用到本地副本的结果。 */
enum class ApplyOutcome {
    /** 变更支配本地版本（或实体首次出现），已替换为新版本。 */
    APPLIED,

    /** 同一 changeId 已应用过，重复到达无副作用（幂等）。 */
    DUPLICATE,

    /** 变更被本地版本支配（因果上已包含），跳过。 */
    STALE,

    /** 与本地版本并发，已保留全部版本进入冲突，等待用户解决。 */
    CONFLICT
}

/**
 * 本地同步状态机：一台设备眼中的全部同步状态（实体版本、冲突、outbox、
 * 已应用/已见集合、墓碑确认与注册表、空间绑定、锚点、恢复日志、游标）。
 *
 * 本类只是状态机视图，不拥有持久化事实源：状态经 [ReplicaBackend] 落盘。
 * - 业务接入时后端是 Store 的 SQLite 事务存储，实体主版本载荷由业务表
 *   （records/stamps/appearance_kv）重建，sync 表只存版本信息/队列/冲突/
 *   墓碑/游标，不再保存一份与业务重复的实体副本（消除双事实源）；
 * - 测试/演练可用目录文件后端（[open]）或纯内存（[inMemory]）。
 *
 * 业务写入路径采用 copy-on-write：由存储重建状态机构造本对象、变更、
 * 再把 [exportState] 与业务写入放进同一事务提交；提交失败即丢弃本对象，
 * 内存状态永不领先于已提交的存储状态。引擎长驻使用时每次状态变更经
 * 后端同步落盘，落盘失败抛错且调用方须重建状态机后再重试。
 *
 * 全部公开方法线程安全（内部串行）。
 */
class SyncReplica private constructor(
    initial: ReplicaState,
    private val backend: ReplicaBackend?
) {

    /** 本设备 ID，首次创建时生成并持久化，之后恒定。只区分变更来源，不采集硬件指纹。 */
    val deviceId: String = initial.deviceId

    private val entities = sortedMapOf<String, VersionedRecord>().apply { putAll(initial.entities) }
    private val conflictMap = sortedMapOf<String, SyncConflict>().apply { putAll(initial.conflicts) }
    private val appliedChangeIds = sortedSetOf<String>().apply { addAll(initial.appliedChangeIds) }
    private val seenChangeIds = sortedSetOf<String>().apply { addAll(initial.seenChangeIds) }
    private val outboxChanges = mutableListOf<SyncChange>().apply { addAll(initial.outbox) }
    private val tombstoneAcks = sortedMapOf<String, MutableSet<String>>().apply {
        initial.tombstoneAcks.forEach { (entityId, devices) -> put(entityId, devices.toSortedSet()) }
    }
    private val memoryBlobs = sortedMapOf<String, ByteArray>()
    private val memoryPreviews = sortedMapOf<String, ByteArray>()

    // 同步空间绑定与防回滚锚点：首次验证远端空间后持久化，之后空间
    // 不匹配/索引回滚一律拒绝（见 SyncEngine 预检）。
    private var boundSpaceId: String? = initial.boundSpaceId
    private var indexAnchor: IndexAnchor? = initial.indexAnchor

    // 已应用变更的规范明文摘要与远端对象摘要：同 changeId 异内容
    // （本地重投或索引条目摘要变化）按完整性失败处理，绝不静默跳过。
    private val appliedDigests = sortedMapOf<String, String>().apply { putAll(initial.appliedDigests) }
    private val remoteDigests = sortedMapOf<String, String>().apply { putAll(initial.remoteDigests) }

    // 未完成上传/提交日志：崩溃与响应丢失后据此恢复确认（见 SyncIndex.kt）。
    private val preparedObjects = sortedMapOf<String, PreparedObject>().apply { putAll(initial.preparedObjects) }
    private var pendingCommitState: PendingCommit? = initial.pendingCommit
    private val pendingObjectDeletions = sortedSetOf<String>().apply { addAll(initial.pendingObjectDeletions) }

    // 已回收墓碑注册表：实体记录可回收，但删除事实（向量）永久保留，
    // 旧设备/旧备份重现的旧记录不得复活（见 applyRemote/applyCollectedTombstone）。
    private val collectedTombstones = sortedMapOf<String, VersionedRecord>().apply {
        putAll(initial.collectedTombstones)
    }

    // 拉取分页游标：已处理到的索引世代与条目序号。
    private var pullCursorGeneration: Long = initial.pullCursorGeneration
    private var pullCursorSeq: Long = initial.pullCursorSeq
    private var readableMigrationMark: String? = initial.readableMigrationMark

    // 批量落盘：拉取一页/推送确认一轮只写一次后端，避免逐条
    // 全状态导出与 SQLite 事务拖慢首次同步。中断时整批未落盘，
    // 重跑靠幂等应用与游标未推进收敛，不丢数据。
    private var persistDeferred = 0
    private var persistPending = false

    @Synchronized
    fun <T> batchPersist(block: () -> T): T {
        persistDeferred++
        try {
            return block()
        } finally {
            persistDeferred--
            if (persistDeferred == 0 && persistPending) {
                persistPending = false
                backend?.persist(exportState())
            }
        }
    }

    /** 导出当前全部状态（业务层同事务落盘用）；返回的集合均为副本。 */
    @Synchronized
    fun exportState(): ReplicaState = ReplicaState(
        deviceId = deviceId,
        entities = entities.toMap(),
        conflicts = conflictMap.toMap(),
        appliedChangeIds = appliedChangeIds.toSet(),
        seenChangeIds = seenChangeIds.toSet(),
        outbox = outboxChanges.toList(),
        tombstoneAcks = tombstoneAcks.mapValues { it.value.toSet() },
        boundSpaceId = boundSpaceId,
        indexAnchor = indexAnchor,
        appliedDigests = appliedDigests.toMap(),
        remoteDigests = remoteDigests.toMap(),
        preparedObjects = preparedObjects.toMap(),
        pendingCommit = pendingCommitState,
        pendingObjectDeletions = pendingObjectDeletions.toSet(),
        collectedTombstones = collectedTombstones.toMap(),
        pullCursorGeneration = pullCursorGeneration,
        pullCursorSeq = pullCursorSeq,
        readableMigrationMark = readableMigrationMark
    )

    // ---- 本地变更 ----

    /**
     * 本地新建或修改实体：以当前版本（及冲突全部分支）向量为父版本生成新变更，
     * 立即应用到本地并入 outbox 待推送。离线时只进队列，不阻塞编辑。
     * 对冲突中实体调用等价于以新载荷解决冲突（新向量覆盖全部分支）。
     *
     * @return 已入队的变更。
     */
    @Synchronized
    fun localUpsert(
        entityId: String,
        kind: EntityKind,
        payload: SyncPayload,
        wallTimeEpochMilli: Long = System.currentTimeMillis()
    ): SyncChange {
        require(payload.kind == kind) { "载荷种类与实体种类不一致" }
        return localChange(entityId, kind, payload, wallTimeEpochMilli)
    }

    /**
     * 本地永久删除实体：生成墓碑变更并入 outbox。
     * 进回收站不是删除，应走 [localUpsert] 写 trashed=true 的条目载荷。
     */
    @Synchronized
    fun localDelete(
        entityId: String,
        kind: EntityKind,
        wallTimeEpochMilli: Long = System.currentTimeMillis()
    ): SyncChange = localChange(entityId, kind, null, wallTimeEpochMilli)

    /** [localUpsert] 的条目便捷版。 */
    @Synchronized
    fun upsertEntry(
        entityId: String,
        payload: EntryPayload,
        wallTimeEpochMilli: Long = System.currentTimeMillis()
    ): SyncChange = localUpsert(entityId, EntityKind.ENTRY, payload, wallTimeEpochMilli)

    /** [localUpsert] 的邮票便捷版，entityId 约定为日期 ISO 字符串。 */
    @Synchronized
    fun upsertStamp(
        payload: StampPayload,
        wallTimeEpochMilli: Long = System.currentTimeMillis()
    ): SyncChange = localUpsert(payload.dateIso, EntityKind.STAMP, payload, wallTimeEpochMilli)

    /** [localUpsert] 的外观便捷版，entityId 约定为 [APPEARANCE_ENTITY_ID]。 */
    @Synchronized
    fun upsertAppearance(
        payload: AppearancePayload,
        wallTimeEpochMilli: Long = System.currentTimeMillis()
    ): SyncChange =
        localUpsert(APPEARANCE_ENTITY_ID, EntityKind.APPEARANCE, payload, wallTimeEpochMilli)

    private fun localChange(
        entityId: String,
        kind: EntityKind,
        payload: SyncPayload?,
        wallTimeEpochMilli: Long
    ): SyncChange {
        val existing = entities[entityId]
        require(existing == null || existing.kind == kind) { "实体种类不可变更: $entityId" }
        var base = existing?.vector ?: VersionVector.EMPTY
        conflictMap[entityId]?.versions?.forEach { base = base.merge(it.vector) }
        // 已回收墓碑的向量必须并入父版本：删除后重建是因果上更新的
        // 新版本，而不是与墓碑并发的旧记录复活。
        collectedTombstones[entityId]?.let { base = base.merge(it.vector) }
        val change = SyncChange(
            changeId = UUID.randomUUID().toString(),
            entityId = entityId,
            kind = kind,
            deviceId = deviceId,
            vector = base.increment(deviceId),
            payload = payload,
            wallTimeEpochMilli = wallTimeEpochMilli
        )
        entities[entityId] = VersionedRecord.fromChange(change)
        conflictMap.remove(entityId)
        // 新墓碑的确认从本机重新起算；复活（非墓碑）则清除旧确认记录。
        if (payload == null) {
            tombstoneAcks[entityId] = sortedSetOf(deviceId)
        } else {
            tombstoneAcks.remove(entityId)
        }
        // 新向量已覆盖已回收墓碑，注册记录使命完成。
        collectedTombstones.remove(entityId)
        appliedChangeIds += change.changeId
        seenChangeIds += change.changeId
        appliedDigests[change.changeId] = canonicalDigest(change)
        outboxChanges += change
        persist()
        return change
    }

    // ---- 远端变更应用 ----

    /**
     * 应用一条远端变更，只按版本向量判定因果，墙钟不参与：
     * - 重复 changeId 直接返回 [ApplyOutcome.DUPLICATE]，无副作用；
     * - 支配本地（及冲突全部分支）则替换并清除冲突；
     * - 被本地任一版本支配则跳过（[ApplyOutcome.STALE]）；
     * - 并发则保留全部版本进入冲突。删除与并发编辑相遇时保留修改、
     *   暂停删除：主版本呈现非墓碑一方，墓碑版本仍保留在冲突中待用户确认。
     *
     * 协议版本高于本机支持时抛 [SyncException.Permanent] 且不标记已见，
     * 调用方须暂停拉取并提示升级，不得跳过该变更继续应用后续变更。
     */
    @Synchronized
    fun applyRemote(change: SyncChange): ApplyOutcome {
        if (change.protocolVersion > SyncChange.CURRENT_PROTOCOL_VERSION) {
            throw SyncException.Permanent(
                "远端变更协议版本 ${change.protocolVersion} 高于本机支持的 " +
                    "${SyncChange.CURRENT_PROTOCOL_VERSION}，暂停拉取并提示升级"
            )
        }
        val digest = canonicalDigest(change)
        if (change.changeId in appliedChangeIds) {
            val known = appliedDigests[change.changeId]
            if (known != null && known != digest) {
                // 同一变更 ID 出现不同内容：远端对象被替换或 ID 碰撞，
                // 按完整性失败隔离，绝不按重复投递静默跳过。
                throw SyncException.Integrity(
                    "同一变更 ID 内容不一致，已隔离: ${change.changeId}"
                )
            }
            if (known == null) appliedDigests[change.changeId] = digest
            seenChangeIds += change.changeId
            persist()
            return ApplyOutcome.DUPLICATE
        }
        val existing = entities[change.entityId]
        if (existing != null && existing.kind != change.kind) {
            throw SyncException.Integrity(
                "远端变更实体种类与本地不一致: ${change.entityId}"
            )
        }
        // 已回收墓碑门禁：旧记录重现不得复活。被墓碑向量覆盖的旧
        // 版本判过时；与墓碑并发的编辑（作者未见删除）保留为冲突
        // 待用户确认；支配墓碑的版本是删除后重建，正常应用。
        val collected = collectedTombstones[change.entityId]
        if (collected != null && existing == null && !conflictMap.containsKey(change.entityId)) {
            when {
                collected.vector.covers(change.vector) -> {
                    appliedChangeIds += change.changeId
                    seenChangeIds += change.changeId
                    appliedDigests[change.changeId] = digest
                    persist()
                    return ApplyOutcome.STALE
                }
                change.vector.dominates(collected.vector) -> {
                    collectedTombstones.remove(change.entityId)
                }
                else -> {
                    val incoming = VersionedRecord.fromChange(change)
                    conflictMap[change.entityId] = SyncConflict(
                        entityId = change.entityId,
                        kind = change.kind,
                        local = collected,
                        remote = incoming
                    )
                    // 删除暂停：主版本呈现编辑一方，文字不丢。
                    entities[change.entityId] = incoming
                    appliedChangeIds += change.changeId
                    seenChangeIds += change.changeId
                    appliedDigests[change.changeId] = digest
                    persist()
                    return ApplyOutcome.CONFLICT
                }
            }
        }
        val incoming = VersionedRecord.fromChange(change)
        val conflict = conflictMap[change.entityId]
        val versions = conflict?.versions ?: listOfNotNull(existing)

        val outcome: ApplyOutcome
        when {
            versions.isEmpty() -> {
                entities[change.entityId] = incoming
                if (incoming.isTombstone) {
                    tombstoneAcks.getOrPut(change.entityId) { sortedSetOf() } += deviceId
                }
                outcome = ApplyOutcome.APPLIED
            }
            versions.any { it.vector == incoming.vector && it.payload == incoming.payload } -> {
                // 同一因果版本已在本地（含冲突分支中），内容一致，无需保留副本。
                outcome = ApplyOutcome.STALE
            }
            versions.all { incoming.vector.dominates(it.vector) } -> {
                entities[change.entityId] = incoming
                conflictMap.remove(change.entityId)
                if (incoming.isTombstone) {
                    tombstoneAcks.getOrPut(change.entityId) { sortedSetOf() } += deviceId
                } else {
                    tombstoneAcks.remove(change.entityId)
                }
                outcome = ApplyOutcome.APPLIED
            }
            versions.any { it.vector.dominates(incoming.vector) } -> {
                outcome = ApplyOutcome.STALE
            }
            else -> {
                // 并发（含同向量异内容、删除 vs 编辑）：保留全部版本。
                val updated = if (conflict == null) {
                    SyncConflict(
                        entityId = change.entityId,
                        kind = change.kind,
                        local = versions.single(),
                        remote = incoming
                    )
                } else {
                    conflict.copy(extraVersions = conflict.extraVersions + incoming)
                }
                conflictMap[change.entityId] = updated
                entities[change.entityId] = pickPrimary(existing, updated.versions)
                outcome = ApplyOutcome.CONFLICT
            }
        }
        appliedChangeIds += change.changeId
        seenChangeIds += change.changeId
        appliedDigests[change.changeId] = digest
        persist()
        return outcome
    }

    /** 变更的规范明文摘要：确定性编码的 SHA-256，同 ID 异内容判定依据。 */
    fun canonicalDigest(change: SyncChange): String =
        sha256Hex(SyncCodec.encodeChange(change))

    /**
     * 应用一条已回收墓碑注册记录（来自远端索引或本地回收传播）：
     * - 本地无实体：只登记删除事实，不造记录，旧版本重现时拦截；
     * - 本地版本被墓碑覆盖：收敛为墓碑（旧副本不复活）；
     * - 本地版本支配墓碑：删除后重建，注册记录过时，忽略；
     * - 与本地并发：保留编辑与墓碑进入冲突，删除暂停待用户确认。
     */
    @Synchronized
    fun applyCollectedTombstone(record: VersionedRecord): ApplyOutcome {
        require(record.isTombstone) { "注册记录必须是墓碑" }
        val existingCollected = collectedTombstones[record.entityId]
        if (existingCollected != null && existingCollected.vector.covers(record.vector)) {
            return ApplyOutcome.DUPLICATE
        }
        val existing = entities[record.entityId]
        val conflict = conflictMap[record.entityId]
        val versions = conflict?.versions ?: listOfNotNull(existing)
        val outcome: ApplyOutcome
        when {
            versions.isEmpty() -> {
                collectedTombstones[record.entityId] = record
                outcome = ApplyOutcome.APPLIED
            }
            versions.any { it.vector.dominates(record.vector) } -> {
                outcome = ApplyOutcome.STALE
            }
            versions.all { record.vector.covers(it.vector) } -> {
                entities[record.entityId] = record
                conflictMap.remove(record.entityId)
                collectedTombstones[record.entityId] = record
                tombstoneAcks.getOrPut(record.entityId) { sortedSetOf() } += deviceId
                outcome = ApplyOutcome.APPLIED
            }
            versions.any { it.vector == record.vector && it.isTombstone } -> {
                collectedTombstones[record.entityId] = record
                outcome = ApplyOutcome.DUPLICATE
            }
            else -> {
                val updated = if (conflict == null) {
                    SyncConflict(
                        entityId = record.entityId,
                        kind = record.kind,
                        local = versions.single(),
                        remote = record
                    )
                } else {
                    conflict.copy(extraVersions = conflict.extraVersions + record)
                }
                conflictMap[record.entityId] = updated
                entities[record.entityId] = pickPrimary(existing, updated.versions)
                collectedTombstones[record.entityId] = record
                outcome = ApplyOutcome.CONFLICT
            }
        }
        if (outcome != ApplyOutcome.STALE) persist()
        return outcome
    }

    /** 全部已回收墓碑注册记录。 */
    @Synchronized
    fun collectedTombstoneRecords(): List<VersionedRecord> =
        collectedTombstones.values.toList()

    /** 某实体的已回收墓碑注册记录，不存在返回 null。 */
    @Synchronized
    fun collectedTombstone(entityId: String): VersionedRecord? =
        collectedTombstones[entityId]

    /**
     * 主版本选择：删除与并发编辑相遇时呈现修改一方（暂停删除）；
     * 其余情况保持原主版本，不按时间戳选胜者。
     */
    private fun pickPrimary(
        current: VersionedRecord?,
        versions: List<VersionedRecord>
    ): VersionedRecord {
        if (current != null && !current.isTombstone) return current
        return versions.firstOrNull { !it.isTombstone } ?: versions.first()
    }

    /**
     * 解决冲突：以用户选定/合并后的载荷生成新变更，新向量覆盖冲突全部分支，
     * 同步到其他设备后各方收敛。[payload] 为 null 表示确认删除（墓碑）。
     * 新变更同时应用到本地并入 outbox。
     */
    @Synchronized
    fun resolveConflict(
        entityId: String,
        payload: SyncPayload?,
        wallTimeEpochMilli: Long = System.currentTimeMillis()
    ): SyncChange {
        val conflict = conflictMap[entityId]
            ?: throw IllegalStateException("实体无待解决冲突: $entityId")
        require(payload == null || payload.kind == conflict.kind) { "载荷种类与实体种类不一致" }
        return localChange(entityId, conflict.kind, payload, wallTimeEpochMilli)
    }

    /** 以冲突中某个已有版本的载荷解决冲突（用户选择保留其一）。 */
    @Synchronized
    fun resolveConflictWith(
        entityId: String,
        chosen: VersionedRecord,
        wallTimeEpochMilli: Long = System.currentTimeMillis()
    ): SyncChange {
        require(chosen.entityId == entityId) { "所选版本不属于该实体" }
        return resolveConflict(entityId, chosen.payload, wallTimeEpochMilli)
    }

    /**
     * 草稿保存冲突落盘：判定为 [DraftSaveDecision.CONFLICT] 时把草稿
     * 作为一个版本并入冲突记录（双方保留、主版本不被草稿覆盖），
     * 返回冲突；其余判定不改状态、返回 null，调用方按判定走正常
     * 保存/清草稿。当前实体不存在但有已回收墓碑时以墓碑为一方；
     * 两者皆无时以墓碑占位记录为一方（删除与草稿编辑相遇）。
     */
    @Synchronized
    fun recordDraftConflict(
        entityId: String,
        kind: EntityKind,
        base: DraftBaseState,
        draftPayload: SyncPayload,
        wallTimeEpochMilli: Long = System.currentTimeMillis()
    ): SyncConflict? {
        val current = entities[entityId] ?: collectedTombstones[entityId]
        val decision = decideDraftSave(
            base, current, draftPayload,
            conflictMap[entityId]?.versions ?: emptyList()
        )
        if (decision != DraftSaveDecision.CONFLICT) return null
        val capturedBase = (base as? DraftBaseState.Captured)?.base
        val draft = draftVersionRecord(
            entityId, kind, capturedBase, draftPayload,
            deviceId, "draft-" + UUID.randomUUID(), wallTimeEpochMilli
        )
        val otherSide = current ?: VersionedRecord(
            entityId = entityId,
            kind = kind,
            vector = capturedBase?.vector ?: VersionVector.EMPTY,
            payload = null,
            lastChangeId = "draft-base-deleted",
            lastDeviceId = deviceId,
            wallTimeEpochMilli = wallTimeEpochMilli
        )
        val merged = mergeDraftConflict(conflictMap[entityId], otherSide, draft)
        conflictMap[entityId] = merged
        // 主版本呈现与远端冲突一致：删除暂停、呈现编辑一方；
        // 其余保持原主版本（远端新版本），草稿不覆盖。
        entities[entityId] = pickPrimary(entities[entityId], merged.versions)
        persist()
        return merged
    }

    /**
     * 修剪已处理集合（索引检查点压缩后调用）：移除已进入检查点且
     * 拉取游标已越过的变更 ID 的已应用/已见/摘要登记，控制集合
     * 随历史无限增长。安全性：这些变更不再出现在索引头中，检查点
     * 对象由摘要锚定；即使旧变更被重投，实体版本向量支配判定会
     * 把它判为过时，墓碑另有注册表拦截，不会复活。冲突版本与
     * outbox 中的变更永不修剪。
     */
    @Synchronized
    fun pruneProcessed(changeIds: Collection<String>) {
        val protectedIds = outboxChanges.map { it.changeId }.toSet()
        val removable = changeIds.filter { it !in protectedIds }
        if (removable.isEmpty()) return
        var changed = false
        removable.forEach { changeId ->
            if (appliedChangeIds.remove(changeId)) changed = true
            if (seenChangeIds.remove(changeId)) changed = true
            if (appliedDigests.remove(changeId) != null) changed = true
            if (remoteDigests.remove(changeId) != null) changed = true
        }
        if (changed) persist()
    }

    // ---- 查询 ----

    /** 某实体的当前主版本，不存在返回 null。冲突中返回呈现用主版本，全部版本见 [conflict]。 */
    @Synchronized
    fun record(entityId: String): VersionedRecord? = entities[entityId]

    /** 全部实体主版本（含墓碑），按键排序。 */
    @Synchronized
    fun records(): List<VersionedRecord> = entities.values.toList()

    /** 全部存活实体主版本（不含墓碑）。 */
    @Synchronized
    fun liveRecords(): List<VersionedRecord> = entities.values.filter { !it.isTombstone }

    /** 某实体的冲突，不存在返回 null。 */
    @Synchronized
    fun conflict(entityId: String): SyncConflict? = conflictMap[entityId]

    /** 全部待解决冲突。 */
    @Synchronized
    fun conflicts(): List<SyncConflict> = conflictMap.values.toList()

    /** 是否存在待解决冲突。 */
    @Synchronized
    fun hasConflicts(): Boolean = conflictMap.isNotEmpty()

    /** outbox 中待推送变更（入队顺序）。失败保留、重试重放同一批变更。 */
    @Synchronized
    fun pendingChanges(): List<SyncChange> = outboxChanges.toList()

    /** 已应用变更 ID 集合（去重依据）。 */
    @Synchronized
    fun appliedChangeIds(): Set<String> = appliedChangeIds.toSet()

    /** 拉取游标：已见远端变更 ID 集合，持久化后重启不重复拉取。 */
    @Synchronized
    fun seenChangeIds(): Set<String> = seenChangeIds.toSet()

    /** 某变更是否已见（拉取时跳过依据）。 */
    @Synchronized
    fun isSeen(changeId: String): Boolean = changeId in seenChangeIds

    /** 从全部版本向量与确认记录推导的已知设备集合（含本机）。 */
    @Synchronized
    fun knownDeviceIds(): Set<String> {
        val devices = sortedSetOf(deviceId)
        entities.values.forEach { devices += it.vector.entries.keys }
        conflictMap.values.forEach { conflict ->
            conflict.versions.forEach { devices += it.vector.entries.keys }
        }
        tombstoneAcks.values.forEach { devices += it }
        collectedTombstones.values.forEach { devices += it.vector.entries.keys }
        return devices
    }

    // ---- 引擎回调 ----

    /** 标记变更已成功推送（或远端已存在），从 outbox 移除并持久化。 */
    @Synchronized
    fun markPushed(changeIds: Collection<String>) {
        if (changeIds.isEmpty()) return
        val done = changeIds.toSet()
        if (outboxChanges.removeAll { it.changeId in done }) persist()
    }

    /** 标记远端变更已见（推进拉取游标）并持久化。 */
    @Synchronized
    fun markSeen(changeIds: Collection<String>) {
        if (seenChangeIds.addAll(changeIds)) persist()
    }

    // ---- 空间绑定、锚点与恢复日志（引擎预检/提交用） ----

    /** 本机已绑定的同步空间 ID，未绑定返回 null（新设备首次信任前）。 */
    @Synchronized
    fun boundSpaceId(): String? = boundSpaceId

    /**
     * 绑定同步空间：首次验证远端空间身份后调用并持久化。
     * 已绑定其他空间时抛 [SyncException.Permanent]，拒绝向错误空间写入。
     */
    @Synchronized
    fun bindSpace(spaceId: String) {
        require(spaceId.isNotBlank()) { "spaceId 不得为空" }
        val current = boundSpaceId
        if (current == spaceId) return
        if (current != null) {
            throw SyncException.Permanent(
                "本机已绑定其他同步空间，拒绝向不匹配的空间同步"
            )
        }
        boundSpaceId = spaceId
        persist()
    }

    /** 本地防回滚锚点，未建立返回 null（新设备首次信任边界）。 */
    @Synchronized
    fun indexAnchor(): IndexAnchor? = indexAnchor

    /** 更新防回滚锚点（只在索引完整验证通过后调用）并持久化。 */
    @Synchronized
    fun updateIndexAnchor(anchor: IndexAnchor) {
        val current = indexAnchor
        if (current == anchor) return
        if (current != null && anchor.generation < current.generation) {
            throw SyncException.Integrity("锚点世代不得倒退")
        }
        indexAnchor = anchor
        persist()
    }

    /** 某变更已登记的远端对象摘要，未登记返回 null。 */
    @Synchronized
    fun remoteDigest(changeId: String): String? = remoteDigests[changeId]

    /** 明文迁移后更新已登记摘要（对象内容已验证等价时调用）。 */
    @Synchronized
    fun replaceRemoteDigest(changeId: String, digest: String) {
        if (remoteDigests[changeId] != digest) {
            remoteDigests[changeId] = digest
            persist()
        }
    }

    /** 登记变更的远端对象摘要；与已登记不一致抛完整性失败。 */
    @Synchronized
    fun recordRemoteDigest(changeId: String, digest: String) {
        val known = remoteDigests[changeId]
        if (known != null && known != digest) {
            throw SyncException.Integrity(
                "同一变更 ID 远端对象摘要不一致，已隔离: $changeId"
            )
        }
        if (known == null) {
            remoteDigests[changeId] = digest
            persist()
        }
    }

    /** 上传尝试前登记已准备对象身份（键+摘要）并持久化。 */
    @Synchronized
    fun journalPrepared(prepared: PreparedObject) {
        preparedObjects[prepared.key] = prepared
        persist()
    }

    /** 某键的已准备对象日志，不存在返回 null。 */
    @Synchronized
    fun preparedObject(key: String): PreparedObject? = preparedObjects[key]

    /** 全部已准备对象日志。 */
    @Synchronized
    fun preparedObjects(): List<PreparedObject> = preparedObjects.values.toList()

    /** 对象已确认提交后清除其准备日志。 */
    @Synchronized
    fun clearPrepared(keys: Collection<String>) {
        if (preparedObjects.keys.removeAll(keys.toSet())) persist()
    }

    /** 索引 CAS 尝试前登记未完成提交并持久化。 */
    @Synchronized
    fun journalPendingCommit(commit: PendingCommit) {
        pendingCommitState = commit
        persist()
    }

    /** 未完成索引提交日志，不存在返回 null。 */
    @Synchronized
    fun pendingCommit(): PendingCommit? = pendingCommitState

    /** 提交已确认（变更已在远端索引中）后清除日志。 */
    @Synchronized
    fun clearPendingCommit() {
        if (pendingCommitState != null) {
            pendingCommitState = null
            persist()
        }
    }

    /** 登记待删除的远端对象键（墓碑回收删对象前），崩溃后可续删。 */
    @Synchronized
    fun journalObjectDeletions(keys: Collection<String>) {
        if (pendingObjectDeletions.addAll(keys)) persist()
    }

    /** 待删除远端对象键集合。 */
    @Synchronized
    fun pendingObjectDeletions(): Set<String> = pendingObjectDeletions.toSet()

    /** 对象已删除后清除待删登记。 */
    @Synchronized
    fun clearObjectDeletions(keys: Collection<String>) {
        if (pendingObjectDeletions.removeAll(keys.toSet())) persist()
    }

    /** 拉取分页游标（索引世代, 已处理条目序号）。 */
    @Synchronized
    fun pullCursor(): Pair<Long, Long> = pullCursorGeneration to pullCursorSeq

    /** 可读命名迁移标记（空间+索引世代），未迁移返回 null。 */
    @Synchronized
    fun readableMigrationMark(): String? = readableMigrationMark

    /** 记录可读命名迁移已完成到该标记并持久化；无变化同步据此跳过 list。 */
    @Synchronized
    fun recordReadableMigrationMark(mark: String) {
        if (readableMigrationMark == mark) return
        readableMigrationMark = mark
        persist()
    }

    /** 推进拉取分页游标并持久化；世代变化时序号从新世代重新起算。 */
    @Synchronized
    fun recordPullCursor(generation: Long, seq: Long) {
        if (generation == pullCursorGeneration && seq <= pullCursorSeq) return
        pullCursorGeneration = generation
        pullCursorSeq = seq
        persist()
    }

    // ---- 墓碑回收 ----

    /** 记录某设备已确认应用某实体的墓碑。 */
    @Synchronized
    fun markTombstoneAcknowledged(entityId: String, ackDeviceId: String) {
        require(ackDeviceId.isNotBlank()) { "ackDeviceId 不得为空" }
        val acks = tombstoneAcks.getOrPut(entityId) { sortedSetOf() }
        if (acks.add(ackDeviceId)) persist()
    }

    /** 某实体墓碑已被哪些设备确认。 */
    @Synchronized
    fun tombstoneAcknowledgedBy(entityId: String): Set<String> =
        tombstoneAcks[entityId]?.toSet() ?: emptySet()

    /**
     * 墓碑是否可回收：同时满足「全部已知设备都确认应用过墓碑」与
     * 「最短保留期已过」才为 true。长期离线设备未确认时不得回收；
     * 实体处于冲突中或不是墓碑时恒为 false。[knownDeviceIds] 为空时
     * 无法确认全员已达，返回 false。保留期自墓碑墙钟时间起算，
     * 时钟偏快只会推迟回收，不会提前。
     */
    @Synchronized
    fun canCollectTombstone(
        entityId: String,
        knownDeviceIds: Set<String>,
        nowEpochMilli: Long = System.currentTimeMillis(),
        retentionMillis: Long = DEFAULT_TOMBSTONE_RETENTION_MILLIS
    ): Boolean {
        val record = entities[entityId] ?: return false
        if (!record.isTombstone || conflictMap.containsKey(entityId)) return false
        if (knownDeviceIds.isEmpty()) return false
        val acks = tombstoneAcks[entityId] ?: emptySet()
        if (!acks.containsAll(knownDeviceIds)) return false
        return nowEpochMilli - record.wallTimeEpochMilli >= retentionMillis
    }

    /**
     * 回收全部满足 [canCollectTombstone] 的墓碑，返回被回收的实体 ID。
     * 已应用/已见集合与墓碑注册表保留，旧变更重拉仍判重复、
     * 旧设备新编辑与墓碑并发进冲突，不会让已删记录静默复活。
     */
    @Synchronized
    fun collectTombstones(
        knownDeviceIds: Set<String>,
        nowEpochMilli: Long = System.currentTimeMillis(),
        retentionMillis: Long = DEFAULT_TOMBSTONE_RETENTION_MILLIS
    ): List<String> {
        val collectable = entities.keys.filter {
            canCollectTombstone(it, knownDeviceIds, nowEpochMilli, retentionMillis)
        }
        if (collectable.isEmpty()) return emptyList()
        collectable.forEach { entityId ->
            // 记录本体回收，但删除事实移入注册表永久保留：
            // 旧设备/旧备份重现的旧版本仍被拦截，不会复活。
            entities.remove(entityId)?.let { collectedTombstones[entityId] = it }
            tombstoneAcks.remove(entityId)
        }
        persist()
        return collectable
    }

    // ---- 附件 blob 本地存储 ----

    /**
     * 存入附件本体，返回其 SHA-256 哈希（内容寻址，重复存入幂等）。
     * 条目载荷引用哈希，引擎推送时先传 blob 再传变更。业务后端把本体
     * 暂存于同步暂存区，应用变更时再物化为业务照片文件。
     */
    @Synchronized
    fun putBlob(bytes: ByteArray): String {
        val hash = sha256Hex(bytes)
        val store = backend
        if (store == null) {
            if (!memoryBlobs.containsKey(hash)) memoryBlobs[hash] = bytes.copyOf()
        } else {
            store.putBlob(bytes)
        }
        return hash
    }

    /** 本地是否已有该哈希的附件本体。 */
    @Synchronized
    fun hasBlob(hash: String): Boolean {
        require(isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        return backend?.hasBlob(hash) ?: memoryBlobs.containsKey(hash)
    }

    /**
     * 取出附件本体，不存在返回 null。取出时校验哈希，
     * 本地副本损坏抛 [SyncException.Integrity]，不得把损坏字节当完好原图用。
     */
    @Synchronized
    fun getBlob(hash: String): ByteArray? {
        require(isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        val bytes = backend?.getBlob(hash) ?: memoryBlobs[hash]?.copyOf() ?: return null
        if (sha256Hex(bytes) != hash) {
            throw SyncException.Integrity("本地附件哈希不符，已损坏: $hash")
        }
        return bytes
    }

    /** 本地全部附件哈希。 */
    @Synchronized
    fun blobHashes(): Set<String> =
        backend?.blobHashes() ?: memoryBlobs.keys.toSortedSet()

    /** 附件本体大小（字节），不存在返回 null；大附件判定用，不载入本体。 */
    @Synchronized
    fun blobSize(hash: String): Long? {
        require(isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        return backend?.blobSize(hash) ?: memoryBlobs[hash]?.size?.toLong()
    }

    /**
     * 流式打开附件本体（大附件分片加密路径），不存在返回 null。
     * 调用方负责关闭流并边读边校验哈希。
     */
    @Synchronized
    fun openBlobStream(hash: String): java.io.InputStream? {
        require(isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        return backend?.openBlobStream(hash)
            ?: memoryBlobs[hash]?.copyOf()?.inputStream()
    }

    /**
     * 流式存入附件本体并校验哈希（大附件下载路径）：哈希不符抛
     * [SyncException.Integrity] 且不留半成品。
     */
    @Synchronized
    fun putBlobStream(input: java.io.InputStream, expectedHash: String): String {
        require(isSha256Hex(expectedHash)) { "blob 哈希非法: $expectedHash" }
        val store = backend
        if (store != null) return store.putBlobStream(input, expectedHash)
        val bytes = input.readBytes()
        if (sha256Hex(bytes) != expectedHash) {
            throw SyncException.Integrity("附件流哈希不符，已丢弃不入本地: $expectedHash")
        }
        if (!memoryBlobs.containsKey(expectedHash)) {
            memoryBlobs[expectedHash] = bytes
        }
        return expectedHash
    }

    /** 本地是否已有该照片的缩略图预览（仅预览模式据此跳过原图下载）。 */
    @Synchronized
    fun hasPreview(hash: String): Boolean {
        require(isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        return backend?.hasPreview(hash) ?: memoryPreviews.containsKey(hash)
    }

    /** 存入缩略图预览（按原图哈希寻址，幂等）。 */
    @Synchronized
    fun putPreview(hash: String, bytes: ByteArray) {
        require(isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        val store = backend
        if (store == null) {
            if (!memoryPreviews.containsKey(hash)) {
                memoryPreviews[hash] = bytes.copyOf()
            }
        } else {
            store.putPreview(hash, bytes)
        }
    }

    /** 取出缩略图预览供上传，不存在返回 null。 */
    @Synchronized
    fun getPreview(hash: String): ByteArray? {
        require(isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        return backend?.getPreview(hash) ?: memoryPreviews[hash]?.copyOf()
    }

    // ---- 持久化 ----

    /** 状态变更后经后端落盘；纯内存/业务 copy-on-write 构造时为无操作。 */
    private fun persist() {
        if (persistDeferred > 0) {
            persistPending = true
            return
        }
        backend?.persist(exportState())
    }

    companion object {
        /** 外观实体的固定 entityId。 */
        const val APPEARANCE_ENTITY_ID: String = "appearance"
        const val PROFILE_ENTITY_ID: String = "profile"

        /** 墓碑默认最短保留期：90 天。 */
        const val DEFAULT_TOMBSTONE_RETENTION_MILLIS: Long = 90L * 24 * 60 * 60 * 1000

        /** 纯内存副本（测试/演练），不落盘。 */
        fun inMemory(deviceId: String = UUID.randomUUID().toString()): SyncReplica {
            require(deviceId.isNotBlank()) { "deviceId 不得为空" }
            return SyncReplica(ReplicaState(deviceId = deviceId), backend = null)
        }

        /**
         * 打开（或新建）目录持久化副本（测试/演练后端，格式与第五阶段
         * 第 1 批一致）。已存副本的 deviceId 与传入不一致时拒绝打开，
         * 重置设备身份须新建副本目录。
         */
        fun open(directory: File, deviceId: String? = null): SyncReplica {
            val backend = FileReplicaBackend(directory)
            val loaded = backend.load()
            if (loaded != null) {
                if (deviceId != null && deviceId != loaded.deviceId) {
                    throw IllegalArgumentException(
                        "deviceId 与已持久化副本不一致，重置设备身份须新建副本目录"
                    )
                }
                return SyncReplica(loaded, backend)
            }
            require(deviceId == null || deviceId.isNotBlank()) { "deviceId 不得为空" }
            val fresh = ReplicaState(deviceId = deviceId ?: UUID.randomUUID().toString())
            directory.mkdirs()
            backend.persist(fresh)
            return SyncReplica(fresh, backend)
        }

        /**
         * 由已持久化状态重建状态机（业务接入入口）。
         * [backend] 非空时后续状态变更同步落盘（引擎长驻）；业务写入
         * 路径传 null 做 copy-on-write，由调用方同事务提交 [exportState]。
         */
        fun fromState(state: ReplicaState, backend: ReplicaBackend? = null): SyncReplica =
            SyncReplica(state, backend)
    }
}
