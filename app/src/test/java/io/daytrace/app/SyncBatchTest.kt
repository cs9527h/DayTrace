package io.daytrace.app

import io.daytrace.app.sync.SyncAdapter
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.EntryPayload
import io.daytrace.app.sync.MemoryAdapter
import io.daytrace.app.sync.SyncEngine
import io.daytrace.app.sync.SyncReplica
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 首次全量分批后台续传：每轮只传变化的一批，剩余如实报告。 */
class SyncBatchTest {
    private fun entry(text: String) = EntryPayload(
        text = text, epochMilli = 1_700_000_000_000L, zoneId = "Asia/Shanghai"
    )

    @Test
    fun pushAndPullContinueInBatches() {
        val remote = MemoryAdapter()
        val a = SyncReplica.inMemory("device-a")
        repeat(5) { a.upsertEntry("e$it", entry("日记$it")) }
        val pushEngine = SyncEngine(a, pushBatchLimit = 2, pullBatchLimit = 2)
        val first = pushEngine.sync(remote)
        assertTrue(first.succeeded)
        assertTrue(first.backgroundPending)
        assertEquals(3, first.remaining)
        assertEquals(2, first.pushed)
        assertTrue(pushEngine.sync(remote).backgroundPending)
        val lastPush = pushEngine.sync(remote)
        assertFalse(lastPush.backgroundPending)
        assertEquals(1, lastPush.pushed)

        val b = SyncReplica.inMemory("device-b")
        val pullEngine = SyncEngine(b, pushBatchLimit = 2, pullBatchLimit = 2)
        val firstPull = pullEngine.sync(remote)
        assertTrue(firstPull.backgroundPending)
        assertEquals(2, firstPull.pulled)
        pullEngine.sync(remote)
        val lastPull = pullEngine.sync(remote)
        assertFalse(lastPull.backgroundPending)
        assertEquals(1, lastPull.pulled)
        // 无变化一轮不报告待续传。
        val idle = pullEngine.sync(remote)
        assertTrue(idle.succeeded)
        assertFalse(idle.backgroundPending)
        assertEquals(0, idle.pushed + idle.pulled)
    }

    @Test
    fun interruptedFirstIndexRetainsAll78UntilVerifiedAcrossRestarts() {
        for (falseSuccess in listOf(true, false)) {
            val remote = MemoryAdapter()
            val interrupted = object : SyncAdapter by remote {
                override fun putConditional(key: String, bytes: ByteArray, expectedEtag: String?): String? {
                    if (key != SyncEngine.INDEX_KEY) return remote.putConditional(key, bytes, expectedEtag)
                    if (falseSuccess) return "ack"
                    throw SyncException.Transient("S3 PUT HTTP 503")
                }
            }
            var local = SyncReplica.inMemory("phone")
            repeat(78) { local.upsertEntry("d$it", entry("合成记录 $it")) }
            val failed = SyncEngine(local, pushBatchLimit = 20).sync(interrupted)
            assertFalse(failed.succeeded)
            assertEquals(78, local.pendingChanges().size)
            assertEquals(20, remote.list("changes/").size)
            repeat(4) {
                local = SyncReplica.fromState(local.exportState())
                val engine = SyncEngine(local, pushBatchLimit = 20)
                assertTrue(engine.pull(remote).succeeded)
                val result = engine.sync(remote)
                assertTrue(result.errors.toString(), result.succeeded)
            }
            assertTrue(local.pendingChanges().isEmpty())
            val other = SyncReplica.inMemory("reader")
            val engine = SyncEngine(other, pullBatchLimit = 40)
            assertEquals(40, engine.pull(remote).pulled)
            assertEquals(38, engine.pull(remote).pulled)
            assertEquals(local.exportState().entities, other.exportState().entities)
            assertEquals(0, engine.sync(remote).pulled)
        }
    }

    @Test
    fun missingIndexWithUnrecognizedChangesIsNeverAdopted() {
        val remote = MemoryAdapter()
        val writer = SyncReplica.inMemory("first")
        writer.upsertEntry("record", entry("合成记录"))
        assertTrue(SyncEngine(writer).sync(remote).succeeded)
        remote.delete(SyncEngine.INDEX_KEY)
        val stranger = SyncReplica.inMemory("second")
        assertFalse(SyncEngine(stranger).sync(remote).succeeded)
        assertFalse(SyncEngine(writer).sync(remote).succeeded)
        assertTrue(remote.get(SyncEngine.INDEX_KEY) == null)
    }

    @Test fun threeParallelTargetsIsolateOneFailure() = kotlinx.coroutines.runBlocking {
        val gate = java.util.concurrent.CountDownLatch(3)
        val results = SyncRunner.runParallel(listOf("onedrive", "s3", "webdav")) { id ->
            gate.countDown()
            check(gate.await(10, java.util.concurrent.TimeUnit.SECONDS))
            if (id == "s3") throw SyncException.Transient("S3 GET HTTP 503")
            id
        }
        assertEquals("onedrive", results[0].getOrThrow())
        assertTrue(results[1].exceptionOrNull() is SyncException.Transient)
        assertEquals("webdav", results[2].getOrThrow())
    }
}

/** 真实适配器共用首次合并路径，覆盖首批、压缩索引、续传及无变化轮次。 */
internal fun verifyFirstMerge78(remote: SyncAdapter) {
    val before = SyncReplica.inMemory("other-device")
    before.upsertEntry("prior", EntryPayload("旧记录", 42L, "UTC"))
    assertTrue(SyncEngine(before).sync(remote).succeeded)
    val phone = SyncReplica.inMemory("phone")
    repeat(78) { phone.upsertEntry("local-$it", EntryPayload("合成 $it", 43L + it, "UTC")) }
    val first = SyncEngine(phone, pushBatchLimit = 4, pullBatchLimit = 8)
    val pull = first.pull(remote)
    assertTrue(pull.toString(), pull.succeeded)
    assertEquals(1, pull.pulled)
    val initial = first.sync(remote)
    assertTrue(initial.toString(), initial.succeeded)
    assertEquals(74, initial.remaining)
    repeat(4) {
        val report = SyncEngine(phone, pushBatchLimit = 20, pullBatchLimit = 40).sync(remote)
        assertTrue(report.toString(), report.succeeded)
    }
    assertTrue(phone.pendingChanges().isEmpty())
    val reader = SyncReplica.inMemory("reader")
    val read = SyncEngine(reader).pull(remote)
    assertTrue(read.toString(), read.succeeded)
    assertEquals(79, read.pulled)
    assertEquals(phone.exportState().entities, reader.exportState().entities)
    val idle = first.sync(remote)
    assertTrue(idle.toString(), idle.succeeded)
    assertEquals(0, idle.pushed + idle.pulled + idle.remaining)
}
