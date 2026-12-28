package io.daytrace.app

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class DraftGateTest {
    @Test fun tapDuringColdReadUsesFirstIntentAndOneRead() = runBlocking {
        var reads = 0
        val draft = Entry(text = "draft")
        val result = CompletableDeferred<Entry>()
        val opened = mutableListOf<Entry?>()
        val gate = DraftGate(this, { reads++; result.await() }, {}, { throw it })
        gate.read()
        yield()
        gate.read { opened += it }
        gate.read { error("duplicate open") }
        result.complete(draft)
        yield()
        assertEquals(1, reads)
        assertEquals(listOf(draft), opened)
    }

    @Test fun failedReadNeverOpensBlankEditorAndCanRetry() = runBlocking {
        var failed = false
        val gate = DraftGate(this, { if (!failed) throw java.io.IOException() else null }, {}, { failed = true })
        gate.read { error("opened while read failed") }
        yield()
        var ready = false
        gate.read { ready = true }
        yield()
        assertTrue(failed && ready)
    }

    @Test fun lockBoundaryUsesElapsedTime() {
        assertFalse(lockDue(false, 10, 1000, 0))
        assertFalse(lockDue(true, null, 1000, 0))
        assertTrue(lockDue(true, 10, 10, 0))
        assertFalse(lockDue(true, 10, 30009, 30))
        assertTrue(lockDue(true, 10, 30010, 30))
        assertTrue(lockDue(true, 10, 0, 30))
    }

    @Test fun manualUpdateTargetIsPinned() {
        assertEquals("https://github.com/cs9527h/DayTrace/releases", RELEASES_PAGE)
    }
}
