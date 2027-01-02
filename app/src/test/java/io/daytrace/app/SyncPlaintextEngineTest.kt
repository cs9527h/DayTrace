package io.daytrace.app

import io.daytrace.app.sync.Capabilities
import io.daytrace.app.sync.EntryPayload
import io.daytrace.app.sync.MemoryAdapter
import io.daytrace.app.sync.ObjectMeta
import io.daytrace.app.sync.StoredObject
import io.daytrace.app.sync.SyncAdapter
import io.daytrace.app.sync.SyncEngine
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.SyncIndexCodec
import io.daytrace.app.sync.SyncReplica
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * 明文同步（0.2.5）JVM 单测：合成数据、内存适配器。
 * 覆盖明文创建/加入合并、旧密文迁移、不能读提示、中断重跑，
 * 以及请求数计数（速度证据，假适配器计数非真实网盘耗时）。
 */
class SyncPlaintextEngineTest {

    private fun entry(text: String, photos: List<String> = emptyList()) = EntryPayload(
        text = text, epochMilli = 1_700_000_000_000L,
        zoneId = "Asia/Shanghai", photoHashes = photos
    )

    private fun textOf(replica: SyncReplica, id: String): String? =
        (replica.record(id)?.payload as? EntryPayload)?.text

    /** 请求计数包装：统计每类远端操作次数。 */
    private class CountingAdapter(private val delegate: SyncAdapter) : SyncAdapter {
        val gets = AtomicInteger(0)
        val heads = AtomicInteger(0)
        val lists = AtomicInteger(0)
        val puts = AtomicInteger(0)
        val deletes = AtomicInteger(0)
        val total: Int get() = gets.get() + heads.get() + lists.get() +
            puts.get() + deletes.get()
        fun reset() {
            gets.set(0); heads.set(0); lists.set(0); puts.set(0); deletes.set(0)
        }
        override val capabilities: Capabilities get() = delegate.capabilities
        override fun putIfAbsent(key: String, bytes: ByteArray): Boolean {
            puts.incrementAndGet(); return delegate.putIfAbsent(key, bytes)
        }
        override fun get(key: String): StoredObject? {
            gets.incrementAndGet(); return delegate.get(key)
        }
        override fun head(key: String): ObjectMeta? {
            heads.incrementAndGet(); return delegate.head(key)
        }
        override fun list(prefix: String): List<ObjectMeta> {
            lists.incrementAndGet(); return delegate.list(prefix)
        }
        override fun delete(key: String): Boolean {
            deletes.incrementAndGet(); return delegate.delete(key)
        }
        override fun putConditional(
            key: String, bytes: ByteArray, expectedEtag: String?
        ): String? {
            puts.incrementAndGet(); return delegate.putConditional(key, bytes, expectedEtag)
        }
    }

    /** 在指定键的首次条件写时模拟中断（响应丢失/进程被杀）。 */
    private class FailOnceAdapter(
        private val delegate: SyncAdapter,
        private val failKey: String
    ) : SyncAdapter by delegate {
        private var failed = false
        override fun putConditional(
            key: String, bytes: ByteArray, expectedEtag: String?
        ): String? {
            if (!failed && key == failKey) {
                failed = true
                throw SyncException.Transient("模拟中断")
            }
            return delegate.putConditional(key, bytes, expectedEtag)
        }
    }

    @Test
    fun plaintextCreateJoinAndMerge() {
        val remote = MemoryAdapter()
        val a = SyncReplica.inMemory("device-a")
        val photo = "synthetic-photo".toByteArray()
        val hash = a.putBlob(photo)
        a.upsertEntry("e1", entry("第一篇", listOf(hash)))
        a.upsertEntry("e2", entry("第二篇"))
        val reportA = SyncEngine(a, dataKey = null).sync(remote)
        assertTrue(reportA.succeeded)
        assertEquals(2, reportA.pushed)
        val meta = SyncIndexCodec.decodeMeta(
            String(remote.get(SyncEngine.META_KEY)!!.bytes, Charsets.UTF_8)
        )
        assertEquals("none-v1", meta.encryptionConfig)
        // 附件明文哈希寻址，变更对象可直接读
        assertArrayEquals(photo, remote.get(SyncEngine.blobKey(hash, "jpg"))!!.bytes)
        assertTrue(remote.list("meta/").none { it.key == "meta/key.sync" })

        // 换机：新设备登录同一账号自动拉取，并合并本机已有日记
        val b = SyncReplica.inMemory("device-b")
        b.upsertEntry("e3", entry("新手机本机日记"))
        val reportB = SyncEngine(b, dataKey = null).sync(remote)
        assertTrue(reportB.succeeded)
        assertEquals("第一篇", textOf(b, "e1"))
        assertEquals("第二篇", textOf(b, "e2"))
        assertArrayEquals(photo, b.getBlob(hash))
        val reportA2 = SyncEngine(a, dataKey = null).sync(remote)
        assertTrue(reportA2.succeeded)
        assertEquals("新手机本机日记", textOf(a, "e3"))
    }

    @Test
    fun legacyEncryptedSpaceConvertsToPlaintext() {
        val remote = MemoryAdapter()
        val key = ByteArray(32) { (it + 1).toByte() }
        val a = SyncReplica.inMemory("device-a")
        val photo = "legacy-photo".toByteArray()
        val hash = a.putBlob(photo)
        repeat(4) { i ->
            a.upsertEntry("e$i", entry("旧日记$i", if (i == 0) listOf(hash) else emptyList()))
        }
        val legacy = SyncEngine(a, dataKey = key)
        assertTrue(legacy.sync(remote).succeeded)
        legacy.compactIndex(remote, throughSeq = 2L)

        // 本机已有锚点时迁移，后续明文同步正常
        val plain = SyncEngine(a, dataKey = null)
        val converted = plain.convertEncryptedRemoteToPlaintext(remote, listOf(key))
        assertTrue(converted >= 5)
        val meta = SyncIndexCodec.decodeMeta(
            String(remote.get(SyncEngine.META_KEY)!!.bytes, Charsets.UTF_8)
        )
        assertEquals("none-v1", meta.encryptionConfig)
        assertArrayEquals(photo, remote.get(SyncEngine.blobKey(hash))!!.bytes)
        a.upsertEntry("e-new", entry("迁移后新日记"))
        assertTrue(plain.sync(remote).succeeded)

        // 换机无旧钥匙也能直接拉取明文
        val b = SyncReplica.inMemory("device-b")
        assertTrue(SyncEngine(b, dataKey = null).sync(remote).succeeded)
        assertEquals("旧日记0", textOf(b, "e0"))
        assertEquals("迁移后新日记", textOf(b, "e-new"))
        assertArrayEquals(photo, b.getBlob(hash))
    }

    @Test
    fun legacyUnreadablePromptsAndKeepsData() {
        val remote = MemoryAdapter()
        val key = ByteArray(32) { (it + 7).toByte() }
        val a = SyncReplica.inMemory("device-a")
        a.upsertEntry("e1", entry("旧日记"))
        assertTrue(SyncEngine(a, dataKey = key).sync(remote).succeeded)
        val metaBefore = remote.get(SyncEngine.META_KEY)!!.bytes.copyOf()
        val indexBefore = remote.get(SyncEngine.INDEX_KEY)!!.bytes.copyOf()

        val b = SyncReplica.inMemory("device-b")
        b.upsertEntry("local", entry("本机日记不丢"))
        try {
            SyncEngine(b, dataKey = null)
                .convertEncryptedRemoteToPlaintext(remote, emptyList())
            fail("不能读旧数据时应抛错提示")
        } catch (e: SyncException.Permanent) {
            assertTrue(e.message!!.contains("旧手机"))
        }
        // 本机不丢、远端不作废不覆盖
        assertEquals("本机日记不丢", textOf(b, "local"))
        assertArrayEquals(metaBefore, remote.get(SyncEngine.META_KEY)!!.bytes)
        assertArrayEquals(indexBefore, remote.get(SyncEngine.INDEX_KEY)!!.bytes)
    }

    @Test
    fun conversionInterruptRerunsAndConverges() {
        val remote = MemoryAdapter()
        val key = ByteArray(32) { (it + 3).toByte() }
        val a = SyncReplica.inMemory("device-a")
        repeat(3) { i -> a.upsertEntry("e$i", entry("日记$i")) }
        assertTrue(SyncEngine(a, dataKey = key).sync(remote).succeeded)

        // 在元数据改明文前中断：索引已推进、元数据仍旧配置
        val flaky = FailOnceAdapter(remote, SyncEngine.META_KEY)
        try {
            SyncEngine(a, dataKey = null)
                .convertEncryptedRemoteToPlaintext(flaky, listOf(key))
            fail("模拟中断应抛错")
        } catch (e: SyncException.Transient) {
            // expected
        }
        // 重跑收敛
        SyncEngine(a, dataKey = null)
            .convertEncryptedRemoteToPlaintext(remote, listOf(key))
        val meta = SyncIndexCodec.decodeMeta(
            String(remote.get(SyncEngine.META_KEY)!!.bytes, Charsets.UTF_8)
        )
        assertEquals("none-v1", meta.encryptionConfig)
        val b = SyncReplica.inMemory("device-b")
        assertTrue(SyncEngine(b, dataKey = null).sync(remote).succeeded)
        assertEquals("日记2", textOf(b, "e2"))
        assertTrue(SyncEngine(a, dataKey = null).sync(remote).succeeded)
    }

    @Test
    fun requestCountsStaySmallForIncrementalSync() {
        val counting = CountingAdapter(MemoryAdapter())
        val a = SyncReplica.inMemory("device-a")
        val photo = "photo-bytes".toByteArray()
        val hash = a.putBlob(photo)
        repeat(3) { i -> a.upsertEntry("e$i", entry("日记$i")) }
        a.upsertEntry("e-photo", entry("带图", listOf(hash)))

        val start = System.nanoTime()
        val first = SyncEngine(a, dataKey = null).sync(counting)
        val firstMs = (System.nanoTime() - start) / 1_000_000
        assertTrue(first.succeeded)
        val firstTotal = counting.total
        println("plaintext first sync: requests=$firstTotal " +
            "(get=${counting.gets.get()} head=${counting.heads.get()} " +
            "list=${counting.lists.get()} put=${counting.puts.get()}) ${firstMs}ms")
        // 4 条日记+1 图首次同步请求数应为小常数级（旧版含全量探针约20+）
        assertTrue("first sync requests=$firstTotal", firstTotal <= 30)
        assertEquals(0, counting.heads.get())

        counting.reset()
        val idle = SyncEngine(a, dataKey = null).sync(counting)
        assertTrue(idle.succeeded)
        println("plaintext idle sync: requests=${counting.total}")
        assertTrue("idle requests=${counting.total}", counting.total <= 3)
        assertEquals(0, counting.puts.get())

        a.upsertEntry("e-new", entry("增量一条"))
        counting.reset()
        val inc = SyncEngine(a, dataKey = null).sync(counting)
        assertTrue(inc.succeeded)
        println("plaintext incremental sync: requests=${counting.total}")
        assertTrue("incremental requests=${counting.total}", counting.total <= 12)

        // 换机拉取
        val b = SyncReplica.inMemory("device-b")
        counting.reset()
        val pull = SyncEngine(b, dataKey = null).sync(counting)
        assertTrue(pull.succeeded)
        println("plaintext new-device pull: requests=${counting.total}")
        assertTrue("pull requests=${counting.total}", counting.total <= 30)
    }

    @Test
    fun previewOnlyPullsThumbnailNotOriginal() {
        val remote = MemoryAdapter()
        val a = SyncReplica.inMemory("device-a")
        val photo = "synthetic-original-photo".toByteArray()
        val thumb = byteArrayOf(-1, -40, 1, 2, 3, 4) // JPEG 魔数开头
        val hash = a.putBlob(photo)
        a.putPreview(hash, thumb)
        a.upsertEntry("e1", entry("带图日记", listOf(hash)))
        assertTrue(SyncEngine(a, dataKey = null, previewOnlyPhotos = true).sync(remote).succeeded)
        // 原图与缩略图都在网盘
        assertArrayEquals(photo, remote.get(SyncEngine.blobKey(hash, "jpg"))!!.bytes)
        assertArrayEquals(thumb, remote.get(SyncEngine.thumbKey(hash))!!.bytes)

        // 仅预览设备：只下缩略图，本地没有原图，日记文字本地保留
        val b = SyncReplica.inMemory("device-b")
        val report = SyncEngine(b, dataKey = null, previewOnlyPhotos = true)
            .sync(remote)
        assertTrue(report.succeeded)
        assertEquals("带图日记", textOf(b, "e1"))
        assertTrue(b.hasPreview(hash))
        assertArrayEquals(thumb, b.getPreview(hash))
        assertFalse(b.hasBlob(hash))
        assertNull(b.getBlob(hash))
        assertEquals(0, report.blobsDownloaded)

        // 仅预览设备编辑这篇日记：本地无原图也能推送（核远端原图）
        b.upsertEntry("e1", entry("带图日记改", listOf(hash)))
        assertTrue(
            SyncEngine(b, dataKey = null, previewOnlyPhotos = true)
                .sync(remote).succeeded
        )
        assertTrue(SyncEngine(a, dataKey = null).sync(remote).succeeded)
        assertEquals("带图日记改", textOf(a, "e1"))

        // 自动下载设备：拉取原图本体
        val c = SyncReplica.inMemory("device-c")
        assertTrue(SyncEngine(c, dataKey = null).sync(remote).succeeded)
        assertArrayEquals(photo, c.getBlob(hash))
    }

    @Test
    fun previewOnlyLegacyWithoutThumbnailFallsBackToOriginal() {
        val remote = MemoryAdapter()
        val a = SyncReplica.inMemory("device-a")
        val photo = "legacy-photo-no-thumb".toByteArray()
        val hash = a.putBlob(photo)
        a.upsertEntry("e1", entry("旧带图", listOf(hash)))
        // 旧版上传没有缩略图对象
        assertTrue(SyncEngine(a, dataKey = null).sync(remote).succeeded)
        assertNull(remote.get(SyncEngine.thumbKey(hash)))

        val b = SyncReplica.inMemory("device-b")
        val report = SyncEngine(b, dataKey = null, previewOnlyPhotos = true)
            .sync(remote)
        assertTrue(report.succeeded)
        // 回退下载原图生成预览，不丢图
        assertArrayEquals(photo, b.getBlob(hash))
        assertEquals(1, report.blobsDownloaded)
    }
}
