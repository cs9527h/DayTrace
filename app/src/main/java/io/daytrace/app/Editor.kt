package io.daytrace.app

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.net.Uri
import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

@Composable
fun Editor(
    initial: Entry,
    store: Store,
    compact: Boolean,
    onClose: () -> Unit,
    onSaved: () -> Unit,
    onView: (List<String>, Int) -> Unit,
    onError: (Throwable) -> Unit
) {
    val holder = viewModel<EditorHolder>()
    val session = remember(initial.id) { holder.open(initial, store) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember(session) { FocusRequester() }
    val reveal = remember(session) { Animatable(0f) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var options by rememberSaveable { mutableStateOf(false) }
    var discard by rememberSaveable { mutableStateOf(false) }
    var preparingCamera by remember(session) { mutableStateOf(false) }
    var cameraUri by rememberSaveable { mutableStateOf<Uri?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) {
        session.attach(it, compact)
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        cameraUri?.let { uri ->
            val cleanup: () -> Unit = {
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { context.contentResolver.delete(uri, null, null) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        onError(e)
                    }
                }
                Unit
            }
            if (ok) session.attach(listOf(uri), compact, cleanup) else cleanup()
        }
        cameraUri = null
    }

    BackHandler { if (!preparingCamera) session.finish(Finish.CLOSE) }
    LaunchedEffect(session, session.completed) {
        val action = session.completed
        if (action == null) {
            reveal.animateTo(1f, tween(160))
            return@LaunchedEffect
        }
        keyboard?.hide()
        reveal.animateTo(0f, tween(100))
        holder.release(session)
        if (action == Finish.SAVE) onSaved() else onClose()
    }
    LaunchedEffect(session.error) {
        session.error?.let {
            session.error = null
            onError(it)
        }
    }

    val entry = session.entry
    val colors = MaterialTheme.colorScheme
    val title = tr("写日记", "寫日記", "Write an entry")
    val bodyLabel = tr("日记正文", "日記內文", "Entry text")
    val closeLabel = tr("返回并保留草稿", "返回並保留草稿", "Close and keep draft")
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier.fillMaxSize().graphicsLayer { alpha = reveal.value }
                .background(Color.Black.copy(alpha = .5f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() }, indication = null,
                    onClickLabel = closeLabel, enabled = !session.busy && !preparingCamera
                ) { session.finish(Finish.CLOSE) }
        )
        BoxWithConstraints(
            Modifier.fillMaxSize().safeDrawingPadding().imePadding(),
            contentAlignment = Alignment.BottomCenter
        ) {
            val short = maxHeight < 340.dp
            val tiny = maxHeight < 150.dp
            val showPhotos = maxHeight >= 220.dp
            val wideToolbar = maxWidth >= 360.dp
            Surface(
                modifier = Modifier.widthIn(max = 740.dp).fillMaxWidth()
                    .graphicsLayer {
                        alpha = reveal.value
                        translationY = (1f - reveal.value) * 64.dp.toPx()
                    }
                    .semantics { paneTitle = title }.testTag("editor.sheet"),
                shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
                color = colors.surface
            ) {
                Column(if (expanded) Modifier.fillMaxHeight() else Modifier) {
                    if (!tiny) {
                        Row(
                            Modifier.fillMaxWidth().padding(start = 12.dp, end = 6.dp, top = 3.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            EditorDate(entry, Modifier.weight(1f)) { session.update(session.entry.copy(time = it)) }
                            EditorTool(Tool.Undo, tr("撤销", "復原", "Undo"), session.canUndo,
                                colors.onSurfaceVariant, session::undoText)
                            EditorTool(Tool.Redo, tr("重做", "重做", "Redo"), session.canRedo,
                                colors.onSurfaceVariant, session::redoText)
                            EditorTool(
                                if (expanded) Tool.Collapse else Tool.Expand,
                                if (expanded) tr("收起", "收合", "Collapse") else tr("展开", "展開", "Expand"),
                                tint = colors.onSurfaceVariant
                            ) { expanded = !expanded }
                        }
                    }
                    // Request focus only after the sheet has subcomposed its field.
                    LaunchedEffect(session) {
                        if (session.finishing == null && cameraUri == null && !options && !discard) {
                            focus.requestFocus()
                            keyboard?.show()
                        }
                    }
                    BasicTextField(
                        value = session.body,
                        onValueChange = session::edit,
                        modifier = Modifier.fillMaxWidth().weight(1f, fill = expanded)
                            .padding(horizontal = 16.dp, vertical = if (short) 2.dp else 8.dp)
                            .focusRequester(focus).semantics { contentDescription = bodyLabel }.testTag("editor.body"),
                        readOnly = session.finishing != null,
                        minLines = when {
                            short -> 3
                            entry.photos.isNotEmpty() -> 4
                            else -> 6
                        },
                        textStyle = MaterialTheme.typography.bodyLarge.copy(
                            fontSize = 18.sp, lineHeight = 28.sp, color = colors.onSurface
                        ),
                        cursorBrush = SolidColor(colors.primary),
                        decorationBox = { field ->
                            Box {
                                if (session.body.text.isEmpty() && entry.photos.isEmpty()) {
                                    Text(
                                        tr("写下这一刻…", "寫下這一刻…", "Write about this moment…"),
                                        style = MaterialTheme.typography.bodyLarge.copy(fontSize = 18.sp, lineHeight = 28.sp),
                                        color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.clearAndSetSemantics { }
                                    )
                                }
                                field()
                            }
                        }
                    )
                    if (!short) {
                        val details = listOf(entry.mood, entry.weather, entry.tags).filter { it.isNotBlank() }
                        if (details.isNotEmpty()) {
                            Text(
                                details.joinToString("  ·  "), color = colors.primary,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.clickable { options = true }.padding(horizontal = 24.dp, vertical = 8.dp)
                            )
                        }
                    }
                    if (entry.photos.isNotEmpty() && showPhotos) {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = if (short) 4.dp else 10.dp)
                        ) {
                            itemsIndexed(entry.photos, key = { _, id -> id }) { index, id ->
                                Box {
                                    Photo(store, id, Modifier.size(if (short) 56.dp else 84.dp).clip(RoundedCornerShape(10.dp))
                                        .clickable { keyboard?.hide(); onView(entry.photos, index) })
                                    IconButton(
                                        onClick = { session.update(session.entry.copy(photos = session.entry.photos - id)) },
                                        modifier = Modifier.align(Alignment.TopEnd).size(40.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.Close, tr("移除照片", "移除相片", "Remove photo"),
                                            modifier = Modifier.size(24.dp).background(colors.surface, CircleShape).padding(4.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                    val progress = session.importing
                    if (session.draftFailed) {
                        Text(
                            tr("草稿写入失败 · 重试", "草稿寫入失敗 · 重試", "Draft failed · Retry"),
                            color = colors.error, style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.clickable { session.persist() }.padding(horizontal = 16.dp)
                        )
                    } else if (progress != null) {
                        if (progress.second == 1) LinearProgressIndicator(Modifier.fillMaxWidth())
                        else LinearProgressIndicator(
                            progress = { (progress.first - 1f) / progress.second },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val enabled = !session.busy && !preparingCamera && cameraUri == null && entry.photos.size < 256
                            EditorTool(Tool.Photo, tr("选择照片", "選取相片", "Add photos"), enabled) {
                                try {
                                    picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                } catch (e: Exception) {
                                    onError(e)
                                }
                            }
                            EditorTool(Tool.Camera, tr("拍照", "拍照", "Take a photo"), enabled) {
                                // Reserve this request before dispatching I/O. Two rapid taps
                                // must never let one camera callback consume another file.
                                if (preparingCamera || cameraUri != null || session.busy) return@EditorTool
                                preparingCamera = true
                                scope.launch {
                                    try {
                                        val uri = withContext(Dispatchers.IO) {
                                            val dir = File(context.cacheDir, "camera")
                                            check(dir.isDirectory || dir.mkdirs())
                                            val target = File(dir, "${UUID.randomUUID()}.jpg")
                                            FileProvider.getUriForFile(context, "${context.packageName}.files", target)
                                        }
                                        cameraUri = uri
                                        camera.launch(uri)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        cameraUri = null
                                        onError(e)
                                    } finally {
                                        preparingCamera = false
                                    }
                                }
                            }
                            EditorTool(Tool.Tag, tr("标签、心情和天气", "標籤、心情和天氣", "Tags, mood and weather")) {
                                options = true
                            }
                            VerticalDivider(Modifier.height(18.dp).padding(horizontal = 4.dp))
                            Formatting(session)
                            if (wideToolbar) {
                                EditorTool(Tool.Bullet, tr("项目符号", "項目符號", "Bullet")) {
                                    session.edit(prefixLines(session.body, "• "))
                                }
                            }
                            MoreEditorActions(session, preparingCamera) { discard = true }
                        }
                        if (session.finishing == Finish.SAVE) {
                            CircularProgressIndicator(Modifier.padding(14.dp).size(20.dp), strokeWidth = 2.dp)
                        } else {
                            EditorTool(Tool.Save, tr("保存", "儲存", "Save"), session.canSave && !session.busy && !preparingCamera) {
                                session.finish(Finish.SAVE)
                            }
                        }
                    }
                }
            }
        }
    }
    if (options) DetailsDialog(session) { options = false }
    if (discard) {
        AlertDialog(
            onDismissRequest = { discard = false },
            title = { Text(tr("放弃草稿？", "放棄草稿？", "Discard draft?")) },
            text = {
                Text(tr("未保存的修改将被删除。已保存的内容保持不变。", "未儲存的修改將被刪除。已儲存的內容保持不變。",
                    "Unsaved changes will be deleted. Previously saved entries are kept."))
            },
            confirmButton = {
                TextButton(onClick = { discard = false; session.finish(Finish.DISCARD) }) {
                    Text(tr("放弃", "放棄", "Discard"), color = colors.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { discard = false }) { Text(tr("取消", "取消", "Cancel")) }
            }
        )
    }
}

@Composable
private fun EditorDate(entry: Entry, modifier: Modifier, onPick: (Long) -> Unit) {
    val context = LocalContext.current
    val locale = uiLocale()
    val date = remember(entry.time, entry.zone) {
        Instant.ofEpochMilli(entry.time).atZone(ZoneId.of(entry.zone))
    }
    var picker by remember { mutableStateOf<String?>(null) }
    Row(
        modifier, horizontalArrangement = Arrangement.Start,
        verticalAlignment = Alignment.CenterVertically
    ) {
        val pattern = tr("yyyy年M月d日", "yyyy年M月d日", "d MMM yyyy")
        Text(
            date.format(DateTimeFormatter.ofPattern(pattern, locale)),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false).clickable { picker = "date" }
                .padding(vertical = 14.dp, horizontal = 4.dp)
        )
        Text(
            date.format(DateTimeFormatter.ofPattern("HH:mm", locale)),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.clickable { picker = "time" }.padding(vertical = 14.dp, horizontal = 4.dp)
        )
    }
    if (picker != null) {
        DisposableEffect(picker, context) {
            fun confirm(value: ZonedDateTime) = onPick(value.toInstant().toEpochMilli())
            val dialog = if (picker == "date") {
                DatePickerDialog(
                    context,
                    { _, y, m, d -> confirm(date.with(LocalDate.of(y, m + 1, d))) },
                    date.year, date.monthValue - 1, date.dayOfMonth
                )
            } else {
                TimePickerDialog(context, { _, h, m ->
                    confirm(date.withHour(h).withMinute(m))
                }, date.hour, date.minute, DateFormat.is24HourFormat(context))
            }
            dialog.setOnDismissListener { picker = null }
            dialog.show()
            onDispose { dialog.setOnDismissListener(null); dialog.dismiss() }
        }
    }
}

@Composable
private fun Formatting(session: EditorSession) {
    var open by remember { mutableStateOf(false) }
    Box {
        val label = tr("文字格式", "文字格式", "Formatting")
        IconButton(onClick = { open = true }, modifier = Modifier.semantics { contentDescription = label }) {
            Text("Aa", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for ((prefix, title) in listOf(
                "• " to tr("项目符号", "項目符號", "Bullet"),
                "☐ " to tr("方框", "方框", "Box"),
                "│ " to tr("引用", "引用", "Quote")
            )) {
                DropdownMenuItem(
                    text = { Text(prefix + title) },
                    onClick = { open = false; session.edit(prefixLines(session.body, prefix)) }
                )
            }
        }
    }
}

@Composable
private fun MoreEditorActions(session: EditorSession, preparingCamera: Boolean, onDiscard: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, enabled = !session.busy && !preparingCamera, modifier = Modifier.testTag("editor.more")) {
            Icon(Icons.Default.MoreVert, tr("更多", "更多", "More"), tint = MaterialTheme.colorScheme.primary)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = {
                    Text(
                        if (session.draftWritten) tr("草稿已存 · 返回", "草稿已存 · 返回", "Draft saved · Close")
                        else tr("保留草稿并返回", "保留草稿並返回", "Keep draft and close")
                    )
                },
                onClick = { open = false; session.finish(Finish.CLOSE) },
                modifier = Modifier.testTag("editor.close")
            )
            val favorite = session.entry.favorite
            DropdownMenuItem(
                text = { Text(if (favorite) tr("取消收藏", "取消收藏", "Unfavorite") else tr("收藏", "收藏", "Favorite")) },
                onClick = { open = false; session.update(session.entry.copy(favorite = !favorite)) },
                modifier = Modifier.testTag("editor.favorite")
            )
            DropdownMenuItem(
                text = { Text(tr("放弃草稿", "放棄草稿", "Discard draft"), color = MaterialTheme.colorScheme.error) },
                onClick = { open = false; onDiscard() }
            )
        }
    }
}

@Composable
private fun DetailsDialog(session: EditorSession, done: () -> Unit) {
    AlertDialog(
        onDismissRequest = done,
        title = { Text(tr("更多细节", "更多細節", "Details")) },
        text = {
            val entry = session.entry
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    entry.tags, { session.update(session.entry.copy(tags = it)) },
                    label = { Text(tr("标签 · 空格分隔", "標籤 · 空格分隔", "Tags · separate with spaces")) },
                    singleLine = true
                )
                OutlinedTextField(
                    entry.mood, { session.update(session.entry.copy(mood = it)) },
                    label = { Text(tr("心情", "心情", "Mood")) }, singleLine = true
                )
                OutlinedTextField(
                    entry.weather, { session.update(session.entry.copy(weather = it)) },
                    label = { Text(tr("天气", "天氣", "Weather")) }, singleLine = true
                )
            }
        },
        confirmButton = { TextButton(onClick = done) { Text(tr("完成", "完成", "Done")) } }
    )
}
