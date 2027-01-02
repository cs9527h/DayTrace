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
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.zIndex
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll



import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.layout
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.math.roundToInt

@Composable
fun Editor(
    initial: Entry,
    store: Store,
    compact: Boolean,
    onClose: () -> Unit,
    onSaved: () -> Unit,
    onView: (List<String>, Int) -> Unit,
    onError: (Throwable) -> Unit,
    onOpenSyncConflicts: () -> Unit = onClose
) {
    val holder = viewModel<EditorHolder>()
    val session = remember(initial.id) { holder.open(initial, store) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember(session) { FocusRequester() }
    val reducedMotion = rememberReducedMotion()
    // 打开不叠入场位移：键盘升起本身就是动效，再加一层 sheet
    // 平移只会和 imePadding 逐帧打架、显得卡。reveal 只管退出。
    val reveal = remember(session) { Animatable(1f) }
    var expanded by rememberSaveable(session) { mutableStateOf(false) }
    val expansion = animateFloatAsState(
        if (expanded) 1f else 0f,
        if (reducedMotion) snap() else tween(Motion.Page, easing = Motion.Ease),
        label = "writing space"
    )
    var options by rememberSaveable(session) { mutableStateOf(false) }
    var discard by rememberSaveable(session) { mutableStateOf(false) }
    var preparingCamera by remember(session) { mutableStateOf(false) }
    var dragPhoto by remember(session) { mutableStateOf<String?>(null) }
    var dragOffset by remember(session) { mutableFloatStateOf(0f) }
    val haptics = LocalHapticFeedback.current
    val photoLabel = tr("照片，长按拖动排序", "相片，長按拖動排序", "Photo, long-press to reorder")
    val moveEarlier = tr("前移", "前移", "Move earlier")
    val moveLater = tr("后移", "後移", "Move later")
    var cameraUri by rememberSaveable { mutableStateOf<Uri?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) {
        session.attach(it, compact)
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        cameraUri?.let { uri ->
            val cleanup: () -> Unit = {
                scope.launch {
                    try {
                        // Rotating away must not strand the camera temp file.
                        withContext(NonCancellable + Dispatchers.IO) {
                            context.contentResolver.delete(uri, null, null)
                        }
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
            if (reducedMotion) reveal.snapTo(1f)
            else reveal.animateTo(1f, tween(Motion.Sheet, easing = Motion.Ease))
            return@LaunchedEffect
        }
        keyboard?.hide()
        // Bound the exit even if a frame stall
        // (or a test clock) holds the tween, the saved entry would stay
        // trapped behind the sheet.
        if (reducedMotion) reveal.snapTo(0f)
        else kotlinx.coroutines.withTimeoutOrNull(1_000) {
            reveal.animateTo(0f, tween(Motion.State, easing = Motion.Ease))
        }
        holder.release(session)
        when {
            action == Finish.SAVE -> onSaved()
            session.openConflictsAfterClose -> onOpenSyncConflicts()
            else -> onClose()
        }
    }
    LaunchedEffect(session.error) {
        session.error?.let {
            session.error = null
            onError(it)
        }
    }

    // IME composition updates belong to WritingField. A changing syllable should
    // not invalidate the photo tray, date picker and every tool in the sheet.
    val entry = session.metadata
    val canUndo by remember(session) { derivedStateOf { session.canUndo } }
    val canRedo by remember(session) { derivedStateOf { session.canRedo } }
    val canSave by remember(session) { derivedStateOf { session.canSave } }
    val colors = MaterialTheme.colorScheme
    val title = tr("写日记", "寫日記", "Write an entry")
    val bodyLabel = tr("日记正文", "日記內文", "Entry text")
    val closeLabel = tr("返回并保留草稿", "返回並保留草稿", "Close and keep draft")
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier.fillMaxSize().background(colors.background)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() }, indication = null,
                    onClickLabel = closeLabel, enabled = !session.busy && !preparingCamera
                ) { session.finish(Finish.CLOSE) }
        )
        val bars = WindowInsets.systemBars.union(WindowInsets.displayCutout)
        val keyboardInsets = WindowInsets.ime
        val density = LocalDensity.current
        BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(bars)) {
            // Only the layout node inside these stable window bounds consumes IME.
            // Avoid subcomposing the whole editor on every keyboard animation frame.
            val height = constraints.maxHeight
            val room by remember(height, density, keyboardInsets, bars) {
                derivedStateOf {
                    val keyboardHeight = (keyboardInsets.getBottom(density) - bars.getBottom(density)).coerceAtLeast(0)
                    with(density) { writingRoom((height - keyboardHeight).toDp()) }
                }
            }
            val short = room < WritingRoom.Normal
            val tiny = room == WritingRoom.Minimal
            val showPhotos = room >= WritingRoom.Photos
            val wideToolbar = maxWidth >= 384.dp
            val tray = animateDpAsState(
                when {
                    !showPhotos || entry.photos.isEmpty() -> 0.dp
                    short -> 66.dp
                    else -> 88.dp
                },
                if (reducedMotion) snap() else tween(Motion.State, easing = Motion.Ease),
                label = "photo row"
            )
            Box(Modifier.fillMaxSize().imePadding(), contentAlignment = Alignment.BottomCenter) {
                Surface(
                    modifier = Modifier.widthIn(max = 740.dp).fillMaxWidth()
                        .graphicsLayer {
                            // Anchor the bottom edge to the system keyboard throughout the reveal.
                            translationY = (1f - reveal.value) * 12.dp.toPx()
                            clip = true
                        }
                        .semantics { paneTitle = title }.testTag("editor.sheet"),
                    shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                    color = colors.surface
                ) {
                    Column {
                        if (!tiny) {
                            Row(
                                Modifier.fillMaxWidth().padding(start = 15.dp, end = 6.dp, top = if (short) 0.dp else 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                EditorDate(entry.time, entry.zone, this@BoxWithConstraints.maxWidth >= 354.dp && density.fontScale <= 1.15f, Modifier.weight(1f)) {
                                    session.update(session.entry.copy(time = it))
                                }
                                EditorTool(Tool.Undo, tr("撤销", "復原", "Undo"), canUndo,
                                    colors.onSurfaceVariant, action = session::undoText)
                                EditorTool(Tool.Redo, tr("重做", "重做", "Redo"), canRedo,
                                    colors.onSurfaceVariant, action = session::redoText)
                                EditorTool(
                                    if (expanded) Tool.Collapse else Tool.Expand,
                                    if (expanded) tr("收起", "收合", "Collapse") else tr("展开", "展開", "Expand"),
                                    tint = colors.onSurfaceVariant
                                ) { expanded = !expanded }
                            }
                        }
                        // Request focus only after the sheet has subcomposed its field.
                        LaunchedEffect(session, options, discard, cameraUri) {
                            if (session.finishing == null && cameraUri == null && !options && !discard) {
                                focus.requestFocus()
                                keyboard?.show()
                            }
                        }
                        WritingField(session, focus, bodyLabel, entry.photos.isEmpty(),
                            short, showPhotos, tray, expansion)
                        if (!short) {
                            // 标签入口常驻可见，不用猜工具栏图标。
                            val details = listOf(entry.mood, entry.weather)
                                .filter { it.isNotBlank() }
                            val tagText = entry.tagList().joinToString("  ") { "#$it" }
                            Text(
                                listOf(tagText.ifBlank {
                                    tr("# 添加标签", "# 新增標籤", "# Add tags")
                                }, details.joinToString("  ·  "))
                                    .filter { it.isNotBlank() }.joinToString("   "),
                                color = if (tagText.isBlank()) colors.primary
                                    else colors.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.clickable(role = Role.Button) { options = true }
                                    .padding(horizontal = 24.dp, vertical = 10.dp)
                            )
                        }
                        if (showPhotos) {
                            LazyRow(
                                modifier = Modifier.fillMaxWidth().layout { measurable, limits ->
                                    val h = tray.value.roundToPx().coerceIn(limits.minHeight, limits.maxHeight)
                                    val row = measurable.measure(limits.copy(minHeight = h, maxHeight = h))
                                    layout(row.width, h) { row.placeRelative(0, 0) }
                                },
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                contentPadding = PaddingValues(horizontal = 20.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                itemsIndexed(entry.photos, key = { _, id -> id }) { index, id ->
                                    val dragging = dragPhoto == id
                                    Box(Modifier.animateItem(
                                        fadeInSpec = null,
                                        placementSpec = if (reducedMotion) null else tween(Motion.State, easing = Motion.Ease),
                                        fadeOutSpec = null
                                    ).zIndex(if (dragging) 1f else 0f)
                                        .graphicsLayer {
                                            translationX = if (dragging) dragOffset else 0f
                                            val lift = if (dragging && !reducedMotion) 1.06f else 1f
                                            scaleX = lift; scaleY = lift
                                        }
                                        .semantics {
                                            contentDescription = photoLabel
                                            customActions = listOf(
                                                CustomAccessibilityAction(moveEarlier) {
                                                    movePhoto(session, id, -1)
                                                },
                                                CustomAccessibilityAction(moveLater) {
                                                    movePhoto(session, id, 1)
                                                }
                                            )
                                        }
                                        .pointerInput(id, short) {
                                            val step = size.width + 8.dp.toPx()
                                            detectDragGesturesAfterLongPress(
                                                onDragStart = {
                                                    dragPhoto = id; dragOffset = 0f
                                                    haptics.performHapticFeedback(
                                                        HapticFeedbackType.LongPress)
                                                },
                                                onDragEnd = { dragPhoto = null; dragOffset = 0f },
                                                onDragCancel = { dragPhoto = null; dragOffset = 0f }
                                            ) { change, amount ->
                                                change.consume()
                                                dragOffset += amount.x
                                                // Swap once the dragged photo passes
                                                // half its neighbour, then rebase the
                                                // offset so it stays under the finger.
                                                while (dragOffset > step / 2 && movePhoto(session, id, 1))
                                                    dragOffset -= step
                                                while (dragOffset < -step / 2 && movePhoto(session, id, -1))
                                                    dragOffset += step
                                            }
                                        }) {
                                        Photo(store, id, Modifier.size(if (short) 56.dp else 74.dp).clip(RoundedCornerShape(10.dp))
                                            .clickable { keyboard?.hide(); onView(entry.photos, index) })
                                        IconButton(
                                            onClick = { session.update(session.entry.copy(photos = session.entry.photos - id)) },
                                            modifier = Modifier.align(Alignment.TopEnd).size(48.dp)
                                        ) {
                                            Ink(
                                                Glyph.Close, tr("移除照片", "移除相片", "Remove photo"),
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
                            if (progress.second == 1 && reducedMotion) Text(
                                tr("导入照片中…", "匯入相片中…", "Importing photo…"),
                                color = colors.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)
                            )
                            else if (progress.second == 1) LinearProgressIndicator(Modifier.fillMaxWidth())
                            else LinearProgressIndicator(
                                progress = { (progress.first - 1f) / progress.second },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        if (!tiny && progress == null) {
                            HorizontalDivider(
                                Modifier.padding(horizontal = 18.dp), thickness = JournalStyle.rule,
                                color = colors.outlineVariant.copy(alpha = .68f)
                            )
                        }
                        Row(
                            Modifier.fillMaxWidth().padding(start = 8.dp, end = 11.dp, top = if (short) 0.dp else 4.dp,
                                bottom = if (short) 0.dp else 5.dp),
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
                                if (short) {
                                    TextButton(onClick = { options = true }) {
                                        Text(tr("# 标签", "# 標籤", "# Tags"), maxLines = 1)
                                    }
                                } else {
                                    EditorTool(Tool.Tag, tr("标签、心情和天气", "標籤、心情和天氣", "Tags, mood and weather")) {
                                        options = true
                                    }
                                }
                                VerticalDivider(
                                    Modifier.height(17.dp).padding(horizontal = 4.dp),
                                    color = colors.outlineVariant
                                )
                                Formatting(session)
                                if (wideToolbar) {
                                    EditorTool(Tool.Bullet, tr("项目符号", "項目符號", "Bullet")) {
                                        session.edit(prefixLines(session.body, "• "))
                                    }
                                }
                                MoreEditorActions(session, preparingCamera) { discard = true }
                            }
                            EditorTool(
                                Tool.Save, tr("保存", "儲存", "Save"),
                                enabled = canSave && !session.busy && !preparingCamera,
                                sending = session.finishing == Finish.SAVE,
                                saved = session.completed == Finish.SAVE
                            ) { session.finish(Finish.SAVE) }
                        }
                    }
                }
            }
        }
    }
    if (options) DetailsDialog(session) { options = false }
    session.saveConflict?.let { preservedInSync ->
        PaperDialog(
            onDismissRequest = {
                if (preservedInSync) session.acknowledgeSaveConflict(false)
                else session.keepEditingAfterConflict()
            },
            title = {
                Text(tr(
                    "这篇日记在别处被改过",
                    "這篇日記在別處被改過",
                    "This entry changed elsewhere"
                ))
            },
            text = {
                Text(
                    if (preservedInSync) tr(
                        "另一台设备也改了这篇，两份都保留、未覆盖。请在 设置 → 实验性同步 → 冲突记录 中选择保留哪份。",
                        "另一台裝置也改了這篇，兩份都保留、未覆蓋。請在 設定 → 實驗性同步 → 衝突記錄 中選擇保留哪份。",
                        "Another device also changed this entry. Both versions are kept. Choose one in Settings → Experimental sync → Conflicts."
                    ) else tr(
                        "这篇已被改过。草稿已保留、未覆盖现有内容；可继续编辑、放弃，或用草稿覆盖。",
                        "這篇已被改過。草稿已保留、未覆蓋現有內容；可繼續編輯、放棄，或用草稿覆蓋。",
                        "This entry changed elsewhere. Your draft is kept and nothing overwritten; keep editing, discard it, or overwrite."
                    )
                )
            },
            confirmButton = {
                if (preservedInSync) {
                    TextButton(onClick = { session.acknowledgeSaveConflict(true) }) {
                        Text(tr("去处理冲突", "去處理衝突", "Resolve conflict"))
                    }
                } else {
                    TextButton(onClick = { session.forceSaveDraft() }) {
                        Text(tr("用草稿覆盖", "用草稿覆蓋", "Overwrite with draft"))
                    }
                }
            },
            dismissButton = {
                if (preservedInSync) {
                    TextButton(onClick = { session.acknowledgeSaveConflict(false) }) {
                        Text(tr("知道了", "知道了", "OK"))
                    }
                } else {
                    TextButton(onClick = { session.keepEditingAfterConflict() }) {
                        Text(tr("继续编辑", "繼續編輯", "Keep editing"))
                    }
                }
            }
        )
    }
    if (discard) {
        PaperDialog(
            onDismissRequest = { discard = false },
            title = { Text(tr("放弃草稿？", "放棄草稿？", "Discard draft?")) },
            text = {
                Text(tr("未保存的修改将被删除，已保存内容不变。", "未儲存的修改將被刪除，已儲存內容不變。",
                    "Unsaved changes will be deleted; saved content stays."))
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
private fun EditorDate(time: Long, zone: String, withIcon: Boolean, modifier: Modifier, onPick: (Long) -> Unit) {
    val context = LocalContext.current
    val locale = uiLocale()
    val date = remember(time, zone) { Instant.ofEpochMilli(time).atZone(ZoneId.of(zone)) }
    var picker by rememberSaveable { mutableStateOf<String?>(null) }
    val dark = MaterialTheme.colorScheme.background.luminance() < .5f
    Row(
        modifier, horizontalArrangement = Arrangement.Start,
        verticalAlignment = Alignment.CenterVertically
    ) {
        val colors = MaterialTheme.colorScheme
        val sameYear = remember(date) { date.year == LocalDate.now(date.zone).year }
        val pattern = if (sameYear) tr("M月d日", "M月d日", "d MMM")
            else tr("yyyy年M月d日", "yyyy年M月d日", "d MMM yyyy")
        val day = remember(date, pattern, locale) { date.format(DateTimeFormatter.ofPattern(pattern, locale)) }
        val hour = remember(date, locale) { date.format(DateTimeFormatter.ofPattern("HH:mm", locale)) }
        Row(
            Modifier.weight(1f, fill = false).clickable(role = Role.Button) { picker = "date" }
                .heightIn(min = 48.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (withIcon) {
                Ink(Glyph.Calendar, modifier = Modifier.size(17.dp), color = colors.onSurfaceVariant)
                Spacer(Modifier.width(7.dp))
            }
            Text(
                day, style = MaterialTheme.typography.labelLarge, color = colors.onSurface,
                fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
        Box(Modifier.padding(horizontal = 3.dp).size(3.dp).background(colors.outline, CircleShape))
        Box(
            Modifier.clickable(role = Role.Button) { picker = "time" }
                .heightIn(min = 48.dp).padding(horizontal = 5.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            Text(hour, style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    if (picker != null) {
        DisposableEffect(picker, context, dark) {
            fun confirm(value: ZonedDateTime) = onPick(value.toInstant().toEpochMilli())
            val style = if (dark)
                R.style.JournalDialogDark else R.style.JournalDialog
            val dialog = if (picker == "date") {
                DatePickerDialog(
                    context, style,
                    { _, y, m, d -> confirm(date.with(LocalDate.of(y, m + 1, d))) },
                    date.year, date.monthValue - 1, date.dayOfMonth
                )
            } else {
                TimePickerDialog(context, style, { _, h, m ->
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
            Text("Aa", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        PaperMenu(expanded = open, onDismissRequest = { open = false }) {
            for ((prefix, title) in listOf(
                "• " to tr("项目符号", "項目符號", "Bullet"),
                "☐ " to tr("方框", "方框", "Box"),
                "│ " to tr("引用", "引用", "Quote")
            )) {
                MenuOption(prefix + title, null) {
                    open = false; session.edit(prefixLines(session.body, prefix))
                }
            }
        }
    }
}

@Composable
private fun MoreEditorActions(session: EditorSession, preparingCamera: Boolean, onDiscard: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, enabled = !session.busy && !preparingCamera, modifier = Modifier.testTag("editor.more")) {
            MoreInk(tr("更多", "更多", "More"), MaterialTheme.colorScheme.onSurfaceVariant)
        }
        PaperMenu(expanded = open, onDismissRequest = { open = false }) {
            MenuOption(
                if (session.draftWritten) tr("草稿已存 · 返回", "草稿已存 · 返回", "Draft saved · Close")
                else tr("保留草稿并返回", "保留草稿並返回", "Keep draft and close"),
                Glyph.Save, modifier = Modifier.testTag("editor.close")
            ) { open = false; session.finish(Finish.CLOSE) }
            val favorite = session.entry.favorite
            MenuOption(
                if (favorite) tr("取消收藏", "取消收藏", "Unfavorite") else tr("收藏", "收藏", "Favorite"),
                Glyph.Heart, modifier = Modifier.testTag("editor.favorite")
            ) { open = false; session.update(session.entry.copy(favorite = !favorite)) }
            MenuOption(tr("放弃草稿", "放棄草稿", "Discard draft"), Glyph.Bin, danger = true) {
                open = false; onDiscard()
            }
        }
    }
}

@Composable
private fun DetailsDialog(session: EditorSession, done: () -> Unit) {
    PaperDialog(
        onDismissRequest = done,
        title = { Text(tr("更多细节", "更多細節", "Details")) },
        text = {
            val entry = session.entry
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    entry.tags, { session.update(session.entry.copy(tags = it)) },
                    Modifier.fillMaxWidth(), shape = JournalStyle.field,
                    label = { Text(tr("标签 · 空格分隔", "標籤 · 空格分隔", "Tags · separate with spaces")) },
                    singleLine = true
                )
                OutlinedTextField(
                    entry.mood, { session.update(session.entry.copy(mood = it)) },
                    Modifier.fillMaxWidth(), shape = JournalStyle.field,
                    label = { Text(tr("心情", "心情", "Mood")) }, singleLine = true
                )
                OutlinedTextField(
                    entry.weather, { session.update(session.entry.copy(weather = it)) },
                    Modifier.fillMaxWidth(), shape = JournalStyle.field,
                    label = { Text(tr("天气", "天氣", "Weather")) }, singleLine = true
                )
            }
        },
        confirmButton = { TextButton(onClick = done) { Text(tr("完成", "完成", "Done")) } }
    )
}

internal enum class WritingRoom { Minimal, Short, Photos, Normal, Full }

internal fun writingRoom(available: Dp) = when {
    available < 156.dp -> WritingRoom.Minimal
    available < 228.dp -> WritingRoom.Short
    available < 280.dp -> WritingRoom.Photos
    available < 344.dp -> WritingRoom.Normal
    else -> WritingRoom.Full
}

@Composable
private fun ColumnScope.WritingField(
    session: EditorSession, focus: FocusRequester, bodyLabel: String, noPhotos: Boolean,
    short: Boolean, showPhotos: Boolean, tray: State<Dp>, expansion: State<Float>
) {
    val colors = MaterialTheme.colorScheme
    // Only the writing space grows. Measure against the current
    // IME-constrained height, keeping the footer anchored and the
    // same focus target through expansion and interruption.
    val bodyStyle = MaterialTheme.typography.bodyLarge.copy(
        fontSize = 17.sp, lineHeight = 28.sp, color = colors.onSurface
    )
    BasicTextField(
        value = session.body,
        onValueChange = session::edit,
        modifier = Modifier.fillMaxWidth().weight(1f, fill = false)
            .padding(horizontal = 20.dp, vertical = if (short) 2.dp else 9.dp)
            .layout { measurable, limits ->
                val trayHeight = if (showPhotos) tray.value.toPx() else 0f
                val folded = maxOf(122.dp.toPx() - trayHeight * .55f,
                    limits.maxHeight - 64.dp.toPx()).coerceIn(0f, limits.maxHeight.toFloat())
                val height = folded + (limits.maxHeight - folded) * expansion.value
                val placeable = measurable.measure(limits.copy(
                    minHeight = height.roundToInt().coerceIn(limits.minHeight, limits.maxHeight)
                ))
                layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
            }
            .focusRequester(focus).semantics { contentDescription = bodyLabel }.testTag("editor.body"),
        readOnly = session.finishing != null,
        textStyle = bodyStyle,
        cursorBrush = SolidColor(colors.primary),
        decorationBox = { field ->
            Box(Modifier.fillMaxWidth()) {
                if (session.body.text.isEmpty() && noPhotos) {
                    Text(
                        tr("写下这一刻…", "寫下這一刻…", "Write about this moment…"),
                        style = bodyStyle, color = colors.onSurfaceVariant.copy(alpha = .82f),
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clearAndSetSemantics { }
                    )
                }
                field()
            }
        }
    )
}

/** Swap a photo with its neighbour; false when already at that end. */
private fun movePhoto(session: EditorSession, id: String, direction: Int): Boolean {
    val photos = session.entry.photos
    val at = photos.indexOf(id)
    val to = at + direction
    if (at < 0 || to !in photos.indices) return false
    session.update(session.entry.copy(photos = photos.toMutableList().apply {
        val held = this[at]; this[at] = this[to]; this[to] = held
    }))
    return true
}
