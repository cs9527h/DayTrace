package io.daytrace.app

import java.time.YearMonth
import org.junit.Assert.assertEquals
import org.junit.Test

class CalendarMonthsTest {
    @Test fun leapDayMonthRolloverAndFloor() {
        val january = YearMonth.of(2024, 1)
        val months = CalendarMonths(january)
        assertEquals(0, months.index(january.minusMonths(1)))
        assertEquals(0, months.weekAt(0))
        var row = 0
        repeat(1200) { n ->
            val month = january.plusMonths(n.toLong())
            assertEquals(row, months.index(month))
            if (n > 0) {
                assertEquals(month, months.monthAt(row))
                assertEquals(-1, months.weekAt(row++))
            }
            val start = month.atDay(1).minusDays((month.atDay(1).dayOfWeek.value % 7).toLong())
            var week = 0
            while (start.plusWeeks(week.toLong()) <= month.atEndOfMonth()) {
                assertEquals(month, months.monthAt(row))
                assertEquals(week++, months.weekAt(row++))
            }
        }
        assertEquals(row, months.size)
        val february = CalendarMonths(january.plusMonths(1))
        assertEquals(0, february.index(january))
        assertEquals(january.plusMonths(1), february.monthAt(0))
    }
}
