package com.whispercppdemo.bench

import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.whispercppdemo.dictation.allowsDictation

internal enum class Display { FLOATING, BACKGROUND, SEPARATE, INLINE }

/** One press owns one connection. Never acquire a different editor to deliver a late result. */
internal class DraftSession(
    private val display: Display,
    private val connection: InputConnection,
    private val show: (String) -> Unit
) {
    private enum class State { IDLE, DOWN, RELEASED, CLOSED }
    private var state = State.IDLE
    private var composing = false
    private var fallback = false
    private var last = ""
    var commits = 0
        private set
    val holding get() = state == State.DOWN
    val active get() = holding || state == State.RELEASED

    fun press(info: EditorInfo, permission: Boolean): Boolean {
        if (state != State.IDLE || !permission || !info.allowsDictation()) return false
        state = State.DOWN
        // Never replace a selected phrase until release. Cancel must preserve its text.
        fallback = display == Display.INLINE && (info.initialSelStart != info.initialSelEnd ||
            !connection.getSelectedText(0).isNullOrEmpty())
        return true
    }

    fun preview(value: String) {
        val text = value.asPhrase()
        if (!holding || text.isEmpty() || text == last) return
        last = text
        when (display) {
            Display.BACKGROUND, Display.FLOATING -> Unit
            Display.SEPARATE -> show(text)
            Display.INLINE -> {
                if (!fallback) {
                    composing = true
                    if (!connection.setComposingText(text, 1)) {
                        composing = false
                        fallback = true
                    }
                }
                if (fallback) show(text)
            }
        }
    }

    fun release() {
        if (holding) state = State.RELEASED
    }

    fun finish(value: String): Boolean {
        if (state != State.RELEASED) return false
        val text = if (display == Display.FLOATING) value else value.asPhrase()
        if (text.isBlank()) {
            cancel()
            return false
        }
        state = State.CLOSED
        show("")
        val accepted = connection.commitText(text, 1)
        if (accepted) commits++
        if (!accepted && composing) {
            connection.setComposingText("", 1)
            connection.finishComposingText()
        }
        composing = false
        return accepted
    }

    fun selectionChanged(start: Int, end: Int, composingEnd: Int) {
        if (!active || composing && start == end && end == composingEnd && end >= 0) return
        // A selection update with no composing span means that we no longer own a draft.
        if (composingEnd < 0) composing = false
        cancel()
    }

    fun cancel() {
        if (!active) return
        state = State.CLOSED
        if (composing) {
            connection.setComposingText("", 1)
            connection.finishComposingText()
            composing = false
        }
        show("")
    }
}

internal fun String.asPhrase() = lineSequence().map(String::trim).filter(String::isNotEmpty).joinToString(" ")
