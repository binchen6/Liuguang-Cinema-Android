package cn.liuguang.cinema.ui

import android.view.KeyEvent as AndroidKey
import android.view.InputDevice
import android.view.ViewConfiguration
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ClosedCaption
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.*
import cn.liuguang.cinema.data.LiveCodec
import cn.liuguang.cinema.data.Playback

/** A TV box may identify itself as a tablet. Do not change its saved layout or
 * reinterpret regular typing, pointer input or a handset's volume keys. */
internal fun KeyEvent.playbackRemote(): Boolean {
    val native = nativeKeyEvent
    if (type != KeyEventType.KeyDown || native.repeatCount != 0) return false
    return when (native.keyCode) {
        AndroidKey.KEYCODE_DPAD_CENTER,AndroidKey.KEYCODE_MENU,AndroidKey.KEYCODE_CAPTIONS,
        AndroidKey.KEYCODE_GUIDE,AndroidKey.KEYCODE_INFO,AndroidKey.KEYCODE_BOOKMARK,AndroidKey.KEYCODE_SETTINGS,
        AndroidKey.KEYCODE_MEDIA_PLAY_PAUSE,AndroidKey.KEYCODE_MEDIA_PLAY,AndroidKey.KEYCODE_MEDIA_PAUSE,
        AndroidKey.KEYCODE_MEDIA_STOP,AndroidKey.KEYCODE_MEDIA_NEXT,AndroidKey.KEYCODE_MEDIA_PREVIOUS,
        AndroidKey.KEYCODE_MEDIA_STEP_FORWARD,AndroidKey.KEYCODE_MEDIA_STEP_BACKWARD,
        AndroidKey.KEYCODE_MEDIA_AUDIO_TRACK,AndroidKey.KEYCODE_VOLUME_MUTE,AndroidKey.KEYCODE_MUTE,
        AndroidKey.KEYCODE_MEDIA_REWIND,AndroidKey.KEYCODE_MEDIA_FAST_FORWARD,
        AndroidKey.KEYCODE_F11 -> true
        AndroidKey.KEYCODE_DPAD_LEFT,AndroidKey.KEYCODE_DPAD_RIGHT,
        AndroidKey.KEYCODE_DPAD_UP,AndroidKey.KEYCODE_DPAD_DOWN ->
            native.isFromSource(InputDevice.SOURCE_DPAD)
        else -> false
    }
}

/** Dispatch only the release of a control pressed in this player and layer. */
internal fun Overlay.releasedControl(event: KeyEvent): Boolean {
    val native = event.nativeKeyEvent
    if (event.type == KeyEventType.KeyDown && native.repeatCount == 0) controlPress = native.remotePress()
    if (event.type != KeyEventType.KeyUp || !controlPress.matches(native)) return false
    controlPress = null
    return !native.isCanceled
}

private fun Overlay.timeline(event: KeyEvent, item: Playback, focused: Boolean): Boolean {
    val native = event.nativeKeyEvent
    val code = native.keyCode
    val key = event.key
    if (remotePreview && key.isConfirm()) {
        // A cancelled press or the release of an unrelated OK must not commit.
        if (event.type == KeyEventType.KeyDown && native.repeatCount == 0) seeking = null
        if (releasedControl(event) && engine.current === item) preview?.let(::seek)
        return true
    }
    val media = code == AndroidKey.KEYCODE_MEDIA_FAST_FORWARD || code == AndroidKey.KEYCODE_MEDIA_REWIND
    val fine = remotePreview && (key == Key.DirectionUp || key == Key.DirectionDown)
    val arrow = key == Key.DirectionLeft || key == Key.DirectionRight
    if (!media && !fine && !(arrow && (focused || !controls || railFocused || remotePreview))) return false
    if (item.live || engine.rollingWindow || duration <= 0 || !player.isCurrentMediaItemSeekable) return false
    val current = seeking
    if (event.type == KeyEventType.KeyUp) {
        if (current != null && current.press.matches(native)) {
            seeking = null
            previewRemote(if (native.isCanceled) current.previous else current.mark(native.eventTime,duration))
        }
        return true
    }
    if (event.type == KeyEventType.KeyDown && native.repeatCount == 0 && engine.current === item) {
        val forward = code == AndroidKey.KEYCODE_MEDIA_FAST_FORWARD || key == Key.DirectionRight || key == Key.DirectionUp
        val press = RemoteSeek(code,native.deviceId,native.eventTime,preview,player.currentPosition,
            step,forward,fine,ViewConfiguration.getLongPressTimeout().toLong(),native.downTime)
        seeking = press
        previewRemote(press.mark(native.eventTime,duration))
        touch()
    }
    return true
}

internal enum class TvUpKeyAction { None, OpenTiming, Summon, TuneChannel }

internal fun tvUpKeyAction(tv: Boolean, controls: Boolean, previewActive: Boolean,
                           drawerOpen: Boolean, locked: Boolean, liveMultiStation: Boolean,
                           canTiming: Boolean = true): TvUpKeyAction = when {
    !tv || drawerOpen || locked || previewActive || controls -> TvUpKeyAction.None
    liveMultiStation -> TvUpKeyAction.TuneChannel
    canTiming -> TvUpKeyAction.OpenTiming
    else -> TvUpKeyAction.Summon
}

internal fun Overlay.tune(item: Playback, delta: Int) {
    if (engine.current != item) return
    if (item.live && item.stations.size > 1)
        model.play(LiveCodec.tune(item, Math.floorMod(item.stationIndex+delta,item.stations.size)))
    else if (engine.canAdvance(delta)) engine.advance(delta)
    touch()
}

internal fun Overlay.handleKey(
    event: KeyEvent, item: Playback, tv: Boolean, focused: Boolean, actionFocus: FocusRequester,
    resizable: Boolean
): Boolean {
    val key = event.key
    val code = event.nativeKeyEvent.keyCode
    if (tv) {
        if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) controlPress = null
        // Handle complete pairs before a slider, drawer or scrollable can eat BACK.
        if (key == Key.Back || key == Key.Escape) {
            if (releasedControl(event)) close()
            return true
        }
        if (code == AndroidKey.KEYCODE_MENU) {
            if (releasedControl(event)) {
                if (drawer != null) dismissDrawer()
                else if (!locked) {
                    tvTool = if (controls) focusedTvTool else ""
                    quickOptions()
                }
            }
            return true
        }
        if (drawer == null && !locked) {
            if (tvDigits(event,item)) return true
            if (timeline(event,item,focused)) return true
            if (resizable && code == AndroidKey.KEYCODE_F11) {
                if (releasedControl(event)) {
                    preview = null
                    tvSize()
                }
                return true
            }
        }
    }
    val arrow = key == Key.DirectionLeft || key == Key.DirectionRight
    // A Slider also handles KeyUp. During a remote preview, only OK commits the seek.
    if (event.type != KeyEventType.KeyDown) return tv && arrow && preview != null
    val first = event.nativeKeyEvent.repeatCount == 0
    if (key == Key.Escape) { if (first) close(); return true }
    if (tv && preview == null && first) {
        when (code) {
            AndroidKey.KEYCODE_GUIDE, AndroidKey.KEYCODE_MEDIA_TOP_MENU -> {
                if (drawer == Drawer.Episodes) { dismissDrawer(); return true }
                if (drawer == null) {
                    if (item.hasChoices) { touch(); drawer = Drawer.Episodes }
                    else quickOptions()
                    return true
                }
            }
            AndroidKey.KEYCODE_MEDIA_AUDIO_TRACK -> {
                if (drawer == Drawer.Tracks) { dismissDrawer(); return true }
                if (drawer == null) { drawer = Drawer.Tracks; return true }
            }
            AndroidKey.KEYCODE_CAPTIONS -> {
                if (drawer == Drawer.Text) { dismissDrawer(); return true }
                if (drawer == null) { tvTool = Icons.Outlined.ClosedCaption.name; captions(); return true }
            }
            AndroidKey.KEYCODE_INFO -> {
                if (drawer == Drawer.Info) { dismissDrawer(); return true }
                if (drawer == null) { drawer = Drawer.Info; return true }
            }
            AndroidKey.KEYCODE_SETTINGS -> {
                if (drawer != null) { dismissDrawer(); return true }
                quickOptions(); return true
            }
        }
    }
    if (drawer != null) return false
    val confirm = key.isConfirm()
    if (locked) {
        if (confirm) { locked = false; touch(); return true }
        if (first) touch()
        val lockedHint = key == Key.Spacebar || code == AndroidKey.KEYCODE_MEDIA_PLAY_PAUSE ||
            code == AndroidKey.KEYCODE_MEDIA_PLAY || code == AndroidKey.KEYCODE_MEDIA_PAUSE
        if (first && lockedHint) gesture = "画面已锁定 · 按确定键或点击解锁按钮解锁"
        return lockedHint
    }
    if (key == Key.DirectionUp) {
        when (tvUpKeyAction(tv,controls,preview != null,drawer != null,locked,item.live && item.stations.size > 1,
                canTiming = !item.live && !item.audio && !engine.rollingWindow)) {
            TvUpKeyAction.OpenTiming -> {
                if (first) {
                    touch()
                    drawer = Drawer.Timing
                }
                return true
            }
            TvUpKeyAction.Summon -> {
                if (event.type == KeyEventType.KeyDown && first) {
                    touch()
                    runCatching { actionFocus.requestFocus() }
                }
                return true
            }
            TvUpKeyAction.TuneChannel -> {
                if (event.type == KeyEventType.KeyDown && first) tune(item,-1)
                return true
            }
            TvUpKeyAction.None -> Unit
        }
    }
    if (tv && controls) touch()
    if (tv && confirm && focused && preview == null) return false
    if (tv && preview == null && first) {
        when (code) {
            AndroidKey.KEYCODE_MEDIA_PLAY_PAUSE -> {
                toggle(); return true
            }
            AndroidKey.KEYCODE_MEDIA_PLAY -> {
                if (engine.ended) engine.seekFromUser(0)
                player.play(); touch(); return true
            }
            AndroidKey.KEYCODE_MEDIA_PAUSE -> { player.pause(); touch(); return true }
            AndroidKey.KEYCODE_MEDIA_STOP -> { close(); return true }
            AndroidKey.KEYCODE_MEDIA_NEXT -> { tune(item, 1); return true }
            AndroidKey.KEYCODE_MEDIA_PREVIOUS -> { tune(item, -1); return true }
            AndroidKey.KEYCODE_MEDIA_STEP_FORWARD -> {
                if (!item.live && !engine.rangeRestricted && !engine.rollingWindow && duration > 0 && player.isCurrentMediaItemSeekable) {
                    seek((player.currentPosition + step).coerceAtMost(duration)); touch()
                }
                return true
            }
            AndroidKey.KEYCODE_MEDIA_STEP_BACKWARD -> {
                if (!item.live && !engine.rangeRestricted && !engine.rollingWindow && duration > 0 && player.isCurrentMediaItemSeekable) {
                    seek((player.currentPosition - step).coerceAtLeast(0L)); touch()
                }
                return true
            }
            AndroidKey.KEYCODE_VOLUME_MUTE, AndroidKey.KEYCODE_MUTE -> {
                mute(); touch(); return true
            }
            AndroidKey.KEYCODE_BOOKMARK -> {
                model.store.toggleFavorite(item.film)
                val nowFav = model.store.bookmarked("favorites").any { it.identity == item.film.identity }
                model.alert(if (nowFav) "已加入收藏" else "已取消收藏")
                touch(); return true
            }
        }
    }
    val stepBy = when (event.nativeKeyEvent.keyCode) {
        AndroidKey.KEYCODE_CHANNEL_UP, AndroidKey.KEYCODE_PAGE_DOWN -> 1
        AndroidKey.KEYCODE_CHANNEL_DOWN, AndroidKey.KEYCODE_PAGE_UP -> -1
        else -> 0
    }
    if (stepBy != 0 && preview == null && (item.live && item.stations.size > 1 || engine.canAdvance(stepBy))) {
        if (first) tune(item,stepBy)
        return true
    }
    when {
        confirm && preview != null -> preview?.let(::seek)
        confirm && (focused || !controls) -> touch()
        !tv && arrow && (focused || !controls || preview != null) &&
            !item.live && duration > 0 && player.isCurrentMediaItemSeekable -> {
            val delta = if (key == Key.DirectionLeft) -step else step
            val mark = ((preview ?: player.currentPosition.coerceAtLeast(0)) + delta).coerceIn(0,duration)
            seek(mark)
        }
        key == Key.DirectionDown || key == Key.DirectionUp -> when {
            preview != null -> return true
            tv && !controls && item.live && item.stations.size > 1 ->
                tune(item,if (key == Key.DirectionDown) 1 else -1)
            tv && key == Key.DirectionDown && item.hasChoices &&
                (!controls || focused || playFocused) -> {
                if (first) { touch(); drawer = Drawer.Episodes }
            }
            !controls || focused -> { touch(); runCatching { actionFocus.requestFocus() } }
            else -> return false
        }
        key == Key.Spacebar -> if (first) toggle()
        key == Key.M -> if (first) mute()
        key == Key.D -> if (first) { showComments = !showComments; touch() }
        key == Key.I -> drawer = Drawer.Info
        key == Key.P -> drawer = Drawer.Episodes
        key == Key.A -> if (first) { ratio = (ratio + 1) % ratios.size; touch() }
        key == Key.Z || key == Key.X -> { captionOffset += (if (key == Key.Z) -500L else 500L); touch() }
        else -> return false
    }
    return true
}
