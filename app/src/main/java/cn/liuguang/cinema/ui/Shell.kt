package cn.liuguang.cinema.ui

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.ui.layout.layout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import cn.liuguang.cinema.player.*
import kotlinx.coroutines.flow.collect

// Root tabs use one entry in the stack. A tab change moves only the horizontal strip.
private data class Destination(val page: Screen?,val depth: Int,val origin: MenuOrigin?)

internal fun Modifier.pageInput(active: Boolean): Modifier = if (active) this else
    clearAndSetSemantics { hideFromAccessibility() }.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
        }
    }

internal enum class ShellMotion(val direction: Int) { None(0), Peer(0), Forward(1), Backward(-1) }

internal const val playerTransitionMs = 210
internal const val parentRecedeDepth = .978f
internal const val cardParentRecedeDepth = .958f

internal fun playerMotionDuration(reduced: Boolean): Int = if (reduced) 0 else playerTransitionMs
internal fun playerTransitionAlpha(progress: Float): Float = progress.coerceIn(0f, 1f)
internal fun playerTransitionScale(progress: Float): Float = .985f + .015f * progress.coerceIn(0f, 1f)
internal fun parentRecedeScale(progress: Float): Float = parentRecedeScale(progress, null)
internal fun parentRecedeScale(progress: Float, style: TransitionStyle?): Float {
    val depth = if (style == TransitionStyle.Card) cardParentRecedeDepth else parentRecedeDepth
    return 1f - (1f - depth) * progress.coerceIn(0f, 1f)
}
internal fun parentRecedeShade(progress: Float): Float = parentRecedeShade(progress, null)
internal fun parentRecedeShade(progress: Float, style: TransitionStyle?): Float {
    val peak = when (style) {
        TransitionStyle.Card -> .18f
        TransitionStyle.Menu, TransitionStyle.Pill -> .14f
        null -> .16f
    }
    return peak * progress.coerceIn(0f, 1f)
}
internal fun parentRecedeBlurDp(progress: Float, style: TransitionStyle?): Float {
    val p = progress.coerceIn(0f, 1f)
    val peak = when (style) {
        TransitionStyle.Card -> 9.5f
        TransitionStyle.Menu, TransitionStyle.Pill -> 5f
        null -> 0f
    }
    return peak * p
}

internal fun shellMotion(from: Screen, fromDepth: Int, to: Screen, toDepth: Int, reduced: Boolean): ShellMotion = when {
    reduced || from == to || from == Screen.Player || to == Screen.Player -> ShellMotion.None
    fromDepth == toDepth -> ShellMotion.Peer
    toDepth > fromDepth -> ShellMotion.Forward
    else -> ShellMotion.Backward
}

internal fun peerDirection(from: Screen,to: Screen): Int =
    if (Screen.primary.indexOf(to) < Screen.primary.indexOf(from)) -1 else 1

/** Suppresses only immediate consecutive duplicates; different texts always pass. */
internal class SnackbarNoticeGate(private val repeatWindowMs: Long = 1_500L) {
    private var lastText: String = ""
    private var lastAt: Long = Long.MIN_VALUE

    @Synchronized fun accept(text: String, nowMs: Long): Boolean {
        if (text.isBlank()) return false
        if (text == lastText && nowMs - lastAt in 0 until repeatWindowMs) return false
        lastText = text
        lastAt = nowMs
        return true
    }
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable fun CinemaShell(model: CinemaModel, activity: MainActivity) {
    val layout = LocalLayout.current
    val message by model.store.errors.collectAsState()
    val durationScale = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    val reduced = layout.reduce || durationScale?.scaleFactor == 0f
    val notices = remember { SnackbarHostState() }
    val holder = rememberSaveableStateHolder()
    val player = model.screen == Screen.Player
    val browsing = !player && model.playingVisible && model.playback?.audio==false
    val inline = if (browsing) {
        val revision by model.store.revision.collectAsState()
        remember(revision) { model.store.flag("player.inline",true) }
    } else false
    LaunchedEffect(browsing,inline) {
        if (browsing && !inline) {
            // Disabling the inline player must not leave an invisible video running.
            if (Screen.Player in model.stack) {
                PlaybackService.instance.value?.let { it.persist(); it.player.pause() }
            } else model.endVideo()
        }
    }
    // Keep the stage composed from entry through the last exit frame so the decoder
    // surface is never recreated mid-transition. Reduced motion cuts immediately.
    val playerPhase = remember { Animatable(if (player) 1f else 0f) }
    var stageHeld by remember { mutableStateOf(player || inline) }
    var browseHeld by remember { mutableStateOf(!player) }
    LaunchedEffect(player, reduced, inline) {
        if (reduced) {
            playerPhase.snapTo(if (player) 1f else 0f)
            stageHeld = player || inline
            browseHeld = !player
            return@LaunchedEffect
        }
        if (player) {
            stageHeld = true
            browseHeld = true
            playerPhase.animateTo(1f, if (layout.tv) tvSpatialSpring else spatialSpring, initialVelocity = playerPhase.velocity)
            browseHeld = false
        } else {
            browseHeld = true
            if (playerPhase.value > 0f) playerPhase.animateTo(0f, if (layout.tv) tvSpatialSpring else exitSpatialSpring, initialVelocity = playerPhase.velocity)
            else playerPhase.snapTo(0f)
            stageHeld = false
        }
    }
    val atRoot = model.stack.size == 1
    val headerNotice = !layout.tv && layout.wide && model.screen == Screen.Home && !activity.inPip &&
        (notices.currentSnackbarData?.visuals?.message?.length ?: 0) <= 14 && androidx.compose.ui.platform.LocalDensity.current.fontScale <= 1.24f
    var noticePage by remember { mutableStateOf<Screen?>(null) }
    LaunchedEffect(model.screen) {
        // Don't let an old page's confirmation cover buttons on the destination.
        if (noticePage != null && noticePage != model.screen) notices.currentSnackbarData?.dismiss()
    }
    val snackbarGate = remember { SnackbarNoticeGate() }
    LaunchedEffect(model.message, message) {
        val fromModel = model.message.isNotEmpty()
        val value = if (fromModel) model.message else message
        if (value.isNotEmpty()) {
            // Consume atomically before suspending so screen changes or recomposition
            // cannot re-enter with the same unconsumed state.
            if (fromModel) model.message = ""
            if (message == value) model.store.errors.value = ""
            if (snackbarGate.accept(value, android.os.SystemClock.elapsedRealtime())) {
                notices.currentSnackbarData?.dismiss()
                noticePage = if (!fromModel) null else model.screen
                notices.showSnackbar(value, duration = SnackbarDuration.Short)
            }
        }
    }
    var lastBackAt by remember { mutableLongStateOf(0L) }
    val keyShortcuts = Modifier.tvRelease(model.playback,enabled=inline && !player) {
        model.returnToPlayer()
    }.onPreviewKeyEvent {
        if (player) return@onPreviewKeyEvent false
        if (it.key == Key.Search) {
            if (layout.tv && model.screen == Screen.Search) return@onPreviewKeyEvent false
            if (it.type == KeyEventType.KeyUp) model.go(Screen.Search)
            return@onPreviewKeyEvent true
        }
        if (it.type != KeyEventType.KeyDown) false else when {
            layout.tv && model.screen == Screen.Search && it.key == Key.Escape -> false
            it.isCtrlPressed && it.key in listOf(Key.K, Key.F) -> { model.go(Screen.Search); true }
            it.key == Key.F5 && model.screen == Screen.Home -> { model.load(); true }
            it.key == Key.Escape -> {
                if (layout.tv && atRoot && model.screen == Screen.Home && !model.picker) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastBackAt < 2000L) false
                    else { lastBackAt = now; model.alert("再按一次返回键退出"); true }
                } else {
                    activity.onBackPressedDispatcher.onBackPressed()
                    true
                }
            }
            else -> false
        }
    }
    val theatre = layout.tv && layout.rail
    val tvRoot = theatre && atRoot
    val tvHome = tvRoot && model.screen == Screen.Home
    val tvFocus = remember(theatre) { if(theatre) TvFocus() else null }
    val dock = atRoot && !theatre && !player
    val menus = remember(model) { MenuNavigation { model.screen } }
    val path = model.stack.toList()
    val root = path.first()
    val sharedEnabled = !layout.tv && !reduced
    val journey = remember(model) { CoverJourney() }
    val flight = remember { Animatable(0f) }
    val flightState = remember(flight) { flight.asState() }
    SideEffect { journey.updateDepth(path.size) }
    val anchor = if (sharedEnabled) journey.top else null
    val closing = anchor != null && path.size <= anchor.fromDepth
    // Auto-rollback a ghost arm when no push actually advanced the stack depth.
    LaunchedEffect(journey, journey.armSerial) {
        if (journey.armSerial == 0L) return@LaunchedEffect
        val armed = journey.top ?: return@LaunchedEffect
        val confirmed = withTimeoutOrNull(600L) {
            while (journey.stackDepth <= armed.fromDepth && journey.opening && journey.top === armed) delay(16L)
            true
        } == true
        if (!confirmed && journey.top === armed && journey.stackDepth <= armed.fromDepth) {
            journey.rollbackArm(armed)
        }
    }
    // One clock owns the cover in both directions, so the return is the arrival played back.
    LaunchedEffect(anchor, closing) {
        if (anchor == null) return@LaunchedEffect
        if (closing) {
            if (anchor.origin() == null || anchor.detail() == null) { journey.rollbackArm(anchor); return@LaunchedEffect }
            var landed = false
            journey.flying = true
            try {
                flight.animateTo(0f, coverFlight)
                landed = true
            } finally {
                journey.flying = false
                if (landed) {
                    if (flight.value > .001f) flight.snapTo(0f)
                    journey.trim(path.size)
                }
            }
            return@LaunchedEffect
        }
        if (!journey.opening) return@LaunchedEffect
        try {
            if (!anchor.ready) {
                val found = withTimeoutOrNull(700L) { while (!anchor.ready) delay(8L) } != null
                if (!found) { journey.rollbackArm(anchor); return@LaunchedEffect }
            }
            delay(coverDetachMs)
            if (journey.stackDepth <= anchor.fromDepth) { journey.rollbackArm(anchor); return@LaunchedEffect }
            journey.opening = false
            if (flight.value !in .001f..0.999f) flight.snapTo(0f)
            journey.flying = true
            try {
                flight.animateTo(1f, coverFlight)
            } finally {
                journey.flying = false
            }
        } finally {
            if (journey.top === anchor) journey.opening = false
        }
    }
    val destination = remember(path,reduced) {
        Destination(path.last().takeUnless { path.size == 1 },path.size,menus.resolve(path,reduced))
    }
    val seek = remember { SeekableTransitionState(destination) }
    val navigation = rememberTransition(seek,label="页面")
    fun activeOriginStyle(): TransitionStyle? =
        (navigation.targetState.origin ?: navigation.currentState.origin)?.style
    val routeDestination = destination
    // Predictive gestures continue the same pane animation without re-seeking per pointer event.
    val movingAnim = remember { mutableStateOf<Animatable<Float, AnimationVector1D>?>(null) }
    var settingsGesture by remember { mutableStateOf(false) }
    var gestureVelocity = 0f
    val surface = LocalHeaderSurface.current
    SideEffect {
        if (player || (destination.page != null && navigation.currentState == destination &&
                navigation.targetState == destination)) surface?.top = model.screen
    }
    val scope = rememberCoroutineScope()
    var rollback by remember { mutableStateOf<Job?>(null) }
    LaunchedEffect(destination,reduced) {
        rollback?.cancel()
        settingsGesture = false
        gestureVelocity = 0f
        val motion = shellMotion(seek.currentState.page ?: root,seek.currentState.depth,
            destination.page ?: root,destination.depth,reduced)
        if ((motion == ShellMotion.None && seek.targetState == seek.currentState) || reduced || player ||
            seek.currentState.page == Screen.Player) seek.snapTo(destination)
        else {
            // Bookkeeping clock for pane retention only. seekTo keeps currentState (the
            // outgoing pane) instead of letting animateTo reset it mid-transition.
            seek.seekTo(seek.fraction.coerceIn(0f,1f),destination)
            seek.animateTo(destination,spatialSpring)
        }
    }
    androidx.activity.compose.BackHandler(enabled = layout.tv && atRoot && model.screen == Screen.Home && !model.picker && !player) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastBackAt < 2000L) activity.finish()
        else { lastBackAt = now; model.alert("再按一次返回键退出") }
    }
    androidx.activity.compose.BackHandler(enabled = model.screen == Screen.Detail && !player) { model.back() }
    PredictiveBackHandler(predictiveBackEnabled(model.screen, player,
        model.stack.size > 1 || model.root != Screen.Home || model.picker)) { progress ->
        activity.onInteractionStart?.invoke()
        rollback?.cancel()
        val start = model.stack.toList()
        val picking = model.picker
        val canSeek = !reduced && model.canPreviewPop() &&
            seek.currentState.page == destination.page && seek.currentState.depth == destination.depth
        val preview = if (canSeek) {
            val parent = start.dropLast(1)
            Destination(parent.last().takeUnless { parent.size == 1 },parent.size,menus.preview(parent))
        } else null
        var sought = false
        var lastProgress = 0f
        var lastEventAt = 0L
        fun unchanged() = model.stack.toList() == start && model.picker == picking
        fun restore() {
            if (!sought || !unchanged()) return
            rollback = scope.launch {
                val anim = movingAnim.value
                if (anim != null) anim.animateTo(1f,spatialSpring,initialVelocity = gestureVelocity)
                if (unchanged()) {
                    seek.snapTo(destination)
                    settingsGesture = false
                }
            }
        }
        try {
            progress.collect { event ->
                if (preview != null && unchanged()) {
                    if (!sought) {
                        // One seek binds AnimatedContent's target to preview; subsequent
                        // finger events only move the single page Animatable, never seek.
                        sought = true
                        settingsGesture = true
                        seek.seekTo(0f,preview)
                    }
                    val p = event.progress.coerceIn(0f,1f)
                    val now = android.os.SystemClock.elapsedRealtimeNanos()
                    if (lastEventAt > 0L && now > lastEventAt) {
                        val instant = (lastProgress - p) * 1_000_000_000f / (now - lastEventAt)
                        gestureVelocity = (.65f * gestureVelocity + .35f * instant).coerceIn(-8f,8f)
                    }
                    lastProgress = p
                    lastEventAt = now
                    movingAnim.value?.snapTo(1f - p)
                }
            }
            if (unchanged()) {
                settingsGesture = false
                model.back()
            } else restore()
        } catch (cancel: CancellationException) {
            restore()
            throw cancel
        }
    }
    val keepRoot = (LocalInteractiveFrames.current || anchor != null) && !layout.rail && path.size == 2 && !player
    val showRoot = atRoot || navigation.currentState.depth == 1 || navigation.targetState.depth == 1
    val dockRetained = !theatre && (keepRoot || showRoot)
    // No live page-layer capture or dock blur sampling: the dock uses its static glass material.
    val page: PageLayer? = null
    // Keep the live layer underneath the dock for the full return, including the last frame.
    val density = LocalDensity.current
    val dockHeight = remember(layout.width,layout.height,density.density,density.fontScale) { mutableStateOf(0.dp) }
    val imeVisible = !layout.tv && WindowInsets.ime.getBottom(density) > 0
    val dockSpace = tabletDockSpace(dockRetained && layout.tablet && layout.rail && !imeVisible, dockHeight.value)
    // Each destination owns its top inset while the outgoing page is still visible.
    // Moving the entire shell here made the source jump by the height of the status bar.
    // Root lists extend behind the floating dock and the gesture handle. Child pages
    // own their bottom inset so navigating never changes the exiting list's height.
    // IME is handled on the content scene layer (never outer frame + dock), so inner
    // forms receive the full IME inset and the dock never floats above the keyboard.
    val insets = if (!layout.rail) WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal) else WindowInsets.safeDrawing
    // TV overscan belongs to the content, not the entire window. The moving
    // surface and its parent keep the same full bounds through a push or pop.
    val safeFrame = Modifier.windowInsetsPadding(insets)
        .padding(horizontal = layout.safeTv, vertical = layout.safeTv * .5f)
    val frame = if (player || theatre) Modifier else safeFrame
    // Prepare the same scene that will be revealed, with the same constraints and
    // saveable state. Reparenting a movable LazyColumn on tap forced a second pass.
    val capacity = if (LocalInteractiveFrames.current && !layout.rail && !reduced && !layout.tv &&
        model.ready && !player) phoneCapacity() else 0
    val canPrepare = capacity > 0
    val settingsHost = canPrepare && capacity >= 3 && root == Screen.Mine
    var preparedSettings by remember(model) { mutableStateOf(false) }
    LaunchedEffect(settingsHost,atRoot,model.picker) {
        if (!settingsHost) {
            preparedSettings = false
        } else if (atRoot && !model.picker && !preparedSettings) {
            delay(260)
            activity.awaitUiIdle()
            if (settingsHost && model.atRoot && !model.picker) preparedSettings = true
        }
    }
    LaunchedEffect(canPrepare,model) {
        if (canPrepare) {
            delay(330)
            activity.awaitUiIdle()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                cachePlayerChoices(model.store)
            }
        }
    }
    val bleedColor = palette.background
    val scene = @Composable { screen: Screen, isRoot: Boolean ->
        holder.SaveableStateProvider(screen.name) {
            val hasDock = !theatre && isRoot
            val status = if (layout.rail || screen.underStatusBar(layout)) Modifier
                else Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
            val bottom = if (!layout.rail && !isRoot) Modifier.windowInsetsPadding(phoneBottom) else Modifier
            val tvContent = if (theatre && screen != Screen.Home && screen != Screen.Detail) Modifier.padding(horizontal = layout.safeTv) else Modifier
            val bleed = if (!isRoot && !(theatre && screen == Screen.Detail)) Modifier.drawBehind {
                drawRect(bleedColor)
            } else Modifier
            Box(Modifier.fillMaxSize()
                .padding(bottom = if (hasDock) dockSpace else 0.dp)
                .then(if (imeVisible) Modifier.imePadding() else Modifier)
                .then(bleed).then(tvContent).then(status).then(bottom)) {
                when (screen) {
                    Screen.Home -> CompositionLocalProvider(LocalCatalogNotice provides if (headerNotice) notices else null) { Home(model) }
                    Screen.Sources -> Sources(model)
                    Screen.Search -> if (layout.tv) TvSearch(model) else Search(model)
                    Screen.Folder -> FolderPage(model)
                    Screen.Detail -> Detail(model)
                    Screen.Live -> Live(model)
                    Screen.Library, Screen.History, Screen.Favorites, Screen.Local, Screen.Music -> Library(model,screen)
                    Screen.Mine -> Mine(model)
                    Screen.Settings -> Preferences(model)
                    Screen.PlayerSettings -> PlayerSettings(model)
                    Screen.Link -> LinkGuide(model)
                    Screen.Downloads -> Downloads(model)
                    Screen.Cloud, Screen.Server -> Cloud(model, screen)
                    Screen.Bili -> Bili(model)
                    Screen.Widgets -> Widgets(model)
                    Screen.Channel -> Channels(model)
                    Screen.Cast -> Cast(model)
                    Screen.Ai, Screen.Caption -> CaptionSettings(model, screen)
                    Screen.Data -> LocalData(model)
                    Screen.SystemAdapt -> SystemAdapt(model)
                    Screen.About -> About(model)
                    Screen.Player -> Unit
                }
            }
        }
    }
    Box(Modifier.fillMaxSize().then(keyShortcuts).then(frame)) {
        if (!model.ready) CircularProgressIndicator(Modifier.align(Alignment.Center))
        else if (!player || browseHeld) Row(Modifier.fillMaxSize().graphicsLayer {
            val phase = playerTransitionAlpha(playerPhase.value)
            alpha = 1f - phase
            val s = if (layout.tv) 1f else 1f - .012f * phase
            scaleX = s
            scaleY = s
        }) {
            Column(Modifier.weight(1f).then(if(tvRoot && !tvHome) Modifier
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
                .padding(top = layout.tvTopBarInset) else Modifier)) {
                Box(Modifier.weight(1f)) {
                    CoverSceneContainer(sharedEnabled,journey,Modifier.fillMaxSize().onPlaced { menus.container = it }) {
                        // The tab strip stays under the child scene. Retain only the immediate
                        // menu on capable devices. Covered pages never receive input.
                        if (showRoot || keepRoot) {
                            Column(Modifier.fillMaxSize()) {
                                val rootSharedVisible = atRoot || navigation.targetState.depth == 1
                                val navAlpha = animateFloatAsState(if (rootSharedVisible) 1f else 0f,
                                    tween(if (rootSharedVisible) 360 else 420,
                                        easing = if (rootSharedVisible) pageEase else returnEase),label = "首页层")
                                CompositionLocalProvider(LocalTvFocus provides tvFocus,
                                    LocalTvFocusMemory provides (tvFocus?.focusMemory ?: TvFocusMemory.shared),LocalDockHeight provides dockHeight,
                                    LocalMenuNavigation provides if (reduced || layout.tv) null else menus) {
                                // One fading pane per direction: the child page owns the fade, so the
                                // retained root stays opaque instead of adding a second full-screen layer.
                                Box(Modifier.fillMaxSize().graphicsLayer {
                                    alpha = if (anchor != null) 1f else navAlpha.value
                                }.drawWithContent {
                                    if (showRoot) drawContent()
                                }) {
                                    Box(Modifier.fillMaxSize().pageInput(atRoot)) {
                                        val strip = remember { PageStrip(root) }
                                        if (atRoot && navigation.currentState.depth == 1 && navigation.targetState.depth == 1) {
                                            LaunchedEffect(strip,surface) {
                                                snapshotFlow { strip.slide.foremost() }.collect { surface?.top = it }
                                            }
                                        }
                                        JoinedPages(root,Screen.primary,Modifier.fillMaxSize(),
                                            enabled=atRoot,strip=strip,
                                            retained=rememberPhoneTabs(model,strip,atRoot && !model.picker),
                                            reduced=reduced,onSwipe={ next ->
                                                if (model.stack.size == 1 && !model.picker) model.go(next)
                                            }) { tab -> scene(tab,true) }
                                        if (!theatre && !imeVisible) Box(Modifier.align(Alignment.BottomCenter).onSizeChanged {
                                            dockHeight.value = with(density) { it.height.toDp() }
                                        }) { PhoneDock(model,page,strip) }
                                    }
                                }
                                }
                            }
                        }
                        val openingSettings = navigation.targetState.let { it.page == Screen.Settings && it.depth == 2 }
                        val closingSettings = navigation.currentState.let { it.page == Screen.Settings && it.depth == 2 }
                        val showSettings = openingSettings || closingSettings
                        LaunchedEffect(settingsHost,showSettings) {
                            if (settingsHost && showSettings) preparedSettings = true
                        }
                        val retainSettings = preparedSettings && path.size <= 2 &&
                            navigation.targetState.depth <= 2 && navigation.currentState.depth <= 2
                        if (settingsHost && (showSettings || retainSettings || destination.page == Screen.Settings)) {
                            val origin = when {
                                openingSettings -> navigation.targetState.origin
                                closingSettings -> navigation.currentState.origin
                                else -> destination.origin
                            }?.takeIf { it.parent == root }
                            val openAnim = remember { Animatable(if (openingSettings) 1f else 0f) }
                            LaunchedEffect(openingSettings,showSettings,reduced,settingsGesture) {
                                if (settingsGesture) return@LaunchedEffect
                                val target = if (openingSettings) 1f else 0f
                                if (!showSettings || reduced) openAnim.snapTo(target)
                                else openAnim.animateTo(target,spatialSpring,initialVelocity = gestureVelocity)
                            }
                            DisposableEffect(showSettings,openAnim) {
                                if (showSettings) movingAnim.value = openAnim
                                onDispose { if (movingAnim.value === openAnim) movingAnim.value = null }
                            }
                            val pageMotion = Modifier.pageTravelLayer(
                                openAnim.asState(),false,1,origin,Screen.Settings,root,showSettings
                            )
                            CompositionLocalProvider(LocalTvFocus provides tvFocus,
                                LocalMenuNavigation provides if (reduced || layout.tv) null else menus) {
                                Box(Modifier.fillMaxSize().layout { child,limits ->
                                    val measured = child.measure(limits)
                                    layout(measured.width,measured.height) { if (showSettings) measured.place(0,0) }
                                }.then(pageMotion).pageInput(openingSettings && model.screen == Screen.Settings)) {
                                    scene(Screen.Settings,false)
                                }
                            }
                        }
                        navigation.AnimatedContent(
                            modifier = Modifier.fillMaxSize(),
                            contentKey = { it.page },
                            transitionSpec = {
                                // The pane's own spring layer is the sole owner of its alpha and
                                // spatial travel. Outer retention holds outgoing panes until the
                                // shared main clock settles without multiplying a second fade.
                                (EnterTransition.None togetherWith ExitTransition.KeepUntilTransitionsFinished).apply {
                                    targetContentZIndex = targetState.depth.toFloat()
                                }.using(null)
                            }
                        ) { destination ->
                            val screen = destination.page ?: return@AnimatedContent
                            if (settingsHost && screen == Screen.Settings && destination.depth == 2)
                                return@AnimatedContent
                            // Keep the page beneath a freshly opened player visible while the
                            // stage fades in. The player route itself has no scene content.
                            val shown = if (screen == Screen.Player && player && browseHeld)
                                model.stack.lastOrNull { it != Screen.Player } ?: screen
                            else screen
                            val active = destination == navigation.targetState
                            val previous = navigation.currentState
                            val target = navigation.targetState
                            val from = previous.page ?: root
                            val to = target.page ?: root
                            val motion = shellMotion(from,previous.depth,to,target.depth,reduced)
                            val artworkRoute = sharedEnabled && shown == Screen.Detail && anchor != null &&
                                (journey.opening || journey.flying)
                            val moving = motion.moves(active) && !artworkRoute
                            val parent = if (motion == ShellMotion.Backward) to else from
                            val origin = destination.origin?.takeIf {
                                !artworkRoute && it.parent == parent && motion != ShellMotion.Peer
                            }
                            // Per-pane Animatable openness continues from current value and
                            // velocity on retarget, and stays readable only in draw blocks.
                            val routeOpen = if (routeDestination.page == destination.page) 1f else 0f
                            val openAnim = remember { Animatable(if (moving) 1f - routeOpen else 1f) }
                            LaunchedEffect(routeOpen, moving, reduced) {
                                if (!moving || reduced) openAnim.snapTo(1f)
                                else openAnim.animateTo(routeOpen,spatialSpring,initialVelocity = gestureVelocity)
                            }
                            DisposableEffect(moving,openAnim) {
                                if (moving) movingAnim.value = openAnim
                                onDispose { if (movingAnim.value === openAnim) movingAnim.value = null }
                            }
                            // Parent page recedes with the same spatial spring on push and
                            // rebounds symmetrically on pop.
                            val recedingParent = !reduced && !layout.tv && motion == ShellMotion.Forward && !active
                            val returningParent = !reduced && !layout.tv && motion == ShellMotion.Backward && active
                            val recedeAnim = remember { Animatable(if (returningParent) 1f else 0f) }
                            LaunchedEffect(recedingParent, returningParent) {
                                when {
                                    recedingParent -> recedeAnim.animateTo(1f, spatialSpring, initialVelocity = gestureVelocity)
                                    returningParent -> recedeAnim.animateTo(0f, spatialSpring, initialVelocity = gestureVelocity)
                                    else -> if (recedeAnim.value != 0f) recedeAnim.snapTo(0f)
                                }
                            }
                            val recedeStyle = destination.origin?.style ?: origin?.style ?: target.origin?.style
                            val detailReveal = remember { Animatable(if (artworkRoute) 0f else 1f) }
                            LaunchedEffect(artworkRoute, closing) {
                                if (artworkRoute && !closing) detailReveal.animateTo(1f, effectSpring)
                                else detailReveal.snapTo(1f)
                            }
                            val travelProgress = if (moving) openAnim.asState() else null
                            val reveal = Modifier.pageTravel(this,motion,peerDirection(from,to),origin,shown,parent,moving,travelProgress)
                            CompositionLocalProvider(LocalTvFocus provides tvFocus,
                                LocalMenuNavigation provides if (reduced || layout.tv) null else menus) {
                                Box(Modifier.fillMaxSize().graphicsLayer {
                                        val rs = if (layout.tv) 1f else parentRecedeScale(recedeAnim.value, recedeStyle)
                                        scaleX = rs
                                        scaleY = rs
                                        alpha = if (artworkRoute && shown == Screen.Detail) when {
                                            closing -> effectAlpha(flightState.value)
                                            else -> effectAlpha(detailReveal.value)
                                        } else 1f
                                }.then(reveal).pageInput(active && shown == model.screen)) {
                                    scene(shown,shown == root)
                                }
                            }
                        }
                        CoverFlightOverlay(journey,flightState,Modifier.fillMaxSize())
                    }
                }

            }
        }
        if (model.ready && tvRoot && tvFocus != null) {
            Box(Modifier.align(Alignment.TopCenter).fillMaxWidth()) { TvNavigation(model,tvFocus) }
        }
        if (model.ready && (player || inline || stageHeld)) {
            val offset=if (dock) dockHeight.value.takeIf { it>0.dp } ?: 85.dp else 0.dp
            val miniScale by animateFloatAsState(
                if (inline && !player) 1f else if (player) 1f else .92f,
                if (reduced) tween(0) else spring(dampingRatio = .82f, stiffness = Spring.StiffnessMediumLow),
                label = "小窗缩放"
            )
            Box(Modifier.fillMaxSize().graphicsLayer {
                val phase = playerTransitionAlpha(playerPhase.value)
                val mini = inline && !player
                alpha = if (mini) 1f else phase
                val s = if (layout.tv) 1f else if (mini) miniScale else playerTransitionScale(phase)
                scaleX = s
                scaleY = s
            }) {
                VideoStage(model,activity,inline && !activity.inPip,offset)
            }
        }
        if (model.ready && !activity.inPip && model.picker) SourcePicker(model)
        if (model.ready && !activity.inPip && model.promptTvPush) TvPushDialog(model)
        if (model.ready && !activity.inPip && !player) model.wallpaper?.let { film ->
            key(film.identity) { WallpaperPreview(model,film) }
        }
        if (model.ready && !activity.inPip && !player) model.directoryRequest?.let { DirectoryReview(model,it) }
        if (model.ready && !activity.inPip) model.biliVerification?.let { BiliVerificationSheet(model, it) }
        if (model.ready && !activity.inPip) model.spiderAction?.let { SpiderActionSheet(model, it) }
        if (model.ready && !activity.inPip) model.biliPrompt?.let { prompt ->
            key(prompt) { BiliAuthorization(model,prompt,activity) }
        }
        if (model.ready && !activity.inPip) model.outgoingShare?.let { draft ->
            key(draft) { OutgoingShareSheet(model,draft,activity) }
        }
        val shared = model.viewingShare
        if (model.ready && !activity.inPip && shared != null) key(shared) { ShareSheet(model,shared) }
        else if (model.ready && !activity.inPip && model.pendingShare.isNotEmpty() && CloudShare.parse(model.pendingShare) != null) {
            LaunchedEffect(model.pendingShare) {
                model.shareInput = model.pendingShare
                model.pendingShare = ""
                model.promptStream = false
            }
        } else if (model.ready && !activity.inPip && (model.promptStream || MagnetStream.isTorrentOrMagnet(model.pendingShare))) OpenStream(model, model.pendingShare)
        else if (model.ready && !activity.inPip && model.pendingShare.isNotBlank()) {
            val raw = model.pendingShare
            val isMedia = raw.mediaUrl()
            val title = if (isMedia) "打开分享的媒体" else "导入分享的仓库"
            val origin = "来源 · " + raw.label()
            val action = if (isMedia) "播放" else "导入"
            val dismiss = { model.pendingShare = "" }
            if (raw.web() || raw.mediaUrl()) {
                fun open() {
                if (raw != model.pendingShare) return
                model.pendingShare = ""
                if (isMedia) model.play(Playback(singleFilm(raw.label(), raw, if ('?' in raw) "ephemeral:direct" else "direct")))
                else if (raw.web()) { model.go(Screen.Sources); model.importSource(raw) }
                else model.alert("只接受媒体或仓库的 http 和 https 地址")
            }
            if (android.os.Build.VERSION.SDK_INT >= 37 && LocalNetwork.address(raw)) key(raw) {
                Form(title,dismiss) {
                    Text(origin,style=typography.bodyMedium)
                    val network = localAccess("此链接位于本地网络。允许访问后仍需确认打开。")
                    Buttons {
                        Action("取消",onClick = dismiss)
                        Action(action,primary=true,enabled=network,onClick=::open)
                    }
                }
            } else Confirm(title,origin,action,dismiss,::open)
            } else {
                LaunchedEffect(raw) {
                    if (raw != model.pendingShare) return@LaunchedEffect
                    model.pendingShare = ""
                    model.searchFor(raw.take(128), "")
                }
            }
        }
        if (model.ready && !activity.inPip) SiteAccountDialogs(model)
        val storageSite by model.catalog.allFilesRequests.collectAsState()
        val dismissedStorage = remember { mutableStateMapOf<String, Boolean>() }
        if (model.ready && !activity.inPip && !model.store.flag("private") &&
            storageSite != null && dismissedStorage[storageSite!!.hash] != true &&
            !cn.liuguang.cinema.platform.SystemIntegration.hasAllFilesAccess(activity)) {
            val targetSite = storageSite!!
            key(targetSite.hash) {
                AllFilesPermissionPrompt(
                    siteName = targetSite.name,
                    onDismiss = {
                        dismissedStorage[targetSite.hash] = true
                        model.catalog.allFilesRequests.value = null
                    },
                    onGranted = {
                        model.catalog.allFilesRequests.value = null
                        model.alert("已授予访问所有文件权限，正在刷新站点")
                        model.refreshSiteAfterPermission(targetSite)
                    }
                )
            }
        }
        if (model.ready && !activity.inPip && !player) model.updateDialogOffer?.let { offer ->
            key(offer.tag) { UpdateOfferDialog(model, offer) }
        }
        if (!activity.inPip && !headerNotice) {
            if(tvHome) SnackbarHost(notices,Modifier.align(Alignment.CenterEnd).padding(end=layout.safeTv)
                .widthIn(max=layout.width*.42f))
            else SnackbarHost(notices,Modifier.align(Alignment.BottomCenter)
                .then(if (dock && dockHeight.value > 0.dp) Modifier.padding(bottom=dockHeight.value)
                    else Modifier.windowInsetsPadding(phoneBottom).padding(bottom=if (dock) 85.dp else 12.dp)))
        }
    }
}
