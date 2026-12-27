package com.whispercppdemo.dictation

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.RequiresApi
import com.whispercppdemo.R
import kotlin.math.roundToInt

/** The mic itself stays on the outside edge. Only the visible controls take touch space. */
@RequiresApi(33)
@SuppressLint("ClickableViewAccessibility") // Touch provides hold and drag. Accessibility click toggles recording.
internal class FloatingMicOverlay(
    private val context: Context,
    onTouch: (MotionEvent) -> Unit,
    onClick: () -> Unit,
    onDiscard: () -> Unit,
    onUndo: () -> Unit
) {
    private val preferences = FloatingMicSettings.preferences(context)
    private val windows = context.getSystemService(WindowManager::class.java)
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()
    private val insetTypes = WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or
        WindowInsets.Type.displayCutout()
    private val params = WindowManager.LayoutParams(
        WRAP_CONTENT, dp(52), WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
        PixelFormat.TRANSLUCENT
    ).apply {
        title = "Whisper floating mic"
        // Use display coordinates and account for the keyboard, system bars and cutout once below.
        setFitInsetsTypes(0)
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }
    private val shape = GradientDrawable().apply {
        cornerRadius = dp(26).toFloat()
        setStroke(dp(2), Color.BLACK)
    }
    private val root = LinearLayout(context).apply {
        background = shape
        gravity = Gravity.CENTER_VERTICAL
    }
    private val mic = ImageButton(context).apply {
        background = null
        setPadding(0, 0, 0, 0)
        setOnTouchListener { _, event -> onTouch(event); true }
        setOnClickListener { onClick() }
        root.addView(this, dp(52), dp(52))
    }
    private val label = TextView(context).apply {
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        textDirection = View.TEXT_DIRECTION_LOCALE
        setPaddingRelative(0, 0, dp(12), 0)
        root.addView(this, WRAP_CONTENT, WRAP_CONTENT)
    }
    private fun action(title: Int, size: Float, color: Int, click: () -> Unit) = Button(context).apply {
        background = null
        isAllCaps = false
        textSize = size
        minWidth = dp(52)
        minimumWidth = dp(52)
        setTextColor(color)
        setPadding(dp(8), 0, dp(8), 0)
        setText(title)
        setOnClickListener { click() }
        root.addView(this, WRAP_CONTENT, dp(52))
    }
    private val discard = action(R.string.mic_exit, 26f, Color.WHITE, onDiscard).apply {
        contentDescription = context.getString(R.string.mic_cancel)
    }
    private val undo = action(R.string.mic_undo, 15f, Color.BLACK, onUndo)
    var onLeft = false
        private set
    private var top = 0
    private var height = 0
    private var origin = 0
    // Follows an unfinished drag. Moving the window dispatches insets, which call position() mid-drag.
    private var fraction = preferences.getFloat(FloatingMicSettings.POSITION, 0.5f)

    init {
        root.setOnApplyWindowInsetsListener { _, insets ->
            position()
            insets
        }
        position()
        windows.addView(root, params)
    }

    @SuppressLint("RtlHardcoded") // Left and right are physical choices, independent of language.
    fun position() {
        val bounds = windows.currentWindowMetrics
        val insets = bounds.windowInsets.getInsets(insetTypes)
        top = insets.top + dp(8)
        height = (bounds.bounds.height() - top - insets.bottom - params.height - dp(8)).coerceAtLeast(0)
        onLeft = FloatingMicSettings.onLeft(context)
        root.layoutDirection = if (onLeft) View.LAYOUT_DIRECTION_LTR else View.LAYOUT_DIRECTION_RTL
        val gravity = Gravity.TOP or (if (onLeft) Gravity.LEFT else Gravity.RIGHT)
        val x = dp(8) + if (onLeft) insets.left else insets.right
        val y = top + (height * fraction).roundToInt()
        if (params.gravity == gravity && params.y == y && params.x == x) return
        params.x = x
        params.gravity = gravity
        params.y = y
        if (root.isAttachedToWindow) windows.updateViewLayout(root, params)
    }

    fun startDrag() { origin = params.y }

    fun move(delta: Float, save: Boolean) {
        params.y = (origin + delta.roundToInt()).coerceIn(top, top + height)
        if (height > 0) fraction = (params.y - top).toFloat() / height
        windows.updateViewLayout(root, params)
        if (save) preferences.edit().putFloat(FloatingMicSettings.POSITION, fraction).apply()
    }

    fun render(status: String, listening: Boolean, handsFree: Boolean, canUndo: Boolean, keepScreenOn: Boolean) {
        root.keepScreenOn = keepScreenOn
        shape.setColor(if (listening) Color.BLACK else Color.WHITE)
        mic.setImageResource(if (listening) R.drawable.ic_floating_stop else R.drawable.ic_floating_mic)
        mic.contentDescription = context.getString(if (listening) R.string.mic_stop else R.string.push_to_talk_hold)
        label.setTextColor(if (listening) Color.WHITE else Color.BLACK)
        label.text = status
        label.visibility = if (status.isEmpty()) View.GONE else View.VISIBLE
        discard.visibility = if (handsFree) View.VISIBLE else View.GONE
        undo.visibility = if (canUndo) View.VISIBLE else View.GONE
    }

    fun close() {
        root.setOnApplyWindowInsetsListener(null)
        windows.removeViewImmediate(root)
    }
}
