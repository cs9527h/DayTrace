package io.daytrace.app.sync

import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Arrays
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 同步端到端加密原语（实验实现，sync/v1 分支，默认关闭、隐藏入口）。
 *
 * 本文件只依赖纯 Kotlin 与 `java.*` / `javax.crypto.*`，不依赖 `android.*`，
 * 因此可在 JVM 单元测试中直接运行。Android Keystore 的包装实现不在本文件内，
 * 只通过 [KeyWrapper] 接口预留（见该接口注释），由平台层另行实现。
 *
 * 密钥材料纪律（调用方与本文件共同遵守）：
 * - 数据密钥、口令、恢复密钥、派生密钥、明文一律不得写入日志、异常消息、
 *   诊断报告或备份。异常消息只描述失败类别，不携带任何密钥或内容字节。
 * - 调用方用完密钥字节后应调用 [wipe] 清零；本文件内部的临时副本同样清零。
 *   注意 JVM 无法保证清零覆盖所有副本（GC、JIT、Provider 内部副本），
 *   清零是纵深防御，不是绝对保证。
 * - 本模块尚未经过独立安全审查；审查通过前不得对外宣称「端到端加密」，
 *   也不得用真实日记数据启用真实同步（见 docs/SYNC_ARCHITECTURE.md）。
 */
object SyncCrypto {

    /** 密文容器格式版本。未知版本一律拒绝解密，绝不猜测解析。 */
    const val FORMAT_VERSION: Int = 1

    /** AES-256 数据密钥长度（字节）。 */
    const val DATA_KEY_BYTES: Int = 32

    /** GCM nonce 长度（字节）。96 位是 GCM 的标准推荐长度。 */
    const val NONCE_BYTES: Int = 12

    /** GCM 认证标签长度（位）。不截断，使用完整的 128 位标签。 */
    const val GCM_TAG_BITS: Int = 128

    /** 口令派生盐长度（字节），每次包装随机生成。 */
    const val SALT_BYTES: Int = 16

    /**
     * PBKDF2WithHmacSHA256 迭代次数。取 OWASP 对 PBKDF2-HMAC-SHA256 的
     * 推荐量级（600,000）；实际迭代数写入包装容器，未来可只升不降。
     * 解包时拒绝低于 [MIN_PBKDF2_ITERATIONS] 的容器，防止被篡改的容器
     * 把派生成本降到可暴力破解的水平；同时设上限防止恶意容器造成
     * 解锁时长时间 CPU 占用（拒绝服务）。
     */
    const val PBKDF2_ITERATIONS: Int = 600_000
    const val MIN_PBKDF2_ITERATIONS: Int = 100_000
    const val MAX_PBKDF2_ITERATIONS: Int = 2_000_000

    /**
     * 单个密文对象的明文上限。GCM 在内存中整块处理，引擎层应把大附件
     * 分片后逐片加密；此上限只是防止异常输入导致内存耗尽的兜底。
     */
    const val MAX_PLAINTEXT_BYTES: Int = 64 * 1024 * 1024

    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val KDF_ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val AAD_PREFIX = "daytrace/sync/v1"
    private const val WRAP_AAD_PREFIX = "daytrace/sync/wrap/passphrase/v1"
    private const val RECOVERY_CHECKSUM_DOMAIN = "daytrace/recovery/v1"
    private const val RECOVERY_CHECKSUM_BYTES = 4
    private const val MAX_OBJECT_KEY_CHARS = 512

    private val secureRandom = SecureRandom()

    /** 加密层失败。消息不含密钥、口令、明文或密文内容。 */
    class SyncCryptoException(message: String, cause: Throwable? = null) :
        Exception(message, cause)

    // ------------------------------------------------------------------
    // 数据密钥
    // ------------------------------------------------------------------

    /** 生成一把新的 256 位随机数据密钥。调用方负责保管与用后 [wipe]。 */
    fun generateDataKey(): ByteArray {
        val key = ByteArray(DATA_KEY_BYTES)
        secureRandom.nextBytes(key)
        return key
    }

    // ------------------------------------------------------------------
    // AES-256-GCM 认证加密
    //
    // 容器格式：version(1) | nonce(12) | ciphertext+tag
    // - nonce 每次加密由 SecureRandom 随机生成，绝不复用、绝不由计数器
    //   或内容哈希推导。随机 96 位 nonce 在同一密钥下加密约 2^32 次后
    //   碰撞概率不可忽略，因此同一数据密钥的加密次数必须远低于该量级，
    //   密钥轮换策略须把加密计数纳入考量（见架构文档风险清单）。
    // - AAD 绑定对象键：密文被搬到另一个对象键下（例如渠道方把 A 记录
    //   的密文替换到 B 记录位置）时认证必然失败。对象键本身不加密，
    //   因此对象键不得包含正文、标签、日期等可推断内容。
    // ------------------------------------------------------------------

    /**
     * 用 [dataKey] 加密 [plaintext]，[objectKey] 作为 AAD 绑定。
     * 返回 `version | nonce | ciphertext` 容器字节。输入数组不被修改。
     */
    fun encrypt(dataKey: ByteArray, plaintext: ByteArray, objectKey: String): ByteArray {
        requireDataKey(dataKey)
        requireObjectKey(objectKey)
        if (plaintext.size > MAX_PLAINTEXT_BYTES) {
            throw SyncCryptoException("plaintext exceeds per-object limit; chunk before encrypting")
        }
        val nonce = ByteArray(NONCE_BYTES)
        secureRandom.nextBytes(nonce)
        val ciphertext = gcm(Cipher.ENCRYPT_MODE, dataKey, nonce, aad(objectKey), plaintext)
        val out = ByteArray(1 + NONCE_BYTES + ciphertext.size)
        out[0] = FORMAT_VERSION.toByte()
        nonce.copyInto(out, destinationOffset = 1)
        ciphertext.copyInto(out, destinationOffset = 1 + NONCE_BYTES)
        return out
    }

    /**
     * 解密 [encrypt] 产生的容器。[objectKey] 必须与加密时一致，否则认证失败。
     * 版本未知、容器截断、标签校验失败一律抛 [SyncCryptoException]，
     * 不返回任何部分明文。
     */
    fun decrypt(dataKey: ByteArray, container: ByteArray, objectKey: String): ByteArray {
        requireDataKey(dataKey)
        requireObjectKey(objectKey)
        // 最小容器：version + nonce + 128 位标签（明文可为空）。
        if (container.size < 1 + NONCE_BYTES + GCM_TAG_BITS / 8) {
            throw SyncCryptoException("ciphertext container too short")
        }
        if (container[0] != FORMAT_VERSION.toByte()) {
            throw SyncCryptoException("unsupported ciphertext format version")
        }
        val nonce = container.copyOfRange(1, 1 + NONCE_BYTES)
        val ciphertext = container.copyOfRange(1 + NONCE_BYTES, container.size)
        return gcm(Cipher.DECRYPT_MODE, dataKey, nonce, aad(objectKey), ciphertext)
    }

    private fun gcm(
        mode: Int,
        key: ByteArray,
        nonce: ByteArray,
        aad: ByteArray,
        input: ByteArray,
    ): ByteArray {
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
            cipher.updateAAD(aad)
            cipher.doFinal(input)
        } catch (e: AEADBadTagException) {
            // 密钥错误、AAD 不匹配或密文被篡改，三者不可区分，也不向外区分，
            // 避免给攻击者提供预言机信息。
            throw SyncCryptoException("authenticated decryption failed", e)
        } catch (e: GeneralSecurityException) {
            throw SyncCryptoException("cryptographic operation failed", e)
        }
    }

    private fun aad(objectKey: String): ByteArray =
        "$AAD_PREFIX\u0000$objectKey".toByteArray(StandardCharsets.UTF_8)

    // ------------------------------------------------------------------
    // 哈希边界与密钥化对象标识（blob 寻址）
    //
    // 加密模式下远端 blob 键禁止用明文 SHA-256 寻址：
    // - 明文哈希是内容确认预言机：渠道方或任何拿到哈希的人可以离线
    //   验证「某张已知图片/某段已知文字是否在你的日记里」。
    // - 明文哈希还会跨同步空间、跨用户去重，泄露「两人存了同一内容」。
    // 改用密钥化标识：objectId = HMAC(派生子密钥, spaceId | 明文哈希)。
    // 无数据密钥者无法由已知明文算出 objectId，也无法反推明文哈希；
    // 持有同一空间数据密钥的设备算出同一 objectId，保留跨设备去重与
    // 重试幂等。代价：同一空间内同一附件的相等性对渠道可见（同一键），
    // 这是为去重接受的、限定在空间内的泄露面，隐私说明须如实披露。
    //
    // AAD 循环依赖的解法：objectId 在加密之前即可由明文哈希与密钥
    // 确定，对象键 blobs/<objectId> 直接作 AAD；密文哈希只用于索引
    // 中的完整性校验，永不参与键名推导，因此不存在「键依赖密文、
    // 密文 AAD 又依赖键」的循环。明文哈希只允许出现在加密容器内部
    // （如加密后的变更元数据）与本地存储，永不出现在对象键、未加密
    // 索引或任何未加密的远端字段中。
    // ------------------------------------------------------------------

    private const val BLOB_ID_KEY_DOMAIN = "daytrace/sync/blob-id-key/v1"
    private const val BLOB_ID_DOMAIN = "daytrace/sync/blob-id/v1"
    private const val SPACE_FINGERPRINT_DOMAIN = "daytrace/sync/space-fingerprint/v1"

    /**
     * 加密附件的远端对象标识（64 位小写十六进制）：以数据密钥派生的
     * 子密钥对「域分隔串 | spaceId | 明文哈希字节」做 HMAC-SHA256。
     * 同一空间同一明文恒得同一标识（去重/重试幂等），不同空间或不同
     * 密钥不可关联。明文哈希本身不出现在结果中。
     */
    fun blobObjectId(dataKey: ByteArray, spaceId: String, plaintextHashHex: String): String {
        requireDataKey(dataKey)
        requireObjectKey(spaceId)
        if (!isSha256Hex(plaintextHashHex)) {
            throw SyncCryptoException("plaintext hash must be sha256 hex")
        }
        val subKey = hmac(dataKey, BLOB_ID_KEY_DOMAIN.toByteArray(StandardCharsets.UTF_8))
        try {
            val message = BLOB_ID_DOMAIN.toByteArray(StandardCharsets.UTF_8) +
                byteArrayOf(0) + spaceId.toByteArray(StandardCharsets.UTF_8) +
                byteArrayOf(0) + hexToBytes(plaintextHashHex)
            return bytesToHex(hmac(subKey, message))
        } finally {
            wipe(subKey)
        }
    }

    /**
     * 同步空间加密配置指纹（32 位十六进制，HMAC 截断 16 字节）：
     * 写入未加密的空间元数据，供加入设备在任何写入前核对「本机数据
     * 密钥与该空间是否匹配」。指纹是密钥化摘要，无密钥者无法由它
     * 验证候选密钥之外的任何内容，也不泄露明文信息。
     */
    fun spaceFingerprint(dataKey: ByteArray, spaceId: String): String {
        requireDataKey(dataKey)
        requireObjectKey(spaceId)
        val message = SPACE_FINGERPRINT_DOMAIN.toByteArray(StandardCharsets.UTF_8) +
            byteArrayOf(0) + spaceId.toByteArray(StandardCharsets.UTF_8)
        return bytesToHex(hmac(dataKey, message).copyOf(16))
    }

    private fun hmac(key: ByteArray, message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message)
    }

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i ->
            ((Character.digit(hex[i * 2], 16) shl 4) or
                Character.digit(hex[i * 2 + 1], 16)).toByte()
        }

    private fun bytesToHex(bytes: ByteArray): String {
        val hex = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            hex.append(HEX_DIGITS[value ushr 4])
            hex.append(HEX_DIGITS[value and 0x0F])
        }
        return hex.toString()
    }

    /** 密文容器的 SHA-256 十六进制摘要，只作完整性校验，不作对象键。 */
    fun ciphertextHashHex(container: ByteArray): String =
        bytesToHex(MessageDigest.getInstance("SHA-256").digest(container))

    private const val HEX_DIGITS = "0123456789abcdef"

    // ------------------------------------------------------------------
    // 恢复密钥编码
    //
    // 恢复密钥就是数据密钥本身的人类可抄写编码，等同于密钥材料：
    // 只在创建/轮换时展示一次、要求离线保管、永不入日志与备份。
    // 编码：version(1) | dataKey(32) | checksum(4)，其中 checksum 为
    // SHA-256(域分隔串 | version | dataKey) 的前 4 字节；整体做
    // RFC 4648 Base32（大写字母表、无填充），每 4 字符一组以连字符
    // 分隔。解码时校验长度、字符集、填充位、版本与校验和，
    // 任一不符即拒绝，不做「尽量纠错」——抄错一位必须明确报错，
    // 而不是派生出一把错误密钥后在解密时才含糊失败。
    // ------------------------------------------------------------------

    /** 把数据密钥编码为分组 Base32 恢复密钥文本（含校验和）。 */
    fun encodeRecoveryKey(dataKey: ByteArray): String {
        requireDataKey(dataKey)
        val payload = ByteArray(1 + DATA_KEY_BYTES + RECOVERY_CHECKSUM_BYTES)
        payload[0] = FORMAT_VERSION.toByte()
        dataKey.copyInto(payload, destinationOffset = 1)
        val checksum = recoveryChecksum(payload, 1 + DATA_KEY_BYTES)
        checksum.copyInto(payload, destinationOffset = 1 + DATA_KEY_BYTES)
        val encoded = base32Encode(payload)
        wipe(payload)
        wipe(checksum)
        return encoded.chunked(4).joinToString("-")
    }

    /**
     * 解码恢复密钥文本，返回数据密钥字节。容忍大小写、连字符与空白差异；
     * 校验和或格式不符时抛 [SyncCryptoException]，不返回任何密钥字节。
     */
    fun decodeRecoveryKey(text: String): ByteArray {
        val cleaned = StringBuilder(text.length)
        for (ch in text) {
            when {
                ch == '-' || ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' -> Unit
                ch in 'a'..'z' -> cleaned.append(ch.uppercaseChar())
                else -> cleaned.append(ch)
            }
        }
        val payload = base32Decode(cleaned.toString())
            ?: throw SyncCryptoException("recovery key has invalid characters or length")
        try {
            if (payload.size != 1 + DATA_KEY_BYTES + RECOVERY_CHECKSUM_BYTES) {
                throw SyncCryptoException("recovery key has invalid length")
            }
            if (payload[0] != FORMAT_VERSION.toByte()) {
                throw SyncCryptoException("unsupported recovery key version")
            }
            val expected = recoveryChecksum(payload, 1 + DATA_KEY_BYTES)
            val actual = payload.copyOfRange(
                1 + DATA_KEY_BYTES,
                1 + DATA_KEY_BYTES + RECOVERY_CHECKSUM_BYTES,
            )
            val matches = MessageDigest.isEqual(expected, actual)
            wipe(expected)
            wipe(actual)
            if (!matches) {
                throw SyncCryptoException("recovery key checksum mismatch")
            }
            return payload.copyOfRange(1, 1 + DATA_KEY_BYTES)
        } finally {
            wipe(payload)
        }
    }

    private fun recoveryChecksum(payload: ByteArray, length: Int): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(RECOVERY_CHECKSUM_DOMAIN.toByteArray(StandardCharsets.UTF_8))
        digest.update(0)
        digest.update(payload, 0, length)
        return digest.digest().copyOf(RECOVERY_CHECKSUM_BYTES)
    }

    private const val BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    private fun base32Encode(data: ByteArray): String {
        val out = StringBuilder((data.size * 8 + 4) / 5)
        var buffer = 0
        var bits = 0
        for (byte in data) {
            buffer = (buffer shl 8) or (byte.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                out.append(BASE32_ALPHABET[(buffer ushr bits) and 0x1F])
            }
        }
        if (bits > 0) {
            out.append(BASE32_ALPHABET[(buffer shl (5 - bits)) and 0x1F])
        }
        return out.toString()
    }

    /** 解码失败（非法字符、长度或非零填充位）返回 null，不抛细节。 */
    private fun base32Decode(text: String): ByteArray? {
        // 合法 Base32 无填充长度模 8 只能是 0、2、4、5、7。
        when (text.length % 8) {
            1, 3, 6 -> return null
        }
        val out = ByteArray(text.length * 5 / 8)
        var buffer = 0
        var bits = 0
        var index = 0
        for (ch in text) {
            val value = BASE32_ALPHABET.indexOf(ch)
            if (value < 0) return null
            buffer = (buffer shl 5) or value
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out[index++] = ((buffer ushr bits) and 0xFF).toByte()
            }
        }
        // 尾部填充位必须为零，否则同一字节串存在多种编码，拒绝歧义输入。
        if (bits > 0 && (buffer and ((1 shl bits) - 1)) != 0) return null
        return out
    }

    // ------------------------------------------------------------------
    // 口令派生包装数据密钥
    //
    // 包装容器：version(1) | iterations(4, 大端) | saltLen(1) | salt |
    //           nonce(12) | ciphertext+tag
    // 派生密钥 = PBKDF2WithHmacSHA256(口令, 随机盐, 迭代数, 256 位)，
    // 再用 AES-256-GCM 加密数据密钥，AAD 绑定 context（建议传
    // sync-space-id），防止包装副本被搬到另一个同步空间冒充。
    // 口令以 CharArray 传入以便调用方用后清零；调用方应在传入前对
    // 口令做 Unicode NFC 规范化，避免同一口令在不同输入法下字节不同。
    // 注意：PBKDF2 的口令字符编码由 Provider 决定，跨平台实现
    // （如未来桌面端）必须用固定测试向量核对编码一致性后再互通。
    // ------------------------------------------------------------------

    /**
     * 用口令派生密钥包装 [dataKey]。[context] 绑定同步空间等上下文，
     * 解包时必须传同一值。口令强度策略由界面层负责，本层只拒绝空口令。
     */
    fun wrapDataKeyWithPassphrase(
        dataKey: ByteArray,
        passphrase: CharArray,
        context: String,
    ): ByteArray {
        requireDataKey(dataKey)
        requirePassphrase(passphrase)
        requireObjectKey(context)
        val salt = ByteArray(SALT_BYTES)
        secureRandom.nextBytes(salt)
        val derived = deriveKey(passphrase, salt, PBKDF2_ITERATIONS)
        try {
            val nonce = ByteArray(NONCE_BYTES)
            secureRandom.nextBytes(nonce)
            val ciphertext = gcm(
                Cipher.ENCRYPT_MODE,
                derived,
                nonce,
                wrapAad(context),
                dataKey,
            )
            val out = ByteArray(1 + 4 + 1 + SALT_BYTES + NONCE_BYTES + ciphertext.size)
            var offset = 0
            out[offset++] = FORMAT_VERSION.toByte()
            out[offset++] = (PBKDF2_ITERATIONS ushr 24).toByte()
            out[offset++] = (PBKDF2_ITERATIONS ushr 16).toByte()
            out[offset++] = (PBKDF2_ITERATIONS ushr 8).toByte()
            out[offset++] = PBKDF2_ITERATIONS.toByte()
            out[offset++] = SALT_BYTES.toByte()
            salt.copyInto(out, destinationOffset = offset)
            offset += SALT_BYTES
            nonce.copyInto(out, destinationOffset = offset)
            offset += NONCE_BYTES
            ciphertext.copyInto(out, destinationOffset = offset)
            return out
        } finally {
            wipe(derived)
        }
    }

    /**
     * 解开 [wrapDataKeyWithPassphrase] 的容器，返回数据密钥。
     * 口令错误、context 不匹配、容器被篡改或迭代数越界一律抛
     * [SyncCryptoException]，不区分具体原因。
     */
    fun unwrapDataKeyWithPassphrase(
        wrapped: ByteArray,
        passphrase: CharArray,
        context: String,
    ): ByteArray {
        requirePassphrase(passphrase)
        requireObjectKey(context)
        val headerBytes = 1 + 4 + 1
        if (wrapped.size < headerBytes + SALT_BYTES + NONCE_BYTES + GCM_TAG_BITS / 8) {
            throw SyncCryptoException("wrapped key container too short")
        }
        if (wrapped[0] != FORMAT_VERSION.toByte()) {
            throw SyncCryptoException("unsupported wrapped key format version")
        }
        val iterations = ((wrapped[1].toInt() and 0xFF) shl 24) or
            ((wrapped[2].toInt() and 0xFF) shl 16) or
            ((wrapped[3].toInt() and 0xFF) shl 8) or
            (wrapped[4].toInt() and 0xFF)
        if (iterations < MIN_PBKDF2_ITERATIONS || iterations > MAX_PBKDF2_ITERATIONS) {
            throw SyncCryptoException("wrapped key iteration count out of accepted range")
        }
        val saltLength = wrapped[5].toInt() and 0xFF
        if (saltLength < SALT_BYTES || saltLength > 64) {
            throw SyncCryptoException("wrapped key salt length out of accepted range")
        }
        if (wrapped.size != headerBytes + saltLength + NONCE_BYTES +
            DATA_KEY_BYTES + GCM_TAG_BITS / 8
        ) {
            throw SyncCryptoException("wrapped key container has unexpected length")
        }
        var offset = headerBytes
        val salt = wrapped.copyOfRange(offset, offset + saltLength)
        offset += saltLength
        val nonce = wrapped.copyOfRange(offset, offset + NONCE_BYTES)
        offset += NONCE_BYTES
        val ciphertext = wrapped.copyOfRange(offset, wrapped.size)
        val derived = deriveKey(passphrase, salt, iterations)
        try {
            val dataKey = gcm(Cipher.DECRYPT_MODE, derived, nonce, wrapAad(context), ciphertext)
            if (dataKey.size != DATA_KEY_BYTES) {
                wipe(dataKey)
                throw SyncCryptoException("unwrapped key has unexpected length")
            }
            return dataKey
        } finally {
            wipe(derived)
        }
    }

    private fun deriveKey(passphrase: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(passphrase, salt, iterations, DATA_KEY_BYTES * 8)
        try {
            val factory = SecretKeyFactory.getInstance(KDF_ALGORITHM)
            return factory.generateSecret(spec).encoded
                ?: throw SyncCryptoException("key derivation failed")
        } catch (e: GeneralSecurityException) {
            throw SyncCryptoException("key derivation failed", e)
        } finally {
            spec.clearPassword()
        }
    }

    private fun wrapAad(context: String): ByteArray =
        "$WRAP_AAD_PREFIX\u0000$context".toByteArray(StandardCharsets.UTF_8)

    // ------------------------------------------------------------------
    // 校验与清零
    // ------------------------------------------------------------------

    private fun requireDataKey(dataKey: ByteArray) {
        if (dataKey.size != DATA_KEY_BYTES) {
            throw SyncCryptoException("data key must be $DATA_KEY_BYTES bytes")
        }
    }

    private fun requireObjectKey(objectKey: String) {
        if (objectKey.isEmpty() || objectKey.length > MAX_OBJECT_KEY_CHARS) {
            throw SyncCryptoException("object key length out of accepted range")
        }
        // 对象键进入 AAD 与远端键名，禁止控制字符，避免日志注入与键名混淆。
        if (objectKey.any { it.code < 0x20 || it.code == 0x7F }) {
            throw SyncCryptoException("object key contains control characters")
        }
    }

    private fun requirePassphrase(passphrase: CharArray) {
        if (passphrase.isEmpty()) {
            throw SyncCryptoException("passphrase must not be empty")
        }
    }

    /** 清零密钥材料。null 安全。 */
    fun wipe(bytes: ByteArray?) {
        if (bytes != null) Arrays.fill(bytes, 0)
    }

    /** 清零口令字符数组。null 安全。 */
    fun wipe(chars: CharArray?) {
        if (chars != null) Arrays.fill(chars, '\u0000')
    }
}

/**
 * 数据密钥包装抽象：把数据密钥包装成可落盘/可上传的密文副本，再解开。
 *
 * 实现约定：
 * - [wrap] 的输出必须是自描述容器（版本、算法参数、nonce/盐齐全），
 *   [unwrap] 校验失败一律抛 [SyncCrypto.SyncCryptoException]，
 *   不返回部分结果、不在异常中携带密钥材料。
 * - [context] 绑定同步空间标识等上下文并进入认证数据，防止包装副本
 *   被跨空间搬运冒充；解包必须传同一 context。
 * - 实现不得记录数据密钥、口令或解包结果到日志。
 *
 * 平台实现（不在本文件，保持 JVM 纯净）：
 * - Android Keystore 实现（待实现，平台层文件）：在 `AndroidKeyStore`
 *   中生成不可导出的 AES-256-GCM 包装密钥（别名按同步空间区分），
 *   数据密钥只以包装密文落盘；可用 StrongBox 时优先 StrongBox；
 *   是否要求用户认证（生物识别/锁屏）后才能解包由产品策略决定，
 *   注意开启「生物识别变更使密钥失效」会导致新增指纹后无法解包，
 *   必须与恢复密钥流程配套设计，不能单独开启。
 * - 口令实现见 [PassphraseKeyWrapper]。
 */
interface KeyWrapper {
    fun wrap(dataKey: ByteArray, context: String): ByteArray
    fun unwrap(wrapped: ByteArray, context: String): ByteArray
}

/**
 * 口令包装实现：PBKDF2WithHmacSHA256 高迭代派生 + AES-256-GCM，
 * 细节见 [SyncCrypto.wrapDataKeyWithPassphrase]。
 *
 * 构造时复制口令；用完必须 [close] 清零内部副本。关闭后调用
 * [wrap]/[unwrap] 抛 [SyncCrypto.SyncCryptoException]。
 * 调用方仍须清零自己传入的原始 CharArray。
 */
class PassphraseKeyWrapper(passphrase: CharArray) : KeyWrapper, AutoCloseable {

    private var passphraseCopy: CharArray? = passphrase.copyOf()

    override fun wrap(dataKey: ByteArray, context: String): ByteArray {
        val current = passphraseCopy
            ?: throw SyncCrypto.SyncCryptoException("passphrase wrapper already closed")
        return SyncCrypto.wrapDataKeyWithPassphrase(dataKey, current, context)
    }

    override fun unwrap(wrapped: ByteArray, context: String): ByteArray {
        val current = passphraseCopy
            ?: throw SyncCrypto.SyncCryptoException("passphrase wrapper already closed")
        return SyncCrypto.unwrapDataKeyWithPassphrase(wrapped, current, context)
    }

    override fun close() {
        SyncCrypto.wipe(passphraseCopy)
        passphraseCopy = null
    }
}
