package io.daytrace.app

import android.content.ContentValues
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import io.daytrace.app.sync.EntryPayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * 照片本地缓存（0.2.8 仅预览）：同步后本地默认只存缩略图预览，
 * 原图留在网盘，点开才下载到本地缓存。日记文字始终本地保留。
 *
 * 清理安全线：只清「已同步、原图确认在网盘」的原图缓存——还没
 * 同步的（待推送队列/冲突版本/草稿引用）一律不清，云端与日记
 * 文字永不动。缩略图可单独清，之后点开图片会重新下载生成。
 */

/** 本地缓存占用（字节）：原图缓存、其中可安全清除的、缩略图。 */
internal data class PhotoCacheStats(
    val originalBytes: Long,
    val clearableOriginalBytes: Long,
    val clearableOriginalCount: Int,
    val thumbBytes: Long,
    val remoteOnlyCount: Int
)

internal fun Store.originalPresent(id: String): Boolean = file(id).isFile

/** 照片登记哈希；未登记返回 null。 */
internal suspend fun Store.photoHash(id: String): String? = database {
    rawQuery("SELECT sha FROM media WHERE id=?", arrayOf(checkId(id))).use {
        if (it.moveToFirst()) it.getString(0) else null
    }
}

/** 原图不在本地（只有预览）的照片 ID。 */
internal suspend fun Store.remoteOnlyPhotoIds(): List<String> = database {
    read(false).flatMap { it.photos }.distinct().filterNot { file(it).isFile }
}

/**
 * 可安全清除原图缓存的照片：已加入同步、被日记引用、缩略图在
 * 本地（清完仍可预览）、且不被待推送/冲突/草稿引用。返回
 * 照片 ID -> 哈希。未加入同步时恒为空（原图是唯一副本，不清）。
 */
private suspend fun Store.clearableOriginals(): Map<String, String> = database {
    if (syncMeta("space_id") == null) return@database emptyMap()
    // 与同步收尾同一条线：只有明文对象网盘能点开重下原图，
    // 自建服务器/本地目录不清原图缓存。
    val config = SyncExperimentConfig(context)
    val channel = SyncChannel.fromId(config.channelId)
    val targets = config.targets().filter { it.enabled }
    // 必须有可取回的副本。新网盘正在补传或已暂停时不能清掉下一批的来源。
    if (!config.enabled || targets.none { it.id == config.activeTargetId } ||
        targets.any { it.lastSyncAt == 0L || it.lastError != null || it.remaining > 0 }) {
        return@database emptyMap()
    }
    if (channel !in setOf(SyncChannel.ONEDRIVE, SyncChannel.S3, SyncChannel.WEBDAV)) {
        return@database emptyMap()
    }
    val protected = runCatching {
        val state = lastSyncState ?: loadReplicaState() ?: return@database emptyMap()
        val hashes = mutableSetOf<String>()
        state.entities.values.filter { it.lastChangeId !in state.remoteDigests }.forEach {
            (it.payload as? EntryPayload)?.let { entry -> hashes += entry.photoHashes }
        }
        state.conflicts.values.forEach { conflict ->
            conflict.versions.forEach { record ->
                (record.payload as? EntryPayload)?.let { hashes += it.photoHashes }
            }
        }
        state.outbox.forEach { change ->
            (change.payload as? EntryPayload)?.let { hashes += it.photoHashes }
        }
        hashes
    }.getOrNull() ?: return@database emptyMap()
    val draftPhotos = read(true).flatMap { it.photos }.toSet()
    val entryPhotos = read(false).flatMap { it.photos }.toSet()
    hashes().filter { (id, hash) ->
        id in entryPhotos && id !in draftPhotos && hash !in protected &&
            file(id).isFile && thumb(id).isFile
    }
}

internal suspend fun Store.photoCacheStats(): PhotoCacheStats =
    withContext(Dispatchers.IO) {
        val clearable = clearableOriginals()
        val all = database { hashes() }
        var originalBytes = 0L
        var remoteOnly = 0
        all.keys.forEach { id ->
            val f = file(id)
            if (f.isFile) originalBytes += f.length() else remoteOnly++
        }
        // 同步暂存的原图副本也算原图缓存。
        File(context.filesDir, "sync-blobs").listFiles()?.forEach { f ->
            if (f.isFile) originalBytes += f.length()
        }
        var thumbBytes = 0L
        File(context.filesDir, "thumbs").listFiles()?.forEach { f ->
            if (f.isFile) thumbBytes += f.length()
        }
        syncThumbDir().listFiles()?.forEach { f ->
            if (f.isFile) thumbBytes += f.length()
        }
        PhotoCacheStats(
            originalBytes = originalBytes,
            clearableOriginalBytes = clearable.keys.sumOf { file(it).length() },
            clearableOriginalCount = clearable.size,
            thumbBytes = thumbBytes,
            remoteOnlyCount = remoteOnly
        )
    }

/**
 * 清除本地原图缓存（只清已同步的，见 [clearableOriginals]），
 * 保留缩略图预览与日记文字，云端原图不动，点开可重新下载。
 * @return 清除张数 to 释放字节（不含暂存副本）。
 */
internal suspend fun Store.clearOriginalCache(): Pair<Int, Long> =
    withContext(Dispatchers.IO) {
        val clearable = clearableOriginals()
        var freed = 0L
        var count = 0
        clearable.forEach { (id, hash) ->
            val f = file(id)
            val size = f.length()
            if (f.delete()) {
                freed += size
                count++
            }
            // 同哈希暂存副本一并清；其他照片同哈希时其原图文件
            // 仍在（按 ID 各存一份），暂存副本可由网盘再下。
            syncBlobFile(hash).delete()
        }
        if (count > 0) revision.value += 1
        count to freed
    }

/**
 * 清除本地缩略图缓存（预览图 + 暂存预览）。日记文字与云端
 * 不动；之后点开图片下载原图时会重新生成预览。原图还在本地
 * 的照片列表里直接用原图显示，不受影响。
 * @return 释放字节。
 */
internal suspend fun Store.clearThumbCache(): Long = withContext(Dispatchers.IO) {
    var freed = 0L
    listOf(File(context.filesDir, "thumbs"), syncThumbDir()).forEach { dir ->
        dir.listFiles()?.forEach { f ->
            if (f.isFile) {
                val size = f.length()
                if (f.delete()) freed += size
            }
        }
    }
    if (freed > 0) revision.value += 1
    freed
}

/**
 * 把本地原图保存到系统相册（Pictures/DayTrace），不跳文件
 * 管理器。Android 10+ 用 MediaStore 免权限写入；更旧系统
 * 返回 false，调用方回退系统另存选择器。原图不在本地时抛错，
 * 调用方应先下载原图。
 */
internal suspend fun Store.savePhotoToGallery(id: String): Boolean =
    withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < 29) return@withContext false
        val original = file(id)
        val expected = photoHash(id) ?: throw IOException("照片登记缺失")
        if (!original.isFile || original.length() !in 1..PHOTO_LIMIT ||
            original.sha() != expected
        ) {
            throw IOException("原图不在本地或已损坏")
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(original.path, bounds)
        val mime = bounds.outMimeType ?: throw IOException("无法识别图片格式")
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "img"
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "DayTrace-${id.take(8)}.$ext")
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(
                MediaStore.Images.Media.RELATIVE_PATH,
                Environment.DIRECTORY_PICTURES + "/DayTrace"
            )
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri: Uri = resolver.insert(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
        ) ?: throw IOException("无法写入相册")
        try {
            val copied = original.inputStream().use { input ->
                resolver.openOutputStream(uri)?.use { input.transfer(it, PHOTO_LIMIT) }
            }
            if (copied != expected) throw IOException("保存到相册失败")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        true
    }
