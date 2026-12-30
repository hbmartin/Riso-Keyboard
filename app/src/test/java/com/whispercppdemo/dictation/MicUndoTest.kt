package com.whispercppdemo.dictation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext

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

    @Test fun returningToDictationEndInvalidatesTheCapturedHighlight() = runBlocking {
        verifyCaretMoveDuringRead(5 to 13)
    }

    @Test fun batchedReturnToDictationEndInvalidatesTheCapturedHighlight() = runBlocking {
        // The last reported selection ended at 9. Neither intermediate update was delivered.
        verifyCaretMoveDuringRead(9 to 9)
    }

    @Test fun identicalReportedEndpointsCanHideACollapse() = runBlocking {
        // Accessibility may pass the old selection end for both old coordinates.
        verifyCaretMoveDuringRead(13 to 13)
    }

    private suspend fun CoroutineScope.verifyCaretMoveDuringRead(previous: Pair<Int, Int>) {
        val editor = FakeEditor("Meet Anna today", 5, 9)
        val undo = offer(editor, "Benedict")
        val verification = PausedRead()
        editor.replacement = { error("Unexpected write at the new cursor") }
        editor.answer = { slice ->
            if (slice.start != slice.end) verification.pause()
            slice
        }

        undo.undo(editor)
        verification.whilePaused {
            editor.selection = 13 to 13
            undo.selectionChanged(previous.first, previous.second, 13, 13)
        }
        settle { !undo.busy }

        assertEquals("Meet Benedict today", editor.text)
        assertEquals(13 to 13, editor.selection)
    }

    @Test fun lateDictationCallbackDuringVerificationRechecksThenWritesOnce() = runBlocking {
        val editor = FakeEditor("Meet Anna today", 5, 9)
        val undo = offer(editor, "Benedict")
        val verification = PausedRead()
        var selectedReads = 0
        val writes = mutableListOf<String>()
        editor.answer = { slice ->
            if (slice.start != slice.end && ++selectedReads == 1) verification.pause()
            slice
        }
        editor.replacement = { writes.add(it); it }

        undo.undo(editor)
        verification.whilePaused { undo.selectionChanged(9, 9, 13, 13) }
        settle { !undo.busy }

        assertEquals(2, selectedReads)
        assertEquals(listOf("Anna"), writes)
        assertEquals("Meet Anna today", editor.text)
        assertEquals(5 to 9, editor.selection)
    }

    @Test fun anotherAmbiguousUpdateDuringTheRetryCancelsTheWrite() = runBlocking {
        val editor = FakeEditor("Meet Anna today", 5, 9)
        val undo = offer(editor, "Benedict")
        val first = PausedRead()
        val retry = PausedRead()
        var selectedReads = 0
        editor.answer = { slice ->
            if (slice.start != slice.end) when (++selectedReads) {
                1 -> first.pause()
                2 -> retry.pause()
            }
            slice
        }
        editor.replacement = { error("Retry was also stale") }

        undo.undo(editor)
        first.whilePaused { undo.selectionChanged(9, 9, 13, 13) }
        retry.whilePaused { undo.selectionChanged(13, 13, 13, 13) }
        settle { !undo.busy }

        assertEquals(3, selectedReads) // Two verifications and one cleanup.
        assertEquals("Meet Benedict today", editor.text)
        assertEquals(13 to 13, editor.selection)
    }

    @Test fun aMoveDuringTheRestoreCheckDoesNotReselectOrRepeatTheWrite() = runBlocking {
        val editor = FakeEditor("Meet Anna today", 5, 9)
        val undo = offer(editor, "Benedict")
        val restored = PausedRead()
        val writes = mutableListOf<String>()
        editor.replacement = { writes.add(it); it }
        editor.answer = { slice ->
            if (slice.text == "Meet Anna today" && slice.start == 9) restored.pause()
            slice
        }

        undo.undo(editor)
        restored.whilePaused {
            editor.selection = 13 to 13
            undo.selectionChanged(9, 9, 13, 13)
        }
        settle { !undo.busy }

        assertEquals(listOf("Anna"), writes)
        assertEquals("Meet Anna today", editor.text)
        assertEquals(13 to 13, editor.selection)
        assertEquals(listOf(5 to 13), editor.selections)
    }

    @Test fun cleanupPreservesDifferentSelectedTextAtTheSameIndices() = runBlocking {
        val editor = FakeEditor("Hi ")
        val undo = offer(editor, "there")
        val verification = PausedRead()
        editor.onSelect = { old, new -> undo.selectionChanged(old.first, old.second, new.first, new.second) }
        editor.answer = { slice ->
            if (slice.start != slice.end) verification.pause()
            slice
        }

        undo.undo(editor)
        verification.whilePaused {
            // A paste replaces the temporary highlight. The user selects the new word.
            editor.commit("world")
            undo.selectionChanged(3, 8, 8, 8)
            editor.selection = 3 to 8
            undo.selectionChanged(8, 8, 3, 8)
        }
        settle { !undo.busy }

        assertEquals("Hi world", editor.text)
        assertEquals(3 to 8, editor.selection)
        assertEquals(listOf(3 to 8), editor.selections)
    }

    @Test fun changedSurroundingsAllowCleanupButPreventRestoration() = runBlocking {
        val prefix = " ".repeat(30)
        val editor = FakeEditor(prefix + "hi")
        val undo = offer(editor, " there")
        editor.onSelect = { _, new ->
            if (new == 32 to 38) editor.text = prefix + "Hi there"
        }
        undo.undo(editor)
        settle { !undo.busy }

        assertEquals(prefix + "Hi there", editor.text)
        assertEquals(38 to 38, editor.selection)
    }

    @Test fun cleanupRechecksWhenTheHighlightLandsDuringACaretRead() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there")
        val cleanup = PausedRead()
        editor.onSelect = { _, new ->
            if (new == 2 to 8) {
                // The editor has queued the highlight but has only applied a tap so far.
                editor.selection = 1 to 1
                undo.selectionChanged(8, 8, 1, 1)
            }
        }
        editor.answer = { slice ->
            if (slice.start == 1 && slice.end == 1) cleanup.pause()
            slice
        }

        undo.undo(editor)
        cleanup.whilePaused {
            editor.selection = 2 to 8
            undo.selectionChanged(1, 1, 2, 8)
        }
        settle { !undo.busy }

        editor.commit("!")
        assertEquals("Hi there!", editor.text)
    }

    private suspend fun CoroutineScope.cleanupAfterTap(editor: FakeEditor, offerMs: Long = 10_000): MicUndo {
        val undo = offer(editor, " there", offerMs = offerMs)
        editor.onSelect = { _, new ->
            // Only the tap is reported right away. The highlight and collapse arrive later.
            if (new == 2 to 8) undo.selectionChanged(8, 8, 1, 1)
        }
        undo.undo(editor)
        settle { !undo.busy }
        assertEquals(listOf(2 to 8, 8 to 8), editor.selections)
        return undo
    }

    @Test fun batchedCleanupCallbackAfterATapDoesNotCancelTheNextTake() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = cleanupAfterTap(editor)
        undo.prepare(editor).join()

        assertTrue(undo.selectionChanged(8, 8, 8, 8)) // Only the composing region changed.
        assertTrue(undo.selectionChanged(1, 1, 8, 8))
        assertFalse(undo.selectionChanged(1, 1, 8, 8)) // Never consume the same echo twice.
        assertFalse(undo.selectionChanged(8, 8, 1, 1))
    }

    @Test fun cleanupCallbackBeforeTheStartingReadReturnsCannotBeTrusted() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = cleanupAfterTap(editor)
        val start = PausedRead()
        editor.answer = { start.pause(); it }
        val reading = undo.prepare(editor)
        start.whilePaused { assertFalse(undo.selectionChanged(1, 1, 8, 8)) }
        reading.join()
        assertFalse(undo.selectionChanged(1, 1, 8, 8))
    }

    @Test fun cleanupCallbackRequiresTheSameFieldAndConfirmedStartingCaret() = runBlocking {
        for (scenario in listOf("moved", "unknown", "field", "cancelled", "conflict")) {
            val editor = FakeEditor("Hi")
            val undo = cleanupAfterTap(editor)
            when (scenario) {
                "moved" -> editor.selection = 1 to 1
                "unknown" -> editor.answer = { null }
                "field" -> undo.editorChanged()
                "cancelled" -> { undo.prepare(editor).join(); undo.clear() }
            }
            undo.prepare(editor).join()
            if (scenario == "conflict") assertFalse(undo.selectionChanged(8, 8, 1, 1))
            assertFalse(scenario, undo.selectionChanged(1, 1, 8, 8))
        }
    }

    @Test fun fieldChangeDuringSecondCleanupReadStopsFurtherRequests() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there")
        val secondCleanup = PausedRead()
        var selectedReads = 0
        editor.answer = { slice ->
            if (slice.start == slice.end) slice else {
                if (++selectedReads == 3) secondCleanup.pause()
                null
            }
        }
        undo.undo(editor)
        secondCleanup.whilePaused { undo.editorChanged() }
        settle { !undo.busy }

        assertEquals(3, selectedReads)
        assertEquals(listOf(2 to 8), editor.selections)
    }

    @Test fun aMoveAwayDuringCleanupInvalidatesAReadShowingTheHighlight() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there")
        val cleanup = PausedRead()
        var selectedReads = 0
        editor.answer = { slice ->
            if (slice.start == slice.end) slice else if (++selectedReads == 1) null else {
                cleanup.pause()
                slice
            }
        }
        undo.undo(editor)
        cleanup.whilePaused {
            editor.selection = 1 to 1
            undo.selectionChanged(2, 8, 1, 1)
        }
        settle { !undo.busy }

        assertEquals(listOf(2 to 8), editor.selections)
        assertEquals(1 to 1, editor.selection)
    }

    @Test fun slowFirstCleanupExhaustsTheRetryWindow() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there")
        var selectedReads = 0
        editor.answer = { slice ->
            if (slice.start == slice.end) slice else {
                // The slow verification does not consume the separate cleanup window.
                editor.timeMs += if (++selectedReads == 1) 2000 else 1000
                null
            }
        }
        undo.undo(editor)
        settle { !undo.busy }

        assertEquals(2, selectedReads)
        assertEquals(listOf(2 to 8), editor.selections)
    }

    @Test fun retryStartedInsideTheWindowCanFinishLate() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there")
        var selectedReads = 0
        editor.answer = { slice ->
            if (slice.start == slice.end) slice else when (++selectedReads) {
                1 -> null
                2 -> { editor.timeMs += 999; null }
                else -> { editor.timeMs += 2000; slice }
            }
        }
        undo.undo(editor)
        settle { !undo.busy }

        assertEquals(3, selectedReads)
        assertEquals(listOf(2 to 8, 8 to 8), editor.selections)
    }

    @Test fun slowCleanupCanUseAHighlightConfirmedByItsOwnCallback() = runBlocking {
        val editor = slowCleanup { undo ->
            undo.selectionChanged(8, 8, 2, 8)
        }
        editor.commit("!")
        assertEquals("Hi there!", editor.text)
    }

    @Test fun aMatchingHighlightCannotEraseAnInterveningMoveDuringCleanup() = runBlocking {
        val editor = slowCleanup { undo ->
            undo.selectionChanged(8, 8, 1, 1)
            undo.selectionChanged(1, 1, 8, 8)
            undo.selectionChanged(8, 8, 2, 8)
        }
        assertEquals(listOf(2 to 8), editor.selections)
    }

    private suspend fun CoroutineScope.slowCleanup(duringRead: (MicUndo) -> Unit): FakeEditor {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there")
        val cleanup = PausedRead()
        var reads = 0
        editor.answer = { slice ->
            if (slice.start == slice.end) slice else when (++reads) {
                1 -> null
                else -> { cleanup.pause(); slice }
            }
        }
        undo.undo(editor)
        cleanup.whilePaused {
            duringRead(undo)
            editor.timeMs += 1200
        }
        settle { !undo.busy }
        assertEquals(2, reads)
        return editor
    }

    @Test fun separateHighlightAndCollapseSurviveWithAConfirmedStartingCaret() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = cleanupAfterTap(editor)
        undo.prepare(editor).join()

        assertTrue(undo.selectionChanged(1, 1, 2, 8))
        assertTrue(undo.selectionChanged(2, 8, 8, 8))
        var reads = 0
        editor.onRead = { reads++ }
        assertTrue(undo.canInsert(editor))
        assertEquals(1, reads)
        assertFalse(undo.selectionChanged(2, 8, 8, 8))
    }

    @Test fun splitCleanupWithoutAnEarlierTapDoesNotCancelTheNextTake() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there")
        editor.replacement = { null }
        undo.undo(editor)
        settle { !undo.busy }
        undo.prepare(editor).join()

        assertTrue(undo.selectionChanged(8, 8, 2, 8))
        assertTrue(undo.selectionChanged(2, 8, 8, 8))
        assertTrue(undo.canInsert(editor))
    }

    @Test fun cleanupConsumesAnAlreadyReportedAccessibilityCollapse() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there")
        editor.onSelect = { _, next ->
            if (next == 2 to 8) undo.selectionChanged(8, 8, 1, 1)
            if (next == 8 to 8) {
                assertTrue(undo.selectionChanged(1, 1, 2, 8))
                assertTrue(undo.selectionChanged(8, 8, 8, 8))
            }
        }
        undo.undo(editor)
        settle { !undo.busy }
        undo.prepare(editor).join()

        assertFalse(undo.selectionChanged(2, 8, 8, 8))
    }

    @Test fun missingCollapseRequiresAFreshReadAtTheStartingCaret() = runBlocking {
        for (scenario in listOf("caret", "highlight", "moved", "unreadable")) {
            val editor = FakeEditor("Hi")
            val undo = cleanupAfterTap(editor)
            undo.prepare(editor).join()
            assertTrue(undo.selectionChanged(1, 1, 2, 8))
            when (scenario) {
                "highlight" -> editor.selection = 2 to 8
                "moved" -> editor.selection = 1 to 1
                "unreadable" -> editor.answer = { null }
            }
            var reads = 0
            editor.onRead = { reads++ }
            assertEquals(scenario, scenario == "caret", undo.canInsert(editor))
            assertEquals(1, reads)
        }
    }

    @Test fun aMoveBetweenCleanupCallbacksInvalidatesTheExpectedCollapse() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = cleanupAfterTap(editor)
        undo.prepare(editor).join()
        assertTrue(undo.selectionChanged(1, 1, 2, 8))
        assertFalse(undo.selectionChanged(2, 8, 4, 4))
        assertFalse(undo.selectionChanged(2, 8, 8, 8))
    }

    private suspend fun CoroutineScope.commitBeforeCollapse(
        editor: FakeEditor, verification: PausedRead? = null, offerMs: Long = 10_000
    ): MicUndo {
        val undo = cleanupAfterTap(editor, offerMs)
        undo.prepare(editor).join()
        assertTrue(undo.selectionChanged(1, 1, 2, 8))
        assertTrue(undo.canInsert(editor))
        editor.commit("!")
        if (verification != null) editor.answer = { verification.pause(); it }
        undo.committed(editor, "!")
        if (verification == null) settle { undo.visible }
        return undo
    }

    @Test fun lateCleanupCollapsePreservesUndoForTheNewInsertion() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = commitBeforeCollapse(editor)
        undo.selectionChanged(2, 8, 8, 8)
        assertTrue(undo.visible)
        undo.selectionChanged(8, 8, 9, 9)
        assertTrue(undo.visible)

        undo.undo(editor)
        settle { !undo.busy }
        assertEquals("Hi there", editor.text)
        assertEquals(8 to 8, editor.selection)
    }

    @Test fun lateCleanupCollapseDoesNotCancelVerificationOfTheNewInsertion() = runBlocking {
        val editor = FakeEditor("Hi")
        val verification = PausedRead()
        val undo = commitBeforeCollapse(editor, verification)
        verification.whilePaused { assertTrue(undo.selectionChanged(2, 8, 8, 8)) }
        settle { undo.visible }
        undo.clear()
    }

    @Test fun movingFromTheNewCaretToTheCleanupCaretDismissesUndo() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = commitBeforeCollapse(editor)
        editor.selection = 8 to 8
        undo.selectionChanged(9, 9, 8, 8)
        assertFalse(undo.visible)
    }

    @Test fun separateOrBatchedCollapseConsumesTheExpectationOnce() = runBlocking {
        for (end in listOf(8, 9)) {
            val editor = FakeEditor("Hi")
            val undo = commitBeforeCollapse(editor)
            undo.selectionChanged(2, 8, end, end)
            assertTrue(undo.visible)
            undo.selectionChanged(2, 8, 8, 8)
            assertFalse(undo.visible)
        }
    }

    @Test fun aHighlightFirstReportedAfterCommitStillDismissesUndo() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = cleanupAfterTap(editor)
        undo.prepare(editor).join()
        assertTrue(undo.canInsert(editor))
        editor.commit("!")
        undo.committed(editor, "!")
        settle { undo.visible }
        undo.selectionChanged(1, 1, 2, 8)
        assertFalse(undo.visible)
    }

    @Test fun unreportedCollapseDoesNotCarryIntoAnotherRecording() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = commitBeforeCollapse(editor)
        editor.selection = 8 to 8
        undo.prepare(editor).join()
        assertFalse(undo.selectionChanged(2, 8, 8, 8))
    }

    @Test fun lateCleanupCollapseDuringNewUndoPreflightRechecksAndRestores() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = commitBeforeCollapse(editor)
        val preflight = PausedRead()
        var preflightReads = 0
        editor.answer = { slice ->
            if (slice.start == 9 && slice.end == 9 && ++preflightReads == 1) preflight.pause()
            slice
        }

        undo.undo(editor)
        preflight.whilePaused { assertTrue(undo.selectionChanged(2, 8, 8, 8)) }
        settle { !undo.busy }

        assertEquals(2, preflightReads)
        assertEquals("Hi there", editor.text)
        assertEquals(8 to 8, editor.selection)
    }

    @Test fun lateCleanupCollapseDuringNewUndoHighlightDismissesTheOffer() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = commitBeforeCollapse(editor)
        val highlight = PausedRead()
        var highlightReads = 0
        editor.answer = { slice ->
            if (slice.start == 8 && slice.end == 9 && ++highlightReads == 1) highlight.pause()
            slice
        }
        editor.replacement = { error("An ambiguous callback must stop restoration") }

        undo.undo(editor)
        highlight.whilePaused { assertFalse(undo.selectionChanged(8, 8, 8, 8)) }
        settle { !undo.busy }

        assertEquals("Hi there!", editor.text)
        assertEquals(9 to 9, editor.selection)
        assertFalse(undo.visible)
    }

    @Test fun aPriorReselectionCannotHideAUserMoveBeforeTheHighlightApplies() = runBlocking {
        val editor = FakeEditor("Meet Anna today", 5, 9)
        val undo = offer(editor, "Benedict")
        undo.undo(editor)
        settle { !undo.busy }
        undo.prepare(editor).join()
        // The editor batches the first two updates, leaving only the old reselection pending.
        assertTrue(undo.selectionChanged(13, 13, 9, 9))
        assertTrue(undo.canInsert(editor))
        editor.commit("Clara")
        undo.committed(editor, "Clara")
        settle { undo.visible }

        editor.beforeSelect = { next ->
            if (next == 5 to 10) {
                editor.selection = 5 to 9
                assertFalse(undo.selectionChanged(9, 9, 5, 9))
            }
        }
        editor.replacement = { error("The user's selection must stop restoration") }
        undo.undo(editor)
        settle { !undo.busy }

        assertEquals("Meet Clara today", editor.text)
        assertEquals(listOf(5 to 10, 10 to 10), editor.selections.takeLast(2))
        assertFalse(undo.visible)
    }

    @Test fun aPriorReselectionDoesNotCancelAnIdenticalHighlightOfTheNewUndo() = runBlocking {
        val editor = FakeEditor("Meet Anna today", 5, 9)
        val undo = offer(editor, "Benedict")
        undo.undo(editor)
        settle { !undo.busy }
        undo.prepare(editor).join()
        // The old reselection is never reported, and the next word ends where "Anna" did.
        assertTrue(undo.selectionChanged(13, 13, 9, 9))
        assertTrue(undo.canInsert(editor))
        editor.commit("Lucy")
        undo.committed(editor, "Lucy")
        settle { undo.visible }
        assertTrue(undo.selectionChanged(9, 9, 9, 9))

        var highlightAccepted: Boolean? = null
        editor.onSelect = { old, new ->
            // The new highlight has the coordinates of the reselection that is still expected.
            if (new == 5 to 9 && editor.text.contains("Lucy")) {
                highlightAccepted = undo.selectionChanged(old.first, old.second, new.first, new.second)
            }
        }
        undo.undo(editor)
        settle { !undo.busy }

        assertEquals(true, highlightAccepted)
        assertEquals("Meet Anna today", editor.text)
        assertEquals(5 to 9, editor.selection)
        assertFalse(undo.visible)
    }

    @Test fun aPriorUndoDoesNotCancelTheNewUndoRestoreCommit() = runBlocking {
        data class Case(val firstWord: String, val secondWord: String, val oldStart: Int, val oldEnd: Int)
        val cases = listOf(
            Case("Lucy", "Sara", 9, 9),       // Equal-length, Accessibility repeats old end.
            Case("Lucy", "Sara", 5, 9),       // Equal-length, exact highlight-to-caret transition.
            Case("Benedict", "Jonathan", 5, 13) // Same-length non-original, highlight-to-caret.
        )
        for (case in cases) {
            val editor = FakeEditor("Meet Anna today", 5, 9)
            val undo = offer(editor, case.firstWord)
            undo.undo(editor)
            settle { !undo.busy }

            val firstEnd = 5 + case.firstWord.length
            undo.prepare(editor).join()
            // Prior highlight arrives, leaving [highlight, restoredCaret, reselection] pending.
            assertTrue(undo.selectionChanged(firstEnd, firstEnd, 5, firstEnd))
            assertTrue(undo.canInsert(editor))
            editor.commit(case.secondWord)
            undo.committed(editor, case.secondWord)
            settle { undo.visible }

            val restored = PausedRead()
            var paused = false
            editor.answer = { slice ->
                if (slice.text == "Meet Anna today" && slice.start == 9 && !paused) {
                    paused = true
                    restored.pause()
                }
                slice
            }
            var commitAccepted: Boolean? = null
            undo.undo(editor)
            restored.whilePaused {
                commitAccepted = undo.selectionChanged(case.oldStart, case.oldEnd, 9, 9)
            }
            settle { !undo.busy }

            assertEquals(case.toString(), true, commitAccepted)
            assertEquals(case.toString(), "Meet Anna today", editor.text)
            assertEquals(case.toString(), 5 to 9, editor.selection)
            assertFalse(undo.visible)
        }
    }

    @Test fun aPriorCollapseDuringHighlightStillCancelsBeforeCommit() = runBlocking {
        val editor = FakeEditor("Meet Anna today", 5, 9)
        val undo = offer(editor, "Benedict")
        undo.undo(editor)
        settle { !undo.busy }

        undo.prepare(editor).join()
        assertTrue(undo.selectionChanged(13, 13, 5, 13))
        assertTrue(undo.canInsert(editor))
        editor.commit("Jonathan")
        undo.committed(editor, "Jonathan")
        settle { undo.visible }

        val highlight = PausedRead()
        var paused = false
        editor.answer = { slice ->
            if (slice.start == 5 && slice.end == 13 && !paused) {
                paused = true
                highlight.pause()
            }
            slice
        }
        editor.replacement = { error("A prior collapse during highlight must stop restoration") }
        undo.undo(editor)
        highlight.whilePaused { assertFalse(undo.selectionChanged(5, 13, 9, 9)) }
        settle { !undo.busy }

        assertEquals("Meet Jonathan today", editor.text)
        assertEquals(13 to 13, editor.selection)
        assertFalse(undo.visible)
    }

    @Test fun aLateRestoreCommitAfterReselectionKeepsTheRemainingReselectionEcho() = runBlocking {
        val editor = FakeEditor("Meet Anna today", 5, 9)
        val undo = offer(editor, "Benedict")
        undo.undo(editor)
        settle { !undo.busy }

        undo.prepare(editor).join()
        assertTrue(undo.selectionChanged(13, 13, 5, 13))
        assertTrue(undo.canInsert(editor))
        editor.commit("Jonathan")
        undo.committed(editor, "Jonathan")
        settle { undo.visible }

        var commitAccepted: Boolean? = null
        editor.onSelect = { _, new ->
            // Reselection is already queued in echoes when the commit callback arrives.
            if (new == 5 to 9 && editor.text == "Meet Anna today") {
                commitAccepted = undo.selectionChanged(5, 13, 9, 9)
            }
        }
        undo.undo(editor)
        settle { !undo.busy }

        assertEquals(true, commitAccepted)
        assertEquals("Meet Anna today", editor.text)
        assertEquals(5 to 9, editor.selection)

        undo.prepare(editor).join()
        assertTrue(undo.selectionChanged(9, 9, 5, 9))
        assertTrue(undo.canInsert(editor))
        undo.clear()
    }

    @Test fun aCallbackCannotBeHandledBetweenTheRestoreCheckAndItsCommand() = runBlocking {
        for (command in listOf("commit", "reselect")) {
            for (event in listOf("move", "cancel")) {
                val case = "$command:$event"
                val editor = FakeEditor("Meet Anna today", 5, 9)
                val undo = offer(editor, "Benedict")
                val sending = CompletableDeferred<Unit>()
                val attempting = CountDownLatch(1)
                val handled = CountDownLatch(1)
                val handledFirst = AtomicReference<Boolean?>(null)
                // The command is on its way. A callback or cancellation handled now would come too late to stop it.
                val whileSending = {
                    sending.complete(Unit)
                    check(attempting.await(5, TimeUnit.SECONDS))
                    handledFirst.set(handled.await(100, TimeUnit.MILLISECONDS))
                }
                if (command == "commit") editor.replacement = { whileSending(); it }
                else editor.beforeSelect = { if (it == 5 to 9) whileSending() }

                undo.undo(editor)
                withTimeout(5000) { sending.await() }
                // Deliver on the main test thread so undo's finally block cannot race with MicUndo state.
                attempting.countDown()
                if (event == "move") {
                    if (command == "commit") undo.selectionChanged(5, 13, 2, 2)
                    else undo.selectionChanged(9, 9, 2, 2)
                } else {
                    undo.clear()
                }
                handled.countDown()
                settle { !undo.busy }

                assertEquals(case, false, handledFirst.get())
                assertEquals(case, "Meet Anna today", editor.text)
                if (command == "reselect") assertEquals(case, 5 to 9, editor.selection)
                if (event == "move") {
                    // The move ran before finally on the main thread, so delayed echoes were dropped.
                    undo.prepare(editor).join()
                    assertFalse(case, undo.selectionChanged(13, 13, 5, 13))
                    undo.clear()
                }
            }
        }
    }

    @Test fun anUpdateAtTheSharedCaretKeepsTheEchoesOfAnEqualLengthUndo() = runBlocking {
        // A composing update, or the late caret update of the dictation that is being undone.
        for (previous in listOf(9 to 9, 5 to 9)) {
            for (reselected in listOf(false, true)) {
                val case = "$previous reselected=$reselected"
                val editor = FakeEditor("Meet Anna today", 5, 9)
                val undo = offer(editor, "Lucy")
                var accepted: Boolean? = null
                val update = { accepted = undo.selectionChanged(previous.first, previous.second, 9, 9) }
                val restored = PausedRead()
                var reads = 0
                if (reselected) editor.onSelect = { _, new ->
                    if (new == 5 to 9 && editor.text == "Meet Anna today") update()
                } else editor.answer = { slice ->
                    if (slice.text == "Meet Anna today" && ++reads == 1) restored.pause()
                    slice
                }
                undo.undo(editor)
                if (!reselected) restored.whilePaused { update() }
                settle { !undo.busy }
                assertEquals(case, true, accepted)
                assertEquals(case, 5 to 9, editor.selection)

                // Undo's own highlight, commit and reselection are all reported during the next take.
                undo.prepare(editor).join()
                assertTrue(case, undo.selectionChanged(9, 9, 5, 9))
                assertTrue(case, undo.selectionChanged(5, 9, 9, 9))
                assertTrue(case, undo.selectionChanged(9, 9, 5, 9))
                assertTrue(case, undo.canInsert(editor))
                undo.clear()
            }
        }
    }

    @Test fun harmlessPostCommitCallbacksSkippingReselectionKeepRestoreEchoes() = runBlocking {
        data class Case(val name: String, val initial: String, val from: Int, val end: Int, val word: String)
        val longPrefix = "012345678901234567890123456789" // Longer than EditorSlice.CONTEXT (24) to test shifted slices.
        val cases = listOf(
            Case("equalLength", "Meet Anna today", 5, 9, "Lucy"),
            Case("differentLengthShiftedWindow", "${longPrefix}Anna today", longPrefix.length, longPrefix.length + 4, "Benedict"),
            Case("plainInsertion", "Hi", 2, 2, " there")
        )
        for (case in cases) {
            val editor = FakeEditor(case.initial, case.from, case.end)
            val undo = offer(editor, case.word)
            val initialCaret = case.from + case.word.length
            val restoredCaret = case.end
            val checks = List(2) { PausedRead() }
            var restoredReads = 0
            editor.answer = { slice ->
                if (editor.text == case.initial && slice.offset + slice.start == restoredCaret && slice.start == slice.end) {
                    checks.getOrNull(restoredReads++)?.pause()
                }
                slice
            }

            undo.undo(editor)
            for (check in checks) {
                check.whilePaused { assertTrue(case.name, undo.selectionChanged(restoredCaret, restoredCaret, restoredCaret, restoredCaret)) }
            }
            settle { !undo.busy }

            assertEquals(case.name, case.initial, editor.text)
            assertEquals(case.name, restoredCaret to restoredCaret, editor.selection)

            // Cleanup confirmed the restored text at the caret, so unreported highlight and commit echoes survive.
            undo.prepare(editor).join()
            assertTrue(case.name, undo.selectionChanged(initialCaret, initialCaret, case.from, initialCaret))
            assertTrue(case.name, undo.selectionChanged(case.from, initialCaret, restoredCaret, restoredCaret))
            assertTrue(case.name, undo.canInsert(editor))
            undo.clear()
        }
    }

    @Test fun aRestoreCommitReportedDuringCleanupLeavesNoEchoForTheNextTake() = runBlocking {
        data class Case(val initial: String, val from: Int, val end: Int, val word: String)
        val cases = listOf(
            Case("Meet Anna today", 5, 9, "Lucy"),     // Equal-length, the commit repeats the restored caret.
            Case("Meet Anna today", 5, 9, "Benedict"), // Different length, the caret moves.
            Case("Hi", 2, 2, " there")                 // Plain insertion.
        )
        for (case in cases) {
            for (oldEndTwice in listOf(true, false)) {
                val name = "$case:$oldEndTwice"
                val editor = FakeEditor(case.initial, case.from, case.end)
                val undo = offer(editor, case.word)
                val oldEnd = case.from + case.word.length
                val restored = case.end
                // Two restoration checks, then the cleanup read.
                val checks = List(3) { PausedRead() }
                var restoredReads = 0
                editor.answer = { slice ->
                    if (editor.text == case.initial && slice.start == slice.end) checks.getOrNull(restoredReads++)?.pause()
                    slice
                }

                undo.undo(editor)
                for (check in checks.take(2)) {
                    check.whilePaused { assertTrue(name, undo.selectionChanged(restored, restored, restored, restored)) }
                }
                checks[2].whilePaused {
                    assertTrue(name, undo.selectionChanged(oldEnd, oldEnd, case.from, oldEnd))
                    val oldStart = if (oldEndTwice) oldEnd else case.from
                    assertTrue(name, undo.selectionChanged(oldStart, oldEnd, restored, restored))
                }
                settle { !undo.busy }

                assertEquals(name, 4, restoredReads) // The callbacks overtook the first cleanup read.
                assertEquals(name, case.initial, editor.text)
                assertEquals(name, restored to restored, editor.selection)

                // Everything was reported. A harmless update must not make the next take depend on another read.
                undo.prepare(editor).join()
                editor.answer = { null }
                assertTrue(name, undo.selectionChanged(restored, restored, restored, restored))
                assertTrue(name, undo.canInsert(editor))
                undo.clear()
            }
        }
    }

    @Test fun filteredRestoreCommitAtSameCaretDoesNotKeepRestoreEchoes() = runBlocking {
        val editor = FakeEditor("Meet Anna today", 5, 9)
        val undo = offer(editor, "Benedict")
        editor.replacement = { "XXXX" } // Same length and caret as "Anna", different text.

        undo.undo(editor)
        settle { !undo.busy }

        assertEquals("Meet XXXX today", editor.text)
        assertEquals(9 to 9, editor.selection)

        undo.prepare(editor).join()
        assertFalse(undo.selectionChanged(13, 13, 5, 13))
        undo.clear()
    }

    @Test fun multiplePriorEchoesDuringPreflightRepeatTheReadUntilSettled() = runBlocking {
        val editor = FakeEditor("Meet Anna today", 5, 9)
        val undo = offer(editor, "Benedict")
        undo.undo(editor)
        settle { !undo.busy }

        undo.prepare(editor).join()
        assertTrue(undo.selectionChanged(13, 13, 5, 13))
        assertTrue(undo.canInsert(editor))
        editor.commit("Clara")
        undo.committed(editor, "Clara")
        settle { undo.visible }

        val checks = List(2) { PausedRead() }
        var preflightReads = 0
        editor.answer = { slice ->
            if (slice.start == 10 && slice.end == 10) checks.getOrNull(preflightReads++)?.pause()
            slice
        }
        undo.undo(editor)
        checks[0].whilePaused { assertTrue(undo.selectionChanged(5, 13, 9, 9)) }
        checks[1].whilePaused { assertTrue(undo.selectionChanged(9, 9, 5, 9)) }
        settle { !undo.busy }

        assertEquals(3, preflightReads)
        assertEquals("Meet Anna today", editor.text)
        assertEquals(5 to 9, editor.selection)
    }

    @Test fun latePriorCollapseAtThePreflightHandoffIsReadAgain() = runBlocking {
        for (moved in listOf(false, true)) {
            val main = DispatchHook(coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
            val editor = FakeEditor("Hi")
            val undo = CoroutineScope(coroutineContext + main).commitBeforeCollapse(editor)
            val priorSelections = editor.selections.toList()
            var accepted: Boolean? = null
            val preflight = PausedRead()
            var reads = 0
            editor.answer = { if (++reads == 1) preflight.pause(); it }

            undo.undo(editor)
            // A fast read can finish without a handoff. Hold it until Undo waits for it, so that its
            // result is the next dispatch.
            preflight.whilePaused {
                main.beforeNextDispatch.set {
                    if (moved) editor.selection = 8 to 8
                    accepted = undo.selectionChanged(8, 8, 8, 8)
                }
            }
            settle { !undo.busy }

            assertEquals(true, accepted)
            assertEquals(if (moved) "Hi there!" else "Hi there", editor.text)
            assertEquals(if (moved) priorSelections else priorSelections + (8 to 9), editor.selections)
            assertEquals(8 to 8, editor.selection)
        }
    }

    @Test fun composingUpdatesAtTheExpectedCaretDoNotExhaustPreflight() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there")
        val preflight = PausedRead()
        var reads = 0
        editor.answer = { slice ->
            if (slice.start == 8 && slice.end == 8 && ++reads == 1) preflight.pause()
            slice
        }
        undo.undo(editor)
        preflight.whilePaused {
            assertTrue(undo.selectionChanged(8, 8, 8, 8))
            assertTrue(undo.selectionChanged(8, 8, 8, 8))
        }
        settle { !undo.busy }

        assertEquals(1, reads)
        assertEquals("Hi", editor.text)
        assertEquals(2 to 2, editor.selection)
    }

    @Test fun realMoveDisguisedAsLateCollapseDuringNewUndoPreflightAbortsWithoutSelecting() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = commitBeforeCollapse(editor)
        val preflight = PausedRead()
        val priorSelections = editor.selections.toList()
        var preflightReads = 0
        editor.answer = { slice ->
            if (slice.start == 9 && slice.end == 9 && ++preflightReads == 1) preflight.pause()
            slice
        }

        undo.undo(editor)
        preflight.whilePaused {
            editor.selection = 8 to 8
            assertTrue(undo.selectionChanged(2, 8, 8, 8))
        }
        settle { !undo.busy }

        assertEquals("Hi there!", editor.text)
        assertEquals(8 to 8, editor.selection)
        assertEquals(priorSelections, editor.selections)
    }

    @Test fun lateCollapseDuringNewUndoIsConsumedOnlyOnce() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = commitBeforeCollapse(editor)
        val preflight = PausedRead()
        val priorSelections = editor.selections.toList()
        editor.answer = { slice ->
            if (slice.start == 9 && slice.end == 9) preflight.pause()
            slice
        }

        undo.undo(editor)
        preflight.whilePaused {
            assertTrue(undo.selectionChanged(2, 8, 8, 8))
            assertFalse(undo.selectionChanged(2, 8, 8, 8))
        }
        settle { !undo.busy }

        assertEquals("Hi there!", editor.text)
        assertEquals(9 to 9, editor.selection)
        assertEquals(priorSelections, editor.selections)
    }

    @Test fun lateSuccessfulUndoCollapsePreservesNewOfferAndRestores() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there")
        undo.undo(editor)
        settle { !undo.busy }
        assertEquals("Hi", editor.text)
        assertEquals(2 to 2, editor.selection)

        undo.prepare(editor).join()
        assertTrue(undo.selectionChanged(8, 8, 2, 8))
        var checkReads = 0
        editor.onRead = { checkReads++ }
        assertTrue(undo.canInsert(editor))
        assertEquals(1, checkReads)
        editor.onRead = {}

        editor.commit("!")
        undo.committed(editor, "!")
        settle { undo.visible }

        assertTrue(undo.selectionChanged(8, 8, 2, 2))
        assertTrue(undo.visible)
        undo.selectionChanged(2, 2, 3, 3)
        assertTrue(undo.visible)

        undo.undo(editor)
        settle { !undo.busy }
        assertEquals("Hi", editor.text)
        assertEquals(2 to 2, editor.selection)
    }

    @Test fun lateSuccessfulReplacementUndoCallbacksPreserveNewOffer() = runBlocking {
        for (word in listOf("Lucy", "Benedict")) {
            for (batched in listOf(false, true)) {
                val editor = FakeEditor("Meet Anna today", 5, 9)
                val undo = offer(editor, word)
                undo.undo(editor)
                settle { !undo.busy }
                assertEquals("Meet Anna today", editor.text)
                assertEquals(5 to 9, editor.selection)

                val oldEnd = 5 + word.length
                undo.prepare(editor).join()
                assertTrue(undo.selectionChanged(oldEnd, oldEnd, 5, oldEnd))
                assertTrue(undo.canInsert(editor))

                editor.commit("Clara")
                undo.committed(editor, "Clara")
                settle { undo.visible }

                val previousEnd = if (batched) oldEnd else {
                    assertTrue(undo.selectionChanged(oldEnd, oldEnd, 9, 9))
                    assertTrue(undo.visible)
                    9
                }
                assertTrue(undo.selectionChanged(previousEnd, previousEnd, 5, 9))
                assertTrue(undo.visible)
                undo.selectionChanged(9, 9, 10, 10)
                assertTrue(undo.visible)

                // Expectation is exhausted once consumed; a repeat dismisses Undo.
                undo.selectionChanged(previousEnd, previousEnd, 5, 9)
                assertFalse(undo.visible)
            }
        }
    }

    @Test fun aSameCoordinateCallbackDuringInsertionVerificationRequiresAFreshRead() = runBlocking {
        for (moved in listOf(false, true)) {
            val editor = FakeEditor("Meet Anna today", 5, 9)
            val undo = offer(editor, "Lucy")
            undo.undo(editor)
            settle { !undo.busy }
            undo.prepare(editor).join()
            assertTrue(undo.selectionChanged(9, 9, 5, 9))
            val check = PausedRead()
            var reads = 0
            editor.answer = { slice ->
                if (++reads == 1) check.pause()
                slice
            }
            val allowed = async { undo.canInsert(editor) }
            check.whilePaused {
                if (moved) editor.selection = 9 to 9
                assertTrue(undo.selectionChanged(9, 9, 9, 9))
            }

            val canInsert = allowed.await()
            assertEquals(!moved, canInsert)
            assertEquals(2, reads)
            if (canInsert) editor.commit("Clara")
            assertEquals(if (moved) "Meet Anna today" else "Meet Clara today", editor.text)
            undo.clear()
        }
    }

    @Test fun earlySuccessfulHighlightRequiresTheStartingSnapshotAndAFreshRead() = runBlocking {
        for (moved in listOf(false, true)) {
            val editor = FakeEditor("Hi friend", 2)
            val undo = offer(editor, " there")
            undo.undo(editor)
            settle { !undo.busy }
            val startingRead = PausedRead()
            var reads = 0
            editor.answer = { slice ->
                if (++reads == 1) startingRead.pause()
                slice
            }
            val prepare = undo.prepare(editor)
            lateinit var allowed: Deferred<Boolean>
            startingRead.whilePaused {
                if (moved) editor.selection = 2 to 8
                assertTrue(undo.selectionChanged(8, 8, 2, 8))
                allowed = async(start = CoroutineStart.UNDISPATCHED) { undo.canInsert(editor) }
            }
            prepare.join()

            val canInsert = allowed.await()
            assertEquals(!moved, canInsert)
            assertEquals(2, reads)
            if (canInsert) {
                editor.commit("!")
                undo.committed(editor, "!")
                settle { undo.visible }
                assertTrue(undo.selectionChanged(8, 8, 2, 2))
                assertTrue(undo.visible)
            }
            assertEquals(if (moved) "Hi friend" else "Hi! friend", editor.text)
            undo.clear()
        }
    }

    @Test fun lateSuccessfulUndoCallbacksWithoutAStartingSnapshotRequireOnlyAFreshRead() = runBlocking {
        for (scenario in listOf("caret", "moved", "unreadable")) {
            val editor = FakeEditor("Hi")
            val undo = offer(editor, " there")
            undo.undo(editor)
            settle { !undo.busy }
            editor.answer = { null }
            undo.prepare(editor).join()
            editor.answer = { it }
            assertTrue(undo.selectionChanged(8, 8, 2, 8))
            assertTrue(undo.selectionChanged(2, 8, 2, 2))
            when (scenario) {
                "moved" -> editor.selection = 1 to 1
                "unreadable" -> editor.answer = { null }
            }
            var reads = 0
            editor.onRead = { reads++ }
            assertEquals(scenario, scenario == "caret", undo.canInsert(editor))
            assertEquals(1, reads)
            if (scenario == "caret") {
                editor.commit("!")
                undo.committed(editor, "!")
                assertEquals("Hi!", editor.text)
                assertEquals(1, reads) // Without a starting snapshot there is no offer to verify.
                assertFalse(undo.visible)
            }
            undo.clear()
        }
    }

    @Test fun aSelectionMadeWithoutAStartingSnapshotCannotAuthorizeAReplacement() = runBlocking {
        for (startFinished in listOf(true, false)) {
            val editor = FakeEditor("Meet Anna today", 5, 9)
            val undo = offer(editor, "Lucy")
            editor.onSelect = { old, new ->
                // Only the highlight is reported. The collapse and reselection cancel out in one batch.
                if (editor.text.contains("Lucy")) undo.selectionChanged(old.first, old.second, new.first, new.second)
            }
            undo.undo(editor)
            settle { !undo.busy }
            editor.onSelect = { _, _ -> }
            assertEquals("Meet Anna today", editor.text)
            assertEquals(5 to 9, editor.selection)

            // A tap at the end of the word looks like the pending collapse.
            editor.selection = 9 to 9
            assertTrue(undo.selectionChanged(5, 9, 9, 9))
            if (startFinished) {
                editor.answer = { null }
                undo.prepare(editor).join()
                editor.answer = { it }
                // With the starting read already finished as null, selecting a range fails fast.
                editor.selection = 5 to 9
                assertFalse(undo.selectionChanged(9, 9, 5, 9))
            } else {
                val startingRead = PausedRead()
                editor.answer = { startingRead.pause(); null }
                val prepare = undo.prepare(editor)
                startingRead.whilePaused {
                    // Starting read is still in flight; selectionChanged defers to canInsert.
                    editor.selection = 5 to 9
                    assertTrue(undo.selectionChanged(9, 9, 5, 9))
                }
                prepare.join()
                editor.answer = { it }
                assertFalse(undo.canInsert(editor))
            }
            undo.clear()
        }
    }

    @Test fun lateSplitCaretEchoWithInFlightNullStartingReadPassesFreshRead() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = offer(editor, " there")
        undo.undo(editor)
        settle { !undo.busy }

        val startingRead = PausedRead()
        var reads = 0
        editor.answer = { slice ->
            if (++reads == 1) {
                startingRead.pause()
                null
            } else slice
        }
        val prepare = undo.prepare(editor)
        lateinit var allowed: Deferred<Boolean>
        startingRead.whilePaused {
            assertTrue(undo.selectionChanged(8, 8, 2, 8))
            allowed = async(start = CoroutineStart.UNDISPATCHED) { undo.canInsert(editor) }
        }
        prepare.join()

        assertTrue(allowed.await())
        assertEquals(2, reads)
        editor.commit("!")
        undo.committed(editor, "!")
        assertEquals("Hi!", editor.text)
        assertFalse(undo.visible)
        undo.clear()
    }

    @Test fun harmlessCallbacksDuringInsertionVerificationRepeatTheReadUntilTheDeadline() = runBlocking {
        for (scenario in listOf("caret", "preservesEcho", "moved", "deadline", "slowFirstRead")) {
            val editor = FakeEditor("Hi")
            val undo = offer(editor, " there")
            undo.undo(editor)
            settle { !undo.busy }
            undo.prepare(editor).join()
            assertTrue(undo.selectionChanged(8, 8, 2, 8))
            val checks = List(if (scenario == "slowFirstRead") 1 else 2) { PausedRead() }
            var reads = 0
            editor.answer = { slice ->
                checks.getOrNull(reads++)?.pause()
                slice
            }
            val allowed = async { undo.canInsert(editor) }
            // The remaining echo (or a composing update) overtakes the first read.
            checks[0].whilePaused {
                if (scenario == "slowFirstRead") editor.timeMs += 1200
                if (scenario == "preservesEcho") {
                    assertTrue(undo.selectionChanged(2, 2, 2, 2))
                } else {
                    assertTrue(undo.selectionChanged(2, 8, 2, 2))
                }
            }
            if (checks.size > 1) {
                checks[1].whilePaused {
                    when (scenario) {
                        "moved" -> editor.selection = 1 to 1
                        "deadline" -> editor.timeMs += 1200
                    }
                    assertTrue(undo.selectionChanged(2, 2, 2, 2))
                }
            }

            val expectedAllowed = scenario in setOf("caret", "preservesEcho", "slowFirstRead")
            assertEquals(scenario, expectedAllowed, allowed.await())
            val expectedReads = if (scenario == "deadline" || scenario == "slowFirstRead") 2 else 3
            assertEquals(scenario, expectedReads, reads)
            if (scenario == "preservesEcho") {
                // Remaining collapse echo survives committed() after multiple verification retries.
                editor.commit("!")
                undo.committed(editor, "!")
                settle { undo.visible }
                assertTrue(undo.selectionChanged(2, 8, 2, 2))
                assertTrue(undo.visible)
            }
            undo.clear()
        }
    }

    @Test fun aLongBurstOfHarmlessCallbacksIsVerifiedUntilTheDeadline() = runBlocking {
        for (settles in listOf(true, false)) {
            val editor = FakeEditor("Hi")
            val undo = offer(editor, " there")
            undo.undo(editor)
            settle { !undo.busy }
            undo.prepare(editor).join()
            assertTrue(undo.selectionChanged(8, 8, 2, 8))

            // Fast reads, each overtaken by a composing update. Only the clock may end the retries.
            val checks = List(20) { PausedRead() }
            var reads = 0
            editor.answer = { slice ->
                checks.getOrNull(reads++)?.pause()
                slice
            }
            val allowed = async { undo.canInsert(editor) }
            for (check in checks) {
                check.whilePaused {
                    editor.timeMs += if (settles) 30 else 50
                    assertTrue(undo.selectionChanged(2, 2, 2, 2))
                }
            }

            assertEquals(settles, allowed.await())
            assertEquals(if (settles) 21 else 20, reads)
            undo.clear()
        }
    }

    @Test fun unverifiedCommitDoesNotCarryPendingCollapse() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = cleanupAfterTap(editor)
        undo.prepare(editor).join()
        assertTrue(undo.selectionChanged(1, 1, 2, 8))
        editor.commit("!")
        undo.committed(editor, "!")
        settle { undo.visible }

        undo.selectionChanged(2, 8, 8, 8)
        assertFalse(undo.visible)
    }

    @Test fun expiredFailedOrBlankOfferDropsUnreportedCollapse() = runBlocking {
        // Expiry clears the pending collapse before another recording.
        run {
            val editor = FakeEditor("Hi")
            val undo = commitBeforeCollapse(editor, offerMs = 150)
            settle { !undo.visible }
            assertFalse(undo.selectionChanged(2, 8, 8, 8))
            editor.selection = 8 to 8
            undo.prepare(editor).join()
            assertFalse(undo.selectionChanged(2, 8, 8, 8))
        }
        // Failed post-commit verification clears the pending collapse.
        run {
            val editor = FakeEditor("Hi")
            val undo = cleanupAfterTap(editor)
            undo.prepare(editor).join()
            assertTrue(undo.selectionChanged(1, 1, 2, 8))
            assertTrue(undo.canInsert(editor))
            editor.commit("!")
            val failed = CompletableDeferred<Unit>()
            editor.answer = { failed.complete(Unit); null }
            undo.committed(editor, "!")
            withTimeout(5000) { failed.await() }
            delay(50)
            assertFalse(undo.selectionChanged(2, 8, 8, 8))
            editor.answer = { it }
            editor.selection = 8 to 8
            undo.prepare(editor).join()
            assertFalse(undo.selectionChanged(2, 8, 8, 8))
        }
        // A blank commit (no Undo offer created) drops the pending collapse.
        run {
            val editor = FakeEditor("Hi")
            val undo = cleanupAfterTap(editor)
            undo.prepare(editor).join()
            assertTrue(undo.selectionChanged(1, 1, 2, 8))
            assertTrue(undo.canInsert(editor))
            undo.committed(editor, " ")
            assertFalse(undo.selectionChanged(2, 8, 8, 8))
            undo.prepare(editor).join()
            assertFalse(undo.selectionChanged(2, 8, 8, 8))
        }
    }

    @Test fun duplicateOldEndCollapseConsumesTheExpectationOnce() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = commitBeforeCollapse(editor)
        assertTrue(undo.selectionChanged(8, 8, 8, 8))
        assertTrue(undo.visible)
        assertFalse(undo.selectionChanged(2, 8, 8, 8)) // The duplicate-old-end callback consumed it.
        assertFalse(undo.visible)
    }

    @Test fun duplicateOldEndCollapseThenCommitCaretStillAllowsUndo() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = commitBeforeCollapse(editor)
        assertTrue(undo.selectionChanged(8, 8, 8, 8))
        undo.selectionChanged(8, 8, 9, 9)
        assertTrue(undo.visible)

        undo.undo(editor)
        settle { !undo.busy }
        assertEquals("Hi there", editor.text)
        assertEquals(8 to 8, editor.selection)
    }

    @Test fun fieldChangeInvalidatesAPendingInsertionCheck() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = cleanupAfterTap(editor)
        undo.prepare(editor).join()
        assertTrue(undo.selectionChanged(1, 1, 2, 8))
        val check = PausedRead()
        editor.answer = { check.pause(); it }
        val allowed = async { undo.canInsert(editor) }
        check.whilePaused { undo.editorChanged() }
        assertFalse(allowed.await())
        assertFalse(undo.canInsert(editor))
    }

    @Test fun separateHighlightStillRequiresAnAlreadyConfirmedStart() = runBlocking {
        val editor = FakeEditor("Hi")
        val undo = cleanupAfterTap(editor)
        val start = PausedRead()
        editor.answer = { start.pause(); it }
        val reading = undo.prepare(editor)
        start.whilePaused { assertFalse(undo.selectionChanged(1, 1, 2, 8)) }
        reading.join()
        assertFalse(undo.selectionChanged(2, 8, 8, 8))
    }

    @Test fun sameLengthDictationCanReportItsOriginalSelectionDuringPreflight() = runBlocking {
        val editor = FakeEditor("Meet Anna today", 5, 9)
        val undo = offer(editor, "Emma")
        val preflight = PausedRead()
        editor.answer = { slice ->
            if (slice.start == slice.end && slice.text.contains("Emma")) preflight.pause()
            slice
        }
        undo.undo(editor)
        preflight.whilePaused { undo.selectionChanged(5, 9, 9, 9) }
        settle { !undo.busy }

        assertEquals("Meet Anna today", editor.text)
        assertEquals(5 to 9, editor.selection)
    }

    @Test fun equalLengthRestoreRechecksTheAccessibilityCaretBeforeReselecting() = runBlocking {
        checkRestoreCallback("Emma")
    }

    @Test fun differentLengthRestoreRechecksTheAccessibilityCaretBeforeReselecting() = runBlocking {
        checkRestoreCallback("Benedict")
    }

    @Test fun secondAmbiguousRestoreCallbackLeavesTheCaretAndNeverRepeatsTheWrite() = runBlocking {
        checkRestoreCallback("Emma", interruptRetry = true)
    }

    private suspend fun CoroutineScope.checkRestoreCallback(word: String, interruptRetry: Boolean = false) {
        val editor = FakeEditor("Meet Anna today", 5, 9)
        val undo = offer(editor, word)
        val end = 5 + word.length
        val restored = PausedRead()
        val retry = PausedRead()
        var checks = 0
        val writes = mutableListOf<String>()
        editor.replacement = { writes.add(it); it }
        editor.onSelect = { old, new ->
            if (new == 5 to end && editor.text.contains(word)) {
                undo.selectionChanged(old.first, old.second, new.first, new.second)
            }
        }
        editor.answer = { slice ->
            if (slice.text == "Meet Anna today" && slice.start == 9) {
                when (++checks) {
                    1 -> restored.pause()
                    2 -> if (interruptRetry) retry.pause()
                }
            }
            slice
        }
        undo.undo(editor)
        // Accessibility reports the old end twice, even when a range was selected.
        restored.whilePaused { undo.selectionChanged(end, end, 9, 9) }
        if (interruptRetry) retry.whilePaused { undo.selectionChanged(end, end, 9, 9) }
        settle { !undo.busy }

        assertEquals(listOf("Anna"), writes)
        assertEquals("Meet Anna today", editor.text)
        assertEquals(if (interruptRetry) 9 to 9 else 5 to 9, editor.selection)
        assertEquals(if (interruptRetry) 3 else 2, checks) // Failed verification adds one cleanup read.
    }

    /** Pause the editor worker after it captures a snapshot. Deliver callbacks on the test thread. */
    private class PausedRead {
        private val captured = CompletableDeferred<Unit>()
        private val release = CountDownLatch(1)

        fun pause() {
            captured.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
        }

        suspend fun whilePaused(action: () -> Unit) {
            try {
                withTimeout(5000) { captured.await() }
                action()
            } finally {
                release.countDown()
            }
        }
    }

    private class DispatchHook(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
        val beforeNextDispatch = AtomicReference<(() -> Unit)?>(null)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val hook = beforeNextDispatch.getAndSet(null)
            delegate.dispatch(context) {
                hook?.invoke()
                block.run()
            }
        }
    }

    /** Dictates into the editor and waits until Undo is on offer. */
    private suspend fun CoroutineScope.offer(editor: FakeEditor, text: String, offerMs: Long = 10_000): MicUndo {
        val undo = MicUndo(this, offerMs, nanoTime = { TimeUnit.MILLISECONDS.toNanos(editor.timeMs) }) {}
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
        @Volatile var timeMs = 0L
        @Volatile var selection = start to end
        @Volatile var onRead: () -> Unit = {}
        @Volatile var answer: (EditorSlice) -> EditorSlice? = { it }
        @Volatile var replacement: (String) -> String? = { it }
        var beforeSelect: (Pair<Int, Int>) -> Unit = {}
        var onSelect: (Pair<Int, Int>, Pair<Int, Int>) -> Unit = { _, _ -> }
        val selections = mutableListOf<Pair<Int, Int>>()

        override fun read(before: Int, after: Int): EditorSlice? {
            onRead()
            val (start, end) = selection
            val from = maxOf(0, start - before)
            return answer(EditorSlice(text.substring(from, minOf(text.length, end + after)), from, start - from, end - from))
        }

        override fun select(start: Int, end: Int) {
            val next = start to end
            selections += next
            beforeSelect(next)
            if (selectable) {
                val previous = selection
                selection = next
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
