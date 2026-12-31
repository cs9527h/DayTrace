package io.daytrace.app

import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import java.time.LocalDate

/** One mark at two scales. Keep the small silhouette clear of lettering and hairlines. */
@Composable
internal fun DayStamp(modifier: Modifier) {
    Image(painterResource(R.drawable.mark), null, modifier)
}

// Authored color plates, drawn at the final display size. The date alone determines
// the illustration, so editing, sorting or removing one record cannot shuffle a month.
private val plates = intArrayOf(
    R.drawable.stamp_01, R.drawable.stamp_02, R.drawable.stamp_03, R.drawable.stamp_04, R.drawable.stamp_05, R.drawable.stamp_06,
    R.drawable.stamp_07, R.drawable.stamp_08, R.drawable.stamp_09, R.drawable.stamp_10, R.drawable.stamp_11, R.drawable.stamp_12,
    R.drawable.stamp_13, R.drawable.stamp_14, R.drawable.stamp_15, R.drawable.stamp_16, R.drawable.stamp_17, R.drawable.stamp_18,
    R.drawable.stamp_19, R.drawable.stamp_20, R.drawable.stamp_21, R.drawable.stamp_22, R.drawable.stamp_23, R.drawable.stamp_24,
    R.drawable.stamp_25, R.drawable.stamp_26, R.drawable.stamp_27, R.drawable.stamp_28, R.drawable.stamp_29, R.drawable.stamp_30,
    R.drawable.stamp_31, R.drawable.stamp_32, R.drawable.stamp_33, R.drawable.stamp_34, R.drawable.stamp_35, R.drawable.stamp_36,
    R.drawable.stamp_37, R.drawable.stamp_38, R.drawable.stamp_39, R.drawable.stamp_40, R.drawable.stamp_41, R.drawable.stamp_42,
    R.drawable.stamp_43, R.drawable.stamp_44, R.drawable.stamp_45, R.drawable.stamp_46, R.drawable.stamp_47, R.drawable.stamp_48
)

/** One contour per size. Inward notches leave a continuous, uncut margin around the image. */
private fun Modifier.perforated(face: Color, rim: Color) = drawWithCache {
    val w = size.width
    val h = size.height
    val border = Path().apply {
        moveTo(0f, 0f)
        fun side(x: Float, y: Float, dx: Float, dy: Float, count: Int) {
            repeat(count) { i ->
                val a = (i + .23f) / count
                val b = (i + .77f) / count
                val nx = -.32f * dy / count
                val ny = .32f * dx / count
                lineTo(x + dx*a, y + dy*a)
                cubicTo(x + dx*a + nx, y + dy*a + ny,
                    x + dx*b + nx, y + dy*b + ny, x + dx*b, y + dy*b)
            }
            lineTo(x + dx, y + dy)
        }
        side(0f, 0f, w, 0f, 9)
        side(w, 0f, 0f, h, 11)
        side(w, h, -w, 0f, 9)
        side(0f, h, 0f, -h, 11)
        close()
    }
    val hairline = Stroke(.42.dp.toPx())
    val bottom = .85.dp.toPx()
    onDrawBehind {
        if (face.alpha == 1f) {
            drawContext.transform.translate(0f, bottom)
            drawPath(border, Color.Black.copy(alpha = .09f))
            drawContext.transform.translate(0f, -bottom)
        }
        drawPath(border, face)
        drawPath(border, rim, style = hairline)
    }
}

/** Unused stock. A small engraved sunrise and two low banks above a silent margin. */
private fun Modifier.postmark(ink: Color) = drawWithCache {
    val w = size.width
    val h = size.height
    val etching = Path().apply {
        moveTo(.1f*w,.59f*h)
        cubicTo(.4f*w,.55f*h, .52f*w,.35f*h, .9f*w,.36f*h)
        moveTo(.39f*w,.51f*h)
        cubicTo(.6f*w,.55f*h, .71f*w,.64f*h, .9f*w,.65f*h)
        moveTo(.1f*w,.67f*h)
        cubicTo(.4f*w,.67f*h, .47f*w,.56f*h, .64f*w,.57f*h)
        moveTo(.63f*w,.26f*h)
        quadraticTo(.69f*w,.26f*h,.72f*w,.29f*h)
        quadraticTo(.74f*w,.25f*h,.8f*w,.24f*h)
    }
    val pen = Stroke(width = .77.dp.toPx(), cap = StrokeCap.Round)
    onDrawBehind {
        drawRect(ink.copy(alpha = ink.alpha*.72f), Offset(w*.10f, h*.088f),
            androidx.compose.ui.geometry.Size(.8f*w, .68f*h), style = pen)
        drawCircle(ink, .095f*w, Offset(.34f*w,.32f*h), style = pen)
        drawPath(etching, ink, style = pen)
        drawLine(ink,Offset(w*.35f,h*.866f),Offset(w*.65f,h*.866f), .95.dp.toPx(),StrokeCap.Round)
    }
}

@Composable
internal fun Postage(day: LocalDate, entries: List<Entry>, store: Store, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < .35f
    val date = day.toEpochDay()
    val shape = modifier.aspectRatio(.8f)
    val override = stampOverride(day)
    if (override in plates.indices) {
        Box(shape.perforated(if (dark) Color(0xFFD5DDE0) else Color.White,
            if (dark) Color(0x66FFFAEA) else Color(0x248195A1)).padding(3.1.dp)) {
            Image(painterResource(plates[override]), null, Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop)
        }
        return
    }
    if (entries.isEmpty()) {
        val paper = if (dark) Color(0xBE23292E) else Color(0xCCFFFFFF)
        val quiet = if (dark) Color(0x475E798D) else Color(0x5F91A3B6)
        Spacer(shape.perforated(paper, quiet.copy(alpha = .17f))
            .postmark(quiet))
        return
    }
    val photo = entries.firstNotNullOfOrNull { it.photos.firstOrNull() }
    var failure by remember(photo) { mutableStateOf(0) }
    val rim = if (dark) Color(0x66FFFAEA) else Color(0x248195A1)
    val paper = if (dark) Color(0xFFD5DDE0) else Color.White
    Box(shape.perforated(paper, rim).padding(3.1.dp)) {
        if (photo != null && failure < 2) {
            AsyncImage(
                localPhotoRequest(if (failure == 0) store.thumb(photo) else store.file(photo), 160), null, Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop, onError = { failure++ }
            )
        } else {
            val index = Math.floorMod(date * 5L + day.monthValue, plates.size.toLong()).toInt()
            Image(painterResource(plates[index]), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}

/** User-chosen day marks. Stored outside the journal database (no migration),
 * but carried in backups as Snapshot.stamps and merged fill-missing only. */
internal val plateNames = listOf(
    "学习" to "STUDY", "考试" to "EXAM", "健身" to "FITNESS", "游戏" to "GAMING",
    "阅读" to "READING", "编程" to "CODING", "做饭" to "COOKING", "咖啡" to "COFFEE",
    "购物" to "SHOPPING", "电影" to "MOVIE", "音乐" to "MUSIC", "睡觉" to "SLEEP",
    "跑步" to "RUNNING", "骑行" to "CYCLING", "猫咪" to "CAT", "遛狗" to "DOG",
    "浇花" to "PLANTS", "生日" to "BIRTHDAY", "聚餐" to "DINNER", "奶茶" to "TEA",
    "火锅" to "HOTPOT", "加班" to "OVERTIME", "日记" to "DIARY", "旅行" to "TRAVEL",
    "晴天" to "SUNNY", "雨天" to "RAIN", "雪天" to "SNOW", "多云" to "CLOUDY",
    "春樱" to "SAKURA", "秋叶" to "AUTUMN", "海边" to "BEACH", "山野" to "MOUNTAIN",
    "日落" to "SUNSET", "星空" to "STARS", "彩虹" to "RAINBOW", "露营" to "CAMP",
    "开心" to "HAPPY", "平静" to "CALM", "疲惫" to "TIRED", "难过" to "SAD",
    "兴奋" to "EXCITED", "专注" to "FOCUS", "放松" to "RELAX", "幸运" to "LUCKY",
    "灵感" to "IDEA", "爱" to "LOVE", "糟糕日" to "BAD DAY", "期待" to "HOPE"
)

/** Stable stamp IDs: persisted in preferences and backups, never reorder or reuse.
 * Display order may change; these strings are the identity. */
internal val stampIds = listOf(
    "study", "exam", "fitness", "gaming", "reading", "coding",
    "cooking", "coffee", "shopping", "movie", "music", "sleep",
    "running", "cycling", "cat", "dog", "plants", "birthday",
    "dinner", "tea", "hotpot", "overtime", "diary", "travel",
    "sunny", "rain", "snow", "cloudy", "sakura", "autumn",
    "beach", "mountain", "sunset", "stars", "rainbow", "camp",
    "happy", "calm", "tired", "sad", "excited", "focus",
    "relax", "lucky", "idea", "love", "bad-day", "hope"
)
internal val stampIdPattern = Regex("[a-z0-9][a-z0-9-]{0,63}")

/** Legacy index -> stable ID. 0..47 keep their current plate; 48..59 were the
 * retired 60-plate city stamps (Beijing..London, Mt. Fuji) and map to the
 * closest surviving plate instead of being silently dropped. */
internal fun legacyStampId(index: Int): String? = when (index) {
    in stampIds.indices -> stampIds[index]
    in 48..58 -> "travel"
    59 -> "mountain"
    else -> null
}
internal fun stampIndex(id: String): Int = stampIds.indexOf(id)

private val stampVersion = mutableStateOf(0)


private fun stampPrefs(context: Context) =
    context.getSharedPreferences("day-stamps", Context.MODE_PRIVATE)

private fun stampDate(key: String): LocalDate? =
    runCatching { LocalDate.parse(key) }.getOrNull()?.takeIf { it.toString() == key }

/** A stored mark as display index, or -1 when absent/unknown/corrupt.
 * Legacy Int values are migrated in place to stable IDs; unknown future IDs
 * are left untouched (data preserved, just not displayable by this version). */
internal fun readStamp(context: Context, day: LocalDate): Int = runCatching {
    when (val value = stampPrefs(context).all[day.toString()]) {
        is String -> stampIndex(value)
        is Int -> legacyStampId(value)?.also { id ->
            stampPrefs(context).edit().putString(day.toString(), id).commit()
        }?.let { stampIndex(it) } ?: -1
        else -> -1
    }
}.getOrDefault(-1)

/** All marks keyed by ISO date with stable IDs, sorted by date. Legacy Int
 * values are migrated; unknown-but-well-formed IDs are preserved. */
internal fun stampMarks(context: Context): Map<String, String> = runCatching {
    val prefs = stampPrefs(context)
    val editor = prefs.edit()
    var migrated = false
    val marks = prefs.all.entries.mapNotNull { (key, value) ->
        if (stampDate(key) == null) return@mapNotNull null
        when (value) {
            is String -> if (stampIdPattern.matches(value)) key to value else null
            is Int -> legacyStampId(value)?.also {
                editor.putString(key, it); migrated = true
            }?.let { key to it }
            else -> null
        }
    }.toMap().toSortedMap()
    if (migrated) editor.commit()
    marks
}.getOrDefault(emptyMap())

/** Fill in only marks missing locally (local always wins). Returns added count. */
internal fun applyStampMarks(context: Context, marks: Map<String, String>): Int {
    val existing = stampMarks(context)
    val additions = marks.filter { (key, id) ->
        key !in existing && stampDate(key) != null && stampIdPattern.matches(id)
    }
    if (additions.isEmpty()) return 0
    val editor = stampPrefs(context).edit()
    additions.forEach { (key, id) -> editor.putString(key, id) }
    check(editor.commit()) { "Could not save stamp marks" }
    stampVersion.value++
    return additions.size
}

/** Persist one day's mark by stable ID (clear when out of range). */
private fun commitStamp(context: Context, day: LocalDate, value: Int): Boolean {
    val editor = stampPrefs(context).edit()
    if (value in stampIds.indices) editor.putString(day.toString(), stampIds[value])
    else editor.remove(day.toString())
    if (!editor.commit()) return false
    stampVersion.value++
    return true
}

@Composable
internal fun stampOverride(day: LocalDate): Int {
    val context = androidx.compose.ui.platform.LocalContext.current
    return remember(day, stampVersion.value) { readStamp(context, day) }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun StampPicker(day: LocalDate, dismiss: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    // Transient selection: taps, clear and the detail dialog only change
    // [chosen]. Nothing is written until Save commits; closing, Back or
    // tapping outside discards the pending choice.
    val initial = remember(day) { readStamp(context, day) }
    var chosen by rememberSaveable(day) { mutableStateOf(initial) }
    var category by rememberSaveable(day) {
        mutableStateOf(if (initial in plates.indices) initial / 12 + 1 else 0)
    }
    var preview by rememberSaveable(day) { mutableStateOf(-1) }
    val categories = listOf(
        tr("全部", "全部", "All") to plates.indices,
        tr("日常", "日常", "Daily") to (0..11),
        tr("生活", "生活", "Life") to (12..23),
        tr("天气风景", "天氣風景", "Weather & scenery") to (24..35),
        tr("心情", "心情", "Mood") to (36..47)
    )
    androidx.compose.ui.window.Dialog(
        onDismissRequest = dismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)
    ) {
        androidx.compose.material3.Surface(
            shape = JournalStyle.panel,
            color = MaterialTheme.colorScheme.background,
            modifier = Modifier.fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 24.dp)
        ) {
            androidx.compose.foundation.layout.Column(Modifier.padding(16.dp)) {
                androidx.compose.foundation.layout.Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                ) {
                    androidx.compose.material3.Text(
                        tr("邮票标记", "郵票標記", "Stamp mark"),
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f))
                    androidx.compose.material3.TextButton(onClick = dismiss) {
                        androidx.compose.material3.Text(tr("关闭", "關閉", "Close"))
                    }
                }
                Spacer(Modifier.padding(4.dp))
                androidx.compose.foundation.layout.Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)
                ) {
                    categories.indices.forEach { i ->
                        val selected = category == i
                        androidx.compose.material3.Text(
                            categories[i].first,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            color = if (selected) MaterialTheme.colorScheme.onPrimary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .background(
                                    if (selected) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.surface,
                                    androidx.compose.foundation.shape.RoundedCornerShape(50))
                                .clickable { category = i }
                                .padding(horizontal = 14.dp, vertical = 7.dp))
                    }
                }
                Spacer(Modifier.padding(6.dp))
                val visible = categories[category].second.toList()
                androidx.compose.foundation.lazy.grid.LazyVerticalGrid(
                    columns = androidx.compose.foundation.lazy.grid.GridCells.Fixed(4),
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp),
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(14.dp),
                    modifier = Modifier.fillMaxWidth().weight(1f)
                ) {
                    items(visible, key = { it }) { index ->
                        val selected = chosen == index
                        val scale by androidx.compose.animation.core.animateFloatAsState(
                            targetValue = if (selected) 1.02f else 1f,
                            animationSpec = androidx.compose.animation.core.tween(
                                Motion.State, easing = Motion.Ease),
                            label = "stampScale")
                        androidx.compose.foundation.layout.Column(
                            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                            modifier = Modifier
                                .scale(scale)
                                .then(if (selected) Modifier
                                    .background(
                                        MaterialTheme.colorScheme.primary.copy(alpha = .08f),
                                        androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                                    .border(1.dp, MaterialTheme.colorScheme.primary,
                                        androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                                    else Modifier)
                                .padding(4.dp)
                                .combinedClickable(
                                    onClick = { chosen = index },
                                    onLongClick = { preview = index })
                        ) {
                            Image(painterResource(plates[index]), plateNames[index].first,
                                Modifier.fillMaxWidth().aspectRatio(.8f),
                                contentScale = ContentScale.Crop)
                            Spacer(Modifier.padding(3.dp))
                            androidx.compose.material3.Text(
                                tr(plateNames[index].first, plateNames[index].first,
                                    plateNames[index].second.lowercase()
                                        .replaceFirstChar { it.uppercase() }),
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                color = if (selected) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier
                                    .then(if (selected) Modifier.background(
                                        MaterialTheme.colorScheme.primary.copy(alpha = .14f),
                                        androidx.compose.foundation.shape.RoundedCornerShape(50))
                                        else Modifier)
                                    .padding(horizontal = 10.dp, vertical = 2.dp))
                        }
                    }
                }
                Spacer(Modifier.padding(6.dp))
                androidx.compose.foundation.layout.Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceBetween) {
                    androidx.compose.material3.TextButton(
                        onClick = { chosen = -1 }, enabled = chosen >= 0) {
                        androidx.compose.material3.Text(tr("清除", "清除", "Clear"))
                    }
                    androidx.compose.material3.Button(onClick = {
                        if (commitStamp(context, day, chosen)) dismiss()
                    }) {
                        androidx.compose.material3.Text(tr("保存", "儲存", "Save"))
                    }
                }
            }
        }
    }
    if (preview in plates.indices) {
        androidx.compose.ui.window.Dialog(onDismissRequest = { preview = -1 }) {
            androidx.compose.material3.Surface(shape = JournalStyle.panel,
                color = MaterialTheme.colorScheme.surface) {
                androidx.compose.foundation.layout.Column(
                    Modifier.padding(20.dp),
                    horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                    Image(painterResource(plates[preview]), plateNames[preview].first,
                        Modifier.fillMaxWidth(.72f).aspectRatio(.8f),
                        contentScale = ContentScale.Crop)
                    Spacer(Modifier.padding(6.dp))
                    androidx.compose.material3.Text(
                        tr(plateNames[preview].first, plateNames[preview].first,
                            plateNames[preview].second.lowercase()
                                .replaceFirstChar { it.uppercase() }),
                        style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.padding(4.dp))
                    androidx.compose.foundation.layout.Row(
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        horizontalArrangement =
                            androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                        androidx.compose.material3.TextButton(onClick = { preview = -1 }) {
                            androidx.compose.material3.Text(tr("关闭", "關閉", "Close"))
                        }
                        val inUse = preview == chosen
                        androidx.compose.material3.Button(
                            onClick = { chosen = preview; preview = -1 },
                            enabled = !inUse) {
                            androidx.compose.material3.Text(
                                if (inUse) tr("已使用", "已使用", "In use")
                                else tr("使用这张", "使用這張", "Use this stamp"))
                        }
                    }
                }
            }
        }
    }
}
