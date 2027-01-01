package io.daytrace.app

import android.content.Context
import androidx.core.net.toUri
import io.daytrace.app.sync.Capabilities
import io.daytrace.app.sync.DeviceRegistration
import io.daytrace.app.sync.S3Config
import io.daytrace.app.sync.S3SyncAdapter
import io.daytrace.app.sync.ServerSyncAdapter
import io.daytrace.app.sync.SyncAdapter
import io.daytrace.app.sync.SyncCrypto
import io.daytrace.app.sync.SyncEngine
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.SyncKeyLifecycle
import io.daytrace.app.sync.SyncReplica
import io.daytrace.app.sync.WebDavConfig
import io.daytrace.app.sync.WebDavSyncAdapter
import java.io.File
import java.io.FileOutputStream
import java.util.Base64
import java.util.UUID

/**
 * 统一同步渠道层（第六阶段子任务 D）：四渠道选择与接线。
 *
 * 渠道：本地目录（SAF）/ 自建服务器 / S3 / WebDAV，均为已实现渠道，
 * 界面只显示这四项。非秘密参数存 [SyncExperimentConfig] 偏好；
 * 凭据（S3 访问密钥、WebDAV 密码、服务端设备令牌）只存
 * [SyncCredentialStore] 的 Keystore 包装文件，不入普通偏好、日志、
 * 数据库与备份（应用备份整体关闭，见 AndroidManifest/extraction）。
 *
 * 每次同步会话前必须 [SyncChannels.probe]：S3/WebDAV 实测能力、
 * 自建服务器核对版本/能力/会话、本地目录如实声明无多写能力；
 * 能力不足以多设备写入时，只有用户针对当前渠道配置明确确认
 * 单写者降级（指纹绑定，配置变更自动失效）才允许推送。
 */
internal enum class SyncChannel(val id: String) {
    LOCAL("local"),
    SERVER("server"),
    S3("s3"),
    WEBDAV("webdav");

    companion object {
        fun fromId(id: String?): SyncChannel =
            entries.firstOrNull { it.id == id } ?: LOCAL
    }
}

/** 渠道非秘密参数（可入偏好）。凭据字段不在此类型中。 */
internal data class SyncChannelParams(
    // S3
    val s3Endpoint: String = "",
    val s3Region: String = "us-east-1",
    val s3Bucket: String = "",
    val s3Prefix: String = "daytrace/v1",
    val s3PathStyle: Boolean = false,
    // WebDAV
    val davBaseUrl: String = "",
    val davUsername: String = "",
    val davPrefix: String = "",
    // 自建服务器
    val serverBaseUrl: String = "",
    val serverUsername: String = "",
    val serverDeviceName: String = "",
    val serverAllowInsecureHttp: Boolean = false,
    // 高级（能力声明与网络）
    val assumeConditionalWrite: Boolean = false,
    val assumeConsistentList: Boolean = false,
    val assumeAtomicWrite: Boolean = false,
    val assumeRangeRead: Boolean = false,
    val allowInsecureLocalhost: Boolean = false,
    val connectTimeoutMs: Int = 10_000,
    val readTimeoutMs: Int = 60_000,
    val maxAttempts: Int = 4
) {
    fun toMap(): Map<String, String> = mapOf(
        "s3Endpoint" to s3Endpoint,
        "s3Region" to s3Region,
        "s3Bucket" to s3Bucket,
        "s3Prefix" to s3Prefix,
        "s3PathStyle" to s3PathStyle.toString(),
        "davBaseUrl" to davBaseUrl,
        "davUsername" to davUsername,
        "davPrefix" to davPrefix,
        "serverBaseUrl" to serverBaseUrl,
        "serverUsername" to serverUsername,
        "serverDeviceName" to serverDeviceName,
        "serverAllowInsecureHttp" to serverAllowInsecureHttp.toString(),
        "assumeConditionalWrite" to assumeConditionalWrite.toString(),
        "assumeConsistentList" to assumeConsistentList.toString(),
        "assumeAtomicWrite" to assumeAtomicWrite.toString(),
        "assumeRangeRead" to assumeRangeRead.toString(),
        "allowInsecureLocalhost" to allowInsecureLocalhost.toString(),
        "connectTimeoutMs" to connectTimeoutMs.toString(),
        "readTimeoutMs" to readTimeoutMs.toString(),
        "maxAttempts" to maxAttempts.toString()
    )

    /**
     * 单写者降级确认指纹：绑定渠道与数据位置（不含凭据）。
     * 换端点/桶/前缀/目录后指纹变化，旧确认失效须重新确认。
     */
    fun fingerprint(channel: SyncChannel, spaceId: String?, treeUri: String?): String {
        val location = when (channel) {
            SyncChannel.LOCAL -> treeUri.orEmpty()
            SyncChannel.SERVER -> "$serverBaseUrl|${spaceId.orEmpty()}"
            SyncChannel.S3 -> "$s3Endpoint|$s3Region|$s3Bucket|$s3Prefix|$s3PathStyle"
            SyncChannel.WEBDAV -> "$davBaseUrl|$davPrefix"
        }
        return channel.id + ":" +
            sha256Hex(location.toByteArray(Charsets.UTF_8)).take(16)
    }

    companion object {
        fun fromConfig(config: SyncExperimentConfig): SyncChannelParams {
            fun str(key: String, fallback: String) =
                config.channelParam(key) ?: fallback
            fun bool(key: String) = config.channelParam(key) == "true"
            fun int(key: String, fallback: Int) =
                config.channelParam(key)?.toIntOrNull() ?: fallback
            val defaults = SyncChannelParams()
            return SyncChannelParams(
                s3Endpoint = str("s3Endpoint", defaults.s3Endpoint),
                s3Region = str("s3Region", defaults.s3Region),
                s3Bucket = str("s3Bucket", defaults.s3Bucket),
                s3Prefix = str("s3Prefix", defaults.s3Prefix),
                s3PathStyle = bool("s3PathStyle"),
                davBaseUrl = str("davBaseUrl", defaults.davBaseUrl),
                davUsername = str("davUsername", defaults.davUsername),
                davPrefix = str("davPrefix", defaults.davPrefix),
                serverBaseUrl = str("serverBaseUrl", defaults.serverBaseUrl),
                serverUsername = str("serverUsername", defaults.serverUsername),
                serverDeviceName = str("serverDeviceName", defaults.serverDeviceName),
                serverAllowInsecureHttp = bool("serverAllowInsecureHttp"),
                assumeConditionalWrite = false, // 第七阶段：已存人工声明一律忽略
                assumeConsistentList = false, // 第七阶段：已存人工声明一律忽略
                assumeAtomicWrite = false, // 第七阶段：已存人工声明一律忽略
                assumeRangeRead = false, // 第七阶段：已存人工声明一律忽略
                allowInsecureLocalhost = bool("allowInsecureLocalhost"),
                connectTimeoutMs = int("connectTimeoutMs", defaults.connectTimeoutMs),
                readTimeoutMs = int("readTimeoutMs", defaults.readTimeoutMs),
                maxAttempts = int("maxAttempts", defaults.maxAttempts)
            )
        }
    }
}

/** 凭据字段名（只出现在 Keystore 包装文件内）。 */
internal object SyncCredentialKeys {
    const val S3_ACCESS_KEY_ID = "s3AccessKeyId"
    const val S3_SECRET = "s3SecretAccessKey"
    const val S3_SESSION_TOKEN = "s3SessionToken"
    const val DAV_PASSWORD = "davPassword"
    const val SERVER_TOKEN = "serverToken"
    const val SERVER_DEVICE_ID = "serverDeviceId"
}

/** 凭据 map 编解码：每行 key=Base64(value)，纯函数可单测。 */
internal fun encodeCredentialMap(values: Map<String, String>): ByteArray =
    values.entries.sortedBy { it.key }.joinToString("\n") { (key, value) ->
        require(key.matches(Regex("[A-Za-z0-9]+"))) { "凭据字段名非法" }
        key + "=" + Base64.getEncoder()
            .encodeToString(value.toByteArray(Charsets.UTF_8))
    }.toByteArray(Charsets.UTF_8)

internal fun decodeCredentialMap(bytes: ByteArray): Map<String, String> {
    val text = String(bytes, Charsets.UTF_8)
    if (text.isBlank()) return emptyMap()
    return text.lines().filter { it.isNotBlank() }.associate { line ->
        val eq = line.indexOf('=')
        require(eq > 0) { "凭据文件损坏" }
        line.substring(0, eq) to String(
            Base64.getDecoder().decode(line.substring(eq + 1)),
            Charsets.UTF_8
        )
    }
}

/**
 * 渠道凭据安全存储：每空间每渠道一个文件，内容经 Android Keystore
 * 不可导出密钥 AES-256-GCM 包装（复用 [AndroidKeystoreWrapper] 机制，
 * 别名与 AAD 按凭据上下文区分，与数据密钥包装相互独立）。
 * 明文凭据只在内存中短暂存在；本类不打日志、异常不含凭据值。
 */
internal class SyncCredentialStore(context: Context) {
    private val dir = File(context.filesDir, "sync-credentials")

    private fun contextId(spaceId: String, channel: SyncChannel): String =
        "credential:${channel.id}:$spaceId"

    private fun fileFor(spaceId: String, channel: SyncChannel): File =
        File(
            dir,
            sha256Hex(contextId(spaceId, channel).toByteArray()).take(32) +
                ".wrapped"
        )

    fun save(spaceId: String, channel: SyncChannel, values: Map<String, String>) {
        val plain = encodeCredentialMap(values.filterValues { it.isNotEmpty() })
        try {
            val id = contextId(spaceId, channel)
            val wrapped = AndroidKeystoreWrapper(id).wrap(plain, id)
            val out = ByteArray(4 + wrapped.size)
            out[0] = (plain.size ushr 24).toByte()
            out[1] = (plain.size ushr 16).toByte()
            out[2] = (plain.size ushr 8).toByte()
            out[3] = plain.size.toByte()
            wrapped.copyInto(out, 4)
            writeBytesAtomic(fileFor(spaceId, channel), out)
        } finally {
            SyncCrypto.wipe(plain)
        }
    }

    /** 读取凭据；无文件返回空 map，解不开抛 Permanent 暂停同步。 */
    fun load(spaceId: String, channel: SyncChannel): Map<String, String> {
        val file = fileFor(spaceId, channel)
        if (!file.isFile) return emptyMap()
        val bytes = try {
            file.readBytes()
        } catch (e: Exception) {
            throw SyncException.Permanent("渠道凭据文件不可读，已暂停同步", e)
        }
        if (bytes.size < 5 || bytes.size > 64 * 1024) {
            throw SyncException.Permanent("渠道凭据文件异常，已暂停同步")
        }
        val plainLength = ((bytes[0].toInt() and 0xff) shl 24) or
            ((bytes[1].toInt() and 0xff) shl 16) or
            ((bytes[2].toInt() and 0xff) shl 8) or
            (bytes[3].toInt() and 0xff)
        if (plainLength !in 0..(64 * 1024)) {
            throw SyncException.Permanent("渠道凭据文件异常，已暂停同步")
        }
        val id = contextId(spaceId, channel)
        val plain = AndroidKeystoreWrapper(id)
            .unwrapSized(bytes.copyOfRange(4, bytes.size), id, plainLength)
        try {
            return decodeCredentialMap(plain)
        } catch (e: Exception) {
            throw SyncException.Permanent("渠道凭据文件损坏，已暂停同步", e)
        } finally {
            SyncCrypto.wipe(plain)
        }
    }

    fun has(spaceId: String, channel: SyncChannel): Boolean =
        fileFor(spaceId, channel).isFile

    /** 删除某空间全部渠道凭据与对应 Keystore 包装密钥（退出空间时）。 */
    fun deleteAll(spaceId: String) {
        SyncChannel.entries.forEach { channel ->
            fileFor(spaceId, channel).delete()
            runCatching {
                AndroidKeystoreWrapper(contextId(spaceId, channel)).deleteKey()
            }
        }
    }

    private fun writeBytesAtomic(target: File, bytes: ByteArray) {
        check(dir.mkdirs() || dir.isDirectory) { "无法创建凭据目录" }
        val tmp = File(dir, ".tmp-" + UUID.randomUUID())
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            check(tmp.renameTo(target) || target.isFile) { "无法保存渠道凭据" }
        } finally {
            tmp.delete()
        }
    }
}

internal object SyncChannels {

    /** 按渠道构造适配器。缺参数/凭据抛 Permanent 并说明补什么。 */
    fun buildAdapter(
        context: Context,
        channel: SyncChannel,
        params: SyncChannelParams,
        credentials: Map<String, String>,
        spaceId: String?,
        treeUri: String?
    ): SyncAdapter = when (channel) {
        SyncChannel.LOCAL -> {
            val uri = treeUri?.takeIf { it.isNotBlank() }
                ?: throw SyncException.Permanent("尚未选择同步目录")
            SafSyncAdapter(context, uri.toUri())
        }
        SyncChannel.S3 -> S3SyncAdapter(
            S3Config(
                endpoint = params.s3Endpoint.trim(),
                region = params.s3Region.trim(),
                bucket = params.s3Bucket.trim(),
                accessKeyId = credentials[SyncCredentialKeys.S3_ACCESS_KEY_ID]
                    ?.takeIf { it.isNotBlank() }
                    ?: throw SyncException.Permanent("尚未保存 S3 访问密钥 ID"),
                secretAccessKey = credentials[SyncCredentialKeys.S3_SECRET]
                    ?.takeIf { it.isNotBlank() }
                    ?: throw SyncException.Permanent("尚未保存 S3 访问密钥"),
                sessionToken = credentials[SyncCredentialKeys.S3_SESSION_TOKEN]
                    ?.takeIf { it.isNotBlank() },
                prefix = params.s3Prefix.trim(),
                pathStyle = params.s3PathStyle,
                allowInsecureLocalhost = params.allowInsecureLocalhost,
                assumeConditionalWrite = false,
                assumeConsistentList = false,
                assumeRangeRead = false,
                // S3 单对象原子可见为协议语义；用户显式声明更保守时
                // 以界面高级参数为准（默认未勾选时仍按 S3 语义 true，
                // 探测不证明原子性，见 S3SyncAdapter 文件头）。
                assumeAtomicWrite = true,
                connectTimeoutMs = params.connectTimeoutMs,
                readTimeoutMs = params.readTimeoutMs,
                maxAttempts = params.maxAttempts
            )
        )
        SyncChannel.WEBDAV -> WebDavSyncAdapter(
            WebDavConfig(
                baseUrl = params.davBaseUrl.trim(),
                username = params.davUsername.trim(),
                password = credentials[SyncCredentialKeys.DAV_PASSWORD]
                    ?.takeIf { it.isNotEmpty() }
                    ?: throw SyncException.Permanent("尚未保存 WebDAV 密码/应用密码"),
                prefix = params.davPrefix.trim(),
                allowInsecureLocalhost = params.allowInsecureLocalhost,
                assumeConditionalWrite = false,
                assumeConsistentList = false,
                assumeAtomicWrite = false,
                assumeRangeRead = false,
                connectTimeoutMs = params.connectTimeoutMs,
                readTimeoutMs = params.readTimeoutMs,
                maxAttempts = params.maxAttempts
            )
        )
        SyncChannel.SERVER -> ServerSyncAdapter(
            baseUrl = params.serverBaseUrl.trim(),
            token = credentials[SyncCredentialKeys.SERVER_TOKEN]
                ?.takeIf { it.isNotBlank() }
                ?: throw SyncException.Permanent(
                    "尚未登录自建服务器（无设备令牌），请重新登录"
                ),
            spaceId = spaceId?.takeIf { it.isNotBlank() }
                ?: throw SyncException.Permanent("尚未确定服务端同步空间"),
            deviceId = credentials[SyncCredentialKeys.SERVER_DEVICE_ID],
            connectTimeoutMs = params.connectTimeoutMs,
            readTimeoutMs = params.readTimeoutMs,
            allowInsecureHttp = params.serverAllowInsecureHttp
        )
    }

    /**
     * 会话前能力探测：S3/WebDAV 写探针对象实测；自建服务器核对
     * /v1/meta 兼容与令牌会话；本地目录无可探测项，如实返回声明。
     */
    fun probe(channel: SyncChannel, adapter: SyncAdapter): Capabilities =
        when (channel) {
            SyncChannel.S3 -> (adapter as S3SyncAdapter).probeCapabilities()
            SyncChannel.WEBDAV ->
                (adapter as WebDavSyncAdapter).probeCapabilities()
            SyncChannel.SERVER -> {
                val server = adapter as ServerSyncAdapter
                server.checkServerCompatibility()
                server.verifySession()
                server.capabilities
            }
            SyncChannel.LOCAL -> adapter.capabilities
        }

    /** 能力不足且未确认单写者降级时抛 Capability，明确说明缺什么。 */
    fun requireWritable(caps: Capabilities, singleWriterAcknowledged: Boolean) =
        requireWritable(caps, singleWriterAcknowledged, SyncChannel.LOCAL)

    /**
     * 第七阶段门禁：网络渠道（S3/WebDAV/自建）能力不足时单写者确认
     * 无法约束其他设备，一律拒绝推送（只读拉取/恢复）；仅本地目录
     * 保留指纹绑定的单写者降级。每次会话重新探测，能力退化即暂停。
     */
    fun requireWritable(
        caps: Capabilities,
        singleWriterAcknowledged: Boolean,
        channel: SyncChannel
    ) {
        if (caps.supportsMultiDeviceWrite()) return
        if (channel == SyncChannel.LOCAL && singleWriterAcknowledged) return
        if (channel != SyncChannel.LOCAL) throw SyncException.Capability(
            "当前渠道能力不足（" + describeMissing(caps) +
                "），且无法约束其他设备写入，已暂停推送（仅可只读恢复）。" +
                "请更换支持条件写的存储或改用自建服务器"
        )
        throw SyncException.Capability(
            "当前渠道能力不足以支撑多设备同时写入（" +
                describeMissing(caps) +
                "）。请在同步设置中明确确认单写者降级" +
                "（同一时间只有一台设备写入）后再同步"
        )
    }

    fun describeMissing(caps: Capabilities): String {
        val missing = mutableListOf<String>()
        if (!caps.conditionalWrite) missing += "条件写"
        if (!caps.consistentList) missing += "强一致列举"
        if (!caps.atomicWrite) missing += "原子写"
        return if (missing.isEmpty()) "能力完整"
        else "缺少" + missing.joinToString("、")
    }

    fun describe(caps: Capabilities): String =
        "条件写=${yesNo(caps.conditionalWrite)}" +
            " 强一致列举=${yesNo(caps.consistentList)}" +
            " 原子写=${yesNo(caps.atomicWrite)}" +
            " Range=${yesNo(caps.rangeRead)}" +
            if (caps.supportsMultiDeviceWrite()) "（可多设备写入）"
            else "（仅单写者降级）"

    private fun yesNo(value: Boolean): String = if (value) "是" else "否"

    /** 当前配置是否已确认单写者降级（含旧版本地目录确认迁移）。 */
    fun isSingleWriterAcknowledged(
        config: SyncExperimentConfig,
        channel: SyncChannel,
        params: SyncChannelParams
    ): Boolean {
        val fingerprint = params.fingerprint(channel, config.spaceId, config.treeUri)
        if (config.singleWriterAckFor == fingerprint) return true
        // 旧版只有布尔确认且渠道为本地目录：视为已确认当前目录。
        return channel == SyncChannel.LOCAL && config.singleWriterAcknowledged
    }

    fun setSingleWriterAcknowledged(
        config: SyncExperimentConfig,
        channel: SyncChannel,
        params: SyncChannelParams,
        acknowledged: Boolean
    ) {
        config.singleWriterAckFor = if (acknowledged) {
            params.fingerprint(channel, config.spaceId, config.treeUri)
        } else {
            null
        }
        if (channel == SyncChannel.LOCAL) {
            config.singleWriterAcknowledged = acknowledged
        }
    }
}

/**
 * 设备登记/撤销/轮换的界面与运行器共用操作（接 [SyncKeyLifecycle]）。
 * 全部同步阻塞，调用方放 IO 线程；密钥用后清零。
 */
internal object SyncDeviceOperations {

    /** 本机未登记时登记（公钥+包装密钥）；已撤销抛 Permanent。 */
    fun ensureRegistered(
        adapter: SyncAdapter,
        spaceId: String,
        deviceId: String,
        keys: SyncSpaceKeys,
        dataKey: ByteArray,
        epoch: Long,
        previousDataKey: ByteArray? = null
    ): DeviceRegistration {
        val existing = SyncKeyLifecycle.readRegistration(
            adapter, spaceId, deviceId, dataKey, previousDataKey
        )
        if (existing != null) {
            if (existing.revoked) {
                throw SyncException.Permanent(
                    "本机已被撤销同步资格，已停止同步；" +
                        "如需恢复请以新设备身份重新加入"
                )
            }
            return existing
        }
        val keyPair = keys.deviceKeyPair(spaceId)
        return SyncKeyLifecycle.registerDevice(
            adapter, spaceId, deviceId, keyPair.public, dataKey, epoch
        )
    }

    /** 列举远端全部设备登记（registry/ 下逐个解密核对）。 */
    fun listRegistrations(
        adapter: SyncAdapter,
        spaceId: String,
        dataKey: ByteArray,
        previousDataKey: ByteArray? = null
    ): List<DeviceRegistration> =
        adapter.list(SyncKeyLifecycle.REGISTRY_PREFIX)
            .mapNotNull { meta ->
                val deviceId = meta.key
                    .removePrefix(SyncKeyLifecycle.REGISTRY_PREFIX)
                    .removeSuffix(".sync")
                deviceId.takeIf { it.isNotBlank() && '/' !in it }
            }
            .sorted()
            .mapNotNull { deviceId ->
                SyncKeyLifecycle.readRegistration(
                    adapter, spaceId, deviceId, dataKey, previousDataKey
                )
            }

    /**
     * 轮换已发布到更高世代时，凭本机设备私钥取新密钥并落盘切换。
     * @return 新世代数据密钥（调用方用后清零）；无需切换返回 null。
     * 本机未登记/已被撤销时取钥抛 Permanent，同步暂停等待处理。
     */
    fun adoptRotationIfNeeded(
        adapter: SyncAdapter,
        spaceId: String,
        deviceId: String,
        keys: SyncSpaceKeys
    ): ByteArray? {
        val manifest = SyncKeyLifecycle.readManifest(adapter, spaceId)
            ?: return null
        if (manifest.epoch <= keys.keyEpoch(spaceId)) return null
        val keyPair = keys.deviceKeyPair(spaceId)
        val (epoch, newKey) = SyncKeyLifecycle.fetchDataKey(
            adapter, spaceId, deviceId, keyPair.private
        )
        try {
            keys.adoptFetchedKey(spaceId, epoch, newKey)
            return newKey.copyOf()
        } finally {
            SyncCrypto.wipe(newKey)
        }
    }

    data class RotationResult(
        val newEpoch: Long,
        val recoveryKey: String,
        val reencryptedObjects: Int,
        val reencryptError: String?
    )

    /**
     * 完整轮换：登记本机 → 发布新世代（活跃设备包装+清单提交点）→
     * 本机提交 → 远端对象重加密。重加密失败不回滚轮换（旧密钥保留
     * 为上一世代可回退解密），结果中如实报告，可稍后重跑重加密。
     * 撤销某设备后应调用本方法，撤销才对新数据真正生效。
     */
    fun rotate(
        adapter: SyncAdapter,
        spaceId: String,
        deviceId: String,
        keys: SyncSpaceKeys,
        replica: SyncReplica
    ): RotationResult {
        val currentKey = keys.loadDataKey(spaceId)
        val previousKey = keys.loadPreviousDataKey(spaceId)
        var newKey: ByteArray? = null
        try {
            ensureRegistered(
                adapter, spaceId, deviceId, keys, currentKey,
                keys.keyEpoch(spaceId), previousKey
            )
            val registrations = listRegistrations(
                adapter, spaceId, currentKey, previousKey
            )
            val active = registrations.filter { !it.revoked }
            val revokedIds = registrations.filter { it.revoked }
                .map { it.deviceId }
            check(active.any { it.deviceId == deviceId }) {
                "本机不在活跃设备列表中，拒绝轮换"
            }
            val (newEpoch, generated) = keys.beginRotation(spaceId)
            newKey = generated
            SyncKeyLifecycle.publishRotation(
                adapter, spaceId, active, revokedIds, generated, newEpoch
            )
            keys.commitRotation(spaceId)
            val recovery = SyncCrypto.encodeRecoveryKey(generated)
            var reencrypted = 0
            var reencryptError: String? = null
            try {
                val engine = SyncEngine(
                    replica = replica,
                    requireMultiDeviceSafety = false,
                    expectedSpaceId = spaceId,
                    dataKey = generated,
                    previousDataKey = currentKey,
                    keyEpoch = newEpoch
                )
                reencrypted = engine.reencryptRemote(adapter)
            } catch (e: Exception) {
                reencryptError = e.message ?: "重加密未完成"
            }
            return RotationResult(newEpoch, recovery, reencrypted, reencryptError)
        } finally {
            SyncCrypto.wipe(currentKey)
            previousKey?.let { SyncCrypto.wipe(it) }
            newKey?.let { SyncCrypto.wipe(it) }
        }
    }
}
