package io.daytrace.app

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EditorFlowTest {
    @get:Rule val ui = createComposeRule()

    @Test fun createCloseResumeAndSave() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".debug"))
        val store = Store.get(context)
        check(runBlocking { store.draft() } == null) { "Run on disposable emulator with empty draft" }
        val fresh = Entry()
        val editing = mutableStateOf<Entry?>(fresh)
        var saved = false
        ui.setContent {
            MaterialTheme {
                editing.value?.let { entry ->
                    Editor(
                        entry, store, false, onClose = { editing.value = null },
                        onSaved = { saved = true; editing.value = null },
                        onView = { _, _ -> error("Unexpected viewer") }, onError = { throw it }
                    )
                }
            }
        }
        ui.onNodeWithTag("editor.save").assertIsNotEnabled()
        ui.onNodeWithTag("editor.body").assertIsFocused().performTextInput("River")
        ui.onNodeWithTag("editor.undo").performClick()
        ui.onNodeWithTag("editor.save").assertIsNotEnabled()
        ui.onNodeWithTag("editor.redo").performClick()
        ui.onNodeWithTag("editor.body").assertTextEquals("River")
        ui.onNodeWithTag("editor.expand").performClick()
        ui.onNodeWithTag("editor.collapse").performClick()
        ui.onNodeWithTag("editor.more").performScrollTo().performClick()
        ui.onNodeWithTag("editor.close").performClick()
        ui.waitUntil(10_000) { ui.waitForIdle(); editing.value == null }
        assertFalse(saved)
        val draft = runBlocking { requireNotNull(store.draft()) }
        assertEquals("River", draft.text)
        assertEquals(fresh.id, draft.id)
        ui.runOnIdle { editing.value = draft }
        ui.onNodeWithTag("editor.body").assertTextEquals("River").performTextInput(" bank")
        ui.onNodeWithTag("editor.save").performClick()
        ui.waitUntil(10_000) { ui.waitForIdle(); editing.value == null }
        assertTrue(saved)
        runBlocking {
            assertNull(store.draft())
            assertEquals("River bank", store.entries.first().single { it.id == fresh.id }.text)
            store.trash(setOf(fresh.id), true)
            store.purge(setOf(fresh.id))
        }
    }
}
