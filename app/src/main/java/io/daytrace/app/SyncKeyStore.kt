package io.daytrace.app

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import androidx.core.content.edit
import io.daytrace.app.sync.KeyWrapper
import io.daytrace.app.sync.SyncCrypto
import io.daytrace.app.sync.SyncException
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore 密钥包装与同步空间密钥管理（实验实现，默认关闭）。
 *
 * - 每个同步空间一把数据密钥；数据密钥只以 Keystore 包装密文落盘
 *   （filesDir/sync-keys/<spaceHash>.wrapped），明文密钥、恢复密钥、
 *   凭据永不写入 SharedPreferences、数据库、备份或日志。
 * - Keystore 包装密钥不可导出，别名按空间区分；可用 StrongBox 时
 *   优先 StrongBox（API 28+，失败回退普通 Keystore 并记录标志）。
 * - 不要求用户认证解包、不开启生物识别失效：后台同步需要无人值守
 *   解包，且新增指纹不应让同步密钥永久失效；恢复密钥是最终兜底。
 * - 密钥错误/失效时抛 [SyncException.Permanent]，上层暂停同步并
 *   提示用户用恢复密钥重新加入，绝不生成新密钥覆盖旧空间数据。
 * - 设备登记/撤销与密钥轮换见 sync/SyncKeyLifecycle 与
 *   [SyncSpaceKeys] 的世代/轮换日志；已获旧密钥的设备无法被
 *   远程抹除，撤销须配合轮换与渠道凭据吊销（诚实边界见
 *   SyncKeyLifecycle 文件头）。独立安全审查前不开放真实同步。
 */
internal class AndroidKeystoreWrapper(private val spaceId: String) : KeyWrapper {

    private val alias: String = "daytrace-sync-" + sha256Hex(spaceId.toByteArray()).take(32)

    /** 本空间包装密钥是否在 StrongBox 中（仅诊断，不含密钥材料）。 */
    var strongBox: Boolean = false
        private set

    override fun wrap(dataKey: ByteArray, context: String): ByteArray {
        require(context == spaceId) { "包装 context 必须与空间一致" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey())
        cipher.updateAAD(aad(context))
        val ciphertext = cipher.doFinal(dataKey)
        val nonce = cipher.iv
        require(nonce.size == SyncCrypto.NONCE_BYTES) { "Keystore nonce 长度异常" }
        val out = ByteArray(1 + nonce.size + ciphertext.size)
        out[0] = SyncCrypto.FORMAT_VERSION.toByte()
        nonce.copyInto(out, 1)
        ciphertext.copyInto(out, 1 + nonce.size)
        return out
    }

    override fun unwrap(wrapped: ByteArray, context: String): ByteArray =
        unwrapSized(wrapped, context, SyncCrypto.DATA_KEY_BYTES)

    /** 解包任意长度秘密（设备私钥等），[expectedBytes] 为期望长度。 */
    fun unwrapSized(wrapped: ByteArray, context: String, expectedBytes: Int): ByteArray {
        require(context == spaceId) { "解包 context 必须与空间一致" }
        if (wrapped.size < 1 + SyncCrypto.NONCE_BYTES + 16 ||
            wrapped[0] != SyncCrypto.FORMAT_VERSION.toByte()
        ) {
            throw SyncCrypto.SyncCryptoException("keystore wrapped container invalid")
        }
        val nonce = wrapped.copyOfRange(1, 1 + SyncCrypto.NONCE_BYTES)
        val ciphertext = wrapped.copyOfRange(1 + SyncCrypto.NONCE_BYTES, wrapped.size)
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE, wrappingKey(),
                GCMParameterSpec(SyncCrypto.GCM_TAG_BITS, nonce)
            )
            cipher.updateAAD(aad(context))
            val dataKey = cipher.doFinal(ciphertext)
            if (dataKey.size != expectedBytes) {
                SyncCrypto.wipe(dataKey)
                throw SyncCrypto.SyncCryptoException("unwrapped key has unexpected length")
            }
            dataKey
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw SyncException.Permanent("同步密钥已失效，请重新登录网盘开启同步", e)
        } catch (e: SyncCrypto.SyncCryptoException) {
            throw e
        } catch (e: Exception) {
            // 密钥错误、容器篡改、Keystore 异常统一按永久失败暂停，
            // 不区分原因、不自动重试、不生成新密钥覆盖。
            throw SyncException.Permanent("同步密钥无法解开，已暂停同步", e)
        }
    }

    private fun aad(context: String): ByteArray =
        "daytrace/sync/wrap/keystore/v1\u0000$context".toByteArray(Charsets.UTF_8)

    private fun wrappingKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
        return generateKey()
    }

    private fun generateKey(): SecretKey {
        fun spec(strongBox: Boolean): KeyGenParameterSpec {
            val builder = KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
            if (strongBox && Build.VERSION.SDK_INT >= 28) {
                builder.setIsStrongBoxBacked(true)
            }
            return builder.build()
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                generator.init(spec(true))
                val key = generator.generateKey()
                strongBox = true
                return key
            } catch (_: StrongBoxUnavailableException) {
                // 设备无 StrongBox，回退普通 Keystore（仍不可导出）。
            }
        }
        generator.init(spec(false))
        strongBox = false
        return generator.generateKey()
    }

    /** 删除本空间包装密钥（停止同步/退出空间时调用，不可恢复）。 */
    fun deleteKey() {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

/**
 * 同步实验配置（非秘密）：开关、渠道、渠道非秘密参数（端点/桶/前缀/
 * 用户名等）、目录 URI、空间 ID、状态与错误摘要。
 * 数据密钥与渠道凭据（S3 密钥、WebDAV 密码、服务端令牌）不在此存储，
 * 分别走 [SyncSpaceKeys] 与 SyncCredentialStore 的 Keystore 包装文件；
 * 应用备份整体关闭（allowBackup=false + extraction 排除全部域），
 * 凭据不进备份。默认全部关闭，未启用时不启动任何后台任务。
 */
internal class SyncExperimentConfig(context: Context, targetId: String? = null) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(
            targetId?.let { "sync_" + sha256Hex(it.toByteArray()) } ?: "sync_experiment",
            Context.MODE_PRIVATE
        )

    var enabled: Boolean
        get() = BuildConfig.SYNC_AVAILABLE && prefs.getBoolean("enabled", false)
        set(value) = prefs.edit { putBoolean("enabled", value) }
    var treeUri: String?
        get() = prefs.getString("tree_uri", null)
        set(value) = prefs.edit { putString("tree_uri", value) }
    var spaceId: String?
        get() = prefs.getString("space_id", null)
        set(value) = prefs.edit { putString("space_id", value) }

    /** 当前渠道 id（local/server/s3/webdav）；旧版无此键时按本地目录。 */
    var channelId: String
        get() = prefs.getString("channel", null) ?: "local"
        set(value) = prefs.edit { putString("channel", value) }

    /**
     * 渠道非秘密参数：key 见 SyncChannelParams 字段名，值一律字符串。
     * 凭据字段禁止写入此处（界面与保存路径双重约束）。
     */
    fun channelParam(key: String): String? = prefs.getString("ch_$key", null)

    fun putChannelParams(params: Map<String, String>) = prefs.edit {
        params.forEach { (key, value) -> putString("ch_$key", value) }
    }

    /**
     * 单写者降级确认绑定的渠道配置指纹（渠道+端点+位置，不含凭据）。
     * 配置变更后指纹变化，旧确认自动失效，须重新确认。
     */
    var singleWriterAckFor: String?
        get() = prefs.getString("single_writer_ack_for", null)
        set(value) = prefs.edit { putString("single_writer_ack_for", value) }
    var mergePending: Boolean
        get() = prefs.getBoolean("merge_pending", false)
        set(value) = prefs.edit { putBoolean("merge_pending", value) }

    var autoSync: Boolean
        get() = prefs.getBoolean("auto", true)
        set(value) = prefs.edit { putBoolean("auto", value) }
    var wifiOnly: Boolean
        get() = prefs.getBoolean("wifi_only", false)
        set(value) = prefs.edit { putBoolean("wifi_only", value) }

    /**
     * 照片原图模式（0.2.8）：true 仅预览——同步后本地只存缩略图，
     * 原图留在网盘，点开才下载（默认，省本地空间）；false 自动
     * 下载原图到本地。日记文字始终本地保留，不受此开关影响。
     */
    var previewOnlyPhotos: Boolean
        get() = prefs.getBoolean("preview_only_photos", true)
        set(value) = prefs.edit { putBoolean("preview_only_photos", value) }
    /** SAF 目录无可靠条件写：用户明确确认单写者降级后才允许推送。 */
    var singleWriterAcknowledged: Boolean
        get() = prefs.getBoolean("single_writer_ack", false)
        set(value) = prefs.edit { putBoolean("single_writer_ack", value) }
    var lastSyncAt: Long
        get() = prefs.getLong("last_sync_at", 0L)
        set(value) = prefs.edit { putLong("last_sync_at", value) }
    var lastError: String?
        get() = prefs.getString("last_error", null)
        set(value) = prefs.edit { putString("last_error", value) }
    var pausedForKey: Boolean
        get() = prefs.getBoolean("paused_key", false)
        set(value) = prefs.edit { putBoolean("paused_key", value) }

    /** 能力探针缓存：键含渠道/位置/账号指纹，值含能力与时间。 */
    var probeCacheKey: String?
        get() = prefs.getString("probe_cache_key", null)
        set(value) = prefs.edit { putString("probe_cache_key", value) }
    var probeCacheValue: String?
        get() = prefs.getString("probe_cache_value", null)
        set(value) = prefs.edit { putString("probe_cache_value", value) }
    fun clearProbeCache() = prefs.edit {
        remove("probe_cache_key"); remove("probe_cache_value")
    }

    /**
     * 已确认明文的空间指纹（渠道+位置+spaceId）：确认后每轮
     * 同步不再多读一次空间元数据查旧版加密，无变化同步更快。
     * 位置/空间变化指纹即变，自动重新核对；远端若被换成旧版
     * 数据，引擎预检仍会拒绝并提示，不会误写。
     */
    var plaintextVerifiedFor: String?
        get() = prefs.getString("plaintext_verified_for", null)
        set(value) = prefs.edit { putString("plaintext_verified_for", value) }

    // ---- 多网盘并行同步：目标列表 ----
    // 每个目标 = 一个网盘账号/位置 + 独立同步空间；凭据仍按
    // spaceId+channel 存 Keystore，这里只存非秘密参数。当前
    // channel/space/params 字段是“正在运行的目标”的镜像，
    // 旧代码路径不变；切换目标时整组换入。
    fun targets(): List<SyncTarget> {
        val raw = prefs.getString("targets_v1", null)
        val parsed = raw?.lines()?.mapNotNull { SyncTarget.decode(it) } ?: emptyList()
        if (raw != null) return parsed
        val space = spaceId ?: return emptyList()
        val migrated = SyncTarget(
            id = SyncTarget.idOf(channelId, space), channelId = channelId,
            spaceId = space,
            params = SyncChannelParams.fromConfig(this).toMap(),
            treeUri = treeUri, enabled = enabled,
            lastSyncAt = lastSyncAt, lastError = lastError,
            plaintextVerifiedFor = plaintextVerifiedFor
        )
        saveTargets(listOf(migrated))
        activeTargetId = migrated.id
        return listOf(migrated)
    }
    fun saveTargets(targets: List<SyncTarget>) = prefs.edit {
        putString("targets_v1", targets.joinToString("\n") { it.encode() })
    }
    var activeTargetId: String?
        get() = prefs.getString("active_target", null)
        set(value) = prefs.edit { putString("active_target", value) }
    fun updateTarget(id: String, update: (SyncTarget) -> SyncTarget) = synchronized(prefs) {
        saveTargets(targets().map { if (it.id == id) update(it) else it })
    }
    fun upsertTarget(target: SyncTarget) = synchronized(prefs) {
        val list = targets().filter { it.id != target.id } + target
        saveTargets(list)
    }
    fun removeTarget(id: String) = synchronized(prefs) {
        saveTargets(targets().filter { it.id != id })
        if (activeTargetId == id) activeTargetId = targets().firstOrNull()?.id
    }
    /** 把目标换入当前镜像字段（运行/编辑该目标前调用）。 */
    fun applyTarget(target: SyncTarget) {
        channelId = target.channelId
        putChannelParams(target.params)
        spaceId = target.spaceId
        treeUri = target.treeUri
        lastSyncAt = target.lastSyncAt
        lastError = target.lastError
        plaintextVerifiedFor = target.plaintextVerifiedFor
        activeTargetId = target.id
    }
    /** 把当前镜像字段写回目标列表（运行/编辑后调用）。 */
    fun captureActiveTarget() {
        val id = activeTargetId ?: return
        val space = spaceId ?: return
        val existing = targets().firstOrNull { it.id == id }
        upsertTarget(SyncTarget(
            id = id, channelId = channelId, spaceId = space,
            params = SyncChannelParams.fromConfig(this).toMap(),
            treeUri = treeUri, enabled = existing?.enabled ?: enabled,
            lastSyncAt = lastSyncAt, lastError = lastError,
            plaintextVerifiedFor = plaintextVerifiedFor
        ))
    }

    fun clearSpace() = prefs.edit {
        remove("space_id"); remove("tree_uri")
        putBoolean("enabled", false)
        putBoolean("single_writer_ack", false)
        remove("single_writer_ack_for")
        putBoolean("paused_key", false)
        remove("probe_cache_key"); remove("probe_cache_value")
        remove("last_error")
        // 多网盘：只移除当前目标，其余网盘继续同步。
        activeTargetId?.let { id ->
            putString("targets_v1", targets().filter { it.id != id }
                .joinToString("\n") { it.encode() })
            remove("active_target")
        }
        // 渠道非秘密参数保留，方便重新加入时预填；凭据由
        // SyncCredentialStore 在退出流程中单独删除。
    }
}

/**
 * 同步空间密钥生命周期：创建、恢复密钥加入、加载、退出。
 * 数据密钥明文只在内存中短暂存在，调用方用后清零。
 */
internal class SyncSpaceKeys(context: Context) {
    private val dir = File(context.filesDir, "sync-keys")

    private fun spacePrefix(spaceId: String): String =
        sha256Hex(spaceId.toByteArray()).take(32)

    private fun wrappedFile(spaceId: String): File =
        File(dir, spacePrefix(spaceId) + ".wrapped")

    private fun previousWrappedFile(spaceId: String): File =
        File(dir, spacePrefix(spaceId) + ".prev.wrapped")

    private fun epochFile(spaceId: String): File =
        File(dir, spacePrefix(spaceId) + ".epoch")

    private fun rotationWrappedFile(spaceId: String): File =
        File(dir, spacePrefix(spaceId) + ".rotation.wrapped")

    private fun rotationEpochFile(spaceId: String): File =
        File(dir, spacePrefix(spaceId) + ".rotation.epoch")

    private fun devicePrivateFile(spaceId: String): File =
        File(dir, spacePrefix(spaceId) + ".device.wrapped")

    private fun devicePublicFile(spaceId: String): File =
        File(dir, spacePrefix(spaceId) + ".device.pub")

    fun hasKey(spaceId: String): Boolean = wrappedFile(spaceId).isFile

    /**
     * 创建新空间：生成空间 ID 与数据密钥，包装落盘。
     * @return 空间 ID 与恢复密钥文本（只展示一次，调用方不得落盘/记日志）。
     */
    fun createSpace(): Pair<String, String> {
        val spaceId = "space-" + UUID.randomUUID().toString()
        return spaceId to createSpaceFor(spaceId)
    }

    /**
     * 为既有空间 ID 创建数据密钥（自建服务端空间 ID 由服务端分配）。
     * 本机已有该空间密钥时拒绝覆盖，防止误操作毁掉旧空间解密能力。
     * @return 恢复密钥文本（只展示一次，调用方不得落盘/记日志）。
     */
    fun createSpaceFor(spaceId: String): String {
        require(spaceId.isNotBlank()) { "spaceId 不得为空" }
        if (hasKey(spaceId)) {
            throw SyncException.Permanent(
                "本机已有该空间的同步密钥，拒绝生成新密钥覆盖"
            )
        }
        val dataKey = SyncCrypto.generateDataKey()
        try {
            storeWrapped(spaceId, dataKey)
            // 新空间世代从 1 起，清除可能残留的旧世代记录。
            epochFile(spaceId).delete()
            previousWrappedFile(spaceId).delete()
            return SyncCrypto.encodeRecoveryKey(dataKey)
        } finally {
            SyncCrypto.wipe(dataKey)
        }
    }

    /**
     * 采纳凭设备私钥取得的新世代数据密钥（轮换后其他设备切换）：
     * 当前密钥降为上一世代（旧密文回退解密），新密钥成为当前。
     * 世代不高于本机时拒绝（防回滚到旧密钥）。
     */
    fun adoptFetchedKey(spaceId: String, epoch: Long, dataKey: ByteArray) {
        require(dataKey.size == SyncCrypto.DATA_KEY_BYTES) { "数据密钥长度非法" }
        if (epoch <= keyEpoch(spaceId)) {
            throw SyncException.Permanent("取到的密钥世代不高于本机，拒绝回退")
        }
        val current = wrappedFile(spaceId)
        if (current.isFile) {
            // 上次可能已替换当前钥，尚未来得及写世代。此时必须保留原上一代。
            val installed = loadDataKey(spaceId)
            try {
                if (!java.security.MessageDigest.isEqual(installed, dataKey))
                    copyFileAtomic(current, previousWrappedFile(spaceId))
            } finally {
                SyncCrypto.wipe(installed)
            }
        }
        storeWrapped(spaceId, dataKey)
        writeTextAtomic(epochFile(spaceId), epoch.toString())
    }

    /**
     * 用恢复密钥加入已有空间。校验和错误立即拒绝；
     * [expectedFingerprint] 非空时核对空间指纹，不符拒绝落盘。
     */
    fun joinWithRecoveryKey(
        spaceId: String,
        recoveryKeyText: String,
        expectedFingerprint: String? = null
    ) {
        val dataKey = try {
            SyncCrypto.decodeRecoveryKey(recoveryKeyText)
        } catch (e: SyncCrypto.SyncCryptoException) {
            throw SyncException.Permanent("恢复密钥不正确，请核对后重试", e)
        }
        try {
            if (expectedFingerprint != null &&
                SyncCrypto.spaceFingerprint(dataKey, spaceId) != expectedFingerprint
            ) {
                throw SyncException.Permanent("恢复密钥与该同步空间不匹配")
            }
            storeWrapped(spaceId, dataKey)
        } finally {
            SyncCrypto.wipe(dataKey)
        }
    }

    /** 采纳网盘中保存的数据密钥（纯纯写作式：登录同一网盘账号自动取得）。 */
    fun installDataKey(spaceId: String, dataKey: ByteArray, epoch: Long = 1L) {
        require(dataKey.size == SyncCrypto.DATA_KEY_BYTES && epoch > 0) { "同步密钥无效" }
        // Signing back in cannot silently replace a local key or roll back its
        // epoch. Key rotation has its own authenticated adoption path.
        if (hasKey(spaceId)) {
            val current = loadDataKey(spaceId)
            try {
                if (keyEpoch(spaceId) != epoch || !java.security.MessageDigest.isEqual(current, dataKey)) {
                    throw SyncException.Permanent("网盘与本机的密钥不一致，已保留本机密钥并暂停同步")
                }
                return
            } finally {
                SyncCrypto.wipe(current)
            }
        }
        storeWrapped(spaceId, dataKey)
        if (epoch > 1L) writeTextAtomic(epochFile(spaceId), epoch.toString())
        else epochFile(spaceId).delete()
    }

    /**
     * 加载空间数据密钥（调用方用后清零）。包装缺失/解不开抛
     * [SyncException.Permanent]，上层据此暂停同步等待恢复密钥。
     */
    fun loadDataKey(spaceId: String): ByteArray {
        val file = wrappedFile(spaceId)
        if (!file.isFile) {
            throw SyncException.Permanent("本机没有同步密钥，请重新登录网盘开启同步")
        }
        val wrapped = try {
            file.readBytes()
        } catch (e: Exception) {
            throw SyncException.Permanent("同步密钥文件不可读，已暂停同步", e)
        }
        if (wrapped.size > 4096) {
            throw SyncException.Permanent("同步密钥文件异常，已暂停同步")
        }
        return AndroidKeystoreWrapper(spaceId).unwrap(wrapped, spaceId)
    }

    /** 校验本机密钥与空间指纹是否匹配（写前检查，错误即暂停）。 */
    fun verifyFingerprint(spaceId: String, expectedFingerprint: String): Boolean {
        val dataKey = loadDataKey(spaceId)
        try {
            return SyncCrypto.spaceFingerprint(dataKey, spaceId) == expectedFingerprint
        } finally {
            SyncCrypto.wipe(dataKey)
        }
    }

    /** 当前数据密钥世代（无记录时为 1）。 */
    fun keyEpoch(spaceId: String): Long {
        val file = epochFile(spaceId)
        if (!file.exists()) return 1L
        return file.readText().trim().toLongOrNull()?.takeIf { it > 0 }
            ?: throw SyncException.Permanent("同步密钥世代异常，已暂停同步")
    }

    /** 上一世代数据密钥（轮换过渡期解密旧密文用），无则 null。 */
    fun loadPreviousDataKey(spaceId: String): ByteArray? {
        val file = previousWrappedFile(spaceId)
        if (!file.isFile) return null
        val wrapped = file.readBytes()
        if (wrapped.size > 4096) {
            throw SyncException.Permanent("上一世代同步密钥文件异常，已暂停同步")
        }
        return AndroidKeystoreWrapper(spaceId).unwrap(wrapped, spaceId)
    }

    /**
     * 开始（或恢复）一次轮换：生成新世代数据密钥并以轮换日志
     * 持久化（Keystore 包装），返回新世代与新密钥（调用方用后
     * 清零）。日志已存在时返回同一把新密钥，发布中断后重跑
     * [io.daytrace.app.sync.SyncKeyLifecycle.publishRotation]
     * 幂等收敛，不会生成第二把新密钥导致已包装设备失效。
     */
    fun beginRotation(spaceId: String): Pair<Long, ByteArray> {
        val journal = rotationWrappedFile(spaceId)
        val journalEpoch = rotationEpochFile(spaceId)
        if (journal.isFile && journalEpoch.isFile) {
            val epoch = journalEpoch.readText().trim().toLongOrNull()
                ?: throw SyncException.Permanent("轮换日志损坏，已暂停轮换")
            val wrapped = journal.readBytes()
            if (wrapped.size > 4096) {
                throw SyncException.Permanent("轮换日志异常，已暂停轮换")
            }
            return epoch to AndroidKeystoreWrapper(spaceId).unwrap(wrapped, spaceId)
        }
        val newEpoch = keyEpoch(spaceId) + 1
        val newKey = SyncCrypto.generateDataKey()
        try {
            storeWrappedTo(journal, spaceId, newKey)
            writeTextAtomic(journalEpoch, newEpoch.toString())
            return newEpoch to newKey.copyOf()
        } finally {
            SyncCrypto.wipe(newKey)
        }
    }

    /**
     * 提交轮换（远端清单已推进后调用）：当前密钥降为上一世代
     * （旧密文仍可读），轮换日志密钥成为当前密钥，世代落盘。
     * 中断恢复：任一步崩溃后重跑本方法或 [beginRotation] 均可
     * 收敛——日志在则以日志为准，日志已清且世代已推进视为完成。
     */
    fun commitRotation(spaceId: String) {
        val journal = rotationWrappedFile(spaceId)
        val journalEpoch = rotationEpochFile(spaceId)
        if (!journal.isFile || !journalEpoch.isFile) {
            throw SyncException.Permanent("没有进行中的轮换，无法提交")
        }
        val newEpoch = journalEpoch.readText().trim().toLongOrNull()
            ?: throw SyncException.Permanent("轮换日志损坏，已暂停轮换")
        val current = wrappedFile(spaceId)
        // 中断在替换当前钥之后时，重放绝不能把上一世代覆盖成新钥。
        if (newEpoch < keyEpoch(spaceId)) throw SyncException.Permanent("轮换日志世代已过期")
        if (!current.isFile || !current.readBytes().contentEquals(journal.readBytes())) {
            if (current.isFile) copyFileAtomic(current, previousWrappedFile(spaceId))
            copyFileAtomic(journal, current)
        }
        writeTextAtomic(epochFile(spaceId), newEpoch.toString())
        journal.delete()
        journalEpoch.delete()
    }

    /** 放弃未发布的轮换（仅限清单推进前调用，否则设备世代分叉）。 */
    fun abortRotation(spaceId: String) {
        rotationWrappedFile(spaceId).delete()
        rotationEpochFile(spaceId).delete()
    }

    /** 是否有进行中的轮换日志。 */
    fun rotationInProgress(spaceId: String): Boolean =
        rotationWrappedFile(spaceId).isFile

    /**
     * 本机设备密钥对（与数据密钥、渠道凭据独立）：首次调用生成，
     * 私钥 Keystore 包装落盘、公钥明文登记文件。撤销本机时由
     * 远端注册表 + 包装对象删除生效，私钥本身不外传。
     */
    fun deviceKeyPair(spaceId: String): java.security.KeyPair {
        val privateFile = devicePrivateFile(spaceId)
        val publicFile = devicePublicFile(spaceId)
        if (privateFile.isFile && publicFile.isFile) {
            val wrapped = privateFile.readBytes()
            if (wrapped.size > 8192) {
                throw SyncException.Permanent("设备私钥文件异常，已暂停同步")
            }
            // 私钥长度由编码决定：先按文件内记录的长度解包。
            val encodedLength = wrappedLengthOf(wrapped)
            val encoded = AndroidKeystoreWrapper(spaceId)
                .unwrapSized(wrapped.copyOfRange(4, wrapped.size), spaceId, encodedLength)
            try {
                val privateKey =
                    io.daytrace.app.sync.SyncKeyLifecycle.decodePrivateKey(encoded)
                val publicKey = io.daytrace.app.sync.SyncKeyLifecycle
                    .decodePublicKey(publicFile.readText().trim())
                return java.security.KeyPair(publicKey, privateKey)
            } finally {
                SyncCrypto.wipe(encoded)
            }
        }
        val keyPair = io.daytrace.app.sync.SyncKeyLifecycle.generateDeviceKeyPair()
        val encoded = io.daytrace.app.sync.SyncKeyLifecycle
            .encodePrivateKey(keyPair.private)
        try {
            storeWrappedSized(privateFile, spaceId, encoded)
            writeTextAtomic(
                publicFile,
                io.daytrace.app.sync.SyncKeyLifecycle.encodePublicKey(keyPair.public)
            )
        } finally {
            SyncCrypto.wipe(encoded)
        }
        return keyPair
    }

    /** 退出空间：删除全部密钥文件与 Keystore 包装密钥，不可恢复。 */
    fun forgetSpace(spaceId: String) {
        listOf(
            wrappedFile(spaceId), previousWrappedFile(spaceId), epochFile(spaceId),
            rotationWrappedFile(spaceId), rotationEpochFile(spaceId),
            devicePrivateFile(spaceId), devicePublicFile(spaceId)
        ).forEach { it.delete() }
        runCatching { AndroidKeystoreWrapper(spaceId).deleteKey() }
    }

    private fun storeWrapped(spaceId: String, dataKey: ByteArray) =
        storeWrappedTo(wrappedFile(spaceId), spaceId, dataKey)

    private fun storeWrappedTo(target: File, spaceId: String, secret: ByteArray) {
        check(dir.mkdirs() || dir.isDirectory) { "无法创建同步密钥目录" }
        val wrapped = AndroidKeystoreWrapper(spaceId).wrap(secret, spaceId)
        writeBytesAtomic(target, wrapped)
    }

    /**
     * 包装任意长度秘密：文件头 4 字节大端记录明文长度，
     * 解包时据此校验（见 [wrappedLengthOf]）。
     */
    private fun storeWrappedSized(target: File, spaceId: String, secret: ByteArray) {
        check(dir.mkdirs() || dir.isDirectory) { "无法创建同步密钥目录" }
        val wrapped = AndroidKeystoreWrapper(spaceId).wrap(secret, spaceId)
        val out = ByteArray(4 + wrapped.size)
        out[0] = (secret.size ushr 24).toByte()
        out[1] = (secret.size ushr 16).toByte()
        out[2] = (secret.size ushr 8).toByte()
        out[3] = secret.size.toByte()
        wrapped.copyInto(out, 4)
        writeBytesAtomic(target, out)
    }

    private fun wrappedLengthOf(fileBytes: ByteArray): Int {
        if (fileBytes.size < 5) {
            throw SyncException.Permanent("设备私钥文件异常，已暂停同步")
        }
        val length = ((fileBytes[0].toInt() and 0xff) shl 24) or
            ((fileBytes[1].toInt() and 0xff) shl 16) or
            ((fileBytes[2].toInt() and 0xff) shl 8) or
            (fileBytes[3].toInt() and 0xff)
        if (length !in 1..4096) {
            throw SyncException.Permanent("设备私钥文件异常，已暂停同步")
        }
        return length
    }

    private fun writeBytesAtomic(target: File, bytes: ByteArray) {
        check(dir.mkdirs() || dir.isDirectory) { "无法创建同步密钥目录" }
        val tmp = File(dir, ".tmp-" + UUID.randomUUID())
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            check(tmp.renameTo(target)) { "无法保存同步密钥" }
        } finally {
            tmp.delete()
        }
    }

    private fun writeTextAtomic(target: File, text: String) =
        writeBytesAtomic(target, text.toByteArray(Charsets.UTF_8))

    private fun copyFileAtomic(source: File, target: File) =
        writeBytesAtomic(target, source.readBytes())

    companion object {
        /** 生成随机空间 ID（与 [createSpace] 同格式，供测试与加入流程）。 */
        fun newSpaceId(random: SecureRandom = SecureRandom()): String {
            val bytes = ByteArray(16).also { random.nextBytes(it) }
            return "space-" + sha256Hex(bytes).take(32)
        }
    }
}

/** 一个并行同步目标（网盘账号/位置 + 独立空间）。非秘密参数。 */
internal data class SyncTarget(
    val id: String,
    val channelId: String,
    val spaceId: String,
    val params: Map<String, String>,
    val treeUri: String?,
    val enabled: Boolean,
    val lastSyncAt: Long,
    val lastError: String?,
    val plaintextVerifiedFor: String?,
    val remaining: Int = 0
) {
    fun encode(): String {
        fun b64(v: String?) = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString((v ?: "").toByteArray(Charsets.UTF_8))
        val paramsText = params.entries.sortedBy { it.key }
            .joinToString(",") { it.key + "=" + b64(it.value) }
        return listOf(
            b64(id), b64(channelId), b64(spaceId), b64(paramsText),
            b64(treeUri), if (enabled) "1" else "0",
            lastSyncAt.toString(), b64(lastError), b64(plaintextVerifiedFor), remaining.toString()
        ).joinToString(";")
    }
    companion object {
        fun idOf(channelId: String, spaceId: String) = channelId + ":" + spaceId
        fun decode(line: String): SyncTarget? = runCatching {
            fun unb64(v: String) = String(
                java.util.Base64.getUrlDecoder().decode(v), Charsets.UTF_8
            ).takeIf { it.isNotEmpty() }
            val f = line.split(";")
            if (f.size !in 9..10) return null
            val params = unb64(f[3])?.split(",")?.mapNotNull { pair ->
                val i = pair.indexOf('=')
                if (i <= 0) null else pair.substring(0, i) to
                    (unb64(pair.substring(i + 1)) ?: "")
            }?.toMap() ?: emptyMap()
            SyncTarget(
                id = unb64(f[0]) ?: return null,
                channelId = unb64(f[1]) ?: return null,
                spaceId = unb64(f[2]) ?: return null,
                params = params, treeUri = unb64(f[4]),
                enabled = f[5] == "1", lastSyncAt = f[6].toLongOrNull() ?: 0L,
                lastError = unb64(f[7]), plaintextVerifiedFor = unb64(f[8]),
                remaining = f.getOrNull(9)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            )
        }.getOrNull()
    }
}
