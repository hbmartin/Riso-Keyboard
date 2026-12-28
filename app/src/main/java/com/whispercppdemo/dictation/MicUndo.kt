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
    private val redraw: () -> Unit
) {
    private var read: Job? = null
    private var expiry: Job? = null
    private var before: EditorSlice? = null
    private var edit: MicEdit? = null
    private var attempt: Attempt? = null
    private var delayedEchoes: SelectionEchoes? = null
    val busy: Boolean get() = attempt != null
    var visible = false
        private set

    // Remote editors can block or decline the request. Never wait on them to start or finish a take.
    private suspend fun snapshot(editor: UndoEditor, extra: Int = 0) =
        withContext(Dispatchers.IO) { editor.read(EditorSlice.CONTEXT + extra, EditorSlice.CONTEXT) }

    fun prepare(editor: UndoEditor): Job {
        clear()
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

    /** Returns true for selection updates produced by Undo, including delayed editor callbacks. */
    fun selectionChanged(oldStart: Int, oldEnd: Int, start: Int, end: Int): Boolean {
        val previous = Selection(oldStart, oldEnd)
        val next = Selection(start, end)
        val active = attempt
        if (active != null) {
            if (active.echoes.accept(previous, next)) {
                active.echoed = true
                return true
            }
            // The dictation's own caret update can arrive after Undo was tapped, even after the
            // highlight was requested. Until an echo arrives the editor is still expected there.
            if (!active.echoed && next == active.initialCaret) return true
            active.selectionMoved = true
            active.movedTo = next
            active.cancel()
            return false
        }
        if (delayedEchoes?.accept(previous, next) == true) return true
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
                active.selectionRequested = true
                active.echoes.expect(active.highlight)
                editor.select(change.from, change.caret)
                // Keep the final read and request together to avoid a dispatcher hop between them.
                // The editor can still change locally before it applies this separate command.
                restored = withContext(Dispatchers.IO) {
                    if (editor.read(EditorSlice.CONTEXT, EditorSlice.CONTEXT) != change.selected ||
                        !isActive || active.cancelled.get()) return@withContext false
                    active.echoes.expect(active.restoredCaret)
                    editor.commit(change.replaced)
                    val result = editor.read(EditorSlice.CONTEXT + change.replaced.length, EditorSlice.CONTEXT)
                    if (result != change.restored || !isActive || active.cancelled.get()) return@withContext false
                    if (change.replaced.isNotEmpty()) {
                        active.echoes.expect(Selection(change.from, active.restoredCaret.end))
                        editor.select(change.from, active.restoredCaret.end)
                    }
                    true
                }
            } finally {
                try {
                    if (active.selectionRequested && !restored) withContext(NonCancellable) {
                        unselect(editor, change, active)
                    }
                } finally {
                    if (!active.selectionMoved && !active.editorChanged) delayedEchoes = active.echoes
                    attempt = null
                    clear()
                    redraw()
                }
            }
        }
    }

    /** The next key would replace a selected insertion. Leave a cursor that has moved elsewhere alone. */
    private suspend fun unselect(editor: UndoEditor, change: MicEdit, active: Attempt) {
        repeat(CLEANUP_READS) {
            if (active.editorChanged) return
            // A move reported before this read can predate the editor applying the highlight, so only
            // the read can tell where the cursor is. A move reported during it makes the read stale.
            active.movedTo = null
            val now = snapshot(editor)
            if (active.editorChanged) return
            val stale = active.movedTo.let { it != null && it != active.highlight }
            // A timeout cannot establish where the cursor is either. Ask again; never collapse blind.
            if (now == null || stale) return@repeat
            // Nor can an unknown offset.
            if (now.offset >= 0 && Selection(now.offset + now.start, now.offset + now.end) == active.highlight) {
                active.echoes.expect(active.initialCaret)
                editor.select(change.caret, change.caret)
            }
            return
        }
    }

    fun editorChanged() {
        attempt?.editorChanged = true
        delayedEchoes = null
        clear()
    }

    fun clear() {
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

    private class Attempt(change: MicEdit) {
        val cancelled = AtomicBoolean()
        val initialCaret = Selection(change.caret, change.caret)
        val highlight = Selection(change.from, change.caret)
        val restoredCaret = Selection(change.from + change.replaced.length, change.from + change.replaced.length)
        val echoes = SelectionEchoes(initialCaret)
        var job: Job? = null
        var selectionRequested = false
        var selectionMoved = false
        var editorChanged = false
        /** True once the editor has reported one of Undo's own selections. */
        var echoed = false
        /** Where the latest selection update that was not Undo's own put the cursor. */
        var movedTo: Selection? = null

        fun cancel() {
            cancelled.set(true)
            job?.cancel()
        }
    }

    /** Android can skip intermediate selections when it batches callbacks. */
    private class SelectionEchoes(initial: Selection) {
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
    }
}
