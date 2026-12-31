package io.daytrace.app.sync

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * 三个内置适配器：内存（测试/演练）、故障注入（测试）、本地目录（本地文件夹渠道）。
 * 三者都声明完整能力；真实网络渠道（S3/WebDAV 等）在后续阶段按同一接口接入。
 * 乱序到达由引擎侧按版本向量处理，适配器不承诺任何顺序。
 */

/**
 * 内存适配器：进程内键值存储，线程安全，存入与取出都复制字节数组防外部篡改。
 * etag 约定为内容 SHA-256，与其他适配器一致。
 */
class MemoryAdapter(
    override val capabilities: Capabilities = Capabilities.FULL
) : StreamingSyncAdapter {

    private val lock = Any()
    private val objects = sortedMapOf<String, ByteArray>()

    override fun putIfAbsent(key: String, bytes: ByteArray): Boolean {
        validateSyncKey(key)
        synchronized(lock) {
            if (objects.containsKey(key)) return false
            objects[key] = bytes.copyOf()
            return true
        }
    }

    override fun get(key: String): StoredObject? {
        validateSyncKey(key)
        synchronized(lock) {
            val bytes = objects[key] ?: return null
            return StoredObject(key, bytes.copyOf(), sha256Hex(bytes))
        }
    }

    override fun head(key: String): ObjectMeta? {
        validateSyncKey(key)
        synchronized(lock) {
            val bytes = objects[key] ?: return null
            return ObjectMeta(key, bytes.size.toLong(), sha256Hex(bytes))
        }
    }

    override fun list(prefix: String): List<ObjectMeta> {
        synchronized(lock) {
            return objects.entries
                .filter { it.key.startsWith(prefix) }
                .map { (key, bytes) -> ObjectMeta(key, bytes.size.toLong(), sha256Hex(bytes)) }
        }
    }

    override fun listPage(prefix: String, cursor: String?, limit: Int): ListPage {
        require(limit > 0) { "limit 必须为正数" }
        synchronized(lock) {
            val keys = objects.keys.filter {
                it.startsWith(prefix) && (cursor == null || it > cursor)
            }
            val pageKeys = keys.take(limit)
            val metas = pageKeys.map { key ->
                val bytes = objects.getValue(key)
                ObjectMeta(key, bytes.size.toLong(), sha256Hex(bytes))
            }
            return ListPage(metas, if (keys.size > limit) pageKeys.last() else null)
        }
    }

    override fun delete(key: String): Boolean {
        validateSyncKey(key)
        synchronized(lock) {
            return objects.remove(key) != null
        }
    }

    override fun putConditional(key: String, bytes: ByteArray, expectedEtag: String?): String? {
        validateSyncKey(key)
        synchronized(lock) {
            val current = objects[key]
            val currentEtag = current?.let { sha256Hex(it) }
            if (currentEtag != expectedEtag) return null
            objects[key] = bytes.copyOf()
            return sha256Hex(bytes)
        }
    }

    override fun putStreamIfAbsent(
        key: String,
        sizeBytes: Long,
        openInput: () -> java.io.InputStream
    ): Boolean {
        validateSyncKey(key)
        // 内存适配器本质存字节数组；流式接口只保证语义一致。
        val bytes = openInput().use { it.readBytes() }
        if (sizeBytes >= 0 && bytes.size.toLong() != sizeBytes) {
            throw SyncException.Transient("流式写入大小与声明不一致: $key")
        }
        return putIfAbsent(key, bytes)
    }

    override fun openStream(key: String): java.io.InputStream? =
        get(key)?.bytes?.inputStream()
}

/**
 * 故障注入适配器：包装另一个适配器，按注入计划制造失败与损坏，
 * 用于验证引擎的重试、幂等与完整性隔离。未注入时行为与被包装者完全一致。
 *
 * - [failNext]：接下来 N 次任意操作抛指定异常（默认瞬时失败），之后恢复。
 * - [corruptNext]：接下来 N 次 get 返回被翻转首字节的内容（空对象追加一字节），
 *   模拟远端损坏；引擎应靠校验和/哈希发现并隔离，不得覆盖本地完好数据。
 * - [dropResponseNext]：接下来 N 次写操作先在被包装适配器上真实执行、
 *   再抛瞬时失败，模拟「请求已落远端但响应丢失」；引擎必须靠读回
 *   校验恢复确认，不得重复覆盖或误判失败丢队列。
 */
class FaultAdapter(
    private val delegate: SyncAdapter
) : SyncAdapter {

    override val capabilities: Capabilities get() = delegate.capabilities

    private val lock = Any()
    private var failuresRemaining = 0
    private var failureFactory: () -> SyncException = {
        SyncException.Transient("故障注入: 模拟瞬时失败")
    }
    private var corruptionsRemaining = 0
    private var droppedResponsesRemaining = 0

    /** 让接下来 [count] 次操作抛 [exception] 构造的异常（默认瞬时失败）。 */
    fun failNext(
        count: Int,
        exception: () -> SyncException = { SyncException.Transient("故障注入: 模拟瞬时失败") }
    ) {
        require(count >= 0) { "count 不得为负" }
        synchronized(lock) {
            failuresRemaining = count
            failureFactory = exception
        }
    }

    /** 让接下来 [count] 次 get 返回损坏内容。 */
    fun corruptNext(count: Int) {
        require(count >= 0) { "count 不得为负" }
        synchronized(lock) {
            corruptionsRemaining = count
        }
    }

    /** 让接下来 [count] 次写操作真实执行后抛瞬时失败（响应丢失）。 */
    fun dropResponseNext(count: Int) {
        require(count >= 0) { "count 不得为负" }
        synchronized(lock) {
            droppedResponsesRemaining = count
        }
    }

    /** 清除全部已注入故障。 */
    fun clearFaults() {
        synchronized(lock) {
            failuresRemaining = 0
            corruptionsRemaining = 0
            droppedResponsesRemaining = 0
        }
    }

    private fun maybeFail() {
        val factory = synchronized(lock) {
            if (failuresRemaining > 0) {
                failuresRemaining--
                failureFactory
            } else {
                null
            }
        }
        if (factory != null) throw factory()
    }

    /** 写操作完成后按注入计划模拟响应丢失。 */
    private fun <T> maybeDropResponse(result: T): T {
        val drop = synchronized(lock) {
            if (droppedResponsesRemaining > 0) {
                droppedResponsesRemaining--
                true
            } else {
                false
            }
        }
        if (drop) throw SyncException.Transient("故障注入: 响应丢失（写已落远端）")
        return result
    }

    override fun putIfAbsent(key: String, bytes: ByteArray): Boolean {
        maybeFail()
        return maybeDropResponse(delegate.putIfAbsent(key, bytes))
    }

    override fun get(key: String): StoredObject? {
        maybeFail()
        val stored = delegate.get(key) ?: return null
        val corrupt = synchronized(lock) {
            if (corruptionsRemaining > 0) {
                corruptionsRemaining--
                true
            } else {
                false
            }
        }
        if (!corrupt) return stored
        val damaged = if (stored.bytes.isEmpty()) {
            byteArrayOf(0x01)
        } else {
            stored.bytes.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        }
        // etag 保持原值，模拟「元信息正常、本体损坏」的最坏情况。
        return StoredObject(stored.key, damaged, stored.etag)
    }

    override fun head(key: String): ObjectMeta? {
        maybeFail()
        return delegate.head(key)
    }

    override fun list(prefix: String): List<ObjectMeta> {
        maybeFail()
        return delegate.list(prefix)
    }

    override fun listPage(prefix: String, cursor: String?, limit: Int): ListPage {
        maybeFail()
        return delegate.listPage(prefix, cursor, limit)
    }

    override fun delete(key: String): Boolean {
        maybeFail()
        return maybeDropResponse(delegate.delete(key))
    }

    override fun putConditional(key: String, bytes: ByteArray, expectedEtag: String?): String? {
        maybeFail()
        return maybeDropResponse(delegate.putConditional(key, bytes, expectedEtag))
    }
}

/**
 * 本地目录适配器：把对象键映射为 [root] 下的相对路径文件。
 *
 * 安全与原子性：
 * - 键先经 [validateSyncKey] 校验，再校验规范路径仍位于 root 之内，防路径穿越。
 * - 写入先写同目录临时文件、fsync、再原子 rename，读者永不见半成品；
 *   临时文件以 .tmp- 前缀命名且不出现在 list 结果中。
 * - putIfAbsent 不覆盖已有文件；putConditional 以当前文件内容 SHA-256 为 etag 校验。
 * - 全部操作在同一把锁内串行，条件判定与写入对本进程内并发是原子的；
 *   跨进程并发写同一目录不在本适配器保证范围内（多设备应走对象存储渠道）。
 */
class LocalDirAdapter(
    private val root: File,
    override val capabilities: Capabilities = Capabilities.FULL
) : StreamingSyncAdapter {

    private val lock = Any()
    private val canonicalRoot: File = root.canonicalFile

    init {
        if (!canonicalRoot.exists()) canonicalRoot.mkdirs()
        require(canonicalRoot.isDirectory) { "同步根目录不可用: ${root.path}" }
    }

    override fun putIfAbsent(key: String, bytes: ByteArray): Boolean {
        val target = resolve(key)
        synchronized(lock) {
            if (target.exists()) return false
            atomicWrite(target, bytes, replace = false)
            return true
        }
    }

    override fun get(key: String): StoredObject? {
        val target = resolve(key)
        synchronized(lock) {
            if (!target.isFile) return null
            val bytes = readBytes(target)
            return StoredObject(key, bytes, sha256Hex(bytes))
        }
    }

    override fun head(key: String): ObjectMeta? {
        val target = resolve(key)
        synchronized(lock) {
            if (!target.isFile) return null
            val bytes = readBytes(target)
            return ObjectMeta(key, bytes.size.toLong(), sha256Hex(bytes), target.lastModified())
        }
    }

    override fun list(prefix: String): List<ObjectMeta> {
        synchronized(lock) {
            if (!canonicalRoot.exists()) return emptyList()
            val result = mutableListOf<ObjectMeta>()
            canonicalRoot.walkTopDown().forEach { file ->
                if (!file.isFile || file.name.startsWith(TMP_PREFIX)) return@forEach
                val key = file.relativeTo(canonicalRoot).path.replace(File.separatorChar, '/')
                if (!key.startsWith(prefix)) return@forEach
                val bytes = readBytes(file)
                result += ObjectMeta(key, bytes.size.toLong(), sha256Hex(bytes), file.lastModified())
            }
            return result.sortedBy { it.key }
        }
    }

    override fun listPage(prefix: String, cursor: String?, limit: Int): ListPage {
        require(limit > 0) { "limit 必须为正数" }
        // 本地目录无原生分页游标，基于全量列举切片；语义与契约一致。
        val all = list(prefix).filter { cursor == null || it.key > cursor }
        val page = all.take(limit)
        return ListPage(page, if (all.size > limit) page.last().key else null)
    }

    override fun delete(key: String): Boolean {
        val target = resolve(key)
        synchronized(lock) {
            if (!target.isFile) return false
            if (!target.delete()) {
                throw SyncException.Transient("删除对象失败: $key")
            }
            return true
        }
    }

    override fun putConditional(key: String, bytes: ByteArray, expectedEtag: String?): String? {
        val target = resolve(key)
        synchronized(lock) {
            val currentEtag = if (target.isFile) sha256Hex(readBytes(target)) else null
            if (currentEtag != expectedEtag) return null
            atomicWrite(target, bytes, replace = true)
            return sha256Hex(bytes)
        }
    }

    override fun putStreamIfAbsent(
        key: String,
        sizeBytes: Long,
        openInput: () -> java.io.InputStream
    ): Boolean {
        val target = resolve(key)
        synchronized(lock) {
            if (target.exists()) return false
            val parent = target.parentFile
                ?: throw SyncException.Permanent("对象路径无父目录: ${target.path}")
            if (!parent.exists()) parent.mkdirs()
            val tmp = File(parent, TMP_PREFIX + UUID.randomUUID().toString())
            try {
                var written = 0L
                openInput().use { input ->
                    FileOutputStream(tmp).use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            written += read
                        }
                        out.flush()
                        out.channel.force(true)
                    }
                }
                if (sizeBytes >= 0 && written != sizeBytes) {
                    throw SyncException.Transient("流式写入大小与声明不一致: $key")
                }
                try {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } catch (e: AtomicMoveNotSupportedException) {
                    Files.move(tmp.toPath(), target.toPath())
                }
                fsyncDir(parent)
                return true
            } catch (e: SyncException) {
                throw e
            } catch (e: IOException) {
                throw SyncException.Transient("流式写入对象失败: $key", e)
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    override fun openStream(key: String): java.io.InputStream? {
        val target = resolve(key)
        synchronized(lock) {
            if (!target.isFile) return null
            return try {
                java.io.FileInputStream(target)
            } catch (e: IOException) {
                throw SyncException.Transient("读取对象失败: $key", e)
            }
        }
    }

    /** 键 -> 目标文件，并做规范路径的根目录包含校验。 */
    private fun resolve(key: String): File {
        validateSyncKey(key)
        val target = File(canonicalRoot, key).canonicalFile
        val rootPath = canonicalRoot.path
        require(target.path == rootPath || target.path.startsWith(rootPath + File.separator)) {
            "对象键逃逸同步根目录: $key"
        }
        return target
    }

    private fun readBytes(file: File): ByteArray = try {
        file.readBytes()
    } catch (e: IOException) {
        throw SyncException.Transient("读取对象失败: ${file.name}", e)
    }

    /** 临时文件 + fsync + rename 的原子写；replace=false 时目标已存在则抛瞬时失败由调用方复查。 */
    private fun atomicWrite(target: File, bytes: ByteArray, replace: Boolean) {
        val parent = target.parentFile
            ?: throw SyncException.Permanent("对象路径无父目录: ${target.path}")
        if (!parent.exists()) parent.mkdirs()
        val tmp = File(parent, TMP_PREFIX + UUID.randomUUID().toString())
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.channel.force(true)
            }
            try {
                if (replace) {
                    Files.move(
                        tmp.toPath(), target.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
                    )
                } else {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                }
            } catch (e: AtomicMoveNotSupportedException) {
                if (replace) {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } else {
                    Files.move(tmp.toPath(), target.toPath())
                }
            }
            fsyncDir(parent)
        } catch (e: IOException) {
            throw SyncException.Transient("写入对象失败: ${target.name}", e)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    /** 目录 fsync 为尽力而为：部分文件系统不支持，失败不影响已完成的 rename。 */
    private fun fsyncDir(dir: File) {
        try {
            java.io.RandomAccessFile(dir, "r").use { it.channel.force(true) }
        } catch (_: Exception) {
            // 忽略：rename 本身已对读者原子，目录项持久化由文件系统保证程度决定。
        }
    }

    private companion object {
        const val TMP_PREFIX = ".tmp-"
    }
}
