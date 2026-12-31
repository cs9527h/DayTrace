package io.daytrace.app.sync

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/**
 * 大附件分片认证加密（实验实现，默认关闭）。
 *
 * 容器格式：magic "DTC1" | chunkSize(4, 大端) | 帧序列。
 * 每帧：frameLength(4, 大端) | SyncCrypto 容器（version|nonce|ciphertext）。
 * 数据帧的 AAD 对象键为 `<objectKey>#<index>`，末尾必有终止帧，
 * 其明文为空、AAD 为 `<objectKey>#end/<dataFrameCount>`。
 *
 * 安全性质：
 * - 每片独立随机 nonce（见 [SyncCrypto.encrypt]），绝不复用；
 * - 片序、片数、对象键全部进入认证：调换、截断、拼接、跨对象
 *   搬运任一片都会认证失败，解密不返回部分明文（流式解密时
 *   已写出的前缀在失败后必须由调用方丢弃，见 [decryptStream]）；
 * - 单片明文上限 [MAX_CHUNK_BYTES]，内存占用与附件总大小无关。
 */
object SyncChunkedCrypto {

    const val DEFAULT_CHUNK_BYTES: Int = 1024 * 1024
    const val MAX_CHUNK_BYTES: Int = 4 * 1024 * 1024
    private const val MAX_FRAME_BYTES: Int = MAX_CHUNK_BYTES + 1024
    private val MAGIC = byteArrayOf('D'.code.toByte(), 'T'.code.toByte(), 'C'.code.toByte(), '1'.code.toByte())

    /** 分片加密整块字节（大附件优先用 [encryptStream]）。 */
    fun encrypt(
        dataKey: ByteArray,
        plaintext: ByteArray,
        objectKey: String,
        chunkBytes: Int = DEFAULT_CHUNK_BYTES
    ): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        encryptStream(dataKey, plaintext.inputStream(), out, objectKey, chunkBytes)
        return out.toByteArray()
    }

    /** 解密 [encrypt] 的容器；任一校验失败抛错，不返回部分明文。 */
    fun decrypt(dataKey: ByteArray, container: ByteArray, objectKey: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        decryptStream(dataKey, container.inputStream(), out, objectKey)
        return out.toByteArray()
    }

    /**
     * 流式分片加密。[input] 读到 EOF 为止；不关闭两个流，调用方负责。
     * @return 数据帧数（不含终止帧）。
     */
    fun encryptStream(
        dataKey: ByteArray,
        input: InputStream,
        output: OutputStream,
        objectKey: String,
        chunkBytes: Int = DEFAULT_CHUNK_BYTES
    ): Int {
        require(chunkBytes in 1..MAX_CHUNK_BYTES) { "chunkBytes 超出范围" }
        val out = DataOutputStream(output)
        out.write(MAGIC)
        out.writeInt(chunkBytes)
        val buffer = ByteArray(chunkBytes)
        var index = 0
        while (true) {
            var filled = 0
            while (filled < chunkBytes) {
                val read = input.read(buffer, filled, chunkBytes - filled)
                if (read < 0) break
                filled += read
            }
            if (filled == 0) break
            val frame = SyncCrypto.encrypt(
                dataKey, buffer.copyOf(filled), "$objectKey#$index"
            )
            out.writeInt(frame.size)
            out.write(frame)
            index++
            if (filled < chunkBytes) break
        }
        val end = SyncCrypto.encrypt(dataKey, ByteArray(0), "$objectKey#end/$index")
        out.writeInt(end.size)
        out.write(end)
        out.flush()
        return index
    }

    /**
     * 流式分片解密，校验片序与终止帧后逐片写出。
     * 注意：中途失败时 [output] 可能已含前缀明文，调用方必须丢弃
     * 该输出（如删除临时文件），不得把部分结果当完整附件使用。
     * @return 数据帧数（不含终止帧）。
     */
    fun decryptStream(
        dataKey: ByteArray,
        input: InputStream,
        output: OutputStream,
        objectKey: String
    ): Int {
        val data = DataInputStream(input)
        try {
            val magic = ByteArray(MAGIC.size)
            data.readFully(magic)
            if (!magic.contentEquals(MAGIC)) {
                throw SyncCrypto.SyncCryptoException("chunked container magic mismatch")
            }
            val chunkBytes = data.readInt()
            if (chunkBytes !in 1..MAX_CHUNK_BYTES) {
                throw SyncCrypto.SyncCryptoException("chunked container chunk size out of range")
            }
            var index = 0
            while (true) {
                val frameLength = data.readInt()
                if (frameLength !in 1..MAX_FRAME_BYTES) {
                    throw SyncCrypto.SyncCryptoException("chunked frame length out of range")
                }
                val frame = ByteArray(frameLength)
                data.readFully(frame)
                // 先按终止帧试解：成功且明文为空即结束；否则按数据帧解。
                // 两者 AAD 不同，不存在歧义；试解失败不泄露原因类别。
                val endPlain = try {
                    SyncCrypto.decrypt(dataKey, frame, "$objectKey#end/$index")
                } catch (_: SyncCrypto.SyncCryptoException) {
                    null
                }
                if (endPlain != null) {
                    if (endPlain.isNotEmpty()) {
                        throw SyncCrypto.SyncCryptoException("chunked end frame not empty")
                    }
                    if (data.read() != -1) {
                        throw SyncCrypto.SyncCryptoException("trailing bytes after chunked end frame")
                    }
                    output.flush()
                    return index
                }
                val plain = SyncCrypto.decrypt(dataKey, frame, "$objectKey#$index")
                if (plain.size > chunkBytes) {
                    throw SyncCrypto.SyncCryptoException("chunked frame exceeds chunk size")
                }
                output.write(plain)
                SyncCrypto.wipe(plain)
                index++
            }
        } catch (e: EOFException) {
            throw SyncCrypto.SyncCryptoException("chunked container truncated", e)
        }
    }
}
