package com.whispercppdemo.dictation

import kotlin.math.abs

/** Raw display coordinates keep the gesture stable as the overlay expands or moves. */
internal class MicGesture(private val slop: Int, private val cancelDistance: Int) {
    enum class Action { NONE, START, LATCH, FINISH, CANCEL, MOVE, DROP, REDRAW }

    private var pointer = -1
    private var downTime = 0L
    private var downX = 0f
    private var downY = 0f
    private var left = false
    var handsFree = false
        private set
    var dragging = false
        private set
    var cancelZone = false
        private set
    var deltaY = 0f
        private set

    fun down(id: Int, time: Long, x: Float, y: Float, onLeft: Boolean): Action {
        if (pointer != -1) return Action.NONE
        if (handsFree) return finish(Action.FINISH)
        pointer = id
        downTime = time
        downX = x
        downY = y
        left = onLeft
        return Action.START
    }

    fun move(id: Int, time: Long, x: Float, y: Float): Action {
        if (id != pointer || pointer == -1) return Action.NONE
        val inward = if (left) x - downX else downX - x
        deltaY = y - downY
        if (dragging || (!cancelZone && time - downTime < HOLD_MS &&
                abs(deltaY) > slop && abs(deltaY) > abs(inward))) {
            dragging = true
            return Action.MOVE
        }
        val cancel = inward >= cancelDistance
        if (cancel == cancelZone) return Action.NONE
        cancelZone = cancel
        return Action.REDRAW
    }

    fun up(id: Int, time: Long, x: Float, y: Float): Action {
        if (id != pointer || pointer == -1) return Action.NONE
        move(id, time, x, y)
        return finish(when {
            dragging -> Action.DROP
            cancelZone -> Action.CANCEL
            time - downTime >= HOLD_MS -> Action.FINISH
            else -> Action.LATCH
        })
    }

    fun cancel(): Action = when {
        dragging -> finish(Action.DROP)
        pointer != -1 -> finish(Action.CANCEL)
        else -> Action.NONE
    }

    fun reset() { finish(Action.NONE) }

    private fun finish(action: Action): Action {
        pointer = -1
        dragging = false
        cancelZone = false
        handsFree = action == Action.LATCH
        return action
    }

    companion object {
        const val HOLD_MS = 300L
    }
}
