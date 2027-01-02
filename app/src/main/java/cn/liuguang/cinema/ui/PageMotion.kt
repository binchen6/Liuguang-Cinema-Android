package cn.liuguang.cinema.ui

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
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
    /** Spatial geometry follows unclamped spring progress so mild overshoot stays elastic,
     * while width, height and rect ordering never invert. */
    fun frame(size: Size, progress: Float): Rect {
        val p = if (progress.isFinite()) progress else 0f
        val inRange = p in 0f..1f
        val rawPx = when (style) {
            TransitionStyle.Pill -> p * (1.16f - .16f * p)
            TransitionStyle.Card, TransitionStyle.Menu -> p
        }
        val px = if (inRange) rawPx.coerceIn(0f, 1f) else rawPx
        val rawPy = when (style) {
            TransitionStyle.Card -> p * (.88f + .12f * p)
            TransitionStyle.Pill, TransitionStyle.Menu -> p
        }
        val py = if (inRange) rawPy.coerceIn(0f, 1f) else rawPy
        val remX = 1f - px
        val remY = 1f - py
        val rawLeft = size.width * bounds.left * remX
        val rawRight = size.width * (1f - (1f - bounds.right) * remX)
        val rawTop = size.height * bounds.top * remY
        val rawBottom = size.height * (1f - (1f - bounds.bottom) * remY)
        val left = if (rawLeft.isFinite()) rawLeft else 0f
        val top = if (rawTop.isFinite()) rawTop else 0f
        val right = if (rawRight.isFinite()) maxOf(left, rawRight) else left
        val bottom = if (rawBottom.isFinite()) maxOf(top, rawBottom) else top
        return Rect(left, top, right, bottom)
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
        val p = (if (progress.isFinite()) progress else 0f).coerceIn(0f, 1f)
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
        val p = (if (progress.isFinite()) progress else 1f).coerceIn(0f, 1f)
        val settle = (1f - smoothCurve(p)).coerceAtLeast(0f)
        val bloom = if (style == TransitionStyle.Card) (4f * p * (1f - p) * 7f).coerceAtLeast(0f) else 0f
        return (cornerDp.coerceAtLeast(0f) + bloom) * settle
    }
}

internal fun smoothCurve(progress: Float): Float {
    val p = progress.coerceIn(0f, 1f)
    return p * p * (3f - 2f * p)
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

/** Pure non-negative spatial effect curve for alpha; never overshoots [0, 1]. */
internal fun effectAlpha(progress: Float): Float =
    (if (progress.isFinite()) progress else 0f).coerceIn(0f, 1f)

internal fun menuRevealAlpha(progress: Float): Float {
    val p = (if (progress.isFinite()) progress else 0f).coerceIn(0f, 1f)
    return smoothCurve((p / .14f).coerceIn(0f, 1f))
}

internal class MenuOutline(private val bounds: Rect, private val cornerDp: Float, private val scale: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val safeScale = if (scale.isFinite()) scale.coerceAtLeast(.01f) else 1f
        val x1 = if (bounds.left.isFinite()) bounds.left else 0f
        val x2 = if (bounds.right.isFinite()) bounds.right else x1
        val y1 = if (bounds.top.isFinite()) bounds.top else 0f
        val y2 = if (bounds.bottom.isFinite()) bounds.bottom else y1
        val left = minOf(x1, x2)
        val top = minOf(y1, y2)
        val safeBounds = Rect(left, top, maxOf(left, x2), maxOf(top, y2))
        val radiusDp = if (cornerDp.isFinite()) cornerDp.coerceAtLeast(0f) else 0f
        val radius = minOf(with(density) { radiusDp.dp.toPx() } / safeScale,
            safeBounds.height / 2f, safeBounds.width / 2f).coerceAtLeast(0f)
        return if (radius <= .001f) Outline.Rectangle(safeBounds)
        else Outline.Rounded(RoundRect(safeBounds, CornerRadius(radius, radius)))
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
        val arm = anchor != null && journey != null && !layout.tv && !layout.reduce
        if (arm) journey?.arm(anchor!!)
        try {
            action()
        } catch (t: Throwable) {
            if (arm) journey?.rollbackArm(anchor)
            throw t
        }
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

// Zero-slope start and end remove the initial teleport kick and settle gently.
internal val pageEase = CubicBezierEasing(.28f, 0f, .16f, 1f)
internal val returnEase = CubicBezierEasing(.30f, 0f, .20f, 1f)
internal val sceneSpring = spring<Float>(dampingRatio = .90f, stiffness = 230f)
internal val panelEase = CubicBezierEasing(.20f, .22f, .18f, 1f)

/** Spatial displacement and scale: gentle physical elasticity, never clamped mid-flight. */
internal val spatialSpring = spring<Float>(dampingRatio = .84f, stiffness = 420f, visibilityThreshold = .001f)
/** Cards, menus and larger containers expanding from a shared origin. */
internal val emphasisSpring = spring<Float>(dampingRatio = .88f, stiffness = 520f, visibilityThreshold = .001f)
/** Pure alpha and color: critically damped with zero overshoot. */
internal val effectSpring = spring<Float>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 500f, visibilityThreshold = .001f)
/** Compact critically damped spatial spring for TV surfaces. */
internal val tvSpatialSpring = spring<Float>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 640f, visibilityThreshold = .001f)
/** Exit spring keeps exits brisk without reverse bounce. */
internal val exitSpatialSpring = spring<Float>(dampingRatio = .90f, stiffness = 460f, visibilityThreshold = .001f)

internal fun pageMotionSpec(
    opening: Boolean,
    tv: Boolean,
    peer: Boolean,
    menu: Boolean,
    style: TransitionStyle? = null
): FiniteAnimationSpec<Float> = when {
    tv -> effectSpring
    menu -> emphasisSpring
    opening -> spatialSpring
    else -> exitSpatialSpring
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
            pageMotionSpec(targetState == EnterExitState.Visible, tv, peer, origin != null, origin?.style)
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
    tv -> tvSpatialSpring
    else -> effectSpring
}

@Composable internal fun Modifier.overlayMotion(progress: State<Float>): Modifier {
    val layout = LocalLayout.current
    return graphicsLayer {
        val raw = if (progress.value.isFinite()) progress.value else 1f
        alpha = effectAlpha(raw)
        if (layout.tv || layout.reduce) {
            translationY = 0f
            scaleX = 1f
            scaleY = 1f
        } else {
            translationY = (1f - raw.coerceIn(-.2f, 1.2f)) * 10.dp.toPx()
            val scale = (.985f + .015f * raw).coerceAtLeast(.90f)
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
        val raw = if (progress.value.isFinite()) progress.value else 1f
        if (tv) {
            alpha = effectAlpha(raw)
            translationX = 0f
            translationY = 0f
            scaleX = 1f
            scaleY = 1f
            return@graphicsLayer
        }
        val directionSign = if (peer) direction else 1
        if (origin != null) {
            val frame = origin.frame(size, raw)
            val scale = origin.contentScale(size, raw).coerceAtLeast(.01f)
            val overflowX = (size.width * scale - frame.width).coerceAtLeast(0f)
            val clipLeft = (overflowX * .5f) / scale
            alpha = effectAlpha(.35f + .65f * smoothCurve((raw.coerceIn(0f, 1f) / .70f).coerceIn(0f, 1f)))
            transformOrigin = TransformOrigin(0f, 0f)
            translationX = frame.left - overflowX * .5f
            translationY = frame.top
            scaleX = scale
            scaleY = scale
            val rounded = (origin.cornerAt(raw) * 2f).toInt() * .5f
            val sw = (frame.width.coerceAtLeast(0f) / scale * 2f).toInt() * .5f
            val sh = (frame.height.coerceAtLeast(0f) / scale * 2f).toInt() * .5f
            clip = true
            shape = if (rounded <= 0f) RectangleShape
                else MenuOutline(Rect(clipLeft, 0f, (clipLeft + sw).coerceAtLeast(clipLeft), sh.coerceAtLeast(0f)),
                    rounded, (scale * 100f).toInt() / 100f)
        } else {
            val remaining = 1f - raw
            val travel = if (peer) size.width * .10f else 26.dp.toPx()
            alpha = effectAlpha(smoothCurve(((raw - .10f) / .90f).coerceIn(0f, 1f)))
            transformOrigin = TransformOrigin(.5f, .5f)
            translationX = remaining * directionSign * travel
            translationY = 0f
            val scale = (1f - (if (peer) 0f else .012f) * remaining).coerceAtLeast(.90f)
            scaleX = scale
            scaleY = scale
            clip = false
            shape = RectangleShape
        }
    }
}
