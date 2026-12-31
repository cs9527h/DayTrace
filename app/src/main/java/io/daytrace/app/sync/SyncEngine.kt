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
    val errors: List<String> = emptyList()
) {
    /** 本轮是否无失败完成（存在冲突不算失败，冲突是正常事件）。 */
    val succeeded: Boolean get() = failures == 0
}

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
    private val transform: ByteTransform = { _, bytes -> bytes },
    private val inverseTransform: ByteTransform = { _, bytes -> bytes },
    private val requireMultiDeviceSafety: Boolean = true,
    private val expectedSpaceId: String? = null,
    dataKey: ByteArray? = null,
    private val indexPageSize: Int = 128
) {

    private val dataKeyCopy: ByteArray? = dataKey?.copyOf()

    init {
        require(indexPageSize > 0) { "indexPageSize 必须为正数" }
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
            setState(SyncState.PUSHING)
            pushPhase(adapter, counters)
            setState(SyncState.PULLING)
            pullPhase(adapter, counters)
            // 设备确认尽力而为：失败只推迟墓碑回收，不影响本轮结果。
            if (counters.failures == 0) {
                counters.lastSpaceId?.let { spaceId ->
                    writeDeviceAck(adapter, spaceId, counters.lastIndexGeneration)
                }
            }
        } catch (e: Exception) {
            counters.recordFailure(SyncException.Integrity("同步中断: ${e.javaClass.simpleName}"))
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
            setState(SyncState.PUSHING)
            pushPhase(adapter, counters)
            if (counters.failures == 0) {
                counters.lastSpaceId?.let { spaceId ->
                    writeDeviceAck(adapter, spaceId, counters.lastIndexGeneration)
                }
            }
        } catch (e: Exception) {
            counters.recordFailure(SyncException.Integrity("推送中断: ${e.javaClass.simpleName}"))
        }
        return finish(counters)
    }

    /** 只拉取远端增量。只读操作不受多设备写能力门禁限制，也不写设备确认。 */
    @Synchronized
    fun pull(adapter: SyncAdapter): SyncReport {
        checkNotRunning()
        val counters = Counters()
        try {
            setState(SyncState.PULLING)
            pullPhase(adapter, counters)
        } catch (e: Exception) {
            counters.recordFailure(SyncException.Integrity("拉取中断: ${e.javaClass.simpleName}"))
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
        val emptyRemote: Boolean = false
    )

    /**
     * 读空间元数据与索引并完成全部写前检查。抛 [SyncException] 表示
     * 本轮不得写任何对象（[forWrite] 时空远端创建元数据是唯一例外，
     * 且只在确认远端确为空之后）。
     */
    private fun preflight(adapter: SyncAdapter, forWrite: Boolean): Preflight {
        val metaObject = adapter.get(META_KEY)
        if (metaObject == null) {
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
        if (meta.encryptionConfig != encryptionConfigId(meta.spaceId)) {
            throw SyncException.Permanent(
                "远端加密配置与本机不一致（密钥不匹配或加密模式不同），拒绝同步"
            )
        }
        // 全部核对通过后才绑定空间（新设备首次信任在此建立锚点前完成）。
        replica.bindSpace(meta.spaceId)

        val indexObject = adapter.get(INDEX_KEY)
            ?: run {
                if (adapter.list(CHANGE_PREFIX).isNotEmpty()) {
                    throw SyncException.Integrity(
                        "远端存在变更对象但索引缺失，拒绝跟随未知状态"
                    )
                }
                return Preflight(meta, index = null, indexHeadDigest = null)
            }
        val index = decodeIndexObject(indexObject.bytes)
        verifyIndexAgainstMetaAndAnchor(index, meta, sha256Hex(indexObject.bytes))
        return Preflight(meta, index, sha256Hex(indexObject.bytes))
    }

    /** 索引与空间元数据、本地防回滚锚点的一致性校验。 */
    private fun verifyIndexAgainstMetaAndAnchor(
        index: SyncIndex,
        meta: SpaceMeta,
        headDigest: String
    ) {
        if (index.spaceId != meta.spaceId) {
            throw SyncException.Integrity("索引空间与空间元数据不一致，已隔离")
        }
        if (index.protocolVersion > SyncChange.CURRENT_PROTOCOL_VERSION) {
            throw SyncException.Permanent(
                "索引协议版本 ${index.protocolVersion} 高于本机支持，暂停同步并提示升级"
            )
        }
        val anchor = replica.indexAnchor() ?: return // 新设备首次信任边界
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
        val collectedEntities = index.collectedTombstones.map { it.entityId }.toSet()
        for ((changeId, anchorEntry) in anchor.entries) {
            val entry = index.entry(changeId)
            if (entry == null) {
                // 条目消失只允许墓碑远端回收，且删除注册记录必须在场。
                if (anchorEntry.entityId !in collectedEntities) {
                    throw SyncException.Integrity(
                        "远端索引缺少已见变更条目，疑似回滚，暂停同步: $changeId"
                    )
                }
            } else if (entry.objectDigest != anchorEntry.objectDigest) {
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
            if (dataKey != null) SyncCrypto.decrypt(dataKey, bytes, key)
            else inverseTransform(key, bytes)
        } catch (e: SyncException) {
            throw e
        } catch (e: Exception) {
            throw SyncException.Integrity("对象逆变换/认证失败，已隔离: $key")
        }
    }

    private fun decodeIndexObject(bytes: ByteArray): SyncIndex {
        val plain = inverseBytes(INDEX_KEY, bytes)
        return SyncIndexCodec.decodeIndex(String(plain, StandardCharsets.UTF_8))
    }

    private fun encodeIndexObject(adapter: SyncAdapter, index: SyncIndex): ByteArray {
        val plain = SyncIndexCodec.encodeIndex(index).toByteArray(StandardCharsets.UTF_8)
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

    // ---- 推送 ----

    private fun pushPhase(adapter: SyncAdapter, counters: Counters) {
        val pre = try {
            preflight(adapter, forWrite = true)
        } catch (e: SyncException) {
            counters.recordFailure(e)
            return
        }
        counters.lastSpaceId = pre.meta.spaceId
        counters.lastIndexGeneration = pre.index?.generation ?: 0L
        var index = pre.index
        var indexHeadDigest = pre.indexHeadDigest

        // 恢复确认：未完成提交/响应丢失后，变更已在索引中即出队。
        if (index != null) {
            recoverCommitted(adapter, index, counters)
        }
        // 先应用远端墓碑注册记录：与已回收墓碑并发的本地编辑进冲突，
        // 其待推送变更暂缓上传，待用户解决后以支配版本重新推送。
        if (index != null) {
            applyCollected(index, counters)
        }

        val pending = replica.pendingChanges()
        val heldEntityIds = heldByCollectedTombstone()
        val preparedEntries = mutableListOf<IndexEntry>()
        val preparedChanges = mutableListOf<SyncChange>()
        for (change in pending) {
            if (change.entityId in heldEntityIds) continue
            if (index?.entry(change.changeId) != null) continue // 已恢复确认
            try {
                val entry = uploadChange(adapter, pre.meta.spaceId, change, counters)
                preparedEntries += entry
                preparedChanges += change
            } catch (e: SyncException) {
                counters.recordFailure(e)
                // 变更保留在 outbox，继续处理其余变更；重试重放同一对象。
            }
        }

        val collectedToPublish = replica.collectedTombstoneRecords().filter { record ->
            index?.collectedTombstones?.none {
                it.entityId == record.entityId && it.vector.covers(record.vector)
            } ?: true
        }
        val needsGenesis = index == null
        if (preparedEntries.isEmpty() && collectedToPublish.isEmpty() && !needsGenesis) {
            return
        }
        try {
            val committed = casIndex(
                adapter, pre.meta, index, indexHeadDigest,
                commitChangeIds = preparedChanges.map { it.changeId }
                    .ifEmpty { listOf("-index-maintenance-") }
            ) { base ->
                val baseEntries = base?.entries ?: emptyList()
                val existingIds = baseEntries.map { it.changeId }.toSet()
                var nextSeq = base?.nextSeq ?: 1L
                val generation = (base?.generation ?: 0L) + 1L
                val newEntries = preparedEntries
                    .filter { it.changeId !in existingIds }
                    .map { it.copy(seq = nextSeq++, addedGeneration = generation) }
                val collected = mergeCollected(
                    base?.collectedTombstones ?: emptyList(),
                    collectedToPublish
                )
                SyncIndex(
                    spaceId = pre.meta.spaceId,
                    protocolVersion = SyncChange.CURRENT_PROTOCOL_VERSION,
                    generation = generation,
                    parentDigest = base?.plainDigest ?: "-",
                    nextSeq = nextSeq,
                    entries = (baseEntries + newEntries).sortedBy { it.seq },
                    collectedTombstones = collected
                )
            }
            index = committed.first
            indexHeadDigest = committed.second
            counters.lastIndexGeneration = index.generation
            // 索引提交确认后才出队、清日志、推进锚点。
            val committedIds = preparedChanges
                .filter { index.entry(it.changeId) != null }
                .map { it.changeId }
            replica.markPushed(committedIds)
            committedIds.forEach { changeId ->
                index.entry(changeId)?.let {
                    replica.recordRemoteDigest(changeId, it.objectDigest)
                }
            }
            counters.pushed += committedIds.size
            replica.clearPrepared(
                preparedEntries.map { changeKey(it.changeId) } +
                    preparedEntries.flatMap { entry ->
                        entry.blobs.map { BLOB_PREFIX + it.objectId }
                    }
            )
            replica.clearPendingCommit()
            replica.updateIndexAnchor(IndexAnchor.of(index, indexHeadDigest))
        } catch (e: SyncException) {
            counters.recordFailure(e)
            // 未确认提交：全部保留在 outbox，未完成提交对拉取方不可见。
        }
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
        index: SyncIndex,
        counters: Counters
    ) {
        for (change in replica.pendingChanges()) {
            val entry = index.entry(change.changeId) ?: continue
            try {
                val stored = adapter.get(changeKey(change.changeId))
                    ?: throw SyncException.Integrity(
                        "索引引用了不存在的变更对象: ${change.changeId}"
                    )
                if (sha256Hex(stored.bytes) != entry.objectDigest) {
                    throw SyncException.Integrity(
                        "变更对象摘要与索引不一致，已隔离: ${change.changeId}"
                    )
                }
                verifyChangeObject(stored.bytes, change)
                replica.recordRemoteDigest(change.changeId, entry.objectDigest)
                replica.markPushed(listOf(change.changeId))
                counters.pushed++
            } catch (e: SyncException) {
                counters.recordFailure(e)
            }
        }
        val pendingCommit = replica.pendingCommit()
        if (pendingCommit != null &&
            pendingCommit.changeIds.all { index.entry(it) != null }
        ) {
            replica.clearPendingCommit()
        }
    }

    /** 上传一条变更的附件与变更对象（未提交孤儿），返回待入索引条目。 */
    private fun uploadChange(
        adapter: SyncAdapter,
        spaceId: String,
        change: SyncChange,
        counters: Counters
    ): IndexEntry {
        val blobRefs = uploadBlobs(adapter, spaceId, change, counters)
        val key = changeKey(change.changeId)
        val plain = SyncCodec.encodeChange(change).toByteArray(StandardCharsets.UTF_8)

        val existing = adapter.get(key)
        if (existing != null) {
            // 已存在必须校验语义一致才算幂等成功；同 ID 异内容隔离。
            verifyChangeObject(existing.bytes, change)
            return IndexEntry(
                seq = 1L, // 占位，入索引时由 CAS 构建赋真实序号
                addedGeneration = 1L,
                changeId = change.changeId,
                entityId = change.entityId,
                kind = change.kind,
                tombstone = change.isTombstone,
                objectDigest = sha256Hex(existing.bytes),
                sizeBytes = existing.bytes.size.toLong(),
                blobs = blobRefs
            )
        }
        // 每次尝试重新变换：加密模式生成全新 nonce，绝不复用；
        // 对象身份（键）确定，准备日志在上传前持久化。
        val bytes = transformBytes(key, plain)
        checkObjectSize(adapter, bytes.size)
        replica.journalPrepared(
            PreparedObject(key, sha256Hex(bytes), bytes.size.toLong())
        )
        val digest = putIfAbsentVerified(adapter, key, bytes) { stored ->
            verifyChangeObject(stored, change)
        }
        return IndexEntry(
            seq = 1L,
            addedGeneration = 1L,
            changeId = change.changeId,
            entityId = change.entityId,
            kind = change.kind,
            tombstone = change.isTombstone,
            objectDigest = digest,
            sizeBytes = bytes.size.toLong(),
            blobs = blobRefs
        )
    }

    /** 校验远端变更对象解密/解码后与期望变更逐字段一致。 */
    private fun verifyChangeObject(bytes: ByteArray, expected: SyncChange) {
        val text = String(
            inverseBytes(changeKey(expected.changeId), bytes),
            StandardCharsets.UTF_8
        )
        val decoded = SyncCodec.decodeChange(text)
        if (decoded != expected) {
            throw SyncException.Integrity(
                "同一变更 ID 内容不一致，已隔离: ${expected.changeId}"
            )
        }
    }

    /** 先传附件本体：远端已存在须读回校验认证与明文哈希才跳过。 */
    private fun uploadBlobs(
        adapter: SyncAdapter,
        spaceId: String,
        change: SyncChange,
        counters: Counters
    ): List<BlobRef> {
        val payload = change.payload as? EntryPayload ?: return emptyList()
        val refs = mutableListOf<BlobRef>()
        for (hash in payload.photoHashes.distinct()) {
            val key = blobKeyFor(spaceId, hash)
            val objectId = key.removePrefix(BLOB_PREFIX)
            val existing = adapter.get(key)
            if (existing != null) {
                verifyBlobObject(key, existing.bytes, hash)
                refs += BlobRef(
                    objectId,
                    sha256Hex(existing.bytes),
                    existing.bytes.size.toLong()
                )
                continue
            }
            val local = replica.getBlob(hash)
                ?: throw SyncException.Permanent("本地缺少附件本体，暂不推送变更: $hash")
            val bytes = transformBytes(key, local)
            checkObjectSize(adapter, bytes.size)
            replica.journalPrepared(
                PreparedObject(key, sha256Hex(bytes), bytes.size.toLong())
            )
            var uploadedHere = false
            val digest = putIfAbsentVerified(adapter, key, bytes, onUploaded = {
                uploadedHere = true
            }) { stored ->
                verifyBlobObject(key, stored, hash)
            }
            if (uploadedHere) counters.blobsUploaded++
            val storedSize = if (digest == sha256Hex(bytes)) {
                bytes.size.toLong()
            } else {
                adapter.head(key)?.sizeBytes ?: bytes.size.toLong()
            }
            refs += BlobRef(objectId, digest, storedSize)
        }
        return refs
    }

    /** 校验远端附件对象：认证解密后明文哈希必须等于期望哈希。 */
    private fun verifyBlobObject(key: String, bytes: ByteArray, expectedHash: String) {
        val plain = inverseBytes(key, bytes)
        if (sha256Hex(plain) != expectedHash) {
            throw SyncException.Integrity("远端附件内容与期望不一致，已隔离: $key")
        }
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
    ): String {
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
            return sha256Hex(stored.bytes)
        }
        if (written) {
            onUploaded()
            return sha256Hex(bytes)
        }
        val stored = adapter.get(key)
            ?: throw SyncException.Transient("对象已存在但读回失败: $key")
        verify(stored.bytes)
        return sha256Hex(stored.bytes)
    }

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
        build: (SyncIndex?) -> SyncIndex
    ): Pair<SyncIndex, String> {
        var base = initialIndex
        var baseHeadDigest = initialHeadDigest
        var lastFailure: SyncException? = null
        repeat(MAX_CAS_ATTEMPTS) {
            val next = build(base)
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
                return next to nextDigest
            }
            // CAS 竞争失败：读回最新索引，校验后合并重试，绝不覆盖。
            val stored = adapter.get(INDEX_KEY)
                ?: throw SyncException.Transient("索引条件写竞争后读回失败")
            if (sha256Hex(stored.bytes) == nextDigest) {
                return next to nextDigest
            }
            val latest = decodeIndexObject(stored.bytes)
            verifyIndexAgainstMetaAndAnchor(latest, meta, sha256Hex(stored.bytes))
            if (base != null && latest.generation < base.generation) {
                throw SyncException.Integrity("索引世代倒退，疑似回滚，暂停同步")
            }
            base = latest
            baseHeadDigest = sha256Hex(stored.bytes)
        }
        throw lastFailure
            ?: SyncException.Transient("索引条件写竞争重试耗尽，队列保留待重试")
    }

    // ---- 拉取 ----

    private fun pullPhase(adapter: SyncAdapter, counters: Counters) {
        val pre = try {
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
        recoverCommitted(adapter, index, counters)

        var pullFailed = false
        var stopped = false
        val entries = index.entries.sortedBy { it.seq }
        // 分页游标：按条目序号分片处理，游标持久化供诊断与续拉定位；
        // 已见集合保证重复分页无副作用。
        for (page in entries.chunked(indexPageSize)) {
            if (stopped) break
            for (entry in page) {
                if (replica.isSeen(entry.changeId)) {
                    try {
                        replica.recordRemoteDigest(entry.changeId, entry.objectDigest)
                        counters.duplicatesSkipped++
                    } catch (e: SyncException) {
                        counters.recordFailure(e)
                        pullFailed = true
                    }
                    continue
                }
                try {
                    val stored = adapter.get(changeKey(entry.changeId))
                        ?: throw SyncException.Transient(
                            "索引引用的变更对象读取不到: ${entry.changeId}"
                        )
                    if (sha256Hex(stored.bytes) != entry.objectDigest) {
                        throw SyncException.Integrity(
                            "变更对象摘要与索引不一致，已隔离: ${entry.changeId}"
                        )
                    }
                    val text = String(
                        inverseBytes(changeKey(entry.changeId), stored.bytes),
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
                    // 先备齐并校验附件，再应用变更；失败不应用、不推进游标。
                    downloadBlobs(adapter, pre.meta.spaceId, change, entry, counters)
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
                    // 协议版本过新等永久失败：暂停本轮拉取，不跳过该变更。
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

        // 墓碑注册记录在变更之后应用：本地并发编辑与已回收墓碑进冲突。
        if (!stopped) {
            applyCollected(index, counters)
        }
        if (!pullFailed) {
            replica.updateIndexAnchor(IndexAnchor.of(index, headDigest))
            val pendingCommit = replica.pendingCommit()
            if (pendingCommit != null &&
                pendingCommit.changeIds.all { index.entry(it) != null }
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

    /** 下载变更引用的缺失附件，逐个校验对象摘要、认证与明文哈希后才存入本地。 */
    private fun downloadBlobs(
        adapter: SyncAdapter,
        spaceId: String,
        change: SyncChange,
        entry: IndexEntry,
        counters: Counters
    ) {
        val payload = change.payload as? EntryPayload ?: return
        for (hash in payload.photoHashes.distinct()) {
            if (replica.hasBlob(hash)) continue
            val key = blobKeyFor(spaceId, hash)
            val ref = entry.blobs.firstOrNull { it.objectId == key.removePrefix(BLOB_PREFIX) }
            val stored = adapter.get(key)
                ?: throw SyncException.Transient("远端缺少附件本体: $key")
            if (ref != null && sha256Hex(stored.bytes) != ref.objectDigest) {
                throw SyncException.Integrity("附件对象摘要与索引不一致，已隔离: $key")
            }
            val plain = inverseBytes(key, stored.bytes)
            if (sha256Hex(plain) != hash) {
                throw SyncException.Integrity("附件哈希不符，已隔离不入本地: $key")
            }
            replica.putBlob(plain)
            counters.blobsDownloaded++
        }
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

        val pre = preflight(adapter, forWrite = false)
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
                val tombstoneEntry = index.entries.firstOrNull {
                    it.changeId == record.lastChangeId
                } ?: return@filter false
                acks.values.all { it.indexGeneration >= tombstoneEntry.addedGeneration }
            }
        if (candidates.isEmpty()) return emptyList()

        val candidateEntityIds = candidates.map { it.entityId }.toSet()
        val removedEntries = index.entries.filter { it.entityId in candidateEntityIds }
        // 删对象清单先落日志：CAS 后崩溃也能续删孤儿。
        replica.journalObjectDeletions(removedEntries.map { changeKey(it.changeId) })
        val committed = casIndex(
            adapter, pre.meta, index, headDigest,
            commitChangeIds = candidates.map { it.lastChangeId }
        ) { base ->
            val baseIndex = base ?: index
            SyncIndex(
                spaceId = pre.meta.spaceId,
                protocolVersion = SyncChange.CURRENT_PROTOCOL_VERSION,
                generation = baseIndex.generation + 1L,
                parentDigest = baseIndex.plainDigest,
                nextSeq = baseIndex.nextSeq,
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
            try {
                adapter.delete(changeKey(entry.changeId))
                deleted += changeKey(entry.changeId)
            } catch (_: SyncException) {
                // 孤儿对象不被索引引用，下次回收续删。
            }
        }
        replica.clearObjectDeletions(deleted)
        return candidates.map { it.entityId }
    }

    private class Counters {
        var pushed = 0
        var pulled = 0
        var conflicts = 0
        var failures = 0
        var blobsUploaded = 0
        var blobsDownloaded = 0
        var duplicatesSkipped = 0
        var staleSkipped = 0
        var lastSpaceId: String? = null
        var lastIndexGeneration: Long = 0L
        val errors = mutableListOf<String>()

        fun recordFailure(e: SyncException) {
            failures++
            errors += "${e.javaClass.simpleName}: ${e.message}"
        }

        fun toReport(state: SyncState): SyncReport = SyncReport(
            pushed = pushed,
            pulled = pulled,
            conflicts = conflicts,
            failures = failures,
            blobsUploaded = blobsUploaded,
            blobsDownloaded = blobsDownloaded,
            duplicatesSkipped = duplicatesSkipped,
            staleSkipped = staleSkipped,
            state = state,
            errors = errors.toList()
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

        /** 变更对象键：只含 changeId，不泄露内容信息。 */
        fun changeKey(changeId: String): String = "$CHANGE_PREFIX$changeId$CHANGE_SUFFIX"

        /**
         * 未加密模式附件对象键：明文哈希寻址去重。
         * 加密模式禁止使用本键，须用 [encryptedBlobKey]。
         */
        fun blobKey(hash: String): String = "$BLOB_PREFIX$hash"

        /** 加密模式附件对象键：HMAC 密钥化标识，不暴露明文哈希。 */
        fun encryptedBlobKey(
            dataKey: ByteArray,
            spaceId: String,
            plaintextHash: String
        ): String = BLOB_PREFIX + SyncCrypto.blobObjectId(dataKey, spaceId, plaintextHash)

        /** 设备确认对象键：只含随机 deviceId。 */
        fun deviceKey(deviceId: String): String = "$DEVICE_PREFIX$deviceId$CHANGE_SUFFIX"
    }
}
