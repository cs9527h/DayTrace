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
import io.daytrace.app.sync.SyncCrypto
import io.daytrace.app.sync.SyncEngine
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.SyncReport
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
 * 会话原则（第六阶段统一渠道）：按配置渠道构造适配器 → 会话前
 * 能力探测（S3/WebDAV probeCapabilities、自建服务器兼容/会话核对）
 * → 能力不足则拒绝推送 → 轮换世代已推进时凭
 * 设备私钥取新密钥 → 本机未登记则登记、已被撤销则停机 → 引擎同步
 * （持当前+上一世代密钥）。凭据只从 Keystore 包装存储读取。
 */
internal object SyncRunner {
    private val sessionLock = Mutex()

    /**
     * 执行一轮同步。未启用/未配置时直接返回 null 且不做任何 IO。
     * 密钥错误时记录 pausedForKey 并抛 [SyncException.Permanent]。
     */
    suspend fun runOnce(context: Context): SyncReport? = sessionLock.withLock { runLocked(context) }

    private suspend fun runLocked(context: Context): SyncReport? = withContext(Dispatchers.IO) {
        val config = SyncExperimentConfig(context)
        val spaceId = config.spaceId
        if (!config.enabled || config.pausedForKey || spaceId == null) return@withContext null
        val channel = SyncChannel.fromId(config.channelId)
        val params = SyncChannelParams.fromConfig(config)
        val store = Store.get(context)
        val status = store.syncStatus()
        if (!status.joined || status.spaceId != spaceId) {
            throw SyncException.Permanent("本机尚未加入该同步空间")
        }
        val deviceId = status.deviceId
            ?: throw SyncException.Permanent("本机同步设备身份缺失，已暂停同步")
        val keys = SyncSpaceKeys(context)
        var dataKey = try {
            keys.loadDataKey(spaceId)
        } catch (e: SyncException.Permanent) {
            config.pausedForKey = true
            config.lastError = "同步已暂停，请检查授权、网络与同步空间"
            throw e
        }
        var previousKey: ByteArray? = null
        try {
            val credentials = SyncCredentialStore(context).load(spaceId, channel)
            val adapter = SyncChannels.buildAdapter(
                context, channel, params, credentials, spaceId, config.treeUri
            )
            val caps = SyncChannels.probe(channel, adapter)
            SyncChannels.requireWritable(caps)
            // 轮换已发布：凭设备私钥取新世代密钥并切换（旧钥降为上一世代）。
            val adopted = SyncDeviceOperations.adoptRotationIfNeeded(
                adapter, spaceId, deviceId, keys
            )
            if (adopted != null) {
                SyncCrypto.wipe(dataKey)
                dataKey = adopted
            }
            // 旧空间迁移：本机已有密钥时自动把钥匙存入网盘，
            // 之后换手机登录同一账号即可自动取得，已上传数据不作废。
            if (channel == SyncChannel.ONEDRIVE || channel == SyncChannel.S3) {
                SyncCloudKey.ensureUploaded(adapter, spaceId, dataKey, keys.keyEpoch(spaceId))
            }
            previousKey = keys.loadPreviousDataKey(spaceId)
            SyncDeviceOperations.ensureRegistered(
                adapter, spaceId, deviceId, keys, dataKey,
                keys.keyEpoch(spaceId), previousKey
            )
            val replica = store.openSyncReplica()
            val engine = SyncEngine(
                replica = replica,
                // 引擎同样校验能力，避免自动任务绕过前置检查。
                requireMultiDeviceSafety = true,
                expectedSpaceId = spaceId,
                dataKey = dataKey,
                previousDataKey = previousKey,
                keyEpoch = keys.keyEpoch(spaceId)
            )
            val report = engine.sync(adapter)
            if (report.state == io.daytrace.app.sync.SyncState.CONFLICTED) {
                config.lastError = "有不同版本的日记需要你确认。"
            } else if (report.succeeded) {
                config.lastSyncAt = System.currentTimeMillis()
                config.lastError = null
                config.pausedForKey = false
            } else {
                config.lastError = "同步未完成，请核对同步空间和网络"
            }
            report
        } catch (e: SyncException) {
            config.lastError = "同步已暂停，请检查授权、网络与同步空间"
            if (e is SyncException.Permanent &&
                (e.message?.contains("密钥") == true ||
                    e.message?.contains("撤销") == true)
            ) {
                config.pausedForKey = true
            }
            throw e
        } finally {
            SyncCrypto.wipe(dataKey)
            previousKey?.let { SyncCrypto.wipe(it) }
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

    /** 保存日记后合并调度：延迟 30 秒，窗口内多次保存只跑一轮。 */
    fun enqueueAfterSave(context: Context) {
        val config = SyncExperimentConfig(context)
        if (!config.enabled || !config.autoSync) return
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setInitialDelay(30, TimeUnit.SECONDS)
            .setConstraints(constraints(config))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(AFTER_SAVE, ExistingWorkPolicy.KEEP, request)
    }

    /** 应用启动时检查：有待同步队列才调度一轮，未启用直接返回。 */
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
    }
}
