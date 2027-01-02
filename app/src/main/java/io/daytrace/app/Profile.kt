package io.daytrace.app

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/** 个人页统计（纯计算，JVM 可测）。文字占用含回收站，与实际落盘一致。 */
internal data class ProfileStats(
    val start: LocalDate,
    val daysUsed: Long,
    val notes: Int,
    val recordDays: Int,
    val photos: Int,
    val textBytes: Long,
    val textChars: Long
)

internal fun entryDay(entry: Entry): LocalDate {
    val zone = runCatching { ZoneId.of(entry.zone) }.getOrDefault(ZoneId.systemDefault())
    return Instant.ofEpochMilli(entry.time).atZone(zone).toLocalDate()
}

internal fun profileStats(entries: List<Entry>, today: LocalDate, firstUse: LocalDate): ProfileStats {
    val live = entries.filter { !it.deleted }
    val days = live.mapTo(sortedSetOf()) { entryDay(it) }
    val start = minOf(firstUse, days.firstOrNull() ?: firstUse).coerceAtMost(today)
    return ProfileStats(
        start = start,
        daysUsed = ChronoUnit.DAYS.between(start, today) + 1,
        notes = live.size,
        recordDays = days.size,
        photos = live.flatMap { it.photos }.distinct().size,
        textBytes = entries.sumOf {
            listOf(it.text, it.tags, it.mood, it.weather).sumOf { s -> s.toByteArray().size.toLong() }
        },
        textChars = entries.sumOf { it.text.length.toLong() }
    )
}

/** 某年邮票墙的日期：有日记或有邮票标记的日子，升序。 */
internal fun stampWallDays(entries: List<Entry>, marks: Set<LocalDate>, year: Int): List<LocalDate> {
    val days = sortedSetOf<LocalDate>()
    entries.forEach { if (!it.deleted) entryDay(it).takeIf { d -> d.year == year }?.let(days::add) }
    marks.forEach { if (it.year == year) days.add(it) }
    return days.toList()
}

internal fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024))
    else -> String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
}

private const val AVATAR_LIMIT = 20L * 1024 * 1024

/**
 * 个人页：头像与昵称只存本机（filesDir/profile 与 profile 偏好），不进备份与同步；
 * 设置入口收在此页。统计与邮票墙只读现有日记与邮票标记。
 */
@Composable
internal fun Profile(
    entries: List<Entry>, store: Store, back: () -> Unit,
    onSettings: () -> Unit, fail: (Throwable) -> Unit
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("profile", 0) }
    val today = remember { LocalDate.now() }
    val firstUse = remember {
        val saved = prefs.getLong("firstUseDay", 0L)
        if (saved > 0) LocalDate.ofEpochDay(saved)
        else today.also { prefs.edit { putLong("firstUseDay", it.toEpochDay()) } }
    }
    var nickname by rememberSaveable { mutableStateOf(prefs.getString("nickname", "") ?: "") }
    var avatarVersion by rememberSaveable { mutableIntStateOf(0) }
    val avatarFile = remember { File(context.filesDir, "profile/avatar.img") }
    var editing by rememberSaveable { mutableStateOf(false) }
    val stats = remember(entries, today, firstUse) { profileStats(entries, today, firstUse) }
    val byDay = remember(entries) {
        entries.filter { !it.deleted }.groupBy { entryDay(it) }
    }
    val marks by store.stampsFlow.collectAsState()
    val markDays = remember(marks) {
        marks.keys.mapNotNull { runCatching { LocalDate.parse(it) }.getOrNull() }.toSet()
    }
    // 图片占用：全部引用（含回收站）的原图 + 缩略图实际文件大小，后台统计。
    val photoIds = remember(entries) { entries.flatMap { it.photos }.distinct() }
    val photoBytes by produceState<Long?>(null, photoIds) {
        value = withContext(Dispatchers.IO) {
            photoIds.sumOf { id ->
                runCatching { store.file(id).length() + store.thumb(id).length() }.getOrDefault(0L)
            }
        }
    }
    val years = remember(byDay, markDays, today) {
        ((byDay.keys + markDays).map { it.year } + today.year).let { it.min()..it.max() }
    }
    var year by rememberSaveable { mutableIntStateOf(today.year) }
    val wall = remember(entries, markDays, year) { stampWallDays(entries, markDays, year) }

    fun saveAvatar(uri: Uri) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                        val buffer = ByteArray(64 * 1024)
                        val out = java.io.ByteArrayOutputStream()
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            require(out.size() <= AVATAR_LIMIT) { "Avatar too large" }
                        }
                        out.toByteArray()
                    } ?: throw IllegalArgumentException("Unreadable avatar")
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Not an image" }
                    avatarFile.parentFile?.mkdirs()
                    val tmp = File(avatarFile.parentFile, "avatar.tmp")
                    tmp.writeBytes(bytes)
                    check(tmp.renameTo(avatarFile)) { "Could not save avatar" }
                }
                avatarVersion++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e)
            }
        }
    }
    val picker = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri != null) saveAvatar(uri)
    }

    BackHandler { back() }
    val displayName = nickname.ifBlank { tr("拾光者", "拾光者", "Day keeper") }
    val locale = uiLocale()
    val datePattern = tr("uuuu年M月d日", "uuuu年M月d日", "d MMM uuuu")
    val startLabel = remember(stats.start, locale, datePattern) {
        stats.start.format(DateTimeFormatter.ofPattern(datePattern, locale))
    }
    val avatarLabel = tr("头像", "頭像", "Avatar")
    Surface(Modifier.fillMaxSize(), color = colors.background) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.windowInsetsPadding(
                    WindowInsets.systemBars.union(WindowInsets.displayCutout)
                ).widthIn(max = 640.dp).fillMaxSize()
            ) {
                PreferencesHeader(tr("个人", "個人", "Profile"), back)
                Column(
                    Modifier.fillMaxWidth().weight(1f).clipToBounds().verticalScroll(rememberScrollState())
                        .padding(horizontal = JournalStyle.pageInset)
                ) {
                    Spacer(Modifier.height(6.dp))
                    // 头像与昵称
                    ProfileCard {
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable(role = Role.Button) { editing = true }
                                .padding(horizontal = 20.dp, vertical = 18.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                Modifier.size(68.dp).shadow(3.dp, CircleShape,
                                    ambientColor = colors.onSurface.copy(alpha = .07f),
                                    spotColor = colors.onSurface.copy(alpha = .10f))
                                    .clip(CircleShape)
                                    .background(colors.primaryContainer)
                                    .border(2.dp, colors.surface, CircleShape)
                                    .clickable(role = Role.Button) { editing = true }
                                    .semantics {
                                        contentDescription = avatarLabel
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                if (avatarFile.exists()) {
                                    AsyncImage(
                                        model = ImageRequest.Builder(context)
                                            .data(avatarFile)
                                            .memoryCacheKey("avatar-$avatarVersion")
                                            .diskCacheKey("avatar-$avatarVersion")
                                            .build(),
                                        contentDescription = null,
                                        modifier = Modifier.fillMaxSize(),
                                        contentScale = ContentScale.Crop
                                    )
                                } else {
                                    Text(
                                        displayName.take(1),
                                        style = MaterialTheme.typography.headlineMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.onPrimaryContainer
                                    )
                                }
                            }
                            Spacer(Modifier.width(18.dp))
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        displayName,
                                        Modifier.weight(1f, fill = false),
                                        style = MaterialTheme.typography.titleLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    tr("$startLabel 开始记录",
                                        "$startLabel 開始記錄",
                                        "Recording since $startLabel"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis
                                )
                            }
                            Ink(
                                Glyph.Arrow, modifier = Modifier.size(18.dp)
                                    .graphicsLayer { rotationZ = -90f },
                                color = colors.onSurfaceVariant
                            )
                        }
                        HorizontalDivider(
                            Modifier.padding(horizontal = 20.dp),
                            thickness = JournalStyle.rule,
                            color = colors.outlineVariant.copy(alpha = .55f)
                        )
                        // 核心统计：记录天数、笔记与照片
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 18.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            StatCell(stats.recordDays.toString(),
                                tr("记录天数", "記錄天數", "Days written"), Modifier.weight(1f))
                            StatDivider()
                            StatCell(stats.notes.toString(),
                                tr("笔记", "筆記", "Notes"), Modifier.weight(1f))
                            StatDivider()
                            StatCell(stats.photos.toString(),
                                tr("照片", "相片", "Photos"), Modifier.weight(1f))
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    // 存储占用：暖色横幅卡，文字/图片占比条
                    ProfileCard {
                        Column(Modifier.padding(horizontal = 22.dp, vertical = 20.dp)) {
                            val photo = photoBytes
                            val total = stats.textBytes + (photo ?: 0L)
                            Row(verticalAlignment = Alignment.Bottom) {
                                Text(
                                    tr("存储占用", "儲存佔用", "Storage used"),
                                    Modifier.weight(1f).semantics { heading() },
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    if (photo == null) "…" else formatBytes(total),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            Spacer(Modifier.height(16.dp))
                            // 精致细条：文字松绿、图片暖橙，克制不粗重
                            Row(
                                Modifier.fillMaxWidth().height(4.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.surfaceVariant),
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                if (total > 0) {
                                    val textFraction = stats.textBytes.toFloat() / total
                                    if (textFraction > 0f) Box(
                                        Modifier.weight(textFraction.coerceAtLeast(0.004f))
                                            .fillMaxSize()
                                            .background(colors.primary.copy(alpha = .85f), RoundedCornerShape(50))
                                    )
                                    if (textFraction < 1f) Box(
                                        Modifier.weight((1f - textFraction).coerceAtLeast(0.004f))
                                            .fillMaxSize()
                                            .background(JournalStyle.today.copy(alpha = .82f), RoundedCornerShape(50))
                                    )
                                }
                            }
                            Spacer(Modifier.height(18.dp))
                            StorageRow(
                                colors.primary,
                                tr("文字", "文字", "Text"),
                                tr("${stats.textChars} 字", "${stats.textChars} 字",
                                    "${stats.textChars} chars"),
                                formatBytes(stats.textBytes)
                            )
                            Spacer(Modifier.height(12.dp))
                            StorageRow(
                                JournalStyle.today,
                                tr("图片", "相片", "Photos"),
                                tr("${photoIds.size} 张", "${photoIds.size} 張",
                                    "${photoIds.size} photos"),
                                if (photo == null) "…" else formatBytes(photo)
                            )
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    // 年度邮票墙
                    ProfileCard {
                        Column(Modifier.padding(horizontal = 20.dp, vertical = 18.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        tr("年度邮票墙", "年度郵票牆", "Stamp wall"),
                                        Modifier.semantics { heading() },
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Spacer(Modifier.height(3.dp))
                                    Text(
                                        tr("已收集 ${wall.size} 天", "已收集 ${wall.size} 天",
                                            "${wall.size} days collected"),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant
                                    )
                                }
                                YearStep("‹", year > years.first) { year-- }
                                Text(
                                    year.toString(),
                                    Modifier.widthIn(min = 52.dp),
                                    textAlign = TextAlign.Center,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                YearStep("›", year < years.last) { year++ }
                            }
                            Spacer(Modifier.height(16.dp))
                            if (wall.isEmpty()) {
                                Text(
                                    tr("这一年还没有邮票",
                                        "這一年還沒有郵票",
                                        "No stamps this year yet"),
                                    Modifier.fillMaxWidth().padding(vertical = 18.dp),
                                    textAlign = TextAlign.Center,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.onSurfaceVariant
                                )
                            } else {
                                wall.chunked(6).forEachIndexed { rowIndex, row ->
                                    if (rowIndex > 0) Spacer(Modifier.height(12.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        row.forEach { day ->
                                            Column(
                                                Modifier.weight(1f),
                                                horizontalAlignment = Alignment.CenterHorizontally
                                            ) {
                                                Postage(day, byDay[day].orEmpty(), store,
                                                    Modifier.fillMaxWidth())
                                                Spacer(Modifier.height(4.dp))
                                                Text(
                                                    "${day.monthValue}/${day.dayOfMonth}",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = colors.onSurfaceVariant,
                                                    maxLines = 1
                                                )
                                            }
                                        }
                                        repeat(6 - row.size) { Spacer(Modifier.weight(1f)) }
                                    }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(22.dp))
                    // 设置入口（卡片标题已写明，不再叠一层同名分组标题）
                    ProfileCard {
                        Row(
                            Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onSettings)
                                .heightIn(min = 68.dp)
                                .padding(horizontal = 20.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                Modifier.size(42.dp).clip(RoundedCornerShape(13.dp))
                                    .background(colors.primaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Ink(Glyph.Settings, modifier = Modifier.size(21.dp),
                                    color = colors.primary)
                            }
                            Spacer(Modifier.width(14.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    tr("设置", "設定", "Settings"),
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    tr("外观、隐私、备份与同步", "外觀、隱私、備份與同步",
                                        "Appearance, privacy, backup & sync"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant
                                )
                            }
                            Ink(
                                Glyph.Arrow, modifier = Modifier.size(18.dp)
                                    .graphicsLayer { rotationZ = -90f },
                                color = colors.onSurfaceVariant
                            )
                        }
                    }
                    Spacer(Modifier.height(22.dp))
                    Text(
                        tr("拾光日记 v${BuildConfig.VERSION_NAME}", "拾光日記 v${BuildConfig.VERSION_NAME}", "DayTrace v${BuildConfig.VERSION_NAME}"),
                        Modifier.fillMaxWidth(),
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                    Spacer(Modifier.height(36.dp))
                }
            }
        }
    }
    if (editing) {
        var draft by remember(editing) { mutableStateOf(nickname) }
        PaperDialog(
            onDismissRequest = { editing = false },
            title = { Text(tr("编辑个人资料", "編輯個人資料", "Edit profile")) },
            text = {
                Column {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it.take(24) },
                        label = { Text(tr("昵称", "暱稱", "Nickname")) },
                        placeholder = { Text(displayName) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(6.dp))
                    Row {
                        TextButton(onClick = {
                            try {
                                picker.launch(arrayOf("image/*"))
                            } catch (e: Exception) {
                                fail(e)
                            }
                        }) { Text(tr("更换头像", "更換頭像", "Change avatar")) }
                        if (avatarFile.exists()) TextButton(onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) { avatarFile.delete() }
                                avatarVersion++
                            }
                        }) { Text(tr("移除头像", "移除頭像", "Remove avatar")) }
                    }
                    Text(
                        tr("头像与昵称只保存在本机。", "頭像與暱稱只保存在本機。",
                            "Avatar and nickname stay on this device."),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    nickname = draft.trim()
                    prefs.edit { putString("nickname", nickname) }
                    editing = false
                }) { Text(tr("保存", "儲存", "Save")) }
            },
            dismissButton = {
                TextButton(onClick = { editing = false }) {
                    Text(tr("取消", "取消", "Cancel"))
                }
            }
        )
    }
}

@Composable
private fun ProfileCard(tinted: Boolean = false, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(20.dp)
    Column(
        Modifier.fillMaxWidth()
            .shadow(1.5.dp, shape,
                ambientColor = colors.onSurface.copy(alpha = .05f),
                spotColor = colors.onSurface.copy(alpha = .08f))
            .clip(shape)
            .background(colors.surface)
            .border(JournalStyle.rule, colors.outlineVariant.copy(alpha = .38f), shape)
    ) { content() }
}

@Composable
private fun SectionLabel(name: String) {
    Text(
        name,
        Modifier.padding(start = 5.dp, end = 5.dp, top = 22.dp, bottom = 9.dp)
            .semantics { heading() },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun StatCell(value: String, label: String, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            value,
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
        Spacer(Modifier.height(5.dp))
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun StatDivider() {
    VerticalDivider(
        Modifier.height(44.dp),
        thickness = JournalStyle.rule,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .6f)
    )
}

@Composable
private fun StorageRow(dot: androidx.compose.ui.graphics.Color, name: String, detail: String, size: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(dot.copy(alpha = .88f)))
        Spacer(Modifier.width(12.dp))
        Text(name, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.width(10.dp))
        Text(
            detail, Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis
        )
        Text(size, style = MaterialTheme.typography.bodyMedium.copy(
            fontFeatureSettings = "tnum"), fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End)
    }
}

@Composable
private fun YearStep(symbol: String, enabled: Boolean, action: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.size(36.dp).clip(CircleShape)
            .background(if (enabled) colors.surfaceVariant else colors.surfaceVariant.copy(alpha = .4f))
            .clickable(enabled = enabled, role = Role.Button, onClick = action),
        contentAlignment = Alignment.Center
    ) {
        Text(
            symbol,
            style = MaterialTheme.typography.titleMedium,
            color = if (enabled) colors.onSurface else colors.onSurfaceVariant.copy(alpha = .5f)
        )
    }
}
