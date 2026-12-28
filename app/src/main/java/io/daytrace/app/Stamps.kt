package io.daytrace.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import java.time.LocalDate

private val pine = Color(0xff286953)
private val peach = Color(0xffec8155)
private val indigo = Color(0xff414e79)
private val honey = Color(0xffffb439)
private val mint = Color(0xff8bc5ae)
private val chalk = Color(0xfffffdf6)

@Composable
internal fun DayStamp(modifier: Modifier) {
    val green = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val u = size.minDimension / 32f
        drawCircle(honey, u * 7, Offset(u * 19, u * 10))
        val hill = Path().apply {
            moveTo(2 * u, 21 * u)
            cubicTo(12 * u, 2 * u, 18 * u, 29 * u, 30 * u, 14 * u)
        }
        drawPath(hill, green, style = Stroke(3.2f * u, cap = StrokeCap.Round))
        drawLine(green, Offset(6 * u, 26 * u), Offset(24 * u, 26 * u), 2.4f * u, StrokeCap.Round)
    }
}

/** Cut the paper edge into tiny half circles with a single cached path. */
private fun Modifier.paper(paperColor: Color) = drawWithCache {
    val edge = Path().apply {
        val w = size.width
        val h = size.height
        val x = w / 9
        val y = h / 11
        addRect(Rect(0f, 0f, w, h))
        fillType = PathFillType.EvenOdd
        for (n in 0..8) {
            addOval(Rect(Offset((n + .5f) * x, 0f), x * .28f))
            addOval(Rect(Offset((n + .5f) * x, h), x * .28f))
        }
        for (n in 0..10) {
            addOval(Rect(Offset(0f, (n + .5f) * y), y * .28f))
            addOval(Rect(Offset(w, (n + .5f) * y), y * .28f))
        }
    }
    onDrawBehind {
        clipRect {
            drawPath(edge, paperColor)
        }
    }
}

@Composable
internal fun Postage(day: LocalDate, entries: List<Entry>, store: Store, modifier: Modifier) {
    val filled = entries.isNotEmpty()
    val photo = entries.firstNotNullOfOrNull { it.photos.firstOrNull() }
    var failed by remember(photo) { mutableStateOf(false) }
    val kind = ((day.toEpochDay() * 5 + day.monthValue) and 7).toInt()
    val words = arrayOf("ORCHARD", "NIGHT", "SAIL", "BLOOM", "TEA", "MORNING", "HOME", "FLIGHT")
    val paper = if (filled) chalk else MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = .55f)
    val sketch = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .23f)
    Box(modifier.aspectRatio(.81f).paper(paper).padding(4.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            val art = Modifier.fillMaxWidth().weight(1f)
            if (photo != null && !failed) {
                AsyncImage(localPhotoRequest(store.thumb(photo), 180), contentDescription = null, modifier = art, contentScale = ContentScale.Crop,
                    onError = { failed = true })
            } else {
                Canvas(art) {
                    val w = size.width
                    val h = size.height
                    fun pt(x: Number, y: Number) = Offset(x.toFloat(), y.toFloat())
                    fun polygon(color: Color, points: List<Offset>) {
                        val path = Path()
                        points.forEachIndexed { i, p -> if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y) }
                        path.close()
                        drawPath(path, color)
                    }
                    withTransform({ scale(w / 40, h / 40, Offset.Zero) }) {
                        drawRect(if (filled) arrayOf(Color(0xffffedc9), indigo, Color(0xffc2e6eb),
                            Color(0xffffe4de), Color(0xffdbeae1), Color(0xffffeabf), Color(0xffdde7ef),
                            Color(0xffc7e2f5))[kind] else Color(0x128b887e), size = Size(40f, 40f))
                        if (!filled) {
                            val faint = sketch
                            drawCircle(faint, 5f, pt(25, 12), style = Stroke(1f))
                            val arc = Path().apply {
                                moveTo(1f, 29f)
                                cubicTo(11f, 9f, 26f, 39f, 39f, 19f)
                            }
                            drawPath(arc, faint, style = Stroke(1.2f))
                        } else when (kind) {
                            0 -> {
                                drawLine(pine, pt(20, 36), pt(20, 13), 3f)
                                drawCircle(mint, 10f, pt(12, 19))
                                drawCircle(pine, 11f, pt(25, 20))
                                drawCircle(pine, 10f, pt(19, 13))
                                drawCircle(peach, 3f, pt(22, 10))
                                drawCircle(honey, 3f, pt(12, 20))
                                drawCircle(peach, 3f, pt(29, 22))
                            }
                            1 -> {
                                drawCircle(honey, 10f, pt(17, 17))
                                drawCircle(indigo, 9f, pt(21, 13))
                                drawCircle(chalk, 1.5f, pt(30, 8))
                                drawCircle(chalk, 1.5f, pt(26, 17))
                                polygon(mint, listOf(pt(0, 29), pt(13, 34), pt(31, 23), pt(40, 27), pt(40, 40), pt(0, 40)))
                            }
                            2 -> {
                                drawRect(pine, pt(0, 29), Size(40f, 11f))
                                polygon(chalk, listOf(pt(19, 4), pt(19, 24), pt(6, 24)))
                                polygon(peach, listOf(pt(21, 9), pt(32, 24), pt(21, 24)))
                                polygon(indigo, listOf(pt(5, 26), pt(35, 26), pt(28, 32), pt(12, 32)))
                                drawLine(chalk, pt(15, 36), pt(26, 36), 1f)
                            }
                            3 -> {
                                drawLine(pine, pt(20, 14), pt(20, 38), 2.5f)
                                drawOval(pine, pt(20, 27), Size(12f, 6f))
                                listOf(pt(13, 16), pt(20, 9), pt(27, 16), pt(20, 23)).forEach { drawCircle(peach, 6f, it) }
                                drawCircle(honey, 5f, pt(20, 16))
                            }
                            4 -> {
                                drawCircle(pine, 6f, pt(29, 23), style = Stroke(3f))
                                drawRoundRect(pine, pt(7, 16), Size(21f, 17f), CornerRadius(5f))
                                drawOval(honey, pt(9, 15), Size(17f, 4f))
                                drawLine(peach, pt(15, 11), pt(13, 6), 2f, StrokeCap.Round)
                                drawLine(peach, pt(21, 11), pt(19, 5), 2f, StrokeCap.Round)
                            }
                            5 -> {
                                drawCircle(peach, 9f, pt(26, 13))
                                polygon(mint, listOf(pt(0, 25), pt(11, 10), pt(39, 40), pt(0, 40)))
                                polygon(pine, listOf(pt(0, 33), pt(24, 21), pt(40, 28), pt(40, 40), pt(0, 40)))
                                drawLine(chalk, pt(15, 33), pt(28, 33), 1f)
                            }
                            6 -> {
                                drawRect(chalk, pt(10, 18), Size(20f, 17f))
                                polygon(peach, listOf(pt(4, 19), pt(19, 5), pt(36, 19)))
                                drawRect(pine, pt(13, 23), Size(6f, 12f))
                                drawRect(honey, pt(22, 23), Size(6f, 6f))
                                drawLine(mint, pt(0, 36), pt(40, 36), 3f)
                            }
                            else -> {
                                drawLine(indigo, pt(19, 25), pt(14, 37), 1f)
                                polygon(peach, listOf(pt(21, 3), pt(33, 14), pt(18, 29)))
                                polygon(honey, listOf(pt(21, 3), pt(9, 12), pt(18, 29)))
                                drawCircle(chalk, 3f, pt(32, 30))
                            }
                        }
                    }
                }
            }
            if (filled) {
                Text(if (photo == null || failed) words[kind] else "PHOTO", fontSize = 6.sp, lineHeight = 8.sp,
                    maxLines = 1, color = pine, fontWeight = FontWeight.Bold)
            } else Spacer(Modifier.height(3.dp))
        }
    }
}
