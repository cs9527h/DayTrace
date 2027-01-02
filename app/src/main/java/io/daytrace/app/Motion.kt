package io.daytrace.app

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.time.LocalDate

internal object Motion {
    const val Press = 110
    const val State = 220
    const val Fade = 240
    const val Page = 300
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

internal enum class Arrival(val x: Int, val y: Int, val scale: Float, val duration: Int) {
    Still(0,0,1f,0),
    NextTab(6,0,1f,Motion.State), PreviousTab(-6,0,1f,Motion.State),
    OpenDay(0,6,.994f,Motion.Page), OpenDetail(0,6,.996f,Motion.Page),
    Filter(0,-4,1f,Motion.State), Forward(10,0,1f,Motion.Page),
    Back(-6,0,1f,Motion.State), NextDay(6,0,1f,Motion.State), PreviousDay(-6,0,1f,Motion.State)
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
    val spec = remember(place, reduced) {
        if (reduced) Arrival.Still else arrival(history.last, place)
    }
    SideEffect { history.last = place }
    val progress = remember(place) { Animatable(if (spec == Arrival.Still) 1f else 0f) }
    LaunchedEffect(progress, spec) {
        if (spec == Arrival.Still) progress.snapTo(1f)
        else progress.animateTo(1f, tween(spec.duration, easing = Motion.Ease))
    }
    return graphicsLayer {
        val left = 1f - progress.value
        translationX = spec.x.dp.toPx() * left
        translationY = spec.y.dp.toPx() * left
        scaleX = 1f + (spec.scale - 1f) * left
        scaleY = scaleX
        // Opaque throughout: a faded page lets the previous page's
        // text ghost through. Travel and scale carry the transition.
        alpha = 1f
    }
}
