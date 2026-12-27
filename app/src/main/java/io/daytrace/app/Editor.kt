package io.daytrace.app

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.net.Uri
import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.viewmodel.compose.viewModel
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
    val focus = remember { FocusRequester() }
    var options by rememberSaveable { mutableStateOf(false) }
    var discard by rememberSaveable { mutableStateOf(false) }
    var cameraUri by rememberSaveable { mutableStateOf<Uri?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) {
        session.attach(it, compact)
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        cameraUri?.let { uri ->
            val cleanup: () -> Unit = {
                scope.launch(Dispatchers.IO) { context.contentResolver.delete(uri, null, null) }
                Unit
            }
            if (ok) session.attach(listOf(uri), compact, cleanup) else cleanup()
        }
        cameraUri = null
    }

    BackHandler { session.finish(Finish.CLOSE) }
    LaunchedEffect(session) {
        focus.requestFocus()
        keyboard?.show()
    }
    LaunchedEffect(session.completed) {
        val action = session.completed ?: return@LaunchedEffect
        keyboard?.hide()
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
    BoxWithConstraints(
        Modifier.fillMaxSize().background(colors.background).safeDrawingPadding().imePadding(),
        contentAlignment = Alignment.TopCenter
    ) {
        val short = maxHeight < 270.dp
        Column(Modifier.widthIn(max = 720.dp).fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = { session.finish(Finish.CLOSE) }, enabled = !session.busy,
                    modifier = Modifier.testTag("editor.close")
                ) {
                    Icon(Icons.Default.Close, tr("返回并保留草稿", "返回並保留草稿", "Close and keep draft"))
                }
                EditorDate(entry, Modifier.weight(1f)) { session.update(session.entry.copy(time = it)) }
                TextButton(
                    onClick = { session.finish(Finish.SAVE) },
                    enabled = session.canSave && !session.busy,
                    modifier = Modifier.testTag("editor.save")
                ) {
                    if (session.finishing == Finish.SAVE) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    } else {
                        Text(tr("保存", "儲存", "Save"), style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
            BasicTextField(
                value = session.body,
                onValueChange = session::edit,
                modifier = Modifier.fillMaxWidth().weight(1f)
                    .padding(horizontal = 24.dp, vertical = if (short) 0.dp else 12.dp)
                    .focusRequester(focus).testTag("editor.body"),
                readOnly = session.finishing != null,
                textStyle = MaterialTheme.typography.bodyLarge.copy(
                    fontSize = 18.sp, lineHeight = 30.sp, color = colors.onBackground
                ),
                cursorBrush = SolidColor(colors.primary),
                decorationBox = { field ->
                    Box {
                        if (session.body.text.isEmpty()) {
                            Text(
                                tr("此刻，想记下什么？", "此刻，想記下什麼？", "What’s on your mind?"),
                                color = colors.onSurfaceVariant.copy(alpha = 0.72f),
                                fontSize = 18.sp, lineHeight = 30.sp, maxLines = 1,
                                overflow = TextOverflow.Ellipsis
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
                if (entry.photos.isNotEmpty()) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp)
                    ) {
                        itemsIndexed(entry.photos, key = { _, id -> id }) { index, id ->
                            Box {
                                Photo(store, id, Modifier.size(84.dp).clip(RoundedCornerShape(10.dp))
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
            }
            HorizontalDivider(color = colors.outlineVariant.copy(alpha = .48f))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val enabled = !session.busy && entry.photos.size < 256
                EditorTool(0, tr("选择照片", "選取相片", "Add photos"), enabled) {
                    try {
                        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    } catch (e: Exception) {
                        onError(e)
                    }
                }
                EditorTool(1, tr("拍照", "拍照", "Take a photo"), enabled) {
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
                        } catch (e: Exception) {
                            cameraUri = null
                            onError(e)
                        }
                    }
                }
                Formatting(session)
                EditorTool(2, tr("标签、心情和天气", "標籤、心情和天氣", "Tags, mood and weather"), true) {
                    options = true
                }
                Spacer(Modifier.weight(1f))
                val progress = session.importing
                val message = when {
                    progress != null -> "${progress.first}/${progress.second}"
                    session.draftFailed -> tr("重试", "重試", "Retry")
                    short && entry.photos.isNotEmpty() -> "${entry.photos.size} " + tr("张", "張", "photos")
                    session.draftWritten -> tr("草稿已存", "草稿已存", "Draft saved")
                    else -> ""
                }
                Text(
                    message, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (session.draftFailed) colors.error else colors.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.weight(3f, fill = false)
                        .clickable(enabled = session.draftFailed) { session.persist() }
                )
                MoreEditorActions(session) { discard = true }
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
        modifier, horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        val pattern = tr("yyyy年M月d日", "yyyy年M月d日", "d MMM yyyy")
        Text(
            date.format(DateTimeFormatter.ofPattern(pattern, locale)),
            style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false).clickable { picker = "date" }
                .padding(vertical = 14.dp, horizontal = 4.dp)
        )
        Text(
            date.format(DateTimeFormatter.ofPattern("HH:mm", locale)),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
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
            Text("Aa", style = MaterialTheme.typography.titleMedium)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for ((prefix, title) in listOf(
                "• " to tr("项目符号", "項目符號", "Bullet"),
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
private fun MoreEditorActions(session: EditorSession, onDiscard: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, enabled = !session.busy) {
            Icon(Icons.Default.MoreVert, tr("更多", "更多", "More"))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            val favorite = session.entry.favorite
            DropdownMenuItem(
                text = { Text(if (favorite) tr("取消收藏", "取消收藏", "Unfavorite") else tr("收藏", "收藏", "Favorite")) },
                onClick = { open = false; session.update(session.entry.copy(favorite = !favorite)) }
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

@Composable
private fun EditorTool(kind: Int, label: String, enabled: Boolean, action: () -> Unit) {
    IconButton(onClick = action, enabled = enabled, modifier = Modifier.semantics { contentDescription = label }) {
        val ink = LocalContentColor.current
        Canvas(Modifier.size(24.dp)) {
            val unit = size.width / 24
            val stroke = 1.7f * unit
            fun point(x: Int, y: Int) = Offset(x * unit, y * unit)
            fun line(x: Int, y: Int, x2: Int, y2: Int) =
                drawLine(ink, point(x, y), point(x2, y2), stroke)
            when (kind) {
                0 -> {
                    drawRoundRect(ink, point(3, 3), Size(unit * 18, unit * 18), CornerRadius(unit * 3), style = Stroke(stroke))
                    drawCircle(ink, unit * 1.7f, point(9, 9))
                    line(3, 18, 9, 13)
                    line(9, 13, 12, 16)
                    line(12, 16, 17, 11)
                    line(17, 11, 21, 15)
                }
                1 -> {
                    drawRoundRect(ink, point(2, 6), Size(unit * 20, unit * 14), CornerRadius(unit * 3), style = Stroke(stroke))
                    drawCircle(ink, unit * 4, point(12, 13), style = Stroke(stroke))
                    line(9, 3, 15, 3)
                }
                else -> {
                    line(9, 3, 6, 21)
                    line(18, 3, 15, 21)
                    line(4, 9, 22, 9)
                    line(2, 15, 20, 15)
                }
            }
        }
    }
}
