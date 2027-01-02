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
        // Confirm the destination before publishing a local key, even for
        // migration. A stale account or folder must never receive another key.
        require(dataKey.size == SyncCrypto.DATA_KEY_BYTES && epoch > 0)
        verifyAgainstMeta(adapter, CloudKey(spaceId, dataKey, epoch))
        val existing = read(adapter)
        if (existing == null) {
            adapter.putIfAbsent(KEY_OBJECT, encode(spaceId, dataKey, epoch))
        }
        // Even a successful create receipt is insufficient. Check the exact
        // bytes that another phone would read, including a concurrent winner.
        val stored = existing ?: read(adapter)
            ?: throw SyncException.Transient("网盘未能保存同步密钥，请稍后重试")
        try {
            if (stored.spaceId != spaceId || stored.epoch != epoch ||
                !java.security.MessageDigest.isEqual(stored.dataKey, dataKey)
            ) throw SyncException.Permanent("网盘中的同步数据不一致，已暂停写入")
        } finally {
            SyncCrypto.wipe(stored.dataKey)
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
