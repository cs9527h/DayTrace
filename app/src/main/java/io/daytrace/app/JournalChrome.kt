package io.daytrace.app

import androidx.compose.foundation.*
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import java.time.*
import java.time.format.DateTimeFormatter

@Composable
internal fun SearchInk(label: String?) = Ink(Glyph.Search, label, Modifier.size(21.dp))

@Composable
internal fun MoreInk(label: String, tint: Color = LocalContentColor.current) =
    Ink(Glyph.More, label, color = tint)

@Composable
internal fun BackAction(back: () -> Unit) {
    RoundAction(back) { Ink(Glyph.Back, tr("返回","返回","Back"), Modifier.size(20.dp)) }
}

@Composable
internal fun NewEntryButton(draft: Boolean, action: () -> Unit) {
    val label = if (draft) tr("继续草稿", "繼續草稿", "Resume draft") else tr("新建日记", "新增日記", "New entry")
    val source = remember { MutableInteractionSource() }
    val down by source.collectIsPressedAsState()
    val amount by animateFloatAsState(if (down) .96f else 1f,
        tween(Motion.Press, easing = Motion.Ease), label = "write press")
    // A short, dark contact shadow grounds the disc on the paper instead of
    // the tall soft one that made it hover; pressing settles it further.
    val lift by animateDpAsState(if (down) 2.dp else 4.dp,
        tween(Motion.Press, easing = Motion.Ease), label = "write lift")
    Surface(onClick = action, shape = CircleShape, color = MaterialTheme.colorScheme.primary,
        shadowElevation = 0.dp,
        interactionSource = source, modifier = Modifier.size(52.dp)
            .shadow(lift, CircleShape, ambientColor = Color.Black.copy(alpha = .12f),
                spotColor = Color.Black.copy(alpha = .20f))
            .graphicsLayer {
                scaleX = amount; scaleY = amount
            }) {
        Box(contentAlignment = Alignment.Center) {
            if (draft) Ink(Glyph.Pen, label, Modifier.size(22.dp))
            else {
                val ink = LocalContentColor.current
                // 与全站图标同一描边（24 网格 1.7，23dp 画布约 1.65dp），
                // 臂端内收、光学居中，不再比其他图标粗一圈。
                Canvas(Modifier.size(23.dp).semantics { contentDescription = label }) {
                    val inset = 2.2.dp.toPx()
                    drawLine(ink, Offset(inset, center.y), Offset(size.width - inset, center.y), 1.7.dp.toPx(), StrokeCap.Round)
                    drawLine(ink, Offset(center.x, inset), Offset(center.x, size.height - inset), 1.7.dp.toPx(), StrokeCap.Round)
                }
            }
        }
    }
}

/**
 * 底部加号单实例：主页面与单日页共用同一颗圆钮，固定居中，
 * 切换时只在原地淡出淡入（纵向随底栏有无微调 8dp），
 * 不横移、不双影。快速连切从当前透明度继续，不叠动画。
 * 离开主页面（搜索/收藏等）同样原地淡出，不突兀消失。
 */
@Composable
internal fun EntryActions(day: Boolean, draft: Boolean, visible: Boolean = true, action: () -> Unit) {
    val reduced = rememberReducedMotion()
    val lift by animateDpAsState(if (day) 16.dp else 8.dp,
        tween(if (reduced) 0 else Motion.State, easing = Motion.Ease), label = "write lift")
    val fade = remember { Animatable(1f) }
    val seen = remember { object { var day: Boolean? = null } }
    LaunchedEffect(day) {
        if (seen.day == null || seen.day == day) {
            seen.day = day
            return@LaunchedEffect
        }
        seen.day = day
        if (reduced) fade.snapTo(1f)
        else {
            fade.animateTo(.3f, tween(Motion.Press, easing = Motion.Ease))
            fade.animateTo(1f, tween(Motion.State, easing = Motion.Ease))
        }
    }
    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))) {
        AnimatedVisibility(
            visible = visible,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = lift)
                .then(if (visible) Modifier else Modifier.clearAndSetSemantics { }),
            enter = fadeIn(tween(if (reduced) 0 else Motion.Fade, easing = Motion.Ease)) +
                scaleIn(tween(if (reduced) 0 else Motion.Fade, easing = Motion.Ease), initialScale = .92f),
            exit = fadeOut(tween(if (reduced) 0 else Motion.Press)) +
                scaleOut(tween(if (reduced) 0 else Motion.Press), targetScale = .94f)
        ) {
            Box(Modifier.graphicsLayer { alpha = fade.value }) {
                NewEntryButton(draft) { if (visible) action() }
            }
        }
    }
}

@Composable
internal fun JournalNav(calendar: Boolean, choose: (Section) -> Unit) {
    val colors = MaterialTheme.colorScheme
    // One continuous lip rises behind the compose action, without a second floating card.
    val insets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    // drawBehind, not drawWithCache: the cached path kept the old surface
    // colour after switching between light and dark themes.
    Box(Modifier.fillMaxWidth().drawBehind {
        val cx = size.width / 2
        val d = 8.dp.toPx()
        val top = Path().apply {
            moveTo(0f, d)
            lineTo(cx - 5*d, d)
            cubicTo(cx - 2.5f*d, d, cx - 2.35f*d, 0f, cx, 0f)
            cubicTo(cx + 2.35f*d, 0f, cx + 2.5f*d, d, cx + 5*d, d)
            lineTo(size.width, d)
            lineTo(size.width, size.height)
            lineTo(0f, size.height)
            close()
        }
        drawPath(top, colors.surface)
    }, contentAlignment = Alignment.TopCenter) {
        Row(Modifier.widthIn(max = 740.dp).fillMaxWidth().windowInsetsPadding(insets.only(
            WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)).height(72.dp),
            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f),contentAlignment=Alignment.Center) { TabSymbol(true, calendar, tr("日历", "月曆", "Calendar")) { choose(Section.Calendar) } }
            Spacer(Modifier.weight(1f))
            Box(Modifier.weight(1f),contentAlignment=Alignment.Center) { TabSymbol(false, !calendar, tr("时间轴", "時間軸", "Timeline")) { choose(Section.Home) } }
        }
    }
}

@Composable
private fun TabSymbol(calendar: Boolean, active: Boolean, label: String, choose: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val ink by animateColorAsState(if (active) colors.primary else colors.onSurfaceVariant,
        tween(Motion.State, easing = Motion.Ease), label = "tab ink")
    val selected by animateFloatAsState(if (active) 1f else 0f, tween(Motion.State, easing = Motion.Ease),
        label = "tab position")
    Column(Modifier.width(64.dp).height(64.dp).clip(RoundedCornerShape(18.dp))
        .selectable(active, role = Role.Tab, onClick = choose)
        .semantics { contentDescription = label },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center) {
        Canvas(Modifier.size(25.dp).graphicsLayer {
            scaleX = .97f + .03f * selected
            scaleY = scaleX
        }) {
            val unit = size.width / 26
            withTransform({ scale(unit, unit, Offset.Zero) }) {
                if (calendar) {
                    // Selected is a pale wash with a pine outline, not a solid
                    // block of green competing with the compose button.
                    if (selected > 0f) drawRoundRect(
                        colors.primaryContainer.copy(alpha = selected), Offset(2f, 4f),
                        Size(22f, 20f), CornerRadius(5f))
                    drawRoundRect(ink, Offset(2f, 4f), Size(22f, 20f), CornerRadius(5f),
                        style = Stroke(GlyphStroke))
                    listOf(8f, 18f).forEach { x ->
                        drawLine(ink, Offset(x, 2f), Offset(x, 6f), GlyphStroke, StrokeCap.Round)
                    }
                    drawLine(ink, Offset(3f, 10f), Offset(23f, 10f), 1.5f)
                    repeat(6) { i -> drawCircle(ink, 1.05f, Offset(7f + i % 3 * 6, 14f + i / 3 * 5)) }
                } else {
                    repeat(3) { i ->
                        val y = 5f + i * 8
                        drawCircle(ink, 2.5f, Offset(5f, y), style = if (active) Fill else Stroke(GlyphStroke))
                        drawLine(ink, Offset(12f, y), Offset(if (i == 1) 19f else 23f, y), GlyphStroke, StrokeCap.Round)
                    }
                }
            }
        }
        Text(label, style = MaterialTheme.typography.labelSmall, color = ink, maxLines = 1)
    }
}

@Composable
internal fun DayHeader(day: LocalDate, records: List<Entry>, store: Store) {
    Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
        .padding(horizontal = JournalStyle.pageInset, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        // Saveable so rotating with the stamp picker open keeps it open,
        // matching the picker's own saveable selection state.
        var picking by rememberSaveable(day) { mutableStateOf(false) }
        val stampLabel = tr("选择邮票标记", "選擇郵票標記", "Choose stamp mark")
        Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clickable(onClickLabel = stampLabel) { picking = true }
            .semantics { contentDescription = stampLabel },
            contentAlignment = Alignment.Center) {
            Postage(day, records, store, Modifier.width(41.dp))
        }
        if (picking) StampPicker(day, store) { picking = false }
        val pattern = tr("M月d日 EEE", "M月d日 EEE", "MMM d, EEE")
        val locale = uiLocale()
        val heading = remember(day, pattern, locale) {
            day.format(DateTimeFormatter.ofPattern(pattern, locale))
        }
        Text(heading,
            Modifier.weight(1f).padding(start = 13.dp).titleFade(day),
            style = MaterialTheme.typography.titleLarge, maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}

@Composable
internal fun FavoriteInk(active: Boolean) {
    val colors = MaterialTheme.colorScheme
    val tint by animateColorAsState(if (active) colors.tertiary else colors.onSurfaceVariant,
        tween(Motion.State, easing = Motion.Ease), label = "favorite ink")
    val amount by animateFloatAsState(if (active) 1.06f else 1f,
        tween(Motion.State, easing = Motion.Ease), label = "favorite size")
    Ink(Glyph.Heart,
        if (active) tr("取消收藏", "取消收藏", "Remove favorite") else tr("收藏", "收藏", "Favorite"),
        Modifier.size(20.dp).graphicsLayer { scaleX = amount; scaleY = amount }, color = tint, filled = active)
}

@Composable
internal fun DetailPage(
    entry: Entry, store: Store, back: () -> Unit, edit: () -> Unit, favorite: () -> Unit,
    remove: () -> Unit, onView: (List<String>, Int) -> Unit, share: () -> Unit = {}
) {
    var menu by rememberSaveable(entry.id) { mutableStateOf(false) }
    val pattern = tr("uuuu年M月d日 EEE HH:mm", "uuuu年M月d日 EEE HH:mm",
        "EEE, MMM d, uuuu · HH:mm")
    val locale = uiLocale()
    // ofPattern is not free; favorite toggles recompose this page.
    val label = remember(entry.time, entry.zone, pattern, locale) {
        Instant.ofEpochMilli(entry.time).atZone(ZoneId.of(entry.zone))
            .format(DateTimeFormatter.ofPattern(pattern, locale))
    }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)) {
                BackAction(back)
                Spacer(Modifier.weight(1f))
                RoundAction(favorite) {
                    FavoriteInk(entry.favorite)
                }
                RoundAction(edit) { Ink(Glyph.Edit, tr("编辑", "編輯", "Edit"), Modifier.size(21.dp)) }
                Box {
                    RoundAction({ menu = true }) { MoreInk(tr("日记操作", "日記操作", "Entry options")) }
                    PaperMenu(menu, onDismissRequest = { menu = false }) {
                        MenuOption(tr("分享", "分享", "Share"), Glyph.Share) { menu = false; share() }
                        MenuOption(tr("移入回收站", "移至回收筒", "Move to trash"), Glyph.Bin, danger = true) { menu = false; remove() }
                    }
                }
            }
            Column(Modifier.align(Alignment.CenterHorizontally).widthIn(max = 740.dp).fillMaxWidth().weight(1f).clipToBounds()
                .verticalScroll(rememberSaveable(entry.id, saver = ScrollState.Saver) { ScrollState(0) })
                .padding(horizontal = JournalStyle.readingInset, vertical = 16.dp)) {
                Text(listOf(label, entry.mood, entry.weather).filter(String::isNotBlank).joinToString("   "),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.height(14.dp))
                EntryBody(entry, store, onView, true)
            }
        }
    }
}
