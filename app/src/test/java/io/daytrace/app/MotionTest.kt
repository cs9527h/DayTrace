package io.daytrace.app

import java.time.LocalDate
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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

    // The settled feel is a budget, not a vibe: short travel, small scale,
    // durations long enough that nothing darts. Loosening any of these is
    // what made the interface feel floaty.
    @Test fun arrivalsStayWithinTheSettledBudget() {
        Arrival.entries.forEach { spec ->
            assertTrue(spec.name, abs(spec.x) <= 16)
            assertTrue(spec.name, abs(spec.y) <= 10)
            assertTrue(spec.name, spec.scale in .988f..1.004f)
        }
        assertTrue(Motion.Press in 90..140)
        assertTrue(Motion.State >= 180)
        assertTrue(Motion.Fade > Motion.State)
        // 覆盖页退出有缓冲但不拖沓：长于淡入、短于入场。
        assertTrue(Motion.Exit in (Motion.Fade + 1) until Motion.Page)
        assertTrue(Motion.Page >= 300)
        assertTrue(Motion.Sheet > Motion.Page)
        assertEquals(0f, Motion.Ease.transform(0f), .001f)
        assertEquals(1f, Motion.Ease.transform(1f), .001f)
        // No overshoot and no jump: a quarter through, well under the old
        // curve's 72% of the distance is covered.
        assertTrue(Motion.Ease.transform(.25f) < .68f)
        assertTrue(Motion.Ease.transform(.5f) in .8f.. .95f)
    }

    @Test fun leapDayCrossesMonthInBothDirections() {
        val march = day.copy(date = LocalDate.of(2024, 3, 1))
        assertEquals(Arrival.NextDay, arrival(day, march))
        assertEquals(Arrival.PreviousDay, arrival(march, day))
    }
}
