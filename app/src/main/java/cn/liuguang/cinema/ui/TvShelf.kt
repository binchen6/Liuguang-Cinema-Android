package cn.liuguang.cinema.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import cn.liuguang.cinema.*
import cn.liuguang.cinema.data.*
import android.view.KeyEvent as NativeKey
import kotlin.math.roundToInt

internal const val TV_FOCUS_SCALE_TARGET = 1.028f
internal val tvFocusScaleSpring: SpringSpec<Float> = spring(
    dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 820f)

/** A TV shelf owns one moving border. TelevisionHome owns forward paging:
 * restoring this border near the end must never request another page. */
@Composable internal fun TvShelf(model: CinemaModel, films: List<Film>, selected: Int, row: LazyListState,
                                request: FocusRequester, modifier: Modifier, choose:(Int)->Unit, open:(Film,Boolean)->Unit,
                                canWrapRight: Boolean = false, onLongPressCard: ((Film) -> Unit)? = null,
                                restoreFocusTick: Int = 0) {
    val layout = LocalLayout.current
    val day = LocalDaylight.current
    val revision by model.store.revision.collectAsState()
    var reading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val cardRequesters = remember { mutableMapOf<Int, FocusRequester>() }
    // Direct per-card requester restore: never depends on recomposition moving `request`.
    LaunchedEffect(restoreFocusTick, films.size) {
        if (restoreFocusTick <= 0 || selected !in films.indices) return@LaunchedEffect
        if (row.layoutInfo.visibleItemsInfo.none { it.index == selected }) {
            row.scrollToItem(selected)
            withFrameNanos { }
        }
        runCatching { cardRequesters[selected]?.requestFocus() }
    }
    BoxWithConstraints(modifier.onFocusChanged { reading = it.hasFocus }.focusGroup().testTag("vod-list")) {
        val edge = layout.safeTv
        val gap = if (layout.width < 960.dp) 18.dp else 22.dp
        val glow = 16.dp
        val height = (maxHeight - glow * 2).coerceAtLeast(64.dp)
        val px = LocalDensity.current
        val visible = maxWidth - edge * 2
        val ideal = (height * 1.78f).coerceIn(176.dp, layout.width * .42f)
        val count = ((visible + gap) / (ideal + gap)).roundToInt().coerceIn(2, 5)
        val width = with(px) { ((visible.roundToPx() - (count - 1) * gap.roundToPx()) / count).toDp() }
        TvCellRow(glow) {
            LazyRow(state = row, modifier = Modifier.padding(horizontal = (edge - glow).coerceAtLeast(0.dp)).fillMaxSize().testTag("tv-shelf-row"),
                contentPadding = PaddingValues(horizontal = glow, vertical = glow),
                horizontalArrangement = Arrangement.spacedBy(gap)) {
                itemsIndexed(films, key = { _, movie -> movie.identity }) { index, movie ->
                    val resume = remember(revision, movie.identity) { model.store.resume(movie) }
                    val anchor = selected == index
                    val on = reading && anchor
                    var cardFocused by remember { mutableStateOf(false) }
                    val scaleSpec: AnimationSpec<Float> = if (layout.reduce) snap() else tvFocusScaleSpring
                    val cardScale by animateFloatAsState(
                        if (cardFocused) TV_FOCUS_SCALE_TARGET else 1f, scaleSpec, label = "TV海报弹性缩放")
                    val cardReq = cardRequesters.getOrPut(index) { FocusRequester() }
                    Box(Modifier.size(width, height).zIndex(if (cardFocused || on) 2f else 0f)
                        .graphicsLayer { scaleX = cardScale; scaleY = cardScale }
                        .focusRequester(cardReq)
                        .then(if (anchor) Modifier.focusRequester(request) else Modifier)
                        .tvWrapKeys(index, films.size, horizontal = true, wrapStart = false, wrapEnd = canWrapRight) { target ->
                            choose(target)
                            scope.tvFocusLazyIndex(row, target, cardRequesters)
                        }
                        .onFocusChanged { cardFocused = it.isFocused; if (it.isFocused) choose(index) }
                        .focusRing(controlRadius,Optic.Card,stationary=true)
                        .clip(controlRadius)
                        .semantics { this.selected = anchor }
                        .tvConfirm(layout.tv, "${movie.identity}:$index",
                            click = { choose(index); open(movie, false) },
                            hold = { choose(index); onLongPressCard?.invoke(movie) })
                        .onPreviewKeyEvent {
                            when (it.nativeKeyEvent.keyCode) {
                                NativeKey.KEYCODE_MEDIA_PLAY, NativeKey.KEYCODE_MEDIA_PLAY_PAUSE -> {
                                    if (it.type == KeyEventType.KeyDown && it.nativeKeyEvent.repeatCount == 0 &&
                                        movie.target(model.selected)==CatalogTarget.Video) open(movie, true)
                                    true
                                }
                                else -> false
                            }
                        }.combinedClickable(role = Role.Button,
                            onClickLabel = movie.target(model.selected).let { if (it==CatalogTarget.Video) "打开详情" else it.label },
                            onLongClickLabel = if (onLongPressCard != null) "卡片操作" else null,
                            onLongClick = onLongPressCard?.let { action -> { choose(index); action(movie) } },
                            onClick = { choose(index); open(movie, false) })) {
                        Artwork(movie, true, Modifier.fillMaxSize(), edge = true, alignment = BiasAlignment(0f, -.39f))
                        Box(Modifier.matchParentSize().background(Brush.verticalGradient(0f to Color.Transparent,
                            .46f to ink.copy(.06f), 1f to ink.copy(if (on) .92f else .86f))))
                        if (movie.remark.isNotBlank()) {
                            Text(
                                movie.remark,
                                Modifier.align(Alignment.TopEnd).padding(8.dp)
                                    .clip(RoundedCornerShape(8.dp)).background(ink.copy(.68f))
                                    .padding(horizontal = 7.dp, vertical = 2.dp),
                                color = pearl.copy(.95f),
                                style = typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(movie.name, Modifier.align(Alignment.BottomStart).padding(horizontal = 13.dp, vertical = 11.dp),
                            color = pearl, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium,
                            style = typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (resume.progress > 0f && !resume.finished) LinearProgressIndicator({ resume.progress },
                            Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(5.dp), color = day.lightTrack)
                    }
                }
            }
        }
    }
}
