package io.daytrace.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TagManagementTest {
    @Test fun renameMergeAndRemoveRespectDraftAndTrash() = runBlocking {
        val store = Store(ApplicationProvider.getApplicationContext<Context>())
        val rows = (1..4).map { Entry(text = "walk $it", tags = "#海，海 #雨") }
        rows.forEach { store.save(it) }
        store.trash(setOf(rows.last().id), true)
        store.putDraft(rows[2].copy(text = "pending"))
        assertEquals(mapOf("海" to 2, "雨" to 2), store.snapshot().editableTags())
        assertEquals(2, store.replaceTag("海","港口",2))
        assertEquals(2, store.replaceTag("港口","雨",2))
        assertEquals(mapOf("雨" to 2), store.snapshot().editableTags())
        assertEquals(2, store.replaceTag("雨","",2))
        val saved = store.snapshot()
        assertEquals(4,saved.entries.size)
        assertEquals("pending",saved.draft?.text)
        rows.forEachIndexed { index, row ->
            assertEquals(if(index < 2) "" else row.tags, saved.entries.single { it.id==row.id }.tags)
        }
    }

    @Test fun rejectStalePreviewAndOversizedBatchAtomically() = runBlocking {
        val store = Store(ApplicationProvider.getApplicationContext<Context>())
        store.save(Entry(text="short",tags="a"))
        store.save(Entry(text="long",tags="a " + "b".repeat(8189)))
        val before = store.snapshot()
        for ((dest,n) in listOf("blue" to 1,"blue" to 2,"a b" to 2)) {
            assertTrue(runCatching { store.replaceTag("a",dest,n) }.isFailure)
            assertEquals(before, store.snapshot())
        }
    }
}
