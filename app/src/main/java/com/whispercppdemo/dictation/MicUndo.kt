package com.whispercppdemo.dictation

import android.accessibilityservice.InputMethod.AccessibilityInputConnection
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
}

/** The editor calls Undo needs. Commands and reads reach the editor in call order. */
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
    private var selecting = false
    var visible = false
        private set

    // Remote editors can block or decline the request. Never wait on them to start or finish a take.
    private suspend fun snapshot(editor: UndoEditor, extra: Int = 0) =
        withContext(Dispatchers.IO) { editor.read(EditorSlice.CONTEXT + extra, EditorSlice.CONTEXT) }

    fun prepare(editor: UndoEditor) {
        clear()
        read = scope.launch { before = snapshot(editor) }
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

    fun selectionChanged(start: Int, end: Int) {
        val change = edit ?: return
        if (end != change.caret || start != (if (selecting) change.from else change.caret)) clear()
    }

    fun undo(editor: UndoEditor) {
        val change = edit ?: return
        if (!visible) return
        // The tap was in time. A slow editor must not let the offer expire underneath it.
        expiry?.cancel()
        visible = false
        redraw()
        read = scope.launch {
            var highlighted = false
            try {
                if (snapshot(editor, change.length) != change.expected) return@launch
                // Replace an exact range. deleteSurroundingText counts back from the keyboard's composing
                // text instead of the cursor. An editor may ignore the selection, so verify it first.
                selecting = true
                highlighted = true
                editor.select(change.from, change.caret)
                if (snapshot(editor) != change.selected) return@launch
                editor.commit(change.replaced)
                highlighted = false
                if (change.replaced.isNotEmpty()) {
                    editor.select(change.from, change.from + change.replaced.length)
                }
            } finally {
                if (highlighted) withContext(NonCancellable) { unselect(editor, change) }
                if (edit === change) clear()
            }
        }
    }

    /** The next key would replace a selected insertion. Leave a cursor that has moved elsewhere alone. */
    private suspend fun unselect(editor: UndoEditor, change: MicEdit) {
        val now = snapshot(editor)
        if (now == null || (now.offset + now.start == change.from && now.offset + now.end == change.caret)) {
            editor.select(change.caret, change.caret)
        }
    }

    fun clear() {
        read?.cancel()
        expiry?.cancel()
        read = null
        expiry = null
        before = null
        edit = null
        selecting = false
        if (visible) {
            visible = false
            redraw()
        }
    }

    companion object {
        const val UNDO_MS = 5000L
    }
}
