package io.daytrace.app

import java.time.YearMonth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CalendarMonthsTest {
    @Test fun leapDayMonthRolloverAndFloor() {
        val january = YearMonth.of(2024, 1)
        val months = CalendarMonths(january)
        assertEquals(0, months.index(january.minusMonths(1)))
        assertEquals(-1, months.weekAt(0)) // 首月也有月份大标题行
        var row = 0
        repeat(1200) { n ->
            val month = january.plusMonths(n.toLong())
            assertEquals(row, months.index(month))
            assertEquals(month, months.monthAt(row))
            assertEquals(-1, months.weekAt(row++))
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

    @Test fun pastYearSelectableByRebasingStart() {
        // 日历停在当前月时去年不在范围内；选中去年后起点挪到
        // 去年年初，去年每个月都定位得到，不被当前月锁死。
        val current = CalendarMonths(YearMonth.of(2027, 1))
        val picked = YearMonth.of(2026, 12)
        assertFalse(current.contains(picked))
        assertTrue(current.contains(YearMonth.of(2027, 1)))
        assertEquals(YearMonth.of(2026, 1), calendarStartFor(picked))
        val rebased = CalendarMonths(calendarStartFor(picked))
        assertTrue(rebased.contains(picked))
        assertTrue(rebased.index(picked) > 0)
        assertEquals(picked, rebased.monthAt(rebased.index(picked)))
        // 挪过去后今年仍在范围内，点底栏回今天照样定位得到。
        assertTrue(rebased.contains(YearMonth.of(2027, 1)))
    }
}
