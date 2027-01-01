package cn.liuguang.cinema.ui

import android.app.ActivityManager
import android.os.SystemClock
import androidx.activity.compose.LocalActivity
import androidx.lifecycle.Lifecycle
import cn.liuguang.cinema.MainActivity
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import cn.liuguang.cinema.CinemaModel
import cn.liuguang.cinema.Screen
import kotlinx.coroutines.delay

/** A new gesture, a system dialog or pausing the Activity must take precedence
 * over preparing an offscreen layout. No per-frame recomposition while waiting. */
internal suspend fun MainActivity.awaitUiIdle(quietMs: Long = 260) {
    while (true) {
        val remaining = quietMs - (SystemClock.uptimeMillis() - lastTouchTime)
        val resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        if (!touching && remaining <= 0 && hasWindowFocus() && resumed) {
            withFrameNanos { }
            if (!touching && SystemClock.uptimeMillis() - lastTouchTime >= quietMs && hasWindowFocus()) return
        } else delay(if (!resumed || !hasWindowFocus()) 1500L else if (remaining > 0) remaining else 250L)
    }
}

@Composable internal fun phoneCapacity(): Int {
    val context = LocalContext.current
    return remember(context) {
        val manager = context.getSystemService(ActivityManager::class.java)
        val info = ActivityManager.MemoryInfo().apply { manager.getMemoryInfo(this) }
        when {
            info.lowMemory || manager.isLowRamDevice -> 0
            info.totalMem >= 5L*1024*1024*1024 && manager.memoryClass >= 256 -> 5
            else -> 2
        }
    }
}

/** Measured phone layouts are retained within the device budget. Inactive
 * pages stay unplaced. No bitmap snapshots or remote preloading. */
@Composable internal fun rememberPhoneTabs(
    model: CinemaModel,strip: PageStrip<Screen>,active: Boolean
): Set<Screen> {
    val activity = LocalActivity.current as? MainActivity ?: return emptySet()
    val layout = LocalLayout.current
    if (!LocalInteractiveFrames.current || layout.rail || layout.tv || layout.reduce) return emptySet()
    val capacity = phoneCapacity()
    if (capacity == 0) return emptySet()
    var cached by remember(strip) { mutableStateOf(emptyList<Screen>()) }
    val root = model.root
    LaunchedEffect(root, active) {
        if (!active) return@LaunchedEffect
        // Retain only the current and previous visited tabs. Speculatively precomposing
        // Live, Library and Channel kept heavy lists and flows alive in the background.
        cached = (listOf(root) + cached).distinct().take(2)
    }
    return cached.toSet()
}
