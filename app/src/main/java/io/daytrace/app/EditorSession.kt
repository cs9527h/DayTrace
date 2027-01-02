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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
    // 正文仅由输入框读取。工具栏、照片和日期只观察非文字字段。
    var metadata by mutableStateOf(initial.copy(text = ""))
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

    /**
     * 保存冲突提示状态：true=已并入同步冲突记录（去冲突界面
     * 处理），false=未加入同步、草稿已保留等待显式选择。
     * null 表示无冲突提示。
     */
    var saveConflict by mutableStateOf<Boolean?>(null)
        private set

    /** 冲突提示确认后是否直达设置里的冲突记录。 */
    var openConflictsAfterClose = false
        private set

    private val initialTime = initial.time
    private val initialEntry = initial

    // 打开时捕获基版本（版本向量 + 载荷摘要），随草稿持久化；
    // 捕获完成前 persist 等待，避免无基版本先行落盘。捕获失败
    // 按 Unknown 处理（保存时冲突保护），绝不放行静默覆盖。
    private val baseDeferred =
        kotlinx.coroutines.CompletableDeferred<io.daytrace.app.sync.DraftBaseState>()
    private var forceSave = false

    init {
        scope.launch {
            val base = try {
                store.captureDraftBase(initialEntry)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                io.daytrace.app.sync.DraftBaseState.Unknown
            }
            baseDeferred.complete(base)
        }
    }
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
        if (value.text != entry.text) {
            entry = entry.copy(text = value.text)
            changed = true
            persist()
        }
    }

    fun update(value: Entry) {
        if (finishing != null || entry == value) return
        entry = value
        metadata = value.copy(text = "")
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
        if (busy || saveConflict != null ||
            (action == Finish.SAVE && !canSave)
        ) return
        finishing = action
        persist()
    }

    /** 未加入同步的冲突：用户显式选择用草稿覆盖当前版本。 */
    fun forceSaveDraft() {
        if (busy || saveConflict != false) return
        saveConflict = null
        forceSave = true
        finishing = Finish.SAVE
        persist()
    }

    /** 未加入同步的冲突：先不处理，继续编辑（草稿保留）。 */
    fun keepEditingAfterConflict() {
        if (saveConflict == false) saveConflict = null
    }

    /** 已并入冲突记录：确认后关闭编辑器，可直达冲突处理界面。 */
    fun acknowledgeSaveConflict(openConflicts: Boolean) {
        if (saveConflict != true) return
        saveConflict = null
        openConflictsAfterClose = openConflicts
        completed = Finish.CLOSE
    }

    private var draftJob: Job? = null

    /**
     * Main-thread state machine. Typing must feel instant like a plain
     * notebook: keystrokes only update in-memory state, the draft hits
     * the database once typing pauses (debounced), never per keystroke.
     * A terminal action (save/close/discard) flushes immediately and
     * waits behind any in-flight draft so a stale write cannot recreate
     * a draft after save/discard. Store moves I/O off the UI thread.
     */
    fun persist() {
        if (finishing != null || draftFailed) {
            flushPersist()
            return
        }
        pending = true
        draftWritten = false
        draftJob?.cancel()
        draftJob = scope.launch {
            delay(DRAFT_DEBOUNCE_MS)
            if (pending) flushPersist()
        }
    }

    private fun flushPersist() {
        draftJob?.cancel()
        draftJob = null
        pending = true
        draftWritten = false
        if (writing) return
        writing = true
        scope.launch {
            try {
                val base = baseDeferred.await()
                while (pending) {
                    pending = false
                    val action = finishing
                    val snapshot = entry
                    try {
                        var conflict: Boolean? = null
                        when (action) {
                            Finish.SAVE -> {
                                val outcome = store.save(snapshot, base, forceSave)
                                forceSave = false
                                when (outcome) {
                                    DraftSaveOutcome.SAVED,
                                    DraftSaveOutcome.ALREADY_CURRENT -> Unit
                                    DraftSaveOutcome.CONFLICT_PRESERVED ->
                                        conflict = true
                                    DraftSaveOutcome.CONFLICT_DRAFT_KEPT ->
                                        conflict = false
                                }
                            }
                            Finish.DISCARD -> store.putDraft(null)
                            Finish.CLOSE -> if (changed) {
                                store.putDraft(snapshot.takeIf {
                                    canSave || it.favorite || it.time != initialTime || it.tags.isNotBlank() ||
                                        it.mood.isNotBlank() || it.weather.isNotBlank()
                                }, base)
                            }
                            null -> store.putDraft(snapshot, base)
                        }
                        draftFailed = false
                        draftWritten = !pending
                        if (conflict != null) {
                            // 冲突已保留双方：停留在编辑器提示用户，
                            // 不关闭、不覆盖。
                            finishing = null
                            saveConflict = conflict
                        } else {
                            completed = action
                        }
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

    private companion object {
        const val DRAFT_DEBOUNCE_MS = 450L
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
