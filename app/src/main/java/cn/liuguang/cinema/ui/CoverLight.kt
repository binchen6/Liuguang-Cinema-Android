package cn.liuguang.cinema.ui

import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter

/** A local dusk silhouette for the first draw of a remote poster. No extra image request or animation. */
internal class CoverLight(day: Daylight, seed: Int) : Painter() {
    override val intrinsicSize = Size.Unspecified
    private val horizon = lerp(day.lightTrack, day.tint, Math.floorMod(seed, 11) / 14f)
    private val sky = Brush.verticalGradient(listOf(day.skyTop, lerp(day.skyTop,horizon,.68f),ink))
    private val slope = Math.floorMod(seed, 5) * .04f
    private val sun = .73f - slope
    private val rim = day.brightTrack
    private var cachedSize = Size.Unspecified
    private var cachedGlow = Offset.Zero
    private var cachedRadius = 0f
    private var cachedRadial: Brush? = null
    private val cachedRidges = Array(3) { Path() }
    override fun DrawScope.onDraw() {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return
        if (size != cachedSize) {
            cachedSize = size
            cachedGlow = Offset(w * sun, h * (.38f + slope * .5f))
            cachedRadius = size.minDimension * .084f
            cachedRadial = Brush.radialGradient(listOf(rim.copy(.48f), Color.Transparent), cachedGlow, cachedRadius * 5f)
            repeat(3) { layer ->
                val y = h * (.46f + layer * .14f)
                val shift = if (layer == 1) .26f + slope else -.1f + slope
                cachedRidges[layer].apply {
                    reset()
                    moveTo(0f, y)
                    cubicTo(w * .25f, y - h * .29f, w * (.63f + shift), y + h * .44f, w, y - h * .11f)
                    lineTo(w, h)
                    lineTo(0f, h)
                    close()
                }
            }
        }
        drawRect(sky)
        cachedRadial?.let { drawCircle(it, cachedRadius * 5f, cachedGlow) }
        drawCircle(pearl.copy(.78f), cachedRadius, cachedGlow)
        repeat(3) { layer ->
            drawPath(cachedRidges[layer], ink.copy(.34f + layer * .22f))
        }
    }
}
