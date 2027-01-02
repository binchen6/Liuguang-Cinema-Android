package cn.liuguang.cinema.ui

import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.ViewConfiguration
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.MainActivity
import cn.liuguang.cinema.data.Playback
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

/** Value-equal guard key so pointerInput never restarts on IntArray identity churn. */
internal data class GestureGuard(val top: Int, val bottom: Int, val left: Int, val right: Int)

internal data class GestureExclusionBand(val left: Int, val top: Int, val right: Int, val bottom: Int)

internal enum class MovieDragMode { Pending, HorizontalSeek, LeftBrightness, RightVolume, IgnoredEdge, IgnoredUnseekable }

/** Pure axis lock rule on cumulative drag distance. Returns Pending (0) whenever the
 * axis is not yet dominant; -1 is returned only for terminal per-drag ignore states. */
internal fun classifyMovieDrag(totalDrag: Offset, origin: Offset, width: Int, height: Int,
                               touchSlop: Float, adjust: Boolean, seekable: Boolean,
                               guard: GestureGuard?): MovieDragMode {
    val dx = abs(totalDrag.x)
    val dy = abs(totalDrag.y)
    val w = width.coerceAtLeast(1)
    val h = height.coerceAtLeast(1)
    return when {
        dx >= touchSlop && dx >= 1.35f * dy -> when {
            guard != null && (origin.x < guard.left || origin.x > w - guard.right) -> MovieDragMode.IgnoredEdge
            !seekable -> MovieDragMode.IgnoredUnseekable
            else -> MovieDragMode.HorizontalSeek
        }
        dy >= touchSlop && dy >= 1.35f * dx -> {
            // adjust=false must never lock -1: stay Pending so a later horizontal turn still seeks.
            if (!adjust) MovieDragMode.Pending
            else if (guard != null && (origin.x < guard.left || origin.x > w - guard.right ||
                        origin.y < guard.top || origin.y > h - guard.bottom)) MovieDragMode.IgnoredEdge
            else if (origin.x < w / 2) MovieDragMode.LeftBrightness
            else MovieDragMode.RightVolume
        }
        else -> MovieDragMode.Pending
    }
}

internal fun movieGestureDirection(amount: Offset, origin: Offset, width: Int, height: Int,
                                   adjust: Boolean, guard: GestureGuard?, touchSlop: Float = 20f,
                                   seekable: Boolean = true): Int = when (
    classifyMovieDrag(amount, origin, width, height, touchSlop, adjust, seekable, guard)
) {
    MovieDragMode.HorizontalSeek -> 1
    MovieDragMode.LeftBrightness -> 2
    MovieDragMode.RightVolume -> 3
    MovieDragMode.Pending -> 0
    MovieDragMode.IgnoredEdge, MovieDragMode.IgnoredUnseekable -> -1
}

/** No 180s cap: short clips scale across the whole track, medium clips linear, long films proportional. */
internal fun movieSeekSpanMs(durationMs: Long): Long = when {
    durationMs <= 0L -> 0L
    durationMs <= 60_000L -> durationMs
    durationMs <= 600_000L -> durationMs
    else -> durationMs / 2L
}

internal fun movieSeekTargetMs(markMs: Long, totalDragXPx: Float, widthPx: Float, durationMs: Long): Long {
    if (durationMs <= 0L || widthPx <= 0f) return markMs.coerceIn(0L, durationMs.coerceAtLeast(0L))
    val span = movieSeekSpanMs(durationMs)
    val offset = (totalDragXPx.toDouble() / widthPx.toDouble() * span.toDouble()).toLong()
    return (markMs + offset).coerceIn(0L, durationMs)
}

internal fun movieExclusionBands(width: Int, height: Int, depthPx: Int, quotaPx: Int): List<GestureExclusionBand> {
    if (width <= 0 || height <= 0 || depthPx <= 0 || quotaPx <= 0) return emptyList()
    val band = minOf((height * 0.5f).toInt(), quotaPx)
    val top = ((height - band) / 2).coerceAtLeast(0)
    val bottom = (top + band).coerceAtMost(height)
    val d = minOf(depthPx, width / 2)
    return listOf(
        GestureExclusionBand(0, top, d, bottom),
        GestureExclusionBand(width - d, top, width, bottom)
    )
}

/** Per-gesture mutex state machine shared by the composable and JVM unit tests.
 * Preview is committed only by a real UP in HorizontalSeek, never by CANCEL. */
internal class MovieDragSession {
    var mode: MovieDragMode = MovieDragMode.Pending
        private set
    var totalDrag: Offset = Offset.Zero
        private set
    var origin: Offset = Offset.Zero
        private set
    var previewMs: Long? = null
        private set
    private var markMs: Long = 0L
    private var durationMs: Long = 0L
    private var seekable: Boolean = false
    private var finished: Boolean = false

    fun start(from: Offset, positionMs: Long, duration: Long, canSeek: Boolean) {
        mode = MovieDragMode.Pending
        totalDrag = Offset.Zero
        origin = from
        markMs = positionMs.coerceAtLeast(0L)
        durationMs = duration.coerceAtLeast(0L)
        seekable = canSeek
        previewMs = null
        finished = false
    }

    fun advance(amount: Offset, width: Int, height: Int, touchSlop: Float, adjust: Boolean,
                guard: GestureGuard?): MovieDragMode {
        if (finished || mode != MovieDragMode.Pending) return mode
        totalDrag += amount
        val next = classifyMovieDrag(totalDrag, origin, width, height, touchSlop, adjust,
            seekable && durationMs > 0L, guard)
        mode = next
        if (next == MovieDragMode.HorizontalSeek) previewMs = movieSeekTargetMs(markMs, totalDrag.x, width.toFloat(), durationMs)
        else previewMs = null
        return mode
    }

    fun updateSeekPreview(width: Int) {
        if (!finished && mode == MovieDragMode.HorizontalSeek)
            previewMs = movieSeekTargetMs(markMs, totalDrag.x, width.coerceAtLeast(1).toFloat(), durationMs)
    }

    fun end(isUp: Boolean): Long? {
        if (finished) return null
        finished = true
        val target = if (isUp && mode == MovieDragMode.HorizontalSeek) previewMs else null
        previewMs = null
        return target
    }

    val mark: Long get() = markMs
    val duration: Long get() = durationMs
}

internal object PlayerGestureLog {
    fun d(message: String) {
        if (!cn.liuguang.cinema.BuildConfig.DEBUG) return
        try {
            android.util.Log.d("PlayerGesture", "[PlayerGesture] $message")
        } catch (_: Throwable) {
            // Local JVM unit tests use unmocked android.util.Log stubs.
        }
    }
}

/** Act on the first release. A second nearby release may promote that action to
 * seek or play/pause without holding every single tap for the double-tap timeout. */
internal class MovieTaps(private val minMs: Long, private val maxMs: Long, private val slop: Float) {
    private var at: Long? = null
    private var point = Offset.Zero
    fun reset() { at = null }
    fun double(now: Long, position: Offset): Boolean {
        val previous = at
        if (previous != null && now-previous in minMs..maxMs &&
            (position-point).getDistanceSquared() <= slop*slop) {
            reset()
            return true
        }
        at = now
        point = position
        return false
    }
}

@Composable internal fun Modifier.movieGestures(state: Overlay, activity: MainActivity, item: Playback,
                                                pip: Boolean = false): Modifier {
    val engine = state.engine
    val player = state.player
    val locked = state.locked
    val adjust = state.store.flag("gestureLight",true)
    val boost = state.store.flag("gestureBoost",true) && !item.live && !locked
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val landscape = configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val system = WindowInsets.systemGestures
    // Landscape reserves >=28dp left/right back-gesture protection bands (plus inset width).
    val guard = with(density) {
        GestureGuard(
            top = maxOf(system.getTop(density), 32.dp.roundToPx()),
            bottom = maxOf(system.getBottom(density), 32.dp.roundToPx()),
            left = maxOf(system.getLeft(density, LayoutDirection.Ltr), 28.dp.roundToPx()),
            right = maxOf(system.getRight(density, LayoutDirection.Ltr), 28.dp.roundToPx())
        )
    }
    val guardKey: GestureGuard? = if (adjust || landscape) guard else guard.copy(left = 0, right = 0)

    val view = LocalView.current
    val exclusionActive = Build.VERSION.SDK_INT >= 29 && landscape && !pip && !locked && state.drawer == null
    val depthPx = with(density) { maxOf(48.dp.roundToPx(), guard.left + 8.dp.roundToPx()) }
    val quotaPx = with(density) { 200.dp.roundToPx() }
    var hostSize by remember { mutableStateOf(IntSize.Zero) }

    LaunchedEffect(exclusionActive, hostSize, depthPx, quotaPx) {
        if (Build.VERSION.SDK_INT < 29) return@LaunchedEffect
        if (!exclusionActive) {
            view.setSystemGestureExclusionRects(emptyList())
            return@LaunchedEffect
        }
        val rects = movieExclusionBands(hostSize.width, hostSize.height, depthPx, quotaPx).map {
            android.graphics.Rect(it.left, it.top, it.right, it.bottom)
        }
        view.setSystemGestureExclusionRects(rects)
    }
    DisposableEffect(exclusionActive, view) {
        onDispose {
            if (Build.VERSION.SDK_INT >= 29) view.setSystemGestureExclusionRects(emptyList())
        }
    }

    val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop.toFloat()
    return Modifier
        .onSizeChanged { hostSize = it }
        .then(this)
        .pointerInput(item, locked, player, boost) {
            val taps = MovieTaps(viewConfiguration.doubleTapMinTimeMillis, viewConfiguration.doubleTapTimeoutMillis,
                ViewConfiguration.get(activity).scaledDoubleTapSlop.toFloat())
            detectTapGestures(
                onPress = {
                    try { if (!tryAwaitRelease()) taps.reset() }
                    finally { if (boost) engine.endBoost() }
                },
                onLongPress = if (!boost) null else ({ taps.reset(); engine.beginBoost() }),
                onTap = { point ->
                    if (locked) {
                        state.touch()
                    } else if (!taps.double(SystemClock.uptimeMillis(), point)) {
                        if (state.controls) state.controls = false else state.touch()
                    } else when {
                        point.x < size.width / 3 && !item.live -> {
                            state.seek(player.currentPosition.coerceAtLeast(0L) - state.step)
                            state.gesture = "后退 ${state.step / 1000} 秒"
                        }
                        point.x > size.width * 2 / 3 && !item.live -> {
                            state.seek(player.currentPosition.coerceAtLeast(0L) + state.step)
                            state.gesture = "快进 ${state.step / 1000} 秒"
                        }
                        else -> state.toggle()
                    }
                }
            )
        }
        .pointerInput(item, locked, player, adjust, guardKey, touchSlop) {
            if (locked) return@pointerInput
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val pointerId = down.id
                val liveDuration = if (engine.rollingWindow) 0L else player.duration.takeIf { it > 0L } ?: state.duration
                val canSeek = !item.live && liveDuration > 0L && player.isCurrentMediaItemSeekable &&
                    !engine.rangeRestricted && !engine.rollingWindow
                val session = MovieDragSession()
                session.start(down.position, player.currentPosition.coerceAtLeast(0L), liveDuration, canSeek)
                var active = true
                var committedOrCancelled = false
                var reference = 1f
                var lastKeepAlive = 0L
                try {
                    while (active) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == pointerId }
                        if (change == null) {
                            session.end(isUp = false)
                            state.preview = null
                            committedOrCancelled = true
                            PlayerGestureLog.d("cancel reason=pointer_lost")
                            active = false
                            continue
                        }
                        if (change.changedToUpIgnoreConsumed()) {
                            val hadPreview = session.previewMs != null
                            val target = session.end(isUp = true)
                            state.preview = null
                            committedOrCancelled = true
                            if (target != null && session.mode == MovieDragMode.HorizontalSeek) {
                                PlayerGestureLog.d("seek_commit targetMs=$target durationMs=${session.duration}")
                                state.seek(target)
                            } else if (hadPreview || session.mode != MovieDragMode.Pending) {
                                PlayerGestureLog.d("cancel reason=no_target mode=${session.mode.name}")
                            }
                            active = false
                        } else if (!change.pressed) {
                            // ACTION_CANCEL: pressed=false without a real changedToUp transition.
                            val wasEngaged = session.mode != MovieDragMode.Pending || session.previewMs != null
                            session.end(isUp = false)
                            state.preview = null
                            committedOrCancelled = true
                            if (wasEngaged) PlayerGestureLog.d("cancel reason=action_cancel")
                            active = false
                        } else {
                            val amount = change.positionChange()
                            if (amount != Offset.Zero) {
                                val previousMode = session.mode
                                val mode = session.advance(amount, size.width, size.height, touchSlop, adjust, guard)
                                if (mode != previousMode) {
                                    when (mode) {
                                        MovieDragMode.HorizontalSeek -> {
                                            PlayerGestureLog.d("lock=horizontal_seek startMs=${session.mark} durationMs=${session.duration}")
                                            state.controls = true
                                            lastKeepAlive = SystemClock.uptimeMillis()
                                        }
                                        MovieDragMode.LeftBrightness -> {
                                            reference = activity.window.attributes.screenBrightness.takeIf { it >= 0f }
                                                ?: runCatching {
                                                    Settings.System.getInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f
                                                }.getOrDefault(.5f)
                                            PlayerGestureLog.d("lock=left_brightness")
                                        }
                                        MovieDragMode.RightVolume -> {
                                            reference = player.volume
                                            PlayerGestureLog.d("lock=right_volume")
                                        }
                                        MovieDragMode.IgnoredEdge -> PlayerGestureLog.d("lock=ignored_edge")
                                        MovieDragMode.IgnoredUnseekable -> PlayerGestureLog.d("lock=ignored_unseekable durationMs=${session.duration}")
                                        MovieDragMode.Pending -> Unit
                                    }
                                }
                                when (mode) {
                                    MovieDragMode.HorizontalSeek -> {
                                        session.updateSeekPreview(size.width)
                                        state.preview = session.previewMs
                                        change.consume()
                                    }
                                    MovieDragMode.LeftBrightness, MovieDragMode.RightVolume -> {
                                        val h = size.height.coerceAtLeast(1)
                                        val level = (reference - session.totalDrag.y / h).coerceIn(0f, 1f)
                                        if (mode == MovieDragMode.LeftBrightness) {
                                            activity.window.attributes = activity.window.attributes.apply {
                                                screenBrightness = level.coerceAtLeast(.02f)
                                            }
                                            state.gesture = "亮度  ${(level.coerceAtLeast(.02f) * 100).roundToInt()}%"
                                        } else {
                                            player.volume = level
                                            if (level > 0f) state.audioLevel = level
                                            state.muted = level == 0f
                                            state.gesture = "播放器音量  ${(level * 100).roundToInt()}%"
                                        }
                                        val now = SystemClock.uptimeMillis()
                                        state.controls = true
                                        if (lastKeepAlive == 0L || now - lastKeepAlive >= 1_500L) {
                                            state.touch()
                                            lastKeepAlive = now
                                        }
                                        change.consume()
                                    }
                                    else -> Unit // Pending stays unconsumed and un-locked; ignored states stay passive.
                                }
                            }
                        }
                    }
                } finally {
                    session.end(isUp = false)
                    state.preview = null
                    if (!committedOrCancelled) PlayerGestureLog.d("cancel reason=gesture_coroutine_cancelled")
                }
            }
        }
}

@Composable internal fun GestureFeedback(state: Overlay, modifier: Modifier = Modifier) {
    val message = state.gesture
    LaunchedEffect(message) {
        if (message.isNotBlank()) { delay(850); if (state.gesture == message) state.gesture = "" }
    }
    val tip = if (state.engine.boosting) "快进中  ${state.player.playbackParameters.speed}×" else message
    if (tip.isNotBlank()) Text(tip,modifier
        .glass(glassPill,Optic.Cinema,Color.Black.copy(.79f)).padding(horizontal = 18.dp,vertical = 9.dp),
        color = pearl,style = typography.labelMedium,maxLines = 2,overflow = TextOverflow.Ellipsis,textAlign = TextAlign.Center)
}
