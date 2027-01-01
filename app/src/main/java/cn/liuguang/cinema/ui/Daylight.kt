package cn.liuguang.cinema.ui

import androidx.core.graphics.toColorInt

import android.content.Context
import android.graphics.Matrix
import android.graphics.RadialGradient
import android.graphics.Shader
import android.hardware.*
import android.view.Surface
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import cn.liuguang.cinema.data.objects
import org.json.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.*

/** Positions and elliptical radii use the desktop view-relative coordinates.
 * The gradient shaders are built once per viewport. Gravity only moves the incident highlight. */
internal class Daylight(source: JSONObject, val name: String) {
    val summer = name.startsWith("summer")
    val light = name.endsWith("Light")
    private val ambient = source.getJSONObject("ambient")
    private val colors = source.getJSONObject("colors")
    private fun JSONObject.color(key: String) = Color(getString(key).toColorInt())
    private fun JSONObject.point(key: String) = getJSONArray(key).let { Offset(it.getDouble(0).toFloat(),it.getDouble(1).toFloat()) }
    private fun JSONObject.stops(key: String) = objects(key).map { it.getDouble("offset").toFloat() to it.color("color") }.toTypedArray()
    private class Glow(row: JSONObject, val center: Offset, val origin: Offset, val radius: Offset) {
        val colors = row.objects("stops").map { it.getString("color").toColorInt() }.toIntArray()
        val stops = row.objects("stops").map { it.getDouble("offset").toFloat() }.toFloatArray()
    }
    private val glows = ambient.objects("glows").map { Glow(it,it.point("center"),it.point("origin"),it.point("radius")) }
    private val start = ambient.point("start")
    private val end = ambient.point("end")
    private val key = ambient.color("solarKey")
    private val mid = ambient.color("solarMid")
    private val sky = source.stops("canvasGradient")
    val canvasTop: Color get() = sky.first().second
    val canvasBottom: Color get() = sky.last().second
    fun surfaceAt(fraction: Float): Color {
        val position = fraction.coerceIn(sky.first().first, sky.last().first)
        var previous = sky.first()
        for (index in 1 until sky.size) {
            val next = sky[index]
            if (position <= next.first) {
                val span = next.first - previous.first
                val t = if (span <= 0f) 0f else ((position - previous.first) / span).coerceIn(0f, 1f)
                return lerp(previous.second, next.second, t)
            }
            previous = next
        }
        return sky.last().second
    }
    val unifiedHeaderSurface: Color get() = surfaceAt(.08f)
    val edge = Brush.linearGradient(*ambient.stops("edge"))
    val inner = Brush.verticalGradient(*ambient.stops("inner"))
    val chip = Brush.verticalGradient(*ambient.stops("chip"))
    val caustic = Brush.horizontalGradient(*ambient.stops("caustic"))
    val rail = ambient.color("rail")
    val choice = colors.color("NavChipSelectedBackground")
    val onChoice = colors.color("NavChipSelectedForeground")
    val indicator = colors.color("SelectionIndicator")
    val link = colors.color("Link")
    val mark = if (summer) link else colors.color("ActionRed")
    val tint = if (summer) Color(0xff5cbcf0) else Color(0xffffcca0)
    val action = if (summer) colors.color("AccentFill") else pearl
    val onAction = if (summer) colors.color("AccentInk") else ink
    // A video can be almost white or almost black. Lift the desktop indicator on
    // the dark transport strip without applying a colour filter to the picture.
    val lightTrack = if (summer) lerp(choice, Color.White, if (light) .37f else .14f)
        else lerp(indicator, Color.White, if (light) .27f else .17f)
    val brightTrack = lerp(lightTrack, pearl, .38f)
    val cinemaFill = lerp(ink, if (summer) choice else tint, if (light) .15f else .08f).copy(.76f)
    val skyTop = when (name) {
        "summerNight" -> Color(0xff101e37)
        "summerLight" -> Color(0xff14294b)
        "classicLight" -> Color(0xff1e262b)
        else -> Color(0xff0e141f)
    }
    val incident = when (name) {
        "classicLight" -> listOf(Color(0x80fffae8),Color(0x1bffe0b1))
        "classicDark" -> listOf(Color(0x20a5c8ff),Color(0x0c759ae1))
        "summerLight" -> listOf(Color(0x76ffffff),Color(0x1a7bceff))
        else -> listOf(Color(0x248bbeff),Color(0x113ecec5))
    }
    val landing = when(name) { "summerLight" -> "solstice"; "summerNight" -> "aurora"; else -> "theatre" }
    private val brushCache = HashMap<Size, List<Brush>>()

    fun brushes(size: Size): List<Brush> {
        synchronized(brushCache) { brushCache[size]?.let { return it } }
        fun Offset.at() = Offset(x*size.width,y*size.height)
        val built = listOf(Brush.linearGradient(*sky,start = start.at(),end = end.at()),
            Brush.linearGradient(0f to key,.42f to mid,.86f to mid.copy(0f),end = Offset(size.width*.88f,size.height))) +
            glows.map { g ->
                val origin = ((g.center + g.origin) * .5f).at()
                val r = g.radius.at()
                val shader = RadialGradient(0f,0f,1f,g.colors,g.stops,Shader.TileMode.CLAMP)
                shader.setLocalMatrix(Matrix().apply { setScale(r.x,r.y); postTranslate(origin.x,origin.y) })
                ShaderBrush(shader)
            }
        synchronized(brushCache) { return brushCache.getOrPut(size) { built } }
    }

    companion object {
        private val instances = HashMap<String, Daylight>()
        private val ambientCache = object : LinkedHashMap<String, ImageBitmap>(8, .75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>) = size > 4
        }
        @Synchronized fun forTheme(source: JSONObject, name: String): Daylight =
            instances.getOrPut(name) { Daylight(source, name) }
    }

    fun cachedAmbientBitmap(width: Int, height: Int): ImageBitmap {
        val key = "$name:$width:$height"
        synchronized(ambientCache) { ambientCache[key]?.let { return it } }
        val bitmap = ambientBitmap(width, height)
        synchronized(ambientCache) { ambientCache[key] = bitmap }
        return bitmap
    }

    /** Bake the multi-layer ambient canvas once at quarter resolution. Drawing it costs
     * a single bilinear texture blit instead of five full-screen shader fills per frame. */
    fun ambientBitmap(width: Int, height: Int): ImageBitmap {
        val w = (width / 4).coerceAtLeast(1)
        val h = (height / 4).coerceAtLeast(1)
        val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        c.scale(w.toFloat() / width.toFloat(), h.toFloat() / height.toFloat())
        val paint = android.graphics.Paint(android.graphics.Paint.DITHER_FLAG)
        val fw = width.toFloat()
        val fh = height.toFloat()
        val sx = start.x * fw
        val sy = start.y * fh
        val ex = end.x * fw
        val ey = end.y * fh
        paint.shader = android.graphics.LinearGradient(sx, sy, ex, ey,
            sky.map { it.second.toArgb() }.toIntArray(), sky.map { it.first }.toFloatArray(), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, fw, fh, paint)
        paint.shader = android.graphics.LinearGradient(0f, 0f, fw * .88f, fh,
            intArrayOf(key.toArgb(), mid.toArgb(), mid.copy(0f).toArgb()),
            floatArrayOf(0f, .42f, .86f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, fw, fh, paint)
        for (g in glows) {
            val ox = ((g.center.x + g.origin.x) * .5f) * fw
            val oy = ((g.center.y + g.origin.y) * .5f) * fh
            val rx = g.radius.x * fw
            val ry = g.radius.y * fh
            val rg = android.graphics.RadialGradient(0f, 0f, 1f, g.colors, g.stops, Shader.TileMode.CLAMP)
            rg.setLocalMatrix(Matrix().apply { setScale(rx, ry); postTranslate(ox, oy) })
            paint.shader = rg
            c.drawRect(0f, 0f, fw, fh, paint)
        }
        paint.shader = null
        return bmp.asImageBitmap()
    }
}

internal val LocalDaylight = staticCompositionLocalOf<Daylight> { error("No palette selected") }
internal val LocalTilt = staticCompositionLocalOf<State<Offset>> { mutableStateOf(Offset.Zero) }

/** Reject acceleration spikes. Rebase after a rotation or resume so a resting phone stays still. */
internal class TiltFilter(private val damping: Float = 8f) {
    private var baseline: Offset? = null
    private var filtered = Offset.Zero
    private var orientation = -1
    private var stamp = 0L
    fun update(x: Float, y: Float, z: Float, rotation: Int, nanos: Long): Offset? {
        val magnitude = sqrt(x*x + y*y + z*z)
        if (magnitude !in 7.5f..12f || nanos <= stamp) return null
        val sample = when (rotation) {
            Surface.ROTATION_90 -> Offset(y,x)
            Surface.ROTATION_180 -> Offset(-x,y)
            Surface.ROTATION_270 -> Offset(-y,-x)
            else -> Offset(x,-y)
        } / magnitude
        if (rotation != orientation || baseline == null || nanos-stamp > 1_500_000_000L) {
            orientation = rotation
            baseline = sample
            filtered = Offset.Zero
            stamp = nanos
            return Offset.Zero
        }
        val dt = (nanos-stamp)/1_000_000_000f
        stamp = nanos
        val target = (sample - checkNotNull(baseline)) * 2.25f
        val limited = Offset(target.x.coerceIn(-1f,1f),target.y.coerceIn(-1f,1f))
        filtered += (limited-filtered) * (1f - exp(-dt * damping.coerceIn(2f, 14f)))
        return filtered
    }
}

@Composable internal fun rememberTilt(active: Boolean, damping: Float = 8f): State<Offset> {
    val context = LocalContext.current
    val view = LocalView.current
    val windowFocused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    val manager = remember(context) { context.getSystemService(Context.SENSOR_SERVICE) as SensorManager }
    val tilt = remember { mutableStateOf(Offset.Zero) }
    val engaged = active && windowFocused
    LifecycleResumeEffect(engaged, damping, manager, view) {
        val filter = TiltFilter(damping)
        val sensor = if (engaged) manager.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) else null
        val listener = object : SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            override fun onSensorChanged(event: SensorEvent) {
                if (event.values.size < 3 || !view.isShown) return
                val v = event.values
                val sample = filter.update(v[0],v[1],v[2],view.display?.rotation ?: 0,event.timestamp) ?: return
                if ((sample-tilt.value).getDistanceSquared() >= .0016f || sample == Offset.Zero) tilt.value = sample
            }
        }
        if (sensor != null) manager.registerListener(listener,sensor,66_667)
        onPauseOrDispose {
            manager.unregisterListener(listener)
            tilt.value = Offset.Zero
        }
    }
    return tilt
}

@Composable internal fun BoxScope.DaylightCanvas(contrast: Boolean, moving: Boolean) {
    if (contrast) return
    val light = LocalDaylight.current
    val tilt = LocalTilt.current
    val spec = LocalOpticsSpec.current
    val fold = LocalFoldOptics.current
    var canvasPx by remember { mutableStateOf(IntSize.Zero) }
    val ambient by produceState<ImageBitmap?>(null, light, canvasPx.width, canvasPx.height) {
        if (canvasPx.width > 0 && canvasPx.height > 0 && spec.formFactor != OpticsFormFactor.Tv) {
            value = withContext(Dispatchers.Default) { light.cachedAmbientBitmap(canvasPx.width, canvasPx.height) }
        }
    }
    Box(Modifier.matchParentSize().onSizeChanged { if (it.width > 0 && it.height > 0) canvasPx = it }
        .drawWithCache {
        onDrawBehind {
            val img = ambient
            if (spec.formFactor == OpticsFormFactor.Tv) drawRect(light.canvasBottom)
            else if (img != null) drawImage(img, dstSize = IntSize(size.width.toInt().coerceAtLeast(1), size.height.toInt().coerceAtLeast(1)))
            else drawRect(light.canvasBottom)
            if (fold.present && size.minDimension > 0f) {
                val creasePx = fold.creaseCenterDp.toPx()
                val band = (if (fold.halfOpened) 46.dp else 28.dp).toPx()
                val shadowAlpha = (if (light.light) .11f else .22f) * (if (fold.halfOpened) 1.25f else .75f)
                val sheenAlpha = if (light.light) .18f else .09f
                val seam = listOf(
                    0f to Color.Transparent,
                    .34f to light.tint.copy(alpha = sheenAlpha),
                    .50f to ink.copy(alpha = shadowAlpha),
                    .66f to light.tint.copy(alpha = sheenAlpha * .85f),
                    1f to Color.Transparent
                )
                if (fold.vertical && creasePx in 1f..(size.width - 1f)) {
                    drawRect(
                        Brush.horizontalGradient(*seam.toTypedArray(), startX = creasePx - band, endX = creasePx + band),
                        topLeft = Offset(creasePx - band, 0f),
                        size = Size(band * 2f, size.height)
                    )
                } else if (!fold.vertical && creasePx in 1f..(size.height - 1f)) {
                    drawRect(
                        Brush.verticalGradient(*seam.toTypedArray(), startY = creasePx - band, endY = creasePx + band),
                        topLeft = Offset(0f, creasePx - band),
                        size = Size(size.width, band * 2f)
                    )
                }
            }
        }
    })
    if (moving && spec.tiltGain > 0f) Box(Modifier.matchParentSize().graphicsLayer().drawWithCache {
        val radius = (size.minDimension * .52f * spec.ambientRadiusScale).coerceIn(180.dp.toPx(), 740.dp.toPx())
        val brush = Brush.radialGradient(0f to light.incident[0], .46f to light.incident[1],
            1f to light.incident[1].copy(0f),center = Offset(radius,radius),radius = radius)
        onDrawBehind {
            val angle = tilt.value
            if (angle.getDistanceSquared() > .0001f) {
                val x = size.width * (.48f - .40f * angle.x * spec.tiltGain)
                val y = size.height * (.57f - .36f * angle.y * spec.tiltGain)
                val strength = min(1f, angle.getDistance() * 1.5f * spec.tiltGain)
                withTransform({
                    translate(x-radius,y-radius)
                    scale(1.12f,1f,Offset(radius,radius))
                }) { drawRect(brush,size = Size(radius*2,radius*2),alpha = strength) }
            }
        }
    })
}
