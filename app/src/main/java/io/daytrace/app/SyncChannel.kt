package io.daytrace.app

import android.content.Context
import io.daytrace.app.sync.Capabilities
import io.daytrace.app.sync.DeviceRegistration
import io.daytrace.app.sync.HttpSyncPolicy
import io.daytrace.app.sync.OneDriveConfig
import io.daytrace.app.sync.OneDriveSyncAdapter
import io.daytrace.app.sync.OneDriveTokenProvider
import io.daytrace.app.sync.OneDriveTokens
import io.daytrace.app.sync.S3Config
import io.daytrace.app.sync.S3SyncAdapter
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

internal enum class SyncChannel(val id: String) {
    S3("s3"),
    WEBDAV("webdav"),
    ONEDRIVE("onedrive");

    companion object {
        fun fromId(id: String?): SyncChannel? =
            entries.firstOrNull { it.id == id }
    }
}

internal val syncWizardChannels: List<SyncChannel> =
    listOf(SyncChannel.ONEDRIVE, SyncChannel.S3, SyncChannel.WEBDAV)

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
    val davPrefix: String = "",
    // OneDrive（AppFolder 下子目录；账号由 OAuth 令牌决定，
    // 非秘密参数不含账号标识）
    val oneDrivePrefix: String = "daytrace/v1",
    // 网络参数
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
        "oneDrivePrefix" to oneDrivePrefix,
        "allowInsecureLocalhost" to allowInsecureLocalhost.toString(),
        "connectTimeoutMs" to connectTimeoutMs.toString(),
        "readTimeoutMs" to readTimeoutMs.toString(),
        "maxAttempts" to maxAttempts.toString()
    )

    /**
     * 存储位置指纹，仅用于识别配置差异，不是写入凭据。
     * 换端点/桶/前缀/目录后指纹变化。
     */
    fun requireSameDestination(channel: SyncChannel, saved: SyncChannelParams) {
        if (fingerprint(channel) != saved.fingerprint(channel) ||
            (channel == SyncChannel.WEBDAV && davUsername != saved.davUsername)) {
            throw SyncException.Permanent("连接位置已改变，不能向其他位置发送现有凭据或变更同步空间")
        }
    }

    fun fingerprint(channel: SyncChannel): String {
        val location = when (channel) {
            SyncChannel.S3 -> listOf(s3Endpoint, s3Region, s3Bucket, s3Prefix, s3PathStyle.toString())
            SyncChannel.WEBDAV -> listOf(davBaseUrl, davPrefix)
            // OneDrive 位置由令牌所属账号 + AppFolder 子目录决定；
            // 指纹不含令牌与账号标识，换账号登录后靠连接测试与
            // 空间元数据校验拦截错位，不靠指纹。
            SyncChannel.ONEDRIVE -> listOf(oneDrivePrefix)
        }
        return channel.id + ":" +
            sha256Hex(location.joinToString("") { "${it.length}:$it" }.toByteArray())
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
                oneDrivePrefix = str("oneDrivePrefix", defaults.oneDrivePrefix),
                allowInsecureLocalhost = BuildConfig.DEBUG && bool("allowInsecureLocalhost"),
                connectTimeoutMs = int("connectTimeoutMs", defaults.connectTimeoutMs),
                readTimeoutMs = int("readTimeoutMs", defaults.readTimeoutMs),
                maxAttempts = int("maxAttempts", defaults.maxAttempts).coerceIn(1, 8)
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
        (SyncChannel.entries.map { it.id } + listOf("server", "local")).forEach { id ->
            val alias = "credential:$id:$spaceId"
            val file = File(dir, sha256Hex(alias.toByteArray()).take(32) + ".wrapped")
            check(!file.exists() || file.delete()) { "无法移除同步凭据" }
            runCatching {
                AndroidKeystoreWrapper(alias).deleteKey()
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
    ): SyncAdapter = when (channel) {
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
                    val staged = OneDriveAuthStaging.stagedTokens(context)
                    if (spaceId != null && staged?.refreshToken != credentials[SyncCredentialKeys.ONEDRIVE_REFRESH_TOKEN]) {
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
    }

    fun probe(channel: SyncChannel, adapter: SyncAdapter): Capabilities =
        when (channel) {
            SyncChannel.S3 -> (adapter as S3SyncAdapter).probeCapabilities()
            SyncChannel.WEBDAV ->
                (adapter as WebDavSyncAdapter).probeCapabilities()
            SyncChannel.ONEDRIVE ->
                (adapter as OneDriveSyncAdapter).probeCapabilities()
        }

    /** 历史单写者确认与手动能力声明不再授权写入。 */
    fun requireWritable(caps: Capabilities) {
        if (!caps.supportsMultiDeviceWrite()) {
            throw SyncException.Capability("已暂停写入。当前渠道" + describeMissing(caps))
        }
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
            else "（暂停写入）"

    private fun yesNo(value: Boolean): String = if (value) "是" else "否"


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
