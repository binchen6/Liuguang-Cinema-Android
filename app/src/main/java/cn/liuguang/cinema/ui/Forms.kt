package cn.liuguang.cinema.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import cn.liuguang.cinema.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable fun Field(label: String, value: String, modifier: Modifier = Modifier, secret: Boolean = false,
                      lines: Int = 1, limit: Int = 4096, number: Boolean = false, decimal: Boolean = false,
                      paste: Boolean = false, edit: (String) -> Unit) {
    var show by remember { mutableStateOf(false) }
    val tv = LocalLayout.current.tv
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val tvEscape = if (tv && lines == 1) Modifier.onPreviewKeyEvent { ev ->
        if (ev.type != androidx.compose.ui.input.key.KeyEventType.KeyDown) false
        else when (ev.key) {
            androidx.compose.ui.input.key.Key.DirectionDown -> focusManager.moveFocus(androidx.compose.ui.focus.FocusDirection.Down)
            androidx.compose.ui.input.key.Key.DirectionUp -> focusManager.moveFocus(androidx.compose.ui.focus.FocusDirection.Up)
            else -> false
        }
    } else Modifier
    OutlinedTextField(value, { raw ->
        val input = when {
            decimal -> raw.replace(',', '.').takeIf { it.matches(Regex("[0-9]{0,5}([.][0-9]{0,2})?")) } ?: value
            number -> raw.filter(Char::isDigit)
            else -> raw
        }
        edit(input.take(limit))
    }, modifier.fillMaxWidth().then(tvEscape).then(if (tv) Modifier.focusRing(controlRadius) else Modifier).opticalTouch(controlRadius,Optic.Control,false),
        label = { Text(label) }, singleLine = lines == 1, minLines = lines,
        visualTransformation = if (secret && !show) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = when {
            secret -> KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false)
            decimal -> KeyboardOptions(keyboardType = KeyboardType.Decimal)
            number -> KeyboardOptions(keyboardType = KeyboardType.Number)
            else -> KeyboardOptions.Default
        },
        trailingIcon = if (!secret) null else ({ Tool(if (show) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
            if (show) "隐藏" else "显示") { show = !show } }), shape = controlRadius)
}

/** The dialog can be composed before Android routes remote keys to its window.
 * Focus once on entry, never again when returning from the input method. */
@Composable internal fun TvInitialFocus(initial: FocusRequester, vararg keys: Any?) {
    val window = androidx.compose.ui.platform.LocalWindowInfo.current
    LaunchedEffect(initial,window,*keys) {
        snapshotFlow { window.isWindowFocused }.first { it }
        runCatching { initial.requestFocus() }
    }
}

/** A focusGroup container can take focus itself without showing a focusRing.
 * Track self-focus and step into the first focusable child instead. */
internal class GroupFocusEntry(val requester: FocusRequester = FocusRequester()) {
    var hasFocus = false
    var selfFocused = false
}

internal suspend fun GroupFocusEntry.enterFirstChild(focusManager: FocusManager) {
    repeat(12) {
        if (hasFocus && !selfFocused) return
        runCatching {
            if (selfFocused) focusManager.moveFocus(FocusDirection.Next)
            else requester.requestFocus()
        }
        withFrameNanos { }
    }
}

internal fun Modifier.trackGroupFocus(entry: GroupFocusEntry): Modifier = this
    .focusRequester(entry.requester)
    .onFocusChanged { entry.hasFocus = it.hasFocus; entry.selfFocused = it.isFocused }

@Composable internal fun rememberTvGroupFocusEntry(enabled: Boolean = true, vararg keys: Any?): GroupFocusEntry {
    val entry = remember { GroupFocusEntry() }
    val window = androidx.compose.ui.platform.LocalWindowInfo.current
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    LaunchedEffect(window, enabled, *keys) {
        if (!enabled) return@LaunchedEffect
        snapshotFlow { window.isWindowFocused }.first { it }
        entry.enterFirstChild(focusManager)
    }
    return entry
}

/** Max width of centered TV/tablet sheet dialogs, aligned across Form and CinemaSheet. */
internal fun sheetDialogMaxWidth(tv: Boolean, rail: Boolean): Dp = when {
    tv -> 760.dp
    rail -> 620.dp
    else -> 640.dp
}

@Composable private fun SheetClose(dismiss: () -> Unit, requester: FocusRequester? = null) {
    if (LocalLayout.current.tv && requester != null) {
        Box(Modifier.focusRequester(requester)) { Tool(Icons.Outlined.Close,"关闭",dismiss) }
    } else Tool(Icons.Outlined.Close,"关闭",dismiss)
}

// A choice commits once, then stays composed until the sheet has finished hiding.
internal val LocalSheetSubmit = staticCompositionLocalOf<((() -> Unit) -> Unit)?> { null }

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun CinemaSheet(title: String, dismiss: () -> Unit, focusClose: Boolean = false,
                                     content: @Composable ColumnScope.() -> Unit) {
    val layout = LocalLayout.current
    if(layout.rail) {
        val reduce = layout.reduce
        val scope = rememberCoroutineScope()
        val enter = remember { Animatable(if (reduce) 1f else 0f) }
        var closing by remember { mutableStateOf(false) }
        val contentEntry = rememberTvGroupFocusEntry(layout.tv && !focusClose)
        val closeFocus = remember { FocusRequester() }
        LaunchedEffect(Unit) {
            if (!reduce) enter.animateTo(1f, overlayAnimation(false, layout.tv, true))
        }
        val close: () -> Unit = {
            if (!closing) {
                closing = true
                if (reduce) {
                    dismiss()
                    closing = false
                } else scope.launch {
                    try { enter.animateTo(0f, overlayAnimation(false, layout.tv, false)) } finally { dismiss() }
                    if (isActive) {
                        closing = false
                        enter.snapTo(1f)
                    }
                }
            }
        }
        if (layout.tv && focusClose) TvInitialFocus(closeFocus)
        Dialog(onDismissRequest=close,properties=androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)) {
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding()
                .padding(horizontal=26.dp,vertical=18.dp), contentAlignment=Alignment.Center) {
                Column(Modifier.widthIn(max=sheetDialogMaxWidth(layout.tv, true)).fillMaxWidth()
                    .overlayMotion(enter.asState())
                    .clip(largeRadius).glass(largeRadius,Optic.Standard,LocalDaylight.current.unifiedHeaderSurface.copy(.96f)).padding(20.dp),
                    verticalArrangement=Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        Text(title,Modifier.weight(1f),style=typography.titleLarge,fontWeight=FontWeight.Bold)
                        SheetClose(close, closeFocus)
                    }
                    Column(Modifier.fillMaxWidth().weight(1f, fill = false).trackGroupFocus(contentEntry).focusGroup(),
                        verticalArrangement=Arrangement.spacedBy(10.dp), content = content)
                }
            }
        }
        return
    }
    val reduce = layout.reduce
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val shape = RoundedCornerShape(topStart = 28.dp,topEnd = 28.dp)
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    val enter = remember { Animatable(if (reduce) 1f else 0f) }
    val initial = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (!reduce) enter.animateTo(1f, overlayAnimation(false, layout.tv, true))
    }
    if (layout.tv) TvInitialFocus(initial)
    val submit: (() -> Unit) -> Unit = { commit ->
        if (!closing) {
            closing = true
            commit()
            if (reduce) dismiss()
            else scope.launch {
                try {
                    enter.animateTo(0f, overlayAnimation(false, layout.tv, false))
                    sheet.hide()
                } finally {
                    if (!sheet.isVisible) dismiss() else {
                        closing = false
                        enter.snapTo(1f)
                    }
                }
            }
        }
    }
    ModalBottomSheet(onDismissRequest = {
        if (!closing) {
            closing = true
            if (reduce || !sheet.isVisible) {
                dismiss()
                closing = false
            } else scope.launch {
                try { enter.animateTo(0f, overlayAnimation(false, layout.tv, false)) } finally { dismiss() }
                if (isActive) {
                    closing = false
                    enter.snapTo(1f)
                    runCatching { sheet.show() }
                }
            }
        }
    },sheetState = sheet, sheetMaxWidth = 640.dp,shape = shape,
        dragHandle = null, containerColor = Color.Transparent,contentColor = palette.onSurface,
        // Leave the clock over the scrim even when a long sheet fills the viewport.
        modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
        properties = ModalBottomSheetProperties(isAppearanceLightStatusBars = false,
            isAppearanceLightNavigationBars = LocalDaylight.current.light),
        contentWindowInsets = { WindowInsets(0) },
        scrimColor = Color(0x8206111b)) {
        Column(Modifier.fillMaxWidth().clip(shape).glass(shape,Optic.Standard,LocalDaylight.current.unifiedHeaderSurface.copy(.96f))
            .overlayMotion(enter.asState())
            .windowInsetsPadding(WindowInsets.safeDrawing.union(phoneBottom)
                .only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            .imePadding().padding(horizontal = 18.dp).padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.align(Alignment.CenterHorizontally).padding(top = 9.dp)
                .size(36.dp,4.dp).background(palette.outline.copy(.44f),glassPill))
            Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f),style = typography.titleLarge,fontWeight = FontWeight.Bold)
                if (layout.tv) Box(Modifier.focusRequester(initial)) { Tool(Icons.Outlined.Close,"关闭") { submit {} } }
                else Tool(Icons.Outlined.Close,"关闭") { submit {} }
            }
            CompositionLocalProvider(LocalSheetSubmit provides submit) { content() }
        }
    }
}

@Composable fun Form(title: String, dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    if (!LocalLayout.current.rail && !LocalCinema.current) {
        CinemaSheet(title,dismiss) {
            FeedColumn(Modifier.fillMaxWidth().weight(1f,false),inside=Modifier.padding(bottom = 8.dp),tvBack=false,
                verticalArrangement = Arrangement.spacedBy(13.dp), content = content)
        }
        return
    }
    val formLayout = LocalLayout.current
    val formReduce = formLayout.reduce
    val formScope = rememberCoroutineScope()
    val formEnter = remember { Animatable(if (formReduce) 1f else 0f) }
    var formClosing by remember { mutableStateOf(false) }
    val formClose: () -> Unit = {
        if (!formClosing) {
            formClosing = true
            if (formReduce) {
                dismiss()
                formClosing = false
            } else formScope.launch {
                try { formEnter.animateTo(0f, overlayAnimation(false, formLayout.tv, false)) } finally { dismiss() }
                if (isActive) {
                    formClosing = false
                    formEnter.snapTo(1f)
                }
            }
        }
    }
    val formEntry = rememberTvGroupFocusEntry(formLayout.tv, title)
    LaunchedEffect(Unit) {
        if (!formReduce) formEnter.animateTo(1f, overlayAnimation(false, formLayout.tv, true))
    }
    Dialog(onDismissRequest = formClose, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding()
            .padding(horizontal = 20.dp, vertical = 18.dp), contentAlignment = Alignment.Center) {
            Surface(
                modifier = Modifier.widthIn(max = sheetDialogMaxWidth(formLayout.tv, formLayout.rail)).fillMaxWidth()
                    .overlayMotion(formEnter.asState()),
                shape = largeRadius, color = androidx.compose.ui.graphics.Color.Transparent, contentColor = palette.onSurface
            ) {
                FeedColumn(Modifier.fillMaxWidth().glass(largeRadius,tint = LocalDaylight.current.unifiedHeaderSurface.copy(.96f)),
                    inside=Modifier.padding(18.dp),tvBack=false,
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f), style = typography.titleLarge)
                        SheetClose(formClose)
                    }
                    Column(Modifier.fillMaxWidth().trackGroupFocus(formEntry).focusGroup(),
                        verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
                }
            }
        }
    }
}
@Composable fun FormPage(model: CinemaModel, title: String, content: @Composable ColumnScope.() -> Unit) {
    val layout = LocalLayout.current
    val contentFocus = remember { FocusRequester() }
    if (layout.tv) TvInitialFocus(contentFocus, title)
    Column(Modifier.fillMaxSize()) {
        Head(title, { model.back() })
        FeedColumn(Modifier.align(Alignment.CenterHorizontally).widthIn(max = 860.dp).fillMaxWidth().imePadding()
            .focusRequester(contentFocus).focusGroup(),
            inside=Modifier.padding(horizontal = layout.edge, vertical = layout.gap),
            enabled=model.screen == remember(model) { model.screen },
            verticalArrangement = Arrangement.spacedBy(layout.gap)) {
            content()
            Spacer(Modifier.height(32.dp))
        }
    }
}
@Composable fun Buttons(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp), content = content)
}
