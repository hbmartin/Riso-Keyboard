package com.whispercppdemo.dictation

import android.accessibilityservice.InputMethod.AccessibilityInputConnection
import android.os.SystemClock
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

/** Main-thread lifetime. Discard all editor text on expiry, focus change or a new take. */
@RequiresApi(33)
internal class MicUndo(private val scope: CoroutineScope, private val redraw: () -> Unit) {
    private var read: Job? = null
    private var expiry: Job? = null
    private var before: EditorSlice? = null
    private var edit: MicEdit? = null
    private var deadline = 0L
    private var selecting = false
    var visible = false
        private set

    // Remote editors can block or decline the request. Never wait on them to start or finish a take.
    private suspend fun snapshot(connection: AccessibilityInputConnection, extra: Int = 0) =
        withContext(Dispatchers.IO) {
            try {
                connection.getSurroundingText(EditorSlice.CONTEXT + extra, EditorSlice.CONTEXT, 0)
                    ?.takeIf { it.text.length <= EditorSlice.LIMIT + 2 * EditorSlice.CONTEXT }
                    ?.let { EditorSlice(it.text.toString(), it.offset, it.selectionStart, it.selectionEnd) }
            } catch (_: RuntimeException) {
                null
            }
        }

    fun prepare(connection: AccessibilityInputConnection) {
        clear()
        read = scope.launch { before = snapshot(connection) }
    }

    fun committed(connection: AccessibilityInputConnection, text: String) {
        val change = before?.afterInserting(text)
        clear()
        if (change == null) return
        edit = change
        deadline = SystemClock.elapsedRealtime() + UNDO_MS
        expiry = scope.launch {
            delay(UNDO_MS)
            clear()
        }
        read = scope.launch {
            if (snapshot(connection, change.length) == change.expected && current(change)) {
                visible = true
                redraw()
            } else clear()
        }
    }

    private fun current(change: MicEdit) = edit === change && SystemClock.elapsedRealtime() < deadline

    fun selectionChanged(start: Int, end: Int) {
        val change = edit ?: return
        if (end != change.caret || start != (if (selecting) change.from else change.caret)) clear()
    }

    fun undo(connection: AccessibilityInputConnection) {
        val change = edit ?: return
        if (!visible || !current(change)) return
        visible = false
        redraw()
        read = scope.launch {
            try {
                if (snapshot(connection, change.length) != change.expected || !current(change)) return@launch
                if (change.replaced.isEmpty()) {
                    connection.deleteSurroundingText(change.length, 0)
                } else {
                    // An editor may ignore setSelection. Never paste the old text at an unverified cursor.
                    selecting = true
                    connection.setSelection(change.from, change.caret)
                    if (snapshot(connection) != change.selected || !current(change)) return@launch
                    connection.commitText(change.replaced, 1, null)
                    connection.setSelection(change.from, change.from + change.replaced.length)
                }
            } finally {
                if (edit === change) clear()
            }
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
