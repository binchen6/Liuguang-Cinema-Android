@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package cn.liuguang.cinema.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.automirrored.outlined.PlaylistPlay
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.liuguang.cinema.data.*
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay

private val shadow = Shadow(Color.Black.copy(.8f), Offset(0f,1.5f),4f)

internal data class FilmChromePolicy(
    val compactPhone: Boolean,
    val showSideMute: Boolean,
    val showClock: Boolean,
    val showInfo: Boolean,
    val playSmall: Boolean,
    val centerGap: Dp,
    val actionMinHeight: Dp,
    val richTablet: Boolean
)

internal fun filmChromePolicy(portrait: Boolean, small: Boolean, tablet: Boolean,
                              widthDp: Float, heightDp: Float, fontScale: Float): FilmChromePolicy {
    val compactPhone = !portrait && !tablet && heightDp < 460f
    val short = portrait || widthDp < 690f || fontScale > 1.18f
    return FilmChromePolicy(
        compactPhone = compactPhone,
        showSideMute = !portrait && !compactPhone,
        showClock = !short && !compactPhone,
        showInfo = !small && !compactPhone,
        playSmall = small || compactPhone,
        centerGap = if (compactPhone) 22.dp else if (portrait) 10.dp else 32.dp,
        actionMinHeight = if (compactPhone) 42.dp else 48.dp,
        richTablet = tablet && !portrait
    )
}

@Composable private fun FilmAction(priority: Int, label: String, image: ImageVector? = null, prominent: Boolean = false,
                                    minHeight: Dp = 48.dp, onClick: () -> Unit) {
    val sky = LocalDaylight.current
    val glass = if (prominent) Modifier.glass(glassPill,Optic.Cinema,sky.choice) else Modifier
    val text = if (prominent) sky.onChoice else pearl
    Box(Modifier.layoutId(priority).heightIn(min = minHeight).widthIn(min = 54.dp).focusRing(glassPill,Optic.Cinema).clip(glassPill)
        .clickable(role = Role.Button,onClick = onClick),contentAlignment = Alignment.Center) {
        Row(glass.padding(vertical = 8.dp,horizontal = if (prominent) 13.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            if (image != null) Icon(image,null,Modifier.size(20.dp),tint = text)
            Text(label,color = text,style = typography.labelLarge.copy(shadow = if (prominent) null else shadow),fontWeight = FontWeight.SemiBold,
                maxLines = 1,overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable private fun ClockText() {
    val formatter = remember { DateTimeFormatter.ofPattern("HH:mm") }
    val time by produceState(LocalTime.now().format(formatter)) {
        while (true) {
            val now = LocalTime.now()
            value = now.format(formatter)
            delay((60-now.second)*1000L)
        }
    }
    Text(time,color = pearl.copy(.85f),style = typography.labelMedium,
        fontFamily = LocalFonts.current.family("time"),modifier = Modifier.padding(end = 10.dp))
}

@Composable internal fun BoxScope.FilmControls(state: Overlay, item: Playback, focus: FocusRequester) {
    val layout = LocalLayout.current
    val portrait = layout.width < layout.height
    val small = layout.height < 332.dp || layout.small && layout.height < 365.dp
    val service = state.engine
    val model = state.model
    val density = LocalDensity.current
    val font = density.fontScale
    val direction = LocalLayoutDirection.current
    val safe = WindowInsets.safeDrawing.union(WindowInsets.systemGestures)
    val centerX = if (portrait || layout.width < 520.dp) 0.dp else with(density) {
        ((safe.getRight(this,direction) - safe.getLeft(this,direction)) * .5f).toDp()
    }
    val short = portrait || layout.width < 690.dp || font > 1.18f
    val multiple = item.currentLine.episodes.size > 1 || item.stations.size > 1
    val canSelect = multiple || item.film.lines.size > 1
    val activeSite = model.catalog.find(item.film.site)?.name
    val info = listOfNotNull(if (item.cast != null) model.receiver.status else activeSite,item.currentLine.name.takeIf { item.film.lines.size > 1 },
        state.pictureHeight.takeIf { it > 0 }?.let { "${it}P" },
        if (item.live || state.engine.rollingWindow) "直播" else null).filter(String::isNotBlank).distinct().joinToString("  ·  ")
    val brightness = LocalDaylight.current
    val policy = filmChromePolicy(portrait,small,layout.tablet,layout.width.value,layout.height.value,font)
    fun tune(step: Int) = state.tune(item,step)
    Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(horizontal = 4.dp),verticalAlignment = Alignment.CenterVertically) {
        LensButton(Icons.AutoMirrored.Outlined.ArrowBack,"返回") { state.close() }
        Column(Modifier.weight(1f).padding(horizontal = 9.dp),verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(item.title,style = typography.titleMedium.copy(shadow = shadow),fontWeight = FontWeight.Bold,color = Color.White,
                maxLines = 1,overflow = TextOverflow.Ellipsis)
            if (policy.showInfo && info.isNotEmpty()) Text(info,style = typography.labelSmall,color = pearl.copy(.84f),
                maxLines = 1,overflow = TextOverflow.Ellipsis)
        }
        if (policy.showClock) ClockText()
        if (small) LensButton(Icons.Outlined.LockOpen,"锁定画面") { state.locked = true; state.touch() }
        if (item.cast != null) LensButton(Icons.Outlined.CastConnected,"管理投屏",true) { state.drawer = Drawer.Cast }
        else if (!portrait || layout.width >= 360.dp) LensButton(Icons.Outlined.Cast,"投屏") { state.drawer = Drawer.Cast }
        if (layout.width > 328.dp) LensButton(Icons.Outlined.PictureInPictureAlt,"画中画") { state.activity.pip() }
        LensButton(Icons.Outlined.MoreHoriz,"更多播放选项") { state.drawer = Drawer.More }
    }
    if (!small) {
        Box(Modifier.align(Alignment.CenterStart)) {
            LensButton(Icons.Outlined.LockOpen,"锁定画面") { state.locked = true; state.touch() }
        }
        if (policy.showSideMute && !item.live && !state.engine.rollingWindow) Box(Modifier.align(Alignment.CenterEnd)) {
            LensButton(if (state.muted) Icons.AutoMirrored.Outlined.VolumeOff else Icons.AutoMirrored.Outlined.VolumeUp,
                if (state.muted) "恢复声音" else "静音",state.muted) { state.mute() }
        }
        if (!service.buffering && service.failure.isBlank()) Row(Modifier.align(Alignment.Center).absoluteOffset(x = centerX, y = (-9).dp),
            verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(policy.centerGap)) {
            if (item.live && multiple || service.canAdvance(-1))
                LensButton(Icons.Outlined.SkipPrevious,if (item.live) "上个频道" else "上一集") { tune(-1) }
            else if (!item.live && state.duration > 0) LensButton(Icons.Outlined.Replay10,"后退十秒") { state.seek(state.pos-10000) }
            else Spacer(Modifier.size(48.dp))
            PlayButton(state,focus,small = policy.playSmall)
            if (item.live && multiple || service.canAdvance(1))
                LensButton(Icons.Outlined.SkipNext,if (item.live) "下个频道" else "下一集") { tune(1) }
            else if (!item.live && state.duration > 0) LensButton(Icons.Outlined.Forward10,"快进十秒") { state.seek(state.pos+10000) }
            else Spacer(Modifier.size(48.dp))
        }
    }
    Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = if (portrait) 0.dp else 8.dp)) {
        if (!item.live && state.duration > 0L) Row(Modifier.fillMaxWidth().padding(horizontal = 9.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val label = typography.labelMedium.copy(shadow = shadow,fontFamily = LocalFonts.current.family("time"))
            Text(formatTime(state.preview ?: state.pos),color = Color.White,style = label,maxLines = 1)
            TimeRail(state,Modifier.weight(1f).padding(horizontal = 10.dp))
            Text(formatTime(state.duration),color = Color.White,style = label,maxLines = 1)
        }
        Row(Modifier.fillMaxWidth().glass(glassPill,Optic.Cinema,brightness.cinemaFill)
            .padding(horizontal = if (short) 3.dp else 8.dp,vertical = if (policy.compactPhone) 0.dp else 2.dp),verticalAlignment = Alignment.CenterVertically) {
            if (small) PlayButton(state,focus,small = true)
            // Core high-frequency actions keep their priority prefix; anything that
            // cannot fit is collected into Drawer.More behind an explicit overflow button.
            TransportActions(Modifier.weight(1f),short,onOverflow = { state.drawer = Drawer.More }) {
                if (canSelect) FilmAction(0,when {
                    item.live -> "频道"
                    !multiple -> "线路"
                    else -> "选集"
                }, if (short) null else Icons.AutoMirrored.Outlined.PlaylistPlay, prominent = true,minHeight = policy.actionMinHeight) { state.drawer = Drawer.Episodes }
                FilmAction(1,"画质",if (short) null else Icons.Outlined.HighQuality,minHeight = policy.actionMinHeight) { state.drawer = Drawer.Tracks }
                if (!item.live) FilmAction(2,if (state.speed == 1f) "倍速" else "${state.speed}×",
                    if (short) null else Icons.Outlined.Speed,minHeight = policy.actionMinHeight) { state.drawer = Drawer.Speed }
                FilmAction(3,"字幕",if (short) null else Icons.Outlined.ClosedCaption,minHeight = policy.actionMinHeight) { state.captions() }
                FilmAction(4,"弹幕",if (short) null else Icons.Outlined.Forum,minHeight = policy.actionMinHeight) { state.captions(comments = true) }
                if (!portrait) FilmAction(5,"比例",if (short) null else Icons.Outlined.AspectRatio,minHeight = policy.actionMinHeight) {
                    state.ratio = (state.ratio+1)%ratios.size
                    model.alert(ratios[state.ratio].first)
                    state.touch()
                }
                if (state.canSwitch(item)) FilmAction(6,"换源",if (short) null else Icons.Outlined.SwapHoriz,minHeight = policy.actionMinHeight) { state.drawer = Drawer.Sources }
                if (!item.live && !service.rollingWindow)
                    FilmAction(7,"片头片尾",if (short) null else Icons.Outlined.Timelapse,minHeight = policy.actionMinHeight) { state.drawer = Drawer.Timing }
                if (!short && !item.live)
                    FilmAction(8,"定时",Icons.Outlined.Bedtime,minHeight = policy.actionMinHeight) { state.drawer = Drawer.Schedule }
                if (policy.richTablet && !item.live)
                    FilmAction(9,"画面",Icons.Outlined.DisplaySettings,minHeight = policy.actionMinHeight) { state.drawer = Drawer.Video }
            }
            if (portrait && state.activity.canRotate) {
                LensButton(if (state.expanded) Icons.Outlined.ScreenRotation else Icons.Outlined.Fullscreen,
                    if (state.expanded) "转为横屏" else "全屏播放") { state.landscape() }
            }
            if (!portrait || state.expanded) {
                LensButton(Icons.Outlined.FullscreenExit,"退出全屏") { state.portrait() }
            }
        }
    }
}

internal fun transportVisibleCount(priorityWidths: List<Int>, maxWidth: Int, gapPx: Int, moreWidth: Int): Int {
    if (priorityWidths.isEmpty() || maxWidth <= 0) return 0
    val gap = gapPx.coerceAtLeast(0).toLong()
    var all = 0L
    priorityWidths.forEachIndexed { i, w -> all += w.coerceAtLeast(0) + if (i == 0) 0L else gap }
    if (all <= maxWidth) return priorityWidths.size
    var used = moreWidth.coerceIn(0, maxWidth).toLong() + if (moreWidth < maxWidth) gap else 0L
    var count = 0
    for (w in priorityWidths) {
        val needed = w.coerceAtLeast(0).toLong() + if (count == 0) 0L else gap
        if (used + needed > maxWidth) break
        used += needed
        count++
    }
    return count
}

@Composable private fun TransportActions(modifier: Modifier, compact: Boolean, onOverflow: () -> Unit, items: @Composable () -> Unit) {
    Layout(content = {
        items()
        Box(Modifier.layoutId(-1)) {
            FilmAction(-1,"更多",Icons.Outlined.MoreHoriz,onClick = onOverflow)
        }
    }, modifier = modifier) { buttons, constraints ->
        val space = (if (compact) 2.dp else 4.dp).roundToPx()
        val maxW = constraints.maxWidth.coerceAtLeast(0)
        val maxH = constraints.maxHeight.coerceAtLeast(0)
        val moreIdx = buttons.indexOfLast { (it.layoutId as? Int) == -1 }
        val regular = buttons.indices.filter { it != moreIdx }
        val cells = buttons.map { it.measure(Constraints(minWidth = 0,maxWidth = maxW,minHeight = 0,maxHeight = maxH)) }
        val ordered = regular.sortedBy { buttons[it].layoutId as? Int ?: Int.MAX_VALUE }
        val count = if (moreIdx >= 0)
            transportVisibleCount(ordered.map { cells[it].width },maxW,space,cells[moreIdx].width) else ordered.size
        val chosen = ordered.take(count) + if (moreIdx >= 0 && count < regular.size) listOf(moreIdx) else emptyList()
        val shown = chosen.map { cells[it] }
        val widthSum = shown.sumOf { it.width }
        val gapTotal = if (shown.size > 1) space * (shown.size - 1) else 0
        val extraGap = minOf(((maxW - widthSum - gapTotal).coerceAtLeast(0) / (shown.size + 1).coerceAtLeast(1)),12.dp.roundToPx())
        val step = space + extraGap
        val groupWidth = widthSum + if (shown.size > 1) step * (shown.size - 1) else 0
        val height = (shown.maxOfOrNull { it.height } ?: 0).coerceIn(constraints.minHeight,constraints.maxHeight)
        layout(maxW,height) {
            var x = ((maxW - groupWidth) / 2).coerceAtLeast(0)
            for (cell in shown) {
                cell.placeRelative(x,(height - cell.height).coerceAtLeast(0) / 2)
                x += cell.width + step
            }
        }
    }
}
