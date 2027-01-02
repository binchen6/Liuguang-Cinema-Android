package cn.liuguang.cinema.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import cn.liuguang.cinema.*
import kotlinx.coroutines.delay
import java.time.LocalTime
import java.time.format.DateTimeFormatter

internal val Layout.tvBarHeight get() = if (height >= 560.dp) 88.dp else 72.dp
internal val Layout.tvTopBarTopOffset: Dp get() = (safeTv * .38f).coerceIn(6.dp, 19.dp)
internal val Layout.tvTopBarInset: Dp get() = tvBarHeight + tvTopBarTopOffset

@Stable internal class TvFocus {
    val focusMemory: TvFocusMemory = TvFocusMemory.shared
    val tab = FocusRequester()
    val primary = FocusRequester()
    val categories = FocusRequester()
    val roomFirst = FocusRequester()
    val channelTools = FocusRequester()
    var roomTarget: Screen? = null
    var shelfMenu by mutableStateOf(false)
    var channelMenu by mutableStateOf(false)
    var inHeader by mutableStateOf(false)
    var restoreShelf by mutableStateOf(false)
    fun top() = runCatching { tab.requestFocus() }.getOrDefault(false)
}
internal val LocalTvFocus = staticCompositionLocalOf<TvFocus?> { null }

@Composable internal fun TvClock(modifier: Modifier = Modifier, tint: Color = pearl) {
    val pattern = remember { DateTimeFormatter.ofPattern("HH:mm") }
    val now by produceState(LocalTime.now().format(pattern)) {
        while (true) {
            val time = LocalTime.now()
            value = time.format(pattern)
            delay((60L - time.second)*1000)
        }
    }
    Text(now,modifier,color=tint,style = typography.titleLarge,fontFamily=LocalFonts.current.family("time"),maxLines=1)
}

/** TV focus is expressed by a solid focal plane. The short line identifies the current tab even off focus. */
@Composable internal fun TvNavigation(model: CinemaModel, focus: TvFocus) {
    val layout = LocalLayout.current
    val home = model.screen == Screen.Home
    val day = LocalDaylight.current
    val fg = if(home) pearl else palette.onSurface
    val accent = if(home) day.lightTrack else palette.primary
    val wide = layout.width >= 945.dp && LocalDensity.current.fontScale <= 1.48f
    val spacious = layout.width >= 1070.dp && LocalDensity.current.fontScale <= 1.40f
    val input = LocalInputModeManager.current
    val scale = LocalDensity.current.fontScale
    val site = model.selected
    val showSource = home && site != null
    val barItems = remember(home, showSource) {
        buildList {
            add("search")
            Screen.primary.forEach { add("tab:${it.name}") }
            if (showSource) add("source")
            add("qr")
            if (home) add("tune")
        }
    }
    val barRequesters = remember { mutableMapOf<String, FocusRequester>() }
    fun barReq(id: String): FocusRequester = barRequesters.getOrPut(id) { FocusRequester() }
    @Composable fun wrapBar(id: String): Modifier {
        val idx = barItems.indexOf(id)
        if (idx < 0) return Modifier
        return Modifier.tvWrapKeys(idx, barItems.size, horizontal = true) { target ->
            val targetId = barItems[target]
            runCatching { barReq(targetId).requestFocus() }
        }
    }
    LaunchedEffect(model.root, focus) {
        if (input.inputMode != InputMode.Keyboard) input.requestInputMode(InputMode.Keyboard)
        if (model.root!=Screen.Mine) focus.roomTarget=null
        if (model.root!=Screen.Channel) focus.channelMenu=false
        if (!focus.inHeader && focus.roomTarget==null && (!focus.restoreShelf || !home)) {
            withFrameNanos { }
            focus.top()
        }
    }
    Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))
        .padding(horizontal = layout.safeTv)) {
    Spacer(Modifier.height(layout.tvTopBarTopOffset))
    Row(Modifier.fillMaxWidth().heightIn(min=layout.tvBarHeight)
        .onFocusChanged { focus.inHeader = it.hasFocus }
        .tvRelease(model.screen,enabled=(home || model.screen==Screen.Channel) && !model.picker) {
            if (!home) focus.channelMenu=true
            else if(model.selected!=null) focus.shelfMenu=true else model.go(Screen.Sources)
        }.focusGroup().testTag("tv-navigation"),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(if(spacious) 14.dp else 6.dp)) {
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)) {
            CinemaMark(Modifier.size(if(wide) 38.dp else 30.dp),if(day.summer) Color(0xffff586e) else accent)
            if(wide) Text("流光影院",color=fg,style=typography.titleLarge,fontWeight=FontWeight.Bold)
        }
        if(spacious) Spacer(Modifier.width(6.dp))
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).focusGroup().padding(vertical = 4.dp),
            horizontalArrangement=Arrangement.spacedBy(if(spacious) 10.dp else 4.dp),verticalAlignment=Alignment.CenterVertically) {
            TvIcon(
                Icons.Outlined.Search,
                "搜索",
                Modifier.testTag("nav-Search")
                    .focusRequester(barReq("search"))
                    .then(wrapBar("search")),
                tint = fg,
                focusBg = fg,
                focusFg = if (home) ink else palette.surface
            ) { model.go(Screen.Search) }
            for (screen in Screen.primary) {
                val label = if (screen == Screen.Channel && layout.width < 890.dp * (scale / TV_DEFAULT_FONT_BOOST)) "频道" else screen.title
                val selected = model.root == screen
                val tabId = "tab:${screen.name}"
                var over by remember { mutableStateOf(false) }
                val fill = if(over) fg else if (selected) fg.copy(alpha = if (home) .12f else .08f) else Color.Transparent
                // Tabs switch on explicit confirm (CENTER), never on focus alone: traversing
                // with a held D-pad must not navigate roots or start network loads.
                Box(Modifier.focusRequester(barReq(tabId))
                    .then(if(selected) Modifier.focusRequester(focus.tab) else Modifier)
                    .then(wrapBar(tabId))
                    .tvConfirm(screen == Screen.Channel && selected,screen,{ focus.channelTools.requestFocus() },{ focus.channelMenu=true })
                    .onFocusChanged { over=it.isFocused }.focusProperties {
                        if (home && model.page.current.films.isNotEmpty() && layout.height >= 480.dp && scale <= 1.68f) down=focus.primary
                        if (model.root==Screen.Mine) down=focus.roomFirst
                        if (model.root==Screen.Channel) down=focus.channelTools
                    }.heightIn(min=52.dp).testTag("nav-${screen.name}").semantics {
                        this.selected = selected
                        if (label != screen.title) contentDescription = screen.title
                    }
                    .clip(glassPill).background(fill)
                    .then(if (over) Modifier.border(2.5.dp, accent, glassPill) else Modifier)
                    .clickable(role=Role.Tab) { model.go(screen) }
                    .padding(horizontal=if(spacious) 18.dp else if (wide) 13.dp else 10.dp),contentAlignment=Alignment.Center) {
                    Text(label,Modifier.then(if(label != screen.title) Modifier.clearAndSetSemantics {} else Modifier),
                        color=if(over) { if(home) ink else palette.surface } else if(selected) fg else fg.copy(.75f),
                        fontWeight = if (over || selected) FontWeight.SemiBold else FontWeight.Normal,
                        style=if(wide) typography.titleLarge else typography.titleMedium,maxLines=1)
                    if(selected && !over) Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp).width(24.dp).height(3.dp).background(accent,glassPill))
                }
            }
        }
        if (home) {
            if (site!=null) Box(Modifier.focusRequester(barReq("source")).then(wrapBar("source"))) {
                TvSourceButton(model,site,layout.width >= 755.dp && scale <= 1.60f)
            }
            TvIcon(Icons.Outlined.QrCode2,"扫码推送",Modifier.focusRequester(barReq("qr")).then(wrapBar("qr"))) { model.promptTvPush = true }
            TvIcon(Icons.Outlined.Tune,"片源管理",Modifier.focusRequester(barReq("tune")).then(wrapBar("tune"))) { model.go(Screen.Sources) }
        } else {
            TvIcon(Icons.Outlined.QrCode2,"扫码推送",Modifier.focusRequester(barReq("qr")).then(wrapBar("qr")), tint = fg, focusBg = fg, focusFg = palette.surface) { model.promptTvPush = true }
        }
        if(spacious || wide && (!home || model.selected == null) || !home && layout.width >= 720.dp) TvClock(Modifier.padding(start=8.dp),fg)
    }
    }
}

@Composable internal fun TvIcon(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    tint: Color = pearl,
    focusBg: Color = pearl,
    focusFg: Color = ink,
    action: () -> Unit
) {
    val accent = LocalDaylight.current.lightTrack
    var over by remember { mutableStateOf(false) }
    Box(modifier.size(54.dp).onFocusChanged { over = it.isFocused }
        .clip(CircleShape)
        .background(if (over) focusBg else Color.Transparent)
        .then(if (over) Modifier.border(2.5.dp, accent, CircleShape) else Modifier)
        .clickable(role = Role.Button, onClick = action),
        contentAlignment = Alignment.Center) {
        Icon(icon, title, Modifier.size(28.dp), tint = if (over) focusFg else tint)
    }
}

@Composable internal fun TvCommand(text:String, icon:ImageVector, modifier:Modifier=Modifier, primary:Boolean=false,
                                   action:()->Unit) {
    val day = LocalDaylight.current
    var over by remember { mutableStateOf(false) }
    val active = if(over) pearl else if(primary) day.choice else Color(0x88242C38)
    val foreground = if(over) ink else if(primary) day.onChoice else pearl
    Row(modifier.heightIn(min=56.dp).onFocusChanged { over=it.isFocused }
        .clip(glassPill).background(active)
        .border(if(over) 2.5.dp else 1.dp, if (over) day.lightTrack else pearl.copy(.24f), glassPill)
        .clickable(role=Role.Button,onClick=action).padding(horizontal=26.dp,vertical=12.dp),
        horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
        Icon(icon,null,Modifier.size(26.dp),tint=foreground)
        Text(text,style=typography.titleMedium,color=foreground,fontWeight=FontWeight.Bold,maxLines=1,
            overflow=TextOverflow.Ellipsis)
    }
}
