package io.daytrace.app

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import kotlinx.coroutines.launch

internal object Motion {
    const val Press = 110
    const val State = 220
    const val Fade = 240
    // 覆盖页退出比入场略快：有缓冲、不拖沓，快速连点也不等。
    const val Exit = 280
    const val Page = 340
    const val Sheet = 360
    const val Photo = 320
    // Weighted, not floaty: a gentler attack than the old (.22, .75, .22, 1)
    // so movement gathers instead of jumping, then a long settle with no
    // overshoot. Paired with the longer durations and shorter travel below,
    // peak speed drops by roughly half while the start stays responsive.
    val Ease = CubicBezierEasing(.32f, .72f, .24f, 1f)
}

/** A single live lazy layout. Never retain or draw a detached list to animate an exit. */
internal data class Place(val page: Section, val date: LocalDate?, val detail: Boolean) {
    val depth get() = when {
        detail -> 2
        date != null || (page != Section.Calendar && page != Section.Home) -> 1
        else -> 0
    }
}

// 位移预算与 MotionTest 一致（|x| <= 16dp）：短行程 + 长时长，
// 峰值速度低，快速连切时方向翻转也不会甩出残影。
internal enum class Arrival(val x: Int, val y: Int, val scale: Float, val duration: Int) {
    Still(0,0,1f,0),
    NextTab(14,0,1f,Motion.Page), PreviousTab(-14,0,1f,Motion.Page),
    OpenDay(16,0,1f,Motion.Page), OpenDetail(16,0,1f,Motion.Page),
    Filter(0,-6,1f,Motion.State), Forward(16,0,1f,Motion.Page),
    Back(-14,0,1f,Motion.Page), NextDay(12,0,1f,Motion.State), PreviousDay(-12,0,1f,Motion.State)
}

internal fun arrival(from: Place, to: Place): Arrival = when {
    from == to -> Arrival.Still
    to.depth < from.depth -> Arrival.Back
    to.detail -> Arrival.OpenDetail
    from.date != null && to.date != null -> if (to.date > from.date) Arrival.NextDay else Arrival.PreviousDay
    to.date != null -> Arrival.OpenDay
    to.page == Section.Search -> Arrival.Filter
    to.depth > 0 -> Arrival.Forward
    to.page == Section.Calendar -> Arrival.PreviousTab
    else -> Arrival.NextTab
}

private class History(var last: Place)

private class HistoryKey(var last: Any?)

/**
 * Compose already folds the system animator duration scale into composition
 * animations, so durations need no help here. What the scale cannot remove is
 * the first frame: an Animatable starting at 0 still draws one displaced,
 * faded frame before snapping to its end. When the user has removed
 * animations (scale 0), callers use this to skip travel and scale entirely
 * instead of merely playing them faster.
 */
@Composable
internal fun rememberReducedMotion(): Boolean {
    val resolver = LocalContext.current.contentResolver
    fun removed() = Settings.Global.getFloat(
        resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    var reduced by remember(resolver) { mutableStateOf(removed()) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { reduced = removed() }
        }
        resolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return reduced
}

@Composable
internal fun Modifier.pageMotion(place: Place): Modifier {
    val history = remember { History(place) }
    val reduced = rememberReducedMotion()
    // 单页绘制：旧页不保留、不透叠；动画只作用于新页自身，
    // 新页带不透明底滑入+淡入，返回反向，无文字残影。
    val spec = if (reduced) Arrival.Still else arrival(history.last, place)
    // 位移与透明度是跨页面复用的同一组 Animatable：快速连切时
    // 从当前值继续收尾，不新建动画、不跳回起点，方向翻转也不甩影。
    val offset = remember { Animatable(Offset.Zero, Offset.VectorConverter) }
    val alpha = remember { Animatable(1f) }
    // 绘制前就位，避免新页先以全透明度闪一帧再开始滑入。
    SideEffect {
        if (history.last != place) {
            history.last = place
            if (spec == Arrival.Still) {
                offset.trySnapTo(Offset.Zero)
                alpha.trySnapTo(1f)
            } else if (offset.value == Offset.Zero && alpha.value >= .999f) {
                offset.trySnapTo(Offset(spec.x.toFloat(), spec.y.toFloat()))
                alpha.trySnapTo(.35f)
            }
        }
    }
    LaunchedEffect(place) {
        if (spec != Arrival.Still) {
            launch { offset.animateTo(Offset.Zero, tween(spec.duration, easing = Motion.Ease)) }
            alpha.animateTo(1f, tween(spec.duration, easing = Motion.Ease))
        }
    }
    return graphicsLayer {
        translationX = offset.value.x.dp.toPx()
        translationY = offset.value.y.dp.toPx()
        this.alpha = alpha.value
    }
}

/**
 * 覆盖页（设置/个人/同步/标签/邮票墙）：不透明整页自右推入、
 * 关闭时整页向右推出，下层干净露出。全程不透明，不与下层文字
 * 透叠；单实例 AnimatedVisibility，快速开关只反转同一动画，
 * 不叠第二份。退出期间拦截触摸并清空无障碍，避免误触将走的页。
 * 退出保留的是同一实例（邮票墙懒列表亦然），不绘制已脱离的旧页。
 */
@Composable
internal fun OverlayPage(visible: Boolean, content: @Composable () -> Unit) {
    val reduced = rememberReducedMotion()
    AnimatedVisibility(
        visible = visible,
        enter = if (reduced) EnterTransition.None
            else slideInHorizontally(tween(Motion.Page, easing = Motion.Ease)) { it },
        exit = if (reduced) ExitTransition.None
            else slideOutHorizontally(tween(Motion.Exit, easing = Motion.Ease)) { it }
    ) {
        Box(
            Modifier.fillMaxSize()
                .shadow(10.dp, ambientColor = Color.Black.copy(alpha = .10f),
                    spotColor = Color.Black.copy(alpha = .18f))
                .background(MaterialTheme.colorScheme.background)
                .clipToBounds()
                .then(if (visible) Modifier else Modifier.clearAndSetSemantics { })
        ) {
            content()
            if (!visible) Box(Modifier.fillMaxSize().pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent().changes.forEach { it.consume() }
                }
            })
        }
    }
}

/**
 * 标题淡入：月份/页名变化时先压暗再顺滑亮起，单份文字不透叠。
 * 首次出现不演；快速连变从当前透明度继续，不闪烁堆叠。
 */
@Composable
internal fun Modifier.titleFade(key: Any?): Modifier {
    val reduced = rememberReducedMotion()
    val alpha = remember { Animatable(1f) }
    val seen = remember { HistoryKey(key) }
    SideEffect {
        if (seen.last != key) {
            seen.last = key
            if (!reduced) alpha.trySnapTo(minOf(alpha.value, .45f))
        }
    }
    LaunchedEffect(key) {
        if (reduced) alpha.snapTo(1f)
        else if (alpha.value < 1f) alpha.animateTo(1f, tween(Motion.State, easing = Motion.Ease))
    }
    return graphicsLayer { this.alpha = alpha.value }
}

/** 弹窗/菜单入场：轻缩放+上浮+淡入；关闭即移除不做退出动画。 */
@Composable
internal fun Modifier.popMotion(): Modifier {
    val reduced = rememberReducedMotion()
    val progress = remember { Animatable(if (reduced) 1f else 0f) }
    LaunchedEffect(progress) {
        if (progress.value < 1f) {
            progress.animateTo(1f, tween(Motion.Fade, easing = Motion.Ease))
        }
    }
    return graphicsLayer {
        val left = 1f - progress.value
        translationY = 8.dp.toPx() * left
        scaleX = 1f - .04f * left
        scaleY = scaleX
        alpha = progress.value
    }
}
