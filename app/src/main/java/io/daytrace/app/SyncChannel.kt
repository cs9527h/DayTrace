package io.daytrace.app

import android.content.Context
import androidx.core.net.toUri
import io.daytrace.app.sync.Capabilities
import io.daytrace.app.sync.DeviceRegistration
import io.daytrace.app.sync.HttpSyncPolicy
import io.daytrace.app.sync.OneDriveConfig
import io.daytrace.app.sync.OneDriveSyncAdapter
import io.daytrace.app.sync.OneDriveTokenProvider
import io.daytrace.app.sync.OneDriveTokens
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
 * 统一同步渠道层（第六阶段子任务 D）：渠道选择与接线。
 *
 * 渠道：本地目录（SAF）/ 自建服务器 / S3 / WebDAV / OneDrive，
 * 均为已实现渠道；但新建/加入向导只显示 OneDrive / S3 / WebDAV
 * （见 [syncWizardChannels]），自建服务器与本地目录只服务已加入
 * 空间。非秘密参数存 [SyncExperimentConfig] 偏好；
 * 凭据（S3 访问密钥、WebDAV 密码、服务端设备令牌、OneDrive
 * OAuth 令牌）只存
 * [SyncCredentialStore] 的 Keystore 包装文件，不入普通偏好、日志、
 * 数据库与备份（应用备份整体关闭，见 AndroidManifest/extraction）。
 *
 * 每次同步会话前必须 [SyncChannels.probe]：S3/WebDAV/OneDrive
 * 实测能力、自建服务器核对版本/能力/会话、本地目录如实声明无
 * 多写能力；
 * 能力不足直接拒绝。无独占租约的渠道无法安全降级为单写者。
 */
internal enum class SyncChannel(val id: String) {
    LOCAL("local"),
    SERVER("server"),
    S3("s3"),
    WEBDAV("webdav"),
    ONEDRIVE("onedrive");

    companion object {
        fun fromId(id: String?): SyncChannel =
            entries.firstOrNull { it.id == id } ?: LOCAL
    }
}

/**
 * 新建/加入向导可选渠道：OneDrive（Graph AppFolder，曹朔确认
 * 应用注册）/ S3 / WebDAV，去掉自建服务器入口。本地目录写入
 * 已暂停，同样不进向导。
 *
 * SERVER / LOCAL 的适配器、配置与已加入空间的状态、编辑、
 * 设备管理、密钥轮换、退出路径全部保留，已加入用户不受影响；
 * 只是未加入时界面不再显示、也不能新建/加入这两个渠道。
 */
internal val syncWizardChannels: List<SyncChannel> =
    listOf(SyncChannel.ONEDRIVE, SyncChannel.S3, SyncChannel.WEBDAV)

/**
 * 向导渠道净化：配置或界面保存状态里的 server / local / 未知值
 * 一律回落到默认渠道 OneDrive。避免退出 server 空间、或恢复旧
 * 界面状态后，server
 * 表单在向导里重新出现。已加入空间走 [SyncChannel.fromId]，
 * 不经此净化。
 */
internal fun syncWizardChannel(id: String?): SyncChannel =
    syncWizardChannels.firstOrNull { it.id == id }
        ?: syncWizardChannels.first()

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
    val davPrefix: String = "daytrace/v1",
    // OneDrive（AppFolder 下子目录；账号由 OAuth 令牌决定，
    // 非秘密参数不含账号标识）
    val oneDrivePrefix: String = "daytrace/v1",
    // 自建服务器
    val serverBaseUrl: String = "",
    val serverUsername: String = "",
    val serverDeviceName: String = "",
    val serverAllowInsecureHttp: Boolean = false,
    // 网络参数
    val allowInsecureLocalhost: Boolean = false,
    val connectTimeoutMs: Int = 8_000,
    val readTimeoutMs: Int = 25_000,
    val maxAttempts: Int = 3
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
        "oneDrivePrefix" to oneDrivePrefix,
        "serverBaseUrl" to serverBaseUrl,
        "serverUsername" to serverUsername,
        "serverDeviceName" to serverDeviceName,
        "serverAllowInsecureHttp" to serverAllowInsecureHttp.toString(),
        "allowInsecureLocalhost" to allowInsecureLocalhost.toString(),
        "connectTimeoutMs" to connectTimeoutMs.toString(),
        "readTimeoutMs" to readTimeoutMs.toString(),
        "maxAttempts" to maxAttempts.toString()
    )

    /**
     * 存储位置指纹，仅用于识别配置差异，不是写入凭据。
     * 换端点/桶/前缀/目录后指纹变化。
     */
    fun fingerprint(channel: SyncChannel, spaceId: String?, treeUri: String?): String {
        val location = when (channel) {
            SyncChannel.LOCAL -> treeUri.orEmpty()
            SyncChannel.SERVER -> "$serverBaseUrl|${spaceId.orEmpty()}"
            SyncChannel.S3 -> "$s3Endpoint|$s3Region|$s3Bucket|$s3Prefix|$s3PathStyle"
            SyncChannel.WEBDAV -> "$davBaseUrl|$davPrefix"
            // OneDrive 位置由令牌所属账号 + AppFolder 子目录决定；
            // 指纹不含令牌，纳入 spaceId 使换空间/换账号加入
            // 新空间时探针缓存必然失效重探，不误用旧账号结论。
            SyncChannel.ONEDRIVE -> "approot|$oneDrivePrefix|${spaceId.orEmpty()}"
        }
        return channel.id + ":" +
            sha256Hex(location.toByteArray(Charsets.UTF_8)).take(16)
    }

    companion object {
        fun fromConfig(config: SyncExperimentConfig): SyncChannelParams =
            fromMap { config.channelParam(it) }

        fun fromMap(values: Map<String, String>): SyncChannelParams =
            fromMap { values[it] }

        private fun fromMap(lookup: (String) -> String?): SyncChannelParams {
            fun str(key: String, fallback: String) = lookup(key) ?: fallback
            fun bool(key: String) = lookup(key) == "true"
            fun int(key: String, fallback: Int) =
                lookup(key)?.toIntOrNull() ?: fallback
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
                oneDrivePrefix = str("oneDrivePrefix", defaults.oneDrivePrefix),
                serverBaseUrl = str("serverBaseUrl", defaults.serverBaseUrl),
                serverUsername = str("serverUsername", defaults.serverUsername),
                serverDeviceName = str("serverDeviceName", defaults.serverDeviceName),
                serverAllowInsecureHttp = BuildConfig.DEBUG && bool("serverAllowInsecureHttp"),
                allowInsecureLocalhost = BuildConfig.DEBUG && bool("allowInsecureLocalhost"),
                connectTimeoutMs = int("connectTimeoutMs", defaults.connectTimeoutMs).coerceIn(1_000, 8_000),
                readTimeoutMs = int("readTimeoutMs", defaults.readTimeoutMs).coerceIn(5_000, 30_000),
                maxAttempts = int("maxAttempts", defaults.maxAttempts).coerceIn(1, 3)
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
    const val ONEDRIVE_ACCESS_TOKEN = "oneDriveAccessToken"
    const val ONEDRIVE_REFRESH_TOKEN = "oneDriveRefreshToken"
    const val ONEDRIVE_EXPIRES_AT = "oneDriveExpiresAt"
}

/** OneDrive 令牌组 ↔ 凭据 map（只出现在 Keystore 包装文件内）。 */
internal fun oneDriveTokensToCredentials(tokens: OneDriveTokens): Map<String, String> =
    mapOf(
        SyncCredentialKeys.ONEDRIVE_ACCESS_TOKEN to tokens.accessToken,
        SyncCredentialKeys.ONEDRIVE_REFRESH_TOKEN to tokens.refreshToken,
        SyncCredentialKeys.ONEDRIVE_EXPIRES_AT to tokens.expiresAtEpochMilli.toString()
    )

/**
 * 凭据 map → OneDrive 令牌组；缺 access/refresh 返回 null。
 * 过期时刻缺失/非法时按已过期处理（首次使用即刷新），不猜测。
 */
internal fun oneDriveTokensFromCredentials(
    credentials: Map<String, String>
): OneDriveTokens? {
    val access = credentials[SyncCredentialKeys.ONEDRIVE_ACCESS_TOKEN]
        ?.takeIf { it.isNotBlank() } ?: return null
    val refresh = credentials[SyncCredentialKeys.ONEDRIVE_REFRESH_TOKEN]
        ?.takeIf { it.isNotBlank() } ?: return null
    val expiresAt = credentials[SyncCredentialKeys.ONEDRIVE_EXPIRES_AT]
        ?.toLongOrNull() ?: 0L
    return OneDriveTokens(access, refresh, expiresAt)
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
                    ?: throw SyncException.Permanent("尚未保存 S3 Access Key ID"),
                secretAccessKey = credentials[SyncCredentialKeys.S3_SECRET]
                    ?.takeIf { it.isNotBlank() }
                    ?: throw SyncException.Permanent("尚未保存 S3 Secret Access Key"),
                sessionToken = credentials[SyncCredentialKeys.S3_SESSION_TOKEN]
                    ?.takeIf { it.isNotBlank() },
                prefix = params.s3Prefix.trim(),
                pathStyle = params.s3PathStyle,
                allowInsecureLocalhost = BuildConfig.DEBUG && params.allowInsecureLocalhost,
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
                allowInsecureLocalhost = BuildConfig.DEBUG && params.allowInsecureLocalhost,
                connectTimeoutMs = params.connectTimeoutMs,
                readTimeoutMs = params.readTimeoutMs,
                maxAttempts = params.maxAttempts
            )
        )
        SyncChannel.ONEDRIVE -> {
            val tokens = oneDriveTokensFromCredentials(credentials)
                ?: throw SyncException.Permanent(
                    "尚未登录 OneDrive，请先在向导中登录 Microsoft 账号"
                )
            // 令牌刷新轮换后立即持久化：已加入空间写回每空间凭据
            // 存储，未加入（向导测试/创建/加入中）写回暂存区，
            // 避免新 refresh token 只存在内存中。
            val provider = OneDriveTokenProvider(
                initial = tokens,
                policy = HttpSyncPolicy(
                    connectTimeoutMs = params.connectTimeoutMs,
                    readTimeoutMs = params.readTimeoutMs,
                    maxAttempts = params.maxAttempts
                ),
                onRefreshed = { refreshed ->
                    if (spaceId != null) {
                        val store = SyncCredentialStore(context)
                        val merged = store.load(spaceId, SyncChannel.ONEDRIVE)
                            .toMutableMap()
                        merged.putAll(oneDriveTokensToCredentials(refreshed))
                        store.save(spaceId, SyncChannel.ONEDRIVE, merged)
                    } else {
                        OneDriveAuthStaging.saveStagedTokens(context, refreshed)
                    }
                }
            )
            OneDriveSyncAdapter(
                OneDriveConfig(
                    prefix = params.oneDrivePrefix.trim(),
                    connectTimeoutMs = params.connectTimeoutMs,
                    readTimeoutMs = params.readTimeoutMs,
                    maxAttempts = params.maxAttempts
                ),
                provider
            )
        }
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
     * 会话前能力探测：S3/WebDAV/OneDrive 写探针对象实测；自建
     * 服务器核对 /v1/meta 兼容与令牌会话；本地目录无可探测项，
     * 如实返回声明。
     */
    fun probe(channel: SyncChannel, adapter: SyncAdapter): Capabilities =
        when (channel) {
            SyncChannel.S3 -> (adapter as S3SyncAdapter).probeCapabilities()
            SyncChannel.WEBDAV ->
                (adapter as WebDavSyncAdapter).probeCapabilities()
            SyncChannel.ONEDRIVE ->
                (adapter as OneDriveSyncAdapter).probeCapabilities()
            SyncChannel.SERVER -> {
                val server = adapter as ServerSyncAdapter
                server.checkServerCompatibility()
                server.verifySession()
                server.capabilities
            }
            SyncChannel.LOCAL -> adapter.capabilities
        }

    /** 探针缓存有效期：超期重探，服务端能力变化不被旧结论长期掩盖。 */
    internal const val PROBE_CACHE_TTL_MS: Long = 7L * 24 * 60 * 60 * 1000

    /**
     * 带缓存的能力探测：账号/渠道/位置/空间不变且未过期时
     * 恢复上次探针结果，不再每轮跑全量探针（OneDrive 约
     * 20 次、WebDAV 约 15 次串行请求），增量同步只传变更。
     * [force] 时（首次登录/保存新配置）实测并刷新缓存。
     * 失效规则：配置指纹变化（端点/桶/目录/账号/空间）键
     * 即不命中；缓存损坏/过期/结论不可写一律清掉重探；
     * 探针抛错或结论不可写都不留旧缓存，下一轮必然重探，
     * 不误用失败前的旧结论。同步运行失败另由调用方
     * [invalidateProbeCache]。WebDAV 创建策略与死属性一并缓存。
     */
    fun probeCached(
        config: SyncExperimentConfig,
        channel: SyncChannel,
        params: SyncChannelParams,
        credentials: Map<String, String>,
        spaceId: String?,
        treeUri: String?,
        adapter: SyncAdapter,
        force: Boolean = false
    ): Capabilities {
        if (channel == SyncChannel.LOCAL) {
            return probe(channel, adapter)
        }
        val account = when (channel) {
            SyncChannel.S3 -> credentials[SyncCredentialKeys.S3_ACCESS_KEY_ID].orEmpty()
            SyncChannel.WEBDAV -> params.davUsername
            // OneDrive 账号由令牌决定、无稳定非秘密标识可入键；
            // spaceId 已进指纹，换空间必重探，同空间换账号靠
            // 保存配置时 force 实测 + 空间元数据校验拦截。
            SyncChannel.ONEDRIVE -> ""
            SyncChannel.SERVER -> params.serverUsername
            else -> ""
        }
        val accountHash = sha256Hex(account.toByteArray(Charsets.UTF_8)).take(16)
        val cacheKey = params.fingerprint(channel, spaceId, treeUri) + ":" +
            accountHash
        if (!force && config.probeCacheKey == cacheKey) {
            val cached = decodeProbeCache(config.probeCacheValue, channel)
            if (cached != null && cached.caps.supportsMultiDeviceWrite()) {
                when (adapter) {
                    is OneDriveSyncAdapter -> adapter.restoreCapabilities(cached.caps)
                    is S3SyncAdapter -> adapter.restoreCapabilities(cached.caps)
                    is WebDavSyncAdapter -> adapter.restoreCapabilities(
                        cached.caps, cached.strategy, cached.deadProps
                    )
                    else -> return probe(channel, adapter)
                }
                return cached.caps
            }
            // 损坏/过期/不可写结论：清掉后落到实测，不反复恢复坏缓存。
            config.clearProbeCache()
        }
        val caps = try {
            probe(channel, adapter)
        } catch (e: Throwable) {
            config.clearProbeCache()
            throw e
        }
        if (!caps.supportsMultiDeviceWrite()) {
            // 不可写结论不缓存：服务端修好后下一轮直接重探，
            // 不被旧的失败结论长期挡住。
            config.clearProbeCache()
            return caps
        }
        val (strategy, deadProps) = (adapter as? WebDavSyncAdapter)?.probeState
            ?: ("" to null)
        val resolved = params.withRoute(adapter)
        config.probeCacheKey = resolved.fingerprint(channel, spaceId, treeUri) +
            ":" + accountHash
        config.probeCacheValue = listOf(
            caps.conditionalWrite, caps.consistentList, caps.atomicWrite,
            caps.rangeRead, caps.maxObjectBytes, System.currentTimeMillis(),
            strategy, deadProps?.toString() ?: ""
        ).joinToString("|")
        return caps
    }

    fun invalidateProbeCache(config: SyncExperimentConfig) {
        config.clearProbeCache()
    }

    internal data class CachedProbe(
        val caps: Capabilities,
        val strategy: String?,
        val deadProps: Boolean?
    )

    /**
     * 严格解码探针缓存：字段形态、时间戳新鲜度、渠道专属
     * 字段任一不合规返回 null（调用方清缓存重探），不把
     * 损坏值宽容解释成能力结论。
     */
    internal fun decodeProbeCache(
        value: String?,
        channel: SyncChannel,
        nowEpochMilli: Long = System.currentTimeMillis()
    ): CachedProbe? {
        val parts = value?.split("|") ?: return null
        // 旧格式 6 段（S3/OneDrive），新格式 8 段（多 WebDAV 策略/死属性）。
        if (parts.size != 6 && parts.size != 8) return null
        fun bool(index: Int): Boolean? = when (parts[index]) {
            "true" -> true
            "false" -> false
            else -> null
        }
        val conditional = bool(0) ?: return null
        val consistent = bool(1) ?: return null
        val atomic = bool(2) ?: return null
        val range = bool(3) ?: return null
        val maxBytes = parts[4].toLongOrNull()
            ?.takeIf { it in 1..(64L * 1024 * 1024) } ?: return null
        val probedAt = parts[5].toLongOrNull() ?: return null
        // 容忍一天时钟偏差；过期或时间戳明显来自未来都不采信。
        if (probedAt > nowEpochMilli + 24L * 60 * 60 * 1000 ||
            nowEpochMilli - probedAt > PROBE_CACHE_TTL_MS
        ) {
            return null
        }
        val strategy = parts.getOrNull(6)?.takeIf { it.isNotBlank() }
        val deadProps = when (parts.getOrNull(7)) {
            "true" -> true
            "false" -> false
            "" , null -> null
            else -> return null
        }
        if (channel == SyncChannel.WEBDAV) {
            // WebDAV 必须带实测创建策略；旧 6 段缓存重探补齐。
            if (strategy !in setOf("IF_NONE_MATCH", "MOVE_OVERWRITE")) {
                return null
            }
        }
        return CachedProbe(
            caps = Capabilities(
                conditionalWrite = conditional,
                consistentList = consistent,
                atomicWrite = atomic,
                rangeRead = range,
                maxObjectBytes = maxBytes
            ),
            strategy = strategy,
            deadProps = deadProps
        )
    }

    /** 历史单写者确认与手动能力声明不再授权写入。 */
    fun requireWritable(caps: Capabilities) {
        if (!caps.supportsMultiDeviceWrite()) {
            throw SyncException.Capability(describe(caps))
        }
    }

    fun describe(caps: Capabilities): String = when {
        !caps.conditionalWrite || !caps.atomicWrite -> "网盘无法防止多台设备互相覆盖，已暂停写入。"
        !caps.consistentList -> "刚上传的文件未出现在网盘列表中，已暂停写入。请稍后重试。"
        caps.maxObjectBytes == OneDriveSyncAdapter.SIMPLE_UPLOAD_MAX_BYTES ->
            "小文件读写正常。单个文件最大 64 MiB。"
        else -> "网盘读写测试通过。本次测试没有同步日记。"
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
            if (existing.publicKeyBase64 != SyncKeyLifecycle.encodePublicKey(keys.deviceKeyPair(spaceId).public))
                throw SyncException.Integrity("本机设备公钥与已登记身份不一致")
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
        val localEpoch = keys.keyEpoch(spaceId)
        val manifest = SyncKeyLifecycle.readManifest(adapter, spaceId)
        if (manifest == null && localEpoch == 1L) return null
        if (manifest == null || manifest.epoch < localEpoch)
            throw SyncException.Integrity("密钥世代清单缺失或回退")
        val local = keys.loadDataKey(spaceId)
        try {
            if (manifest.fingerprint == SyncCrypto.spaceFingerprint(local, spaceId)) {
                // 恢复密钥加入已轮换空间，或上次中断在写入世代之前。
                if (manifest.epoch > localEpoch) keys.adoptFetchedKey(spaceId, manifest.epoch, local)
                return null
            }
            if (manifest.epoch != localEpoch + 1L || deviceId !in manifest.deviceIds)
                throw SyncException.Permanent("本机未获本次轮换授权或缺少过渡世代")
            SyncKeyLifecycle.verifyRotation(adapter, manifest, local)
        } finally {
            SyncCrypto.wipe(local)
        }
        val keyPair = keys.deviceKeyPair(spaceId)
        val (epoch, newKey) = SyncKeyLifecycle.fetchDataKey(
            adapter, spaceId, deviceId, keyPair.private
        )
        try {
            if (epoch != manifest.epoch || SyncCrypto.spaceFingerprint(newKey, spaceId) != manifest.fingerprint)
                throw SyncException.Integrity("轮换期间清单发生变化")
            val registered = SyncKeyLifecycle.requireDeviceActive(adapter, spaceId, deviceId, newKey)
            if (registered?.publicKeyBase64 != SyncKeyLifecycle.encodePublicKey(keyPair.public) ||
                registered.keyEpoch != epoch) throw SyncException.Integrity("登记身份与设备密钥不匹配")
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
            adapter.capabilities.requireMultiDeviceWrite()
            val pending = if (keys.rotationInProgress(spaceId)) keys.beginRotation(spaceId) else null
            newKey = pending?.second
            ensureRegistered(
                adapter, spaceId, deviceId, keys, currentKey,
                keys.keyEpoch(spaceId), newKey ?: previousKey
            )
            val registrations = listRegistrations(
                adapter, spaceId, currentKey, newKey ?: previousKey
            )
            val active = registrations.filter { !it.revoked }
            val revokedIds = registrations.filter { it.revoked }
                .map { it.deviceId }
            check(active.any { it.deviceId == deviceId }) {
                "本机不在活跃设备列表中，拒绝轮换"
            }
            val (newEpoch, generated) = pending ?: keys.beginRotation(spaceId)
            newKey = generated
            SyncKeyLifecycle.publishRotation(
                adapter, spaceId, active, revokedIds, generated, newEpoch, currentKey
            )
            keys.commitRotation(spaceId)
            val recovery = SyncCrypto.encodeRecoveryKey(generated)
            var reencrypted = 0
            var reencryptError: String? = null
            try {
                val engine = SyncEngine(
                    replica = replica,
                    requireMultiDeviceSafety = true,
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

/**
 * 同步错误人话版：只说发生了什么、下一步做什么，
 * 不展示传输诊断、临时地址与服务商响应体。
 */
internal fun syncProblemText(error: Exception, channel: SyncChannel? = null): String {
    val reason = error.message.orEmpty()
    val text = when {
        "本机仍有照片只有预览" in reason ->
            "有些原图还在原来的网盘。请先合并并下载原图，再新建空间。"
        "旧手机" in reason || "密钥" in reason || "钥匙" in reason ->
            "未能读取旧同步数据，已停止同步，本机日记不受影响。"
        "桶名已被占用" in reason || "BucketAlreadyExists" in reason ->
            "存储桶名已被占用，请换一个桶名后重试。"
        "建桶权限" in reason ->
            "存储桶不存在，且当前密钥没有建桶权限；请先在服务商控制台建好桶，或换有权限的密钥。"
        "NoSuchBucket" in reason || "桶不存在" in reason ->
            "存储桶不存在，请检查桶名、端点和区域是否填对。"
        "InvalidAccessKeyId" in reason || "SignatureDoesNotMatch" in reason ->
            "Access Key 不对，请核对 Access Key ID 与 Secret，并确认区域填对。"
        "文件夹不存在且无法自动新建" in reason ->
            "网盘文件夹不存在且无法自动新建，请确认 WebDAV 地址正确，或先在网盘里建好该文件夹。"
        "Digest" in reason ->
            "这个 WebDAV 服务只支持 Digest 认证，暂时用不了；请换支持应用密码的服务（如坚果云、Nextcloud）。"
        "507" in reason || "空间不足" in reason ->
            "网盘空间不足，请清理后重试。"
        "401" in reason -> when (channel) {
            SyncChannel.WEBDAV ->
                "账号或应用密码不对。坚果云要用应用密码（不是登录密码），请核对后重试。"
            SyncChannel.S3 -> "Access Key 不对，请核对后重试。"
            else -> "登录已失效，请重新登录网盘。"
        }
        "403" in reason || "AccessDenied" in reason || "授权" in reason -> when (channel) {
            SyncChannel.S3 ->
                "没有读写这个存储桶的权限，请检查密钥权限与桶策略。"
            SyncChannel.WEBDAV ->
                "没有读写权限，请确认应用密码有读写权限后重试。"
            else -> "无法读写网盘，请重新授权。"
        }
        "404" in reason ->
            "网盘里的数据没读完整，已停止同步，本机日记不受影响。请稍后重试。"
        "413" in reason || "单文件上限" in reason ->
            "有文件超过网盘单文件上限，已暂停同步。压缩照片后重试，或改用其他网盘。"
        "409" in reason -> when (channel) {
            SyncChannel.ONEDRIVE ->
                "OneDrive 里有同名文件冲突，已暂停同步，本机日记不受影响。请稍后重试。"
            else -> "网盘文件夹对不上，请确认地址指向已存在的文件夹后重试。"
        }
        error is SyncException.Capability -> when (channel) {
            SyncChannel.ONEDRIVE ->
                "OneDrive 暂时无法保证多台设备安全写入，已暂停同步，本机日记不受影响。" +
                    "请确认用个人 Microsoft 账号登录并已授权应用文件夹，稍后重试。"
            SyncChannel.WEBDAV ->
                "这个 WebDAV 服务不支持防覆盖写入，多台设备同时同步可能互相覆盖，已暂停。" +
                    "可换坚果云、Nextcloud 或 NAS 的 WebDAV 再试。"
            SyncChannel.S3 ->
                "这个 S3 服务不支持防覆盖写入，多台设备同时同步可能互相覆盖，已暂停。" +
                    "可换支持条件写的对象存储（如 R2、MinIO、AWS S3）再试。"
            else -> "网盘暂时无法保证安全写入，已暂停同步。"
        }
        error is SyncException.Integrity ->
            "没有读到完整的同步数据，已停止同步，本机日记不受影响。请稍后重试。"
        error is SyncException.Transient ->
            "连接中断，请检查网络后重试。待同步的日记不会丢。"
        else -> "操作未完成，请核对网盘账号和设置后重试。"
    }
    // 诊断码只含阶段/操作/HTTP 状态，不含账号、地址与响应体，
    // 截图即可定位卡在哪一步。
    val problem = io.daytrace.app.sync.SyncProblem.from(error)
    val diag = problem.operation
    val status = Regex("HTTP (\\d{3})").find(reason)?.groupValues?.get(1)
        ?: Regex("\\b(404|409|412|416)\\b").find(reason)?.value
    val stage = Regex("阶段:([a-z-]+)").find(reason)?.groupValues?.get(1)
    val code = Regex("code=([A-Za-z]+)").find(reason)?.groupValues?.get(1)
        ?.takeIf { it in setOf("itemNotFound", "invalidRequest", "accessDenied",
            "InvalidAccessKeyId", "AccessDenied", "NoSuchBucket", "SignatureDoesNotMatch",
            "AuthorizationHeaderMalformed", "InvalidRegion", "RequestTimeTooSkewed") }
    val parts = listOfNotNull(stage, diag, status?.let { "HTTP $it" }, code).distinct()
    return if (parts.isEmpty()) text
    else text + "（诊断 " + parts.joinToString(" ") + "）"
}
