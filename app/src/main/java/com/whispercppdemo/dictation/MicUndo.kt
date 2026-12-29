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
}

/** Undo's editor calls. A read and a subsequent edit are separate editor operations. */
internal interface UndoEditor {
    /** Blocks. Null when the editor declines or takes too long. */
    fun read(before: Int, after: Int): EditorSlice?
    fun select(start: Int, end: Int)
    /** Ends any composing text first, then replaces the selection. */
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
    private var awaitingCollapse: Selection? = null
    private var collapseVerified = false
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
        val caret = awaitingCollapse ?: return recording
        val initial = before ?: return false
        val now = snapshot(editor)
        val verified = recording && before === initial && caret.matches(now)
        if (verified && awaitingCollapse == caret) collapseVerified = true
        return verified
    }

    fun committed(editor: UndoEditor, text: String) {
        val change = before?.afterInserting(text)
        // canInsert verified the selection, but Android can report remaining Undo callbacks after the commit.
        // Keep only the remaining expected transitions for this offer.
        val collapse = if (awaitingCollapse != null && collapseVerified) delayedEchoes else null
        clear()
        if (change == null) return
        delayedEchoes = collapse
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
        if (previous == next) return true // Ordinary composing-region update.
        val pending = delayedEchoes
        if (pending != null && pending.accept(previous, next)) {
            val exhausted = pending.exhausted()
            if (exhausted) delayedEchoes = null
            if (!recording) return true
            val caret = pending.cleanupCaret
            // Only a snapshot completed before this callback can establish where the take began.
            if (caret != null && !caret.matches(before)) {
                delayedEchoes = null
                return false
            }
            if (exhausted) {
                awaitingCollapse = null
                collapseVerified = false
            } else if (caret != null || pending.target().matches(before)) {
                // Keep the remaining transition when Android delivers the updates separately.
                awaitingCollapse = pending.target()
                collapseVerified = false
            }
            return true
        }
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
            try {
                val preflight = withContext(Dispatchers.IO) {
                    active.verify(editor, change.expected, change.length)
                } ?: return@launch
                if (!active.current(preflight)) return@launch
                active.phase = Phase.HIGHLIGHT
                active.echoes.expect(active.highlight)
                editor.select(change.from, change.caret)
                // Keep the final read and request together to avoid a dispatcher hop between them.
                // The editor can still change locally before it applies this separate command.
                restored = withContext(Dispatchers.IO) {
                    val revision = active.verify(editor, change.selected) ?: return@withContext false
                    active.echoes.expect(active.restoredCaret)
                    active.phase = Phase.RESTORE
                    if (!isActive || !active.current(revision)) return@withContext false
                    editor.commit(change.replaced)
                    val afterCommit = active.verify(editor, change.restored, change.replaced.length)
                        ?: return@withContext false
                    if (!isActive || !active.current(afterCommit)) return@withContext false
                    if (change.replaced.isNotEmpty()) {
                        active.echoes.expect(Selection(change.from, active.restoredCaret.end))
                        editor.select(change.from, active.restoredCaret.end)
                    }
                    true
                }
            } finally {
                try {
                    if (active.phase != Phase.PREFLIGHT && !restored) withContext(NonCancellable) {
                        unselect(editor, change, active)
                    }
                } finally {
                    val sentSelection = restored || active.echoes.cleanupCaret != null
                    attempt = null
                    clear()
                    if (sentSelection && !active.selectionMoved && !active.editorChanged) {
                        delayedEchoes = active.echoes
                    }
                    redraw()
                }
            }
        }
    }

    /** The next key would replace a selected insertion. Leave a cursor that has moved elsewhere alone. */
    private suspend fun unselect(editor: UndoEditor, change: MicEdit, active: Attempt) {
        active.phase = Phase.CLEANUP
        val started = nanoTime()
        repeat(CLEANUP_READS) { index ->
            if (active.editorChanged) return
            // The deadline limits retries. An already running editor call can still finish.
            if (index > 0 && nanoTime() - started >= CLEANUP_WINDOW_NS) return
            val revision = active.revision.get()
            val now = snapshot(editor)
            if (active.editorChanged) return
            if (now == null) return@repeat
            val highlighted = change.stillHighlighted(now)
            if (!active.cleanupCurrent(revision, highlighted)) return@repeat
            if (!highlighted) return
            // A tap may have preceded the highlight. Android may combine that highlight and
            // this collapse into a single update from the last reported position.
            active.expectCollapse()
            editor.select(change.caret, change.caret)
            return
        }
    }

    fun editorChanged() {
        attempt?.editorChanged = true
        delayedEchoes = null
        clear()
    }

    fun clear() {
        if (recording || edit != null) delayedEchoes = null
        awaitingCollapse = null
        collapseVerified = false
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

    private enum class Phase { PREFLIGHT, HIGHLIGHT, RESTORE, CLEANUP }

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
        var job: Job? = null
        var selectionMoved = false
            private set
        var editorChanged = false
        private var echoed = false

        fun onSelection(previous: Selection, next: Selection): Boolean {
            lastReported = next
            val expected = echoes.accept(previous, next)
            if (!expected || phase == Phase.CLEANUP) {
                val version = revision.incrementAndGet()
                if (expected && next == highlight) highlightRevision = version
            }
            if (expected) {
                echoed = true
                priorEchoes = null
                return true
            }
            // A late callback from an earlier Undo can still arrive before this attempt's echoes.
            // Keep the revision change so any overlapping read must re-verify the editor state.
            val prior = priorEchoes
            if (!echoed && phase != Phase.CLEANUP && prior != null && prior.accept(previous, next)) {
                if (prior.exhausted()) priorEchoes = null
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
            if (phase == Phase.RESTORE && next == restoredCaret &&
                (previous == initialCaret || previous == highlight)) {
                echoes.confirmLast(restoredCaret)
                priorEchoes = null
                return true
            }
            if (previous == next) return true
            if (!echoed && previous != highlight && next == initialCaret) {
                priorEchoes = null
                return true
            }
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
        }

        fun current(version: Int) = !cancelled.get() && revision.get() == version

        /** Only our own highlight, with no intervening move, can corroborate a cleanup read. */
        fun cleanupCurrent(version: Int, highlighted: Boolean): Boolean {
            val latest = revision.get()
            return latest == version || (highlighted && latest == version + 1 && latest == highlightRevision)
        }

        /** Retry a stale read once. The replacement itself must only be sent once. */
        fun verify(editor: UndoEditor, expected: EditorSlice, extra: Int = 0): Int? {
            repeat(2) {
                if (cancelled.get()) return null
                val version = revision.get()
                val selected = editor.read(EditorSlice.CONTEXT + extra, EditorSlice.CONTEXT)
                if (cancelled.get()) return null
                if (revision.get() == version) return version.takeIf { selected == expected }
            }
            return null
        }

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
        fun confirmLast(selection: Selection) {
            if (positions.last() == selection) positions.subList(0, positions.lastIndex).clear()
        }

        @Synchronized
        fun accept(previous: Selection, next: Selection): Boolean {
            val index = positions.indexOf(next)
            if (index < 1 || positions.first() != previous) return false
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
        private const val CLEANUP_READS = 3
        private const val CLEANUP_WINDOW_NS = 1_000_000_000L
    }
}
