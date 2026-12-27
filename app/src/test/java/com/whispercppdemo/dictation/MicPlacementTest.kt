package com.whispercppdemo.dictation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MicPlacementTest {
    @Test fun changingInsetsOnlyClampTheLiveFingerPosition() {
        val placement = MicPlacement(0.5f)
        placement.startDrag(placement.y(10, 800))
        placement.move(75f)

        assertEquals(485, placement.y(10, 800))
        assertEquals(485, placement.y(70, 450))
        assertEquals(370, placement.y(70, 300))
        assertEquals(485, placement.y(70, 450))
        placement.move(80f)
        assertEquals(490, placement.y(70, 450))
    }

    @Test fun dropSavesTheClampedFractionForFutureBounds() {
        val placement = MicPlacement(0.5f)
        placement.startDrag(placement.y(10, 800))
        placement.move(500f)

        assertEquals(1f, placement.drop(20, 400)!!, 0f)
        assertEquals(830, placement.y(30, 800))
    }

    @Test fun cancelledDragAndUnusableBoundsKeepTheSavedFraction() {
        val placement = MicPlacement(0.25f)
        placement.startDrag(placement.y(50, 400))
        placement.move(200f)
        placement.cancelDrag()
        assertEquals(150, placement.y(50, 400))

        placement.startDrag(placement.y(50, 400))
        placement.move(200f)
        assertNull(placement.drop(50, 0))
        assertEquals(150, placement.y(50, 400))
    }
}
