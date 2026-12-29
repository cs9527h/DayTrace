package io.daytrace.app

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Test

class MotionTest {
    private val month = Place(Section.Calendar, null, false)
    private val timeline = Place(Section.Home, null, false)
    private val day = month.copy(date = LocalDate.of(2024, 2, 29))

    @Test fun tabReversalAndReselect() {
        assertEquals(Arrival.NextTab, arrival(month, timeline))
        assertEquals(Arrival.PreviousTab, arrival(timeline, month))
        assertEquals(Arrival.Still, arrival(month, month))
    }

    @Test fun detailAndBackKeepTheirOwnDirection() {
        val detail = day.copy(detail = true)
        assertEquals(Arrival.OpenDay, arrival(month, day))
        assertEquals(Arrival.OpenDetail, arrival(day, detail))
        assertEquals(Arrival.Back, arrival(detail, day))
        assertEquals(Arrival.Back, arrival(day, month))
    }

    @Test fun leapDayCrossesMonthInBothDirections() {
        val march = day.copy(date = LocalDate.of(2024, 3, 1))
        assertEquals(Arrival.NextDay, arrival(day, march))
        assertEquals(Arrival.PreviousDay, arrival(march, day))
    }
}
