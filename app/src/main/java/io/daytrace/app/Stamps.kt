package io.daytrace.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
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
    val ink = MaterialTheme.colorScheme.primary
    val light = Color(0xFFE99C4F)
    Spacer(modifier.drawWithCache {
        val u = size.minDimension / 40f
        val large = size.minDimension >= 56.dp.toPx()
        val pages = Path().apply {
            moveTo(2*u, 15*u)
            cubicTo(10*u, 15*u, 15*u, 18*u, 19*u, 22*u)
            lineTo(19*u, 34*u)
            cubicTo(15*u, 30*u, 9*u, 28*u, 2*u, 28*u)
            close()
            moveTo(38*u, 15*u)
            cubicTo(30*u, 15*u, 25*u, 18*u, 21*u, 22*u)
            lineTo(21*u, 34*u)
            cubicTo(25*u, 30*u, 31*u, 28*u, 38*u, 28*u)
            close()
        }
        val edge = Path().apply {
            moveTo(3*u, 31*u)
            quadraticTo(12*u, 31*u, 18*u, 36*u)
            moveTo(37*u, 31*u)
            quadraticTo(28*u, 31*u, 22*u, 36*u)
        }
        val ray = Stroke(width = .85f*u, cap = StrokeCap.Round)
        onDrawBehind {
            drawCircle(light, 6.4f*u, Offset(20*u, 11*u))
            drawPath(pages, ink)
            drawPath(edge, ink, style = Stroke(width = 1.65f*u, cap = StrokeCap.Round))
            if (large) {
                drawArc(light, 170f, 190f, false, Offset(11*u, 2*u),
                    androidx.compose.ui.geometry.Size(18*u, 18*u), style = ray)
                drawLine(light, Offset(3*u, 11*u), Offset(8*u, 11*u), ray.width, StrokeCap.Round)
                drawLine(light, Offset(32*u, 11*u), Offset(37*u, 11*u), ray.width, StrokeCap.Round)
            }
        }
    })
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
    val hairline = Stroke(.5.dp.toPx())
    onDrawBehind {
        drawPath(border, face)
        drawPath(border, rim, style = hairline)
    }
}

/** A postmark in pale ink, drawn far below the salience of a dated print. */
private fun Modifier.postmark(seed: Int, ink: Color) = drawWithCache {
    val w = size.width
    val h = size.height
    val offset = (seed - 1) * .045f
    val center = Offset((.41f + offset)*w, (.46f - offset)*h)
    val waves = Path().apply {
        repeat(3) { n ->
            val y = h*(.52f + n*.078f + offset)
            moveTo(.37f*w, y)
            cubicTo(.58f*w, y - .115f*h, .62f*w, y + .08f*h, .85f*w, y - .025f*h)
        }
    }
    val pen = Stroke(width = .8.dp.toPx(), cap = StrokeCap.Round)
    onDrawBehind {
        drawCircle(ink, .19f*w, center, style = pen)
        drawPath(waves, ink, style = pen)
    }
}

@Composable
internal fun Postage(day: LocalDate, entries: List<Entry>, store: Store, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < .35f
    val date = day.toEpochDay()
    val shape = modifier.aspectRatio(.8f)
    if (entries.isEmpty()) {
        val paper = if (dark) Color(0xFF232F2C) else Color(0xFFF0EDE5)
        val quiet = colors.onSurface.copy(alpha = if (dark) .145f else .115f)
        Spacer(shape.perforated(paper, quiet.copy(alpha = .062f))
            .postmark(Math.floorMod(date, 3L).toInt(), quiet))
        return
    }
    val photo = entries.firstNotNullOfOrNull { it.photos.firstOrNull() }
    var failed by remember(photo) { mutableStateOf(false) }
    val rim = if (dark) Color(0x66FFFAEA) else Color(0x402C443B)
    val paper = if (dark) Color(0xFFE3DCC8) else Color(0xFFFFFDF5)
    Box(shape.perforated(paper, rim).padding(2.5.dp)) {
        if (photo != null && !failed) {
            AsyncImage(
                localPhotoRequest(store.thumb(photo), 256), null, Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop, onError = { failed = true }
            )
        } else {
            val index = Math.floorMod(date * 5L + day.monthValue, plates.size.toLong()).toInt()
            Image(painterResource(plates[index]), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}
