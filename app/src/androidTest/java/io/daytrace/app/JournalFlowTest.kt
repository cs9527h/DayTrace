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
        ui.runOnIdle { assertEquals(rows.first().id, editing) }
        ui.onNodeWithText("Calendar").performClick()
        ui.waitUntil(15_000) {
            ui.onAllNodesWithContentDescription("Previous month").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithContentDescription("Previous month").performClick()
        awaitText(now.minusMonths(1).format(DateTimeFormatter.ofPattern("MMMM uuuu", Locale.ENGLISH)))
        ui.onNodeWithText("Timeline").performClick()
        ui.onNodeWithContentDescription("Search").performClick()
        ui.onNode(hasSetTextAction()).performTextInput("unrelated")
        awaitText("No matching entries")
        ui.onNode(hasSetTextAction()).performTextReplacement("river")
        awaitText("River walk")
        ui.onNodeWithText("Yesterday").assertDoesNotExist()
    }
}
