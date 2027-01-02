package cn.liuguang.cinema.ui

import androidx.core.graphics.toColorInt

import android.app.ActivityManager
import android.content.*
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.PowerManager
import androidx.compose.animation.core.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.math.*

internal enum class Optic(val ambient: Float, val gain: Float) {
    Standard(1f,1f), Cinema(.95f,1.04f), Rail(.74f,.86f), Card(.88f,.96f), Control(.92f,1.06f)
}

internal enum class OpticsFormFactor { Phone, Tablet, Foldable, Tv }

/** Form-factor calibrated optical lighting parameters for Phone, Tablet, Foldable and TV. */
internal data class OpticsDeviceSpec(
    val formFactor: OpticsFormFactor,
    val specularGain: Float,
    val ambientRadiusScale: Float,
    val rimGain: Float,
    val causticGain: Float,
    val tiltGain: Float,
    val tiltDamping: Float,
    val pressScaleFactor: Float,
    val focusSpotlight: Float,
    val hoverEnabled: Boolean,
    val creaseAttenuation: Float
) {
    companion object {
        fun forDevice(layout: Layout, fold: FoldOpticsState = FoldOpticsState()): OpticsDeviceSpec = when {
            layout.tv -> OpticsDeviceSpec(
                formFactor = OpticsFormFactor.Tv,
                specularGain = 1.08f,
                ambientRadiusScale = 1.38f,
                rimGain = 1.26f,
                causticGain = 1.22f,
                tiltGain = 0f,
                tiltDamping = 0f,
                pressScaleFactor = 0.65f,
                focusSpotlight = 1.28f,
                hoverEnabled = false,
                creaseAttenuation = 0f
            )
            fold.present -> OpticsDeviceSpec(
                formFactor = OpticsFormFactor.Foldable,
                specularGain = if (fold.halfOpened) 0.94f else 0.98f,
                ambientRadiusScale = if (fold.halfOpened) 1.15f else 1.24f,
                rimGain = if (fold.halfOpened) 1.12f else 1.02f,
                causticGain = if (fold.halfOpened) 0.92f else 1.0f,
                tiltGain = if (fold.halfOpened) 0.45f else 0.72f,
                tiltDamping = if (fold.halfOpened) 5.2f else 6.5f,
                pressScaleFactor = 0.86f,
                focusSpotlight = 0.96f,
                hoverEnabled = true,
                creaseAttenuation = if (fold.halfOpened) 0.48f else 0.28f
            )
            layout.tablet -> OpticsDeviceSpec(
                formFactor = OpticsFormFactor.Tablet,
                specularGain = 0.94f,
                ambientRadiusScale = 1.32f,
                rimGain = 0.96f,
                causticGain = 0.95f,
                tiltGain = 0.58f,
                tiltDamping = 5.5f,
                pressScaleFactor = 0.78f,
                focusSpotlight = 0.96f,
                hoverEnabled = true,
                creaseAttenuation = 0f
            )
            else -> OpticsDeviceSpec(
                formFactor = OpticsFormFactor.Phone,
                specularGain = if (layout.small) 0.98f else 1.04f,
                ambientRadiusScale = if (layout.small) 0.92f else 1.0f,
                rimGain = 1.05f,
                causticGain = 1.02f,
                tiltGain = if (layout.small) 0.85f else 1.0f,
                tiltDamping = 8.5f,
                pressScaleFactor = 1.0f,
                focusSpotlight = 0.85f,
                hoverEnabled = false,
                creaseAttenuation = 0f
            )
        }
    }
}

internal fun opticsCreaseFalloff(
    positionPx: Float,
    creaseStartPx: Float,
    creaseEndPx: Float,
    maxAttenuation: Float,
    falloffSpanPx: Float
): Float {
    if (maxAttenuation <= 0f || falloffSpanPx <= 0f) return 1f
    val distance = when {
        positionPx < creaseStartPx -> creaseStartPx - positionPx
        positionPx > creaseEndPx -> positionPx - creaseEndPx
        else -> 0f
    }
    if (distance >= falloffSpanPx) return 1f
    val t = (distance / falloffSpanPx).coerceIn(0f, 1f)
    val smooth = .5f - .5f * cos(t * PI.toFloat())
    return (1f - maxAttenuation * (1f - smooth)).coerceIn(0f, 1f)
}

internal val LocalOpticsSpec = staticCompositionLocalOf {
    OpticsDeviceSpec.forDevice(Layout(390.dp, 860.dp, cn.liuguang.cinema.data.LayoutMode.Phone, false, "中"))
}
internal data class Response(val hover: Float, val bend: Float, val ripple: Float, val enter: Int, val exit: Int)
internal val glide = CubicBezierEasing(.22f,1f,.36f,1f)
internal val releaseLight = CubicBezierEasing(.16f,1f,.30f,1f)

internal class Ramp(input: org.json.JSONArray) {
    val colors = IntArray(input.length()) { input.getString(it).substringAfter(' ').toColorInt() }
    val stops = FloatArray(input.length()) { input.getString(it).substringBefore(' ').toFloat() }
    fun linear(w: Float, h: Float) = LinearGradient(0f, 0f, w, h, colors, stops, Shader.TileMode.CLAMP)
    fun radial() = RadialGradient(0f, 0f, 1f, colors, stops, Shader.TileMode.CLAMP)
}

internal class GlassTokens(data: JSONObject) {
    val ramps = listOf("cinema","dark","light").associateWith { name ->
        val mode = data.getJSONObject(name)
        mode.keys().asSequence().associateWith { Ramp(mode.getJSONArray(it)) }
    }
    val profiles = Optic.entries.associateWith { profile ->
        with(data.getJSONObject("profiles").getJSONObject(profile.name)) {
            Response(getDouble("hover").toFloat(),getDouble("bend").toFloat(),getDouble("ripple").toFloat(),
                getInt("enterMs"),getInt("exitMs"))
        }
    }
}

internal data class GlassStyle(val tokens: GlassTokens, val light: Boolean, val glass: Color,
                               val enabled: Boolean, val dynamic: Boolean)
internal val LocalGlass = staticCompositionLocalOf<GlassStyle> { error("Glass theme missing") }
internal val LocalCinema = staticCompositionLocalOf { false }

@Composable internal fun rememberEconomyMode(): Boolean {
    val context = LocalContext.current
    val lowRam = remember { context.getSystemService(ActivityManager::class.java).isLowRamDevice }
    val power = remember { context.getSystemService(PowerManager::class.java) }
    var saving by remember { mutableStateOf(power.isPowerSaveMode) }
    DisposableEffect(context) {
        val observer = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { saving = power.isPowerSaveMode }
        }
        ContextCompat.registerReceiver(context, observer, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(observer) }
    }
    return lowRam || saving
}

/** When the caller already paints an opaque base underneath (for example via drawBehind),
 * glass must not stack a second solid chipBase fill on top of it. */
internal fun shouldSkipGlassChipBase(tint: Color, externalBase: Boolean = false): Boolean =
    externalBase && tint.isSpecified && tint.alpha >= 0.99f

// No backdrop capture or effects on a video surface. The fill and bevel share the desktop color stops.
@Composable internal fun Modifier.glass(shape: Shape = largeRadius, profile: Optic = Optic.Standard,
                                        tint: Color = Color.Unspecified, externalBase: Boolean = false): Modifier {
    val style = LocalGlass.current
    val sky = LocalDaylight.current
    val tilt = LocalTilt.current
    val spec = LocalOpticsSpec.current
    val chrome = profile == Optic.Rail || profile == Optic.Standard
    val baseAlpha = when (profile) {
        Optic.Rail -> if (style.light) .64f else .76f
        Optic.Standard -> if (style.light) .72f else .83f
        Optic.Card -> if (style.light) .77f else .87f
        Optic.Control -> if (style.light) .82f else .90f
        Optic.Cinema -> if (style.light) .72f else .84f
    }
    val base = if (tint.isSpecified) tint else if (profile == Optic.Cinema) Color(0xad080b12)
               else style.glass.copy(alpha = baseAlpha)
    val stroke = if (profile == Optic.Cinema) Color.White.copy(.10f) else palette.outlineVariant
    val mode = style.tokens.ramps.getValue(if (profile == Optic.Cinema) "cinema" else if (style.light) "light" else "dark")
    val chipBase = base
    val skipChipBase = shouldSkipGlassChipBase(tint, externalBase)
    return drawWithCache {
        val outline = shape.createOutline(size, layoutDirection, this)
        val w = size.width.coerceAtLeast(1f)
        val h = size.height.coerceAtLeast(1f)
        val fill = ShaderBrush(mode.getValue("solarFill").linear(w,h))
        val edge = ShaderBrush(mode.getValue("solarBevel").linear(w,h))
        val bevel = Stroke(width = max(1f, 1.2.dp.toPx()))
        val line = Stroke(width = max(1f, .9.dp.toPx()))
        val flare = Brush.radialGradient(listOf(Color.White,sky.tint.copy(.28f),Color.Transparent),
            center = Offset(w*.25f,0f),radius = w*.25f)
        // Two fills at most and one combined rim stroke instead of five to seven outline ops per control.
        onDrawBehind {
            if (!skipChipBase) drawOutline(outline, if (style.enabled) chipBase else chipBase.copy(alpha = 1f))
            if (style.enabled) {
                drawOutline(outline, fill,
                    alpha = if (profile == Optic.Control && tint.isSpecified && tint.alpha > .98f) .26f else profile.ambient)
                drawOutline(outline, if (profile == Optic.Cinema) edge else sky.edge,
                    alpha = (profile.ambient * spec.rimGain).coerceIn(0f, 1f), style = bevel)
                if (chrome && profile == Optic.Rail && style.dynamic && spec.tiltGain > 0f) {
                    val angle = tilt.value
                    if (angle.getDistanceSquared() > .0004f) {
                        withTransform({
                            translate((.25f+angle.x*.23f*spec.tiltGain)*w,0f)
                            scale(1f,h/w * (1.6f + .75f*angle.y*spec.tiltGain),Offset.Zero)
                        }) {
                            drawRect(flare,alpha = ((if (style.light) .36f else .21f) * spec.tiltGain).coerceIn(0f, .55f),
                                size = androidx.compose.ui.geometry.Size(w*.5f,w*.25f))
                        }
                    }
                }
            } else drawOutline(outline, stroke, style = line)
        }
    }
}

// Touch light uses plain draw-read floats and one lazily composed frame loop. Idle controls
// allocate zero Animatable instances and run zero coroutines; per-frame ticks only redraw.
private class TouchLight(initialFocused: Boolean) {
    var point: Offset = Offset.Unspecified
    var velocity: Offset = Offset.Zero
    var hold: Boolean = false
    var drag: Boolean = false
    var opacity: Float = 0f
    var contact: Float = 0f
    var focusSweep: Float = 0f
    var opacityTarget: Float = 0f
    var contactTarget: Float = 0f
    var contactRate: Float = 30f
    var sweeping: Boolean = false
    var sweepStartNs: Long = 0L
    var lastFocus: Boolean = initialFocused
    var running by mutableStateOf(false)
    var drawTick by mutableIntStateOf(0)

    fun wake(opacityTarget: Float? = null, contactTarget: Float? = null, contactMs: Int = 120) {
        if (opacityTarget != null) this.opacityTarget = opacityTarget
        if (contactTarget != null) {
            this.contactTarget = contactTarget
            contactRate = (4.2f / (contactMs / 1000f).coerceIn(.05f, 1f))
        }
        if (!running) running = true
    }

    fun invalidateDraw() { drawTick++ }
}

internal fun opticsFresnel(cosine: Float): Float {
    val k = 1f - cosine.coerceIn(0f,1f)
    return .04258f + .95742f * k * k * k * k * k
}

@Composable internal fun Modifier.opticalTouch(shape: Shape, profile: Optic, focused: Boolean): Modifier {
    val style = LocalGlass.current
    if (!style.dynamic) return this
    val spec = LocalOpticsSpec.current
    val behavior = style.tokens.profiles.getValue(profile)
    val light = style.light && profile != Optic.Cinema
    val mode = style.tokens.ramps.getValue(if (profile == Optic.Cinema) "cinema" else if (light) "light" else "dark")
    val spot = remember(profile) { TouchLight(focused) }
    val hasFocus by rememberUpdatedState(focused)
    LaunchedEffect(focused, behavior.hover, spec.formFactor) {
        if (spot.lastFocus != focused) {
            spot.lastFocus = focused
            if (focused) {
                spot.point = Offset.Unspecified
                spot.wake(opacityTarget = behavior.hover)
                if (spec.formFactor == OpticsFormFactor.Tv) {
                    spot.focusSweep = 0f
                    spot.sweepStartNs = 0L
                    spot.sweeping = true
                }
            } else {
                if (!spot.hold) spot.wake(opacityTarget = 0f)
                spot.sweeping = false
            }
        }
    }
    if (spot.running) {
        LaunchedEffect(Unit) {
            var lastNs = 0L
            val enterRate = (4.2f / (behavior.enter.coerceIn(40, 1200) / 1000f))
            val exitRate = (4.2f / (behavior.exit.coerceIn(40, 1200) / 1000f))
            var frames = 0
            while (frames < 90) {
                val now = withFrameNanos { it }
                val dt = if (lastNs == 0L) 0.016f else ((now - lastNs).coerceIn(1_000_000L, 50_000_000L)) / 1_000_000_000f
                lastNs = now
                val oTarget = spot.opacityTarget
                val oRate = if (oTarget > spot.opacity) enterRate else exitRate
                spot.opacity += (oTarget - spot.opacity) * (1f - exp(-dt * oRate))
                if (kotlin.math.abs(spot.opacity - oTarget) < .003f) spot.opacity = oTarget
                spot.contact += (spot.contactTarget - spot.contact) * (1f - exp(-dt * spot.contactRate))
                if (kotlin.math.abs(spot.contact - spot.contactTarget) < .003f) spot.contact = spot.contactTarget
                if (spot.sweeping) {
                    if (spot.sweepStartNs == 0L) spot.sweepStartNs = now
                    val st = ((now - spot.sweepStartNs) / 280_000_000f).coerceIn(0f, 1f)
                    spot.focusSweep = glide.transform(st)
                    if (st >= 1f) spot.sweeping = false
                }
                spot.drawTick++
                frames++
                if (spot.opacity == spot.opacityTarget && spot.contact == spot.contactTarget && !spot.sweeping) break
            }
            spot.running = false
        }
    }
    return pointerInput(profile, spec.hoverEnabled) {
        awaitPointerEventScope {
            var origin = Offset.Zero
            var last = Offset.Zero
            var previous = 0L
            var active: PointerId? = null
            var hover = false
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val cursor = event.changes.firstOrNull { active == null || it.id == active } ?: continue
                val p = cursor.position
                val mouse = cursor.type == PointerType.Mouse || cursor.type == PointerType.Stylus
                val inside = p.x in 0f..size.width.toFloat() && p.y in 0f..size.height.toFloat()
                if (mouse && (event.type == PointerEventType.Enter || (spec.hoverEnabled && event.type == PointerEventType.Move && inside && !hover))) {
                    hover = true
                    spot.wake(opacityTarget = behavior.hover)
                }
                if (cursor.changedToDownIgnoreConsumed()) {
                    active = cursor.id
                    spot.hold = true
                    origin = p
                    spot.drag = false
                    spot.velocity = Offset.Zero
                    spot.wake(opacityTarget = behavior.hover, contactTarget = 1f, contactMs = 95)
                }
                if (cursor.changedToUpIgnoreConsumed() || event.type == PointerEventType.Exit || !inside && (hover || spot.hold)) {
                    if (!inside || event.type == PointerEventType.Exit || !mouse) hover = false
                    if (spot.hold) spot.wake(contactTarget = 0f, contactMs = 190)
                    spot.hold = false
                    spot.drag = false
                    active = null
                    spot.wake(opacityTarget = if (hover || hasFocus) behavior.hover else 0f)
                    spot.invalidateDraw()
                } else if (spot.hold || hover) {
                    if (spot.hold && (p-origin).getDistance() > viewConfiguration.touchSlop) spot.drag = true
                    val dt = cursor.uptimeMillis - previous
                    if (dt in 1L..70L) spot.velocity = (p - last) * (12f / dt)
                    spot.point = p
                    last = p
                    previous = cursor.uptimeMillis
                    if (spot.opacity > .002f) spot.invalidateDraw()
                }
                // Do not consume events. Scroll, seek, press and accessibility remain with the actual control.
            }
        }
    }.drawWithCache {
        val w = size.width.coerceAtLeast(1f)
        val h = size.height.coerceAtLeast(1f)
        val unit = density
        val radius = (max(w,h) * (if (light) .64f else .50f) * spec.ambientRadiusScale)
            .coerceIn(100f*unit, (if (light) 440f else 380f)*unit)
        val lens = (min(w,h) * if (light) .78f else .54f).coerceIn(30f*unit,(if (light) 148f else 100f)*unit)
        val rim = (min(w,h) * if (light) 1.04f else .90f).coerceIn(74f*unit,260f*unit)
        val thickness = max(1f, (if (spec.formFactor == OpticsFormFactor.Tv) 1.75f else 1.4f) * unit)
        val outline = shape.createOutline(size,layoutDirection,this)
        val path = Path().apply { addOutline(outline) }.asAndroidPath()
        val ink = Paint(Paint.ANTI_ALIAS_FLAG)
        val matrix = Matrix()
        // Allocate the three gradients only for a control that is actually touched or focused.
        val shaders by lazy(LazyThreadSafetyMode.NONE) {
            listOf("transmission","lensCore","rim").map { mode.getValue(it).radial() }
        }
        fun beam(canvas: android.graphics.Canvas, idx: Int, x: Float, y: Float, rx: Float, ry: Float, alpha: Float, edge: Boolean = false) {
            matrix.setScale(rx,ry)
            matrix.postTranslate(x,y)
            val shader = shaders[idx]
            shader.setLocalMatrix(matrix)
            ink.shader = shader
            ink.style = if (edge) Paint.Style.STROKE else Paint.Style.FILL
            ink.strokeWidth = thickness
            ink.alpha = (alpha * 255f).toInt().coerceIn(0,255)
            canvas.drawPath(path,ink)
        }
        onDrawWithContent {
            drawContent()
            if (spot.drawTick == 0 && spot.opacity <= .002f) return@onDrawWithContent
            val focusBoost = if (hasFocus && !spot.hold && spot.point == Offset.Unspecified) spec.focusSpotlight else 1f
            val foldSoften = 1f - spec.creaseAttenuation * 0.22f
            val power = (spot.opacity * profile.gain * spec.specularGain * focusBoost * foldSoften).coerceIn(0f, 1.35f)
            if (power <= .002f) return@onDrawWithContent
            val sweep = spot.focusSweep
            val defaultPoint = if (spec.formFactor == OpticsFormFactor.Tv)
                Offset(w * (.22f + .22f * sweep), h * (.22f + .08f * sweep))
            else Offset(w * .38f, h * .28f)
            val p = spot.point.takeIf { it.isSpecified } ?: defaultPoint
            val dx = p.x*2f/w - 1f
            val dy = p.y*2f/h - 1f
            val ci = .65f / sqrt(.4225f + dx*dx + dy*dy)
            val ct = sqrt(max(.01f,1f - (1f-ci*ci)/2.3104f))
            val bend = min(10f,(1f-ci/ct)*34f*behavior.bend * if (spot.drag) .72f else if (spot.hold) .86f else 1f) * unit
            val specular = opticsFresnel(ci)
            val press = spot.contact
            val r = radius * (if (spot.drag) 1.08f else 1f - .08f*press)
            val core = lens * (1f - .18f * press)
            val shift = (1f + 7f * specular)*unit
            val trail = spot.velocity.x.coerceIn(-unit*10,unit*10)
            val canvas = drawContext.canvas.nativeCanvas
            beam(canvas,0,p.x-dx*bend-trail,p.y-dy*bend,r,r*if (light) .94f else .86f,min(1f, power))
            beam(canvas,1,p.x,p.y,core*1.12f,core*.88f,min(1f, power*(.68f+behavior.ripple*press)))
            beam(canvas,2,p.x+dx*shift,p.y+dy*shift,rim,rim,min(1f, power*spec.rimGain*min(1f,.56f+2.95f*specular+.12f*press)),true)
        }
    }
}
