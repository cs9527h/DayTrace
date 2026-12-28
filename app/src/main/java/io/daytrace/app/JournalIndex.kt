package io.daytrace.app

import java.time.*

internal enum class Section { Home, Calendar, Search, Favorites, Review, Trash }
internal enum class ReviewPeriod { Day, Month, Year, Anniversary, Photos }
private val tagSeparator = Regex("[，,＃#\\s]+")
internal fun Entry.tagList() = if (tags.isBlank()) emptyList() else tags.split(tagSeparator).filter(String::isNotBlank)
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
                if (tag.isNotEmpty() && tag !in tokens) return@filter false
                if (from != null || to != null) {
                    val date = entry.date()
                    if ((from != null && date < from) || (to != null && date > to)) return@filter false
                }
                needle.isEmpty() || entry.text.contains(needle, true) || entry.tags.contains(needle, true) ||
                    entry.mood.contains(needle, true) || entry.weather.contains(needle, true)
            }
            else -> true
        }
    }.sortedByDescending { it.time }.toList()
    // Travel and clock changes can make local dates non-monotonic in instant order.
    val days = visible.groupBy { it.date() }.toSortedMap(reverseOrder())
    val rows = if (page == Section.Calendar) emptyList() else timelineRows(days)
    return JournalIndex(days, tags.toList(), visible.size, rows)
}

// Freeze the entire query before moving work off the UI thread. A filter changed
// during a large search must never be mixed with the previous text or date range.
internal data class JournalQuery(
    val section: Section, val selected: LocalDate, val today: LocalDate, val period: ReviewPeriod,
    val text: String, val tag: String, val from: LocalDate?, val to: LocalDate?
) {
    fun evaluate(entries: List<Entry>): JournalIndex {
        if (section == Section.Search && text.isBlank() && tag.isBlank() && from == null && to == null) {
            val tags = entries.asSequence().filterNot { it.deleted }.flatMap { it.tagList() }.toSortedSet()
            return JournalIndex(emptyMap(), tags.toList(), 0, emptyList())
        }
        return indexEntries(entries, section, selected, today, period, text, tag, from, to)
    }
}

/** Row zero is the month title. Keep the exact offset when already reading this month. */
internal fun timelineMonthTarget(rows: List<JournalRow>, firstVisible: Int, selected: LocalDate): Int? {
    val target = YearMonth.from(selected)
    val current = when (val row = rows.getOrNull((firstVisible - 1).coerceAtLeast(0))) {
        is JournalRow.Record -> row.day
        is JournalRow.Heading -> row.day
        null -> null
    }
    if (current != null && YearMonth.from(current) == target) return null
    val at = rows.indexOfFirst { it is JournalRow.Heading && YearMonth.from(it.day) == target }
    return when (at) {
        -1 -> null
        0 -> 0
        else -> at + 1
    }
}
