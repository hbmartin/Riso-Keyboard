package com.whispercppdemo.dictation

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.Surface
import android.view.accessibility.AccessibilityManager

internal enum class FloatingMicState {
    OFF, NEEDS_MICROPHONE, NEEDS_ACCESSIBILITY, ON
}

internal object FloatingMicSettings {
    const val LOG_TAG = "WhisperPushToTalk"
    const val ENABLED = "enabled"
    const val LEFT = "left_edge"
    const val POSITION = "vertical_position"
    const val SILENCE = "silence_seconds"
    val silenceOptions = listOf(5, 10, 15, 30, 60)

    fun silenceSeconds(preferences: SharedPreferences) =
        preferences.getInt(SILENCE, 10).takeIf { it in silenceOptions } ?: 10

    fun onLeft(context: Context): Boolean {
        val prefs = preferences(context)
        if (prefs.contains(LEFT)) return prefs.getBoolean(LEFT, false)
        // The Note Air4 C's microphone is on its left edge in natural portrait.
        return Build.MODEL == "NoteAir4C" && context.getSystemService(DisplayManager::class.java)
            .getDisplay(Display.DEFAULT_DISPLAY)?.rotation == Surface.ROTATION_180
    }

    fun preferences(context: Context) = context.getSharedPreferences("floating_mic", Context.MODE_PRIVATE)

    fun requested(context: Context, accessibilityEnabled: Boolean): Boolean =
        preferences(context).getBoolean(ENABLED, accessibilityEnabled)

    fun hasMicrophone(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun state(context: Context): FloatingMicState {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return FloatingMicState.OFF
        val service = ComponentName(context, PushToTalkService::class.java)
        val manager = context.getSystemService(AccessibilityManager::class.java)
        val accessibility = manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any {
                val info = it.resolveInfo.serviceInfo
                ComponentName(info.packageName, info.name) == service
            }
        return when {
            !requested(context, accessibility) -> FloatingMicState.OFF
            !hasMicrophone(context) -> FloatingMicState.NEEDS_MICROPHONE
            !accessibility -> FloatingMicState.NEEDS_ACCESSIBILITY
            else -> FloatingMicState.ON
        }
    }
}
