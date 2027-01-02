package cn.liuguang.cinema.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalViewConfiguration

/** Immediate down feedback even in nested scrolling containers. It observes but never
 * consumes the pointer. Selection, long-press, semantics and focus stay with clickable.
 * The press scales down on a damped spring; only the graphics layer changes. */
@Composable internal fun Modifier.pressFeedback(enabled: Boolean = true): Modifier {
    val layout = LocalLayout.current
    if (!enabled || layout.tv) return this
    val reduced = layout.reduce
    val tint: Color = LocalContentColor.current.copy(alpha = .085f)
    val slop = LocalViewConfiguration.current.touchSlop
    val pressed = remember { mutableStateOf(false) }
    val scale = remember { Animatable(1f) }
    val animationScope = rememberCoroutineScope()
    val calm by rememberUpdatedState(reduced)

    val pointer = Modifier.pointerInput(slop, enabled) {
        var id: PointerId? = null
        var origin = Offset.Zero
        var animation: Job? = null
        fun feedback(down: Boolean) {
            if (pressed.value == down) return
            pressed.value = down
            animation?.cancel()
            animation = animationScope.launch {
                val target = if (down && !calm) .975f else 1f
                if (calm) scale.snapTo(1f)
                else scale.animateTo(target, spring(
                    dampingRatio = if (down) Spring.DampingRatioNoBouncy else .82f,
                    stiffness = Spring.StiffnessMediumLow
                ))
            }
        }
        try {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val touch = event.changes.singleOrNull()
                    if (touch == null || !touch.pressed || touch.isConsumed) {
                        id = null
                        feedback(false)
                    } else if (!touch.previousPressed) {
                        id = touch.id
                        origin = touch.position
                        feedback(true)
                    } else if (id != null && (touch.id != id ||
                            (touch.position - origin).getDistanceSquared() > slop * slop)) {
                        id = null
                        feedback(false)
                    }
                }
            }
        } finally {
            animation?.cancel()
            pressed.value = false
            scale.snapTo(1f)
        }
    }

    return this.then(pointer).graphicsLayer {
        val value = scale.value
        scaleX = value
        scaleY = value
    }.drawWithContent {
        drawContent()
        if (pressed.value) drawRect(tint)
    }
}
