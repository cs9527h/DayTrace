package io.daytrace.app

import androidx.compose.foundation.Image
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
    R.drawable.print_alpine, R.drawable.print_window, R.drawable.print_beacon,
    R.drawable.print_spring, R.drawable.print_sail, R.drawable.print_coffee,
    R.drawable.print_camp, R.drawable.print_tram, R.drawable.print_crane,
    R.drawable.print_winter, R.drawable.print_orange, R.drawable.print_balloon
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
internal val plateNames = listOf(
    "高山" to "ALPINE", "窗边" to "WINDOW", "灯塔" to "BEACON", "春日" to "SPRING",
    "远航" to "SAIL", "咖啡" to "COFFEE", "露营" to "CAMP", "电车" to "TRAM",
    "飞鸟" to "CRANE", "冬日" to "WINTER", "橙子" to "ORANGE", "热气球" to "BALLOON"
)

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
                                maxLines = 1)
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
