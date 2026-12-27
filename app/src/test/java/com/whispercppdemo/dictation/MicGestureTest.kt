package com.whispercppdemo.dictation

import com.whispercppdemo.dictation.MicGesture.Action.*
import org.junit.Assert.*
import org.junit.Test

class MicGestureTest {
    private val gesture = MicGesture(slop = 8, cancelDistance = 48)

    private fun press(left: Boolean = false) {
        assertEquals(START, gesture.down(4, 1000, 200f, 300f, left))
    }

    @Test fun tapLatchesAndSecondPressStopsExactlyOnce() {
        press()
        assertEquals(LATCH, gesture.up(4, 1299, 200f, 302f))
        assertTrue(gesture.handsFree)
        assertEquals(FINISH, gesture.down(9, 2000, 200f, 300f, false))
        assertFalse(gesture.handsFree)
        assertEquals(NONE, gesture.up(9, 2090, 200f, 300f))
        assertEquals(NONE, gesture.cancel())
    }

    @Test fun holdAtThresholdNeverRepositionsOrLatches() {
        press()
        assertEquals(NONE, gesture.move(4, 1300, 201f, 390f))
        assertEquals(FINISH, gesture.up(4, 1300, 201f, 390f))
        assertFalse(gesture.handsFree)
        assertEquals(NONE, gesture.up(4, 1301, 200f, 300f))
    }

    @Test fun earlyVerticalDragStaysAMoveEvenWhenItBecomesLong() {
        press()
        assertEquals(NONE, gesture.move(4, 1010, 200f, 293f))
        assertEquals(MOVE, gesture.move(4, 1120, 201f, 270f))
        assertTrue(gesture.dragging)
        assertEquals(MOVE, gesture.move(4, 1900, 120f, 150f))
        assertEquals(DROP, gesture.up(4, 2100, 120f, 140f))
        assertEquals(-160f, gesture.deltaY)
        assertFalse(gesture.handsFree)
        press()
        assertEquals(DROP, gesture.up(4, 1200, 195f, 350f))
    }

    @Test fun inwardCancelMirrorsAndSlidingBackRestoresHold() {
        for (left in listOf(true, false)) {
            val inside = if (left) 250f else 150f
            press(left)
            assertEquals(REDRAW, gesture.move(4, 1500, inside, 300f))
            assertTrue(gesture.cancelZone)
            assertEquals(CANCEL, gesture.up(4, 1750, inside, 305f))
            press(left)
            gesture.move(4, 1500, inside, 300f)
            assertEquals(REDRAW, gesture.move(4, 1600, 199f, 300f))
            assertFalse(gesture.cancelZone)
            assertEquals(FINISH, gesture.up(4, 1710, 199f, 300f))
        }
    }

    @Test fun extraFingersAndLateEventsCannotFinishAnotherTake() {
        press()
        assertEquals(NONE, gesture.down(9, 1010, 200f, 300f, false))
        assertEquals(NONE, gesture.move(9, 1140, 110f, 200f))
        assertEquals(NONE, gesture.up(9, 1150, 110f, 200f))
        assertEquals(CANCEL, gesture.cancel())
        assertEquals(NONE, gesture.up(4, 1170, 200f, 300f))
        press()
        gesture.up(4, 1110, 200f, 300f)
        gesture.reset()
        assertFalse(gesture.handsFree)
        press()
    }
}
