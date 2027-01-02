package cn.liuguang.cinema

import androidx.compose.ui.geometry.Offset
import cn.liuguang.cinema.ui.GestureExclusionBand
import cn.liuguang.cinema.ui.GestureGuard
import cn.liuguang.cinema.ui.MovieDragMode
import cn.liuguang.cinema.ui.MovieDragSession
import cn.liuguang.cinema.ui.RailGestureTracker
import cn.liuguang.cinema.ui.classifyMovieDrag
import cn.liuguang.cinema.ui.movieExclusionBands
import cn.liuguang.cinema.ui.movieGestureDirection
import cn.liuguang.cinema.ui.movieSeekSpanMs
import cn.liuguang.cinema.ui.movieSeekTargetMs
import org.junit.Assert.*
import org.junit.Test

class MovieGestureDirectionTest {
    private val width = 2400
    private val height = 1080
    private val guard = GestureGuard(120, 96, 160, 160)
    private val edgeGuard = GestureGuard(60, 60, 72, 72)
    private val slop = 18f

    private fun direction(origin: Offset, totalDrag: Offset, adjust: Boolean = true,
                          bands: GestureGuard? = edgeGuard, touchSlop: Float = slop, seekable: Boolean = true) =
        movieGestureDirection(totalDrag, origin, width, height, adjust, bands, touchSlop, seekable)

    @Test fun diagonalStartAccumulatesAndLocksSeekOnlyWithDominantAxis() {
        // Frame-by-frame single-delta latching used to lock prematurely or stay stuck.
        assertEquals(MovieDragMode.Pending,
            classifyMovieDrag(Offset(6f, 8f), Offset(500f, 500f), width, height, slop, true, true, edgeGuard))
        // dx=14, dy=11: past slop horizontally but no 1.35x axis advantage -> still Pending.
        assertEquals(MovieDragMode.Pending,
            classifyMovieDrag(Offset(14f, 11f), Offset(500f, 500f), width, height, slop, true, true, edgeGuard))
        // Accumulated dx=34, dy=11 -> dominant horizontal seek.
        assertEquals(MovieDragMode.HorizontalSeek,
            classifyMovieDrag(Offset(34f, 11f), Offset(500f, 500f), width, height, slop, true, true, edgeGuard))

        // Stateful session: Pending never consumes/locks, then cumulative motion locks once (mutex).
        val session = MovieDragSession()
        session.start(Offset(500f, 500f), positionMs = 40_000L, duration = 600_000L, canSeek = true)
        assertEquals(MovieDragMode.Pending, session.advance(Offset(4f, 9f), width, height, slop, true, edgeGuard))
        assertEquals(MovieDragMode.Pending, session.advance(Offset(8f, 4f), width, height, slop, true, edgeGuard))
        assertEquals(MovieDragMode.Pending, session.mode)
        assertEquals(MovieDragMode.HorizontalSeek,
            session.advance(Offset(20f, 0f), width, height, slop, true, edgeGuard))
        assertEquals(1, movieGestureDirection(Offset(20f, 0f), Offset(500f, 500f), width, height, true, edgeGuard, 20f))
        // Once locked, opposite/vertical motion never flips into another mode.
        assertEquals(MovieDragMode.HorizontalSeek,
            session.advance(Offset(-2f, 80f), width, height, slop, true, edgeGuard))
    }

    @Test fun adjustFalseNeverLocksMinusOneAndLaterHorizontalStillSeeks() {
        // Pure single-shot classification returns Pending (0), never -1, for vertical when adjust=false.
        assertEquals(MovieDragMode.Pending,
            classifyMovieDrag(Offset(2f, -90f), Offset(400f, 500f), width, height, slop, false, true, guard))
        assertEquals(0, direction(Offset(400f, 500f), Offset(2f, -90f), adjust = false))

        val session = MovieDragSession()
        session.start(Offset(400f, 500f), positionMs = 10_000L, duration = 120_000L, canSeek = true)
        assertEquals(MovieDragMode.Pending,
            session.advance(Offset(0f, -80f), width, height, slop, adjust = false, guard))
        assertNotEquals(MovieDragMode.IgnoredEdge, session.mode)
        assertNull(session.previewMs)
        assertEquals(MovieDragMode.HorizontalSeek,
            session.advance(Offset(60f, 85f), width, height, slop, adjust = false, guard))
        assertNotNull(session.previewMs)
    }

    @Test fun landscapeEdgeHotZonesAreIgnoredWhileInteriorSeekWorks() {
        assertEquals(MovieDragMode.IgnoredEdge,
            classifyMovieDrag(Offset(80f, 2f), Offset(20f, 500f), width, height, slop, true, true, edgeGuard))
        assertEquals(MovieDragMode.IgnoredEdge,
            classifyMovieDrag(Offset(-80f, 2f), Offset(width - 20f, 500f), width, height, slop, true, true, edgeGuard))
        assertEquals(-1, direction(Offset(71f, 500f), Offset(80f, 2f)))
        // Inclusive boundary: exactly at guard edge is allowed.
        assertEquals(MovieDragMode.HorizontalSeek,
            classifyMovieDrag(Offset(80f, 2f), Offset(72f, 500f), width, height, slop, true, true, edgeGuard))
        assertEquals(MovieDragMode.HorizontalSeek,
            classifyMovieDrag(Offset(80f, 2f), Offset(width - 72f, 500f), width, height, slop, true, true, edgeGuard))
        assertEquals(1, direction(Offset(800f, 500f), Offset(60f, 4f)))

        // Top/bottom system bars still win vertical gestures for brightness/volume.
        assertEquals(MovieDragMode.IgnoredEdge,
            classifyMovieDrag(Offset(0f, -60f), Offset(1200f, 40f), width, height, slop, true, true, guard))
        assertEquals(2, direction(Offset(400f, 500f), Offset(0f, -40f), bands = guard))
        assertEquals(3, direction(Offset(2000f, 500f), Offset(0f, -40f), bands = guard))
    }

    @Test fun systemGestureExclusionBandsRespectQuotaAndAreBoundedToMiddleBand() {
        val bands = movieExclusionBands(2400, 1080, depthPx = 180, quotaPx = 500)
        assertEquals(2, bands.size)
        for (b: GestureExclusionBand in bands) {
            assertTrue(b.bottom > b.top)
            assertTrue("per-edge quota respected", b.bottom - b.top <= 500)
            assertTrue(b.left >= 0 && b.right <= width)
        }
        assertEquals(0, bands[0].left)
        assertEquals(180, bands[0].right)
        assertEquals(width, bands[1].right)
        assertEquals(width - 180, bands[1].left)
        assertTrue(movieExclusionBands(0, 1080, 100, 500).isEmpty())
    }

    @Test fun seekMappingIsFineForShortClipsAndUncappedForLongMovies() {
        val short = 30_000L
        // Short clip: full-width swipe covers clip length, small drag is fine-grained.
        assertEquals(30_000L, movieSeekSpanMs(short))
        assertEquals(25_000L, movieSeekTargetMs(10_000L, width / 2f, width.toFloat(), short))
        assertEquals(0L, movieSeekTargetMs(1_000L, -width.toFloat(), width.toFloat(), short))
        assertEquals(short, movieSeekTargetMs(25_000L, width * 2f, width.toFloat(), short))

        val medium = 5 * 60_000L
        assertEquals(medium, movieSeekSpanMs(medium))

        // Long film (2h): old 180s full-screen cap is gone; half-width swipe moves > 180s.
        val movie = 7_200_000L
        val half = movieSeekTargetMs(600_000L, width * 0.5f, width.toFloat(), movie)
        assertTrue("half-width long-film seek must exceed 180s cap, got ${half - 600_000L}", half - 600_000L > 600_000L)
        assertTrue(movieSeekTargetMs(600_000L, width * 0.8f, width.toFloat(), movie) >
            movieSeekTargetMs(600_000L, width * 0.3f, width.toFloat(), movie))
        // Monotonic and proportional in drag distance for a fixed duration.
        val quarter = movieSeekTargetMs(0L, width * 0.25f, width.toFloat(), movie)
        val halfFull = movieSeekTargetMs(0L, width * 0.5f, width.toFloat(), movie)
        assertEquals(quarter * 2, halfFull)
    }

    @Test fun horizontalSessionUpCommitsOnceAndCancelNeverCommits() {
        val up = MovieDragSession()
        up.start(Offset(600f, 500f), 50_000L, 600_000L, true)
        up.advance(Offset(200f, 2f), width, height, slop, true, edgeGuard)
        val preview = up.previewMs
        assertNotNull(preview)
        val targetUp = up.end(isUp = true)
        assertEquals(preview, targetUp)
        assertEquals("second end on same gesture must never double-commit", null, up.end(isUp = true))
        assertNull(up.previewMs)

        val cancelled = MovieDragSession()
        cancelled.start(Offset(600f, 500f), 50_000L, 600_000L, true)
        cancelled.advance(Offset(200f, 2f), width, height, slop, true, edgeGuard)
        assertNotNull(cancelled.previewMs)
        // ACTION_CANCEL path calls end(isUp=false): clears preview and returns no seek target.
        assertNull(cancelled.end(isUp = false))
        assertNull(cancelled.previewMs)
        assertNull(cancelled.end(isUp = true))

        // Unseekable items never enter a phantom preview.
        val unseekable = MovieDragSession()
        unseekable.start(Offset(600f, 500f), 0L, 600_000L, false)
        assertEquals(MovieDragMode.IgnoredUnseekable,
            unseekable.advance(Offset(120f, 0f), width, height, slop, true, edgeGuard))
        assertNull(unseekable.previewMs)
        assertNull(unseekable.end(isUp = true))
    }

    @Test fun railTrackerRealUpCommitsOnceWhileActionCancelClearsPreviewAndSuppressesFinish() {
        var preview: Long? = null
        var commits = 0
        var cancels = 0
        val rail = RailGestureTracker()

        // 1. ACTION_CANCEL sequence: pointer down -> preview change -> !pressed && !changedToUp.
        rail.onDown()
        assertTrue(rail.down)
        rail.onValueChange()
        preview = 42_000L
        if (rail.onCancel()) { preview = null; cancels++ }
        assertNull(preview)
        // Subsequent Material onValueChangeFinished must not commit a half-baked preview.
        if (rail.shouldCommitOnFinish()) commits++
        assertEquals(0, commits)
        assertEquals(1, cancels)
        assertFalse(rail.down)
        assertTrue(rail.cancelled)
        // Duplicate cancel notification after onCancelPointerInput never double-clears or commits.
        assertFalse(rail.onCancel())
        assertEquals(0, commits)

        // 2. Real UP sequence: pointer down -> preview change -> changedToUp() -> finish once.
        rail.onDown()
        assertFalse(rail.cancelled)
        rail.onValueChange()
        preview = 77_000L
        assertTrue(rail.onUp())
        assertFalse(rail.down)
        assertFalse(rail.cancelled)
        if (rail.shouldCommitOnFinish()) {
            preview?.let { commits++ }
            preview = null // seek() clears preview
        }
        assertEquals(1, commits)
        assertNull(preview)
        // A second spurious finish cannot commit again once preview is cleared by seek().
        if (rail.shouldCommitOnFinish()) preview?.let { commits++ }
        assertEquals(1, commits)
    }

    @Test fun gestureGuardHasValueEqualitySoPointerInputKeysDoNotRestart() {
        assertEquals(GestureGuard(120, 96, 160, 160), GestureGuard(120, 96, 160, 160))
        assertEquals(GestureGuard(120, 96, 160, 160).hashCode(), GestureGuard(120, 96, 160, 160).hashCode())
        assertNotEquals(GestureGuard(120, 96, 160, 160), GestureGuard(120, 96, 160, 161))
    }
}
