package cn.liuguang.cinema.ui

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import cn.liuguang.cinema.data.Film

@OptIn(ExperimentalSharedTransitionApi::class)
internal val LocalSharedScene = compositionLocalOf<SharedTransitionScope?> { null }
internal val LocalPageVisibility = staticCompositionLocalOf<AnimatedVisibilityScope?> { null }
internal val LocalRootVisibility = staticCompositionLocalOf<AnimatedVisibilityScope?> { null }
internal val LocalSharedRoute = staticCompositionLocalOf<SharedRoute?> { null }

internal data class SharedArtworkKey(val identity: String, val origin: String, val wide: Boolean)

@Stable internal class SharedRoute {
    var active by mutableStateOf<SharedArtworkKey?>(null)
    var open by mutableStateOf(false)
    fun select(key: SharedArtworkKey) {
        active = key
        open = true
    }
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable internal fun sharedTransitionRunning(): Boolean = LocalSharedScene.current?.isTransitionActive == true

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable internal fun Modifier.sharedArtwork(
    film: Film,
    origin: String,
    wide: Boolean,
    target: Boolean = false
): Modifier {
    val shared = LocalSharedScene.current ?: return this
    val layout = LocalLayout.current
    if (layout.tv || layout.reduce) return this
    val route = LocalSharedRoute.current
    val key = if (target) {
        route?.active?.takeIf { it.identity == film.identity }
            ?: SharedArtworkKey(film.identity, "detail", wide)
    } else SharedArtworkKey(film.identity, origin, wide)
    val visibility = (if (target) LocalPageVisibility.current
        else LocalRootVisibility.current ?: LocalPageVisibility.current) ?: return this
    val state = shared.rememberSharedContentState(key)
    return with(shared) {
        sharedElement(
            sharedContentState = state,
            animatedVisibilityScope = visibility,
            boundsTransform = { _, _ -> spring(dampingRatio = .92f, stiffness = 195f) }
        )
    }
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable internal fun SharedSceneContainer(
    enabled: Boolean,
    route: SharedRoute,
    modifier: Modifier,
    content: @Composable () -> Unit
) {
    if (enabled) SharedTransitionLayout(modifier) {
        CompositionLocalProvider(LocalSharedScene provides this, LocalSharedRoute provides route) { content() }
    } else Box(modifier) {
        CompositionLocalProvider(LocalSharedRoute provides route) { content() }
    }
}
