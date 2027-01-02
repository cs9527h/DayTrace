package io.daytrace.app

import io.daytrace.app.sync.FaultAdapter
import io.daytrace.app.sync.LocalDirAdapter
import io.daytrace.app.sync.MemoryAdapter
import io.daytrace.app.sync.SyncAdapter
import io.daytrace.app.sync.sha256Hex
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 适配器契约测试套件：内存 / 本地目录 / 故障注入（未注入故障时）
 * 三种适配器跑同一套契约，语义必须完全一致。真实渠道适配器
 * （S3/WebDAV 等）接入时也必须先过本套件。
 */
class SyncAdapterContractTest {

    private val tempDirs = mutableListOf<File>()

    @After
    fun cleanTempDirs() {
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    private fun tempDir(): File =
        Files.createTempDirectory("daytrace-adapter-contract").toFile()
            .also { tempDirs += it }

    @Test
    fun memoryAdapterContract() = runContract(MemoryAdapter())

    @Test
    fun localDirAdapterContract() = runContract(LocalDirAdapter(tempDir()))

    @Test
    fun faultAdapterOverMemoryContract() =
        runContract(FaultAdapter(MemoryAdapter()))

    @Test
    fun faultAdapterOverLocalDirContract() =
        runContract(FaultAdapter(LocalDirAdapter(tempDir())))

    private fun runContract(adapter: SyncAdapter) {
        // 空适配器：get/head/delete 不存在对象语义一致。
        assertNull(adapter.get("changes/none.sync"))
        assertNull(adapter.head("changes/none.sync"))
        assertFalse(adapter.delete("changes/none.sync"))
        assertTrue(adapter.list("changes/").isEmpty())
        assertTrue(adapter.listPage("changes/", null, 10).metas.isEmpty())
        assertNull(adapter.listPage("changes/", null, 10).nextCursor)

        // putIfAbsent 首次写入成功，重复写入不覆盖且返回 false。
        val first = "first-bytes".toByteArray()
        assertTrue(adapter.putIfAbsent("changes/a.sync", first))
        assertFalse(adapter.putIfAbsent("changes/a.sync", "other".toByteArray()))
        assertArrayEquals(first, adapter.get("changes/a.sync")!!.bytes)

        // etag 约定为内容 SHA-256，head 与 get 一致。
        val meta = adapter.head("changes/a.sync")!!
        assertEquals(sha256Hex(first), meta.etag)
        assertEquals(first.size.toLong(), meta.sizeBytes)
        assertEquals(meta.etag, adapter.get("changes/a.sync")!!.etag)

        // 空字节对象可存取。
        assertTrue(adapter.putIfAbsent("blobs/empty", ByteArray(0)))
        assertEquals(0, adapter.get("blobs/empty")!!.bytes.size)
        assertEquals(sha256Hex(ByteArray(0)), adapter.head("blobs/empty")!!.etag)

        // 字节隔离：外部修改入参/返回值不污染已存对象。
        val mutable = "mutable".toByteArray()
        assertTrue(adapter.putIfAbsent("blobs/mutable", mutable))
        mutable[0] = 'X'.code.toByte()
        val readBack = adapter.get("blobs/mutable")!!.bytes
        assertEquals("mutable", String(readBack))
        readBack[0] = 'Y'.code.toByte()
        assertEquals("mutable", String(adapter.get("blobs/mutable")!!.bytes))

        // list 前缀过滤 + 字典序。
        adapter.putIfAbsent("changes/c.sync", "c".toByteArray())
        adapter.putIfAbsent("changes/b.sync", "b".toByteArray())
        adapter.putIfAbsent("index/head.sync", "idx".toByteArray())
        assertEquals(
            listOf("changes/a.sync", "changes/b.sync", "changes/c.sync"),
            adapter.list("changes/").map { it.key }
        )
        assertEquals(
            listOf("blobs/empty", "blobs/mutable"),
            adapter.list("blobs/").map { it.key }
        )

        // listPage 分页游标：逐页推进、无重复无遗漏、穷尽后游标为 null。
        val page1 = adapter.listPage("changes/", null, 2)
        assertEquals(
            listOf("changes/a.sync", "changes/b.sync"),
            page1.metas.map { it.key }
        )
        assertEquals("changes/b.sync", page1.nextCursor)
        val page2 = adapter.listPage("changes/", page1.nextCursor, 2)
        assertEquals(listOf("changes/c.sync"), page2.metas.map { it.key })
        assertNull(page2.nextCursor)
        val page3 = adapter.listPage("changes/", "changes/c.sync", 2)
        assertTrue(page3.metas.isEmpty())
        assertNull(page3.nextCursor)
        assertThrows(IllegalArgumentException::class.java) {
            adapter.listPage("changes/", null, 0)
        }

        // putConditional：期望不存在时可写，已存在时条件不满足返回 null。
        val v1 = "index-v1".toByteArray()
        assertEquals(
            sha256Hex(v1),
            adapter.putConditional("index/head2.sync", v1, null)
        )
        assertNull(adapter.putConditional("index/head2.sync", "x".toByteArray(), null))

        // putConditional：etag 匹配才覆盖，不匹配不改变远端内容。
        val v2 = "index-v2".toByteArray()
        assertNull(
            adapter.putConditional("index/head2.sync", v2, sha256Hex("stale".toByteArray()))
        )
        assertArrayEquals(v1, adapter.get("index/head2.sync")!!.bytes)
        val newEtag = adapter.putConditional("index/head2.sync", v2, sha256Hex(v1))
        assertEquals(sha256Hex(v2), newEtag)
        assertNotEquals(sha256Hex(v1), newEtag)
        assertArrayEquals(v2, adapter.get("index/head2.sync")!!.bytes)
        // 旧 etag 再次条件写必须失败（CAS 防并发覆盖）。
        assertNull(adapter.putConditional("index/head2.sync", v1, sha256Hex(v1)))

        // delete：删已存在返回 true，重复删返回 false，删后可重新 putIfAbsent。
        assertTrue(adapter.delete("changes/b.sync"))
        assertNull(adapter.get("changes/b.sync"))
        assertFalse(adapter.delete("changes/b.sync"))
        assertTrue(adapter.putIfAbsent("changes/b.sync", "b2".toByteArray()))
        assertEquals("b2", String(adapter.get("changes/b.sync")!!.bytes))

        // 非法键一律拒绝：路径穿越、绝对路径、反斜杠、空段、控制字符。
        val illegalKeys = listOf(
            "", "/absolute", "changes/../escape", "changes/./a.sync",
            "changes//a.sync", "changes\\a.sync", "changes/a\u0001.sync", "..", "."
        )
        for (key in illegalKeys) {
            assertThrows("非法键应被拒绝: $key", IllegalArgumentException::class.java) {
                adapter.putIfAbsent(key, "x".toByteArray())
            }
            assertThrows(IllegalArgumentException::class.java) { adapter.get(key) }
            assertThrows(IllegalArgumentException::class.java) { adapter.head(key) }
            assertThrows(IllegalArgumentException::class.java) { adapter.delete(key) }
            assertThrows(IllegalArgumentException::class.java) {
                adapter.putConditional(key, "x".toByteArray(), null)
            }
        }
    }
}
