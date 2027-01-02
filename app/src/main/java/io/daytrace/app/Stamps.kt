package io.daytrace.app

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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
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
import kotlinx.coroutines.launch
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

/** 当天默认邮票：日期决定，同一天恒定一枚，可在选择器里更换。 */
internal fun defaultStampIndex(day: LocalDate): Int =
    Math.floorMod(day.toEpochDay() * 5L + day.monthValue, 48L).toInt()

/** 空邮票：灰绿细线内框、月亮星点与低丘，安静精致不抢正文。 */
private fun Modifier.postmark(ink: Color) = drawWithCache {
    val w = size.width
    val h = size.height
    val pen = Stroke(width = .5.dp.toPx(), cap = StrokeCap.Round)
    val hills = Path().apply {
        moveTo(.16f * w, .68f * h)
        cubicTo(.36f * w, .52f * h, .48f * w, .60f * h, .64f * w, .55f * h)
        cubicTo(.74f * w, .52f * h, .80f * w, .58f * h, .84f * w, .60f * h)
        moveTo(.16f * w, .74f * h)
        cubicTo(.40f * w, .66f * h, .60f * w, .72f * h, .84f * w, .68f * h)
    }
    val stars = listOf(Offset(.30f * w, .24f * h), Offset(.44f * w, .34f * h), Offset(.78f * w, .46f * h))
    onDrawBehind {
        // 内框
        drawRect(
            ink, topLeft = Offset(.12f * w, .10f * h),
            size = androidx.compose.ui.geometry.Size(.76f * w, .72f * h),
            style = pen
        )
        // 月亮
        drawCircle(ink, .075f * w, Offset(.66f * w, .30f * h), style = pen)
        // 星点
        stars.forEach { star ->
            drawCircle(ink, .012f * w, star)
        }
        drawPath(hills, ink, style = pen)
    }
}

@Composable
internal fun Postage(day: LocalDate, entries: List<Entry>, store: Store, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < .35f
    val shape = modifier.aspectRatio(.8f)
    val override = stampOverride(store, day)
    val paper = if (dark) Color(0xFFD5DDE0) else Color.White
    val rim = if (dark) Color(0x66FFFAEA) else Color(0x248195A1)
    // 有日记的天默认一枚精致邮票（可换）；照片只在正文网格，
    // 永不冒充邮票。无日记且未选邮票才是空邮票。
    val plate = when {
        override in plates.indices -> override
        entries.isNotEmpty() -> defaultStampIndex(day)
        else -> -1
    }
    if (plate in plates.indices) {
        Box(shape.perforated(paper, rim).padding(3.1.dp)) {
            Image(painterResource(plates[plate]), null, Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop)
        }
        return
    }
    val emptyPaper = if (dark) colors.surfaceVariant else Color(0xFFFCFDFB)
    val ink = if (dark) Color(0xFFB7C8BE).copy(alpha = .5f)
        else Color(0xFF88A296).copy(alpha = .55f)
    Spacer(shape.perforated(emptyPaper, rim).postmark(ink))
}

/** User-chosen day marks. Stored in the journal database (stamps table,
 * same transaction as sync changes), carried in backups as Snapshot.stamps
 * and merged fill-missing only. */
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

/**
 * 邮票标记存于事务存储（Store stamps 表，与同步变更同事务），界面经
 * [Store.stampsFlow] 同步读取。未知未来 ID 保留数据、本版不展示。
 */
@Composable
internal fun stampOverride(store: Store, day: LocalDate): Int {
    val marks by store.stampsFlow.collectAsState()
    return marks[day.toString()]?.let { stampIndex(it) } ?: -1
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun StampPicker(day: LocalDate, store: Store, dismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    // Transient selection: taps, clear and the detail dialog only change
    // [chosen]. Nothing is written until Save commits; closing, Back or
    // tapping outside discards the pending choice.
    val initialId = remember(day) { store.stampMarks()[day.toString()] }
    val initial = initialId?.let { stampIndex(it) } ?: defaultStampIndex(day)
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
                        onClick = { chosen = defaultStampIndex(day) },
                        enabled = chosen != defaultStampIndex(day)) {
                        androidx.compose.material3.Text(tr("恢复默认", "恢復預設", "Default"))
                    }
                    androidx.compose.material3.Button(onClick = {
                        // 保存才落盘（事务表 + 同步变更同事务）；失败留在
                        // 选择器内可重试。未知未来 ID 未做选择时不清除。
                        val target = when {
                            chosen == defaultStampIndex(day) -> null
                            chosen in stampIds.indices -> stampIds[chosen]
                            else -> initialId
                        }
                        scope.launch {
                            runCatching { store.setStamp(day, target) }
                                .onSuccess { dismiss() }
                        }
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
