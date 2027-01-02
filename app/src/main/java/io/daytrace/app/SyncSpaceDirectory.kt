package io.daytrace.app

import android.content.Context
import io.daytrace.app.sync.OneDriveSyncAdapter
import io.daytrace.app.sync.S3SyncAdapter
import io.daytrace.app.sync.SyncAdapter
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.WebDavSyncAdapter

internal fun SyncChannelParams.withRoute(adapter: SyncAdapter) =
    if (adapter is S3SyncAdapter) copy(
        s3Region = adapter.effectiveRegion, s3PathStyle = adapter.effectivePathStyle
    ) else this

internal fun SyncChannelParams.atFolder(channel: SyncChannel, folder: String) = when (channel) {
    SyncChannel.ONEDRIVE -> copy(oneDrivePrefix = folder)
    SyncChannel.S3 -> copy(s3Prefix = folder)
    SyncChannel.WEBDAV -> copy(davPrefix = folder)
    else -> throw SyncException.Capability("不支持的网盘")
}

/**
 * 只有完整上传后的空间才会出现在这里。独立目录仅保存随机编号。
 * 空白加入不查目录、不更新旧指针。已有设备始终使用其绑定的位置。
 */
internal object SyncSpaceDirectory {
    private val validId = Regex("space-[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
    fun folder(id: String) = "daytrace/plain-" + id.removePrefix("space-")

    fun matches(params: SyncChannelParams, channel: SyncChannel, id: String) =
        validId.matches(id) && params == params.atFolder(channel, folder(id))

    fun newest(directory: SyncAdapter): String? {
        val item = directory.list("").filter { validId.matches(it.key) }
            .maxWithOrNull(compareBy({ it.lastModifiedEpochMilli ?: 0L }, { it.key })) ?: return null
        verify(directory, item.key)
        return item.key
    }

    fun publish(directory: SyncAdapter, id: String) {
        require(validId.matches(id))
        directory.putIfAbsent(id, id.toByteArray())
        verify(directory, id)
    }

    private fun verify(directory: SyncAdapter, id: String) {
        val stored = directory.get(id)
        if (stored == null || !stored.bytes.contentEquals(id.toByteArray())) {
            throw SyncException.Integrity("同步空间编号不完整")
        }
    }

    fun adapter(
        context: Context, channel: SyncChannel, params: SyncChannelParams,
        credentials: Map<String, String>, spaceId: String?, probed: SyncAdapter
    ): SyncAdapter {
        // 同一次会话、同一账号与路由，只改变目录。发布仍用条件创建和读回校验。
        val directory = SyncChannels.buildAdapter(
            context, channel, params.atFolder(channel, "daytrace/locations"), credentials, spaceId, null
        )
        when (directory) {
            is OneDriveSyncAdapter -> directory.restoreCapabilities(probed.capabilities)
            is S3SyncAdapter -> directory.restoreCapabilities(probed.capabilities)
            is WebDavSyncAdapter -> {
                val (strategy, properties) = (probed as WebDavSyncAdapter).probeState
                directory.restoreCapabilities(probed.capabilities, strategy, properties)
            }
            else -> throw SyncException.Capability("不支持的网盘")
        }
        return directory
    }
}
