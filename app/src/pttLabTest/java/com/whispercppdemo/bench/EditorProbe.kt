package com.whispercppdemo.bench

import android.content.Intent
import android.os.SystemClock
import android.text.InputType
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.whispercppdemo.recorder.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test

/** Exercise the draft adapter against Android's actual EditText input connection.
 * The host drives the lifecycle explicitly. This is not a system keyboard benchmark. */
internal class EditorProbe : AutoCloseable {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val activity = instrumentation.startActivitySync(
        Intent(instrumentation.targetContext, ProbeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    ) as ProbeActivity
    private val field get() = activity.field
    private lateinit var session: DraftSession
    private var pressed = 0L
    private var firstDraft = 0L
    private var released = 0L
    private var shown = false
    private val screen get() = field.text.toString()
    private val composing get() = BaseInputConnection.getComposingSpanStart(field.text) >= 0

    private fun main(block: () -> Unit) {
        var error: Throwable? = null
        instrumentation.runOnMainSync { try { block() } catch (e: Throwable) { error = e } }
        error?.let { throw it }
    }

    private fun reset(mode: Display, selected: Boolean = false, password: Boolean = false,
                      permission: Boolean = true) {
        activity.other.setText("Other field")
        field.inputType = InputType.TYPE_CLASS_TEXT or if (password)
            InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_MULTI_LINE
        field.setText(if (selected) "A old Z" else "A  Z")
        field.requestFocus()
        field.setSelection(2, if (selected) 5 else 2)
        val info = EditorInfo()
        val connection = checkNotNull(field.onCreateInputConnection(info))
        session = DraftSession(mode, connection) { activity.preview.text = it }
        firstDraft = 0L
        released = 0L
        shown = mode in listOf(Display.INLINE, Display.SEPARATE)
        pressed = SystemClock.elapsedRealtimeNanos()
        check(session.press(info, permission) == (!password && permission))
    }

    fun press(path: String) = main { reset(Display.valueOf(path.uppercase())) }
    fun release(atNanos: Long) = main {
        released = atNanos
        session.release()
    }
    fun preview(text: String) = main {
        session.preview(text)
        if (shown && firstDraft == 0L && (activity.preview.text.isNotEmpty() || composing)) {
            firstDraft = SystemClock.elapsedRealtimeNanos()
        }
    }
    fun finish(text: String, result: JSONObject) = main {
        val request = SystemClock.elapsedRealtimeNanos()
        val accepted = session.finish(text)
        val matches = screen == "A $text Z" && !composing
        val confirmed = SystemClock.elapsedRealtimeNanos()
        result.put("commit_accepted", accepted).put("editor_matches", matches)
        if (text.isNotEmpty()) result.put("release_to_request_ms", (request - released) / 1e6)
        if (accepted && matches) result.put("release_to_editor_ms", (confirmed - released) / 1e6)
        if (firstDraft != 0L) result.put("press_to_draft_applied_ms", (firstDraft - pressed) / 1e6)
        result.put("selection", field.selectionStart).put("composing", composing)
            .put("commits", session.commits).put("ready", !session.active)
    }

    private fun edgeSpeech(mode: Display, case: Int): String = runBlocking {
        var calls = 0
        val stream = HoldStream(HoldSettings(), { audio, _ ->
            calls++
            if (case == 3 && calls == 2) {
                // Fire release while a preview is in flight. The remaining frame must drain.
                session.release()
            }
            check(audio.first() > 0)
            if (audio.size == 36 * FRAME_SAMPLES) {
                check(audio.last() > 0)
                "First and last"
            } else if (calls == 1) "First" else "First and"
        }, { partial -> session.preview(partial) })
        repeat(if (case == 1) 1 else 36) { i ->
            val level: Short = when {
                case == 1 -> 0
                case == 2 && (i == 0 || i == 35) -> 128
                else -> 2048
            }
            if (i == 35 || case == 1) session.release()
            stream.feed(ShortArray(FRAME_SAMPLES) { level }, released = !session.holding)
            if (i == 19) {
                if (mode == Display.INLINE) {
                    check(screen == "A First Z" && composing)
                    session.selectionChanged(7, 7, 7)
                } else {
                    check(screen == "A  Z")
                    check((mode == Display.SEPARATE) == activity.preview.text.isNotEmpty())
                }
            }
        }
        val text = stream.finish()
        check(calls == if (case == 1) 0 else 3)
        text
    }

    fun checkCase(mode: Display, case: Int, outcome: JSONObject) = main {
        reset(mode, selected = case == 4, password = case == 9, permission = case != 10)
        when (case) {
            1, 2, 3 -> {
                val text = edgeSpeech(mode, case)
                session.preview("obsolete")
                check(session.finish(text) == (case != 1))
                check(!session.finish("duplicate"))
            }
            4 -> {
                session.preview("wrong")
                session.cancel()
                check(field.selectionStart == 2 && field.selectionEnd == 5)
            }
            5 -> {
                session.preview("wrong")
                field.setSelection(0)
                session.selectionChanged(0, 0, BaseInputConnection.getComposingSpanEnd(field.text))
            }
            6, 7 -> {
                session.preview("wrong")
                if (case == 6) session.release()
                activity.other.requestFocus()
                session.cancel()
                if (case == 7) field.requestFocus()
            }
            8 -> {
                session.release()
                check(!session.press(EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT }, true))
                check(session.finish("First and last"))
            }
            9, 10 -> check(!session.active)
        }
        check(!session.finish("late"))
        check(!composing && activity.preview.text.isEmpty())
        val expected = when (case) {
            2, 3, 8 -> "A First and last Z"
            4 -> "A old Z"
            else -> "A  Z"
        }
        outcome.put("expected", expected).put("actual", screen)
            .put("cursor", field.selectionStart).put("end", field.selectionEnd)
            .put("commits", session.commits).put("closed", !session.active)
            .put("other", activity.other.text.toString())
        check(session.commits == if (case in listOf(2, 3, 8)) 1 else 0)
        check(screen == expected) { "mode=$mode case=$case changed unrelated text" }
        check(activity.other.text.toString() == "Other field")
        reset(mode)
        outcome.put("ready", session.holding)
        session.release()
        check(session.finish("Restored") && screen == "A Restored Z")
    }

    override fun close() = main { activity.finish() }
}

class EditorTest {
    @Test fun interruptions() {
        val args = InstrumentationRegistry.getArguments()
        val requested = args.getString("path")
        val outcomes = mutableListOf<String>()
        EditorProbe().use { probe ->
            for (mode in Display.values().filter { requested == null || it.name.lowercase() == requested }) {
                repeat(2) { pass ->
                    for (case in 1..10) {
                        val row = JSONObject().put("path", mode.name).put("case", case)
                        val error = runCatching { probe.checkCase(mode, case, row) }.exceptionOrNull()
                        outcomes.add(row
                            .put("pass", pass + 1).put("ok", error == null)
                            .put("error", error?.toString()).toString())
                    }
                }
            }
        }
        val root = InstrumentationRegistry.getInstrumentation().targetContext.filesDir
        root.resolve("interruptions.jsonl").writeText(outcomes.joinToString("\n") + "\n")
        check(outcomes.isNotEmpty())
        val failures = outcomes.filter { !JSONObject(it).getBoolean("ok") }
        check(failures.isEmpty()) { failures.take(5).toString() }
    }
}
