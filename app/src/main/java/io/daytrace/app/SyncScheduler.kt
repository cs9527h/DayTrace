package io.daytrace.app

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.daytrace.app.sync.OneDriveSyncAdapter
import io.daytrace.app.sync.StreamingSyncAdapter
import io.daytrace.app.sync.SyncAdapter
import io.daytrace.app.sync.SyncEngine
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.SyncReport
import java.io.File
import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * 实验同步运行器与后台调度（默认关闭，未启用不启动任何任务）。
 *
 * 调度原则：
 * - 手动同步、保存后合并调度（唯一任务 KEEP 合并）、自动定期
 *   （6 小时，WorkManager 最小周期约束内）、启动时检查待同步队列；
 * - 失败指数退避由 WorkManager 承担（起始 1 分钟，上限系统决定），
 *   永久/完整性失败不重试、记录错误等待用户处理；
 * - 仅 Wi-Fi 选项映射为 UNMETERED 约束（联网渠道适用；本地目录
 *   本身不联网，开启后本地同步也会等非计量网络）；
 * - 不常驻、不轮询、不使用前台服务；停止同步取消全部相关任务；
 * - 同步在 IO 线程运行，不阻塞日记编辑与保存。
 *
 * 明文同步（0.2.5）：登录网盘即合并上传/下载，换机登录同一账号
 * 自动拉取；不再创建/读取/上传数据密钥，不做设备登记与轮换。
 * 能力探针结果缓存，账号/位置不变不重探。旧版加密空间迁移时
 * 才用已有旧钥匙读一次转明文。凭据只从 Keystore 包装存储读取。
 */
internal object SyncRunner {
    private val sessionLock = Mutex()
    private val relayLock = Mutex()
    private val oneDriveHeads = java.util.concurrent.ConcurrentHashMap<String, OneDriveSyncAdapter.HeadCache>()

    suspend fun <T> exclusive(action: suspend () -> T): T = sessionLock.withLock { action() }

    suspend fun runOnce(
        context: Context, mergeFirst: Boolean = false, onlyTarget: String? = null
    ): SyncReport? = exclusive {
        withContext(Dispatchers.IO) {
            val root = SyncExperimentConfig(context)
            if (!root.enabled) return@withContext null
            val all = root.targets()
            val targets = all.filter { it.enabled && (onlyTarget == null || it.id == onlyTarget) }
            if (targets.isEmpty()) return@withContext null
            val store = Store.get(context)
            if (!store.syncStatus().appearanceSync && targets.any { it.channelId != "local" && it.channelId != "server" }) {
                store.setAppearanceSync(true)
            }
            val active = root.activeTargetId
            val multi = all.count { it.enabled } > 1
            try {
                val results = runParallel(targets) { target ->
                    val scoped = SyncExperimentConfig(context, target.id).apply {
                        applyTarget(target)
                        enabled = true
                        previewOnlyPhotos = root.previewOnlyPhotos
                    }
                    val primary = target.id == active
                    val session = store.openTargetReplica(target, primary)
                    val report = runLocked(context, mergeFirst && primary, scoped, session.replica,
                        primary, multi, onlyTarget != null)
                    Triple(scoped, session, report)
                }
                // 先完成主库网络轮次，再串行提交其余网盘，避免互相使游标失效。
                val reports = targets.zip(results).map { (target, result) ->
                    try {
                        val (config, session, report) = result.getOrThrow()
                        session.commit()
                        root.updateTarget(target.id) {
                            it.copy(params = SyncChannelParams.fromConfig(config).toMap(),
                                lastSyncAt = config.lastSyncAt, lastError = config.lastError,
                                plaintextVerifiedFor = config.plaintextVerifiedFor,
                                remaining = maxOf(report.remaining, session.replica.pendingChanges().size))
                        }
                        if (active == target.id) {
                            root.putChannelParams(SyncChannelParams.fromConfig(config).toMap())
                            root.lastSyncAt = config.lastSyncAt
                            root.lastError = config.lastError
                            root.plaintextVerifiedFor = config.plaintextVerifiedFor
                        }
                        report
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val message = syncProblemText(e, SyncChannel.fromId(target.channelId))
                        root.updateTarget(target.id) { it.copy(lastError = message) }
                        if (active == target.id) root.lastError = message
                        if (targets.size == 1) throw e
                        SyncReport(failures = 1, errors = listOf(message),
                            problem = io.daytrace.app.sync.SyncProblem.from(e))
                    }
                }
                val merged = reports.reduce { a, b ->
                    a.copy(pushed = a.pushed + b.pushed, pulled = a.pulled + b.pulled,
                        conflicts = a.conflicts + b.conflicts, failures = a.failures + b.failures,
                        blobsUploaded = a.blobsUploaded + b.blobsUploaded,
                        blobsDownloaded = a.blobsDownloaded + b.blobsDownloaded,
                        duplicatesSkipped = a.duplicatesSkipped + b.duplicatesSkipped,
                        staleSkipped = a.staleSkipped + b.staleSkipped,
                        state = if (b.conflicts > 0 || !b.succeeded) b.state else a.state,
                        errors = a.errors + b.errors, problem = a.problem ?: b.problem,
                        backgroundPending = a.backgroundPending || b.backgroundPending,
                        remaining = a.remaining + b.remaining)
                }
                val relay = multi && merged.pulled > 0
                if (relay || reports.any { it.succeeded && it.backgroundPending }) {
                    SyncScheduler.enqueueContinuation(context)
                } else if (merged.succeeded && merged.conflicts == 0 && root.previewOnlyPhotos &&
                    merged.pushed + merged.pulled > 0 && onlyTarget == null && targets.any { it.id == active }) {
                    runCatching { store.clearOriginalCache() }
                }
                merged
            } finally {
                SyncProgressBus.state.value = null
            }
        }
    }

    internal suspend fun <T, R> runParallel(
        targets: List<T>, action: suspend (T) -> R
    ): List<Result<R>> = supervisorScope {
        targets.map { target ->
            async(Dispatchers.IO) {
                try {
                    Result.success(action(target))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
        }.awaitAll()
    }

    private suspend fun runLocked(
        context: Context, mergeFirst: Boolean, config: SyncExperimentConfig,
        replica: io.daytrace.app.sync.SyncReplica, primary: Boolean, multi: Boolean, first: Boolean
    ): SyncReport {
        val spaceId = checkNotNull(config.spaceId)
        val channel = SyncChannel.fromId(config.channelId)
        var params = SyncChannelParams.fromConfig(config)
        val store = Store.get(context)
        try {
            val credentials = SyncCredentialStore(context).load(spaceId, channel)
            val adapter = SyncChannels.buildAdapter(
                context, channel, params, credentials, spaceId, config.treeUri
            )
            if (adapter is OneDriveSyncAdapter) {
                adapter.heads = oneDriveHeads.getOrPut(spaceId) { OneDriveSyncAdapter.HeadCache(spaceId) }
            }
            // 探针结果缓存：账号/位置不变不重探，失败后失效重探。
            val caps = SyncChannels.probeCached(
                config, channel, params, credentials, spaceId,
                config.treeUri, adapter
            )
            SyncChannels.requireWritable(caps)
            val resolved = params.withRoute(adapter)
            if (resolved != params) {
                params = resolved
                config.putChannelParams(params.toMap())
            }
            // 旧版加密空间先转明文（能读才转，读不了如实提示不作废）。
            // 已确认明文的空间跳过重复读元数据，无变化同步少一轮请求。
            val plaintextMark = channel.id + ":" +
                params.fingerprint(channel, spaceId, config.treeUri) + ":" + spaceId
            // 明文标记只对对象网盘生效：自建服务器有密钥轮换，
            // 轮换后远端元数据会变，每轮都必须重新核对转换。
            val objectChannel = channel in setOf(
                SyncChannel.ONEDRIVE, SyncChannel.S3, SyncChannel.WEBDAV
            )
            if (!objectChannel || config.plaintextVerifiedFor != plaintextMark) {
                SyncPlaintext.ensurePlaintext(context, adapter, store, spaceId, replica) {
                    if (primary) SyncProgressBus.state.value = it
                }
                if (objectChannel) config.plaintextVerifiedFor = plaintextMark
            }
            // 仅预览只适用于明文对象网盘（OneDrive/S3/WebDAV）：
            // 自建服务器/本地目录的原图下载路径不同，清掉本地原图
            // 会让点开下载无路可走，这两个渠道保持原图在本地。
            val previewOnly = config.previewOnlyPhotos && channel in setOf(
                SyncChannel.ONEDRIVE, SyncChannel.S3, SyncChannel.WEBDAV
            )
            val pushLimit = if (first) 4 else 20
            // 中继照片时只取本批待传且本机缺失的原图，避免添加网盘时先下载整个图库。
            if (multi) {
                val needed = replica.pendingChanges().take(pushLimit).flatMap {
                    (it.payload as? io.daytrace.app.sync.EntryPayload)?.photoHashes.orEmpty()
                }.filterNot { replica.hasBlob(it) }.toSet()
                if (needed.isNotEmpty()) relayLock.withLock {
                    val ids = store.database { hashes().filterValues { it in needed }.keys }
                    retrieve(context, ids, config.activeTargetId)
                }
            }
            val engine = SyncEngine(
                replica = replica,
                requireMultiDeviceSafety = true,
                expectedSpaceId = spaceId,
                dataKey = null,
                previewOnlyPhotos = previewOnly,
                // 所有渠道同一逻辑：只传变化，每轮限批，首次全量
                // 后台慢慢续传，不阻塞设置页与日记使用。
                pushBatchLimit = pushLimit,
                pullBatchLimit = if (first) 8 else 40,
                migrationBatchLimit = 8
            )
            engine.onProgress = { if (primary) SyncProgressBus.state.value = it }
            // On joining an existing space read its history before publishing local
            // entries. A broken remote must not receive local changes during fallback.
            if (mergeFirst) config.mergePending = true
            val initial = if (config.mergePending) engine.pull(adapter) else null
            if (initial != null && initial.succeeded && !initial.backgroundPending) {
                config.mergePending = false
            }
            var report = if (initial == null) engine.sync(adapter)
                else if (!initial.succeeded || initial.backgroundPending || initial.conflicts > 0) initial
                else engine.sync(adapter).let { result ->
                    result.copy(pulled = initial.pulled + result.pulled,
                        conflicts = initial.conflicts + result.conflicts)
                }
            val conflicted = report.state == io.daytrace.app.sync.SyncState.CONFLICTED || report.conflicts > 0
            if (report.succeeded && !conflicted) {
                if (!previewOnly && objectChannel && primary) {
                    // 自动下载原图也限批后台续传，不拖住本轮同步。
                    val missing = store.remoteOnlyPhotoIds()
                    if (multi) relayLock.withLock { retrieve(context, missing.take(8)) }
                    else missing.take(8).forEach { fetchOneOriginal(store, adapter, it) }
                    if (missing.size > 8) report = report.copy(
                        backgroundPending = true, remaining = report.remaining + missing.size - 8
                    )
                }
                if (objectChannel && !report.backgroundPending && config.lastSyncAt == 0L &&
                    SyncSpaceDirectory.matches(params, channel, spaceId)) {
                    val directory = SyncSpaceDirectory.adapter(
                        context, channel, params, SyncCredentialStore(context).load(spaceId, channel),
                        spaceId, adapter
                    )
                    SyncSpaceDirectory.publish(directory, spaceId)
                }
                if (previewOnly) {
                    // 可重建的本地缓存维护单独重试，不吞掉原图或空间发布错误。
                    runCatching { uploadMissingThumbs(context, store, adapter, spaceId) }
                }
            }
            when {
                report.succeeded && conflicted ->
                    config.lastError = "有不同版本的日记需要你确认。"
                report.succeeded && report.backgroundPending -> {
                    config.lastError = null
                    config.pausedForKey = false
                }
                report.succeeded -> {
                    config.lastSyncAt = System.currentTimeMillis()
                    config.lastError = null
                    config.pausedForKey = false
                }
                else -> {
                    config.lastError = "同步未完成，请检查网盘后重试。" +
                        (report.problem?.let { "（" + it.diagnostic("同步") + "）" } ?: "")
                    SyncChannels.invalidateProbeCache(config)
                }
            }
            return report
        } catch (e: IOException) {
            val failure = SyncException.Transient("原图读写中断", e)
            config.lastError = syncProblemText(failure, channel)
            throw failure
        } catch (e: SyncException) {
            SyncChannels.invalidateProbeCache(config)
            config.lastError = syncProblemText(e, channel)
            throw e
        }
    }

    /**
     * 点开图片按需下载原图到本地缓存（仅预览模式）。原图已在
     * 本地直接返回；未开启同步/网盘没有原图时抛人话错误，
     * 预览与日记文字不受影响。与同步共用会话锁，不并发写文件。
     */
    suspend fun fetchOriginal(context: Context, photoId: String): File {
        fetchOriginals(context, listOf(photoId))
        return Store.get(context).file(photoId)
    }

    /** 每个目标只建立一次连接。某个网盘不可达时继续尝试其他已启用网盘。 */
    suspend fun fetchOriginals(context: Context, photoIds: Collection<String>) {
        if (photoIds.isEmpty()) return
        exclusive { withContext(Dispatchers.IO) { retrieve(context, photoIds) } }
    }

    private suspend fun retrieve(context: Context, photoIds: Collection<String>, exclude: String? = null) {
        val store = Store.get(context)
        val missing = photoIds.filterNot { store.originalPresent(it) }.toMutableSet()
        if (missing.isEmpty()) return
        val root = SyncExperimentConfig(context)
        if (!root.enabled) throw SyncException.Permanent("请先开启网盘同步")
        var failure: Exception? = null
        for (target in root.targets().filter { it.enabled && it.id != exclude }.sortedByDescending { it.id == root.activeTargetId }) {
            try {
                val config = SyncExperimentConfig(context, target.id).apply { applyTarget(target) }
                val channel = SyncChannel.fromId(target.channelId)
                val params = SyncChannelParams.fromConfig(config)
                val credentials = SyncCredentialStore(context).load(target.spaceId, channel)
                val adapter = SyncChannels.buildAdapter(context, channel, params, credentials,
                    target.spaceId, target.treeUri)
                if (target.plaintextVerifiedFor == null) {
                    val meta = SyncPlaintext.remoteMeta(adapter)
                    if (meta == null || meta.spaceId != target.spaceId || SyncPlaintext.isLegacyEncrypted(meta)) {
                        throw SyncException.Permanent("请先在此网盘完成一次同步")
                    }
                }
                for (id in missing.toList()) {
                    try {
                        fetchOneOriginal(store, adapter, id)
                        missing.remove(id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failure = e
                    }
                }
                if (missing.isEmpty()) return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e
            }
        }
        throw failure ?: SyncException.Permanent("未找到原图，请检查网盘")
    }

    /** 从网盘下载一张原图，校验哈希后原子落本地缓存并补预览。 */
    private suspend fun fetchOneOriginal(
        store: Store,
        adapter: SyncAdapter,
        photoId: String
    ) {
        val hash = store.photoHash(photoId)
            ?: throw IOException("照片登记缺失，无法下载原图")
        val target = store.file(photoId)
        target.parentFile!!.mkdirs()
        val tmp = File(target.parentFile, ".tmp-$photoId")
        try {
            val streaming = adapter as? StreamingSyncAdapter
            // 带扩展名新键优先，旧无后缀键兜底（迁移未完成时）；
            // 候选不存在才试下一个，内容哈希校验不符直接报错。
            var actual: String? = null
            for (key in SyncEngine.plainBlobCandidateKeys(hash)) {
                actual = if (streaming != null) {
                    val input = streaming.openStream(key) ?: continue
                    input.use { it.writeLimited(tmp, PHOTO_LIMIT) }
                } else {
                    val stored = adapter.get(key) ?: continue
                    if (stored.bytes.size.toLong() !in 1..PHOTO_LIMIT) {
                        throw SyncException.Integrity("网盘原图大小非法")
                    }
                    tmp.outputStream().use { out ->
                        out.write(stored.bytes)
                        out.fd.sync()
                    }
                    java.security.MessageDigest.getInstance("SHA-256")
                        .digest(stored.bytes)
                        .joinToString("") { b -> "%02x".format(b) }
                }
                break
            }
            if (actual == null) {
                throw SyncException.Transient("网盘里找不到这张原图")
            }
            if (actual != hash) {
                throw SyncException.Integrity("下载的原图校验不符，已丢弃")
            }
            check(tmp.renameTo(target) || target.isFile) { "无法保存原图" }
        } finally {
            tmp.delete()
        }
        // 预览被清过时顺手重新生成，列表恢复可看。
        if (!store.thumb(photoId).isFile) {
            runCatching {
                val work = File(store.context.cacheDir, "thumb-$photoId")
                try {
                    target.copyTo(work, overwrite = true)
                    val image = prepare(work, false)
                    // 只取缩略图：把生成的预览移到 thumbs/。
                    val generated = File(work.path + ".thumb")
                    val thumbTarget = store.thumb(photoId)
                    thumbTarget.parentFile!!.mkdirs()
                    if (generated.isFile && !thumbTarget.isFile) {
                        check(generated.renameTo(thumbTarget))
                    }
                    image.original.delete()
                } finally {
                    work.delete()
                    File(work.path + ".thumb").delete()
                }
            }
            store.revision.value += 1
        }
    }


    /**
     * 旧数据补传缩略图：本地有预览、网盘还没有的逐张补传，
     * 其他设备之后仅预览拉取不用下原图。尽力而为，不阻断同步。
     */
    private suspend fun uploadMissingThumbs(
        context: Context,
        store: Store,
        adapter: SyncAdapter,
        spaceId: String
    ) {
        val hashes = store.database { hashes() }
        // 本地标记已补传过的缩略图（按空间隔离），每张只传一次，
        // 不拖慢后续增量同步。
        val prefs = context.getSharedPreferences("sync_experiment", Context.MODE_PRIVATE)
        val markerKey = "thumbs_uploaded_" +
            sha256Hex(spaceId.toByteArray())
                .take(16)
        val done = prefs.getStringSet(markerKey, emptySet())?.toMutableSet()
            ?: mutableSetOf()
        var changed = false
        var budget = 24
        hashes.forEach { (id, hash) ->
            if (budget <= 0) return@forEach
            if (hash in done) return@forEach
            val thumb = store.thumb(id)
            if (!thumb.isFile || thumb.length() !in 1..SyncEngine.PREVIEW_LIMIT_BYTES) {
                return@forEach
            }
            budget--
            val ok = runCatching {
                adapter.putIfAbsent(SyncEngine.thumbKey(hash), thumb.readBytes())
            }.isSuccess
            if (ok) {
                done += hash
                changed = true
            }
        }
        if (changed) {
            prefs.edit().putStringSet(markerKey, done).apply()
        }
    }
}

internal class SyncWorker(context: Context, parameters: WorkerParameters) :
    CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val config = SyncExperimentConfig(applicationContext)
        if (!config.enabled) return Result.success()
        return try {
            val report = SyncRunner.runOnce(applicationContext)
            when {
                report == null -> Result.success()
                report.succeeded -> Result.success()
                // 报告内失败多为瞬时/完整性混合：有限重试，队列不丢。
                runAttemptCount < 3 -> Result.retry()
                else -> Result.failure()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: SyncException.Transient) {
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        } catch (_: SyncException) {
            // 永久/完整性/能力失败：暂停等待用户处理，不无意义重试。
            Result.failure()
        } catch (_: Exception) {
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }
}

internal object SyncScheduler {
    private const val MANUAL = "daytrace.sync.manual"
    private const val AFTER_SAVE = "daytrace.sync.after-save"
    private const val PERIODIC = "daytrace.sync.periodic"
    private const val CONTINUATION = "daytrace.sync.continuation"

    private fun constraints(config: SyncExperimentConfig): Constraints =
        Constraints.Builder()
            .setRequiredNetworkType(
                if (config.wifiOnly) NetworkType.UNMETERED else NetworkType.NOT_REQUIRED
            )
            .setRequiresStorageNotLow(true)
            .build()

    /** 手动立即同步（唯一任务合并，重复点击不叠加）。 */
    fun enqueueManual(context: Context) {
        val config = SyncExperimentConfig(context)
        if (!config.enabled) return
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(constraints(config))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(MANUAL, ExistingWorkPolicy.KEEP, request)
    }

    /** 首次全量/迁移剩余批次后台续传，短延迟让出前台。 */
    fun enqueueContinuation(context: Context) {
        val config = SyncExperimentConfig(context)
        if (!config.enabled) return
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setInitialDelay(8, TimeUnit.SECONDS)
            .setConstraints(constraints(config))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(CONTINUATION, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    /** 数据变化后立刻同步；正在跑时排一轮在后面，不丢最新变化。 */
    fun enqueueAfterSave(context: Context) {
        val config = SyncExperimentConfig(context)
        if (!config.enabled || !config.autoSync) return
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(constraints(config))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(AFTER_SAVE, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    /** 应用启动时检查其他设备的增量，未启用直接返回。 */
    suspend fun checkOnStartup(context: Context) {
        val config = SyncExperimentConfig(context)
        if (!config.enabled || !config.autoSync) return
        // 打开应用即检查拉取（纯纯写作式），不只看本机待推送队列。
        enqueueManual(context)
    }

    /** 自动定期同步开关（6 小时周期，系统可推迟）。 */
    fun updatePeriodic(context: Context) {
        val config = SyncExperimentConfig(context)
        val manager = WorkManager.getInstance(context)
        if (!config.enabled || !config.autoSync) {
            manager.cancelUniqueWork(PERIODIC)
            return
        }
        val request = PeriodicWorkRequestBuilder<SyncWorker>(6, TimeUnit.HOURS)
            .setConstraints(constraints(config))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .build()
        manager.enqueueUniquePeriodicWork(
            PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, request
        )
    }

    /** 停止同步：取消全部同步任务。 */
    fun cancelAll(context: Context) {
        val manager = WorkManager.getInstance(context)
        manager.cancelUniqueWork(MANUAL)
        manager.cancelUniqueWork(AFTER_SAVE)
        manager.cancelUniqueWork(PERIODIC)
        manager.cancelUniqueWork(CONTINUATION)
    }
}
