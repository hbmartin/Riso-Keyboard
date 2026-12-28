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
        settle { !undo.busy }
        assertEquals("See you at noon", editor.text)
        assertEquals(15 to 15, editor.selection)
        assertFalse(undo.visible)
    }

    @Test fun undoRestoresAndReselectsTheReplacedText() = runBlocking {
        val editor = FakeEditor("Meet Anna today", 5, 9)
        val undo = offer(editor, "Benedict")
        assertEquals("Meet Benedict today", editor.text)
        undo.undo(editor)
        settle { !undo.busy }
        assertEquals(5 to 9, editor.selection)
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
        settle { !undo.busy }
        assertEquals("Hi", editor.text)
    }

    @Test fun untouchedOfferStillExpires() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there", offerMs = 500)
        settle { !undo.visible }
        undo.undo(editor)
        assertFalse(undo.busy)
        assertEquals("Hi there", editor.text)
    }

    @Test fun failedCheckNeverLeavesTheInsertionSelected() = runBlocking {
        for (failure in listOf<(EditorSlice) -> EditorSlice?>({ null }, { it.copy(text = "changed") })) {
            val editor = FakeEditor("Meet Anna today", 5, 9)
            val undo = offer(editor, "Benedict")
            editor.onSelect = { old, new -> undo.selectionChanged(old.first, old.second, new.first, new.second) }
            var selectedReads = 0
            editor.answer = { if (it.start != it.end && ++selectedReads == 1) failure(it) else it }
            undo.undo(editor)
            settle { !undo.busy }
            assertEquals(listOf(5 to 13, 13 to 13), editor.selections)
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
        assertTrue(undo.busy)
        answer.countDown()
        settle { !undo.busy }
        assertEquals(8 to 8, editor.selection)
        assertEquals("Hi there", editor.text)
        assertTrue(undo.selectionChanged(8, 8, 2, 8))
        assertTrue(undo.selectionChanged(2, 8, 8, 8))
        assertFalse(undo.selectionChanged(8, 8, 1, 1))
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
        settle { !undo.busy }
        assertEquals("Hi there", editor.text)
        assertEquals(1 to 1, editor.selection)
        assertEquals(listOf(2 to 8), editor.selections)
    }

    @Test fun editorThatIgnoresSelectionIsNeverEdited() = runBlocking {
        val editor = FakeEditor("Hi", selectable = false)
        val undo = offer(editor, " there")
        undo.undo(editor)
        settle { !undo.busy }
        assertEquals(listOf(2 to 8), editor.selections)
        assertEquals("Hi there", editor.text)
        assertEquals(8 to 8, editor.selection)
    }

    @Test fun ignoredUndoCommitDoesNotLeaveTextForTheNextKeyToOverwrite() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there")
        editor.replacement = { null }

        undo.undo(editor)
        settle { !undo.busy }

        assertEquals(8 to 8, editor.selection)
        editor.replacement = { it }
        editor.commit("!")
        assertEquals("Hi there!", editor.text)
    }

    @Test fun rejectedOrFilteredRestoreDoesNotSelectAnUnverifiedRange() = runBlocking {
        for (replacement in listOf(null, "X")) {
            val editor = FakeEditor("Meet Anna today", 5, 9)
            val undo = offer(editor, "Benedict")
            editor.replacement = { replacement }

            undo.undo(editor)
            settle { !undo.busy }

            assertEquals(if (replacement == null) "Meet Benedict today" else "Meet X today", editor.text)
            assertEquals(if (replacement == null) 13 to 13 else 6 to 6, editor.selection)
            assertFalse(editor.selections.contains(5 to 9))
        }
    }

    @Test fun aSelectionUpdateAfterTheEditorReadsTheRangeCancelsThePendingWrite() = runBlocking {
        val editor = FakeEditor("Meet Anna today", 5, 9)
        val undo = offer(editor, "Benedict")
        val captured = CountDownLatch(1)
        val release = CountDownLatch(1)
        editor.answer = { slice ->
            if (slice.start != slice.end) {
                captured.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            slice
        }
        undo.undo(editor)
        settle { captured.count == 0L }

        editor.selection = 0 to 4
        undo.selectionChanged(5, 13, 0, 4)
        release.countDown()
        settle { !undo.busy }

        assertEquals("Meet Benedict today", editor.text)
        assertEquals(0 to 4, editor.selection)
        assertEquals(listOf(5 to 13), editor.selections)
    }

    @Test fun cleanupReadTimeoutPreservesASelectionTheUserMoved() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there")
        val cleanup = CountDownLatch(1)
        val release = CountDownLatch(1)
        var selectedReads = 0
        editor.onSelect = { old, new -> undo.selectionChanged(old.first, old.second, new.first, new.second) }
        editor.answer = { slice ->
            if (slice.start == slice.end) slice else {
                if (++selectedReads == 2) {
                    cleanup.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
                null
            }
        }
        undo.undo(editor)
        settle { cleanup.count == 0L }

        editor.selection = 1 to 1
        undo.selectionChanged(2, 8, 1, 1)
        release.countDown()
        settle { !undo.busy }

        assertEquals(1 to 1, editor.selection)
        assertEquals(listOf(2 to 8), editor.selections)
    }

    @Test fun repeatedReadTimeoutDoesNotUseAStaleSelectionCallback() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there")
        editor.onSelect = { old, new -> undo.selectionChanged(old.first, old.second, new.first, new.second) }
        var selectedReads = 0
        editor.answer = { slice ->
            if (slice.start == slice.end) slice else {
                // The editor moves locally before the service receives the selection update.
                if (++selectedReads == 2) editor.selection = 1 to 1
                null
            }
        }

        undo.undo(editor)
        settle { !undo.busy }

        assertEquals(1 to 1, editor.selection)
        assertEquals(listOf(2 to 8), editor.selections)
    }

    @Test fun cleanupDoesNotGuessTheAbsoluteSelectionFromAnUnknownOffset() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there")
        editor.answer = { slice ->
            if (slice.start == slice.end) slice else slice.copy(
                offset = -1, start = slice.start + 1, end = slice.end + 1
            )
        }

        undo.undo(editor)
        settle { !undo.busy }

        assertEquals("Hi there", editor.text)
        assertEquals(listOf(2 to 8), editor.selections)
    }

    @Test fun highlightAppliedAfterAUserTapIsStillCollapsed() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there")
        // The tap at offset 1 reaches the editor before the highlight, so neither update looks like Undo's.
        editor.onSelect = { _, new ->
            if (new == 2 to 8) {
                undo.selectionChanged(8, 8, 1, 1)
                undo.selectionChanged(1, 1, 2, 8)
            }
        }

        undo.undo(editor)
        settle { !undo.busy }

        assertEquals("Hi there", editor.text)
        assertEquals(8 to 8, editor.selection)
    }

    @Test fun dictationCaretUpdateArrivingAfterTheHighlightRequestDoesNotAbortUndo() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there")
        var lateUpdateWasOurs: Boolean? = null
        editor.onSelect = { old, new ->
            if (new == 2 to 8) lateUpdateWasOurs = undo.selectionChanged(2, 2, 8, 8)
            undo.selectionChanged(old.first, old.second, new.first, new.second)
        }

        undo.undo(editor)
        settle { !undo.busy }

        assertEquals(true, lateUpdateWasOurs)
        assertEquals("Hi", editor.text)
        assertEquals(2 to 2, editor.selection)
    }

    @Test fun cleanupReadsAgainAfterATimeout() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there")
        var selectedReads = 0
        // The verification read and the first cleanup read time out before the editor recovers.
        editor.answer = { if (it.start != it.end && ++selectedReads <= 2) null else it }

        undo.undo(editor)
        settle { !undo.busy }

        assertEquals("Hi there", editor.text)
        assertEquals(listOf(2 to 8, 8 to 8), editor.selections)
    }

    @Test fun editorThatNeverAnswersAgainIsLeftAlone() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there")
        var selectedReads = 0
        editor.answer = { if (it.start != it.end) null.also { selectedReads++ } else it }

        undo.undo(editor)
        settle { !undo.busy }

        assertEquals(4, selectedReads)
        assertEquals(listOf(2 to 8), editor.selections)
    }

    /** Dictates into the editor and waits until Undo is on offer. */
    private suspend fun CoroutineScope.offer(editor: FakeEditor, text: String, offerMs: Long = 10_000): MicUndo {
        val undo = MicUndo(this, offerMs) {}
        undo.prepare(editor).join()
        editor.commit(text)
        undo.committed(editor, text)
        settle { undo.visible }
        return undo
    }

    private suspend fun settle(done: () -> Boolean) = withTimeout(5000) { while (!done()) delay(5) }

    private class FakeEditor(
        @Volatile var text: String, start: Int = text.length, end: Int = start, private val selectable: Boolean = true
    ) : UndoEditor {
        @Volatile var selection = start to end
        @Volatile var onRead: () -> Unit = {}
        @Volatile var answer: (EditorSlice) -> EditorSlice? = { it }
        @Volatile var replacement: (String) -> String? = { it }
        var onSelect: (Pair<Int, Int>, Pair<Int, Int>) -> Unit = { _, _ -> }
        val selections = mutableListOf<Pair<Int, Int>>()

        override fun read(before: Int, after: Int): EditorSlice? {
            onRead()
            val (start, end) = selection
            val from = maxOf(0, start - before)
            return answer(EditorSlice(text.substring(from, minOf(text.length, end + after)), from, start - from, end - from))
        }

        override fun select(start: Int, end: Int) {
            selections += start to end
            if (selectable) {
                val previous = selection
                selection = start to end
                onSelect(previous, selection)
            }
        }

        override fun commit(text: String) {
            val value = replacement(text) ?: return
            val (start, end) = selection
            this.text = this.text.replaceRange(start, end, value)
            selection = start + value.length to start + value.length
        }
    }
}
