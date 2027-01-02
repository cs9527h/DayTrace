package io.daytrace.app

import io.daytrace.app.sync.SyncChunkedCrypto
import io.daytrace.app.sync.SyncCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.SecureRandom

class SyncChunkedCryptoTest {
    private val key = SyncCrypto.generateDataKey()

    @Test
    fun roundTripEmptySmallAndMultiChunk() {
        for (size in listOf(0, 1, 100, 1024, 1025, 5000)) {
            val plain = ByteArray(size).also { SecureRandom().nextBytes(it) }
            val container = SyncChunkedCrypto.encrypt(key, plain, "blobs/abc", chunkBytes = 1024)
            assertArrayEquals(plain, SyncChunkedCrypto.decrypt(key, container, "blobs/abc"))
        }
    }

    @Test
    fun streamRoundTripLarge() {
        val plain = ByteArray(3 * 1024 * 1024 + 17).also { SecureRandom().nextBytes(it) }
        val out = ByteArrayOutputStream()
        val frames = SyncChunkedCrypto.encryptStream(
            key, plain.inputStream(), out, "blobs/big", chunkBytes = 256 * 1024
        )
        assertEquals(13, frames)
        val back = ByteArrayOutputStream()
        assertEquals(
            frames,
            SyncChunkedCrypto.decryptStream(key, out.toByteArray().inputStream(), back, "blobs/big")
        )
        assertArrayEquals(plain, back.toByteArray())
    }

    @Test
    fun wrongKeyWrongObjectTamperAndTruncationFail() {
        val plain = ByteArray(3000) { it.toByte() }
        val container = SyncChunkedCrypto.encrypt(key, plain, "blobs/abc", chunkBytes = 1024)
        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            SyncChunkedCrypto.decrypt(SyncCrypto.generateDataKey(), container, "blobs/abc")
        }
        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            SyncChunkedCrypto.decrypt(key, container, "blobs/other")
        }
        val tampered = container.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() }
        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            SyncChunkedCrypto.decrypt(key, tampered, "blobs/abc")
        }
        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            SyncChunkedCrypto.decrypt(key, container.copyOf(container.size - 10), "blobs/abc")
        }
        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            SyncChunkedCrypto.decrypt(key, container + byteArrayOf(1), "blobs/abc")
        }
    }

    @Test
    fun reEncryptionNeverReusesContainer() {
        val plain = ByteArray(2048) { 7 }
        val first = SyncChunkedCrypto.encrypt(key, plain, "blobs/abc", chunkBytes = 1024)
        val second = SyncChunkedCrypto.encrypt(key, plain, "blobs/abc", chunkBytes = 1024)
        assertEquals(false, first.contentEquals(second))
    }
}
