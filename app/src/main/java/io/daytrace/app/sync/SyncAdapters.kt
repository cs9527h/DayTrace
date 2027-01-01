package io.daytrace.app.sync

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
