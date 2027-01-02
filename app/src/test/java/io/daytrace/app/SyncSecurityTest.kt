package io.daytrace.app

import io.daytrace.app.sync.ApplyOutcome
import io.daytrace.app.sync.EntryPayload
import io.daytrace.app.sync.EntityKind
import io.daytrace.app.sync.FaultAdapter
import io.daytrace.app.sync.MemoryAdapter
import io.daytrace.app.sync.SyncAdapter
import io.daytrace.app.sync.SyncCodec
import io.daytrace.app.sync.SyncCrypto
import io.daytrace.app.sync.SyncEngine
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.SyncIndexCodec
import io.daytrace.app.sync.SyncReplica
import io.daytrace.app.sync.sha256Hex
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/**
 * 第五阶段第 1 批同步核心安全整改专项测试：全部合成数据。
 * 覆盖加密附件密钥化标识、幂等校验、增量索引与防回滚、
 * 冲突/墓碑多机复查、远端回收门禁。
 */
class SyncSecurityTest {

    private val tempDirs = mutableListOf<File>()

    @After
    fun cleanTempDirs() {
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also { tempDirs += it }

    private class Device(
        val replica: SyncReplica,
        val engine: SyncEngine = SyncEngine(replica)
    ) {
        constructor(deviceId: String) : this(SyncReplica.inMemory(deviceId))

        fun sync(adapter: SyncAdapter) = engine.sync(adapter)
        fun entryText(entityId: String): String? =
            (replica.record(entityId)?.payload as? EntryPayload)?.text
    }

    /** 加密设备：副本与引擎必须共用同一副本实例。 */
    private fun encryptedDevice(deviceId: String, dataKey: ByteArray): Device {
        val replica = SyncReplica.inMemory(deviceId)
        return Device(replica, SyncEngine(replica, dataKey = dataKey))
    }

    private fun entry(
        text: String,
        photoHashes: List<String> = emptyList()
    ) = EntryPayload(
        text = text,
        epochMilli = 1_700_000_000_000L,
        zoneId = "Asia/Shanghai",
        photoHashes = photoHashes
    )

    private fun syncAll(adapter: SyncAdapter, vararg devices: Device) {
        repeat(3) { devices.forEach { it.sync(adapter) } }
    }

    private fun objectCount(adapter: SyncAdapter): Int = adapter.list("").size

    // ---- 1. 加密附件密钥化标识 ----

    @Test
    fun encryptedRemoteKeysAndMetadataHidePlaintextHash() {
        val remote = MemoryAdapter()
        val dataKey = SyncCrypto.generateDataKey()
        val a = encryptedDevice("device-a", dataKey)
        val b = encryptedDevice("device-b", dataKey)
        val marker = "PLAINTEXT-MARKER-synthetic"
        val photo = marker.toByteArray()
        val hash = a.replica.putBlob(photo)
        a.replica.upsertEntry("entry-1", entry("加密带图", listOf(hash)))
        assertTrue(a.sync(remote).succeeded)

        // 全部远端键与对象字节都不含明文哈希与明文标记。
        for (meta in remote.list("")) {
            assertFalse("键不得含明文哈希: ${meta.key}", meta.key.contains(hash))
            val bytes = String(remote.get(meta.key)!!.bytes, Charsets.ISO_8859_1)
            assertFalse("对象不得含明文哈希: ${meta.key}", bytes.contains(hash))
            assertFalse("对象不得含明文: ${meta.key}", bytes.contains(marker))
        }
        // 附件键恰为 HMAC 密钥化标识。
        val spaceId = a.replica.boundSpaceId()!!
        assertEquals(
            listOf(SyncEngine.encryptedBlobKey(dataKey, spaceId, hash)),
            remote.list(SyncEngine.BLOB_PREFIX).map { it.key }
        )

        // 同一照片在另一台设备去重：不重复上传，远端仍只有一个附件对象。
        assertEquals(hash, b.replica.putBlob(photo))
        b.replica.upsertEntry("entry-2", entry("乙的同图", listOf(hash)))
        val bReport = b.sync(remote)
        assertTrue(bReport.succeeded)
        assertEquals(0, bReport.blobsUploaded)
        assertEquals(1, remote.list(SyncEngine.BLOB_PREFIX).size)

        syncAll(remote, a, b)
        assertEquals("加密带图", b.entryText("entry-1"))
        assertArrayEquals(photo, b.replica.getBlob(hash))
    }

    @Test
    fun blobObjectIdIsKeyedAndSpaceScoped() {
        val key1 = SyncCrypto.generateDataKey()
        val key2 = SyncCrypto.generateDataKey()
        val hash = sha256Hex("synthetic-photo".toByteArray())
        val id = SyncCrypto.blobObjectId(key1, "space-1", hash)
        // 同空间同密钥确定性一致（去重/重试幂等）。
        assertEquals(id, SyncCrypto.blobObjectId(key1, "space-1", hash))
        // 不同空间/不同密钥不可关联，且不等于明文哈希。
        assertFalse(id == SyncCrypto.blobObjectId(key1, "space-2", hash))
        assertFalse(id == SyncCrypto.blobObjectId(key2, "space-1", hash))
        assertFalse(id == hash)
    }

    // ---- 2. 幂等校验 ----

    @Test
    fun sameChangeIdDifferentContentIsIntegrityFailure() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val d = Device("device-d")
        a.replica.upsertEntry("entry-1", entry("原文"))
        a.sync(remote)
        d.sync(remote)

        // 直接重投同 ID 异内容：完整性失败，不静默跳过。
        val original = a.replica.pendingChanges()
        assertTrue(original.isEmpty())
        d.replica.upsertEntry("entry-2", entry("乙的条目"))
        val pending = d.replica.pendingChanges().single()
        val forged = pending.copy(payload = entry("伪造内容"))
        assertEquals(ApplyOutcome.APPLIED, Device("device-x").replica.applyRemote(pending))
        val victim = Device("device-y")
        victim.replica.applyRemote(pending)
        assertThrows(SyncException.Integrity::class.java) {
            victim.replica.applyRemote(forged)
        }

        // 推送侧：远端同 ID 已有异内容对象，校验失败保留队列、索引不动。
        val indexEtagBefore = remote.head(SyncEngine.INDEX_KEY)!!.etag
        assertTrue(
            remote.putIfAbsent(
                SyncEngine.changeKey(pending.changeId),
                SyncCodec.encodeChange(forged).toByteArray(StandardCharsets.UTF_8)
            )
        )
        val failed = d.engine.push(remote)
        assertEquals(1, failed.failures)
        assertEquals(0, failed.pushed)
        assertEquals(listOf(pending.changeId), d.replica.pendingChanges().map { it.changeId })
        assertEquals(indexEtagBefore, remote.head(SyncEngine.INDEX_KEY)!!.etag)

        // 清除伪造对象后重试成功。
        assertTrue(remote.delete(SyncEngine.changeKey(pending.changeId)))
        assertTrue(d.engine.push(remote).succeeded)
        assertTrue(d.replica.pendingChanges().isEmpty())
    }

    @Test
    fun forgedIndexEntryDigestIsDetectedOnPull() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        a.replica.upsertEntry("entry-1", entry("完好原文"))
        a.sync(remote)
        b.sync(remote)
        assertEquals("完好原文", b.entryText("entry-1"))

        // 渠道方替换变更对象并伪造索引条目摘要（明文模式校验和可重算，
        // 但本地锚点登记的摘要不符，必须拦截）。
        val changeKey = remote.list(SyncEngine.CHANGE_PREFIX).single().key
        val changeId = changeKey.removePrefix(SyncEngine.CHANGE_PREFIX)
            .removeSuffix(".md").removeSuffix(".sync")
        val forgedChange = SyncCodec.decodeChange(
            String(remote.get(changeKey)!!.bytes, StandardCharsets.UTF_8)
        ).copy(payload = entry("被篡改"))
        val forgedBytes = SyncCodec.encodeChange(forgedChange)
            .toByteArray(StandardCharsets.UTF_8)
        remote.delete(changeKey)
        remote.putIfAbsent(changeKey, forgedBytes)

        val indexBytes = remote.get(SyncEngine.INDEX_KEY)!!.bytes
        val index = SyncIndexCodec.decodeIndex(String(indexBytes, StandardCharsets.UTF_8))
        val forgedIndex = index.copy(
            generation = index.generation + 1,
            parentDigest = index.plainDigest,
            entries = index.entries.map {
                if (it.changeId == changeId) {
                    it.copy(objectDigest = sha256Hex(forgedBytes))
                } else {
                    it
                }
            }
        )
        assertNotNull(
            remote.putConditional(
                SyncEngine.INDEX_KEY,
                SyncIndexCodec.encodeIndex(forgedIndex).toByteArray(StandardCharsets.UTF_8),
                sha256Hex(indexBytes)
            )
        )

        val report = b.engine.pull(remote)
        assertTrue(report.failures > 0)
        assertEquals("完好原文", b.entryText("entry-1"))
    }

    @Test
    fun corruptedExistingBlobBlocksPushUntilFixed() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        val photo = "synthetic-photo".toByteArray()
        val hash = a.replica.putBlob(photo)
        a.replica.upsertEntry("entry-1", entry("甲带图", listOf(hash)))
        a.sync(remote)

        // 远端附件被替换为垃圾：乙推送同图时必须校验失败，不得误判成功出队。
        val blobKey = SyncEngine.blobKey(hash, "jpg")
        remote.delete(blobKey)
        remote.putIfAbsent(blobKey, "garbage".toByteArray())
        b.replica.putBlob(photo)
        b.replica.upsertEntry("entry-2", entry("乙带图", listOf(hash)))
        val failed = b.engine.push(remote)
        assertEquals(1, failed.failures)
        assertEquals(1, b.replica.pendingChanges().size)

        remote.delete(blobKey)
        remote.putIfAbsent(blobKey, photo)
        assertTrue(b.engine.push(remote).succeeded)
        assertTrue(b.replica.pendingChanges().isEmpty())
    }

    @Test
    fun encryptedBlobWithValidAuthButWrongContentBlocksPush() {
        val remote = MemoryAdapter()
        val dataKey = SyncCrypto.generateDataKey()
        val a = encryptedDevice("device-a", dataKey)
        val b = encryptedDevice("device-b", dataKey)
        val photo = "synthetic-photo".toByteArray()
        val hash = a.replica.putBlob(photo)
        a.replica.upsertEntry("entry-1", entry("甲带图", listOf(hash)))
        a.sync(remote)
        b.sync(remote)

        // 用同一密钥把另一内容加密后冒充该附件：认证通过但明文哈希不符。
        val blobKey = remote.list(SyncEngine.BLOB_PREFIX).single().key
        val originalBytes = remote.get(blobKey)!!.bytes
        remote.delete(blobKey)
        remote.putIfAbsent(
            blobKey,
            SyncCrypto.encrypt(dataKey, "other-photo".toByteArray(), blobKey)
        )
        b.replica.putBlob(photo)
        b.replica.upsertEntry("entry-2", entry("乙带图", listOf(hash)))
        val failed = b.engine.push(remote)
        assertEquals(1, failed.failures)
        assertEquals(1, b.replica.pendingChanges().size)

        remote.delete(blobKey)
        remote.putIfAbsent(blobKey, originalBytes)
        assertTrue(b.engine.push(remote).succeeded)
    }

    @Test
    fun responseLostDuringUploadAndIndexCommitRecovers() {
        val remote = MemoryAdapter()
        val faulty = FaultAdapter(remote)
        val a = Device("device-a")
        val b = Device("device-b")

        // 空间元数据创建响应丢失：读回核对恢复。
        a.replica.upsertEntry("entry-0", entry("建空间"))
        faulty.dropResponseNext(1)
        assertTrue(a.engine.push(faulty).succeeded)
        assertTrue(a.replica.pendingChanges().isEmpty())

        // 附件、变更、索引 CAS 三次响应丢失：逐个读回校验确认出队。
        val photo = "synthetic-photo".toByteArray()
        val hash = a.replica.putBlob(photo)
        a.replica.upsertEntry("entry-1", entry("带图", listOf(hash)))
        faulty.dropResponseNext(3)
        val report = a.engine.push(faulty)
        assertTrue("响应丢失应恢复确认: ${report.errors}", report.succeeded)
        assertEquals(1, report.pushed)
        assertTrue(a.replica.pendingChanges().isEmpty())

        b.sync(remote)
        assertEquals("带图", b.entryText("entry-1"))
        assertArrayEquals(photo, b.replica.getBlob(hash))
    }

    /** 捕获变更对象上传字节并让首次上传失败（未落远端）。 */
    private class CaptureFailFirstChangePut(
        private val delegate: SyncAdapter
    ) : SyncAdapter by delegate {
        val captured = mutableListOf<ByteArray>()
        private var armed = true
        override fun putIfAbsent(key: String, bytes: ByteArray): Boolean {
            if (key.startsWith(SyncEngine.CHANGE_PREFIX)) {
                captured += bytes.copyOf()
                if (armed) {
                    armed = false
                    throw SyncException.Transient("模拟上传中断")
                }
            }
            return delegate.putIfAbsent(key, bytes)
        }
    }

    @Test
    fun encryptedRetryUsesFreshNonceAndPersistsObjectIdentity() {
        val remote = MemoryAdapter()
        val dataKey = SyncCrypto.generateDataKey()
        val dir = tempDir("daytrace-replica-journal")
        val replica = SyncReplica.open(dir, "device-a")
        val engine = SyncEngine(replica, dataKey = dataKey)
        // 先建空间与创世索引。
        assertTrue(engine.push(remote).succeeded)

        val photo = "synthetic-photo".toByteArray()
        val hash = replica.putBlob(photo)
        replica.upsertEntry("entry-1", entry("加密重试", listOf(hash)))
        val changeId = replica.pendingChanges().single().changeId

        val capturing = CaptureFailFirstChangePut(remote)
        val failed = engine.push(capturing)
        assertEquals(1, failed.failures)
        assertEquals(1, replica.pendingChanges().size)

        // 对象身份日志已持久化：重开副本仍能看到准备日志与队列。
        val reopened = SyncReplica.open(dir)
        val preparedKeys = reopened.preparedObjects().map { it.key }.toSet()
        assertTrue(SyncEngine.changeKey(changeId) in preparedKeys)
        assertTrue(preparedKeys.any { it.startsWith(SyncEngine.BLOB_PREFIX) })
        assertEquals(listOf(changeId), reopened.pendingChanges().map { it.changeId })

        // 重试重新加密：容器与 nonce 都不同，明文一致，附件不重复上传。
        val retryEngine = SyncEngine(reopened, dataKey = dataKey)
        val retried = retryEngine.push(capturing)
        assertTrue(retried.succeeded)
        assertEquals(0, retried.blobsUploaded)
        assertEquals(2, capturing.captured.size)
        val first = capturing.captured[0]
        val second = capturing.captured[1]
        assertFalse(first.contentEquals(second))
        assertFalse(
            "重试不得复用 AES-GCM nonce",
            first.copyOfRange(1, 13).contentEquals(second.copyOfRange(1, 13))
        )
        val key = SyncEngine.changeKey(changeId)
        assertArrayEquals(
            SyncCrypto.decrypt(dataKey, first, key),
            SyncCrypto.decrypt(dataKey, second, key)
        )
        assertEquals(1, remote.list(SyncEngine.BLOB_PREFIX).size)
    }

    /** 索引 CAS 永远失败：模拟提交前崩溃/渠道拒绝条件写。 */
    private class FailIndexCasAdapter(
        private val delegate: SyncAdapter
    ) : SyncAdapter by delegate {
        override fun putConditional(
            key: String,
            bytes: ByteArray,
            expectedEtag: String?
        ): String? {
            if (key == SyncEngine.INDEX_KEY) {
                throw SyncException.Transient("模拟索引提交失败")
            }
            return delegate.putConditional(key, bytes, expectedEtag)
        }
    }

    @Test
    fun uncommittedObjectsAreIsolatedUntilIndexAdvances() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        a.replica.upsertEntry("entry-1", entry("原文"))
        syncAll(remote, a, b)

        a.replica.upsertEntry("entry-1", entry("未提交的新版"))
        val failed = a.engine.push(FailIndexCasAdapter(remote))
        assertTrue(failed.failures > 0)
        assertEquals(1, a.replica.pendingChanges().size)
        // 变更对象已成孤儿上传，但索引未推进：拉取方看不到未提交内容。
        assertEquals(2, remote.list(SyncEngine.CHANGE_PREFIX).size)
        b.sync(remote)
        assertEquals("原文", b.entryText("entry-1"))

        // 重试复用已校验孤儿对象并推进索引，拉取方这才看到新版。
        assertTrue(a.engine.push(remote).succeeded)
        assertTrue(a.replica.pendingChanges().isEmpty())
        b.sync(remote)
        assertEquals("未提交的新版", b.entryText("entry-1"))
    }

    // ---- 3. 增量索引 ----

    @Test
    fun anchoredReplicaDoesNotInitializeAnEmptyReplacement() {
        val a = Device("device-a")
        val original = MemoryAdapter()
        a.replica.upsertEntry("entry-1", entry("基线"))
        assertTrue(a.sync(original).succeeded)
        assertNotNull(a.replica.indexAnchor())
        a.replica.upsertEntry("entry-1", entry("未提交"))
        val empty = MemoryAdapter()
        assertFalse(a.sync(empty).succeeded)
        assertEquals(0, objectCount(empty))
        assertTrue(a.replica.pendingChanges().isNotEmpty())
        assertTrue(a.sync(original).succeeded)
    }

    @Test
    fun exceptionMessagesDoNotEscapeIntoReports() {
        val source = object : SyncAdapter by MemoryAdapter() {
            override fun get(key: String): io.daytrace.app.sync.StoredObject? =
                throw SyncException.Permanent("SYNTHETIC_PRIVATE_VALUE")
        }
        val report = Device("device-a").sync(source)
        assertFalse(report.succeeded)
        assertFalse(report.errors.any { it.contains("SYNTHETIC_PRIVATE_VALUE") })
    }

    @Test
    fun indexRollbackAndCorruptionBlockSyncWithoutWrites() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        a.replica.upsertEntry("entry-1", entry("第一版"))
        a.sync(remote)
        val oldIndexBytes = remote.get(SyncEngine.INDEX_KEY)!!.bytes
        a.replica.upsertEntry("entry-1", entry("第二版"))
        a.sync(remote)
        b.sync(remote)
        assertEquals("第二版", b.entryText("entry-1"))

        // 渠道把索引回滚到旧世代：拉取拒绝跟随，本地数据不变。
        val currentIndexBytes = remote.get(SyncEngine.INDEX_KEY)!!.bytes
        assertNotNull(
            remote.putConditional(
                SyncEngine.INDEX_KEY, oldIndexBytes, sha256Hex(currentIndexBytes)
            )
        )
        val pullReport = b.engine.pull(remote)
        assertTrue(pullReport.failures > 0)
        assertEquals("第二版", b.entryText("entry-1"))

        // 回滚状态下推送同样被预检拦截：不写任何新对象，队列保留。
        b.replica.upsertEntry("entry-2", entry("乙的新条目"))
        val objectsBefore = objectCount(remote)
        val pushReport = b.engine.push(remote)
        assertTrue(pushReport.failures > 0)
        assertEquals(objectsBefore, objectCount(remote))
        assertEquals(1, b.replica.pendingChanges().size)

        // 索引损坏（翻转字节）同样拦截。
        remote.delete(SyncEngine.INDEX_KEY)
        val damaged = currentIndexBytes.copyOf()
        damaged[damaged.size / 2] = (damaged[damaged.size / 2].toInt() xor 0xFF).toByte()
        remote.putIfAbsent(SyncEngine.INDEX_KEY, damaged)
        assertTrue(b.engine.pull(remote).failures > 0)
        assertEquals("第二版", b.entryText("entry-1"))

        // 恢复完好索引后同步恢复。
        remote.delete(SyncEngine.INDEX_KEY)
        remote.putIfAbsent(SyncEngine.INDEX_KEY, currentIndexBytes)
        assertTrue(b.engine.push(remote).succeeded)
        assertTrue(b.replica.pendingChanges().isEmpty())
    }

    /** 首次索引 CAS 时先让另一台设备提交，再返回竞争失败。 */
    private class CompetingIndexAdapter(
        private val delegate: SyncAdapter,
        private val competitor: () -> Unit
    ) : SyncAdapter by delegate {
        private var armed = true
        override fun putConditional(
            key: String,
            bytes: ByteArray,
            expectedEtag: String?
        ): String? {
            if (armed && key == SyncEngine.INDEX_KEY) {
                armed = false
                competitor()
                return null
            }
            return delegate.putConditional(key, bytes, expectedEtag)
        }
    }

    @Test
    fun indexCasCompetitionMergesInsteadOfOverwriting() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        a.replica.upsertEntry("entry-1", entry("共同原文"))
        syncAll(remote, a, b)

        a.replica.upsertEntry("entry-a", entry("甲的新条目"))
        b.replica.upsertEntry("entry-b", entry("乙的新条目"))
        val competing = CompetingIndexAdapter(remote) { b.sync(remote) }
        val report = a.engine.push(competing)
        assertTrue("CAS 竞争应合并重试成功: ${report.errors}", report.succeeded)
        assertTrue(a.replica.pendingChanges().isEmpty())

        syncAll(remote, a, b)
        for (device in listOf(a, b)) {
            assertEquals("甲的新条目", device.entryText("entry-a"))
            assertEquals("乙的新条目", device.entryText("entry-b"))
            assertFalse(device.replica.hasConflicts())
        }
    }

    @Test
    fun spaceProtocolAndEncryptionMismatchBlockWrites() {
        val remote1 = MemoryAdapter()
        val remote2 = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        val c = Device("device-c")
        a.replica.upsertEntry("entry-1", entry("空间一"))
        a.sync(remote1)
        b.sync(remote1) // 乙绑定空间一
        c.replica.upsertEntry("entry-1", entry("空间二"))
        c.sync(remote2)

        // 空间不匹配：乙向空间二推送被预检拦截，不写任何对象。
        b.replica.upsertEntry("entry-2", entry("不应写出"))
        val before2 = objectCount(remote2)
        val spaceReport = b.engine.push(remote2)
        assertTrue(spaceReport.failures > 0)
        assertEquals(before2, objectCount(remote2))
        assertEquals(1, b.replica.pendingChanges().size)

        // 协议版本过新：整体暂停，不写对象。
        val metaBytes = remote1.get(SyncEngine.META_KEY)!!.bytes
        val meta = SyncIndexCodec.decodeMeta(String(metaBytes, StandardCharsets.UTF_8))
        remote1.delete(SyncEngine.META_KEY)
        remote1.putIfAbsent(
            SyncEngine.META_KEY,
            SyncIndexCodec.encodeMeta(meta.copy(protocolVersion = 99))
                .toByteArray(StandardCharsets.UTF_8)
        )
        val before1 = objectCount(remote1)
        assertTrue(a.engine.push(remote1).failures > 0)
        assertTrue(a.engine.pull(remote1).failures > 0)
        assertEquals(before1, objectCount(remote1))
        remote1.delete(SyncEngine.META_KEY)
        remote1.putIfAbsent(SyncEngine.META_KEY, metaBytes)

        // 加密配置不一致：明文设备不得写入加密空间，反之亦然。
        val encRemote = MemoryAdapter()
        val dataKey = SyncCrypto.generateDataKey()
        val enc = encryptedDevice("device-enc", dataKey)
        enc.replica.upsertEntry("entry-1", entry("加密空间"))
        enc.sync(encRemote)
        val plain = Device("device-plain")
        plain.replica.upsertEntry("entry-2", entry("明文不应写出"))
        val beforeEnc = objectCount(encRemote)
        assertTrue(plain.engine.push(encRemote).failures > 0)
        assertEquals(beforeEnc, objectCount(encRemote))
        assertEquals(1, plain.replica.pendingChanges().size)

        val wrongKey = encryptedDevice("device-wrong", SyncCrypto.generateDataKey())
        wrongKey.replica.upsertEntry("entry-3", entry("错密钥不应写出"))
        assertTrue(wrongKey.engine.push(encRemote).failures > 0)
        assertEquals(beforeEnc, objectCount(encRemote))
    }

    @Test
    fun indexPullPaginationProcessesAllEntries() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        repeat(5) { i -> a.replica.upsertEntry("entry-$i", entry("第 $i 篇")) }
        a.sync(remote)

        val replica = SyncReplica.inMemory("device-b")
        val engine = SyncEngine(replica, indexPageSize = 2)
        val report = engine.pull(remote)
        assertTrue(report.succeeded)
        assertEquals(5, report.pulled)
        repeat(5) { i ->
            assertEquals(
                "第 $i 篇",
                (replica.record("entry-$i")!!.payload as EntryPayload).text
            )
        }
        // 分页游标推进到最后一页条目序号。
        val (generation, seq) = replica.pullCursor()
        assertTrue(generation >= 1)
        assertEquals(5L, seq)
    }

    // ---- 4. 冲突与墓碑复查 ----

    @Test
    fun threeDevicesConcurrentEditsKeepAllVersions() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        val c = Device("device-c")
        a.replica.upsertEntry("entry-1", entry("共同原文"))
        syncAll(remote, a, b, c)

        a.replica.upsertEntry("entry-1", entry("甲版"))
        b.replica.upsertEntry("entry-1", entry("乙版"))
        c.replica.upsertEntry("entry-1", entry("丙版"))
        syncAll(remote, a, b, c)

        for (device in listOf(a, b, c)) {
            val conflict = device.replica.conflict("entry-1")
            assertNotNull("三机都应看到冲突", conflict)
            val texts = conflict!!.versions
                .map { (it.payload as EntryPayload).text }.toSet()
            assertEquals(setOf("甲版", "乙版", "丙版"), texts)
        }
        // 重复投递不增生冲突版本。
        val versionCount = a.replica.conflict("entry-1")!!.versions.size
        a.engine.pull(remote)
        assertEquals(versionCount, a.replica.conflict("entry-1")!!.versions.size)

        a.replica.resolveConflict("entry-1", entry("三方合并"))
        syncAll(remote, a, b, c)
        for (device in listOf(a, b, c)) {
            assertEquals("三方合并", device.entryText("entry-1"))
            assertFalse(device.replica.hasConflicts())
        }
    }

    @Test
    fun editDuringConflictResolutionIsNotLost() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        val c = Device("device-c")
        a.replica.upsertEntry("entry-1", entry("共同原文"))
        syncAll(remote, a, b, c)

        a.replica.upsertEntry("entry-1", entry("甲版"))
        b.replica.upsertEntry("entry-1", entry("乙版"))
        c.replica.upsertEntry("entry-1", entry("丙版"))
        a.sync(remote)
        b.sync(remote)
        a.sync(remote)
        assertNotNull(a.replica.conflict("entry-1"))

        // 甲解决甲乙冲突期间，丙在未见解决结果时继续编辑自己的分支。
        a.replica.resolveConflict("entry-1", entry("甲乙合并"))
        a.sync(remote)
        c.replica.upsertEntry("entry-1", entry("丙再改"))
        syncAll(remote, a, b, c)

        // 解决结果与丙再改并发：两份文字都保留进冲突，无静默覆盖。
        for (device in listOf(a, c)) {
            val conflict = device.replica.conflict("entry-1")
            assertNotNull(conflict)
            val texts = conflict!!.versions
                .mapNotNull { (it.payload as? EntryPayload)?.text }.toSet()
            assertTrue("甲乙合并" in texts)
            assertTrue("丙再改" in texts)
        }
        a.replica.resolveConflict("entry-1", entry("最终合并"))
        syncAll(remote, a, b, c)
        for (device in listOf(a, b, c)) {
            assertEquals("最终合并", device.entryText("entry-1"))
            assertFalse(device.replica.hasConflicts())
        }
    }

    @Test
    fun deleteVersusEditThreeDevicesAndOldDeviceRejoin() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        val c = Device("device-c")
        a.replica.upsertEntry("entry-1", entry("原文"))
        syncAll(remote, a, b, c)

        a.replica.localDelete("entry-1", EntityKind.ENTRY)
        b.replica.upsertEntry("entry-1", entry("乙还在改"))
        syncAll(remote, a, b)
        for (device in listOf(a, b)) {
            assertTrue(device.replica.conflict("entry-1")!!.involvesTombstone)
            assertEquals("乙还在改", device.entryText("entry-1"))
        }

        b.replica.resolveConflict("entry-1", null)
        syncAll(remote, a, b)
        assertTrue(a.replica.record("entry-1")!!.isTombstone)

        // 长期离线的旧设备丙重入：收敛为墓碑，旧记录不复活。
        c.sync(remote)
        assertTrue(c.replica.record("entry-1")!!.isTombstone)
        assertFalse(c.replica.hasConflicts())
        syncAll(remote, a, b, c)
        for (device in listOf(a, b, c)) {
            assertTrue(device.replica.record("entry-1")!!.isTombstone)
        }
    }

    @Test
    fun oldDeviceEditAfterLocalTombstoneCollectionConflicts() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        val d = Device("device-d")
        a.replica.upsertEntry("entry-1", entry("原文"))
        syncAll(remote, a, b, d)

        a.replica.localDelete("entry-1", EntityKind.ENTRY)
        syncAll(remote, a, b)
        assertTrue(b.replica.record("entry-1")!!.isTombstone)

        // 甲本地回收墓碑（注册表保留删除事实）并把注册记录发布到索引。
        a.replica.markTombstoneAcknowledged("entry-1", "device-b")
        val known = setOf("device-a", "device-b")
        assertEquals(
            listOf("entry-1"),
            a.replica.collectTombstones(
                known,
                nowEpochMilli = System.currentTimeMillis() + 1000,
                retentionMillis = 0
            )
        )
        assertNull(a.replica.record("entry-1"))
        assertNotNull(a.replica.collectedTombstone("entry-1"))
        assertTrue(a.engine.push(remote).succeeded)

        // 旧设备丁在删除前版本上继续编辑后重入：与已回收墓碑并发，
        // 进冲突且暂缓上传，不静默复活。
        d.replica.upsertEntry("entry-1", entry("丁的旧版编辑"))
        val dReport = d.sync(remote)
        val conflict = d.replica.conflict("entry-1")
        assertNotNull("旧编辑应与墓碑进冲突", conflict)
        assertTrue(conflict!!.involvesTombstone)
        assertEquals("丁的旧版编辑", d.entryText("entry-1"))
        assertTrue("冲突解决前编辑暂缓上传", d.replica.pendingChanges().isNotEmpty())
        assertTrue(dReport.failures == 0)

        a.sync(remote)
        assertNull("甲处已删记录不得复活", a.replica.record("entry-1"))

        // 用户在丁处确认删除后收敛。
        d.replica.resolveConflict("entry-1", null)
        syncAll(remote, a, b, d)
        assertTrue(d.replica.record("entry-1")!!.isTombstone)
        assertFalse(d.replica.hasConflicts())
    }

    @Test
    fun remoteTombstoneGcRequiresReliableDeviceRegistry() {
        val remote = MemoryAdapter()
        val a = Device("device-a")
        val b = Device("device-b")
        val c = Device("device-c")
        a.replica.upsertEntry("entry-1", entry("待删除"))
        val createChange = a.replica.pendingChanges().single()
        syncAll(remote, a, b, c)

        a.replica.localDelete("entry-1", EntityKind.ENTRY)
        syncAll(remote, a, b)
        assertTrue(b.replica.record("entry-1")!!.isTombstone)
        val changeObjectsBefore = remote.list(SyncEngine.CHANGE_PREFIX).size

        // 已知集合与注册表不一致：拒绝且不删任何对象。
        assertThrows(SyncException.Permanent::class.java) {
            a.engine.garbageCollectRemote(
                remote, setOf("device-a", "device-b"),
                nowEpochMilli = System.currentTimeMillis() + 1000,
                retentionMillis = 0
            )
        }
        assertEquals(changeObjectsBefore, remote.list(SyncEngine.CHANGE_PREFIX).size)

        // 丙确认世代落后于墓碑：不可靠，不回收。
        val notCollected = a.engine.garbageCollectRemote(
            remote, setOf("device-a", "device-b", "device-c"),
            nowEpochMilli = System.currentTimeMillis() + 1000,
            retentionMillis = 0
        )
        assertTrue(notCollected.isEmpty())
        assertEquals(changeObjectsBefore, remote.list(SyncEngine.CHANGE_PREFIX).size)

        // 全员确认到位后显式回收：条目移出索引、对象删除、注册记录在场。
        c.sync(remote)
        syncAll(remote, a, b, c)
        a.replica.markTombstoneAcknowledged("entry-1", "device-b")
        a.replica.markTombstoneAcknowledged("entry-1", "device-c")
        val collected = a.engine.garbageCollectRemote(
            remote, setOf("device-a", "device-b", "device-c"),
            nowEpochMilli = System.currentTimeMillis() + 1000,
            retentionMillis = 0
        )
        assertEquals(listOf("entry-1"), collected)
        assertTrue(remote.list(SyncEngine.CHANGE_PREFIX).isEmpty())
        assertNull(a.replica.record("entry-1"))
        assertNotNull(a.replica.collectedTombstone("entry-1"))

        // 新设备加入：只学到删除注册记录，旧创建变更重投不复活。
        val e = Device("device-e")
        e.sync(remote)
        assertNull(e.replica.record("entry-1"))
        assertNotNull(e.replica.collectedTombstone("entry-1"))
        assertEquals(ApplyOutcome.STALE, e.replica.applyRemote(createChange))
        assertNull(e.replica.record("entry-1"))
    }
}
