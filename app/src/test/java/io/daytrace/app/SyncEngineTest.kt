package io.daytrace.app

import io.daytrace.app.sync.AppearancePayload
import io.daytrace.app.sync.ApplyOutcome
import io.daytrace.app.sync.Capabilities
import io.daytrace.app.sync.EntityKind
import io.daytrace.app.sync.EntryPayload
import io.daytrace.app.sync.FaultAdapter
import io.daytrace.app.sync.LocalDirAdapter
import io.daytrace.app.sync.MemoryAdapter
import io.daytrace.app.sync.StampPayload
import io.daytrace.app.sync.SyncAdapter
import io.daytrace.app.sync.SyncCrypto
import io.daytrace.app.sync.SyncEngine
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.SyncReplica
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

/**
 * 同步引擎 JVM 单测：全部使用合成数据与内存/临时目录适配器，不触真实日记。
 * 覆盖双机同步、冲突、故障恢复、幂等、乱序、损坏隔离、墓碑回收、
 * 能力门禁、加密钩子 AAD 绑定与固定种子随机收敛。
 */
class SyncEngineTest {

    private val tempDirs = mutableListOf<File>()

    @After
    fun cleanTempDirs() {
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also { tempDirs += it }

    /** 一台模拟设备：本地副本 + 引擎。 */
    private class Device(
        val replica: SyncReplica,
        val engine: SyncEngine = SyncEngine(replica)
    ) {
        constructor(deviceId: String) : this(SyncReplica.inMemory(deviceId))

        fun sync(adapter: SyncAdapter) = engine.sync(adapter)
        fun entryText(entityId: String): String? =
            (replica.record(entityId)?.payload as? EntryPayload)?.text
    }

    private fun entry(
        text: String,
        photoHashes: List<String> = emptyList(),
        epochMilli: Long = 1_700_000_000_000L
    ) = EntryPayload(
        text = text,
        epochMilli = epochMilli,
        zoneId = "Asia/Shanghai",
        photoHashes = photoHashes
    )

    /** 两台设备各同步两轮，确保推送与拉取都传播到位。 */
    private fun syncBoth(a: Device, b: Device, adapter: SyncAdapter) {
        a.sync(adapter); b.sync(adapter); a.sync(adapter); b.sync(adapter)
    }

    private fun assertConverged(vararg devices: Device) {
        val snapshots = devices.map { device ->
            device.replica.records().associate { it.entityId to (it.payload to it.vector) }
        }
        snapshots.forEach { assertEquals(snapshots.first(), it) }
        devices.forEach {
            assertFalse("不应残留冲突", it.replica.hasConflicts())
            assertTrue("outbox 应为空", it.replica.pendingChanges().isEmpty())
        }
    }

    // ---- 基本同步 ----

    @Test
    fun firstSyncTwoDevicesConvergeWithPhoto() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        val photo = "synthetic-photo-bytes".toByteArray()
        val hash = a.replica.putBlob(photo)
        a.replica.upsertEntry("entry-1", entry("第一篇", listOf(hash)))
        a.replica.upsertEntry("entry-2", entry("第二篇"))

        val pushReport = a.sync(remote)
        assertEquals(2, pushReport.pushed)
        assertEquals(1, pushReport.blobsUploaded)
        assertTrue(pushReport.succeeded)
        assertTrue(a.replica.pendingChanges().isEmpty())

        val pullReport = b.sync(remote)
        assertEquals(2, pullReport.pulled)
        assertEquals(1, pullReport.blobsDownloaded)
        assertEquals("第一篇", b.entryText("entry-1"))
        assertEquals("第二篇", b.entryText("entry-2"))
        assertArrayEquals(photo, b.replica.getBlob(hash))
        assertConverged(a, b)
    }

    @Test
    fun incrementalSyncOnlyTransfersNewChanges() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        a.replica.upsertEntry("entry-1", entry("原文"))
        a.replica.upsertEntry("entry-2", entry("不动"))
        syncBoth(a, b, remote)
        val untouchedVector = b.replica.record("entry-2")!!.vector

        a.replica.upsertEntry("entry-1", entry("改后"))
        a.replica.upsertEntry("entry-3", entry("新增"))
        a.sync(remote)
        val report = b.sync(remote)

        assertEquals(0, report.pushed)
        assertEquals(2, report.pulled)
        assertEquals("改后", b.entryText("entry-1"))
        assertEquals("新增", b.entryText("entry-3"))
        assertEquals(untouchedVector, b.replica.record("entry-2")!!.vector)
        assertConverged(a, b)
    }

    // ---- 冲突 ----

    @Test
    fun concurrentEditsKeepBothVersionsThenResolveConverges() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        a.replica.upsertEntry("entry-1", entry("共同原文"))
        syncBoth(a, b, remote)

        // 双机离线并发编辑同一条目。
        a.replica.upsertEntry("entry-1", entry("甲的修改"))
        b.replica.upsertEntry("entry-1", entry("乙的修改"))
        a.sync(remote)
        val bReport = b.sync(remote)
        assertEquals(1, bReport.conflicts)
        a.sync(remote)

        for (device in listOf(a, b)) {
            val conflict = device.replica.conflict("entry-1")
            assertNotNull("双机都应看到冲突", conflict)
            val texts = conflict!!.versions.map { (it.payload as EntryPayload).text }.toSet()
            assertEquals(setOf("甲的修改", "乙的修改"), texts)
        }

        a.replica.resolveConflict("entry-1", entry("合并后的文字"))
        syncBoth(a, b, remote)
        assertEquals("合并后的文字", b.entryText("entry-1"))
        assertConverged(a, b)
    }

    @Test
    fun editVersusDeleteKeepsEditAndPausesDeletion() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        a.replica.upsertEntry("entry-1", entry("原文"))
        syncBoth(a, b, remote)

        a.replica.localDelete("entry-1", EntityKind.ENTRY)
        b.replica.upsertEntry("entry-1", entry("乙还在改"))
        syncBoth(a, b, remote)

        for (device in listOf(a, b)) {
            val conflict = device.replica.conflict("entry-1")
            assertNotNull(conflict)
            assertTrue("冲突应包含墓碑版本", conflict!!.involvesTombstone)
            // 删除被暂停：主版本呈现修改一方，文字不丢。
            assertEquals("乙还在改", device.entryText("entry-1"))
        }

        // 用户确认删除后双机收敛为墓碑。
        b.replica.resolveConflict("entry-1", null)
        syncBoth(a, b, remote)
        assertTrue(a.replica.record("entry-1")!!.isTombstone)
        assertTrue(b.replica.record("entry-1")!!.isTombstone)
        assertConverged(a, b)
    }

    @Test
    fun wallClockSkewNeverDecidesWinner() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        val farFuture = 4_102_444_800_000L // 2100 年
        val farPast = 0L
        a.replica.upsertEntry("entry-1", entry("原文"), wallTimeEpochMilli = farPast)
        syncBoth(a, b, remote)

        // 并发编辑：墙钟大的一方不自动胜出，仍进冲突保留双版本。
        a.replica.upsertEntry("entry-1", entry("时钟超前方的修改"), wallTimeEpochMilli = farFuture)
        b.replica.upsertEntry("entry-1", entry("时钟落后方的修改"), wallTimeEpochMilli = farPast)
        syncBoth(a, b, remote)
        for (device in listOf(a, b)) {
            val texts = device.replica.conflict("entry-1")!!.versions
                .map { (it.payload as EntryPayload).text }.toSet()
            assertEquals(setOf("时钟超前方的修改", "时钟落后方的修改"), texts)
        }

        // 因果上更新的编辑即使墙钟远早于对方，也应被接受（支配关系决定）。
        b.replica.resolveConflict("entry-1", entry("乙解决冲突"), wallTimeEpochMilli = farPast)
        syncBoth(a, b, remote)
        assertEquals("乙解决冲突", a.entryText("entry-1"))
        assertConverged(a, b)
    }

    @Test
    fun stampConflictKeepsBothStamps() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        a.replica.upsertStamp(StampPayload("2026-12-31", "sunny"))
        b.replica.upsertStamp(StampPayload("2026-12-31", "rainy"))
        syncBoth(a, b, remote)

        for (device in listOf(a, b)) {
            val conflict = device.replica.conflict("2026-12-31")
            assertNotNull(conflict)
            val stampIds = conflict!!.versions
                .map { (it.payload as StampPayload).stampId }.toSet()
            assertEquals(setOf("sunny", "rainy"), stampIds)
        }

        val chosen = a.replica.conflict("2026-12-31")!!.versions
            .first { (it.payload as StampPayload).stampId == "rainy" }
        a.replica.resolveConflictWith("2026-12-31", chosen)
        syncBoth(a, b, remote)
        assertEquals(
            "rainy",
            (b.replica.record("2026-12-31")!!.payload as StampPayload).stampId
        )
        assertConverged(a, b)
    }

    @Test
    fun appearanceSyncsBothWays() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        a.replica.upsertAppearance(
            AppearancePayload(mapOf("theme" to "green", "fontScale" to "1.1"))
        )
        syncBoth(a, b, remote)
        assertEquals(
            mapOf("theme" to "green", "fontScale" to "1.1"),
            (b.replica.record(SyncReplica.APPEARANCE_ENTITY_ID)!!.payload
                as AppearancePayload).values
        )

        // 乙因果上更新外观，同步回甲。
        b.replica.upsertAppearance(AppearancePayload(mapOf("theme" to "orange")))
        syncBoth(a, b, remote)
        assertEquals(
            mapOf("theme" to "orange"),
            (a.replica.record(SyncReplica.APPEARANCE_ENTITY_ID)!!.payload
                as AppearancePayload).values
        )
        assertConverged(a, b)
    }

    // ---- 故障、幂等、乱序、损坏 ----

    @Test
    fun offlineFailureRetainsQueueAndRetrySucceeds() {
        val remote = MemoryAdapter()
        val faulty = FaultAdapter(remote)
        val a = Device("device-a")
        val b = Device("device-b")
        a.replica.upsertEntry("entry-1", entry("断网期间写的"))
        val queuedId = a.replica.pendingChanges().single().changeId

        // 推送与拉取各失败一次，模拟断网。
        faulty.failNext(2)
        val failed = a.sync(faulty)
        assertEquals(2, failed.failures)
        assertFalse(failed.succeeded)
        assertEquals(
            listOf(queuedId),
            a.replica.pendingChanges().map { it.changeId }
        )

        // 恢复后重试重放同一变更，乙能收到。
        val retried = a.sync(faulty)
        assertTrue(retried.succeeded)
        assertEquals(1, retried.pushed)
        assertTrue(a.replica.pendingChanges().isEmpty())
        b.sync(remote)
        assertEquals("断网期间写的", b.entryText("entry-1"))
        assertConverged(a, b)
    }

    @Test
    fun duplicateDeliveryIsIdempotent() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        a.replica.upsertEntry("entry-1", entry("只应应用一次"))
        val change = a.replica.pendingChanges().single()
        a.sync(remote)

        // 直接重复投递同一变更对象。
        assertEquals(ApplyOutcome.APPLIED, b.replica.applyRemote(change))
        val before = b.replica.record("entry-1")
        assertEquals(ApplyOutcome.DUPLICATE, b.replica.applyRemote(change))
        assertEquals(before, b.replica.record("entry-1"))

        // 引擎重复拉取只跳过、不重复应用。
        val report = b.sync(remote)
        assertEquals(0, report.pulled)
        assertTrue(report.duplicatesSkipped >= 1)
        assertEquals("只应应用一次", b.entryText("entry-1"))
        assertConverged(a, b)
    }

    @Test
    fun outOfOrderChangesConvergeByVector() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val changes = mutableListOf<io.daytrace.app.sync.SyncChange>()
        for (version in 1..3) {
            a.replica.upsertEntry("entry-1", entry("第 $version 版"))
            changes += a.replica.pendingChanges()
            a.engine.push(remote)
        }

        // 逆序投递：最新版先到，旧版随后应判过时而非覆盖。
        val c = Device("device-c")
        assertEquals(ApplyOutcome.APPLIED, c.replica.applyRemote(changes[2]))
        assertEquals(ApplyOutcome.STALE, c.replica.applyRemote(changes[0]))
        assertEquals(ApplyOutcome.STALE, c.replica.applyRemote(changes[1]))
        assertEquals("第 3 版", c.entryText("entry-1"))
    }

    @Test
    fun corruptedChangeIsIsolatedAndRetried() {
        val remote = MemoryAdapter()
        val faulty = FaultAdapter(remote)
        val a = Device("device-a")
        val b = Device("device-b")
        a.replica.upsertEntry("entry-1", entry("完好原文"))
        a.sync(remote)

        faulty.corruptNext(1)
        val report = b.engine.pull(faulty)
        assertEquals(1, report.failures)
        assertEquals(0, report.pulled)
        // 损坏对象不应用、不推进游标，本地保持原样。
        assertNull(b.replica.record("entry-1"))
        assertTrue(b.replica.seenChangeIds().isEmpty())

        val retried = b.engine.pull(faulty)
        assertTrue(retried.succeeded)
        assertEquals("完好原文", b.entryText("entry-1"))
    }

    @Test
    fun corruptedBlobIsIsolatedAndChangeNotApplied() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        val photo = "synthetic-photo".toByteArray()
        val hash = a.replica.putBlob(photo)
        a.replica.upsertEntry("entry-1", entry("带图条目", listOf(hash)))
        a.sync(remote)

        // 远端附件本体被替换为垃圾字节。
        val blobKey = SyncEngine.blobKey(hash, "jpg")
        assertTrue(remote.delete(blobKey))
        assertTrue(remote.putIfAbsent(blobKey, "garbage".toByteArray()))

        val report = b.sync(remote)
        assertEquals(1, report.failures)
        assertNull("附件损坏时变更不得应用", b.replica.record("entry-1"))
        assertFalse(b.replica.hasBlob(hash))

        // 远端修复后重试成功。
        assertTrue(remote.delete(blobKey))
        assertTrue(remote.putIfAbsent(blobKey, photo))
        val retried = b.sync(remote)
        assertTrue(retried.succeeded)
        assertEquals("带图条目", b.entryText("entry-1"))
        assertArrayEquals(photo, b.replica.getBlob(hash))
    }

    /** 只让 changes/ 对象的首次 putIfAbsent 失败，模拟附件已传、变更上传中断。 */
    private class FailFirstChangePutAdapter(
        private val delegate: SyncAdapter
    ) : SyncAdapter by delegate {
        private var armed = true
        override fun putIfAbsent(key: String, bytes: ByteArray): Boolean {
            if (armed && key.startsWith(SyncEngine.CHANGE_PREFIX)) {
                armed = false
                throw SyncException.Transient("模拟上传中断")
            }
            return delegate.putIfAbsent(key, bytes)
        }
    }

    @Test
    fun uploadInterruptionKeepsOutboxAndRetryDeduplicatesBlob() {
        val remote = MemoryAdapter()
        val interrupting = FailFirstChangePutAdapter(remote)
        val a = Device("device-a")
        val b = Device("device-b")
        val hash = a.replica.putBlob("synthetic-photo".toByteArray())
        a.replica.upsertEntry("entry-1", entry("带图条目", listOf(hash)))
        val queuedId = a.replica.pendingChanges().single().changeId

        val failed = a.engine.push(interrupting)
        assertEquals(1, failed.failures)
        assertEquals(0, failed.pushed)
        assertEquals(1, failed.blobsUploaded)
        // 变更保留在 outbox，ID 不变。
        assertEquals(listOf(queuedId), a.replica.pendingChanges().map { it.changeId })

        // 重试：附件已在远端，去重跳过本体，只补传变更。
        val retried = a.engine.push(interrupting)
        assertTrue(retried.succeeded)
        assertEquals(1, retried.pushed)
        assertEquals(0, retried.blobsUploaded)
        assertTrue(a.replica.pendingChanges().isEmpty())

        b.sync(remote)
        assertEquals("带图条目", b.entryText("entry-1"))
        assertConverged(a, b)
    }

    // ---- 附件去重与墓碑 ----

    @Test
    fun samePhotoHashStoredOnceAcrossEntriesAndDevices() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        val photo = "same-synthetic-photo".toByteArray()
        val hash = a.replica.putBlob(photo)
        a.replica.upsertEntry("entry-1", entry("甲一", listOf(hash)))
        a.replica.upsertEntry("entry-2", entry("甲二", listOf(hash)))
        val aReport = a.sync(remote)
        assertEquals(1, aReport.blobsUploaded)

        // 乙独立引用同一张照片：推送时远端已有本体，不重复上传。
        assertEquals(hash, b.replica.putBlob(photo))
        b.replica.upsertEntry("entry-3", entry("乙一", listOf(hash)))
        val bReport = b.sync(remote)
        assertEquals(0, bReport.blobsUploaded)

        assertEquals(1, remote.list(SyncEngine.BLOB_PREFIX).size)
        syncBoth(a, b, remote)
        assertConverged(a, b)
    }

    @Test
    fun tombstoneCollectionRequiresAllAcksAndRetention() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        a.replica.upsertEntry("entry-1", entry("待删除"), wallTimeEpochMilli = 1_000L)
        val createChange = a.replica.pendingChanges().single()
        syncBoth(a, b, remote)

        val deletedAt = 10_000L
        val retention = 5_000L
        a.replica.localDelete("entry-1", EntityKind.ENTRY, wallTimeEpochMilli = deletedAt)
        syncBoth(a, b, remote)
        assertTrue(b.replica.record("entry-1")!!.isTombstone)

        val known = setOf("device-a", "device-b")
        // 乙只确认了自己；保留期未过与全员确认未满，任一不满足都不可回收。
        assertFalse(
            b.replica.canCollectTombstone("entry-1", known, deletedAt + retention - 1, retention)
        )
        assertFalse(
            "保留期已过但甲未确认，仍不可回收",
            b.replica.canCollectTombstone("entry-1", known, deletedAt + retention, retention)
        )
        b.replica.markTombstoneAcknowledged("entry-1", "device-a")
        assertFalse(
            "全员已确认但保留期未过，仍不可回收",
            b.replica.canCollectTombstone("entry-1", known, deletedAt + retention - 1, retention)
        )
        assertTrue(
            b.replica.canCollectTombstone("entry-1", known, deletedAt + retention, retention)
        )

        assertEquals(
            listOf("entry-1"),
            b.replica.collectTombstones(known, deletedAt + retention, retention)
        )
        assertNull(b.replica.record("entry-1"))
        // 回收后旧变更重投仍判重复，已删记录不复活。
        assertEquals(ApplyOutcome.DUPLICATE, b.replica.applyRemote(createChange))
        assertNull(b.replica.record("entry-1"))
    }

    // ---- 适配器与持久化 ----

    @Test
    fun localDirAdapterTwoDevicesConverge() {
        val root = tempDir("daytrace-sync-remote")
        val a = Device("device-a")
        val b = Device("device-b")
        val hash = a.replica.putBlob("synthetic-photo".toByteArray())
        a.replica.upsertEntry("entry-1", entry("本地目录同步", listOf(hash)))
        a.replica.upsertStamp(StampPayload("2026-12-31", "sunny"))
        a.replica.upsertAppearance(AppearancePayload(mapOf("theme" to "green")))

        // 双机各用一个适配器实例指向同一目录，模拟本地文件夹渠道。
        a.sync(LocalDirAdapter(root))
        b.sync(LocalDirAdapter(root))
        assertEquals("本地目录同步", b.entryText("entry-1"))
        assertTrue(b.replica.hasBlob(hash))
        assertTrue(File(root, SyncEngine.blobKey(hash, "jpg")).isFile)
        assertTrue(
            File(root, SyncEngine.CHANGE_PREFIX).listFiles()!!.isNotEmpty()
        )

        b.replica.upsertEntry("entry-1", entry("乙改过"))
        b.sync(LocalDirAdapter(root))
        a.sync(LocalDirAdapter(root))
        assertEquals("乙改过", a.entryText("entry-1"))
        assertConverged(a, b)
    }

    @Test
    fun persistenceReopenRetainsQueueRecordsAndBlobs() {
        val dir = tempDir("daytrace-replica")
        val first = SyncReplica.open(dir, "device-a")
        val photo = "synthetic-photo".toByteArray()
        val hash = first.putBlob(photo)
        first.upsertEntry("entry-1", entry("重启前写的", listOf(hash)))
        first.upsertStamp(StampPayload("2026-12-31", "sunny"))
        val queuedIds = first.pendingChanges().map { it.changeId }

        // 模拟进程重启：同目录重开，设备 ID、队列、记录、附件都保留。
        val reopened = SyncReplica.open(dir)
        assertEquals("device-a", reopened.deviceId)
        assertEquals(queuedIds, reopened.pendingChanges().map { it.changeId })
        assertEquals(
            "重启前写的",
            (reopened.record("entry-1")!!.payload as EntryPayload).text
        )
        assertArrayEquals(photo, reopened.getBlob(hash))

        // 重开后队列仍可正常推送，另一台设备能收到。
        val remote = MemoryAdapter()
        val a = Device(reopened)
        val b = Device("device-b")
        a.sync(remote)
        b.sync(remote)
        assertEquals("重启前写的", b.entryText("entry-1"))
        assertTrue(SyncReplica.open(dir).pendingChanges().isEmpty())
    }

    // ---- 能力门禁 ----

    @Test
    fun insufficientCapabilitiesRejectMultiDeviceWrite() {
        val variants = listOf(
            Capabilities(conditionalWrite = false, consistentList = true, atomicWrite = true),
            Capabilities(conditionalWrite = true, consistentList = false, atomicWrite = true),
            Capabilities(conditionalWrite = true, consistentList = true, atomicWrite = false)
        )
        for (capabilities in variants) {
            val remote = MemoryAdapter(capabilities)
            val a = Device("device-a")
            a.replica.upsertEntry("entry-1", entry("不应被写出"))
            assertThrows(SyncException.Capability::class.java) { a.sync(remote) }
            assertEquals(
                io.daytrace.app.sync.SyncState.BLOCKED, a.engine.state
            )
            assertTrue("拒绝时不得写任何对象", remote.list("").isEmpty())
            assertEquals(1, a.replica.pendingChanges().size)
            // 只读拉取不受写能力门禁限制。
            assertTrue(a.engine.pull(remote).succeeded)
        }
    }

    // ---- 加密钩子（对象键 AAD 绑定） ----

    private fun encryptedDevice(deviceId: String, dataKey: ByteArray): Device {
        val replica = SyncReplica.inMemory(deviceId)
        // 正式加密模式：dataKey 参数（附件键 HMAC 标识、索引整体加密）。
        return Device(replica, SyncEngine(replica, dataKey = dataKey))
    }

    @Test
    fun encryptedSyncRoundTripsAndRemoteHoldsNoPlaintext() {
        val remote = MemoryAdapter()
        val dataKey = SyncCrypto.generateDataKey()
        val a = encryptedDevice("device-a", dataKey)
        val b = encryptedDevice("device-b", dataKey)
        val marker = "PLAINTEXT-MARKER-synthetic"
        val photo = marker.toByteArray()
        val hash = a.replica.putBlob(photo)
        a.replica.upsertEntry("entry-1", entry("加密条目", listOf(hash)))
        a.sync(remote)

        val blobKeys = remote.list(SyncEngine.BLOB_PREFIX).map { it.key }
        assertEquals(1, blobKeys.size)
        assertFalse("加密附件键不得暴露明文哈希", blobKeys.single().contains(hash))
        val remoteBlob = remote.get(blobKeys.single())!!.bytes
        assertFalse(
            "远端附件不得含明文",
            String(remoteBlob, Charsets.ISO_8859_1).contains(marker)
        )
        assertFalse(
            "远端附件不得含明文哈希",
            String(remoteBlob, Charsets.ISO_8859_1).contains(hash)
        )
        b.sync(remote)
        assertEquals("加密条目", b.entryText("entry-1"))
        assertArrayEquals(photo, b.replica.getBlob(hash))
        assertConverged(a, b)
    }

    @Test
    fun swappedCiphertextsFailAadAuthentication() {
        val remote = MemoryAdapter()
        val dataKey = SyncCrypto.generateDataKey()
        val a = encryptedDevice("device-a", dataKey)
        a.replica.upsertEntry("entry-1", entry("甲条目"))
        a.replica.upsertEntry("entry-2", entry("乙条目"))
        a.sync(remote)

        // 渠道方把两个变更对象的密文互换位置：AAD 绑定对象键，认证必然失败。
        val metas = remote.list(SyncEngine.CHANGE_PREFIX)
        assertEquals(2, metas.size)
        val first = remote.get(metas[0].key)!!.bytes
        val second = remote.get(metas[1].key)!!.bytes
        remote.delete(metas[0].key); remote.delete(metas[1].key)
        remote.putIfAbsent(metas[0].key, second)
        remote.putIfAbsent(metas[1].key, first)

        val b = encryptedDevice("device-b", dataKey)
        val failed = b.sync(remote)
        assertTrue("认证失败应计入失败而非穿透引擎", failed.failures > 0)
        assertTrue("认证失败不得应用任何变更", b.replica.records().isEmpty())

        // 恢复原位后同一引擎可重试同步（状态已复位，不砖）。
        remote.delete(metas[0].key); remote.delete(metas[1].key)
        remote.putIfAbsent(metas[0].key, first)
        remote.putIfAbsent(metas[1].key, second)
        b.sync(remote)
        assertEquals("甲条目", b.entryText("entry-1"))
        assertEquals("乙条目", b.entryText("entry-2"))
    }

    @Test
    fun wrongDataKeyCannotPullEncryptedChanges() {
        val remote = MemoryAdapter()
        val dataKey = SyncCrypto.generateDataKey()
        val a = encryptedDevice("device-a", dataKey)
        a.replica.upsertEntry("entry-1", entry("加密条目"))
        a.sync(remote)

        val intruder = encryptedDevice("device-x", SyncCrypto.generateDataKey())
        assertTrue(intruder.sync(remote).failures > 0)
        assertTrue(intruder.replica.records().isEmpty())
        assertTrue(intruder.replica.seenChangeIds().isEmpty())
    }

    // ---- 随机多设备收敛 ----

    @Test
    fun randomMultiDeviceOperationsConverge() {
        val remote = MemoryAdapter()
        val devices = listOf(Device("device-a"), Device("device-b"), Device("device-c"))
        val random = Random(20261231)
        val entryIds = (1..6).map { "entry-$it" }
        val stampDates = listOf("2026-12-30", "2026-12-31", "2027-01-01")
        val stampIds = listOf("sunny", "rainy", "travel", "study")
        var counter = 0

        repeat(300) {
            val device = devices[random.nextInt(devices.size)]
            // 各设备墙钟带固定偏差，验证偏差不影响收敛。
            val wall = 1_700_000_000_000L +
                devices.indexOf(device) * 86_400_000L + counter
            when (random.nextInt(10)) {
                in 0..4 -> device.replica.upsertEntry(
                    entryIds[random.nextInt(entryIds.size)],
                    entry("随机文字 ${counter++}"),
                    wallTimeEpochMilli = wall
                )
                5 -> device.replica.localDelete(
                    entryIds[random.nextInt(entryIds.size)],
                    EntityKind.ENTRY,
                    wallTimeEpochMilli = wall
                )
                6 -> {
                    val date = stampDates[random.nextInt(stampDates.size)]
                    device.replica.upsertStamp(
                        StampPayload(date, stampIds[random.nextInt(stampIds.size)]),
                        wallTimeEpochMilli = wall
                    )
                }
                7 -> device.replica.upsertAppearance(
                    AppearancePayload(mapOf("theme" to "theme-${counter++ % 3}")),
                    wallTimeEpochMilli = wall
                )
                else -> device.sync(remote)
            }
        }

        // 全员同步后逐个解决残留冲突（选第一个非墓碑版本，全墓碑则确认删除），
        // 解决变更支配全部分支，传播后各方收敛。
        fun syncAll() = repeat(3) { devices.forEach { it.sync(remote) } }
        syncAll()
        var rounds = 0
        while (devices.any { it.replica.hasConflicts() }) {
            if (++rounds > 50) fail("冲突解决超过 50 轮仍未收敛")
            val device = devices.first { it.replica.hasConflicts() }
            for (conflict in device.replica.conflicts()) {
                val chosen = conflict.versions.firstOrNull { !it.isTombstone }
                device.replica.resolveConflict(conflict.entityId, chosen?.payload)
            }
            syncAll()
        }
        assertConverged(*devices.toTypedArray())
    }
}
