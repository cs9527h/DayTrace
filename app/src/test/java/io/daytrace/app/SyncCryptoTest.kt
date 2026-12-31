package io.daytrace.app

import io.daytrace.app.sync.PassphraseKeyWrapper
import io.daytrace.app.sync.SyncCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 同步加密原语 JVM 单测：合成密钥与明文，覆盖往返、AAD 绑定、
 * 篡改/错误密钥拒绝、恢复密钥校验与口令包装。
 * 注意口令包装走 600,000 次 PBKDF2，本文件刻意只做少量派生。
 */
class SyncCryptoTest {

    private val changeKey = "changes/00000000-0000-0000-0000-000000000001.sync"
    private val blobKey = "blobs/" + "a".repeat(64)

    @Test
    fun encryptDecryptRoundTrip() {
        val dataKey = SyncCrypto.generateDataKey()
        assertEquals(SyncCrypto.DATA_KEY_BYTES, dataKey.size)
        for (plaintext in listOf(
            ByteArray(0),
            "x".toByteArray(),
            "合成日记正文 ☃️ 带 Unicode".toByteArray(Charsets.UTF_8),
            ByteArray(100_000) { (it % 251).toByte() }
        )) {
            val container = SyncCrypto.encrypt(dataKey, plaintext, changeKey)
            // 容器 = version(1) + nonce(12) + ciphertext + tag(16)。
            assertEquals(1 + SyncCrypto.NONCE_BYTES + plaintext.size + 16, container.size)
            assertArrayEquals(plaintext, SyncCrypto.decrypt(dataKey, container, changeKey))
        }
    }

    @Test
    fun samePlaintextEncryptsToDifferentContainers() {
        val dataKey = SyncCrypto.generateDataKey()
        val plaintext = "同一明文".toByteArray(Charsets.UTF_8)
        val first = SyncCrypto.encrypt(dataKey, plaintext, blobKey)
        val second = SyncCrypto.encrypt(dataKey, plaintext, blobKey)
        // 随机 nonce：密文不泄露明文相等性。
        assertFalse(first.contentEquals(second))
        assertArrayEquals(plaintext, SyncCrypto.decrypt(dataKey, first, blobKey))
        assertArrayEquals(plaintext, SyncCrypto.decrypt(dataKey, second, blobKey))
    }

    @Test
    fun aadMismatchIsRejected() {
        val dataKey = SyncCrypto.generateDataKey()
        val container = SyncCrypto.encrypt(dataKey, "正文".toByteArray(), changeKey)
        // 密文被搬到另一个对象键下，认证必须失败。
        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            SyncCrypto.decrypt(dataKey, container, blobKey)
        }
        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            SyncCrypto.decrypt(
                dataKey, container,
                "changes/00000000-0000-0000-0000-000000000002.sync"
            )
        }
    }

    @Test
    fun wrongKeyTamperingAndTruncationAreRejected() {
        val dataKey = SyncCrypto.generateDataKey()
        val container = SyncCrypto.encrypt(dataKey, "正文".toByteArray(), changeKey)

        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            SyncCrypto.decrypt(SyncCrypto.generateDataKey(), container, changeKey)
        }
        // 翻转密文区一字节。
        val tampered = container.copyOf().also {
            it[it.size - 1] = (it[it.size - 1].toInt() xor 0x01).toByte()
        }
        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            SyncCrypto.decrypt(dataKey, tampered, changeKey)
        }
        // 未知格式版本。
        val unknownVersion = container.copyOf().also { it[0] = 99 }
        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            SyncCrypto.decrypt(dataKey, unknownVersion, changeKey)
        }
        // 截断容器。
        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            SyncCrypto.decrypt(dataKey, container.copyOf(10), changeKey)
        }
        // 密钥长度非法。
        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            SyncCrypto.encrypt(ByteArray(16), "正文".toByteArray(), changeKey)
        }
    }

    @Test
    fun recoveryKeyRoundTripAndFormattingTolerance() {
        val dataKey = SyncCrypto.generateDataKey()
        val encoded = SyncCrypto.encodeRecoveryKey(dataKey)
        assertArrayEquals(dataKey, SyncCrypto.decodeRecoveryKey(encoded))
        // 容忍小写、空格与无连字符抄写。
        assertArrayEquals(
            dataKey,
            SyncCrypto.decodeRecoveryKey(encoded.lowercase().replace("-", " "))
        )
        assertArrayEquals(
            dataKey,
            SyncCrypto.decodeRecoveryKey(encoded.replace("-", ""))
        )
    }

    @Test
    fun wrongRecoveryKeyIsRejected() {
        val dataKey = SyncCrypto.generateDataKey()
        val encoded = SyncCrypto.encodeRecoveryKey(dataKey)
        val compact = encoded.replace("-", "")

        // 中段抄错一位：校验和不符，明确拒绝而非派生错误密钥。
        val flipped = compact.toCharArray().also { chars ->
            val index = chars.size / 2
            chars[index] = if (chars[index] == 'A') 'B' else 'A'
        }.concatToString()
        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            SyncCrypto.decodeRecoveryKey(flipped)
        }
        // 非法字符与截断。
        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            SyncCrypto.decodeRecoveryKey(compact.dropLast(4) + "!!!!")
        }
        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            SyncCrypto.decodeRecoveryKey(compact.dropLast(8))
        }
        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            SyncCrypto.decodeRecoveryKey("")
        }
    }

    @Test
    fun passphraseWrapRoundTripAndWrongPassphraseRejected() {
        val dataKey = SyncCrypto.generateDataKey()
        val passphrase = "合成测试口令-passphrase".toCharArray()
        val context = "sync-space-synthetic"
        val wrapped = SyncCrypto.wrapDataKeyWithPassphrase(dataKey, passphrase, context)

        assertArrayEquals(
            dataKey,
            SyncCrypto.unwrapDataKeyWithPassphrase(wrapped, passphrase, context)
        )
        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            SyncCrypto.unwrapDataKeyWithPassphrase(
                wrapped, "错误口令".toCharArray(), context
            )
        }
        // context 绑定：包装副本搬到另一个同步空间冒充必须失败。
        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            SyncCrypto.unwrapDataKeyWithPassphrase(wrapped, passphrase, "other-space")
        }
        // 篡改包装容器。
        val tampered = wrapped.copyOf().also {
            it[it.size - 1] = (it[it.size - 1].toInt() xor 0x01).toByte()
        }
        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            SyncCrypto.unwrapDataKeyWithPassphrase(tampered, passphrase, context)
        }
        // 空口令拒绝。
        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            SyncCrypto.wrapDataKeyWithPassphrase(dataKey, CharArray(0), context)
        }
        SyncCrypto.wipe(passphrase)
    }

    @Test
    fun passphraseKeyWrapperRoundTripAndClose() {
        val dataKey = SyncCrypto.generateDataKey()
        val wrapper = PassphraseKeyWrapper("合成口令".toCharArray())
        val wrapped = wrapper.wrap(dataKey, "sync-space-synthetic")
        assertArrayEquals(dataKey, wrapper.unwrap(wrapped, "sync-space-synthetic"))
        wrapper.close()
        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            wrapper.unwrap(wrapped, "sync-space-synthetic")
        }
    }

    @Test
    fun ciphertextHashIsStableHexAndContainerSpecific() {
        val dataKey = SyncCrypto.generateDataKey()
        val plaintext = "同一明文".toByteArray(Charsets.UTF_8)
        val first = SyncCrypto.encrypt(dataKey, plaintext, blobKey)
        val second = SyncCrypto.encrypt(dataKey, plaintext, blobKey)
        val hash = SyncCrypto.ciphertextHashHex(first)
        assertEquals(64, hash.length)
        assertTrue(hash.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(hash, SyncCrypto.ciphertextHashHex(first.copyOf()))
        // 随机 nonce 使同明文密文哈希不同，不泄露相等性。
        assertFalse(hash == SyncCrypto.ciphertextHashHex(second))
    }

    @Test
    fun wipeZeroesKeyMaterial() {
        val bytes = byteArrayOf(1, 2, 3)
        SyncCrypto.wipe(bytes)
        assertArrayEquals(ByteArray(3), bytes)
        val chars = charArrayOf('a', 'b')
        SyncCrypto.wipe(chars)
        assertTrue(chars.all { it == '\u0000' })
        // null 安全。
        SyncCrypto.wipe(null as ByteArray?)
        SyncCrypto.wipe(null as CharArray?)
    }
}
