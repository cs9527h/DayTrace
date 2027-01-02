package io.daytrace.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class JournalFlowTest {
    @get:Rule val ui = createComposeRule()

    private fun awaitText(label: String) {
        ui.waitUntil(15_000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun firstCalendarTapShowsBothEntriesWhenTodayIsEmpty() {
        val store = Store.get(InstrumentationRegistry.getInstrumentation().targetContext)
        val today = LocalDate.now()
        val date = if (today.dayOfMonth == 1) today.plusDays(1) else today.minusDays(1)
        val noon = date.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val entries = listOf(Entry(text = "Lake", time = noon), Entry(text = "Hill", time = noon + 60_000))
        ui.setContent {
            JournalTheme(Appearance(2, 1.1f, false, true, "en")) {
                Journal(entries, store, true, false, {}, {}, {}, { _, _ -> }, { throw it })
            }
        }
        val cell = "${date.format(DateTimeFormatter.ofPattern("EEE, d MMM uuuu", Locale.ENGLISH))} · Show day · 2"
        ui.waitUntil(15_000) { ui.onAllNodesWithContentDescription(cell).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription(cell).performScrollTo().performClick()
        awaitText("Hill")
        ui.onNodeWithText("Lake").performScrollTo().assertIsDisplayed()
        // No "Today" button by design: go back to the calendar and tap
        // today's own (empty) date cell, the path a user actually takes.
        ui.onNodeWithContentDescription("Back").performClick()
        val todayCell = "${today.format(DateTimeFormatter.ofPattern("EEE, d MMM uuuu", Locale.ENGLISH))} · Show day · 0"
        ui.waitUntil(15_000) { ui.onAllNodesWithContentDescription(todayCell).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription(todayCell).performScrollTo().performClick()
        awaitText("Write about this day")
        ui.onNodeWithText("Hill").assertDoesNotExist()
    }

    @Test fun timelineCalendarAndSearch() {
        val store = Store.get(InstrumentationRegistry.getInstrumentation().targetContext)
        val now = LocalDate.now()
        val rows = listOf(
            Entry(text = "River walk", tags = "outside"),
            Entry(text = "Yesterday", time = now.minusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli())
        )
        var editing: String? = null
        ui.setContent {
            JournalTheme(Appearance(2, 1.1f, false, false, "en")) {
                Journal(rows, store, false, false, {}, { editing = it.id }, {}, { _, _ -> }, { throw it })
            }
        }
        awaitText("River walk")
        ui.onNodeWithText("River walk").performClick()
        ui.onNodeWithContentDescription("Edit").performClick()
        ui.runOnIdle { assertEquals(rows.first().id, editing) }
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithContentDescription("Calendar").performClick()
        val label = now.format(DateTimeFormatter.ofPattern("MMMM uuuu", Locale.ENGLISH))
        awaitText(label)
        ui.onNodeWithText(label).performClick()
        ui.onNodeWithText("Choose month").assertIsDisplayed()
        ui.onNodeWithText("Cancel").performClick()
        val day = "${now.format(DateTimeFormatter.ofPattern("EEE, d MMM uuuu", Locale.ENGLISH))} · Show day · 1"
        ui.waitUntil(15_000) { ui.onAllNodesWithContentDescription(day).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription(day).performScrollTo().assertIsDisplayed().performClick()
        ui.waitForIdle()
        awaitText("River walk")
        ui.onNodeWithContentDescription("New entry").assertIsDisplayed()
        ui.onNodeWithContentDescription("Back").performClick()
        ui.onNodeWithContentDescription("Timeline").performClick()
        ui.onNodeWithContentDescription("Search").performClick()
        ui.onNode(hasSetTextAction()).performTextInput("unrelated")
        awaitText("No matching entries")
        ui.onNode(hasSetTextAction()).performTextReplacement("river")
        awaitText("River walk")
        ui.onNodeWithText("Yesterday").assertDoesNotExist()
    }
}
