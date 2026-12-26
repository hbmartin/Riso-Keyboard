package com.whispercppdemo.bench

import android.graphics.Color
import android.inputmethodservice.InputMethodService
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.whispercpp.whisper.WhisperContext
import com.whispercppdemo.WhisperModel
import com.whispercppdemo.dictation.FloatingMicSettings
import com.whispercppdemo.dictation.allowsDictation
import com.whispercppdemo.recorder.Recorder
import com.whispercppdemo.recorder.transcribeLive
import kotlinx.coroutines.*

/** Test-only, deliberately has no network or editor action (send) button. */
class DictationKeyboard : InputMethodService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var session: DraftSession? = null
    private var job: Job? = null
    private var recorder: Recorder? = null
    private var model: WhisperContext? = null
    private var loading: Job? = null
    private var mode = Display.BACKGROUND
    private var pointer = -1
    private var releasedAt = 0L
    private var mic: Button? = null
    private var draft: TextView? = null
    private var modeButton: Button? = null
    private var error: String? = null

    override fun onEvaluateFullscreenMode() = false
    override fun onCreateInputView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(12, 12, 12, 12)
        }
        draft = TextView(this).apply {
            setTextColor(Color.BLACK)
            textSize = 18f
            maxLines = 3
            minLines = 1
        }.also { root.addView(it) }
        mic = Button(this).apply {
            isAllCaps = false
            minHeight = (76 * resources.displayMetrics.density).toInt()
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> if (startHold()) pointer = e.getPointerId(0)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP ->
                        if (pointer == e.getPointerId(e.actionIndex)) {
                            pointer = -1
                            releasedAt = SystemClock.elapsedRealtime()
                            session?.release()
                            recorder?.stop()
                            render()
                        }
                    MotionEvent.ACTION_CANCEL -> stopHold()
                }
                true
            }
        }.also { root.addView(it) }
        val row = LinearLayout(this)
        fun button(label: String, action: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { action() }
            row.addView(this, LinearLayout.LayoutParams(0, -2, 1f))
        }
        modeButton = button("Mode") {
            mode = when (mode) {
                Display.BACKGROUND -> Display.SEPARATE
                Display.SEPARATE -> Display.INLINE
                else -> Display.BACKGROUND
            }
            render()
        }
        button("Cancel") { stopHold() }
        button("Keyboards") {
            stopHold()
            getSystemService(InputMethodManager::class.java).showInputMethodPicker()
        }
        root.addView(row)
        render()
        return root
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        stopHold()
        super.onStartInput(attribute, restarting)
        error = null
        if (attribute?.allowsDictation() == true && model == null && loading?.isActive != true) {
            loading = scope.launch {
                try {
                    model = WhisperModel.load(assets).context
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    error = "Model unavailable · check lab setup"
                }
                render()
            }
        }
        render()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        render()
    }

    private fun render() {
        val eligible = currentInputEditorInfo?.allowsDictation() == true
        val permission = FloatingMicSettings.hasMicrophone(this)
        modeButton?.text = mode.name.lowercase().replaceFirstChar(Char::uppercase)
        modeButton?.isEnabled = session == null
        mic?.isEnabled = eligible && permission && model != null
        mic?.text = when {
            !eligible -> "Dictation unavailable here"
            !permission -> "Allow microphone in PTT Lab"
            session?.holding == true -> "Listening…"
            session != null -> "Finishing…"
            error != null -> error
            model == null -> "Loading model…"
            else -> "Hold to talk"
        }
    }

    private fun startHold(): Boolean {
        if (session != null) return false
        val ctx = model ?: return false
        val info = currentInputEditorInfo ?: return false
        val connection = currentInputConnection ?: return false
        val settings = WhisperModel.experiment?.settings ?: return false
        val current = DraftSession(mode, connection) { draft?.text = it }
        if (!current.press(info, FloatingMicSettings.hasMicrophone(this))) return false
        error = null
        val capture = Recorder()
        recorder = capture
        session = current
        val start = SystemClock.elapsedRealtime()
        var first = true
        render()
        job = scope.launch {
            try {
                val text = capture.transcribeLive(
                    decode = { audio, _ -> ctx.transcribeWithPrompt(audio, false, true, settings.prompt) },
                    onTranscript = { partial ->
                        if (current.holding) {
                            current.preview(partial)
                            if (first && mode != Display.BACKGROUND && partial.isNotBlank()) {
                                first = false
                                Log.d(TAG, "capture=${capture.id} draft_requested_ms=${SystemClock.elapsedRealtime()-start}")
                            }
                        }
                    }, settings = settings
                )
                if (session === current && current.active && !current.holding &&
                    currentInputEditorInfo?.allowsDictation() == true && currentInputConnection === connection) {
                    val inserted = current.finish(text)
                    Log.d(TAG, "capture=${capture.id} mode=$mode insert_requested=$inserted release_ms=${SystemClock.elapsedRealtime()-releasedAt}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "Try again · hold to talk"
            } finally {
                if (session === current) {
                    current.cancel()
                    session = null
                    recorder = null
                    pointer = -1
                    render()
                }
            }
        }
        return true
    }

    override fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int,
        newSelEnd: Int, candidatesStart: Int, candidatesEnd: Int) {
        if (oldSelStart == newSelStart && oldSelEnd == newSelEnd) return
        val current = session ?: return
        current.selectionChanged(newSelStart, newSelEnd, candidatesEnd)
        if (!current.active) stopHold()
    }

    private fun stopHold() {
        session?.cancel()
        session = null
        pointer = -1
        recorder?.stop()
        recorder = null
        job?.cancel()
        render()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        stopHold()
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
        stopHold()
        super.onFinishInput()
    }

    override fun onDestroy() {
        stopHold()
        scope.cancel()
        super.onDestroy()
    }

    private companion object { const val TAG = "WhisperLabIme" }
}
