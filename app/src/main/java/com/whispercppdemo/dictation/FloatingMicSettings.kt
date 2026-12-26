package com.whispercppdemo.dictation

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.view.accessibility.AccessibilityManager

internal enum class FloatingMicState {
    OFF, NEEDS_MICROPHONE, NEEDS_ACCESSIBILITY, ON
}

internal object FloatingMicSettings {
    const val LOG_TAG = "WhisperPushToTalk"
    const val ENABLED = "enabled"

    fun preferences(context: Context) = context.getSharedPreferences("floating_mic", Context.MODE_PRIVATE)

    fun requested(context: Context, accessibilityEnabled: Boolean): Boolean =
        preferences(context).getBoolean(ENABLED, accessibilityEnabled)

    fun hasMicrophone(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun state(context: Context): FloatingMicState {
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
