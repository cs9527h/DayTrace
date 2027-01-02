package io.daytrace.app

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.semantics.clearAndSetSemantics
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
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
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

/** 邮票墙按月分组：月份与月内日期都从近到远，打开先看到最近收集的。 */
internal fun stampWallMonths(
    entries: List<Entry>, marks: Set<LocalDate>, year: Int
): List<Pair<YearMonth, List<LocalDate>>> =
    stampWallDays(entries, marks, year)
        .groupBy { YearMonth.from(it) }
        .entries.sortedByDescending { it.key }
        .map { it.key to it.value.sortedDescending() }

internal fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024))
    else -> String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
}

private const val AVATAR_LIMIT = 20L * 1024 * 1024

/** 头像压缩为同步用 JPEG Base64（最长边 512）。 */
internal fun encodeAvatarForSync(bytes: ByteArray): String {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Not an image" }
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= 512 && bounds.outHeight / (sample * 2) >= 512) sample *= 2
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
        BitmapFactory.Options().apply { inSampleSize = sample })
        ?: throw IllegalArgumentException("Not an image")
    val scale = minOf(1f, 512f / maxOf(bitmap.width, bitmap.height))
    val scaled = if (scale < 1f) android.graphics.Bitmap.createScaledBitmap(
        bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1),
        (bitmap.height * scale).toInt().coerceAtLeast(1), true) else bitmap
    val out = java.io.ByteArrayOutputStream()
    scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, out)
    return android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
}

/**
 * 个人页：头像与昵称随网盘同步；设置入口收在此页。
 * 统计与邮票墙只读现有日记与邮票标记。
 */
@Composable
internal fun Profile(
    entries: List<Entry>, store: Store, back: () -> Unit,
    onSettings: () -> Unit, fail: (Throwable) -> Unit,
    onOpenDay: (LocalDate) -> Unit = {},
    // 设置整页覆盖在个人页之上时，个人页常驻下层保留滚动，
    // 但必须退出无障碍树，否则读屏与测试仍能摸到被盖住的节点。
    covered: Boolean = false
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
    // 默认看最近有邮票的年份：今年还没记时预览去年收集，不给空卡。
    var year by rememberSaveable {
        mutableIntStateOf(
            (byDay.keys + markDays).map { it.year }
                .filter { it <= today.year }.maxOrNull() ?: today.year
        )
    }
    val wall = remember(entries, markDays, year) { stampWallDays(entries, markDays, year) }
    var wallOpen by rememberSaveable { mutableStateOf(false) }
    val storeRevision by store.revision.collectAsState()
    LaunchedEffect(storeRevision) {
        runCatching {
            val synced = store.profilePayload()
            if (synced.nickname.isEmpty() && synced.avatarBase64.isEmpty() &&
                (nickname.isNotBlank() || avatarFile.exists()) &&
                !store.database {
                    (store.lastSyncState ?: loadReplicaState())?.entities
                        ?.containsKey(io.daytrace.app.sync.SyncReplica.PROFILE_ENTITY_ID) == true
                }) {
                // 旧版只存本机的头像昵称，首次打开个人页补进同步。
                val encoded = if (avatarFile.exists()) withContext(Dispatchers.IO) {
                    encodeAvatarForSync(avatarFile.readBytes())
                } else ""
                store.setProfile(io.daytrace.app.sync.ProfilePayload(nickname, encoded))
            } else {
                if (synced.nickname != nickname) nickname = synced.nickname
                avatarVersion++
            }
        }
    }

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
                    encodeAvatarForSync(bytes)
                }.also { encoded ->
                    store.setProfile(io.daytrace.app.sync.ProfilePayload(nickname, encoded))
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

    BackHandler(enabled = !covered) { if (wallOpen) wallOpen = false else back() }
    val displayName = nickname.ifBlank { tr("拾光者", "拾光者", "Day keeper") }
    val locale = uiLocale()
    val datePattern = tr("uuuu年M月d日", "uuuu年M月d日", "d MMM uuuu")
    val startLabel = remember(stats.start, locale, datePattern) {
        stats.start.format(DateTimeFormatter.ofPattern(datePattern, locale))
    }
    val avatarLabel = tr("头像", "頭像", "Avatar")
    Surface(Modifier.fillMaxSize(), color = colors.background) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            // 个人页常驻下层，邮票墙整页推入推出，关闭直接露出。
            Column(
                Modifier.windowInsetsPadding(
                    WindowInsets.systemBars.union(WindowInsets.displayCutout)
                ).widthIn(max = 640.dp).fillMaxSize()
                    .then(if (wallOpen || covered) Modifier.clearAndSetSemantics { } else Modifier)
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
                    // 年度邮票墙入口：整卡可点，进独立邮票墙页；
                    // 预览最近收集的邮票，空状态也讲究、不做死入口。
                    ProfileCard {
                        Column(
                            Modifier.fillMaxWidth()
                                .clickable(role = Role.Button) { wallOpen = true }
                                .padding(horizontal = 20.dp, vertical = 18.dp)
                        ) {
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
                                        tr("$year 年 · 已收集 ${wall.size} 天",
                                            "$year 年 · 已收集 ${wall.size} 天",
                                            "$year · ${wall.size} days collected"),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant
                                    )
                                }
                                Text(
                                    tr("查看全部", "檢視全部", "View all"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.primary,
                                    fontWeight = FontWeight.Medium
                                )
                                Spacer(Modifier.width(4.dp))
                                Ink(
                                    Glyph.Arrow, modifier = Modifier.size(16.dp)
                                        .graphicsLayer { rotationZ = -90f },
                                    color = colors.primary
                                )
                            }
                            Spacer(Modifier.height(16.dp))
                            if (wall.isEmpty()) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    repeat(3) { index ->
                                        Postage(
                                            today.minusDays(index.toLong()),
                                            emptyList(), store, Modifier.width(44.dp)
                                        )
                                    }
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            tr("这一年还没有邮票",
                                                "這一年還沒有郵票",
                                                "No stamps this year yet"),
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium
                                        )
                                        Spacer(Modifier.height(3.dp))
                                        Text(
                                            tr("写下日记，那一天的邮票会集到这里。",
                                                "寫下日記，那一天的郵票會集到這裡。",
                                                "Write an entry and its stamp lands here."),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurfaceVariant
                                        )
                                    }
                                }
                            } else {
                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    wall.takeLast(5).reversed().forEach { day ->
                                        Column(
                                            Modifier.weight(1f),
                                            horizontalAlignment = Alignment.CenterHorizontally
                                        ) {
                                            Postage(day, byDay[day].orEmpty(), store,
                                                Modifier.fillMaxWidth())
                                            Spacer(Modifier.height(5.dp))
                                            Text(
                                                tr("${day.monthValue}月${day.dayOfMonth}日",
                                                    "${day.monthValue}月${day.dayOfMonth}日",
                                                    "${day.monthValue}/${day.dayOfMonth}"),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.onSurfaceVariant,
                                                maxLines = 1
                                            )
                                        }
                                    }
                                    repeat(5 - minOf(5, wall.size)) {
                                        Spacer(Modifier.weight(1f))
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
            OverlayPage(wallOpen) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    StampWallPage(
                        entries = entries, byDay = byDay, markDays = markDays,
                        store = store, today = today, years = years,
                        year = year, onYear = { year = it },
                        back = { wallOpen = false }, onOpenDay = onOpenDay
                    )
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
                                runCatching {
                                    store.setProfile(
                                        io.daytrace.app.sync.ProfilePayload(nickname, ""))
                                }
                                avatarVersion++
                            }
                        }) { Text(tr("移除头像", "移除頭像", "Remove avatar")) }
                    }
                    Text(
                        tr("头像与昵称会随网盘同步。", "頭像與暱稱會隨網盤同步。",
                            "Avatar and nickname sync with your cloud."),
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
                    scope.launch {
                        runCatching {
                            val current = store.profilePayload()
                            store.setProfile(current.copy(nickname = nickname))
                        }
                    }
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

/**
 * 年度邮票墙页：按月分组（近月在前），邮票+日期整格可点跳当天日记。
 * 与日历/时间线共用同一枚当天邮票；空年份给讲究的空状态，
 * 年份可前后翻看历史收集。
 */
@Composable
private fun StampWallPage(
    entries: List<Entry>, byDay: Map<LocalDate, List<Entry>>,
    markDays: Set<LocalDate>, store: Store, today: LocalDate,
    years: IntRange, year: Int, onYear: (Int) -> Unit,
    back: () -> Unit, onOpenDay: (LocalDate) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val months = remember(entries, markDays, year) {
        stampWallMonths(entries, markDays, year)
    }
    val totalDays = months.sumOf { it.second.size }
    val totalNotes = remember(months, byDay) {
        months.sumOf { (_, days) -> days.sumOf { byDay[it].orEmpty().size } }
    }
    Column(
        Modifier.windowInsetsPadding(
            WindowInsets.systemBars.union(WindowInsets.displayCutout)
        ).widthIn(max = 640.dp).fillMaxSize()
    ) {
        PreferencesHeader(tr("年度邮票墙", "年度郵票牆", "Stamp wall"), back)
        Row(
            Modifier.fillMaxWidth().padding(horizontal = JournalStyle.pageInset, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        year.toString(),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.ExtraBold
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        tr("年", "年", ""),
                        Modifier.padding(bottom = 3.dp),
                        style = MaterialTheme.typography.titleSmall,
                        color = colors.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    tr("已收集 $totalDays 天 · $totalNotes 篇日记",
                        "已收集 $totalDays 天 · $totalNotes 篇日記",
                        "$totalDays days · $totalNotes entries"),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
            YearStep("‹", year > years.first) { onYear(year - 1) }
            Spacer(Modifier.width(8.dp))
            YearStep("›", year < years.last) { onYear(year + 1) }
        }
        if (months.isEmpty()) {
            Column(
                Modifier.fillMaxWidth().weight(1f).padding(horizontal = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    repeat(3) { index ->
                        Postage(
                            LocalDate.of(year, 1, 1).plusDays(index * 37L),
                            emptyList(), store, Modifier.width(62.dp)
                        )
                    }
                }
                Spacer(Modifier.height(26.dp))
                Text(
                    tr("$year 年还没有邮票", "$year 年還沒有郵票",
                        "No stamps in $year yet"),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    tr("写下日记，那一天的邮票会自动集到这里；\n也可以在日历里为某一天换一枚喜欢的邮票。",
                        "寫下日記，那一天的郵票會自動集到這裡；\n也可以在日曆裡為某一天換一枚喜歡的郵票。",
                        "Write an entry and its stamp lands here automatically."),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                if (year != today.year) {
                    Spacer(Modifier.height(20.dp))
                    TextButton(onClick = { onYear(today.year) }) {
                        Text(tr("回到今年", "回到今年", "Back to this year"))
                    }
                }
            }
        } else {
            // 操作做简单：月份全部展开直接往下看，顶部月份只负责
            // 点一下跳过去，不再有展开/收起两套状态要猜。
            val listState = rememberLazyListState()
            val scope = rememberCoroutineScope()
            fun headingIndex(target: YearMonth): Int {
                var index = 0
                for ((month, days) in months) {
                    if (month == target) return index
                    index += 1 + (days.size + 4) / 5
                }
                return index
            }
            if (months.size > 1) {
                Row(
                    Modifier.fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = JournalStyle.pageInset, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    months.forEach { (month, days) ->
                        val selected = false
                        Text(
                            tr("${month.monthValue}月 · ${days.size}",
                                "${month.monthValue}月 · ${days.size}",
                                "${month.monthValue} · ${days.size}"),
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            color = if (selected) colors.onPrimary
                                else colors.onSurfaceVariant,
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(
                                    if (selected) colors.primary else colors.surface
                                )
                                .border(
                                    JournalStyle.rule,
                                    colors.outlineVariant.copy(alpha = .5f),
                                    RoundedCornerShape(50)
                                )
                                .clickable(role = Role.Button) {
                                    scope.launch {
                                        listState.animateScrollToItem(
                                            headingIndex(month)
                                        )
                                    }
                                }
                                .padding(horizontal = 14.dp, vertical = 7.dp)
                        )
                    }
                }
            }
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f).clipToBounds(),
                state = listState,
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    start = JournalStyle.pageInset, end = JournalStyle.pageInset,
                    top = 6.dp, bottom = 40.dp
                )
            ) {
                months.forEach { (month, days) ->
                    item("wall-head-$month") {
                        StampWallMonthHeading(month, days.size)
                    }
                    run {
                        items(days.chunked(5), key = { row -> "wall-$month-${row.first()}" }) { row ->
                            Row(
                                Modifier.fillMaxWidth().padding(bottom = 14.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                row.forEach { day ->
                                    StampWallCell(
                                        day = day, today = today,
                                        notes = byDay[day].orEmpty(),
                                        store = store,
                                        modifier = Modifier.weight(1f),
                                        onClick = { onOpenDay(day) }
                                    )
                                }
                                repeat(5 - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StampWallMonthHeading(month: YearMonth, days: Int) {
    val colors = MaterialTheme.colorScheme
    val cn = arrayOf("一月", "二月", "三月", "四月", "五月", "六月",
        "七月", "八月", "九月", "十月", "十一月", "十二月")
    Column(
        Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 14.dp)
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                tr(cn[month.monthValue - 1], cn[month.monthValue - 1],
                    month.month.getDisplayName(TextStyle.FULL, uiLocale())),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.ExtraBold
            )
            Spacer(Modifier.width(10.dp))
            Text(
                tr("$days 天", "$days 天", "$days days"),
                Modifier.weight(1f).padding(bottom = 3.dp),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant
            )
        }
        Spacer(
            Modifier.padding(top = 5.dp).width(32.dp).height(3.5.dp)
                .background(JournalStyle.today, RoundedCornerShape(50))
        )
    }
}

@Composable
private fun StampWallCell(
    day: LocalDate, today: LocalDate, notes: List<Entry>, store: Store,
    modifier: Modifier, onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val label = tr("查看${day.monthValue}月${day.dayOfMonth}日日记",
        "檢視${day.monthValue}月${day.dayOfMonth}日日記",
        "Open ${day.monthValue}/${day.dayOfMonth}")
    val press = remember { MutableInteractionSource() }
    val down by press.collectIsPressedAsState()
    val amount by animateFloatAsState(if (down) .94f else 1f,
        tween(Motion.Press, easing = Motion.Ease), label = "stamp press")
    Column(
        modifier.graphicsLayer { scaleX = amount; scaleY = amount }
            .clip(RoundedCornerShape(12.dp))
            .clickable(interactionSource = press, indication = null,
                role = Role.Button, onClickLabel = label, onClick = onClick)
            .semantics { contentDescription = label }
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(contentAlignment = Alignment.TopEnd) {
            Postage(day, notes, store, Modifier.fillMaxWidth())
            if (notes.size > 1) {
                Box(
                    Modifier.padding(top = 2.dp, end = 2.dp).size(18.dp)
                        .background(JournalStyle.today, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        notes.size.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = JournalStyle.onToday,
                        maxLines = 1
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (day == today) {
                Box(
                    Modifier.size(20.dp).background(JournalStyle.today, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        day.dayOfMonth.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = JournalStyle.onToday,
                        maxLines = 1
                    )
                }
                Spacer(Modifier.width(4.dp))
            }
            Text(
                tr("${day.monthValue}月${day.dayOfMonth}日",
                    "${day.monthValue}月${day.dayOfMonth}日",
                    "${day.monthValue}/${day.dayOfMonth}"),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (day == today) FontWeight.SemiBold else FontWeight.Medium,
                color = if (day == today) colors.onSurface else colors.onSurfaceVariant,
                maxLines = 1
            )
        }
        Spacer(Modifier.height(1.dp))
        Text(
            day.dayOfWeek.getDisplayName(TextStyle.SHORT, uiLocale()),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant.copy(alpha = .75f),
            maxLines = 1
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
