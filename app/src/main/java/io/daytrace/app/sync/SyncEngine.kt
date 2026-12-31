package io.daytrace.app.sync

import java.nio.charset.StandardCharsets

/**
 * 字节变换钩子：上传前对对象字节做变换、下载后逆变换。
 * 第一个参数是该对象在远端的键（changes/<changeId>.sync 或 blobs/<sha256>），
 * 端到端加密在此注入（transform=加密、inverseTransform=解密）并把对象键
 * 绑定为认证附加数据（AAD，见 SyncCrypto.encrypt/decrypt 的 objectKey）：
 * 密文被渠道方搬到另一个对象键下时解密认证必然失败，无法张冠李戴。
 * 引擎不感知密钥、算法与封装格式；默认恒等变换即明文同步。
 * 约定：对同一键 k，inverseTransform(k, transform(k, x)) 必须逐字节等于 x；
 * 换键逆变换不保证成立（加密实现下应认证失败并抛错，不得返回伪明文）。
 */
typealias ByteTransform = (key: String, bytes: ByteArray) -> ByteArray

/**
 * 一轮同步的计数报告。失败不丢队列：失败的变更仍留在 outbox，
 * 下一轮重试重放同一变更对象（同 ID、同内容）。
 *
 * @property pushed 成功推送（含远端已存在的幂等成功）的变更数。
 * @property pulled 成功应用到本地的远端变更数（含进入冲突的）。
 * @property conflicts 本轮新产生的冲突数。
 * @property failures 本轮失败操作数（瞬时/永久/完整性合计，明细见 [errors]）。
 * @property blobsUploaded 本轮实际上传的附件本体数（已存在去重跳过的不计）。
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
 * 推送顺序与幂等：每条变更先传其引用的附件本体（blobs/<sha256>，
 * 内容寻址去重，已存在跳过），再以 putIfAbsent 写不可变变更对象
 * （changes/<changeId>.sync）；任一步失败该变更保留在 outbox，
 * 重试重放同一对象，已存在视为成功。附件缺失本地副本时不推送变更，
 * 保证远端永不出现引用缺失附件的变更。
 *
 * 拉取增量：列举 changes/ 前缀，跳过游标（已见 changeId 集合）中的变更；
 * 新变更先下载并校验其附件（哈希不符按完整性失败隔离、不应用、不推进游标），
 * 再按版本向量应用到本地副本。乱序到达由版本向量处理：支配替换、
 * 被支配跳过、并发进冲突。协议版本过新时暂停本轮拉取，不跳过该变更。
 *
 * 加密钩子：推变更对象传其 changes/ 键、推附件传其 blobs/ 键，拉取时
 * 传实际读取的对象键逆变换，使加密实现能把键绑定为 AAD（见 [ByteTransform]）。
 *
 * 能力门禁：[requireMultiDeviceSafety] 为 true 且适配器能力不满足多设备
 * 写安全时，推送被拒绝（抛 [SyncException.Capability]，状态置
 * [SyncState.BLOCKED]），不静默降级；只读拉取仍可单独调用 [pull]。
 *
 * 全部公开方法同步阻塞且互斥，调用方负责放到后台线程；
 * 同步进行中重入抛 [IllegalStateException]。
 */
class SyncEngine(
    private val replica: SyncReplica,
    private val transform: ByteTransform = { _, bytes -> bytes },
    private val inverseTransform: ByteTransform = { _, bytes -> bytes },
    private val requireMultiDeviceSafety: Boolean = true
) {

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
     * 完整一轮同步：先推后拉。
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
        } catch (e: Exception) {
            counters.recordFailure(SyncException.Integrity("推送中断: ${e.javaClass.simpleName}"))
        }
        return finish(counters)
    }

    /** 只拉取远端增量。只读操作不受多设备写能力门禁限制。 */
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

    // ---- 推送 ----

    private fun pushPhase(adapter: SyncAdapter, counters: Counters) {
        for (change in replica.pendingChanges()) {
            try {
                uploadBlobs(adapter, change, counters)
                val bytes = transformSafe(
                    changeKey(change.changeId),
                    SyncCodec.encodeChange(change).toByteArray(StandardCharsets.UTF_8)
                )
                checkObjectSize(adapter, bytes.size)
                // 已存在返回 false：不可变对象幂等成功，同样出队。
                adapter.putIfAbsent(changeKey(change.changeId), bytes)
                replica.markPushed(listOf(change.changeId))
                counters.pushed++
            } catch (e: SyncException) {
                counters.recordFailure(e)
                // 变更保留在 outbox，继续处理其余变更；重试重放同一对象。
            }
        }
    }

    /** 先传附件本体：内容寻址去重，远端已存在则跳过本体。 */
    private fun uploadBlobs(adapter: SyncAdapter, change: SyncChange, counters: Counters) {
        val payload = change.payload as? EntryPayload ?: return
        for (hash in payload.photoHashes) {
            if (adapter.head(blobKey(hash)) != null) continue
            val local = replica.getBlob(hash)
                ?: throw SyncException.Permanent("本地缺少附件本体，暂不推送变更: $hash")
            val bytes = transformSafe(blobKey(hash), local)
            checkObjectSize(adapter, bytes.size)
            if (adapter.putIfAbsent(blobKey(hash), bytes)) {
                counters.blobsUploaded++
            }
        }
    }

    /** 加密钩子异常（如 AEAD 认证失败）统一包装为完整性失败，不穿透引擎。 */
    private fun transformSafe(key: String, bytes: ByteArray): ByteArray = try {
        transform(key, bytes)
    } catch (e: SyncException) { throw e }
    catch (e: Exception) { throw SyncException.Integrity("对象变换失败: $key") }

    private fun inverseTransformSafe(key: String, bytes: ByteArray): ByteArray = try {
        inverseTransform(key, bytes)
    } catch (e: SyncException) { throw e }
    catch (e: Exception) { throw SyncException.Integrity("对象逆变换/认证失败，已隔离: $key") }

    private fun checkObjectSize(adapter: SyncAdapter, size: Int) {
        if (size.toLong() > adapter.capabilities.maxObjectBytes) {
            throw SyncException.Permanent(
                "对象大小 $size 超过渠道上限 ${adapter.capabilities.maxObjectBytes}"
            )
        }
    }

    // ---- 拉取 ----

    private fun pullPhase(adapter: SyncAdapter, counters: Counters) {
        val metas = try {
            adapter.list(CHANGE_PREFIX)
        } catch (e: SyncException) {
            counters.recordFailure(e)
            return
        }
        for (meta in metas.sortedBy { it.key }) {
            val changeId = parseChangeId(meta.key)
            if (changeId == null) {
                counters.recordFailure(
                    SyncException.Integrity("远端变更对象键非法: ${meta.key}")
                )
                continue
            }
            if (replica.isSeen(changeId)) {
                counters.duplicatesSkipped++
                continue
            }
            try {
                val stored = adapter.get(meta.key)
                    ?: throw SyncException.Transient("列举到的变更对象读取不到: $changeId")
                val text = String(inverseTransformSafe(meta.key, stored.bytes), StandardCharsets.UTF_8)
                val change = SyncCodec.decodeChange(text)
                if (change.changeId != changeId) {
                    throw SyncException.Integrity(
                        "变更对象键与内容 ID 不一致: $changeId"
                    )
                }
                // 先备齐并校验附件，再应用变更；附件失败则不应用、不推进游标，下轮重试。
                downloadBlobs(adapter, change, counters)
                when (replica.applyRemote(change)) {
                    ApplyOutcome.APPLIED -> counters.pulled++
                    ApplyOutcome.CONFLICT -> {
                        counters.pulled++
                        counters.conflicts++
                    }
                    ApplyOutcome.DUPLICATE -> counters.duplicatesSkipped++
                    ApplyOutcome.STALE -> counters.staleSkipped++
                }
                replica.markSeen(listOf(changeId))
            } catch (e: SyncException.Permanent) {
                // 协议版本过新等永久失败：暂停本轮拉取，不跳过该变更应用后续变更。
                counters.recordFailure(e)
                break
            } catch (e: SyncException) {
                counters.recordFailure(e)
            }
        }
    }

    /** 下载变更引用的缺失附件，逐个校验 SHA-256 后才存入本地。 */
    private fun downloadBlobs(adapter: SyncAdapter, change: SyncChange, counters: Counters) {
        val payload = change.payload as? EntryPayload ?: return
        for (hash in payload.photoHashes) {
            if (replica.hasBlob(hash)) continue
            val stored = adapter.get(blobKey(hash))
                ?: throw SyncException.Transient("远端缺少附件本体: $hash")
            val plain = inverseTransformSafe(blobKey(hash), stored.bytes)
            if (sha256Hex(plain) != hash) {
                throw SyncException.Integrity("附件哈希不符，已隔离不入本地: $hash")
            }
            replica.putBlob(plain)
            counters.blobsDownloaded++
        }
    }

    private fun parseChangeId(key: String): String? {
        if (!key.startsWith(CHANGE_PREFIX) || !key.endsWith(CHANGE_SUFFIX)) return null
        val id = key.removePrefix(CHANGE_PREFIX).removeSuffix(CHANGE_SUFFIX)
        return id.takeIf { it.isNotBlank() && '/' !in it }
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

        private const val CHANGE_SUFFIX = ".sync"

        /** 变更对象键：只含 changeId，不泄露内容信息。 */
        fun changeKey(changeId: String): String = "$CHANGE_PREFIX$changeId$CHANGE_SUFFIX"

        /** 附件对象键：内容哈希寻址，天然去重。 */
        fun blobKey(hash: String): String = "$BLOB_PREFIX$hash"
    }
}
