package com.whispercppdemo.dictation

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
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
import com.whispercppdemo.recorder.Recorder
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

    private var mic: Button? = null
    private var model: WhisperContext? = null
    private var modelLoad: Job? = null
    private var recorder: Recorder? = null
    private var dictation: Job? = null
    private var pressedPointer = -1

    override fun onCreateInputMethod(): InputMethod = object : InputMethod(this) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            cancelDictation()
            if (attribute.allowsDictation()) {
                showMic()
                prepareModel()
            } else {
                hideMic()
            }
        }

        override fun onFinishInput() {
            cancelDictation()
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
                cancelDictation()
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() {
        cancelDictation()
    }

    override fun onDestroy() {
        cancelDictation()
        hideMic()
        scope.cancel()
        super.onDestroy()
    }

    private fun prepareModel() {
        if (model != null || modelLoad?.isActive == true) return
        modelLoad = scope.launch {
            updateMic()
            try {
                model = WhisperModel.load(assets).context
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
                            recorder?.stop()
                            updateMic()
                            view.performClick()
                        }
                    }
                    MotionEvent.ACTION_CANCEL -> cancelDictation()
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
        }
        windows.addView(button, layout)
        mic = button
        updateMic()
    }

    private fun hideMic() {
        mic?.let(windows::removeViewImmediate)
        mic = null
    }

    private fun beginDictation(): Boolean {
        if (recorder != null) return false
        val inputMethod = inputMethod
        if (!inputMethod.currentInputStarted || inputMethod.currentInputEditorInfo?.allowsDictation() != true) return false
        val connection = inputMethod.currentInputConnection ?: return false
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, R.string.push_to_talk_permission, Toast.LENGTH_SHORT).show()
            return false
        }
        val context = model ?: run {
            prepareModel()
            return false
        }
        val recording = Recorder()
        recorder = recording
        dictation = scope.launch {
            try {
                val text = recording.transcribeLive(
                    decode = { audio, _ -> context.transcribeData(audio, printTimestamp = false, live = true) },
                    onTranscript = {}
                ).lineSequence().map(String::trim).filter(String::isNotEmpty).joinToString(" ")
                if (text.isNotEmpty() && inputMethod.currentInputStarted &&
                    inputMethod.currentInputEditorInfo?.allowsDictation() == true
                ) {
                    connection.commitText(text, 1, null)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                showFailure(failure)
            } finally {
                if (recorder === recording) {
                    recorder = null
                    pressedPointer = -1
                    updateMic()
                }
            }
        }
        return true
    }

    private fun cancelDictation() {
        pressedPointer = -1
        recorder?.stop()
        dictation?.cancel()
        updateMic()
    }

    private fun updateMic() {
        val button = mic ?: return
        val listening = pressedPointer != -1
        button.setText(
            when {
                listening -> R.string.push_to_talk_listening
                recorder != null -> R.string.push_to_talk_inserting
                modelLoad?.isActive == true -> R.string.push_to_talk_loading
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
        Log.w("WhisperPushToTalk", "Dictation failed", failure)
        Toast.makeText(this, failure.localizedMessage ?: getString(R.string.push_to_talk_error), Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (resources.displayMetrics.density * value).roundToInt()
}

private fun EditorInfo.allowsDictation(): Boolean {
    if (inputType and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT) return false
    return when (inputType and InputType.TYPE_MASK_VARIATION) {
        InputType.TYPE_TEXT_VARIATION_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD -> false
        else -> true
    }
}
