package com.whispercppdemo.dictation

import kotlin.math.roundToInt

/** Stores the idle position as a fraction and a live drag in display coordinates. */
internal class MicPlacement(private var fraction: Float) {
    private var origin = 0
    private var dragY: Int? = null

    fun y(top: Int, height: Int): Int =
        dragY?.coerceIn(top, top + height) ?: (top + (height * fraction).roundToInt())

    fun startDrag(y: Int) {
        origin = y
    }

    fun move(delta: Float) {
        dragY = origin + delta.roundToInt()
    }

    fun drop(top: Int, height: Int): Float? {
        val position = y(top, height)
        dragY = null
        if (height == 0) return null
        fraction = (position - top).toFloat() / height
        return fraction
    }

    fun cancelDrag(): Boolean {
        val wasDragging = dragY != null
        dragY = null
        return wasDragging
    }
}
