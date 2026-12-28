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
    private var recording = false
    val busy: Boolean get() = attempt != null
    var visible = false
        private set

    // Remote editors can block or decline the request. Never wait on them to start or finish a take.
    private suspend fun snapshot(editor: UndoEditor, extra: Int = 0) =
        withContext(Dispatchers.IO) { editor.read(EditorSlice.CONTEXT + extra, EditorSlice.CONTEXT) }

    fun prepare(editor: UndoEditor): Job {
        clear()
        recording = true
        return scope.launch { before = snapshot(editor) }.also { read = it }
    }

    fun committed(editor: UndoEditor, text: String) {
        val change = before?.afterInserting(text)
        clear()
        if (change == null) return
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
            val caret = pending.cleanupCaret
            if (!recording || caret == null) return true
            delayedEchoes = null
            // Only a snapshot completed before this callback can establish where the take began.
            val initial = before ?: return false
            return next == caret && initial.offset >= 0 && initial.start in 0..initial.text.length &&
                initial.start == initial.end && initial.start == caret.start - initial.offset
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
        val active = Attempt(change)
        attempt = active
        delayedEchoes = null
        redraw()
        active.job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var restored = false
            try {
                if (snapshot(editor, change.length) != change.expected) return@launch
                active.phase = Phase.HIGHLIGHT
                active.echoes.expect(active.highlight)
                editor.select(change.from, change.caret)
                // Keep the final read and request together to avoid a dispatcher hop between them.
                // The editor can still change locally before it applies this separate command.
                restored = withContext(Dispatchers.IO) {
                    val revision = active.verifyHighlight(editor, change) ?: return@withContext false
                    active.echoes.expect(active.restoredCaret)
                    if (!isActive || !active.current(revision)) return@withContext false
                    editor.commit(change.replaced)
                    val afterCommit = active.revision.get()
                    val result = editor.read(EditorSlice.CONTEXT + change.replaced.length, EditorSlice.CONTEXT)
                    if (result != change.restored || !isActive || !active.current(afterCommit)) return@withContext false
                    if (change.replaced.isNotEmpty()) {
                        active.echoes.expect(Selection(change.from, active.restoredCaret.end))
                        editor.select(change.from, active.restoredCaret.end)
                    }
                    true
                }
            } finally {
                try {
                    if (active.phase == Phase.HIGHLIGHT && !restored) withContext(NonCancellable) {
                        unselect(editor, change, active)
                    }
                } finally {
                    val sentSelection = restored || active.echoes.cleanupCaret != null
                    if (sentSelection && !active.selectionMoved && !active.editorChanged) {
                        delayedEchoes = active.echoes
                    }
                    attempt = null
                    clear()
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
            if (now == null || active.revision.get() != revision) return@repeat
            if (!change.stillHighlighted(now)) return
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
        if (recording) delayedEchoes = null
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

    private data class Selection(val start: Int, val end: Int)
    private enum class Phase { PREFLIGHT, HIGHLIGHT, CLEANUP }

    private class Attempt(change: MicEdit) {
        private val cancelled = AtomicBoolean()
        private val initialCaret = Selection(change.caret, change.caret)
        val highlight = Selection(change.from, change.caret)
        val restoredCaret = Selection(change.from + change.replaced.length, change.from + change.replaced.length)
        var echoes = SelectionEchoes(initialCaret)
            private set
        private var lastReported = initialCaret
        val revision = AtomicInteger()
        var phase = Phase.PREFLIGHT
        var job: Job? = null
        var selectionMoved = false
            private set
        var editorChanged = false
        private var echoed = false

        fun onSelection(previous: Selection, next: Selection): Boolean {
            lastReported = next
            val expected = echoes.accept(previous, next)
            // Even an expected highlight can land after cleanup captured a different selection.
            if (!expected || phase == Phase.CLEANUP) revision.incrementAndGet()
            if (expected) {
                echoed = true
                return true
            }
            // Accessibility can report the old end twice. A real collapse can look like
            // a no-op or a delayed dictation callback. Require a fresh read in either case.
            if (previous == next || (!echoed && previous != highlight && next == initialCaret)) return true
            selectionMoved = true
            cancel()
            return false
        }

        fun expectCollapse() {
            echoes = SelectionEchoes(lastReported, cleanupCaret = initialCaret).apply {
                expect(highlight)
                expect(initialCaret)
            }
            selectionMoved = false
        }

        fun current(version: Int) = !cancelled.get() && revision.get() == version

        /** Retry a stale read once. The replacement itself must only be sent once. */
        fun verifyHighlight(editor: UndoEditor, change: MicEdit): Int? {
            repeat(2) {
                if (cancelled.get()) return null
                val version = revision.get()
                val selected = editor.read(EditorSlice.CONTEXT, EditorSlice.CONTEXT)
                if (cancelled.get()) return null
                if (revision.get() == version) return version.takeIf { selected == change.selected }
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
        fun accept(previous: Selection, next: Selection): Boolean {
            val index = positions.indexOf(next)
            if (index < 1 || positions.first() != previous) return false
            positions.subList(0, index).clear()
            return true
        }
    }

    companion object {
        const val UNDO_MS = 5000L
        private const val CLEANUP_READS = 3
        private const val CLEANUP_WINDOW_NS = 1_000_000_000L
    }
}
