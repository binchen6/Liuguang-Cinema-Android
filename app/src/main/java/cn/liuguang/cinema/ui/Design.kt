package cn.liuguang.cinema.ui

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.core.graphics.toColorInt
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import cn.liuguang.cinema.*
import cn.liuguang.cinema.R
import cn.liuguang.cinema.data.*
import coil3.compose.AsyncImage
import kotlinx.coroutines.launch
import org.json.JSONObject

data class UiSpacing(
    val tiny: Dp = 4.dp, val mini: Dp = 8.dp, val small: Dp = 12.dp, val medium: Dp = 16.dp,
    val large: Dp = 24.dp, val xLarge: Dp = 32.dp, val huge: Dp = 48.dp
) {
    companion object {
        val Default = UiSpacing()
        fun fromTokens(tokens: JSONObject?): UiSpacing = fromGeometry(tokens?.optJSONObject("geometry"))
        fun fromGeometry(g: JSONObject?): UiSpacing {
            if (g == null) return Default
            fun v(key: String, fallback: Dp) = g.optDouble(key, fallback.value.toDouble()).toFloat().let { if (it > 0f) it.dp else fallback }
            return UiSpacing(v("SpaceTiny", 4.dp), v("SpaceMini", 8.dp), v("SpaceSmall", 12.dp), v("SpaceMedium", 16.dp),
                v("SpaceLarge", 24.dp), v("SpaceXLarge", 32.dp), v("SpaceHuge", 48.dp))
        }
    }
}

data class UiRadius(
    val tag: Dp = 7.dp, val control: Dp = 12.dp, val card: Dp = 14.dp,
    val chip: Dp = 18.dp, val panel: Dp = 20.dp
) {
    companion object {
        val Default = UiRadius()
        fun fromTokens(tokens: JSONObject?): UiRadius = fromGeometry(tokens?.optJSONObject("geometry"))
        fun fromGeometry(g: JSONObject?): UiRadius {
            if (g == null) return Default
            fun v(key: String, fallback: Dp) = g.optDouble(key, fallback.value.toDouble()).toFloat().let { if (it >= 0f) it.dp else fallback }
            return UiRadius(v("RadiusTag", 7.dp), v("RadiusControl", 12.dp), v("RadiusCard", 14.dp),
                v("RadiusChip", 18.dp), v("RadiusPanel", 20.dp))
        }
    }
}

data class UiControlMetrics(
    val actionMinHeight: Dp = 48.dp, val entryMinHeight: Dp = 64.dp, val tagMinHeight: Dp = 48.dp,
    val iconButtonSize: Dp = 48.dp, val inputMinHeight: Dp = 48.dp, val dockFallbackHeight: Dp = 80.dp
) {
    companion object {
        val Default = UiControlMetrics()
        const val MIN_TOUCH_HEIGHT = 48f
        fun fromTokens(tokens: JSONObject?): UiControlMetrics = fromGeometry(tokens?.optJSONObject("geometry"))
        fun fromGeometry(g: JSONObject?): UiControlMetrics {
            if (g == null) return Default
            fun floor(key: String, fallback: Dp) = g.optDouble(key, fallback.value.toDouble()).toFloat()
                .let { it.dp }.coerceAtLeast(MIN_TOUCH_HEIGHT.dp)
            return UiControlMetrics(
                actionMinHeight = floor("PrimaryButtonHeight", 48.dp),
                entryMinHeight = maxOf(floor("ListRowHeight", 48.dp), 64.dp),
                tagMinHeight = floor("SecondaryButtonHeight", 48.dp),
                iconButtonSize = floor("IconButtonSize", 48.dp),
                inputMinHeight = floor("InputHeight", 48.dp),
                dockFallbackHeight = Default.dockFallbackHeight
            )
        }
    }
}

internal object UiTypeSpec {
    fun effectiveFontScale(userScale: Float, tv: Boolean): Float =
        if (tv) userScale * TV_DEFAULT_FONT_BOOST else userScale
    // Single boost comes from Density.fontScale; base styles never add +4sp/+5sp on top of it.
    fun fontSize(baseSp: Int, tv: Boolean): TextUnit = baseSp.sp
    fun lineHeight(baseLineSp: Int, tv: Boolean): TextUnit = baseLineSp.sp
    fun tokenSize(tokens: JSONObject?, key: String, fallback: Int): Int =
        tokens?.optJSONObject("type")?.optJSONObject(key)?.optInt("size", fallback)?.takeIf { it > 0 } ?: fallback
}

internal fun tvHorizontalOverscan(width: Dp, tv: Boolean, rail: Boolean): Dp = when {
    !tv -> 0.dp
    rail -> (width * .045f).coerceIn(24.dp, 64.dp)
    else -> 16.dp
}

data class Layout(val width: Dp, val height: Dp, val mode: LayoutMode, val reduce: Boolean, val size: String) {
    val tv get() = mode == LayoutMode.Tv
    val tablet get() = mode == LayoutMode.Tablet
    val small get() = mode == LayoutMode.Small
    val rail get() = (tv || tablet) && width >= 550.dp && height >= 360.dp
    val compactCatalog get() = !tv && (small || !rail && width >= 545.dp && height < 465.dp)
    val wide get() = rail && width >= 840.dp
    val twoPanes get() = tablet && width >= 840.dp && height >= 520.dp
    val safeTv get() = tvHorizontalOverscan(width, tv, rail)
    val edge get() = when { small -> 12.dp; tv -> UiSpacing.Default.medium; wide -> 24.dp; rail -> 20.dp; else -> 16.dp }
    val gap get() = if (wide) 16.dp else if (small) 8.dp else 12.dp
    val minPoster get() = when (size) {
        "小" -> if (tv) 136.dp else 104.dp
        "大" -> if (tv) 210.dp else 177.dp
        else -> if (tv) 182.dp else 133.dp
    }
    fun columns(space: Dp, horizontal: Boolean = false) = ((space + gap) / ((if (horizontal) minPoster * 1.75f else minPoster) + gap)).toInt().coerceIn(1, 12)
}

val LocalLayout = staticCompositionLocalOf { Layout(390.dp, 860.dp, LayoutMode.Phone, false, "中") }
val LocalPositive = staticCompositionLocalOf { Color(0xff54e4b8) }
val LocalCanvas = staticCompositionLocalOf { Brush.verticalGradient(listOf(Color.Black, Color.Black)) as Brush }
val palette: ColorScheme @Composable get() = MaterialTheme.colorScheme
val typography: Typography @Composable get() = MaterialTheme.typography
val radius = RoundedCornerShape(UiRadius.Default.card)
val largeRadius = RoundedCornerShape(UiRadius.Default.panel)
val controlRadius = RoundedCornerShape(UiRadius.Default.control)

@Composable internal fun Modifier.headerSurface(feather: Dp = 12.dp, divider: Boolean = false, alpha: Float = 1f): Modifier {
    val surface = LocalDaylight.current.unifiedHeaderSurface
    val line = palette.outlineVariant
    return drawBehind {
        drawRect(surface, alpha = alpha)
        if (feather > 0.dp) {
            val depth = feather.toPx()
            drawRect(
                Brush.verticalGradient(listOf(surface.copy(alpha = alpha * .80f), surface.copy(alpha = 0f))),
                topLeft = Offset(0f, size.height),
                size = Size(size.width, depth)
            )
        }
        if (divider) drawRect(
            line.copy(alpha = alpha * .55f),
            topLeft = Offset(0f, size.height - .5.dp.toPx()),
            size = Size(size.width, .5.dp.toPx())
        )
    }
}

@Composable internal fun Modifier.selectedPill(shape: Shape, selected: Boolean = true): Modifier {
    if (!selected) return this
    val sky = LocalDaylight.current
    val light = LocalGlass.current.light
    return glass(shape, Optic.Control, sky.choice.copy(alpha = if (light) .16f else .22f))
        .border(.75.dp, sky.choice.copy(alpha = if (light) .58f else .46f), shape)
}

@Composable internal fun systemTelevision(): Boolean {
    val context = LocalContext.current
    val config = LocalConfiguration.current
    val systemMode = config.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION ||
        remember(context,config.uiMode) {
            (context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        }
    val features = remember(context) { context.packageManager }
    val television = remember(features) {
        features.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            features.hasSystemFeature(PackageManager.FEATURE_LEANBACK_ONLY) ||
            features.hasSystemFeature("android.hardware.type.television")
    }
    val noTouch = config.touchscreen == Configuration.TOUCHSCREEN_NOTOUCH &&
        !remember(features) { features.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) }
    return LayoutMode.television(systemMode,television,noTouch,config.navigation == Configuration.NAVIGATION_DPAD)
}

internal const val TV_DEFAULT_FONT_BOOST = 1.18f

@Composable
fun CinemaTheme(model: CinemaModel, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val system = isSystemInDarkTheme()
    val loaded by produceState(SceneAssets.peekTokens(), context) { value = SceneAssets.tokens(context) }
    val tokens = loaded
    if (tokens == null) {
        Box(Modifier.fillMaxSize().background(if (system) Color(0xff0e141f) else Color(0xfff4f5f7)))
        return
    }
    val theme = cn.liuguang.cinema.data.Appearance.resolve(
        model.appearance,model.systemLight,model.systemDark,system)
    val source = tokens.getJSONObject("themes").getJSONObject(theme)
    val sunlight = remember(theme, source) { Daylight.forTheme(source, theme) }
    val optics = remember { GlassTokens(tokens.getJSONObject("optics")) }
    val economy = rememberEconomyMode()
    val color = source.getJSONObject("colors")
    fun c(key: String) = Color(color.getString(key).toColorInt())
    val dark = theme in setOf("classicDark", "summerNight")
    val highContrast = remember(context) {
        runCatching { Settings.Secure.getInt(context.contentResolver, "high_text_contrast_enabled", 0) == 1 }.getOrDefault(false)
    }
    val colors = remember(theme,highContrast) {
        (if (dark) darkColorScheme() else lightColorScheme()).copy(
            primary = c("AccentFill"), onPrimary = c("AccentInk"), secondary = c("Link"), onSecondary = c("AppBackground"),
            primaryContainer = c("LinkSoft"), onPrimaryContainer = c("Link"), secondaryContainer = c("SurfaceHover"),
            onSecondaryContainer = c("PrimaryText"), background = c("AppBackground"), onBackground = c("PrimaryText"),
            surface = c("Surface"), surfaceVariant = c("SurfaceAlt"), onSurface = c("PrimaryText"),
            onSurfaceVariant = if (highContrast) c("PrimaryText") else c("SecondaryText"),
            surfaceContainer = c("Card"), surfaceContainerHigh = c("SurfaceElevated"), surfaceContainerHighest = c("SurfaceHover"),
            surfaceContainerLow = c("Surface"), surfaceContainerLowest = c("AppBackground"), surfaceTint = Color.Transparent,
            outline = c("TertiaryText"), outlineVariant = c("Divider"), error = c("Danger"), tertiary = c("ActionRed")
        )
    }
    val gradient = remember(theme) { Brush.verticalGradient(*source.objects("canvasGradient").map { it.getDouble("offset").toFloat() to Color(it.text("color").toColorInt()) }.toTypedArray()) }
    val television = systemTelevision()
    val tv = model.layoutMode == LayoutMode.Tv || model.layoutMode == LayoutMode.Auto && television
    val density = LocalDensity.current
    val effectiveTextScale = UiTypeSpec.effectiveFontScale(model.textScale, tv)
    val font = remember(effectiveTextScale, density) { Density(density.density, density.fontScale * effectiveTextScale) }
    val systemReduce = remember(context) {
        runCatching { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }.getOrDefault(false)
    }
    val fonts = rememberSceneFonts(model)
    val isPlayer = model.showing(cn.liuguang.cinema.Screen.Player)
    val styles = remember(tv,fonts,isPlayer) {
        fun style(n: Int, h: Int, weight: FontWeight = FontWeight.Normal) = TextStyle(
            fontFamily = fonts.family(when { isPlayer -> "player"; n >= 20 -> "title"; else -> "body" }),
            fontSize = UiTypeSpec.fontSize(n, tv),
            lineHeight = UiTypeSpec.lineHeight(h, tv), fontWeight = weight, letterSpacing = 0.sp)
        Typography(displayLarge = style(48,56), displayMedium = style(40,48),displaySmall = style(34,42),
            headlineLarge = style(30,40,FontWeight.Bold), headlineMedium = style(26,34,FontWeight.Bold),
            headlineSmall = style(22,30,FontWeight.Bold), titleSmall = style(15,22,FontWeight.Medium), labelSmall = style(12,18),
            titleLarge = style(20,28,FontWeight.Bold), titleMedium = style(16,24,FontWeight.SemiBold),
            bodyLarge = style(16,24), bodyMedium = style(15,22), bodySmall = style(14,20),
            labelLarge = style(16,24,FontWeight.SemiBold), labelMedium = style(14,20,FontWeight.Medium))
    }
    val interactive = rememberInteractiveFrames(!tv && !economy,isPlayer)
    MaterialTheme(colorScheme = colors, typography = styles) {
        // DaylightCanvas already paints the opaque canvas gradient from one baked texture.
        BoxWithConstraints(Modifier.fillMaxSize().interactiveFrames(interactive && !isPlayer)
            .then(if (highContrast) Modifier.background(gradient) else Modifier)) {
            val mode = model.layoutMode.resolve(maxWidth.value,maxHeight.value,television,font.fontScale)
            val layout = Layout(maxWidth, maxHeight, mode, model.reduced || systemReduce, model.zoom)
            val foldOptics = rememberFoldOptics(layout.tv)
            val opticsSpec = remember(layout.mode, foldOptics) { OpticsDeviceSpec.forDevice(layout, foldOptics) }
            val enabled = !highContrast && model.optics != "off"
            val glass = GlassStyle(optics, !dark, c("Glass"), enabled, enabled && !layout.reduce && !economy && model.optics == "auto")
            val movable = model.tilt && glass.dynamic && opticsSpec.tiltGain > 0f && !isPlayer && model.ready
            val tilt = rememberTilt(movable, opticsSpec.tiltDamping.coerceAtLeast(2f))
            CompositionLocalProvider(LocalLayout provides layout, LocalDensity provides font, LocalGlass provides glass,
                LocalFoldOptics provides foldOptics, LocalOpticsSpec provides opticsSpec,
                LocalInteractiveFrames provides interactive,
                LocalDaylight provides sunlight, LocalThemeTokens provides tokens.getJSONObject("themes"),
                LocalTilt provides tilt, LocalFonts provides fonts,
                LocalPositive provides c("Positive"), LocalCanvas provides gradient, LocalContentColor provides colors.onSurface) {
                if (!isPlayer) DaylightCanvas(highContrast,movable)
                content()
            }
        }
    }
}

@Composable
internal fun Modifier.focusRing(shape: androidx.compose.ui.graphics.Shape = radius, profile: Optic = Optic.Control,
                                stationary: Boolean = false): Modifier {
    var ownsFocus by remember { mutableStateOf(false) }
    val layout = LocalLayout.current
    val day = LocalDaylight.current
    // Read the input mode consistently. A conditional CompositionLocal read
    // here can detach and restore the focus modifier on every keyboard frame.
    val touch = LocalInputModeManager.current.inputMode == androidx.compose.ui.input.InputMode.Touch
    val focusDrawn = layout.tv || !touch
    val focused = ownsFocus && focusDrawn
    val kind = if (LocalCinema.current) Optic.Cinema else profile
    val outerColor = when {
        kind == Optic.Cinema -> pearl
        layout.tv -> if (day.light) palette.primary else day.brightTrack
        else -> palette.secondary
    }
    val focusAlpha: State<Float>? = if (layout.tv) animateFloatAsState(
        if (focused) 1f else 0f,
        tween(if (layout.reduce) 0 else 90, easing = glide), label = "电视焦点"
    ) else null
    val ringFocused by rememberUpdatedState(focused)
    val tvRing = if (layout.tv) Modifier.drawWithCache {
        val outline = shape.createOutline(size, layoutDirection, this)
        val halo = Stroke(9.dp.toPx())
        val outer = Stroke(5.5.dp.toPx())
        val inner = Stroke(2.5.dp.toPx())
        onDrawWithContent {
            drawContent()
            val glow = focusAlpha?.value ?: 0f
            if (glow > .002f) {
                drawOutline(outline, outerColor.copy(alpha = outerColor.alpha * .22f * glow), style = halo)
            }
            if (ringFocused) {
                drawOutline(outline, Color.Black.copy(alpha = .42f), style = outer)
                drawOutline(outline, outerColor.copy(alpha = outerColor.alpha), style = inner)
            }
        }
    } else if (focused) Modifier.border(2.dp, outerColor, shape) else Modifier
    val ring = this.onFocusChanged { if (focusDrawn || ownsFocus) ownsFocus = it.hasFocus }
        .then(if (focused && layout.tv) Modifier.zIndex(2f) else Modifier)
        .then(tvRing)
    return if (stationary || profile == Optic.Rail || layout.tv) ring else ring.opticalTouch(shape,kind,focused)
}

internal fun headerLerpFraction(amount: Float): Float =
    if (amount.isNaN()) 0f else amount.coerceIn(0f, 1f)

internal fun headerForegroundColor(amount: Float, onSurface: Color, overPoster: Color): Color =
    lerp(overPoster, onSurface, headerLerpFraction(amount))

internal fun Modifier.headerBackdrop(amount: State<Float>, topFrom: Color, surface: Color): Modifier =
    drawWithCache {
        val fromBrush = Brush.verticalGradient(listOf(topFrom, surface.copy(alpha = 0f)))
        val toBrush = Brush.verticalGradient(listOf(surface, surface))
        onDrawBehind {
            drawRect(fromBrush)
            val t = headerLerpFraction(amount.value)
            if (t > 0f) drawRect(toBrush, alpha = t)
        }
    }

@Composable internal fun HeaderColorScope(color: State<Color>, content: @Composable (Color) -> Unit) {
    content(color.value)
}

@Composable
fun Head(title: String, onBack: (() -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().headerSurface(feather = 10.dp, divider = true)
        .padding(horizontal = LocalLayout.current.edge, vertical = 8.dp).heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (onBack != null) Tool(Icons.AutoMirrored.Outlined.ArrowBack, "返回", onBack)
        else if (title == "流光影院") Image(painterResource(R.drawable.app_icon), null, Modifier.size(38.dp))
        Text(title, Modifier.weight(1f), style = typography.headlineMedium, overflow = TextOverflow.Ellipsis, maxLines = 1)
        actions()
    }
}
@Composable fun Tool(icon: ImageVector, label: String, action: () -> Unit) =
    Tool(icon,label,null,Modifier,action)

@Composable internal fun Tool(icon: ImageVector, label: String, modifier: Modifier, action: () -> Unit) =
    Tool(icon,label,null,modifier,action)

@Composable internal fun Tool(icon: ImageVector, label: String, origin: ScanAnchor?, modifier: Modifier = Modifier, action: () -> Unit) {
    IconButton(action, modifier.size(48.dp).focusRing(CircleShape)) {
        ScanSourceIcon(origin,icon,label,Modifier.size(25.dp))
    }
}
@Composable fun Action(title: String, icon: ImageVector? = null, primary: Boolean = false, enabled: Boolean = true,
                       modifier: Modifier = Modifier, onClick: () -> Unit) =
    Action(title,icon,primary,enabled,modifier,null,onClick)

@Composable internal fun Action(title: String,icon: ImageVector?,primary: Boolean,enabled: Boolean,
                               modifier: Modifier,origin: ScanAnchor?,onClick: () -> Unit) {
    val colors = if (primary) ButtonDefaults.buttonColors() else ButtonDefaults.buttonColors(
        containerColor = Color.Transparent, contentColor = palette.onSurface)
    Button(onClick, modifier.heightIn(min = UiControlMetrics.Default.actionMinHeight).focusRing(controlRadius).then(if (primary || !enabled) Modifier else Modifier.glass(controlRadius,Optic.Control,palette.surfaceVariant.copy(.80f))), enabled, shape = controlRadius,
        colors = colors, contentPadding = PaddingValues(horizontal = UiSpacing.Default.medium, vertical = 10.dp)) {
        if (icon != null) { ScanSourceIcon(origin,icon,null,Modifier.size(20.dp)); Spacer(Modifier.width(7.dp)) }
        Text(title, style = typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable fun Section(title: String, modifier: Modifier = Modifier, action: String = "", onClick: () -> Unit = {}) {
    Row(modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = typography.titleLarge)
        if (action.isNotBlank()) TextButton(onClick, Modifier.focusRing()) { Text(action, color = palette.secondary) }
    }
}

@Composable fun Entry(title: String, subtitle: String, icon: ImageVector, action: () -> Unit) =
    Entry(title,subtitle,icon,null,action)

@Composable internal fun Entry(title: String, subtitle: String, icon: ImageVector, origin: ScanAnchor?, action: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = UiControlMetrics.Default.entryMinHeight).focusRing(stationary=true).clip(radius).menuAction(action)
        .padding(vertical = 10.dp, horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(40.dp).clip(controlRadius).background(palette.primaryContainer), contentAlignment = Alignment.Center) {
            ScanSourceIcon(origin,icon,null,tint = palette.secondary)
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = typography.titleMedium)
            if (subtitle.isNotEmpty()) Text(subtitle, style = typography.bodySmall, color = palette.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = palette.onSurfaceVariant)
    }
}
@Composable fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth().clip(largeRadius).glass(largeRadius,Optic.Standard).padding(6.dp), content = content)
}

@Composable fun Toggle(title: String, hint: String = "", checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 58.dp).focusRing().clip(radius)
        .toggleable(checked,role=Role.Switch,onValueChange=onChange).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = typography.titleMedium)
            if (hint.isNotEmpty()) Text(hint, style = typography.bodySmall, color = palette.onSurfaceVariant)
        }
        Switch(checked, null)
    }
}
@Composable fun Hint(text: String, action: String = "", onClick: () -> Unit = {}) {
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(text, color = palette.onSurfaceVariant, style = typography.bodyMedium)
        if (action.isNotEmpty()) Action(action, onClick = onClick)
    }
}
@Composable fun Tag(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(Modifier.heightIn(min = UiControlMetrics.Default.tagMinHeight).focusRing(RoundedCornerShape(18.dp)).clip(RoundedCornerShape(18.dp))
        .semantics { this.selected = selected }.pressFeedback().clickable(role = Role.Tab, onClick = onClick).padding(vertical = 5.dp), contentAlignment = Alignment.Center) {
        Row(Modifier.glass(RoundedCornerShape(18.dp), Optic.Control, if (selected) LocalDaylight.current.choice else palette.surfaceContainerHigh.copy(.68f))
            .padding(horizontal = 15.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (selected) { Icon(Icons.Outlined.Check, null, Modifier.size(16.dp), tint = LocalDaylight.current.onChoice); Spacer(Modifier.width(5.dp)) }
            Text(label, style = typography.labelMedium, color = if (selected) LocalDaylight.current.onChoice else palette.onSurface, maxLines = 1)
        }
    }
}
@Composable fun Tags(labels: List<String>, index: Int, onClick: (Int) -> Unit) =
    Tags(labels,index,Modifier,false,onClick)

@Composable internal fun Tags(labels: List<String>, index: Int, modifier: Modifier, onClick: (Int) -> Unit) =
    Tags(labels,index,modifier,false,onClick)

@Composable internal fun Tags(labels: List<String>, index: Int, modifier: Modifier, autoSelectOnTv: Boolean, onClick: (Int) -> Unit) {
    val state = androidx.compose.foundation.lazy.rememberLazyListState()
    val layout = LocalLayout.current
    val scope = rememberCoroutineScope()
    val requesters = remember(labels.size) { List(labels.size) { FocusRequester() }.mapIndexed { i, r -> i to r }.toMap() }
    LaunchedEffect(index) { if (index >= 0 && index < labels.size && state.layoutInfo.visibleItemsInfo.none { it.index == index }) state.scrollToItem(index) }
    LazyRow(modifier.fillMaxWidth(), state = state, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(labels.size) { i ->
            val mod = if (layout.tv) {
                Modifier.focusRequester(requesters.getValue(i))
                    .tvFocusSelect(enabled = autoSelectOnTv && i != index, selected = i == index) { onClick(i) }
                    .tvWrapKeys(i, labels.size, horizontal = true) { target ->
                        // Move focus only; tvFocusSelect owns a single settled selection
                        // and manual-confirm tags must never select on wrap.
                        scope.tvFocusLazyIndex(state, target, requesters, null)
                    }
            } else Modifier
            Box(mod) { Tag(labels[i], i == index) { onClick(i) } }
        }
    }
}
@Composable fun Scene(name: String, modifier: Modifier = Modifier) {
    AsyncImage("file:///android_asset/scenes/$name.svg", null, modifier, contentScale = ContentScale.Crop)
}
/** Builds a cached Coil ImageRequest with domain Referer, 403 fallback, and public-web SSRF enforcement. */
@Composable internal fun artworkModel(url: String, publicOnly: Boolean): Any? {
    val context = androidx.compose.ui.platform.LocalContext.current
    return remember(url, publicOnly) { CoverArt.request(context, url, publicOnly) }
}

/** The request a visible cover already resolved. A flying copy reuses it verbatim. */
class CoverPin(val model: coil3.request.ImageRequest?, val tile: Int?, val fallback: String, val pending: Boolean)

@Composable
private fun PinnedCover(pin: CoverPin, wide: Boolean, light: androidx.compose.ui.graphics.painter.Painter, alignment: Alignment) {
    val tile = pin.tile
    if (tile != null) {
        CinemaArtwork(tile, wide, Modifier.fillMaxSize(), alignment)
        return
    }
    val model = pin.model
    if (model == null) {
        if (pin.pending) androidx.compose.foundation.Image(light, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
        else Scene(pin.fallback, Modifier.fillMaxSize())
        return
    }
    AsyncImage(model = model, contentDescription = null, modifier = Modifier.fillMaxSize(),
        contentScale = ContentScale.Crop, alignment = alignment, placeholder = light, error = light, fallback = light)
}

@Composable fun Artwork(film: Film, wide: Boolean, modifier: Modifier = Modifier, edge: Boolean = false, alignment: Alignment = Alignment.Center,
                      tmdbSummary: TmdbSummary? = null, pin: CoverPin? = null, report: ((CoverPin) -> Unit)? = null,
                      fade: Boolean = true) {
    val icon = film.directoryIcon
    if (pin == null && icon != null && (!wide || film.wide.isEmpty())) {
        val context = androidx.compose.ui.platform.LocalContext.current
        val graphic = remember(icon,context) {
            coil3.request.ImageRequest.Builder(context).data(icon.bytes)
                .diskCachePolicy(coil3.request.CachePolicy.DISABLED)
                .size(512,512).build()
        }
        AsyncImage(graphic,null,modifier.then(if (edge) Modifier else Modifier.clip(radius))
            .background(palette.surfaceVariant).padding(8.dp),alignment=alignment,contentScale=ContentScale.Fit)
        return
    }
    val fallback = listOf("coast", "grove", "lagoon", "metro", "orbit", "ridge")[Math.floorMod(film.name.hashCode(), 6)]
    val primaryRaw = if (wide) film.wide.ifBlank { film.picture } else film.picture.ifBlank { film.wide }
    val restricted = film.publicOnly || film.site == "widget"
    val tmdbCached = remember(film.identity, film.name, film.year, restricted, wide, tmdbSummary) {
        if (!restricted && CinemaData.ready && TmdbService.isEnabled(CinemaData.vault)) {
            (tmdbSummary ?: TmdbService.cachedSummaryInMemory(CinemaData.vault, film))?.let { sum ->
                val rel = if (wide) sum.backdropPath.ifBlank { sum.posterPath } else sum.posterPath
                TmdbService.imageUrl(CinemaData.vault, rel, if (wide) "w780" else "w500")
            }.orEmpty()
        } else ""
    }
    val candidates = remember(film.picture,film.wide,film.site,film.artHints,restricted,wide,tmdbCached) {
        val base = CoverArt.candidates(film,wide).map { it to it.key(restricted) }
        val tmdbSrc = tmdbCached.takeIf { it.isNotEmpty() }?.let { CoverArt.parse(it) }
        if (tmdbSrc != null) {
            val pair = tmdbSrc to tmdbSrc.key(false)
            if (wide && film.wide.isBlank()) listOf(pair) + base else base + pair
        } else base
    }
    val tile = if (film.site == "widget" && primaryRaw.startsWith("cinema:"))
        primaryRaw.substringAfter(':').toIntOrNull()?.takeIf { it in 0..8 } else null
    var attempt by remember(film.identity,candidates) { mutableIntStateOf(0) }
    var retry by remember(film.identity,candidates) { mutableIntStateOf(-1) }
    var retried by remember(film.identity,candidates) { mutableStateOf(false) }
    var doubanUrl by remember(film.identity,film.name,film.year,candidates) { mutableStateOf("") }
    var doubanFailed by remember(film.identity,film.name,film.year,candidates) { mutableStateOf(false) }
    // Once a cover is visible, failures on a neighbouring cell must not replace it.
    val selected = remember(film.identity,candidates,attempt) {
        (attempt until candidates.size).firstOrNull { !CoverArt.blocked(candidates[it].second) }
    }
    val waiting = selected == null && retry >= 0 && !retried
    val needsBackfill = tile == null && selected == null && doubanUrl.isEmpty() && !doubanFailed
    if (needsBackfill) LaunchedEffect(waiting,film.identity,film.name,film.year,candidates) {
        if (waiting) {
            // One delayed retry for a visible item after a brief network failure.
            // Leaving composition, switching sources or obtaining another image cancels it.
            kotlinx.coroutines.delay(1950)
            retried = true
            attempt = retry
        } else if (CinemaData.ready) {
            val resolved = CoverArt.doubanCover(film,CinemaData.vault)
            if (resolved.isNotEmpty()) doubanUrl = resolved else doubanFailed = true
        }
    }

    val usingDouban = selected == null && doubanUrl.isNotEmpty() && !doubanFailed
    val source = if (selected != null) candidates[selected].first
        else if (usingDouban) remember(doubanUrl) { CoverArt.parse(doubanUrl) } else null
    val sky = LocalDaylight.current
    val light = remember(sky,fallback) { CoverLight(sky,fallback.hashCode()) }
    val surface = modifier.then(if (edge) Modifier else Modifier.clip(radius)).background(palette.surfaceVariant)
    if (pin != null) {
        Box(surface) { PinnedCover(pin, wide, light, alignment) }
        return
    }
    val publicOnly = usingDouban || restricted
    val context = LocalContext.current
    val model = remember(context,source,publicOnly,fade) {
        if (source == null) null else CoverArt.request(context,source,publicOnly,fade)
    }
    if (report != null) SideEffect {
        report(CoverPin(if (tile != null) null else model, tile, fallback, source == null && (waiting || needsBackfill)))
    }

    Box(surface) {
        if (tile != null) {
            CinemaArtwork(tile, wide, Modifier.fillMaxSize(), alignment)
        } else if (source == null) {
            if (waiting || needsBackfill) androidx.compose.foundation.Image(light,null,Modifier.fillMaxSize(),contentScale=ContentScale.FillBounds)
            else Scene(fallback, Modifier.fillMaxSize())
        } else {
            if (model == null) {
                Scene(fallback, Modifier.fillMaxSize())
            } else {
                AsyncImage(
                    model = model,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    alignment = alignment,
                    placeholder = light,
                    error = light,
                    fallback = light,
                    onError = {
                        val error = it.result.throwable
                        if (error !is kotlinx.coroutines.CancellationException) {
                            val transient = CoverArt.artworkFailed(source.key(publicOnly),error)
                            if (usingDouban) doubanFailed = true
                            else if (selected != null) {
                                if (transient && !retried && retry < 0) retry = selected
                                attempt = selected+1
                            }
                        }
                    }
                )
            }
        }
    }
}
@Composable internal fun CastRail(cast: List<TmdbCast>, modifier: Modifier = Modifier) {
    if (cast.isEmpty() || !CinemaData.ready) return
    val store = CinemaData.vault
    val context = LocalContext.current
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("演职人员 · TMDB", style = typography.titleSmall, fontWeight = FontWeight.SemiBold, color = palette.onSurfaceVariant)
        androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(cast.size, key = { "${cast[it].name}:${cast[it].character}:$it" }) { idx ->
                val person = cast[idx]
                val photo = remember(person.profilePath) { TmdbService.imageUrl(store, person.profilePath, "w185") }
                Column(
                    Modifier.width(74.dp).clip(controlRadius).padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(Modifier.size(56.dp).clip(androidx.compose.foundation.shape.CircleShape).background(palette.surfaceVariant),
                        contentAlignment = Alignment.Center) {
                        if (photo.isNotEmpty()) {
                            AsyncImage(
                                model = remember(photo) { CoverArt.request(context, photo, false) },
                                contentDescription = person.name,
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Crop
                            )
                        } else {
                            Text(person.name.take(1), style = typography.titleMedium, color = palette.onSurfaceVariant)
                        }
                    }
                    Text(person.name, style = typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (person.character.isNotBlank()) {
                        Text(person.character, style = typography.labelSmall, color = palette.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable fun Poster(film: Film, modifier: Modifier = Modifier, wide: Boolean = false, progress: Float = 0f,
                       site: String = "", onClick: () -> Unit) {
    Column(modifier.focusRing(radius,Optic.Card).clip(radius).menuAction(onClick)) {
        Box(Modifier.fillMaxWidth().aspectRatio(if (wide) 16f / 9f else 2f / 3f).clip(radius)
            .border(.8.dp, palette.onSurface.copy(alpha = .08f), radius)) {
            Artwork(film, wide, Modifier.fillMaxSize())
            if (film.remark.isNotEmpty()) Box(Modifier.align(Alignment.BottomEnd).padding(7.dp)
                .clip(glassPill).background(Color(0xff08151d).copy(alpha = .64f))
                .border(.75.dp, Color.White.copy(alpha = .16f), glassPill)
                .padding(horizontal = 8.dp, vertical = 3.dp)) {
                Text(film.remark, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, style = typography.labelSmall)
            }
            if (progress > 0f) LinearProgressIndicator({ progress }, Modifier.fillMaxWidth().height(4.dp).align(Alignment.BottomCenter),
                color = palette.tertiary, trackColor = Color.Black.copy(alpha = .46f))
        }
        Text(film.name, Modifier.padding(top = 8.dp), style = typography.titleMedium, fontFamily = LocalFonts.current.family("poster"),
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (site.isNotEmpty()) Text(site, style = typography.bodySmall, color = palette.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
@Composable fun Hero(film: Film, modifier: Modifier = Modifier, action: String = "查看详情", onClick: () -> Unit) {
    Box(modifier.fillMaxWidth().height(206.dp).focusRing(largeRadius,Optic.Card).clip(largeRadius).menuAction(onClick)) {
        Artwork(film, true, Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = .86f)))))
        Column(Modifier.align(Alignment.BottomStart).padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(film.name, color = Color.White, style = typography.headlineLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (film.subtitle.isNotEmpty()) Text(film.subtitle, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.PlayCircle, null, tint = Color.White)
                Text(action, Modifier.padding(start = 6.dp), color = Color.White, style = typography.titleMedium)
            }
        }
    }
}

@Composable internal fun TvScrollableTextBox(text: String, modifier: Modifier = Modifier) {
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val tv = LocalLayout.current.tv
    Column(
        modifier
            .focusRing(controlRadius)
            .then(if (tv) Modifier.focusable().onPreviewKeyEvent { ev ->
                if (ev.type != androidx.compose.ui.input.key.KeyEventType.KeyDown) false
                else when (ev.key) {
                    androidx.compose.ui.input.key.Key.DirectionDown -> {
                        if (scroll.value < scroll.maxValue) {
                            scope.launch { scroll.animateScrollTo((scroll.value + 160).coerceAtMost(scroll.maxValue)) }
                            true
                        } else false
                    }
                    androidx.compose.ui.input.key.Key.DirectionUp -> {
                        if (scroll.value > 0) {
                            scope.launch { scroll.animateScrollTo((scroll.value - 160).coerceAtLeast(0)) }
                            true
                        } else false
                    }
                    else -> false
                }
            } else Modifier)
            .verticalScroll(scroll)
    ) {
        Text(text, style = typography.bodyMedium, color = palette.onSurfaceVariant)
    }
}

@Composable fun Confirm(title: String, text: String, approve: String, dismiss: () -> Unit, yes: () -> Unit) =
    Confirm(title, text, approve, dismiss, false, yes)

@Composable fun Confirm(title: String, text: String, approve: String, dismiss: () -> Unit, destructive: Boolean, yes: () -> Unit) {
    val layout = LocalLayout.current
    val reduce = layout.reduce
    val scope = rememberCoroutineScope()
    val enter = remember { Animatable(if (reduce) 1f else 0f) }
    val closeJob = remember { arrayOfNulls<kotlinx.coroutines.Job>(1) }
    val closing = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val initial = remember { FocusRequester() }
    val closeUi: () -> Unit = {
        closeJob[0]?.cancel()
        if (reduce) dismiss()
        else closeJob[0] = scope.launch {
            var done = false
            try {
                enter.animateTo(0f, overlayAnimation(false, layout.tv, false))
                done = true
            } finally { if (done) dismiss() }
        }
    }
    // Business action executes at most once even on double-click; closeUi() remains interruptible.
    val finish: (() -> Unit) -> Unit = { action ->
        if (closing.compareAndSet(false, true)) {
            action()
            closeUi()
        }
    }
    LaunchedEffect(Unit) {
        if (!reduce) enter.animateTo(1f, overlayAnimation(false, layout.tv, true))
    }
    if (layout.tv) TvInitialFocus(initial)
    androidx.compose.ui.window.Dialog(
        onDismissRequest = { closeUi() },
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Column(
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 24.dp, vertical = 18.dp)
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .overlayMotion(enter.asState())
                .clip(largeRadius)
                .glass(largeRadius, Optic.Standard)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(title, style = typography.titleLarge, fontWeight = FontWeight.Bold, color = palette.onSurface)
            Box(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                Text(text, style = typography.bodyMedium, color = palette.onSurfaceVariant)
            }
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                TextButton({ closeUi() },
                    Modifier.focusRing().then(if (destructive) Modifier.focusRequester(initial) else Modifier)) { Text("取消") }
                Spacer(Modifier.width(6.dp))
                Action(approve, primary = !destructive,
                    modifier = if (!destructive) Modifier.focusRequester(initial) else Modifier,
                    onClick = { finish(yes) })
            }
        }
    }
}
