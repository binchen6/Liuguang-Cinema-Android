package cn.liuguang.cinema.ui

import android.view.KeyEvent as NativeKey
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.data.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Deterministic directional wrap-around helper for TV menus, bars, and lists. */
internal fun wrapFocusIndex(current: Int, delta: Int, count: Int): Int {
    if (count <= 1) return 0
    return Math.floorMod(current + delta, count)
}

/** Pure focus-settle predicate; burst repeats and an already-fired settle block re-entry. */
internal fun shouldAutoSelectFocus(
    enabled: Boolean, tv: Boolean, focused: Boolean, selected: Boolean, fired: Boolean
): Boolean = tv && enabled && focused && !selected && !fired

/** Auto-selects a TV menu tab/category only after focus and directional key repeats settle.
 * Holding or bursting direction keys resets the timer, and each settle fires at most once. */
@Composable internal fun Modifier.tvFocusSelect(
    enabled: Boolean,
    selected: Boolean,
    delayMs: Long = 120L,
    onSelect: () -> Unit
): Modifier {
    val tv = LocalLayout.current.tv
    if (!tv || !enabled) return this
    var focused by remember { mutableStateOf(false) }
    var burstTick by remember { mutableIntStateOf(0) }
    var fired by remember { mutableStateOf(false) }
    val currentSelect by rememberUpdatedState(onSelect)
    LaunchedEffect(focused, enabled, selected, delayMs, burstTick) {
        if (!shouldAutoSelectFocus(enabled, tv, focused, selected, fired)) {
            if (!focused || selected) fired = false
            return@LaunchedEffect
        }
        delay(delayMs)
        if (shouldAutoSelectFocus(enabled, tv, focused, selected, fired)) {
            fired = true
            currentSelect()
        }
    }
    return onFocusChanged { focused = it.isFocused }
        .onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount > 0 &&
                (event.key == Key.DirectionUp || event.key == Key.DirectionDown ||
                    event.key == Key.DirectionLeft || event.key == Key.DirectionRight)) burstTick++
            false
        }
}

internal fun wrapKeyTarget(
    key: Key,
    index: Int,
    count: Int,
    horizontal: Boolean,
    wrapStart: Boolean,
    wrapEnd: Boolean
): Int? {
    if (count <= 1 || index !in 0 until count) return null
    return when {
        horizontal && key == Key.DirectionRight && index == count - 1 && wrapEnd -> 0
        horizontal && key == Key.DirectionLeft && index == 0 && wrapStart -> count - 1
        !horizontal && key == Key.DirectionDown && index == count - 1 && wrapEnd -> 0
        !horizontal && key == Key.DirectionUp && index == 0 && wrapStart -> count - 1
        else -> null
    }
}

/** Wraps focus from the end of a TV row/column back to the start (and vice versa).
 * Only the initial key press wraps; held-key repeat events never re-trigger it. */
@Composable internal fun Modifier.tvWrapKeys(
    index: Int,
    count: Int,
    horizontal: Boolean,
    wrapStart: Boolean = true,
    wrapEnd: Boolean = true,
    onWrap: (Int) -> Unit
): Modifier {
    if (!LocalLayout.current.tv || count <= 1) return this
    val currentWrap by rememberUpdatedState(onWrap)
    return onPreviewKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown || event.nativeKeyEvent.repeatCount != 0)
            return@onPreviewKeyEvent false
        val target = wrapKeyTarget(event.key, index, count, horizontal, wrapStart, wrapEnd)
            ?: return@onPreviewKeyEvent false
        currentWrap(target)
        true
    }
}

/** Scrolls a LazyRow/LazyColumn item into view if needed and moves TV focus to it. */
internal fun CoroutineScope.tvFocusLazyIndex(
    state: LazyListState,
    target: Int,
    requesters: Map<Int, FocusRequester>,
    onSelect: ((Int) -> Unit)? = null
) {
    launch {
        if (state.layoutInfo.visibleItemsInfo.none { it.index == target }) {
            state.scrollToItem(target)
            withFrameNanos { }
        }
        val req = requesters[target]
        if (req != null) runCatching { req.requestFocus() }
        onSelect?.invoke(target)
    }
}

internal fun Key.isConfirm() = this == Key.DirectionCenter || this == Key.Enter || this == Key.NumPadEnter

internal fun NativeKey.remotePress() = RemotePress(keyCode,deviceId,downTime.takeIf { it > 0 } ?: eventTime)
internal fun RemotePress?.matches(event: NativeKey) =
    this?.matches(event.keyCode,event.deviceId,event.downTime,event.eventTime) == true

private class Press {
    var key: RemotePress? = null
    var pending: Job? = null
    fun cancel() { pending?.cancel(); pending = null; key = null }
}

/** Keep both halves of a shortcut on the same screen or card. A search
 * container can opt into bubbling so a result gets first refusal on Menu. */
@Composable internal fun Modifier.tvRelease(
    owner: Any?, enabled: Boolean = true, afterChildren: Boolean = false,
    beforeIme: Boolean = false,
    accepts: (Int) -> Boolean = { it == NativeKey.KEYCODE_MENU }, action: () -> Unit
): Modifier {
    if (!enabled) return this
    val window = LocalWindowInfo.current
    val press = remember(owner,window.isWindowFocused) { Press() }
    val handler: (KeyEvent) -> Boolean = handle@{ key ->
        val event = key.nativeKeyEvent
        val start = event.action == NativeKey.ACTION_DOWN && event.repeatCount == 0
        if (start || !window.isWindowFocused) press.cancel()
        if (!accepts(event.keyCode)) return@handle false
        if (window.isWindowFocused && start && !event.isCanceled) press.key = event.remotePress()
        if (event.action == NativeKey.ACTION_UP && press.key.matches(event)) {
            press.cancel()
            if (!event.isCanceled && window.isWindowFocused) action()
        }
        true
    }
    val target = onFocusChanged { if (!it.hasFocus) press.cancel() }
    return when {
        beforeIme -> target.onPreInterceptKeyBeforeSoftKeyboard(handler)
        afterChildren -> target.onKeyEvent(handler)
        else -> target.onPreviewKeyEvent(handler)
    }
}

/** Some remotes send a stream of repeat events, others just DOWN and UP.
 * Do not let a held OK click the option that appears underneath, or fire after focus moved. */
@Composable internal fun Modifier.tvConfirm(enabled: Boolean, owner: Any, click: () -> Unit, hold: () -> Unit): Modifier {
    if (!enabled) return this
    val window = LocalWindowInfo.current
    val focused = window.isWindowFocused
    val scope = rememberCoroutineScope()
    val press = remember(owner,focused) { Press() }
    val timeout = LocalViewConfiguration.current.longPressTimeoutMillis
    val primary by rememberUpdatedState(click)
    val alternate by rememberUpdatedState(hold)
    DisposableEffect(press) { onDispose { press.cancel() } }
    return onFocusChanged { if (!it.hasFocus) press.cancel() }.onPreviewKeyEvent { e ->
        if (!e.key.isConfirm()) return@onPreviewKeyEvent false
        if (!window.isWindowFocused) {
            press.cancel()
            return@onPreviewKeyEvent true
        }
        val event = e.nativeKeyEvent
        when (event.action) {
            NativeKey.ACTION_DOWN -> if (event.repeatCount == 0) {
                press.cancel()
                press.key = event.remotePress()
                press.pending = scope.launch {
                    delay(timeout)
                    press.cancel()
                    if (window.isWindowFocused) alternate()
                }
            }
            NativeKey.ACTION_UP -> {
                val key = press.key ?: return@onPreviewKeyEvent true
                if (!key.matches(event)) return@onPreviewKeyEvent true
                val elapsed = event.eventTime - key.started
                press.cancel()
                if (!event.isCanceled) { if (elapsed >= timeout) alternate() else primary() }
            }
        }
        true
    }
}

internal val Playback.hasChoices get() = film.lines.size > 1 || currentLine.episodes.size > 1 || stations.size > 1

internal fun Overlay.quickOptions() {
    if (locked || drawer != null) return
    preview = null
    touch()
    drawer = Drawer.More
}

internal fun Overlay.tvDigits(event: KeyEvent, item: Playback): Boolean {
    val code = event.nativeKeyEvent.keyCode
    val number = when (code) {
        in NativeKey.KEYCODE_0..NativeKey.KEYCODE_9 -> code - NativeKey.KEYCODE_0
        in NativeKey.KEYCODE_NUMPAD_0..NativeKey.KEYCODE_NUMPAD_9 -> code - NativeKey.KEYCODE_NUMPAD_0
        else -> -1
    }
    val total = if (item.live) item.stations.size else item.currentLine.episodes.size
    if (number >= 0 && total > 1) {
        if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) {
            preview = null
            digits = (if (digits.length < 5) digits else "") + number
            digitsChanged++
        }
        return true
    }
    if (digits.isEmpty()) return false
    if (event.key.isConfirm()) {
        if (releasedControl(event) && engine.current === item) {
            val slot = (digits.toIntOrNull() ?: 0) - 1
            if (slot in 0 until total) {
                digits = ""
                if (!item.live) chooseEpisode(item,item.line,slot)
                else if (slot != item.stationIndex) model.play(LiveCodec.tune(item,slot))
            } else { digits = ""; model.alert("可选编号为 1 到 $total") }
        }
        return true
    }
    if (event.key == Key.Backspace || event.key == Key.DirectionLeft) {
        if (event.type == KeyEventType.KeyDown) { digits = digits.dropLast(1); digitsChanged++ }
        return true
    }
    // System volume, transport and power keys must remain available.
    if (event.type == KeyEventType.KeyDown) digits = ""
    return false
}

@Composable internal fun BoxScope.TvNumberPreview(state: Overlay, item: Playback) {
    val slot = (state.digits.toIntOrNull() ?: 0) - 1
    val name = if (item.live) item.stations.getOrNull(slot)?.name else item.currentLine.episodes.getOrNull(slot)?.name
    val total = if (item.live) item.stations.size else item.currentLine.episodes.size
    Column(Modifier.align(Alignment.TopEnd).padding(LocalLayout.current.safeTv).widthIn(max=310.dp)
        .testTag("tv-digits").clip(radius).background(ink.copy(.94f)).padding(horizontal=22.dp,vertical=14.dp),
        horizontalAlignment=Alignment.End,verticalArrangement=Arrangement.spacedBy(4.dp)) {
        Text(state.digits,style=typography.headlineLarge,fontWeight=FontWeight.Bold,color=LocalDaylight.current.lightTrack)
        Text(name ?: "可选 1–$total",style=typography.titleMedium,color=pearl,maxLines=2,overflow=TextOverflow.Ellipsis)
        Text(if(name==null) "左键删除　返回取消" else "确定播放　返回取消",style=typography.bodyMedium,color=pearl.copy(.79f))
    }
}
