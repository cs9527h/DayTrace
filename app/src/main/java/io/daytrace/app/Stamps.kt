package io.daytrace.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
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
    R.drawable.stamp_01, R.drawable.stamp_02, R.drawable.stamp_03, R.drawable.stamp_04,
    R.drawable.stamp_05, R.drawable.stamp_06, R.drawable.stamp_07, R.drawable.stamp_08,
    R.drawable.stamp_09, R.drawable.stamp_10, R.drawable.stamp_11, R.drawable.stamp_12,
    R.drawable.stamp_13, R.drawable.stamp_14, R.drawable.stamp_15, R.drawable.stamp_16,
    R.drawable.stamp_17, R.drawable.stamp_18, R.drawable.stamp_19, R.drawable.stamp_20,
    R.drawable.stamp_21, R.drawable.stamp_22, R.drawable.stamp_23, R.drawable.stamp_24,
    R.drawable.stamp_25, R.drawable.stamp_26, R.drawable.stamp_27, R.drawable.stamp_28,
    R.drawable.stamp_29, R.drawable.stamp_30, R.drawable.stamp_31, R.drawable.stamp_32,
    R.drawable.stamp_33, R.drawable.stamp_34, R.drawable.stamp_35, R.drawable.stamp_36, R.drawable.stamp_37, R.drawable.stamp_38, R.drawable.stamp_39, R.drawable.stamp_40, R.drawable.stamp_41, R.drawable.stamp_42, R.drawable.stamp_43, R.drawable.stamp_44, R.drawable.stamp_45, R.drawable.stamp_46, R.drawable.stamp_47, R.drawable.stamp_48, R.drawable.stamp_49, R.drawable.stamp_50, R.drawable.stamp_51, R.drawable.stamp_52, R.drawable.stamp_53, R.drawable.stamp_54, R.drawable.stamp_55, R.drawable.stamp_56, R.drawable.stamp_57, R.drawable.stamp_58, R.drawable.stamp_59, R.drawable.stamp_60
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

/** User-chosen day marks. Stored outside the journal database so existing
 * backups and migrations stay untouched; a mark is decoration, not data. */
internal val plateNames = listOf("早餐" to "BREAKFAST", "阅读" to "READING", "学习" to "STUDY", "做饭" to "COOKING", "买菜" to "MARKET", "跑步" to "RUNNING", "瑜伽" to "YOGA", "骑行" to "CYCLING", "猫咪" to "CAT", "遛狗" to "DOG", "浇花" to "PLANTS", "生日" to "BIRTHDAY", "雨天" to "RAIN", "野餐" to "PICNIC", "雪天" to "SNOW", "秋叶" to "AUTUMN", "春樱" to "SAKURA", "海边" to "BEACH", "火车" to "TRAIN", "飞行" to "FLIGHT", "露营" to "CAMP", "钓鱼" to "FISHING", "摄影" to "PHOTO", "画画" to "PAINTING", "聚餐" to "DINNER", "电影" to "MOVIE", "音乐" to "MUSIC", "吉他" to "GUITAR", "游戏" to "GAMING", "奶茶" to "TEA", "冰淇淋" to "ICE CREAM", "火锅" to "HOTPOT", "加班" to "OVERTIME", "睡觉" to "SLEEP", "泡澡" to "BATH", "日记" to "DIARY", "照片" to "PHOTO", "笔记" to "NOTE", "灵感" to "INSPIRATION", "幸运日" to "LUCKY", "读书" to "BOOK", "电影" to "MOVIE", "音乐" to "MUSIC", "运动" to "SPORTS", "爱" to "LOVE", "科学" to "SCIENCE", "糟糕日" to "BAD DAY", "购物" to "SHOPPING", "北京" to "BEIJING", "上海" to "SHANGHAI", "成都" to "CHENGDU", "重庆" to "CHONGQING", "桂林" to "GUILIN", "拉萨" to "LHASA", "广州" to "GUANGZHOU", "深圳" to "SHENZHEN", "香港" to "HONG KONG", "巴黎" to "PARIS", "伦敦" to "LONDON", "富士山" to "FUJI")

private val stampVersion = mutableStateOf(0)

@Composable
internal fun stampOverride(day: LocalDate): Int {
    val context = androidx.compose.ui.platform.LocalContext.current
    return remember(day, stampVersion.value) {
        context.getSharedPreferences("day-stamps", android.content.Context.MODE_PRIVATE)
            .getInt(day.toString(), -1)
    }
}

@Composable
internal fun StampPicker(day: LocalDate, dismiss: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var chosen by remember(day) { mutableStateOf(
        context.getSharedPreferences("day-stamps", android.content.Context.MODE_PRIVATE)
            .getInt(day.toString(), -1)) }
    fun save(value: Int) {
        chosen = value
        val prefs = context.getSharedPreferences("day-stamps", android.content.Context.MODE_PRIVATE)
        if (value < 0) prefs.edit().remove(day.toString()).apply()
        else prefs.edit().putInt(day.toString(), value).apply()
        stampVersion.value++
    }
    androidx.compose.ui.window.Dialog(onDismissRequest = dismiss) {
        androidx.compose.material3.Surface(shape = JournalStyle.panel,
            color = MaterialTheme.colorScheme.surface) {
            androidx.compose.foundation.layout.Column(
                Modifier.padding(20.dp)) {
                androidx.compose.material3.Text(
                    tr("邮票标记", "郵票標記", "Stamp mark"),
                    style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.padding(6.dp))
                androidx.compose.foundation.lazy.grid.LazyVerticalGrid(
                    columns = androidx.compose.foundation.lazy.grid.GridCells.Fixed(4),
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp),
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    items(plates.size) { index ->
                        androidx.compose.foundation.layout.Column(
                            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                            modifier = Modifier
                                .then(if (chosen == index) Modifier
                                    .border(1.5.dp,
                                        MaterialTheme.colorScheme.primary,
                                        androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                                    .padding(4.dp) else Modifier.padding(4.dp))
                                .clickable { save(index) }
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
                                color = if (chosen == index)
                                    MaterialTheme.colorScheme.onPrimary
                                    else MaterialTheme.colorScheme.onSurface,
                                modifier = if (chosen == index) Modifier
                                    .background(MaterialTheme.colorScheme.primary,
                                        androidx.compose.foundation.shape.RoundedCornerShape(50))
                                    .padding(horizontal = 10.dp, vertical = 2.dp)
                                    else Modifier.padding(horizontal = 10.dp, vertical = 2.dp))
                        }
                    }
                }
                Spacer(Modifier.padding(6.dp))
                androidx.compose.foundation.layout.Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceBetween) {
                    androidx.compose.material3.TextButton(onClick = { save(-1) }) {
                        androidx.compose.material3.Text(tr("恢复默认", "恢復預設", "Default"))
                    }
                    androidx.compose.material3.Button(onClick = dismiss) {
                        androidx.compose.material3.Text(tr("保存", "儲存", "Save"))
                    }
                }
            }
        }
    }
}
