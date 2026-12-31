package io.daytrace.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class NavigationStressTest {
    @get:Rule val ui = createComposeRule()

    @Test fun repeatCalendarDayTimelineAndSearch() {
        val store = Store.get(InstrumentationRegistry.getInstrumentation().targetContext)
        val rows = List(100) { Entry(text = "Trace $it", time = System.currentTimeMillis()-it*86400000L) }
        val today = LocalDate.now()
        ui.setContent {
            JournalTheme(Appearance(2, 1.1f, false, false, "en")) {
                Journal(rows,store,false,false,{}, {}, {}, { _, _ -> }, { throw it })
            }
        }
        fun visible(matcher: SemanticsMatcher) {
            ui.waitUntil(15000) { ui.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        }
        fun tap(label: String) = ui.onNodeWithContentDescription(label).performClick()
        repeat(5) { i ->
            visible(hasText("Trace 0"))
            tap("Calendar")
            val day = "${today.format(DateTimeFormatter.ofPattern("EEE, d MMM uuuu", Locale.ENGLISH))} · Show day · 1"
            visible(hasContentDescription(day))
            ui.onNodeWithContentDescription(day).performScrollTo().performClick()
            visible(hasText("Trace 0"))
            tap("Back")
            tap("Timeline")
            tap("Search")
            ui.onNode(hasSetTextAction()).performTextInput("irrelevant")
            visible(hasText("No matching entries"))
            ui.onNode(hasSetTextAction()).performTextReplacement("Trace ${90+i}")
            visible(hasText("Trace ${90+i}"))
            ui.onNodeWithText("Trace 0").assertDoesNotExist()
            tap("Back")
        }
        visible(hasText("Trace 0"))
    }
}
