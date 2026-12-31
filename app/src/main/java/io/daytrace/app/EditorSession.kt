package io.daytrace.app

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Keeps the cursor, pending imports and the single writer alive across rotations. */
internal class EditorHolder : ViewModel() {
    private var active: EditorSession? = null

    fun open(initial: Entry, store: Store): EditorSession {
        val old = active
        if (old != null && old.entry.id == initial.id) return old
        return EditorSession(initial, store, viewModelScope).also { active = it }
    }

    fun release(session: EditorSession) {
        if (active === session) active = null
    }
}

internal enum class Finish { CLOSE, SAVE, DISCARD }

internal class EditorSession(
    initial: Entry,
    private val store: Store,
    private val scope: CoroutineScope
) {
    var entry by mutableStateOf(initial)
        private set
    var body by mutableStateOf(TextFieldValue(initial.text, TextRange(initial.text.length)))
        private set
    var importing by mutableStateOf<Pair<Int, Int>?>(null)
        private set
    var error by mutableStateOf<Throwable?>(null)
    var completed by mutableStateOf<Finish?>(null)
        private set
    var finishing by mutableStateOf<Finish?>(null)
        private set
    var draftFailed by mutableStateOf(false)
        private set
    var draftWritten by mutableStateOf(false)
        private set

    private val initialTime = initial.time
    private var changed = false
    private var writing = false
    private var pending = false
    val busy get() = importing != null || finishing != null
    val canSave get() = entry.text.isNotBlank() || entry.photos.isNotEmpty()

    // Never put journal text or history in a saved-state bundle. Bound retained text
    // independently of the number of operations so long entries remain affordable.
    private val undo = mutableStateListOf<TextFieldValue>()
    private val redo = mutableStateListOf<TextFieldValue>()
    val canUndo get() = undo.isNotEmpty()
    val canRedo get() = redo.isNotEmpty()

    private fun rememberText(stack: MutableList<TextFieldValue>) {
        stack.add(body.copy(composition = null))
        while (stack.size > 1 && (stack.size > 40 || stack.sumOf { it.text.length } > 524288)) {
            stack.removeAt(0)
        }
    }

    fun edit(value: TextFieldValue) {
        if (finishing != null || value == body) return
        if (body.text != value.text) {
            if (body.composition == null || undo.isEmpty()) rememberText(undo)
            redo.clear()
        }
        applyBody(value)
    }

    fun undoText() {
        if (!canUndo || finishing != null) return
        rememberText(redo)
        applyBody(undo.removeAt(undo.lastIndex))
    }

    fun redoText() {
        if (!canRedo || finishing != null) return
        rememberText(undo)
        applyBody(redo.removeAt(redo.lastIndex))
    }

    private fun applyBody(value: TextFieldValue) {
        body = value
        if (value.text != entry.text) update(entry.copy(text = value.text))
    }

    fun update(value: Entry) {
        if (finishing != null || entry == value) return
        entry = value
        changed = true
        persist()
    }

    fun attach(uris: List<Uri>, compact: Boolean, onComplete: () -> Unit = {}) {
        if (busy || uris.isEmpty()) {
            onComplete()
            return
        }
        if (uris.size + entry.photos.size > 256) {
            error = IllegalArgumentException("At most 256 photos per entry")
            onComplete()
            return
        }
        importing = 1 to uris.size
        scope.launch {
            try {
                uris.forEachIndexed { index, uri ->
                    importing = (index + 1) to uris.size
                    try {
                        val id = store.importPhoto(uri, compact)
                        update(entry.copy(photos = entry.photos + id))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // A provider can revoke just one of the selected URIs.
                        error = e
                    }
                }
            } finally {
                importing = null
                onComplete()
            }
        }
    }

    fun finish(action: Finish) {
        if (busy || (action == Finish.SAVE && !canSave)) return
        finishing = action
        persist()
    }

    /**
     * Main-thread state machine. Conflate intermediate keystrokes during a database
     * write. A terminal action waits behind any in-flight draft so a stale write
     * cannot recreate a draft after save/discard. Store moves I/O off the UI thread.
     */
    fun persist() {
        pending = true
        draftWritten = false
        if (writing) return
        writing = true
        scope.launch {
            try {
                while (pending) {
                    pending = false
                    val action = finishing
                    val snapshot = entry
                    try {
                        when (action) {
                            Finish.SAVE -> { store.save(snapshot); SyncScheduler.enqueueAfterSave(store.context) }
                            Finish.DISCARD -> store.putDraft(null)
                            Finish.CLOSE -> if (changed) {
                                store.putDraft(snapshot.takeIf {
                                    canSave || it.favorite || it.time != initialTime || it.tags.isNotBlank() ||
                                        it.mood.isNotBlank() || it.weather.isNotBlank()
                                })
                            }
                            null -> store.putDraft(snapshot)
                        }
                        draftFailed = false
                        draftWritten = !pending
                        completed = action
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (!pending) {
                            draftFailed = true
                            finishing = null
                            error = e
                        }
                    }
                }
            } finally {
                writing = false
            }
        }
    }
}

/** Apply or remove a plain-text line prefix. Keep the selected text selected. */
internal fun prefixLines(value: TextFieldValue, prefix: String): TextFieldValue {
    val s = value.text
    val first = s.lastIndexOf('\n', value.selection.min - 1) + 1
    val end = value.selection.max
    val last = if (end > value.selection.min && s[end - 1] == '\n') end - 1 else end
    val stop = s.indexOf('\n', last).let { if (it < 0) s.length else it }
    val lines = s.substring(first, stop).split('\n')
    val remove = lines.all { it.startsWith(prefix) }
    val content = lines.joinToString("\n") { if (remove) it.removePrefix(prefix) else prefix + it }
    fun adjust(offset: Int): Int {
        val preceding = s.substring(first, minOf(offset, stop))
        val count = 1 + preceding.count { it == '\n' }
        if (!remove) return offset + count * prefix.length
        val col = offset - first - 1 - preceding.lastIndexOf('\n')
        return offset - (count - 1) * prefix.length - col.coerceAtMost(prefix.length)
    }
    return TextFieldValue(
        s.replaceRange(first, stop, content),
        TextRange(adjust(value.selection.start), adjust(value.selection.end))
    )
}
