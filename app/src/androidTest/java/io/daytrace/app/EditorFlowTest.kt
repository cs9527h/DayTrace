package io.daytrace.app

import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import kotlinx.coroutines.awaitCancellation
import java.util.concurrent.atomic.AtomicReference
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

    @Test fun consecutiveEntriesKeepDraftMetadataAndDoNotReuseText() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".debug"))
        val store = Store.get(context)
        check(runBlocking { store.draft() } == null)
        val first = Entry()
        val editing = mutableStateOf<Entry?>(first)
        val saved = mutableListOf<String>()
        ui.setContent {
            JournalTheme(Appearance(2, 1.1f, false, false, "zh-TW")) {
                editing.value?.let { entry ->
                    Editor(entry, store, false, { editing.value = null }, {
                        saved.add(entry.id)
                        editing.value = null
                    }, { _, _ -> error("Unexpected viewer") }, { throw it })
                }
            }
        }
        fun waitForClose() = ui.waitUntil(10_000) { ui.waitForIdle(); editing.value == null }
        fun more() = ui.onNodeWithTag("editor.more").performScrollTo().performClick()
        ui.onNodeWithContentDescription("日記內文").assertIsFocused()
        more()
        ui.onNodeWithTag("editor.favorite").performClick()
        more()
        ui.onNodeWithTag("editor.close").performClick()
        waitForClose()
        val resumed = runBlocking { requireNotNull(store.draft()) }
        assertEquals(first.copy(favorite = true), resumed)
        val entries = listOf(resumed, Entry(time = first.time + 1), Entry(time = first.time + 2))
        val lines = listOf("早安", "又下雨了", "A quiet walk")
        entries.forEachIndexed { index, entry ->
            ui.runOnIdle { editing.value = entry }
            ui.onNodeWithTag("editor.save").assertIsNotEnabled()
            ui.onNodeWithTag("editor.body").assertIsFocused().performTextInput(lines[index])
            ui.onNodeWithTag("editor.save").assertIsDisplayed().performClick()
            waitForClose()
            assertEquals(index + 1, saved.size)
        }
        assertEquals(entries.map { it.id }, saved)
        runBlocking {
            assertNull(store.draft())
            val actual = store.entries.first().associateBy { it.id }
            entries.forEachIndexed { index, entry ->
                assertEquals(entry.copy(text = lines[index]), actual[entry.id])
            }
            val ids = entries.map { it.id }.toSet()
            store.trash(ids, true)
            store.purge(ids)
        }
    }

    /** Exercise the Android input connection. Replacing a composing syllable must
     * not leave intermediate Latin fragments in undo, the draft or a saved entry. */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun chineseCompositionSurvivesExpansionAndUndo() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".debug"))
        val store = Store.get(context)
        check(runBlocking { store.draft() } == null)
        val entry = Entry(text = "去看")
        val active = mutableStateOf(true)
        // Act as the sole IME for this request. Calling View.onCreateInputConnection
        // creates a second writer alongside the emulator keyboard, which can finish
        // our composition on a selection update before the next syllable arrives.
        val connection = AtomicReference<InputConnection?>()
        val ime = PlatformTextInputInterceptor { request, _ ->
            val current = request.createInputConnection(EditorInfo())
            connection.set(current)
            try { awaitCancellation() }
            finally {
                connection.compareAndSet(current, null)
                current.closeConnection()
            }
        }
        ui.setContent {
            InterceptPlatformTextInput(ime) {
                JournalTheme(Appearance(1, 1f, false, true, "zh-CN")) {
                    if (active.value) Editor(entry, store, false, { active.value = false },
                        { active.value = false }, { _, _ -> error("Unexpected preview") }, { throw it })
                }
            }
        }
        val body = ui.onNodeWithTag("editor.body")
        body.assertIsFocused()
        ui.waitUntil(5000) { connection.get() != null }
        val input = requireNotNull(connection.get())
        for (segment in listOf("h", "ha", "hai")) {
            ui.runOnIdle { check(input.setComposingText(segment, 1)) }
            body.assertTextEquals("去看$segment")
        }
        ui.onNodeWithTag("editor.expand").performClick()
        body.assertIsFocused()
        ui.runOnIdle {
            assertSame(input, connection.get())
            check(input.commitText("海", 1))
        }
        body.assertTextEquals("去看海")
        ui.onNodeWithTag("editor.undo").performClick()
        body.assertTextEquals("去看")
        ui.onNodeWithTag("editor.redo").performClick()
        body.assertTextEquals("去看海")
        ui.onNodeWithTag("editor.save").assertIsEnabled().performClick()
        ui.waitUntil(10000) { ui.waitForIdle(); !active.value }
        runBlocking {
            assertNull(store.draft())
            assertEquals("去看海", store.entries.first().single { it.id == entry.id }.text)
            store.trash(setOf(entry.id), true)
            store.purge(setOf(entry.id))
        }
    }
}
