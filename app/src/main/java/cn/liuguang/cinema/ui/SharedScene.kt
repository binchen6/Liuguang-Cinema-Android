package cn.liuguang.cinema.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.data.Film
import kotlin.math.roundToInt

internal data class SharedArtworkKey(val identity: String, val origin: String, val wide: Boolean)

/**
 * One cover and its twin poster on the detail page. Both nodes report their window
 * rectangle into the same anchor so a single flight can interpolate between them in
 * either direction; the resolved cover source travels with the anchor so the flying
 * copy never resolves, downloads or decodes a second image.
 */
@Stable
internal class CoverAnchor(val film: Film, val key: SharedArtworkKey) {
    /** Corner radii in dp, ordered topStart, topEnd, bottomEnd, bottomStart. */
    var corners = floatArrayOf(14f, 14f, 14f, 14f)
    var detailCorners = floatArrayOf(12f, 12f, 12f, 12f)
    var alignment: Alignment = Alignment.Center
    /** Applied to the origin rectangle so a parallaxed cover still starts where it is drawn. */
    var visual: (Rect) -> Rect = { it }
    var originCoords: LayoutCoordinates? = null
    var detailCoords: LayoutCoordinates? = null
    /** Kept so a page leaving the composition cannot strand a flight that is still running. */
    private var originRect: Rect? = null
    private var detailRect: Rect? = null
    var pin by mutableStateOf<CoverPin?>(null)
        private set
    var ready by mutableStateOf(false)
        internal set
    /** Stack depth the cover was tapped from. A return to it starts the reverse flight. */
    var fromDepth = 0

    fun origin(): Rect? =
        (originCoords?.takeIf { it.isAttached }?.boundsInWindow() ?: originRect)?.let(visual)

    fun detail(): Rect? = detailCoords?.takeIf { it.isAttached }?.boundsInWindow() ?: detailRect

    fun accept(resolved: CoverPin) {
        val current = pin
        if (current == null || current.tile != resolved.tile || current.model !== resolved.model ||
            current.pending != resolved.pending) pin = resolved
    }

    fun place(destination: Boolean, coordinates: LayoutCoordinates) {
        if (!coordinates.isAttached) return
        val rect = coordinates.boundsInWindow()
        if (destination) {
            detailCoords = coordinates
            detailRect = rect
        } else {
            originCoords = coordinates
            originRect = rect
        }
        if (!ready && originRect != null && detailRect != null) ready = true
    }
}

@Stable
internal class CoverJourney {
    private val frames = mutableStateListOf<CoverAnchor>()
    var stackDepth by mutableIntStateOf(0)
        private set
    /** True from the tap until the cover lifts off. The origin's decorations fade meanwhile. */
    var opening by mutableStateOf(false)
    var flying by mutableStateOf(false)
    var armSerial by mutableLongStateOf(0L)
        private set
    val top: CoverAnchor? get() = frames.lastOrNull()
    val frameCount: Int get() = frames.size
    /** The twin poster is the page in front, so the origin cover is not on screen. */
    val attached: Boolean get() = frames.lastOrNull()?.let { stackDepth > it.fromDepth } == true

    fun updateDepth(depth: Int) {
        stackDepth = depth.coerceAtLeast(0)
    }

    /** Idempotent: re-arming the live top frame never duplicates it or rewinds its origin depth. */
    fun arm(anchor: CoverAnchor) {
        val existing = frames.indexOfFirst { it === anchor }
        if (existing >= 0 && existing == frames.lastIndex) {
            if (!opening) opening = true
            return
        }
        if (existing >= 0) frames.removeAt(existing)
        anchor.fromDepth = stackDepth
        frames.add(anchor)
        opening = true
        armSerial++
    }

    /** Drops a cover that armed a flight but never pushed past its origin depth. */
    fun rollbackArm(anchor: CoverAnchor? = top) {
        val target = anchor ?: return
        if (target.fromDepth < stackDepth) return
        while (frames.remove(target)) { }
        opening = false
        if (frames.isEmpty()) flying = false
    }

    fun pop() {
        if (frames.isNotEmpty()) frames.removeAt(frames.lastIndex)
        opening = false
    }

    /** Drops every frame whose origin page is already behind the current depth. */
    fun trim(depth: Int) {
        while (frames.isNotEmpty() && depth <= frames.last().fromDepth) frames.removeAt(frames.lastIndex)
        opening = false
    }
}

internal val LocalCoverJourney = staticCompositionLocalOf<CoverJourney?> { null }

/** Critically damped: no overshoot to hand off, and the same curve runs in both directions. */
internal val coverFlight = spring<Float>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 400f, visibilityThreshold = .001f)
internal const val coverDetachMs = 84L
internal const val coverSettleMs = 150
internal const val coverExitMs = 230

/**
 * Reuses the anchor a live flight already owns so a returning page keeps refreshing the
 * rectangle the cover will land on.
 */
@Composable
internal fun coverAnchor(
    film: Film, origin: String, wide: Boolean,
    corners: FloatArray = cardCorners,
    alignment: Alignment = Alignment.Center,
    visual: (Rect) -> Rect = { it }
): CoverAnchor {
    val key = SharedArtworkKey(film.identity, origin, wide)
    val live = LocalCoverJourney.current?.top?.takeIf { it.key == key }
    if (live != null) {
        live.corners = corners
        live.alignment = alignment
        live.visual = visual
        return live
    }
    val anchor = remember(film, key) { CoverAnchor(film, key) }
    anchor.corners = corners
    anchor.alignment = alignment
    anchor.visual = visual
    return anchor
}

internal fun coverCorners(dp: Float) = floatArrayOf(dp, dp, dp, dp)

private val cardCorners = coverCorners(14f)

/** The cover itself is carried by the flight layer, so both twins stay hidden while it runs. */
@Composable
internal fun Modifier.sharedArtwork(anchor: CoverAnchor, destination: Boolean = false, cornerDp: Float = 0f): Modifier {
    val journey = LocalCoverJourney.current ?: return this
    val layout = LocalLayout.current
    if (layout.tv || layout.reduce) return this
    val frame = journey.top?.takeIf { it === anchor }
    return Modifier
        .onPlaced {
            if (destination && cornerDp > 0f && anchor.detailCorners[0] != cornerDp) {
                anchor.detailCorners = coverCorners(cornerDp)
            }
            anchor.place(destination, it)
        }
        .graphicsLayer {
            val hidden = frame != null && (journey.flying || (destination && journey.opening))
            alpha = if (hidden) 0f else 1f
        }
}

/**
 * Everything drawn on top of a cover. It leaves before the cover lifts off and comes back
 * after it lands, so the flight layer never has to cut it off mid-air.
 */
@Composable
internal fun Modifier.coverDecor(anchor: CoverAnchor, destination: Boolean = false): Modifier {
    val journey = LocalCoverJourney.current ?: return this
    val layout = LocalLayout.current
    if (layout.tv || layout.reduce) return this
    val frame = journey.top?.takeIf { it === anchor }
    val hidden = frame != null && (journey.flying || journey.opening || (!destination && journey.attached))
    val alpha = animateFloatAsState(
        if (hidden) 0f else 1f,
        tween(if (hidden) coverDetachMs.toInt() else coverSettleMs, easing = returnEase),
        label = "封面装饰"
    )
    return graphicsLayer { this.alpha = alpha.value.coerceIn(0f, 1f) }
}

@Composable
internal fun coverFlightActive(): Boolean {
    val journey = LocalCoverJourney.current ?: return false
    return journey.flying
}

internal data class CoverFlightScales(val outerX: Float, val outerY: Float, val innerX: Float, val innerY: Float)

/** Outer clip box morphs to (w, h); inner counter-scale makes the artwork's net scale uniform (crop, no stretch). */
internal fun coverFlightScales(w: Float, h: Float, targetW: Float, targetH: Float): CoverFlightScales {
    val safeW = targetW.coerceAtLeast(1f)
    val safeH = targetH.coerceAtLeast(1f)
    val outerX = (w / safeW).coerceAtLeast(.001f)
    val outerY = (h / safeH).coerceAtLeast(.001f)
    val uniform = maxOf(w / safeW, h / safeH).coerceAtLeast(.001f)
    return CoverFlightScales(outerX, outerY, uniform / outerX, uniform / outerY)
}

/**
 * The single moving layer. The artwork subtree is measured once at its fixed destination
 * size; every frame interpolates only graphicsLayer translation/scale and a quantized,
 * cache-reused corner shape, without recomposing or remeasuring the image.
 */
@Composable
internal fun CoverFlightOverlay(journey: CoverJourney, progress: State<Float>, modifier: Modifier) {
    val anchor = journey.top ?: return
    if (!journey.flying) return
    var host by remember(anchor) { mutableStateOf(Offset.Zero) }
    val density = LocalDensity.current
    val targetSize = remember(anchor) {
        val rect = anchor.detail() ?: anchor.origin()
        IntSize(
            (rect?.width ?: 1f).roundToInt().coerceAtLeast(1),
            (rect?.height ?: 1f).roundToInt().coerceAtLeast(1)
        )
    }
    val targetModifier = remember(targetSize, density) {
        Modifier.size(with(density) { targetSize.width.toDp() }, with(density) { targetSize.height.toDp() })
    }
    val shapeCache = remember(anchor) { HashMap<Long, RoundedCornerShape>() }
    Box(modifier.onPlaced { host = it.boundsInWindow().topLeft }) {
        Box(targetModifier.graphicsLayer {
            val from = anchor.origin()
            val to = anchor.detail()
            if (from == null || to == null) {
                alpha = 0f
                return@graphicsLayer
            }
            alpha = 1f
            val p = progress.value.coerceIn(-.02f, 1.02f)
            val w = from.width + (to.width - from.width) * p
            val h = from.height + (to.height - from.height) * p
            val scaleX = (w / targetSize.width).coerceAtLeast(.001f)
            val scaleY = (h / targetSize.height).coerceAtLeast(.001f)
            transformOrigin = TransformOrigin(0f, 0f)
            translationX = from.left + (to.left - from.left) * p - host.x
            translationY = from.top + (to.top - from.top) * p - host.y
            val scales = coverFlightScales(w, h, targetSize.width.toFloat(), targetSize.height.toFloat())
            this.scaleX = scales.outerX
            this.scaleY = scales.outerY
            val meanScale = ((scaleX + scaleY) * .5f).coerceAtLeast(.05f)
            val a = anchor.corners
            val b = anchor.detailCorners
            var packed = 0L
            val localDp = FloatArray(4)
            for (i in 0..3) {
                val screenDp = (a[i] + (b[i] - a[i]) * p.coerceIn(0f, 1f)).coerceAtLeast(0f)
                val q = ((screenDp / meanScale) * 2f).roundToInt().coerceIn(0, 0x3FFF)
                localDp[i] = q * .5f
                packed = packed or ((q.toLong() and 0x3FFFL) shl (42 - i * 14))
            }
            var cached = shapeCache[packed]
            if (cached == null) {
                if (shapeCache.size > 128) shapeCache.clear()
                cached = RoundedCornerShape(localDp[0].dp, localDp[1].dp, localDp[2].dp, localDp[3].dp)
                shapeCache[packed] = cached
            }
            clip = true
            shape = cached
        }) {
            Box(Modifier.fillMaxSize().graphicsLayer {
                val from = anchor.origin()
                val to = anchor.detail()
                if (from == null || to == null) return@graphicsLayer
                val p = progress.value.coerceIn(-.02f, 1.02f)
                val w = from.width + (to.width - from.width) * p
                val h = from.height + (to.height - from.height) * p
                val scales = coverFlightScales(w, h, targetSize.width.toFloat(), targetSize.height.toFloat())
                transformOrigin = TransformOrigin.Center
                scaleX = scales.innerX
                scaleY = scales.innerY
            }) {
                Artwork(anchor.film, anchor.key.wide, Modifier.fillMaxSize(), edge = true,
                    alignment = anchor.alignment, pin = anchor.pin)
            }
        }
    }
}

@Composable
internal fun CoverSceneContainer(
    enabled: Boolean,
    journey: CoverJourney,
    modifier: Modifier,
    content: @Composable () -> Unit
) {
    if (enabled) Box(modifier) {
        CompositionLocalProvider(LocalCoverJourney provides journey, content = content)
    } else Box(modifier) {
        CompositionLocalProvider(LocalCoverJourney provides null, content = content)
    }
}
