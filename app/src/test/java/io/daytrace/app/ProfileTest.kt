package io.daytrace.app

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class ProfileTest {
    private fun entry(day: LocalDate, text: String, deleted: Boolean = false,
                      photos: List<String> = emptyList()): Entry {
        val zone = ZoneId.of("Asia/Shanghai")
        return Entry(
            time = day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli(),
            text = text, photos = photos, deleted = deleted, zone = zone.id
        )
    }

    @Test fun statsCountLiveNotesAndStorageTextIncludingTrash() {
        val today = LocalDate.of(2027, 1, 10)
        val entries = listOf(
            entry(LocalDate.of(2027, 1, 1), "你好", photos = listOf("a".repeat(36))),
            entry(LocalDate.of(2027, 1, 1), "world"),
            entry(LocalDate.of(2027, 1, 3), "gone", deleted = true,
                photos = listOf("b".repeat(36)))
        )
        val stats = profileStats(entries, today, LocalDate.of(2027, 1, 5))
        // 起点取最早日记与首次使用中更早者，使用天数含首尾。
        assertEquals(LocalDate.of(2027, 1, 1), stats.start)
        assertEquals(10L, stats.daysUsed)
        assertEquals(2, stats.notes)
        assertEquals(1, stats.recordDays)
        assertEquals(1, stats.photos)
        // 文字占用含回收站：你好(6) + world(5) + gone(4)。
        assertEquals(15L, stats.textBytes)
        assertEquals(11L, stats.textChars)
    }

    @Test fun emptyLibraryStartsToday() {
        val today = LocalDate.of(2027, 1, 10)
        val stats = profileStats(emptyList(), today, today)
        assertEquals(1L, stats.daysUsed)
        assertEquals(0, stats.notes)
        assertEquals(0L, stats.textBytes)
    }

    @Test fun stampWallUnionsEntriesAndMarksWithinYear() {
        val entries = listOf(
            entry(LocalDate.of(2026, 12, 31), "old"),
            entry(LocalDate.of(2027, 2, 1), "a"),
            entry(LocalDate.of(2027, 2, 1), "b"),
            entry(LocalDate.of(2027, 3, 1), "trash", deleted = true)
        )
        val marks = setOf(LocalDate.of(2027, 1, 15), LocalDate.of(2026, 6, 1))
        assertEquals(
            listOf(LocalDate.of(2027, 1, 15), LocalDate.of(2027, 2, 1)),
            stampWallDays(entries, marks, 2027)
        )
    }

    @Test fun stampWallMonthsGroupsRecentFirst() {
        val entries = listOf(
            entry(LocalDate.of(2027, 1, 5), "a"),
            entry(LocalDate.of(2027, 3, 2), "b"),
            entry(LocalDate.of(2027, 3, 20), "c"),
            entry(LocalDate.of(2027, 3, 20), "d"),
            entry(LocalDate.of(2026, 12, 31), "old")
        )
        val marks = setOf(LocalDate.of(2027, 2, 14))
        val months = stampWallMonths(entries, marks, 2027)
        assertEquals(
            listOf(
                java.time.YearMonth.of(2027, 3) to
                    listOf(LocalDate.of(2027, 3, 20), LocalDate.of(2027, 3, 2)),
                java.time.YearMonth.of(2027, 2) to
                    listOf(LocalDate.of(2027, 2, 14)),
                java.time.YearMonth.of(2027, 1) to
                    listOf(LocalDate.of(2027, 1, 5))
            ),
            months
        )
        assertEquals(emptyList<Pair<java.time.YearMonth, List<LocalDate>>>(),
            stampWallMonths(entries, marks, 2025))
    }

    @Test fun byteFormatting() {
        assertEquals("0 B", formatBytes(0))
        assertEquals("512 B", formatBytes(512))
        assertEquals("1.5 KB", formatBytes(1536))
        assertEquals("2.0 MB", formatBytes(2L * 1024 * 1024))
        assertEquals("1.50 GB", formatBytes(3L * 512 * 1024 * 1024))
    }
}
