package com.whispercppdemo.dictation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.Toast
import androidx.annotation.RequiresApi
import com.whispercpp.whisper.WhisperContext
import com.whispercppdemo.R
import com.whispercppdemo.WhisperModel
import com.whispercppdemo.dictation.FloatingMicSettings.LOG_TAG
import com.whispercppdemo.recorder.Recorder
import com.whispercppdemo.recorder.HoldSettings
import com.whispercppdemo.recorder.HoldOutcome
import com.whispercppdemo.recorder.HoldSession
import com.whispercppdemo.recorder.transcribeLive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class PushToTalkService : AccessibilityService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val windows by lazy { getSystemService(WindowManager::class.java) }
    private val preferences by lazy { FloatingMicSettings.preferences(this) }
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == FloatingMicSettings.ENABLED) {
            Log.d(LOG_TAG, "service requested=$requested")
            if (!requested) cancelDictation("disabled_in_app")
            updateOverlay(inputMethod?.currentInputEditorInfo)
        }
    }
    private val requested: Boolean
        get() = FloatingMicSettings.requested(this, accessibilityEnabled = true)

    private var mic: Button? = null
    private var model: WhisperContext? = null
    private var modelLoad: Job? = null
    private var recorder: Recorder? = null
    private var dictation: Job? = null
    private var pressedPointer = -1
    private var session: HoldSession? = null
    private var retry = false
    private var lastCommitId: Int? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        preferences.registerOnSharedPreferenceChangeListener(preferenceListener)
        Log.d(LOG_TAG, "service connected requested=$requested microphone=${FloatingMicSettings.hasMicrophone(this)}")
        updateOverlay(inputMethod?.currentInputEditorInfo)
    }

    override fun onCreateInputMethod(): InputMethod = object : InputMethod(this) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            lastCommitId = null
            cancelDictation("editor_started")
            Log.d(LOG_TAG, "editor started eligible=${attribute.allowsDictation()} restarting=$restarting")
            updateOverlay(attribute)
        }

        override fun onFinishInput() {
            lastCommitId = null
            cancelDictation("editor_finished")
            hideMic()
        }

        override fun onUpdateSelection(
            oldSelStart: Int,
            oldSelEnd: Int,
            newSelStart: Int,
            newSelEnd: Int,
            candidatesStart: Int,
            candidatesEnd: Int
        ) {
            if (oldSelStart != newSelStart || oldSelEnd != newSelEnd) {
                lastCommitId?.let { Log.d(LOG_TAG, "capture=$it editor_selection_updated") }
                lastCommitId = null
                cancelDictation("selection_changed")
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() {
        cancelDictation("service_interrupted")
    }

    override fun onDestroy() {
        preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        cancelDictation("service_destroyed")
        hideMic()
        scope.cancel()
        Log.d(LOG_TAG, "service destroyed")
        super.onDestroy()
    }

    private fun updateOverlay(editor: EditorInfo?) {
        if (requested && editor?.allowsDictation() == true && FloatingMicSettings.hasMicrophone(this)) {
            showMic()
            prepareModel()
        } else {
            hideMic()
        }
    }

    private fun prepareModel() {
        if (model != null || modelLoad?.isActive == true) return
        modelLoad = scope.launch {
            val startedAt = SystemClock.elapsedRealtime()
            updateMic()
            try {
                model = WhisperModel.load(assets).context
                Log.d(LOG_TAG, "model ready elapsed_ms=${SystemClock.elapsedRealtime() - startedAt}")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                showFailure(failure)
            } finally {
                modelLoad = null
                updateMic()
            }
        }
        updateMic()
    }

    private fun showMic() {
        if (mic != null) return
        val button = Button(this).apply {
            textSize = 12f
            isAllCaps = false
            setPadding(dp(8), 0, dp(8), 0)
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (beginDictation()) {
                            pressedPointer = event.getPointerId(0)
                            updateMic()
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                        if (event.getPointerId(event.actionIndex) == pressedPointer) {
                            pressedPointer = -1
                            val releasedNs = System.nanoTime()
                            recorder?.let {
                                Log.d(LOG_TAG, "capture=${it.id} released")
                                it.stop()
                            }
                            session?.release(releasedNs)
                            updateMic()
                            view.performClick()
                        }
                    }
                    MotionEvent.ACTION_CANCEL -> cancelDictation("gesture_cancelled")
                }
                true
            }
        }
        val layout = WindowManager.LayoutParams(
            dp(110),
            dp(52),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            x = dp(12)
            title = "Whisper floating mic"
        }
        windows.addView(button, layout)
        mic = button
        updateMic()
        Log.d(LOG_TAG, "overlay shown")
    }

    private fun hideMic() {
        mic?.let {
            windows.removeViewImmediate(it)
            Log.d(LOG_TAG, "overlay hidden")
        }
        mic = null
    }

    private fun beginDictation(): Boolean {
        if (!requested) return rejectPress("disabled_in_app")
        if (recorder != null) return rejectPress("capture_busy")
        val editor = inputMethod ?: return rejectPress("input_method_unavailable")
        if (!editor.currentInputStarted || editor.currentInputEditorInfo?.allowsDictation() != true) {
            return rejectPress("editor_unavailable")
        }
        val connection = editor.currentInputConnection ?: return rejectPress("input_connection_unavailable")
        if (!FloatingMicSettings.hasMicrophone(this)) {
            Toast.makeText(this, R.string.push_to_talk_permission, Toast.LENGTH_SHORT).show()
            return rejectPress("microphone_permission_missing")
        }
        val context = model ?: run {
            prepareModel()
            return rejectPress("model_loading")
        }
        val recording = Recorder()
        val settings = WhisperModel.experiment?.settings ?: HoldSettings.floating
        val hold = HoldSession(settings)
        recorder = recording
        session = hold
        retry = false
        val tag = "capture=${recording.id}"
        Log.d(LOG_TAG, "$tag pressed")
        dictation = scope.launch {
            var outcome = HoldOutcome.CANCELLED
            try {
                val result = hold.resolve(onInterrupted = {
                    recording.stop()
                    Log.d(LOG_TAG, "$tag interrupted while_pressed=${pressedPointer != -1}")
                    updateMic()
                }) {
                    recording.transcribeLive(
                        decode = { audio, _ ->
                            context.decodeHold(audio, settings.prompt, hold.control,
                                settings.segmentTimeoutMs, settings.noFallback) { trace ->
                                Log.d(LOG_TAG, "$tag status=${trace.status} attempts=${trace.attempts} " +
                                    "fallbacks=${trace.fallbacks} abort_latency_ms=${trace.abortLatencyMs}")
                            }
                        },
                        onTranscript = {},
                        previewWhileRecording = settings.previews,
                        settings = settings
                    )
                }
                outcome = result.outcome
                val eligible = session === hold && requested && FloatingMicSettings.hasMicrophone(this@PushToTalkService) &&
                    editor.currentInputStarted && editor.currentInputConnection != null &&
                    editor.currentInputEditorInfo?.allowsDictation() == true
                if (hold.claim(result, eligible)) {
                    val text = result.text.lineSequence().map(String::trim).filter(String::isNotEmpty).joinToString(" ")
                    lastCommitId = recording.id
                    connection.commitText(text, 1, null)
                    val elapsed = (System.nanoTime() - checkNotNull(hold.releaseNs)) / 1_000_000
                    Log.d(LOG_TAG, "$tag insert_requested chars=${text.length} release_to_insert_ms=$elapsed")
                    if (outcome == HoldOutcome.INTERRUPTED) {
                        Toast.makeText(this@PushToTalkService, R.string.push_to_talk_partial, Toast.LENGTH_LONG).show()
                    }
                } else if (eligible && (outcome == HoldOutcome.TIMED_OUT || outcome == HoldOutcome.INTERRUPTED)) {
                    retry = true
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                outcome = HoldOutcome.FAILED
                retry = true
                showFailure(failure)
            } finally {
                if (session === hold) {
                    recorder = null
                    session = null
                    pressedPointer = -1
                    updateMic()
                    val ready = hold.releaseNs?.let { (System.nanoTime() - it) / 1_000_000 }
                    Log.d(LOG_TAG, "$tag outcome=$outcome release_to_ready_ms=$ready")
                }
            }
        }
        return true
    }

    private fun rejectPress(reason: String): Boolean {
        Log.d(LOG_TAG, "press ignored reason=$reason")
        return false
    }

    private fun cancelDictation(reason: String) {
        pressedPointer = -1
        session?.cancel()
        recorder?.let {
            Log.d(LOG_TAG, "capture=${it.id} cancelled reason=$reason")
            it.stop()
        }
        dictation?.cancel()
        updateMic()
    }

    private fun updateMic() {
        val button = mic ?: return
        val stopped = session?.interrupted == true && pressedPointer != -1
        val listening = pressedPointer != -1 && !stopped
        button.setText(
            when {
                stopped -> R.string.push_to_talk_stopped
                listening -> R.string.push_to_talk_listening
                recorder != null -> R.string.push_to_talk_inserting
                modelLoad?.isActive == true -> R.string.push_to_talk_loading
                retry -> R.string.push_to_talk_retry
                else -> R.string.push_to_talk_hold
            }
        )
        button.setTextColor(if (listening) Color.WHITE else Color.BLACK)
        button.background = GradientDrawable().apply {
            setColor(if (listening) Color.BLACK else Color.WHITE)
            setStroke(dp(2), Color.BLACK)
            cornerRadius = dp(12).toFloat()
        }
    }

    private fun showFailure(failure: Exception) {
        Log.w(LOG_TAG, "Dictation failed", failure)
        Toast.makeText(this, failure.localizedMessage ?: getString(R.string.push_to_talk_error), Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (resources.displayMetrics.density * value).roundToInt()
}

internal fun EditorInfo.allowsDictation(): Boolean {
    if (inputType and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT) return false
    return when (inputType and InputType.TYPE_MASK_VARIATION) {
        InputType.TYPE_TEXT_VARIATION_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD -> false
        else -> true
    }
}
