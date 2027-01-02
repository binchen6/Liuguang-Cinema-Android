package cn.liuguang.cinema

import androidx.compose.animation.core.Spring
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import cn.liuguang.cinema.data.Film
import cn.liuguang.cinema.ui.CoverAnchor
import cn.liuguang.cinema.ui.CoverJourney
import cn.liuguang.cinema.ui.MenuOrigin
import cn.liuguang.cinema.ui.MenuOutline
import cn.liuguang.cinema.ui.SharedArtworkKey
import cn.liuguang.cinema.ui.TV_FOCUS_SCALE_TARGET
import cn.liuguang.cinema.ui.TransitionStyle
import cn.liuguang.cinema.ui.cardParentRecedeDepth
import cn.liuguang.cinema.ui.coverFlight
import cn.liuguang.cinema.ui.drawerMergedOffset
import cn.liuguang.cinema.ui.effectAlpha
import cn.liuguang.cinema.ui.effectSpring
import cn.liuguang.cinema.ui.emphasisSpring
import cn.liuguang.cinema.ui.headerForegroundColor
import cn.liuguang.cinema.ui.headerLerpFraction
import cn.liuguang.cinema.ui.parentRecedeDepth
import cn.liuguang.cinema.ui.parentRecedeScale
import cn.liuguang.cinema.ui.shouldSkipGlassChipBase
import cn.liuguang.cinema.ui.spatialSpring
import cn.liuguang.cinema.ui.tvFocusScaleSpring
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class MotionPhysicsTest {
    private fun assertValidOutline(outline: Outline) {
        assertTrue(outline.bounds.left.isFinite())
        assertTrue(outline.bounds.width >= 0f && outline.bounds.height >= 0f)
        when (outline) {
            is Outline.Rounded -> {
                val rr = outline.roundRect
                assertTrue(rr.width >= 0f && rr.height >= 0f)
                assertTrue(rr.topLeftCornerRadius.x >= 0f && rr.topLeftCornerRadius.y >= 0f)
                assertTrue(rr.bottomRightCornerRadius.x >= 0f)
            }
            else -> Unit
        }
    }

    @Test fun menuOriginAndOutlineSurviveElasticOvershoot() {
        val origins = listOf(
            MenuOrigin(Screen.Mine, Screen.Settings, Rect(.08f, .72f, .92f, .80f), 14f, TransitionStyle.Menu),
            MenuOrigin(Screen.Home, Screen.Detail, Rect(.06f, .22f, .44f, .58f), 22f, TransitionStyle.Card),
            MenuOrigin(Screen.Home, Screen.Search, Rect(.10f, .06f, .82f, .11f), 24f, TransitionStyle.Pill)
        )
        val size = Size(1080f, 2400f)
        val density = Density(1f)
        val progressSamples = listOf(-0.6f, -0.05f, 0f, .5f, 1f, 1.05f, 1.8f)
        for (origin in origins) for (p in progressSamples) {
            val frame = origin.frame(size, p)
            assertTrue("width at $p", frame.width >= 0f)
            assertTrue("height at $p", frame.height >= 0f)
            assertTrue(frame.right >= frame.left && frame.bottom >= frame.top)
            val corner = origin.cornerAt(p)
            assertTrue("corner at $p = $corner", corner >= 0f && corner.isFinite())
            val scale = origin.contentScale(size, p)
            assertValidOutline(MenuOutline(frame, corner, scale).createOutline(size, LayoutDirection.Ltr, density))
        }
        // Degenerate direct inputs never invert rect or produce negative corner radii.
        assertValidOutline(
            MenuOutline(Rect(40f, 30f, 5f, 2f), -12f, -1f)
                .createOutline(size, LayoutDirection.Ltr, density)
        )
        assertEquals(0f, effectAlpha(-0.05f), 0f)
        assertEquals(1f, effectAlpha(1.05f), 0f)
        assertEquals(0f, effectAlpha(Float.NaN), 0f)
    }

    @Test fun coverJourneyArmIsIdempotentAndRollsBackUnpushedFlights() {
        val film = Film("s", "1", "物理封面")
        val key = SharedArtworkKey(film.identity, "home", false)
        val anchor = CoverAnchor(film, key)
        val journey = CoverJourney()
        journey.updateDepth(1)

        journey.arm(anchor)
        assertSame(anchor, journey.top)
        assertTrue(journey.opening)
        assertEquals(1, journey.frameCount)
        val serial = journey.armSerial

        journey.arm(anchor)
        assertEquals("idempotent arm never duplicates top frame", 1, journey.frameCount)
        assertEquals("idempotent re-arm keeps arm serial stable", serial, journey.armSerial)
        assertEquals(1, anchor.fromDepth)

        // Real push confirmed by depth advance: rollback must never tear down a live detail frame.
        journey.updateDepth(2)
        assertTrue(journey.attached)
        journey.rollbackArm(anchor)
        assertSame(anchor, journey.top)
        assertEquals(1, journey.frameCount)

        // Unpushed ghost arm rolls back cleanly and resets opening/flying locks.
        val ghostJourney = CoverJourney()
        ghostJourney.updateDepth(1)
        ghostJourney.arm(anchor)
        assertTrue(ghostJourney.opening)
        ghostJourney.rollbackArm(anchor)
        assertNull(ghostJourney.top)
        assertEquals(0, ghostJourney.frameCount)
        assertFalse(ghostJourney.opening)
        assertFalse(ghostJourney.flying)
        // Repeated rollback is a safe no-op.
        ghostJourney.rollbackArm(anchor)
        assertNull(ghostJourney.top)

        ghostJourney.arm(anchor)
        ghostJourney.flying = true
        ghostJourney.rollbackArm(anchor)
        assertFalse(ghostJourney.flying)
        assertFalse(ghostJourney.opening)
        assertEquals(0, ghostJourney.frameCount)
    }

    @Test fun springTokensAndParentRecedeAreSymmetrical() {
        assertTrue(spatialSpring.dampingRatio < 1f)
        assertTrue(spatialSpring.dampingRatio > .5f)
        assertEquals(420f, spatialSpring.stiffness, 0.01f)
        assertEquals(.88f, emphasisSpring.dampingRatio, 0.001f)
        assertEquals(Spring.DampingRatioNoBouncy, effectSpring.dampingRatio, 0f)
        assertEquals(Spring.DampingRatioNoBouncy, coverFlight.dampingRatio, 0f)
        assertEquals(400f, coverFlight.stiffness, 0.01f)

        for (style in listOf(null, TransitionStyle.Menu, TransitionStyle.Pill, TransitionStyle.Card)) {
            val depth = if (style == TransitionStyle.Card) cardParentRecedeDepth else parentRecedeDepth
            assertEquals(1f, parentRecedeScale(0f, style), 1e-6f)
            assertEquals(depth, parentRecedeScale(1f, style), 1e-5f)
            var prev = parentRecedeScale(0f, style)
            for (step in 1..200) {
                val p = step / 200f
                val value = parentRecedeScale(p, style)
                assertTrue(value <= prev + 1e-6f)
                assertTrue(value in depth..1.0001f)
                // Push curve f(p) and reverse pop curve f(1-p) mirror around their midpoint.
                val mirrored = parentRecedeScale(p, style) + parentRecedeScale(1f - p, style)
                assertEquals(1f + depth, mirrored, 1e-5f)
                prev = value
            }
        }
        // Symmetric mid-flight reversal point maps to the same recede state in both directions.
        assertEquals(parentRecedeScale(.5f), parentRecedeScale(1f - .5f), 0f)
    }

    @Test fun drawerDragAndSpringOffsetMergeWithoutFirstFrameJump() {
        val extent = 800f
        for (wide in listOf(false, true)) {
            val releaseDrag = 140f
            assertEquals(releaseDrag, drawerMergedOffset(1f, releaseDrag, extent, wide), 0f)
            assertEquals(320f, drawerMergedOffset(1f, 320f, extent, wide), 0f)

            // Fling dismiss: drag stays at finger release position for the first exit frame,
            // then close spring travel adds smoothly without re-adding drag or snapping to zero.
            var prev = drawerMergedOffset(1f, releaseDrag, extent, wide)
            assertEquals(releaseDrag, prev, 0f)
            for (step in 1..80) {
                val open = 1f - step / 80f
                val value = drawerMergedOffset(open, releaseDrag, extent, wide)
                assertTrue("monotonic exit", value + 1e-3f >= prev)
                assertTrue("no jump at step $step", value - prev <= extent * .02f)
                prev = value
            }

            // Mid-close reopen: openProgress reverses from .35 back to 1 while drag glides back
            // with it; every frame delta stays bounded and continuous.
            var open = .35f
            var drag = 90f
            var lastOffset = drawerMergedOffset(open, drag, extent, wide)
            val stepDelta = (1f - open) / 60f
            val stepDrag = drag / 60f
            repeat(60) {
                open += stepDelta
                drag -= stepDrag
                val next = drawerMergedOffset(open, drag, extent, wide)
                val expectedMax = extent * .6f * abs(stepDelta) + abs(stepDrag) + 1e-3f
                assertTrue(abs(next - lastOffset) <= expectedMax)
                lastOffset = next
            }
            assertEquals(0f, lastOffset, 1e-2f)

            // Non-finite or negative inputs stay safe and finite.
            val fallback = drawerMergedOffset(Float.NaN, -25f, extent, wide)
            assertTrue(fallback.isFinite() && fallback >= 0f)
        }
    }

    @Test fun tvFocusScaleSpringIsCriticallyDampedFastAndOvershootFree() {
        assertEquals(Spring.DampingRatioNoBouncy, tvFocusScaleSpring.dampingRatio, 0f)
        assertEquals(820f, tvFocusScaleSpring.stiffness, 0f)
        assertEquals(1.028f, TV_FOCUS_SCALE_TARGET, 1e-6f)

        val mass = 1.0
        val k = tvFocusScaleSpring.stiffness.toDouble()
        val c = 2.0 * tvFocusScaleSpring.dampingRatio.toDouble() * kotlin.math.sqrt(k / mass)
        val dt = 0.00025
        var x = 1.0
        var v = 0.0
        var prev = x
        var reach90Time = -1.0
        val target = TV_FOCUS_SCALE_TARGET.toDouble()
        val delta90 = 1.0 + (target - 1.0) * .9
        repeat(2000) { step ->
            val accel = (-k * (x - target) - c * v) / mass
            v += accel * dt
            x += v * dt
            assertTrue("monotonic growth at step $step", x + 1e-6 >= prev)
            assertTrue("no overshoot at step $step: $x", x <= target + 1e-5)
            prev = x
            if (reach90Time < 0.0 && x >= delta90) reach90Time = (step + 1) * dt
        }
        assertTrue("reaches 90% quickly, took $reach90Time s", reach90Time in 0.0..0.18)
        assertEquals(target, x, 0.0002)
    }

    @Test fun headerForegroundColorLerpsContinuouslyWithoutThresholdJump() {
        val overPoster = Color(0xFFFFF9F2)
        val onSurface = Color(0xFF08151D)
        assertEquals(overPoster, headerForegroundColor(0f, onSurface, overPoster))
        assertEquals(onSurface, headerForegroundColor(1f, onSurface, overPoster))

        var prev = headerForegroundColor(0f, onSurface, overPoster)
        var maxStep = 0f
        for (i in 1..1000) {
            val amount = i / 1000f
            val next = headerForegroundColor(amount, onSurface, overPoster)
            val stepDelta = maxOf(abs(next.red - prev.red), abs(next.green - prev.green),
                abs(next.blue - prev.blue), abs(next.alpha - prev.alpha))
            maxStep = maxOf(maxStep, stepDelta)
            prev = next
        }
        assertTrue("foreground color step delta $maxStep must stay smooth", maxStep < 0.005f)

        val below = headerForegroundColor(.549f, onSurface, overPoster)
        val above = headerForegroundColor(.551f, onSurface, overPoster)
        val around55 = maxOf(abs(above.red - below.red), abs(above.green - below.green), abs(above.blue - below.blue))
        assertTrue("no hard color jump around .55: $around55", around55 < .01f)

        assertEquals(0f, headerLerpFraction(Float.NaN), 0f)
        assertEquals(overPoster, headerForegroundColor(Float.NaN, onSurface, overPoster))
        assertEquals(overPoster, headerForegroundColor(-.2f, onSurface, overPoster))
        assertEquals(onSurface, headerForegroundColor(1.4f, onSurface, overPoster))
    }

    @Test fun glassOpticsSkipsRedundantBaseOnlyForOpaqueTintWithExternalBase() {
        val solid = Color(0xFF123456)
        assertTrue(shouldSkipGlassChipBase(solid, externalBase = true))
        assertFalse("without an external base glass must still paint chipBase",
            shouldSkipGlassChipBase(solid, externalBase = false))
        assertTrue(shouldSkipGlassChipBase(Color(0xFD123456), externalBase = true))
        assertFalse(shouldSkipGlassChipBase(Color(0xFC123456), externalBase = true))
        assertFalse(shouldSkipGlassChipBase(solid.copy(alpha = .65f), externalBase = true))
        assertFalse(shouldSkipGlassChipBase(Color.Unspecified, externalBase = true))
    }
}
