package io.daytrace.app

import java.time.*

internal enum class Section { Home, Calendar, Search, Favorites, Review, Trash }
internal enum class ReviewPeriod { Day, Month, Year, Anniversary, Photos }
private val tagSeparator = Regex("[，,＃#\\s]+")
internal fun Entry.tagList() = tags.split(tagSeparator).filter(String::isNotBlank)
private fun Entry.date() = Instant.ofEpochMilli(time).atZone(ZoneId.of(zone)).toLocalDate()
internal data class JournalIndex(
    val days: Map<LocalDate, List<Entry>>,
    val tags: List<String>,
    val count: Int,
    val rows: List<JournalRow>
)

internal sealed interface JournalRow {
    val key: String
    class Heading(val day: LocalDate, val newMonth: Boolean) : JournalRow { override val key = "day-$day" }
    class Record(val entry: Entry, val day: LocalDate, val first: Boolean) : JournalRow { override val key = entry.id }
}

internal fun timelineRows(days: Map<LocalDate, List<Entry>>) = buildList {
    var previous: YearMonth? = null
    days.forEach { (day, list) ->
        val month = YearMonth.from(day)
        add(JournalRow.Heading(day, previous != month))
        list.forEachIndexed { index, entry -> add(JournalRow.Record(entry, day, index == 0)) }
        previous = month
    }
}

internal fun indexEntries(
    entries: List<Entry>, page: Section, day: LocalDate, today: LocalDate,
    period: ReviewPeriod, search: String, tag: String, from: LocalDate?, to: LocalDate?
): JournalIndex {
    val tags = sortedSetOf<String>()
    val needle = search.trim()
    val visible = entries.asSequence().filter { entry ->
        if (entry.deleted != (page == Section.Trash)) return@filter false
        when (page) {
            Section.Favorites -> entry.favorite
            Section.Review -> {
                val date = entry.date()
                when (period) {
                    ReviewPeriod.Day -> date == day
                    ReviewPeriod.Month -> YearMonth.from(date) == YearMonth.from(day)
                    ReviewPeriod.Year -> date.year == day.year
                    ReviewPeriod.Anniversary -> date < today && MonthDay.from(date) == MonthDay.from(today)
                    ReviewPeriod.Photos -> entry.photos.isNotEmpty()
                }
            }
            Section.Search -> {
                val tokens = entry.tagList()
                tags.addAll(tokens)
                (from == null || entry.date() >= from) && (to == null || entry.date() <= to) &&
                    (tag.isEmpty() || tag in tokens) &&
                    listOf(entry.text, entry.tags, entry.mood, entry.weather).any { it.contains(needle, true) }
            }
            else -> true
        }
    }.sortedByDescending { it.time }.toList()
    // Travel and clock changes can make local dates non-monotonic in instant order.
    val days = visible.groupBy { it.date() }.toSortedMap(reverseOrder())
    val rows = if (page == Section.Calendar) emptyList() else timelineRows(days)
    return JournalIndex(days, tags.toList(), visible.size, rows)
}
