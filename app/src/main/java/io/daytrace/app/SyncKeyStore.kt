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
 * - 设备撤销与密钥轮换尚未实现（门禁：独立安全审查前不开放真实
 *   同步，见 docs/SYNC_ARCHITECTURE.md）。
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

    override fun unwrap(wrapped: ByteArray, context: String): ByteArray {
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
            if (dataKey.size != SyncCrypto.DATA_KEY_BYTES) {
                SyncCrypto.wipe(dataKey)
                throw SyncCrypto.SyncCryptoException("unwrapped key has unexpected length")
            }
            dataKey
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw SyncException.Permanent("同步密钥已失效，请用恢复密钥重新加入", e)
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
 * 同步实验配置（非秘密）：开关、目录 URI、空间 ID、状态与错误摘要。
 * 密钥与凭据不在此存储。默认全部关闭，未启用时不启动任何后台任务。
 */
internal class SyncExperimentConfig(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("sync_experiment", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(value) = prefs.edit { putBoolean("enabled", value) }
    var treeUri: String?
        get() = prefs.getString("tree_uri", null)
        set(value) = prefs.edit { putString("tree_uri", value) }
    var spaceId: String?
        get() = prefs.getString("space_id", null)
        set(value) = prefs.edit { putString("space_id", value) }
    var autoSync: Boolean
        get() = prefs.getBoolean("auto", true)
        set(value) = prefs.edit { putBoolean("auto", value) }
    var wifiOnly: Boolean
        get() = prefs.getBoolean("wifi_only", false)
        set(value) = prefs.edit { putBoolean("wifi_only", value) }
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

    fun clearSpace() = prefs.edit {
        remove("space_id"); remove("tree_uri")
        putBoolean("enabled", false)
        putBoolean("single_writer_ack", false)
        putBoolean("paused_key", false)
        remove("last_error")
    }
}

/**
 * 同步空间密钥生命周期：创建、恢复密钥加入、加载、退出。
 * 数据密钥明文只在内存中短暂存在，调用方用后清零。
 */
internal class SyncSpaceKeys(context: Context) {
    private val dir = File(context.filesDir, "sync-keys")

    private fun wrappedFile(spaceId: String): File =
        File(dir, sha256Hex(spaceId.toByteArray()).take(32) + ".wrapped")

    fun hasKey(spaceId: String): Boolean = wrappedFile(spaceId).isFile

    /**
     * 创建新空间：生成空间 ID 与数据密钥，包装落盘。
     * @return 空间 ID 与恢复密钥文本（只展示一次，调用方不得落盘/记日志）。
     */
    fun createSpace(): Pair<String, String> {
        val spaceId = "space-" + UUID.randomUUID().toString()
        val dataKey = SyncCrypto.generateDataKey()
        try {
            storeWrapped(spaceId, dataKey)
            return spaceId to SyncCrypto.encodeRecoveryKey(dataKey)
        } finally {
            SyncCrypto.wipe(dataKey)
        }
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

    /**
     * 加载空间数据密钥（调用方用后清零）。包装缺失/解不开抛
     * [SyncException.Permanent]，上层据此暂停同步等待恢复密钥。
     */
    fun loadDataKey(spaceId: String): ByteArray {
        val file = wrappedFile(spaceId)
        if (!file.isFile) {
            throw SyncException.Permanent("本机没有该空间的同步密钥，请用恢复密钥加入")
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

    /** 退出空间：删除包装密钥文件与 Keystore 包装密钥，不可恢复。 */
    fun forgetSpace(spaceId: String) {
        wrappedFile(spaceId).delete()
        runCatching { AndroidKeystoreWrapper(spaceId).deleteKey() }
    }

    private fun storeWrapped(spaceId: String, dataKey: ByteArray) {
        check(dir.mkdirs() || dir.isDirectory) { "无法创建同步密钥目录" }
        val wrapped = AndroidKeystoreWrapper(spaceId).wrap(dataKey, spaceId)
        val target = wrappedFile(spaceId)
        val tmp = File(dir, ".tmp-" + UUID.randomUUID())
        try {
            FileOutputStream(tmp).use { out ->
                out.write(wrapped)
                out.flush()
                out.fd.sync()
            }
            check(tmp.renameTo(target) || target.isFile) { "无法保存同步密钥" }
        } finally {
            tmp.delete()
        }
    }

    companion object {
        /** 生成随机空间 ID（与 [createSpace] 同格式，供测试与加入流程）。 */
        fun newSpaceId(random: SecureRandom = SecureRandom()): String {
            val bytes = ByteArray(16).also { random.nextBytes(it) }
            return "space-" + sha256Hex(bytes).take(32)
        }
    }
}
