package cn.liuguang.cinema.ui

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.Modifier
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import cn.liuguang.cinema.Screen
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Interaction surfaces share timing while their origins guide bounded directional travel. */
internal enum class TransitionStyle { Card, Menu, Pill }

/** Bounds in fractions of the navigation container, independent of status, fold or IME insets. */
internal data class MenuOrigin(
    val parent: Screen,
    val page: Screen,
    val bounds: Rect,
    val cornerDp: Float = 21f,
    val style: TransitionStyle = TransitionStyle.Menu
) {
    fun frame(size: Size, progress: Float): Rect {
        val p = progress.coerceIn(0f, 1f)
        val px = when (style) {
            TransitionStyle.Pill -> (p * (1.16f - .16f * p)).coerceIn(0f, 1f)
            TransitionStyle.Card, TransitionStyle.Menu -> p
        }
        val py = when (style) {
            TransitionStyle.Card -> (p * (.88f + .12f * p)).coerceIn(0f, 1f)
            TransitionStyle.Pill, TransitionStyle.Menu -> p
        }
        val remX = 1f - px
        val remY = 1f - py
        return Rect(size.width * bounds.left * remX, size.height * bounds.top * remY,
            size.width * (1f - (1f - bounds.right) * remX), size.height * (1f - (1f - bounds.bottom) * remY))
    }

    /** Full source rectangle in pixels. Kept whole so a tapped cover or menu row is never cropped. */
    fun sourceSize(size: Size): Size =
        Size((size.width * bounds.width).coerceAtLeast(0f), (size.height * bounds.height).coerceAtLeast(0f))

    /**
     * Uniform content scale during the tiled reveal. Matches the expanding container's
     * larger normalized axis at every progress point so the scaled page always fills
     * the whole rounded card/menu rectangle with zero transparent edge gap and zero stretch.
     */
    fun contentScale(progress: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        val remaining = 1f - p
        val widthFraction = bounds.width + (1f - bounds.width) * p
        val heightFraction = bounds.height + (1f - bounds.height) * p
        return maxOf(widthFraction, heightFraction, 1f - (1f - maxOf(bounds.width, bounds.height)) * remaining)
            .coerceIn(.20f, 1f)
    }

    fun sourceRect(size: Size): Rect = frame(size, 0f)

    fun contentScale(size: Size, progress: Float): Float {
        if (size.width <= 0f || size.height <= 0f) return contentScale(progress)
        val rect = frame(size, progress)
        return maxOf(rect.width / size.width, rect.height / size.height).coerceIn(.20f, 1f)
    }

    fun revealScale(progress: Float): Float = contentScale(progress)

    fun cornerAt(progress: Float): Float {
        val p = progress.coerceIn(0f, 1f)
        val settle = 1f - smoothCurve(p)
        if (style != TransitionStyle.Card) return cornerDp * settle
        val midBloom = 4f * p * (1f - p) * 7f
        return (cornerDp + midBloom) * settle
    }
}

internal fun smoothCurve(progress: Float): Float {
    val p = progress.coerceIn(0f, 1f)
    return p * p * (3f - 2f * p)
}

/** Tiled reveals use a short smoothstep ramp at both ends of travel. At progress 0
 * the layer is completely transparent, so detaching it cannot flash a stale crop. */
internal fun menuRevealAlpha(progress: Float): Float {
    val p = progress.coerceIn(0f, 1f)
    return smoothCurve((p / .14f).coerceIn(0f, 1f))
}

/** Only a synchronous menu navigation can attach an origin. Do not reuse a tap after
 * opening a dialog, switching root tabs, refreshing data or navigating through a deep link. */
internal class MenuNavigation(private val current: () -> Screen) {
    var container: LayoutCoordinates? = null
    private var pending: MenuOrigin? = null
    private val origins = mutableMapOf<Int, MenuOrigin>()

    fun bounds(source: LayoutCoordinates?): Rect? {
        val host = container ?: return null
        if (!host.isAttached || host.size.width <= 0 || host.size.height <= 0 || source?.isAttached != true) return null
        val rect = try {
            val sameRoot = runCatching { source.findRootCoordinates() === host.findRootCoordinates() }.getOrDefault(false)
            if (sameRoot) host.localBoundingBoxOf(source, clipBounds = true)
            else {
                // Dialog/overlay windows have their own root. Window coordinates keep
                // the origin usable when the sheet covers the same display without
                // ever mixing incompatible coordinate spaces.
                val origin = source.localToWindow(Offset.Zero)
                val hostOrigin = host.localToWindow(Offset.Zero)
                val left = origin.x - hostOrigin.x
                val top = origin.y - hostOrigin.y
                Rect(left, top, left + source.size.width, top + source.size.height)
            }
        } catch (_: RuntimeException) {
            return null
        }
        if (rect.width <= 0f || rect.height <= 0f || !rect.left.isFinite() || !rect.top.isFinite() ||
            !rect.right.isFinite() || !rect.bottom.isFinite()) return null
        val left = (rect.left / host.size.width).coerceIn(0f, 1f)
        val top = (rect.top / host.size.height).coerceIn(0f, 1f)
        val right = (rect.right / host.size.width).coerceIn(0f, 1f)
        val bottom = (rect.bottom / host.size.height).coerceIn(0f, 1f)
        if (right <= left || bottom <= top) return null
        return Rect(left, top, right, bottom)
    }

    fun open(source: LayoutCoordinates?, action: () -> Unit, cornerDp: Float = 20f,
             style: TransitionStyle = TransitionStyle.Menu) {
        val page = current()
        val normalized = bounds(source)
        pending = null
        action()
        val next = current()
        if (page != next && normalized != null) pending = MenuOrigin(page, next, normalized, cornerDp, style)
    }

    fun preview(stack: List<Screen>): MenuOrigin? = origins[stack.size]?.takeIf {
        stack.size >= 2 && it.parent == stack[stack.size - 2] && it.page == stack.last()
    }

    fun resolve(stack: List<Screen>, reduced: Boolean): MenuOrigin? {
        val next = pending
        pending = null
        origins.keys.removeAll { level ->
            level > stack.size || level < 2 || origins[level]?.page != stack[level - 1] || origins[level]?.parent != stack[level - 2]
        }
        if (reduced || stack.size < 2 || stack.last() == Screen.Player) return null
        if (next != null && next.parent == stack[stack.lastIndex - 1] && next.page == stack.last()) origins[stack.size] = next
        return origins[stack.size]
    }
}

internal val LocalMenuNavigation = staticCompositionLocalOf<MenuNavigation?> { null }

private class MenuOutline(private val bounds: Rect, private val cornerDp: Float, private val scale: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val safeScale = scale.coerceAtLeast(.01f)
        val radius = minOf(with(density) { cornerDp.coerceAtLeast(0f).dp.toPx() } / safeScale,
            bounds.height / 2f, bounds.width / 2f).coerceAtLeast(0f)
        return if (radius <= .001f) Outline.Rectangle(bounds)
        else Outline.Rounded(RoundRect(bounds, CornerRadius(radius)))
    }

    override fun equals(other: Any?): Boolean = other is MenuOutline &&
        bounds == other.bounds && cornerDp == other.cornerDp && scale == other.scale
    override fun hashCode(): Int = ((bounds.hashCode() * 31) + cornerDp.hashCode()) * 31 + scale.hashCode()
}

@Composable internal fun Modifier.menuAction(action: () -> Unit): Modifier =
    menuAction(TransitionStyle.Menu,20f,action)

@Composable internal fun Modifier.menuAction(anchor: CoverAnchor?, action: () -> Unit): Modifier {
    val journey = LocalCoverJourney.current
    val layout = LocalLayout.current
    return menuAction(TransitionStyle.Menu,20f) {
        if (anchor != null && journey != null && !layout.tv && !layout.reduce) journey.arm(anchor)
        action()
    }
}

@Composable internal fun Modifier.menuAction(
    style: TransitionStyle,
    cornerDp: Float = 20f,
    action: () -> Unit
): Modifier {
    val owner = LocalMenuNavigation.current ?: return clickable(role = Role.Button, onClick = action)
    val coords = remember { arrayOfNulls<LayoutCoordinates>(1) }
    return onPlaced { coords[0] = it }.pressFeedback()
        .clickable(interactionSource = null, indication = null, role = Role.Button) {
            owner.open(coords[0], action, cornerDp, style)
        }
}

// Zero-slope start and end remove the initial teleport kick (the old 0.18/0.88 curve
// started at ~4.9x average velocity) and settle gently without an abrupt stop.
internal val pageEase = CubicBezierEasing(.28f, 0f, .16f, 1f)
internal val returnEase = CubicBezierEasing(.30f, 0f, .20f, 1f)
internal val sceneSpring = spring<Float>(dampingRatio = .90f, stiffness = 230f)
internal val panelEase = CubicBezierEasing(.20f, .22f, .18f, 1f)

/** Invert the timed return easing to keep the visible edge at the system gesture's progress. */
internal fun backTime(progress: Float): Float {
    val p = progress.coerceIn(0f, 1f)
    if (p == 0f || p == 1f) return p
    var low = 0f
    var high = 1f
    repeat(24) {
        val mid = (low + high) * .5f
        if (returnEase.transform(mid) < p) low = mid else high = mid
    }
    return (low + high) * .5f
}

internal fun movingCorner(progress: Float): Float {
    val p = progress.coerceIn(0f, 1f)
    val settle = ((p - .72f) / .28f).coerceIn(0f, 1f)
    return (21f + 11f * (1f - (2f * p - 1f) * (2f * p - 1f))) * (1f - settle * settle * (3f - 2f * settle))
}

internal fun ShellMotion.moves(incoming: Boolean) = when (this) {
    ShellMotion.Forward, ShellMotion.Peer -> incoming
    ShellMotion.Backward -> !incoming
    ShellMotion.None -> false
}

/** Phone travel and TV crossfades run in one render layer. The rest of the scene does
 * not observe frame updates, allocate bitmaps or remeasure lists. */
@Composable internal fun Modifier.pageTravel(
    scope: AnimatedVisibilityScope,
    motion: ShellMotion, direction: Int, origin: MenuOrigin?, page: Screen, parent: Screen,
    moving: Boolean = true,
    shared: State<Float>? = null
): Modifier {
    val peer = motion == ShellMotion.Peer
    val tv = LocalLayout.current.tv
    val progress: State<Float> = if (!moving) remember { mutableFloatStateOf(1f) }
        else shared ?: scope.transition.animateFloat(transitionSpec = {
            pageTiming(targetState == EnterExitState.Visible, tv, peer, origin != null, origin?.style)
        }, label = "页面行程") { state -> if (state == EnterExitState.Visible) 1f else 0f }
    return pageTravelLayer(progress, peer, direction, origin, page, parent, visible = moving)
}

internal fun pageDurationMs(
    opening: Boolean,
    tv: Boolean,
    peer: Boolean,
    menu: Boolean,
    style: TransitionStyle? = null
): Int = when {
    tv -> if (opening) 126 else 104
    peer -> 220
    menu && style == TransitionStyle.Card -> if (opening) 240 else 200
    menu && style == TransitionStyle.Pill -> if (opening) 220 else 184
    menu -> if (opening) 224 else 188
    opening -> 224
    else -> 190
}

internal fun overlayDurationMs(reduced: Boolean, tv: Boolean, opening: Boolean): Int = when {
    reduced -> 0
    tv -> if (opening) 110 else 90
    opening -> 210
    else -> 160
}

internal fun overlayAnimation(reduced: Boolean, tv: Boolean, opening: Boolean): FiniteAnimationSpec<Float> = when {
    reduced -> snap()
    tv -> tween(overlayDurationMs(false, true, opening), easing = if (opening) pageEase else returnEase)
    else -> sceneSpring
}

@Composable internal fun Modifier.overlayMotion(progress: State<Float>): Modifier {
    val layout = LocalLayout.current
    return graphicsLayer {
        val value = progress.value.coerceIn(0f, 1f)
        alpha = value
        if (layout.tv || layout.reduce) {
            translationY = 0f
            scaleX = 1f
            scaleY = 1f
        } else {
            translationY = (1f - value) * 10.dp.toPx()
            val scale = .985f + .015f * value
            scaleX = scale
            scaleY = scale
        }
        clip = false
        shadowElevation = 0f
    }
}

internal fun predictiveBackEnabled(screen: Screen, player: Boolean, canNavigateBack: Boolean) =
    !player && screen != Screen.Detail && canNavigateBack

internal fun pageTiming(
    opening: Boolean,
    tv: Boolean,
    peer: Boolean,
    menu: Boolean,
    style: TransitionStyle? = null
) = tween<Float>(
    pageDurationMs(opening, tv, peer, menu, style), easing = if (opening) pageEase else returnEase
)

@Composable internal fun Modifier.pageTravelLayer(
    progress: State<Float>, peer: Boolean, direction: Int, origin: MenuOrigin?, page: Screen, parent: Screen,
    visible: Boolean = true
): Modifier {
    val layout = LocalLayout.current
    val reduced = layout.reduce
    val tv = layout.tv
    val surface = LocalHeaderSurface.current
    val threshold = origin?.let { (1f - .025f / it.bounds.top.coerceAtLeast(.05f)).coerceIn(.5f, .98f) } ?: .5f
    if (visible && surface != null && page != parent) LaunchedEffect(progress, page, parent, threshold) {
        surface.top = if (progress.value >= threshold) page else parent
        withTimeoutOrNull(900) {
            snapshotFlow { progress.value }.drop(1).first { value ->
                surface.top = if (value >= threshold) page else parent
                value <= 0f || value >= 1f
            }
        }
    }
    return graphicsLayer {
        clip = false
        shadowElevation = 0f
        if (!visible || reduced) {
            alpha = 1f
            translationX = 0f
            translationY = 0f
            scaleX = 1f
            scaleY = 1f
            return@graphicsLayer
        }
        val p = progress.value.coerceIn(0f, 1f)
        val remaining = 1f - p
        if (tv) {
            alpha = p
            translationX = 0f
            translationY = 0f
            scaleX = 1f
            scaleY = 1f
            return@graphicsLayer
        }
        val directionSign = if (peer) direction else 1
        if (origin != null) {
            val frame = origin.frame(size, p)
            val scale = origin.contentScale(size, p).coerceAtLeast(.01f)
            val overflowX = (size.width * scale - frame.width).coerceAtLeast(0f)
            val clipLeft = (overflowX * .5f) / scale
            alpha = .35f + .65f * smoothCurve((p / .70f).coerceIn(0f, 1f))
            transformOrigin = TransformOrigin(0f, 0f)
            translationX = frame.left - overflowX * .5f
            translationY = frame.top
            scaleX = scale
            scaleY = scale
            val rounded = (origin.cornerAt(p) * 2f).toInt() * .5f
            val sw = (frame.width.coerceAtLeast(0f) / scale * 2f).toInt() * .5f
            val sh = (frame.height.coerceAtLeast(0f) / scale * 2f).toInt() * .5f
            clip = true
            shape = if (rounded <= 0f) RectangleShape
                else MenuOutline(Rect(clipLeft, 0f, clipLeft + sw, sh), rounded, (scale * 100f).toInt() / 100f)
        } else {
            val travel = if (peer) size.width * .10f else 26.dp.toPx()
            alpha = smoothCurve(((p - .10f) / .90f).coerceIn(0f,1f))
            transformOrigin = TransformOrigin(.5f, .5f)
            translationX = remaining * directionSign * travel
            translationY = 0f
            val scale = 1f - (if (peer) 0f else .012f) * remaining
            scaleX = scale
            scaleY = scale
            clip = false
            shape = RectangleShape
        }
    }
}
