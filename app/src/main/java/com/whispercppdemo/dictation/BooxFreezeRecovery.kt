package com.whispercppdemo.dictation

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal object BooxFreezeRecovery {
    private const val DISMISSED_EXIT = "dismissed_freeze_exit"

    fun suspectedExit(context: Context): Long? {
        if (!Build.MANUFACTURER.equals("ONYX", ignoreCase = true)) return null

        val activityManager = context.getSystemService(ActivityManager::class.java)
        val exit = try {
            activityManager.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull()
        } catch (failure: RuntimeException) {
            Log.w(FloatingMicSettings.LOG_TAG, "freeze check failed", failure)
            return null
        } ?: return null

        // BOOX on Android 13 force-stops the app when freezing it. Android records the generic
        // force-stop reason, which can also be caused by a manual stop.
        val description = exit.description.orEmpty()
        val possibleFreeze = exit.reason == ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE ||
            (exit.reason == ApplicationExitInfo.REASON_USER_REQUESTED &&
                description.startsWith("stop ${context.packageName} due to from pid "))
        val dismissedExit = FloatingMicSettings.preferences(context).getLong(DISMISSED_EXIT, 0)
        Log.d(
            FloatingMicSettings.LOG_TAG,
            "freeze check exit_reason=${exit.reason} exit_at_ms=${exit.timestamp} " +
                "possible_freeze=$possibleFreeze dismissed=${exit.timestamp == dismissedExit}"
        )
        return exit.timestamp.takeIf { possibleFreeze && it > 0 && it != dismissedExit }
    }

    fun dismiss(context: Context, exitTimestamp: Long) {
        FloatingMicSettings.preferences(context).edit().putLong(DISMISSED_EXIT, exitTimestamp).apply()
        Log.d(FloatingMicSettings.LOG_TAG, "freeze hint dismissed exit_at_ms=$exitTimestamp")
    }
}
