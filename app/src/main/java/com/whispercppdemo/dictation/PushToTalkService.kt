package com.whispercppdemo.dictation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.annotation.RequiresApi
import com.whispercpp.whisper.WhisperContext
import com.whispercppdemo.R
import com.whispercppdemo.WhisperModel
import com.whispercppdemo.dictation.FloatingMicSettings.LOG_TAG
import com.whispercppdemo.dictation.MicGesture.Action
import com.whispercppdemo.recorder.HoldOutcome
import com.whispercppdemo.recorder.HoldSession
import com.whispercppdemo.recorder.HoldSettings
import com.whispercppdemo.recorder.Recorder
import com.whispercppdemo.recorder.SilenceLimit
import com.whispercppdemo.recorder.transcribeLive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class PushToTalkService : AccessibilityService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val preferences by lazy { FloatingMicSettings.preferences(this) }
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            FloatingMicSettings.ENABLED -> updateOverlay(inputMethod?.currentInputEditorInfo)
            FloatingMicSettings.LEFT -> mic?.position()
        }
    }
    private val requested: Boolean
        get() = FloatingMicSettings.requested(this, accessibilityEnabled = true)
    private val unlocked: Boolean
        get() = getSystemService(PowerManager::class.java).isInteractive &&
            !getSystemService(KeyguardManager::class.java).isKeyguardLocked
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) hideMic()
            else updateOverlay(inputMethod?.currentInputEditorInfo)
        }
    }

    private var mic: FloatingMicOverlay? = null
    private val gesture by lazy {
        MicGesture(ViewConfiguration.get(this).scaledTouchSlop, (48 * resources.displayMetrics.density).roundToInt())
    }
    private val undo = MicUndo(scope, redraw = ::updateMic)
    private var model: WhisperContext? = null
    private var modelLoad: Job? = null
    private var recorder: Recorder? = null
    private var dictation: Job? = null
    private var session: HoldSession? = null
    private var retry = false
    private var lastCommitId: Int? = null
    private var startedAt = 0L
    private var ticker: Job? = null

    override fun onCreate() {
        super.onCreate()
        registerReceiver(screen, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }, RECEIVER_NOT_EXPORTED)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        preferences.registerOnSharedPreferenceChangeListener(preferenceListener)
        Log.d(LOG_TAG, "service connected requested=$requested microphone=${FloatingMicSettings.hasMicrophone(this)}")
        updateOverlay(inputMethod?.currentInputEditorInfo)
    }

    override fun onCreateInputMethod(): InputMethod = object : InputMethod(this) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            lastCommitId = null
            undo.editorChanged()
            cancelDictation("editor_started")
            Log.d(LOG_TAG, "editor started eligible=${attribute.allowsDictation()} restarting=$restarting")
            updateOverlay(attribute)
        }

        override fun onFinishInput() {
            lastCommitId = null
            undo.editorChanged()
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
            }
            // Accessibility can report a selection collapse with identical old and new positions.
            if (!undo.selectionChanged(oldSelStart, oldSelEnd, newSelStart, newSelEnd) && session != null) {
                cancelDictation("selection_changed")
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        mic?.position()
    }

    override fun onInterrupt() = cancelDictation("service_interrupted")

    override fun onDestroy() {
        unregisterReceiver(screen)
        preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        hideMic()
        scope.cancel()
        super.onDestroy()
    }

    private fun updateOverlay(editor: EditorInfo?) {
        if (requested && unlocked && editor?.allowsDictation() == true && FloatingMicSettings.hasMicrophone(this)) {
            if (mic == null) {
                mic = FloatingMicOverlay(this, ::touch, ::toggle, { cancelDictation("discard") }, ::undoLast)
                Log.d(LOG_TAG, "overlay shown")
            }
            prepareModel()
            updateMic()
        } else hideMic()
    }

    private fun hideMic() {
        cancelDictation("overlay_hidden")
        mic?.close()
        mic = null
    }

    private fun prepareModel() {
        if (model != null || modelLoad?.isActive == true) return
        modelLoad = scope.launch {
            val startedAt = SystemClock.elapsedRealtime()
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

    private fun touch(event: MotionEvent) {
        val overlay = mic ?: return
        val i = event.actionIndex
        val time = event.eventTime
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                overlay.startDrag()
                perform(gesture.down(event.getPointerId(i), time, event.rawX, event.rawY, overlay.onLeft))
            }
            MotionEvent.ACTION_MOVE -> for (p in 0 until event.pointerCount) {
                perform(gesture.move(event.getPointerId(p), time, event.getRawX(p), event.getRawY(p)))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP ->
                perform(gesture.up(event.getPointerId(i), time, event.getRawX(i), event.getRawY(i)))
            MotionEvent.ACTION_CANCEL -> perform(gesture.cancel())
        }
    }

    // A screen reader click is the same as a short tap.
    private fun toggle() {
        val left = mic?.onLeft ?: return
        val time = SystemClock.uptimeMillis()
        perform(gesture.down(0, time, 0f, 0f, left))
        perform(gesture.up(0, time, 0f, 0f))
    }

    private fun perform(action: Action) {
        when (action) {
            Action.NONE -> return
            Action.START -> if (!beginDictation()) gesture.reset()
            Action.LATCH -> if (session?.interrupted == true) finishDictation()
            Action.FINISH -> finishDictation()
            Action.CANCEL -> cancelDictation("gesture_cancelled")
            Action.MOVE, Action.DROP -> {
                if (dictation?.isActive == true) cancelDictation("reposition", keepDrag = true)
                mic?.move(gesture.deltaY, action == Action.DROP)
            }
            Action.REDRAW -> Unit
        }
        updateMic()
    }

    private fun undoLast() {
        val editor = inputMethod ?: return
        if (!unlocked || !requested || editor.currentInputEditorInfo?.allowsDictation() != true) {
            undo.clear()
            return
        }
        editor.currentInputConnection?.let { undo.undo(ConnectionEditor(it)) }
    }

    private fun beginDictation(): Boolean {
        if (!requested || !unlocked) return rejectPress("unavailable")
        if (recorder != null || undo.busy) return rejectPress("capture_busy")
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
        val settings = WhisperModel.experiment?.settings?.copy(verbatim = true) ?: HoldSettings.floating
        val silence = SilenceLimit(FloatingMicSettings.silenceSeconds(preferences), settings.silenceRms)
        val hold = HoldSession(settings)
        recorder = recording
        session = hold
        retry = false
        val undoEditor = ConnectionEditor(connection)
        undo.prepare(undoEditor)
        startedAt = SystemClock.elapsedRealtime()
        ticker = scope.launch {
            while (true) {
                delay(1000 - (SystemClock.elapsedRealtime() - startedAt) % 1000)
                updateMic()
            }
        }
        val tag = "capture=${recording.id}"
        Log.d(LOG_TAG, "$tag pressed")
        dictation = scope.launch {
            var outcome = HoldOutcome.CANCELLED
            try {
                val result = hold.resolve(onInterrupted = {
                    recording.stop()
                    ticker?.cancel()
                    Log.d(LOG_TAG, "$tag interrupted hands_free=${gesture.handsFree}")
                    if (gesture.handsFree) finishDictation()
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
                        settings = settings,
                        onCaptured = { frame ->
                            if (silence.reached(frame)) scope.launch {
                                if (session === hold && gesture.handsFree) finishDictation()
                            }
                        }
                    )
                }
                // A split Undo notification may still be waiting for its collapse. Check
                // before claiming the result so eligibility is evaluated after any suspension.
                if (result.text.isNotBlank() && !undo.canInsert(undoEditor)) {
                    cancelDictation("selection_changed")
                    return@launch
                }
                outcome = result.outcome
                val eligible = session === hold && requested && unlocked &&
                    FloatingMicSettings.hasMicrophone(this@PushToTalkService) &&
                    editor.currentInputStarted && editor.currentInputConnection != null &&
                    editor.currentInputEditorInfo?.allowsDictation() == true
                if (hold.claim(result, eligible)) {
                    lastCommitId = recording.id
                    connection.commitText(result.text, 1, null)
                    undo.committed(undoEditor, result.text)
                    val elapsed = (System.nanoTime() - checkNotNull(hold.releaseNs)) / 1_000_000
                    Log.d(LOG_TAG, "$tag insert_requested chars=${result.text.length} release_to_insert_ms=$elapsed")
                    if (outcome == HoldOutcome.INTERRUPTED) {
                        Toast.makeText(this@PushToTalkService, R.string.push_to_talk_partial, Toast.LENGTH_LONG).show()
                    }
                } else {
                    undo.clear()
                    retry = eligible && (outcome == HoldOutcome.TIMED_OUT || outcome == HoldOutcome.INTERRUPTED)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                undo.clear()
                outcome = HoldOutcome.FAILED
                retry = true
                showFailure(failure)
            } finally {
                if (session === hold) {
                    ticker?.cancel()
                    recorder = null
                    session = null
                    dictation = null
                    if (!gesture.dragging) gesture.reset()
                    updateMic()
                    val ready = hold.releaseNs?.let { (System.nanoTime() - it) / 1_000_000 }
                    Log.d(LOG_TAG, "$tag outcome=$outcome release_to_ready_ms=$ready")
                }
            }
        }
        return true
    }

    private fun finishDictation() {
        val hold = session ?: return
        if (hold.releaseNs != null) return
        val releasedNs = System.nanoTime()
        gesture.reset()
        ticker?.cancel()
        recorder?.let {
            Log.d(LOG_TAG, "capture=${it.id} released")
            it.stop()
        }
        hold.release(releasedNs)
        updateMic()
    }

    private fun rejectPress(reason: String): Boolean {
        Log.d(LOG_TAG, "press ignored reason=$reason")
        return false
    }

    private fun cancelDictation(reason: String, keepDrag: Boolean = false) {
        if (!keepDrag) {
            gesture.reset()
            mic?.cancelDrag()
        }
        ticker?.cancel()
        undo.clear()
        retry = false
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
        // A cancelled session stays set until the decoder lets go of the worker.
        val hold = session?.takeUnless { it.invalidated }
        val pressed = hold != null && hold.releaseNs == null && !gesture.dragging
        val listening = pressed && hold?.interrupted == false
        val seconds = (SystemClock.elapsedRealtime() - startedAt) / 1000
        val status = when {
            gesture.dragging -> ""
            gesture.cancelZone -> getString(R.string.mic_cancel_hint)
            listening -> getString(R.string.push_to_talk_listening, seconds / 60, seconds % 60)
            pressed -> getString(R.string.push_to_talk_stopped)
            recorder != null || undo.busy -> getString(R.string.push_to_talk_inserting)
            modelLoad?.isActive == true -> getString(R.string.push_to_talk_loading)
            retry -> getString(R.string.push_to_talk_retry)
            else -> ""
        }
        // Locking the screen discards the take, so do not let it time out before the text is inserted.
        button.render(status, listening, gesture.handsFree && listening, undo.visible, keepScreenOn = hold != null)
    }

    private fun showFailure(failure: Exception) {
        Toast.makeText(this, failure.localizedMessage ?: getString(R.string.push_to_talk_error), Toast.LENGTH_LONG).show()
    }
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
