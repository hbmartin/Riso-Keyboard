package com.whispercppdemo.dictation

import org.junit.Assert.*
import org.junit.Test

class MicUndoTest {
    @Test fun exactWindowIncludesOffsetSurroundingTextAndCursor() {
        val change = EditorSlice("AB", 20, 1, 1).afterInserting("Hi!")!!
        val expected = EditorSlice("AHi!B", 20, 4, 4)
        assertEquals(expected, change.expected)
        assertEquals(3, change.length)
        assertEquals(24, change.caret)
        assertEquals("", change.replaced)
        assertNotEquals(expected.copy(text = "XHi!B"), change.expected)
        assertNotEquals(expected.copy(start = 3, end = 3), change.expected)
        assertNotEquals(expected.copy(offset = 10), change.expected)
    }

    @Test fun replacementKeepsOriginalWordsAndUtf16Offsets() {
        val change = EditorSlice("A 🎤 B", 62, 4, 2).afterInserting("  New.\n")!!
        assertEquals("🎤", change.replaced)
        assertEquals(64, change.from)
        assertEquals(71, change.caret)
        assertEquals(EditorSlice("A   New.\n B", 62, 2, 9), change.selected)
    }

    @Test fun unavailableOrUnboundedSelectionsNeverOfferUndo() {
        val field = EditorSlice("A", 0, 1, 1)
        assertNull(field.copy(offset = -1).afterInserting("Hello"))
        assertNull(field.copy(start = -1).afterInserting("Hello"))
        assertNull(field.copy(end = 3).afterInserting("Hello"))
        assertNull(field.afterInserting(" "))
        assertNull(field.afterInserting("x".repeat(EditorSlice.LIMIT + 1)))
    }
}
