package com.whispercppdemo.dictation

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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

    @Test fun undoRemovesExactlyTheInsertion() = runBlocking {
        val editor = FakeEditor("See you at noon")
        val undo = offer(editor, " tomorrow morning")
        undo.undo(editor)
        settle { editor.text == "See you at noon" }
        assertEquals(15 to 15, editor.selection)
        assertFalse(undo.visible)
    }

    @Test fun undoRestoresAndReselectsTheReplacedText() = runBlocking {
        val editor = FakeEditor("Meet Anna today", 5, 9)
        val undo = offer(editor, "Benedict")
        assertEquals("Meet Benedict today", editor.text)
        undo.undo(editor)
        settle { editor.selection == 5 to 9 }
        assertEquals("Meet Anna today", editor.text)
    }

    @Test fun tapBeforeExpiryFinishesInASlowEditor() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there", offerMs = 500)
        val answer = CountDownLatch(1)
        editor.onRead = { answer.await(5, TimeUnit.SECONDS) }
        undo.undo(editor)
        delay(700)
        assertEquals("Hi there", editor.text)
        answer.countDown()
        settle { editor.text == "Hi" }
    }

    @Test fun untouchedOfferStillExpires() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there", offerMs = 500)
        settle { !undo.visible }
        undo.undo(editor)
        delay(50)
        assertEquals("Hi there", editor.text)
    }

    @Test fun failedCheckNeverLeavesTheInsertionSelected() = runBlocking {
        for (failure in listOf<(EditorSlice) -> EditorSlice?>({ null }, { it.copy(text = "changed") })) {
            val editor = FakeEditor("Meet Anna today", 5, 9)
            val undo = offer(editor, "Benedict")
            editor.answer = { if (it.start == it.end) it else failure(it) }
            undo.undo(editor)
            settle { editor.selections == listOf(5 to 13, 13 to 13) }
            assertEquals("Meet Benedict today", editor.text)
            assertEquals(13 to 13, editor.selection)
        }
    }

    @Test fun cancelledUndoNeverLeavesTheInsertionSelected() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there")
        val selected = CountDownLatch(1)
        val answer = CountDownLatch(1)
        editor.onRead = {
            if (editor.selection == 2 to 8) {
                selected.countDown()
                answer.await(5, TimeUnit.SECONDS)
            }
        }
        undo.undo(editor)
        settle { selected.count == 0L }
        undo.clear()
        answer.countDown()
        settle { editor.selection == 8 to 8 }
        assertEquals("Hi there", editor.text)
    }

    @Test fun movedCursorStaysWhereTheUserPutIt() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there")
        val moved = CountDownLatch(1)
        editor.onRead = {
            if (editor.selection == 2 to 8) {
                editor.selection = 1 to 1
                moved.countDown()
            }
        }
        undo.undo(editor)
        settle { moved.count == 0L }
        delay(100)
        assertEquals("Hi there", editor.text)
        assertEquals(1 to 1, editor.selection)
        assertEquals(listOf(2 to 8), editor.selections)
    }

    @Test fun editorThatIgnoresSelectionIsNeverEdited() = runBlocking {
        val editor = FakeEditor("Hi", selectable = false)
        val undo = offer(editor, " there")
        undo.undo(editor)
        settle { editor.selections.isNotEmpty() }
        delay(100)
        assertEquals("Hi there", editor.text)
        assertEquals(8 to 8, editor.selection)
    }

    /** Dictates into the editor and waits until Undo is on offer. */
    private suspend fun CoroutineScope.offer(editor: FakeEditor, text: String, offerMs: Long = 10_000): MicUndo {
        var reads = 0
        editor.onRead = { reads++ }
        val undo = MicUndo(this, offerMs) {}
        undo.prepare(editor)
        settle { reads == 1 }
        delay(20)
        editor.commit(text)
        undo.committed(editor, text)
        settle { undo.visible }
        editor.onRead = {}
        editor.selections.clear()
        return undo
    }

    private suspend fun settle(done: () -> Boolean) = withTimeout(5000) { while (!done()) delay(5) }

    private class FakeEditor(
        @Volatile var text: String, start: Int = text.length, end: Int = start, private val selectable: Boolean = true
    ) : UndoEditor {
        @Volatile var selection = start to end
        @Volatile var onRead: () -> Unit = {}
        @Volatile var answer: (EditorSlice) -> EditorSlice? = { it }
        val selections = mutableListOf<Pair<Int, Int>>()

        override fun read(before: Int, after: Int): EditorSlice? {
            onRead()
            val (start, end) = selection
            val from = maxOf(0, start - before)
            return answer(EditorSlice(text.substring(from, minOf(text.length, end + after)), from, start - from, end - from))
        }

        override fun select(start: Int, end: Int) {
            selections += start to end
            if (selectable) selection = start to end
        }

        override fun commit(text: String) {
            val (start, end) = selection
            this.text = this.text.replaceRange(start, end, text)
            selection = start + text.length to start + text.length
        }
    }
}
