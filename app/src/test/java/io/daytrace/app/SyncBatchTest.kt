package io.daytrace.app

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
}
