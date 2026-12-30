package com.whispercppdemo.dictation

import android.accessibilityservice.InputMethod.AccessibilityInputConnection
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** A small window around the cursor. All indices are UTF-16, as in InputConnection. */
internal data class EditorSlice(val text: String, val offset: Int, val start: Int, val end: Int) {
    fun afterInserting(value: String): MicEdit? {
        val from = minOf(start, end)
        val to = maxOf(start, end)
        if (offset < 0 || from < 0 || to > text.length || to - from > LIMIT ||
            value.isBlank() || value.length > LIMIT) return null
        val caret = from + value.length
        val expected = EditorSlice(text.replaceRange(from, to, value), offset, caret, caret)
        return MicEdit(expected, offset + from, text.substring(from, to))
    }

    companion object {
        const val LIMIT = 2048
        const val CONTEXT = 24
    }
}

internal data class MicEdit(val expected: EditorSlice, val from: Int, val replaced: String) {
    val caret = expected.offset + expected.end
    val length = caret - from
    val selected = expected.copy(start = from - expected.offset)
    val restored = selected.copy(
        text = selected.text.replaceRange(selected.start, selected.end, replaced),
        start = selected.start + replaced.length,
        end = selected.start + replaced.length
    )

    // Autocorrection outside the selection is harmless for cleanup, but not for restoration.
    fun stillHighlighted(now: EditorSlice): Boolean =
        now.offset >= 0 && now.start >= 0 && now.end <= now.text.length &&
            now.start == from - now.offset && now.end == caret - now.offset &&
            now.text.regionMatches(now.start, selected.text, selected.start, length)

    // Cleanup reads a smaller window than restore verification, so compare its slice within restored.
    fun stillRestored(now: EditorSlice): Boolean {
        val restoredCaret = from + replaced.length
        val shift = now.offset - restored.offset
        return now.offset >= 0 && now.start >= 0 && now.end <= now.text.length &&
            now.start == restoredCaret - now.offset && now.end == now.start &&
            shift in 0..restored.text.length && now.text.length == restored.text.length - shift &&
            restored.text.regionMatches(shift, now.text, 0, now.text.length)
    }
}

/** Undo's editor calls. A read and a subsequent edit are separate editor operations. */
internal interface UndoEditor {
    /** Blocks. Null when the editor declines or takes too long. */
    fun read(before: Int, after: Int): EditorSlice?
    /** Must not wait on the main thread; may run under the attempt lock shared with callbacks. */
    fun select(start: Int, end: Int)
    /** Ends any composing text first, then replaces the selection. Must not wait on the main thread. */
    fun commit(text: String)
}

@RequiresApi(33)
internal class ConnectionEditor(private val connection: AccessibilityInputConnection) : UndoEditor {
    override fun read(before: Int, after: Int) = try {
        connection.getSurroundingText(before, after, 0)
            ?.takeIf { it.text.length <= EditorSlice.LIMIT + 2 * EditorSlice.CONTEXT }
            ?.let { EditorSlice(it.text.toString(), it.offset, it.selectionStart, it.selectionEnd) }
    } catch (_: RuntimeException) {
        null
    }

    override fun select(start: Int, end: Int) = connection.setSelection(start, end)
    override fun commit(text: String) = connection.commitText(text, 1, null)
}

/** Main-thread lifetime. Discard all editor text on expiry, focus change or a new take. */
internal class MicUndo(
    private val scope: CoroutineScope,
    private val offerMs: Long = UNDO_MS,
    private val nanoTime: () -> Long = System::nanoTime,
    private val redraw: () -> Unit
) {
    private var read: Job? = null
    private var expiry: Job? = null
    private var before: EditorSlice? = null
    private var edit: MicEdit? = null
    private var attempt: Attempt? = null
    private var delayedEchoes: SelectionEchoes? = null
    private var selectionToVerify: Selection? = null
    private var recordingRevision = 0
    private var verifiedRevision: Int? = null
    private var recording = false
    val busy: Boolean get() = attempt != null
    var visible = false
        private set

    // Remote editors can block or decline the request. Keep reads off the main thread.
    private suspend fun snapshot(editor: UndoEditor, extra: Int = 0) =
        withContext(Dispatchers.IO) { editor.read(EditorSlice.CONTEXT + extra, EditorSlice.CONTEXT) }

    fun prepare(editor: UndoEditor): Job {
        clear()
        recording = true
        return scope.launch { before = snapshot(editor) }.also { read = it }
    }

    /** A real selection can look like a delayed highlight until the collapse arrives. */
    suspend fun canInsert(editor: UndoEditor): Boolean {
        val selection = selectionToVerify ?: return recording
        verifiedRevision = null
        val startRead = read ?: return false
        if (before == null) startRead.join()
        if (read !== startRead) return false
        val start = before
        // An unanswered starting read leaves no Undo offer, and the fresh read then decides alone. It
        // cannot tell an expected range from one selected during the take, so only a caret may pass.
        if (start == null && selection.start != selection.end) return false
        if (start != null && !selection.matches(start)) return false
        return retryVerify {
            if (!recording || read !== startRead) return@retryVerify false
            val revision = recordingRevision
            val now = snapshot(editor)
            if (!recording || read !== startRead) return@retryVerify false
            if (recordingRevision != revision) return@retryVerify null
            if (!selection.matches(now)) return@retryVerify false
            verifiedRevision = revision
            true
        }
    }

    fun committed(editor: UndoEditor, text: String) {
        val change = before?.afterInserting(text)
        // canInsert verified the selection, but Android can report remaining Undo callbacks after the commit.
        // Keep only the remaining expected transitions for this offer.
        val remaining = if (verifiedRevision == recordingRevision) delayedEchoes else null
        clear()
        if (change == null) return
        delayedEchoes = remaining
        edit = change
        expiry = scope.launch {
            delay(offerMs)
            clear()
        }
        read = scope.launch {
            if (snapshot(editor, change.length) == change.expected) {
                visible = true
                redraw()
            } else clear()
        }
    }

    /** True if the service can keep recording. Also receive updates with identical coordinates. */
    fun selectionChanged(oldStart: Int, oldEnd: Int, start: Int, end: Int): Boolean {
        val previous = Selection(oldStart, oldEnd)
        val next = Selection(start, end)
        attempt?.let { return it.onSelection(previous, next) }
        // Accessibility can report a real move with identical old and new coordinates.
        if (recording) recordingRevision++
        val pending = delayedEchoes
        if (pending != null && pending.accept(previous, next, allowOldEnd = true)) {
            if (pending.exhausted()) delayedEchoes = null
            if (!recording) return true
            val target = pending.target()
            // Aborted Undo cleanup requires an already confirmed starting caret. For a
            // successful Undo, canInsert can wait for an in-flight starting read; if that read
            // already finished without a snapshot, only a caret can still pass.
            val missingRangeStart = before == null && read?.isActive != true && target.start != target.end
            if (missingRangeStart || ((pending.cleanupCaret != null || before != null) && !target.matches(before))) {
                delayedEchoes = null
                return false
            }
            // A consumed echo can still have been a real move. Keep verification required.
            selectionToVerify = target
            return true
        }
        if (previous == next) return true
        delayedEchoes = null
        val change = edit
        if (change != null && next != Selection(change.caret, change.caret)) clear()
        return false
    }

    fun undo(editor: UndoEditor) {
        val change = edit ?: return
        if (!visible || busy) return
        expiry?.cancel()
        visible = false
        val active = Attempt(change, delayedEchoes)
        attempt = active
        delayedEchoes = null
        redraw()
        active.job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var restored = false
            var commitConfirmed = false
            try {
                if (!verifyPreflight(editor, change, active)) return@launch
                active.phase = Phase.HIGHLIGHT
                active.echoes.expect(active.highlight)
                editor.select(change.from, change.caret)
                // Keep the final read and request together to avoid a dispatcher hop between them.
                // The editor can still change locally before it applies this separate command.
                restored = withContext(Dispatchers.IO) {
                    val revision = active.verify(editor, change.selected) ?: return@withContext false
                    if (!isActive || !active.sendRestore(revision, active.restoredCaret) {
                            editor.commit(change.replaced)
                        }) return@withContext false
                    val afterCommit = active.verify(editor, change.restored, change.replaced.length)
                        ?: return@withContext false
                    if (!isActive) return@withContext false
                    if (change.replaced.isEmpty()) return@withContext active.current(afterCommit)
                    val original = Selection(change.from, active.restoredCaret.end)
                    active.sendRestore(afterCommit, original) {
                        editor.select(original.start, original.end)
                    }
                }
            } finally {
                try {
                    if (active.phase != Phase.PREFLIGHT && !restored) withContext(NonCancellable) {
                        commitConfirmed = unselect(editor, change, active)
                    }
                } finally {
                    val sentSelection = restored || commitConfirmed || active.echoes.cleanupCaret != null
                    attempt = null
                    clear()
                    if (sentSelection && !active.selectionMoved && !active.editorChanged &&
                        !active.echoes.exhausted()) {
                        delayedEchoes = active.echoes
                    }
                    redraw()
                }
            }
        }
    }

    private suspend fun verifyPreflight(editor: UndoEditor, change: MicEdit, active: Attempt): Boolean =
        retryVerify {
            if (active.isCancelled) return@retryVerify false
            val revision = active.revision.get()
            val now = snapshot(editor, change.length)
            if (active.isCancelled) return@retryVerify false
            // Check after returning to Main, where selection callbacks can overtake the read.
            if (active.current(revision)) now == change.expected else null
        }

    private suspend inline fun retryVerify(step: () -> Boolean?): Boolean {
        val started = nanoTime()
        var reads = 0
        while (true) {
            step()?.let { return it }
            // Expected echoes and composing updates overtake a read as well. Only a settled read
            // can decide. After two immediate reads, pause between retries until the deadline. Do not
            // limit their number as well: fast reads would use it up long before a burst settles.
            if (++reads >= VERIFY_READS) {
                if (nanoTime() - started >= VERIFY_WINDOW_NS) return false
                delay(VERIFY_RETRY_MS)
                if (nanoTime() - started >= VERIFY_WINDOW_NS) return false
            }
        }
    }

    /**
     * The next key would replace a selected insertion. Leave a cursor that has moved elsewhere alone.
     * Returns true if a restore commit is confirmed settled at the restored caret with no highlight left.
     */
    private suspend fun unselect(editor: UndoEditor, change: MicEdit, active: Attempt): Boolean {
        active.phase = Phase.CLEANUP
        val started = nanoTime()
        repeat(CLEANUP_READS) { index ->
            if (active.editorChanged) return false
            // The deadline limits retries. An already running editor call can still finish.
            if (index > 0 && nanoTime() - started >= CLEANUP_WINDOW_NS) return false
            val revision = active.revision.get()
            val now = snapshot(editor)
            if (active.editorChanged) return false
            if (now == null) return@repeat
            val highlighted = change.stillHighlighted(now)
            if (!active.cleanupCurrent(revision, highlighted)) return@repeat
            if (!highlighted) {
                return active.restoreSent && active.echoes.target() == active.restoredCaret && change.stillRestored(now)
            }
            // A tap may have preceded the highlight. Android may combine that highlight and
            // this collapse into a single update from the last reported position.
            active.expectCollapse()
            editor.select(change.caret, change.caret)
            return false
        }
        return false
    }

    fun editorChanged() {
        attempt?.editorChanged = true
        delayedEchoes = null
        clear()
    }

    fun clear() {
        if (recording || edit != null) delayedEchoes = null
        selectionToVerify = null
        verifiedRevision = null
        recording = false
        read?.cancel()
        expiry?.cancel()
        attempt?.cancel()
        read = null
        expiry = null
        before = null
        edit = null
        if (visible) {
            visible = false
            redraw()
        }
    }

    private data class Selection(val start: Int, val end: Int) {
        fun matches(slice: EditorSlice?): Boolean =
            slice != null && slice.offset >= 0 && slice.start in 0..slice.end && slice.end <= slice.text.length &&
                slice.start == start - slice.offset && slice.end == end - slice.offset
    }

    private enum class Phase { PREFLIGHT, HIGHLIGHT, CLEANUP }

    private class Attempt(change: MicEdit, private var priorEchoes: SelectionEchoes? = null) {
        private val cancelled = AtomicBoolean()
        private val initialCaret = Selection(change.caret, change.caret)
        val highlight = Selection(change.from, change.caret)
        val restoredCaret = Selection(change.from + change.replaced.length, change.from + change.replaced.length)
        var echoes = SelectionEchoes(initialCaret)
            private set
        private var lastReported = initialCaret
        val revision = AtomicInteger()
        private var highlightRevision = -1
        @Volatile var phase = Phase.PREFLIGHT
        /** Stays set during cleanup, where Android can still report the restore commit. */
        var restoreSent = false
            private set
        var job: Job? = null
        var selectionMoved = false
            private set
        var editorChanged = false
        private var echoed = false

        val isCancelled: Boolean get() = cancelled.get()

        @Synchronized
        fun onSelection(previous: Selection, next: Selection): Boolean {
            lastReported = next
            // An earlier Undo can expect the same transition as this attempt's own command, which
            // then explains the callback. The reads before each write still verify the editor.
            val expected = echoes.accept(previous, next, allowOldEnd = echoes.cleanupCaret != null)
            val restoreCommit = restoreSent && next == restoredCaret &&
                (previous == initialCaret || previous == highlight)
            val prior = priorEchoes
            if (!expected && !restoreCommit && phase != Phase.CLEANUP && prior != null &&
                prior.accept(previous, next, allowOldEnd = true)) {
                revision.incrementAndGet()
                if (prior.exhausted()) priorEchoes = null
                if (phase == Phase.PREFLIGHT) return true
                // The queued highlight can hide a real move that looks like this callback.
                return moved()
            }
            if (phase == Phase.PREFLIGHT && previous == initialCaret && next == initialCaret) return true
            if (!expected || phase == Phase.CLEANUP) {
                val version = revision.incrementAndGet()
                if (expected && next == highlight) highlightRevision = version
            }
            if (expected) {
                echoed = true
                priorEchoes = null
                return true
            }
            // Before select(), an equal-length replacement can report the original range.
            if (phase == Phase.PREFLIGHT && previous == highlight && next == initialCaret &&
                initialCaret == restoredCaret) {
                priorEchoes = null
                return true
            }
            // Accessibility may report the old end twice. Consume the commit notification
            // but keep the revision change so an overlapping restoration check must retry.
            if (restoreCommit) {
                echoes.confirm(restoredCaret)
                priorEchoes = null
                return true
            }
            if (previous == next) return true
            if (!echoed && previous != highlight && next == initialCaret) {
                priorEchoes = null
                return true
            }
            return moved()
        }

        private fun moved(): Boolean {
            selectionMoved = true
            cancel()
            return false
        }

        fun expectCollapse() {
            priorEchoes = null
            echoes = SelectionEchoes(lastReported, cleanupCaret = initialCaret).apply {
                expect(highlight)
                expect(initialCaret)
            }
            selectionMoved = false
            restoreSent = false
        }

        fun current(version: Int) = !cancelled.get() && revision.get() == version

        /** Check and send as one step, so a move or cancellation cannot be handled in between and missed. */
        @Synchronized
        fun sendRestore(version: Int, echo: Selection, command: () -> Unit): Boolean {
            if (!current(version)) return false
            echoes.expect(echo)
            restoreSent = true
            command()
            return true
        }

        /** Only our own highlight, with no intervening move, can corroborate a cleanup read. */
        fun cleanupCurrent(version: Int, highlighted: Boolean): Boolean {
            val latest = revision.get()
            return latest == version || (highlighted && latest == version + 1 && latest == highlightRevision)
        }

        /** Retry a stale read once. The replacement itself must only be sent once. */
        fun verify(editor: UndoEditor, expected: EditorSlice, extra: Int = 0): Int? {
            repeat(VERIFY_READS) {
                if (cancelled.get()) return null
                val version = revision.get()
                val selected = editor.read(EditorSlice.CONTEXT + extra, EditorSlice.CONTEXT)
                if (cancelled.get()) return null
                if (revision.get() == version) return version.takeIf { selected == expected }
            }
            return null
        }

        @Synchronized
        fun cancel() {
            cancelled.set(true)
            job?.cancel()
        }
    }

    /** Android can skip intermediate selections when it batches callbacks. */
    private class SelectionEchoes(initial: Selection, val cleanupCaret: Selection? = null) {
        private val positions = mutableListOf(initial)

        @Synchronized
        fun expect(selection: Selection) {
            if (positions.last() != selection) positions.add(selection)
        }

        @Synchronized
        fun confirm(selection: Selection) {
            // After an equal-length replacement the caret starts and ends at the same place. Until the
            // highlight is reported, an update there does not show that the commit was reported either.
            // If Android did coalesce highlight and commit, leaving this suffix only keeps extra echoes
            // that preflight and canInsert still verify against fresh reads.
            if (positions.first() == selection) return
            val index = positions.lastIndexOf(selection)
            if (index > 0) positions.subList(0, index).clear()
        }

        @Synchronized
        fun accept(previous: Selection, next: Selection, allowOldEnd: Boolean = false): Boolean {
            val first = positions.first()
            if (first == previous && previous == next) return false
            if (first != previous && (!allowOldEnd || previous != Selection(first.end, first.end))) return false
            // The same range can occur again after a collapse and reselection.
            val index = (1 until positions.size).firstOrNull { positions[it] == next } ?: return false
            positions.subList(0, index).clear()
            return true
        }

        @Synchronized
        fun target(): Selection = positions.last()

        @Synchronized
        fun exhausted(): Boolean = positions.size <= 1
    }

    companion object {
        const val UNDO_MS = 5000L
        private const val VERIFY_READS = 2
        private const val VERIFY_RETRY_MS = 25L
        private const val VERIFY_WINDOW_NS = 1_000_000_000L
        private const val CLEANUP_READS = 3
        private const val CLEANUP_WINDOW_NS = 1_000_000_000L
    }
}
