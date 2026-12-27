package io.daytrace.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import kotlin.system.measureNanoTime

class JournalIndexTest {
    private val leap = LocalDate.parse("2024-02-29")
    private fun entry(at: String, zone: String = "UTC", text: String = "花开") =
        Entry(time = Instant.parse(at).toEpochMilli(), zone = zone, text = text)

    private fun query(
        entries: List<Entry>, section: Section = Section.Home,
        period: ReviewPeriod = ReviewPeriod.Day, search: String = "", tag: String = "",
        from: LocalDate? = null, to: LocalDate? = null
    ) = indexEntries(entries, section, leap, leap, period, search, tag, from, to)

    @Test fun dayOrderAcrossInternationalDateLine() {
        val earlier = entry("2024-02-29T11:00:00Z", "Pacific/Kiritimati")
        val later = entry("2024-02-29T12:00:00Z", "Pacific/Honolulu")
        val result = query(listOf(later, earlier))
        assertEquals(listOf(leap.plusDays(1), leap), result.days.keys.toList())
        assertEquals(earlier, result.days.values.first().single())
        assertEquals(4, result.rows.map { it.key }.distinct().size)
    }

    @Test fun repeatedLocalTimeInAutumnKeepsBothEntries() {
        val early = entry("2024-11-03T05:30:00Z", "America/New_York")
        val late = entry("2024-11-03T06:30:00Z", "America/New_York")
        val result = query(listOf(early, late))
        assertEquals(listOf(late, early), result.days.values.single())
    }

    @Test fun leapDayAnniversaryAndPhotoReview() {
        val old = entry("2020-02-29T18:00:00Z").copy(photos = listOf("test-image"))
        val now = entry("2024-02-29T18:00:00Z")
        val all = listOf(old, now, entry("2023-02-28T18:00:00Z"))
        assertEquals(listOf(old), query(all, Section.Review, ReviewPeriod.Anniversary).days.values.single())
        assertEquals(listOf(now), query(all, Section.Review, ReviewPeriod.Year).days.values.single())
        assertEquals(listOf(old), query(all, Section.Review, ReviewPeriod.Photos).days.values.single())
    }

    @Test fun filtersIntersectByExactTagAndInclusiveLocalDate() {
        val target = entry("2024-02-28T16:00:00Z", "Asia/Shanghai", "Apricot")
            .copy(tags = "春，#旅行, ＃海边", favorite = true)
        val trashed = target.copy(id = "other", deleted = true)
        val all = listOf(target, trashed)
        val result = query(all, Section.Search, search = "APR", tag = "旅行", from = leap, to = leap)
        assertEquals(listOf(target), result.days.values.single())
        assertEquals(setOf("春", "旅行", "海边"), result.tags.toSet())
        assertEquals(0, query(all, Section.Search, tag = "旅").count)
        assertEquals(0, query(all, Section.Search, to = leap.minusDays(1)).count)
        assertEquals(listOf(target), query(all, Section.Favorites).days.values.single())
        assertEquals(listOf(trashed), query(all, Section.Trash).days.values.single())
        assertTrue(query(all, Section.Calendar).rows.isEmpty())
    }

    @Test fun buildTimelineAndSearchLargeHistory() {
        for (count in listOf(100, 1_000, 10_000)) {
            val start = Instant.parse("2024-02-29T22:00:00Z").toEpochMilli()
            val data = List(count) { i ->
                Entry(id = i.toString(), time = start - i * 43_200_000L,
                    zone = "UTC", tags = "#春 海风", text = if (i == 0) "雪".repeat(120_000) else "海边 $i")
            }
            val home = measureNanoTime {
                assertEquals(count + count / 2, query(data).rows.size)
            }
            val filtered = measureNanoTime {
                assertEquals(1, query(data, Section.Search, search = "雪", tag = "海风").count)
            }
            println("JournalIndex count=$count timelineMs=${home / 1e6} filteredMs=${filtered / 1e6}")
        }
    }
}
