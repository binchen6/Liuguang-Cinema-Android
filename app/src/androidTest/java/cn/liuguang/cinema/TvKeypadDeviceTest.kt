package cn.liuguang.cinema

import android.os.SystemClock
import android.view.KeyEvent as NativeKey
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.key
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.liuguang.cinema.ui.TvKeypad
import cn.liuguang.cinema.ui.deleteTvLetter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real KeyEvent delivery into TvKeypad.handle, including the 950 ms multi-tap window. */
@RunWith(AndroidJUnit4::class)
class TvKeypadDeviceTest {
    private fun press(pad: TvKeypad, code: Int, state: StringBuilder): Boolean {
        val native = NativeKey(NativeKey.ACTION_DOWN, code)
        return pad.handle(KeyEvent(native), { state.append(it) },
            { state.setLength(maxOf(0, state.length - 1)) },
            { state.setLength(maxOf(0, state.length - 1)); state.append(it) })
    }

    private fun digit(code: Int) = NativeKey.KEYCODE_0 + code

    @Test fun multiTapCyclesThenAppendsAfterThePause() {
        val pad = TvKeypad()
        val state = StringBuilder()
        assertTrue(press(pad, digit(2), state))
        assertEquals(0, state.length)
        assertTrue(press(pad, digit(2), state))
        assertEquals("A", state.toString())
        assertTrue(press(pad, digit(2), state))
        assertEquals("B", state.toString())
        assertTrue(press(pad, digit(2), state))
        assertEquals("C", state.toString())
        assertTrue(press(pad, digit(2), state))
        assertEquals("A", state.toString())
        SystemClock.sleep(1100)
        assertTrue(press(pad, digit(2), state))
        assertEquals("AA", state.toString())
    }

    @Test fun anotherGroupRestartsTheCycleAndZeroDeletesNothing() {
        val pad = TvKeypad()
        val state = StringBuilder()
        press(pad, digit(2), state)
        press(pad, digit(2), state)
        press(pad, digit(2), state)
        assertEquals("B", state.toString())
        press(pad, digit(3), state)
        press(pad, digit(3), state)
        assertEquals("BD", state.toString())
        assertTrue(press(pad, NativeKey.KEYCODE_0, state))
        assertEquals("BD0", state.toString())
        assertEquals(0, pad.group)
    }

    @Test fun deleteErasesOneLetterAndClosesTheGroup() {
        val pad = TvKeypad()
        val state = StringBuilder()
        press(pad, digit(2), state)
        press(pad, digit(2), state)
        assertEquals("A", state.toString())
        press(pad, digit(9), state)
        press(pad, digit(9), state)
        assertEquals("AW", state.toString())
        assertTrue(pad.handle(KeyEvent(NativeKey(NativeKey.ACTION_DOWN, NativeKey.KEYCODE_DEL)),
            { state.append(it) }, { state.setLength(maxOf(0, state.length - 1)) }))
        assertEquals("A", state.toString())
        assertEquals(0, pad.group)
    }

    @Test fun searchOpensTheEditorOnKeyUpAndBlocksFurtherKeys() {
        val pad = TvKeypad()
        val state = StringBuilder()
        val down = NativeKey(NativeKey.ACTION_DOWN, NativeKey.KEYCODE_SEARCH)
        assertTrue(pad.handle(KeyEvent(down), { state.append(it) }, { state.setLength(0) }))
        assertFalse(pad.typing)
        val up = NativeKey(NativeKey.ACTION_UP, NativeKey.KEYCODE_SEARCH)
        assertTrue(pad.handle(KeyEvent(up), { state.append(it) }, { state.setLength(0) }))
        assertTrue(pad.typing)
        assertFalse(press(pad, digit(2), state))
        assertEquals(0, state.length)
    }
}
