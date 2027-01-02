package io.daytrace.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import io.daytrace.app.sync.Capabilities
import io.daytrace.app.sync.ObjectMeta
import io.daytrace.app.sync.StoredObject
import io.daytrace.app.sync.SyncAdapter
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.validateSyncKey
import java.io.IOException
import java.util.UUID

/**
 * Android SAF 本地目录同步适配器（实验实现，默认关闭）。
 *
 * 能力如实声明：SAF 提供者不保证原子写、条件写与强一致列举，
 * 本地文件锁也无法跨设备/跨网盘/Syncthing 生效。因此
 * [capabilities] 三项皆 false，引擎默认拒绝多设备推送；只有用户
 * 在界面明确确认「单写者降级」（同一时间只有一台设备写入该目录，
 * 其他设备只读或轮流写入且等目录同步完成）后，上层才以
 * requireMultiDeviceSafety=false 运行。不得把本渠道宣称为安全
 * 多设备同步渠道。
 *
 * 实现要点：
 * - 目录授权经系统选择器取得并 takePersistableUriPermission 持久化，
 *   重启后恢复；授权被撤销时抛 [SyncException.Permanent] 暂停同步。
 * - 写入先写临时文件再 rename（提供者支持时），尽量避免半成品
 *   被其他设备读到；rename 不支持时回退直接写并如实依赖引擎的
 *   读回校验与索引门禁隔离未提交对象。
 * - putConditional 以读回 etag（内容 SHA-256）比对后覆盖实现，
 *   比对与写入非原子——这正是能力声明为 false 的原因。
 * - 错误分类：授权撤销/不可写=Permanent，IO 抖动=Transient，
 *   空间不足=Permanent（需用户清理），不含正文与密钥。
 */
internal class SafSyncAdapter(
    context: Context,
    private val treeUri: Uri
) : SyncAdapter {

    private val appContext = context.applicationContext

    override val capabilities: Capabilities = Capabilities(
        conditionalWrite = false,
        consistentList = false,
        atomicWrite = false,
        rangeRead = false
    )

    private fun root(): DocumentFile {
        val persisted = appContext.contentResolver.persistedUriPermissions
            .any { it.uri == treeUri && it.isReadPermission && it.isWritePermission }
        if (!persisted) {
            throw SyncException.Permanent("同步目录授权已被撤销，请重新选择目录")
        }
        val root = try {
            DocumentFile.fromTreeUri(appContext, treeUri)
        } catch (e: SecurityException) {
            throw SyncException.Permanent("同步目录授权已被撤销，请重新选择目录", e)
        } ?: throw SyncException.Permanent("同步目录不可用，请重新选择目录")
        if (!root.isDirectory || !root.canRead()) {
            throw SyncException.Permanent("同步目录不可读，请重新选择目录")
        }
        return root
    }

    private fun requireWritable(root: DocumentFile) {
        if (!root.canWrite()) {
            throw SyncException.Permanent("同步目录不可写，请检查目录权限或更换目录")
        }
    }

    /** 按路径段定位文件；任一段缺失返回 null。 */
    private fun locate(key: String, createDirs: Boolean): DocumentFile? {
        validateSyncKey(key)
        var current = root()
        val segments = key.split("/")
        for ((index, segment) in segments.withIndex()) {
            val last = index == segments.lastIndex
            val child = current.findFile(segment)
            if (child == null) {
                if (!createDirs || last) return null
                requireWritable(current)
                current = current.createDirectory(segment)
                    ?: throw SyncException.Transient("无法创建同步子目录")
            } else {
                if (!last && !child.isDirectory) {
                    throw SyncException.Integrity("同步目录结构损坏：路径段不是目录")
                }
                current = child
            }
        }
        return current
    }

    private fun parentOf(key: String): Pair<DocumentFile, String> {
        val segments = key.split("/")
        var current = root()
        for (segment in segments.dropLast(1)) {
            val child: DocumentFile = current.findFile(segment) ?: run {
                requireWritable(current)
                current.createDirectory(segment)
                    ?: throw SyncException.Transient("无法创建同步子目录")
            }
            if (!child.isDirectory) {
                throw SyncException.Integrity("同步目录结构损坏：路径段不是目录")
            }
            current = child
        }
        return current to segments.last()
    }

    private fun readBytes(file: DocumentFile): ByteArray {
        return try {
            appContext.contentResolver.openInputStream(file.uri)?.use { it.readBytes() }
                ?: throw SyncException.Transient("无法读取同步对象")
        } catch (e: SecurityException) {
            throw SyncException.Permanent("同步目录授权已被撤销，请重新选择目录", e)
        } catch (e: IOException) {
            throw SyncException.Transient("读取同步对象失败，可重试", e)
        }
    }

    private fun writeBytes(file: DocumentFile, bytes: ByteArray) {
        try {
            appContext.contentResolver.openOutputStream(file.uri, "wt")?.use { out ->
                out.write(bytes)
                out.flush()
            } ?: throw SyncException.Transient("无法写入同步对象")
        } catch (e: SecurityException) {
            throw SyncException.Permanent("同步目录授权已被撤销，请重新选择目录", e)
        } catch (e: IOException) {
            // 空间不足与普通 IO 失败在 SAF 层难以可靠区分；统一按
            // 永久失败暂停并提示检查空间，避免无意义高频重试写满盘。
            throw SyncException.Permanent("写入同步目录失败，请检查剩余空间与目录权限", e)
        }
    }

    override fun putIfAbsent(key: String, bytes: ByteArray): Boolean {
        validateSyncKey(key)
        if (locate(key, createDirs = false)?.isFile == true) return false
        val (parent, name) = parentOf(key)
        requireWritable(parent)
        // 先写临时名再改名，尽量避免半成品以正式键名可见。
        val tmpName = ".tmp-" + UUID.randomUUID()
        val tmp = parent.createFile("application/octet-stream", tmpName)
            ?: throw SyncException.Transient("无法在同步目录创建文件")
        try {
            writeBytes(tmp, bytes)
            // 写入期间另一写者可能已创建正式对象：再次检查，不覆盖。
            if (parent.findFile(name)?.isFile == true) return false
            if (tmp.renameTo(name)) return true
            // 提供者不支持 rename：回退直接创建正式文件写入。
            val target = parent.createFile("application/octet-stream", name)
                ?: return parent.findFile(name)?.isFile == true
            writeBytes(target, bytes)
            return true
        } finally {
            runCatching { tmp.delete() }
        }
    }

    override fun get(key: String): StoredObject? {
        val file = locate(key, createDirs = false) ?: return null
        if (!file.isFile) return null
        val bytes = readBytes(file)
        return StoredObject(key, bytes, sha256Hex(bytes))
    }

    override fun head(key: String): ObjectMeta? {
        val file = locate(key, createDirs = false) ?: return null
        if (!file.isFile) return null
        val bytes = readBytes(file)
        return ObjectMeta(
            key = key,
            sizeBytes = bytes.size.toLong(),
            etag = sha256Hex(bytes),
            lastModifiedEpochMilli = file.lastModified().takeIf { it > 0 }
        )
    }

    override fun list(prefix: String): List<ObjectMeta> {
        val out = mutableListOf<ObjectMeta>()
        fun walk(dir: DocumentFile, path: String) {
            for (child in dir.listFiles()) {
                val name = child.name ?: continue
                if (name.startsWith(".tmp-")) continue
                val childPath = if (path.isEmpty()) name else "$path/$name"
                when {
                    child.isDirectory -> walk(child, childPath)
                    child.isFile && childPath.startsWith(prefix) -> {
                        val bytes = readBytes(child)
                        out += ObjectMeta(
                            key = childPath,
                            sizeBytes = bytes.size.toLong(),
                            etag = sha256Hex(bytes),
                            lastModifiedEpochMilli = child.lastModified().takeIf { it > 0 }
                        )
                    }
                }
            }
        }
        try {
            walk(root(), "")
        } catch (e: SecurityException) {
            throw SyncException.Permanent("同步目录授权已被撤销，请重新选择目录", e)
        }
        return out.sortedBy { it.key }
    }

    override fun delete(key: String): Boolean {
        val file = locate(key, createDirs = false) ?: return false
        if (!file.isFile) return false
        return try {
            file.delete()
        } catch (e: SecurityException) {
            throw SyncException.Permanent("同步目录授权已被撤销，请重新选择目录", e)
        }
    }

    override fun putConditional(key: String, bytes: ByteArray, expectedEtag: String?): String? {
        validateSyncKey(key)
        val existing = locate(key, createDirs = false)?.takeIf { it.isFile }
        val currentEtag = existing?.let { sha256Hex(readBytes(it)) }
        if (currentEtag != expectedEtag) return null
        // 非原子：比对与覆盖之间另一写者可能介入（能力声明已如实
        // 标 false，单写者降级确认后才允许走到这里推送）。
        if (existing == null) {
            return if (putIfAbsent(key, bytes)) sha256Hex(bytes) else null
        }
        requireWritable(existing.parentFile ?: root())
        writeBytes(existing, bytes)
        // 读回校验写入完整性，不一致按完整性失败隔离。
        val readBack = readBytes(existing)
        if (!readBack.contentEquals(bytes)) {
            throw SyncException.Integrity("同步对象写入后校验不一致，已暂停")
        }
        return sha256Hex(bytes)
    }

    companion object {
        private const val ACCESS =
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

        /** 持久化目录授权（选择器返回后调用），重启后仍有效。 */
        fun takePersistable(context: Context, uri: Uri) {
            context.contentResolver.takePersistableUriPermission(uri, ACCESS)
            val root = DocumentFile.fromTreeUri(context, uri)
            require(root != null && root.isDirectory && root.canRead() && root.canWrite()) {
                "所选目录不可读写"
            }
        }

        /** 释放目录授权（停止同步/更换目录时调用，撤销后静默）。 */
        fun releasePersistable(context: Context, uri: String?) {
            if (uri == null) return
            try {
                context.contentResolver.releasePersistableUriPermission(uri.toUri(), ACCESS)
            } catch (_: SecurityException) {
                // 授权已被系统或用户撤销。
            }
        }

        /** 授权是否仍有效（界面状态检查用，不抛错）。 */
        fun hasPersistable(context: Context, uri: String?): Boolean {
            if (uri == null) return false
            val target = uri.toUri()
            return context.contentResolver.persistedUriPermissions
                .any { it.uri == target && it.isReadPermission && it.isWritePermission }
        }
    }
}
