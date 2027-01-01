package cn.liuguang.cinema

import androidx.compose.ui.geometry.Offset
import cn.liuguang.cinema.ui.movieGestureDirection
import org.junit.Assert.assertEquals
import org.junit.Test

class MovieGestureDirectionTest {
    private val width = 2400
    private val height = 1080
    private val guard = intArrayOf(120, 96, 160, 160)
    private val down = Offset(0f, -40f)

    private fun direction(origin: Offset, amount: Offset = down, adjust: Boolean = true,
                          bands: IntArray? = guard) =
        movieGestureDirection(amount, origin, width, height, adjust, bands)

    @Test fun horizontalDragStillSeeks() {
        assertEquals(1, direction(Offset(200f, 500f), Offset(60f, 4f)))
        assertEquals(1, direction(Offset(20f, 40f), Offset(60f, 4f)))
    }

    @Test fun leftAndRightColumnsAdjustInsideTheSafeArea() {
        assertEquals(2, direction(Offset(400f, 500f)))
        assertEquals(3, direction(Offset(2000f, 500f)))
    }

    @Test fun shadeBarAndBackBandsAreLeftToTheSystem() {
        assertEquals(-1, direction(Offset(1200f, 60f)))
        assertEquals(-1, direction(Offset(1200f, height - 40f)))
        assertEquals(-1, direction(Offset(80f, 500f)))
        assertEquals(-1, direction(Offset(width - 80f, 500f)))
    }

    @Test fun bandEdgesAreInclusive() {
        assertEquals(2, direction(Offset(160f, 120f)))
        assertEquals(3, direction(Offset(width - 160f, height - 96f)))
    }

    @Test fun disabledAdjustmentAndNoGuardKeepWorking() {
        assertEquals(-1, direction(Offset(400f, 500f), adjust = false))
        assertEquals(2, direction(Offset(40f, 40f), bands = null))
    }
}
