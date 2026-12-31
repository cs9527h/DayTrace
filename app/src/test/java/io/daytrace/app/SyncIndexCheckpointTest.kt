package io.daytrace.app

import io.daytrace.app.sync.EntryPayload
import io.daytrace.app.sync.LocalDirAdapter
import io.daytrace.app.sync.MemoryAdapter
import io.daytrace.app.sync.SyncAdapter
import io.daytrace.app.sync.SyncCrypto
import io.daytrace.app.sync.SyncEngine
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.SyncIndexCodec
import io.daytrace.app.sync.SyncKeyLifecycle
import io.daytrace.app.sync.SyncReplica
import io.daytrace.app.sync.sha256Hex
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/**
 * 第六阶段子任务 A：索引检查点压缩、游标续拉、已处理集合修剪、
 * 流式大附件。全部合成数据。
 */
class SyncIndexCheckpointTest {

    private val tempDirs = mutableListOf<File>()

    @After
    fun cleanTempDirs() {
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also { tempDirs += it }

    private fun entry(text: String, photoHashes: List<String> = emptyList()) =
        EntryPayload(
            text = text,
            epochMilli = 1_700_000_000_000L,
            zoneId = "Asia/Shanghai",
            photoHashes = photoHashes
        )

    private class Device(val replica: SyncReplica, val engine: SyncEngine) {
        constructor(deviceId: String) : this(
            SyncReplica.inMemory(deviceId),
            SyncEngine(SyncReplica.inMemory(deviceId))
        )

        fun entryText(entityId: String): String? =
            (replica.record(entityId)?.payload as? EntryPayload)?.text
    }

    private fun device(deviceId: String): Device {
        val replica = SyncReplica.inMemory(deviceId)
        return Device(replica, SyncEngine(replica))
    }

    @Test
    fun compactThenNewDevicePullsFullHistory() {
        val remote = MemoryAdapter()
        val a = device("device-a")
        repeat(6) { i -> a.replica.upsertEntry("entry-$i", entry("第 $i 篇")) }
        assertTrue(a.engine.sync(remote).succeeded)

        // 压缩前 4 条进检查点，索引头只留其后条目。
        assertEquals(4, a.engine.compactIndex(remote, throughSeq = 4L))
        val head = SyncIndexCodec.decodeIndex(
            String(remote.get(SyncEngine.INDEX_KEY)!!.bytes, StandardCharsets.UTF_8)
        )
        assertEquals(4L, head.checkpointSeq)
        assertEquals(4, head.checkpointEntryCount)
        assertEquals(2, head.entries.size)
        assertNotNullCheckpoint(remote)

        // 新设备靠检查点 + 头拿到完整历史。
        val b = device("device-b")
        val report = b.engine.sync(remote)
        assertTrue(report.succeeded)
        repeat(6) { i -> assertEquals("第 $i 篇", b.entryText("entry-$i")) }

        // 已拉取设备游标续拉：无新条目时不重复应用。
        val again = b.engine.pull(remote)
        assertTrue(again.succeeded)
        assertEquals(0, again.pulled)

        // 压缩后继续推送/拉取正常，版本关系不变。
        a.replica.upsertEntry("entry-0", entry("第 0 篇改版"))
        assertTrue(a.engine.sync(remote).succeeded)
        assertTrue(b.engine.sync(remote).succeeded)
        assertEquals("第 0 篇改版", b.entryText("entry-0"))

        // 再次压缩到最新，旧检查点对象被清理。
        assertTrue(a.engine.compactIndex(remote, throughSeq = 100L) >= 2)
        assertEquals(
            1, remote.list("index/").count { it.key.contains("checkpoint") }
        )
        val c = device("device-c")
        assertTrue(c.engine.sync(remote).succeeded)
        assertEquals("第 0 篇改版", c.entryText("entry-0"))
        assertEquals("第 5 篇", c.entryText("entry-5"))
    }

    private fun assertNotNullCheckpoint(remote: SyncAdapter) {
        assertTrue(remote.get(SyncEngine.checkpointKey(4L)) != null)
    }

    @Test
    fun processedSetsPrunedAfterCheckpointPull() {
        val remote = MemoryAdapter()
        val a = device("device-a")
        repeat(5) { i -> a.replica.upsertEntry("entry-$i", entry("第 $i 篇")) }
        assertTrue(a.engine.sync(remote).succeeded)
        assertEquals(5, a.engine.compactIndex(remote, throughSeq = 5L))

        val b = device("device-b")
        assertTrue(b.engine.sync(remote).succeeded)
        // 检查点条目已处理登记被修剪，集合不随历史增长；
        // 数据本身完整保留。
        assertTrue(b.replica.appliedChangeIds().size < 5)
        assertTrue(b.replica.seenChangeIds().size < 5)
        repeat(5) { i -> assertEquals("第 $i 篇", b.entryText("entry-$i")) }
        // 游标持久化在检查点末尾，再拉无副作用。
        val (generation, seq) = b.replica.pullCursor()
        assertTrue(generation >= 1)
        assertEquals(5L, seq)
        assertEquals(0, b.engine.pull(remote).pulled)
    }

    @Test
    fun checkpointTamperAndRollbackRejected() {
        val remote = MemoryAdapter()
        val a = device("device-a")
        repeat(4) { i -> a.replica.upsertEntry("entry-$i", entry("第 $i 篇")) }
        assertTrue(a.engine.sync(remote).succeeded)
        val b = device("device-b")
        assertTrue(b.engine.sync(remote).succeeded)
        assertEquals(4, a.engine.compactIndex(remote, throughSeq = 4L))
        assertTrue(b.engine.sync(remote).succeeded)

        // 篡改检查点对象：摘要与索引头登记不符，拉取暂停不跟随。
        val checkpointKey = SyncEngine.checkpointKey(4L)
        val original = remote.get(checkpointKey)!!.bytes
        val tampered = original.copyOf().also {
            it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte()
        }
        remote.putConditional(checkpointKey, tampered, sha256Hex(original))
        val report = b.engine.pull(remote)
        assertTrue(report.failures > 0)
        assertEquals("第 0 篇", b.entryText("entry-0"))
    }

    @Test
    fun tombstoneInCheckpointStillBlocksResurrection() {
        val remote = MemoryAdapter()
        val a = device("device-a")
        val b = device("device-b")
        a.replica.upsertEntry("entry-1", entry("将被删除"))
        assertTrue(a.engine.sync(remote).succeeded)
        assertTrue(b.engine.sync(remote).succeeded)
        a.replica.localDelete(
            "entry-1", io.daytrace.app.sync.EntityKind.ENTRY
        )
        assertTrue(a.engine.sync(remote).succeeded)
        assertTrue(b.engine.sync(remote).succeeded)
        assertTrue(b.replica.record("entry-1")!!.isTombstone)

        // 全部历史压缩进检查点后新设备仍看到墓碑，不复活。
        a.engine.compactIndex(remote, throughSeq = 100L)
        val c = device("device-c")
        assertTrue(c.engine.sync(remote).succeeded)
        assertTrue(c.replica.record("entry-1")!!.isTombstone)
        assertNull(c.entryText("entry-1"))
    }

    @Test
    fun streamingLargeBlobEncryptedRoundTrip() {
        val remoteDir = tempDir("stream-remote")
        val remote = LocalDirAdapter(remoteDir)
        val dataKey = SyncCrypto.generateDataKey()
        val aDir = tempDir("stream-a")
        val bDir = tempDir("stream-b")
        val aReplica = SyncReplica.open(aDir, "device-a")
        val bReplica = SyncReplica.open(bDir, "device-b")
        val aEngine = SyncEngine(aReplica, dataKey = dataKey)
        val bEngine = SyncEngine(bReplica, dataKey = dataKey)

        // 3MiB 附件：超过分片阈值，走分片容器 + 流式传输。
        val photo = ByteArray(3 * 1024 * 1024 + 17) { (it % 251).toByte() }
        val hash = aReplica.putBlobStream(photo.inputStream(), sha256Hex(photo))
        assertEquals(sha256Hex(photo), hash)
        assertEquals(photo.size.toLong(), aReplica.blobSize(hash))
        aReplica.upsertEntry("entry-1", entry("大附件", listOf(hash)))
        val pushReport = aEngine.sync(remote)
        assertTrue(pushReport.succeeded)
        assertEquals(1, pushReport.blobsUploaded)

        // 远端附件对象是分片容器，且不含明文哈希键。
        val blobKeys = remote.list("blobs/").map { it.key }
        assertEquals(1, blobKeys.size)
        assertFalse(blobKeys.single().contains(hash))
        val containerHead = remote.openStream(blobKeys.single())!!.use {
            it.readNBytes(4)
        }
        assertTrue(SyncKeyLifecycle.isChunkedContainer(containerHead))

        val pullReport = bEngine.sync(remote)
        assertTrue(pullReport.succeeded)
        assertEquals(1, pullReport.blobsDownloaded)
        assertArrayEquals(photo, bReplica.getBlob(hash))
        assertEquals(
            "大附件",
            (bReplica.record("entry-1")!!.payload as EntryPayload).text
        )

        // 流式存入哈希不符拒绝且不留半成品。
        val wrongHash = sha256Hex("other".toByteArray())
        assertThrows(SyncException.Integrity::class.java) {
            bReplica.putBlobStream(photo.inputStream(), wrongHash)
        }
        assertFalse(bReplica.hasBlob(wrongHash))
    }

    @Test
    fun chunkedBlobTamperRejectedOnPull() {
        val remote = MemoryAdapter()
        val dataKey = SyncCrypto.generateDataKey()
        val aReplica = SyncReplica.inMemory("device-a")
        val aEngine = SyncEngine(aReplica, dataKey = dataKey)
        val photo = ByteArray(2 * 1024 * 1024 + 5) { (it % 239).toByte() }
        val hash = aReplica.putBlob(photo)
        aReplica.upsertEntry("entry-1", entry("大附件", listOf(hash)))
        assertTrue(aEngine.sync(remote).succeeded)

        // 篡改分片容器中部：拉取认证失败，附件不入本地、变更不应用。
        val blobKey = remote.list("blobs/").single().key
        val original = remote.get(blobKey)!!.bytes
        assertTrue(SyncKeyLifecycle.isChunkedContainer(original))
        val tampered = original.copyOf().also {
            it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte()
        }
        remote.putConditional(blobKey, tampered, sha256Hex(original))

        val bReplica = SyncReplica.inMemory("device-b")
        val bEngine = SyncEngine(bReplica, dataKey = dataKey)
        val report = bEngine.pull(remote)
        assertTrue(report.failures > 0)
        assertFalse(bReplica.hasBlob(hash))
        assertNull(bReplica.record("entry-1"))
    }

    @Test
    fun reencryptAfterCompactKeepsOtherDevicePulling() {
        val remote = MemoryAdapter()
        val oldKey = SyncCrypto.generateDataKey()
        val newKey = SyncCrypto.generateDataKey()
        val aReplica = SyncReplica.inMemory("device-a")
        val bReplica = SyncReplica.inMemory("device-b")
        val aOld = SyncEngine(aReplica, dataKey = oldKey)
        val bOld = SyncEngine(bReplica, dataKey = oldKey)
        repeat(4) { i -> aReplica.upsertEntry("entry-$i", entry("第 $i 篇")) }
        assertTrue(aOld.sync(remote).succeeded)
        assertTrue(bOld.sync(remote).succeeded)
        assertEquals(4, aOld.compactIndex(remote, throughSeq = 4L))
        assertTrue(bOld.sync(remote).succeeded)

        // A 轮换并重加密（含检查点条目摘要更新）后，B 持新密钥
        // + 上一世代回退、锚点仍是旧世代，应能拉取不误报回滚。
        val aNew = SyncEngine(
            aReplica, dataKey = newKey, previousDataKey = oldKey, keyEpoch = 2L
        )
        aNew.reencryptRemote(remote)
        aReplica.upsertEntry("entry-4", entry("轮换后新篇"))
        assertTrue(aNew.sync(remote).succeeded)
        val bNew = SyncEngine(
            bReplica, dataKey = newKey, previousDataKey = oldKey, keyEpoch = 2L
        )
        val report = bNew.sync(remote)
        assertTrue(report.succeeded)
        assertEquals(
            "轮换后新篇",
            (bReplica.record("entry-4")!!.payload as EntryPayload).text
        )
        assertEquals(
            "第 0 篇",
            (bReplica.record("entry-0")!!.payload as EntryPayload).text
        )
    }
}
