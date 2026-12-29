package io.daytrace.app

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import java.time.LocalDate

internal object Motion {
    const val Press = 100
    const val State = 155
    const val Page = 235
    const val Sheet = 265
    const val Photo = 285
    val Ease = CubicBezierEasing(.22f, .75f, .22f, 1f)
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
    NextTab(18,0,1f,Motion.State), PreviousTab(-18,0,1f,Motion.State),
    OpenDay(0,10,.978f,Motion.Page), OpenDetail(0,15,.986f,Motion.Page),
    Filter(0,-8,1f,Motion.State), Forward(24,0,1f,Motion.Page),
    Back(-12,0,1.008f,Motion.State), NextDay(13,0,1f,Motion.State), PreviousDay(-13,0,1f,Motion.State)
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

@Composable
internal fun pageMotion(place: Place): Modifier {
    val history = remember { History(place) }
    val spec = remember(place) { arrival(history.last, place) }
    SideEffect { history.last = place }
    val progress = remember(place) { Animatable(if (spec == Arrival.Still) 1f else 0f) }
    LaunchedEffect(progress) {
        if (spec != Arrival.Still) progress.animateTo(1f, tween(spec.duration, easing = Motion.Ease))
    }
    return Modifier.graphicsLayer {
        val left = 1f - progress.value
        translationX = spec.x.dp.toPx() * left
        translationY = spec.y.dp.toPx() * left
        scaleX = 1f + (spec.scale - 1f) * left
        scaleY = scaleX
        alpha = 1f - .46f * left
    }
}
