package io.daytrace.app

import io.daytrace.app.sync.SyncAdapter
import io.daytrace.app.sync.SyncCrypto
import io.daytrace.app.sync.SyncEngine
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.SyncIndexCodec
import java.util.Base64

/**
 * 纯纯写作式同步钥匙：数据密钥随同步数据存放在用户自己的网盘里，
 * 登录同一网盘账号即可自动取得，不再有恢复密钥。
 * 因此网盘账号即钥匙——拿到网盘账号的人能读同步数据，界面如实说明，
 * 不宣称防网盘的端到端加密。对象仍加密存储，只是密钥同放网盘。
 */
internal object SyncCloudKey {
    const val KEY_OBJECT = "meta/key.sync"

    data class CloudKey(val spaceId: String, val dataKey: ByteArray, val epoch: Long)

    fun encode(spaceId: String, dataKey: ByteArray, epoch: Long): ByteArray =
        ("v1\n" + spaceId + "\n" + epoch + "\n" +
            Base64.getEncoder().encodeToString(dataKey) + "\n")
            .toByteArray(Charsets.UTF_8)

    fun decode(bytes: ByteArray): CloudKey {
        val lines = String(bytes, Charsets.UTF_8).trim().split("\n")
        if (lines.size != 4 || lines[0] != "v1") {
            throw SyncException.Integrity("网盘里的同步钥匙无法解析，已暂停同步")
        }
        val epoch = lines[2].toLongOrNull()?.takeIf { it > 0 }
            ?: throw SyncException.Integrity("网盘里的同步钥匙无法解析，已暂停同步")
        val key = try {
            Base64.getDecoder().decode(lines[3].trim())
        } catch (e: Exception) {
            throw SyncException.Integrity("网盘里的同步钥匙无法解析，已暂停同步", e)
        }
        if (key.size != SyncCrypto.DATA_KEY_BYTES || lines[1].isBlank()) {
            SyncCrypto.wipe(key)
            throw SyncException.Integrity("网盘里的同步钥匙无法解析，已暂停同步")
        }
        return CloudKey(lines[1].trim(), key, epoch)
    }

    fun read(adapter: SyncAdapter): CloudKey? =
        adapter.get(KEY_OBJECT)?.let { decode(it.bytes) }

    /** 上传钥匙（已存在则核对一致，绝不覆盖已有钥匙）。 */
    fun ensureUploaded(adapter: SyncAdapter, spaceId: String, dataKey: ByteArray, epoch: Long) {
        val existing = read(adapter)
        if (existing != null) {
            try {
                if (existing.spaceId != spaceId ||
                    !java.security.MessageDigest.isEqual(existing.dataKey, dataKey)
                ) {
                    throw SyncException.Permanent("网盘里已有另一份同步数据，拒绝覆盖")
                }
                return
            } finally {
                SyncCrypto.wipe(existing.dataKey)
            }
        }
        if (!adapter.putIfAbsent(KEY_OBJECT, encode(spaceId, dataKey, epoch))) {
            // 并发写入：读回核对。
            val raced = read(adapter)
                ?: throw SyncException.Transient("同步钥匙上传竞争，请重试")
            try {
                if (raced.spaceId != spaceId ||
                    !java.security.MessageDigest.isEqual(raced.dataKey, dataKey)
                ) throw SyncException.Permanent("网盘里已有另一份同步数据，拒绝覆盖")
            } finally {
                SyncCrypto.wipe(raced.dataKey)
            }
        }
    }

    /** 校验钥匙与远端空间元数据指纹一致（旧空间迁移/加入时）。 */
    fun verifyAgainstMeta(adapter: SyncAdapter, cloud: CloudKey) {
        val metaObject = adapter.get(SyncEngine.META_KEY) ?: return
        val meta = try {
            SyncIndexCodec.decodeMeta(String(metaObject.bytes, Charsets.UTF_8))
        } catch (e: Exception) {
            throw SyncException.Integrity("网盘里的同步数据无法解析，拒绝加入", e)
        }
        if (meta.spaceId != cloud.spaceId) {
            throw SyncException.Permanent("网盘里已有另一份同步数据，拒绝覆盖")
        }
        val expected = "aes256gcm-v1:" +
            SyncCrypto.spaceFingerprint(cloud.dataKey, meta.spaceId)
        if (meta.encryptionConfig != expected) {
            throw SyncException.Permanent("网盘里的同步钥匙与数据不匹配，已暂停同步")
        }
    }
}
