package io.daytrace.app

import android.content.Context
import io.daytrace.app.sync.SyncAdapter
import io.daytrace.app.sync.SyncCrypto
import io.daytrace.app.sync.SyncEngine
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.SyncIndexCodec
import io.daytrace.app.sync.SyncProgress
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * 明文同步接线（0.2.5）：登录网盘即同步，不再创建/读取/上传数据
 * 密钥。旧版加密空间只在迁移时用本机或网盘里已有的旧钥匙读一次，
 * 转成明文后后续同步不再碰钥匙。读不了就如实提示先在旧手机
 * 同步一次，本机与远端数据都不动。
 */
internal object SyncPlaintext {

    /** 远端空间元数据；空远端返回 null。 */
    fun remoteMeta(adapter: SyncAdapter): io.daytrace.app.sync.SpaceMeta? {
        val obj = adapter.get(SyncEngine.META_KEY) ?: return null
        return try {
            SyncIndexCodec.decodeMeta(String(obj.bytes, Charsets.UTF_8))
        } catch (e: Exception) {
            throw SyncException.Integrity("网盘里的同步数据无法解析，已停止同步", e)
        }
    }

    fun isLegacyEncrypted(meta: io.daytrace.app.sync.SpaceMeta): Boolean =
        meta.encryptionConfig != "none-v1"

    /**
     * 收集可用于迁移的旧钥匙：本机已保存的（当前+上一世代）与
     * 网盘 meta/key.sync 里的。调用方用后清零。
     */
    fun legacyKeys(
        context: Context,
        adapter: SyncAdapter,
        spaceId: String
    ): List<ByteArray> {
        val keys = mutableListOf<ByteArray>()
        val store = SyncSpaceKeys(context)
        if (store.hasKey(spaceId)) {
            runCatching { store.loadDataKey(spaceId) }.getOrNull()?.let(keys::add)
            runCatching { store.loadPreviousDataKey(spaceId) }.getOrNull()?.let(keys::add)
        }
        runCatching { SyncCloudKey.read(adapter) }.getOrNull()?.let { cloud ->
            if (cloud.spaceId == spaceId) keys += cloud.dataKey
            else SyncCrypto.wipe(cloud.dataKey)
        }
        return keys
    }

    /** 旧空间在本机/网盘钥匙下是否可读（开启同步前预检，不写远端）。 */
    fun canReadLegacy(
        context: Context,
        adapter: SyncAdapter,
        meta: io.daytrace.app.sync.SpaceMeta
    ): Boolean {
        val keys = legacyKeys(context, adapter, meta.spaceId)
        try {
            return keys.any { key ->
                key.size == SyncCrypto.DATA_KEY_BYTES &&
                    meta.encryptionConfig == "aes256gcm-v1:" +
                        SyncCrypto.spaceFingerprint(key, meta.spaceId)
            }
        } finally {
            keys.forEach { SyncCrypto.wipe(it) }
        }
    }

    /**
     * 若远端是旧版加密空间则转明文；已是明文/空远端直接返回。
     * 转换进度经 [onProgress] 真实反馈。
     */
    suspend fun ensurePlaintext(
        context: Context,
        adapter: SyncAdapter,
        store: Store,
        spaceId: String,
        targetReplica: io.daytrace.app.sync.SyncReplica? = null,
        onProgress: ((SyncProgress) -> Unit)? = null
    ) {
        val meta = remoteMeta(adapter) ?: return
        if (!isLegacyEncrypted(meta)) return
        if (meta.spaceId != spaceId) {
            throw SyncException.Permanent("网盘里是另一份同步数据，拒绝覆盖")
        }
        val keys = legacyKeys(context, adapter, spaceId)
        try {
            val engine = SyncEngine(
                replica = targetReplica ?: store.openSyncReplica(),
                requireMultiDeviceSafety = true,
                expectedSpaceId = spaceId,
                dataKey = null
            )
            engine.onProgress = onProgress
            engine.convertEncryptedRemoteToPlaintext(adapter, keys)
        } finally {
            keys.forEach { SyncCrypto.wipe(it) }
        }
    }
}

/** 同步真实进度（阶段+计数），界面订阅展示，不做假进度。 */
internal object SyncProgressBus {
    val state = MutableStateFlow<SyncProgress?>(null)
}
