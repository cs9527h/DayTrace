package io.daytrace.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class BrowseNavigationTest {
    private val leap = LocalDate.of(2024, 2, 29)
    private fun note(day: LocalDate, tags: String = "") = Entry(
        time = day.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli(),
        zone = "UTC", text = "Moonlight", tags = tags
    )
    private val query = JournalQuery(Section.Search, leap, leap, ReviewPeriod.Day, "", "", null, null)

    @Test fun switchTabsKeepsReadingOffsetAndSkipsEmptyMonths() {
        val march = leap.plusDays(1)
        val january = leap.minusMonths(1)
        val rows = timelineRows(linkedMapOf(
            march to listOf(note(march)), leap to listOf(note(leap), note(leap)),
            january to listOf(note(january))
        ))
        assertNull(timelineMonthTarget(rows, 5, leap))
        assertNull(timelineMonthTarget(rows, 5, leap.minusYears(1)))
        assertEquals(0, timelineMonthTarget(rows, 5, march))
        assertEquals(3, timelineMonthTarget(rows, 0, leap))
        assertEquals(6, timelineMonthTarget(rows, 2, january))
        assertNull(timelineMonthTarget(emptyList(), 0, march))
    }

    @Test fun emptySearchOnlyBuildsTagsAndOmitsTrash() {
        val entries = listOf(note(leap, "春 #花"), note(leap, "#春"), note(leap, "old").copy(deleted = true))
        val empty = query.evaluate(entries)
        assertEquals(listOf("春", "花"), empty.tags)
        assertTrue(empty.rows.isEmpty())
        assertTrue(empty.days.isEmpty())
        assertEquals(1, query.copy(tag = "花").evaluate(entries).count)
        assertEquals(2, query.copy(text = "MOON").evaluate(entries).count)
        assertEquals(2, query.copy(from = leap, to = leap).evaluate(entries).count)
    }
}
