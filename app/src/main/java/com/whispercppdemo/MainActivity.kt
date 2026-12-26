package com.whispercppdemo

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.whispercppdemo.dictation.FloatingMicSettings
import com.whispercppdemo.dictation.FloatingMicState
import com.whispercppdemo.ui.main.MainScreen
import com.whispercppdemo.ui.main.MainScreenViewModel
import com.whispercppdemo.ui.theme.WhisperCppDemoTheme

class MainActivity : ComponentActivity() {
    private val viewModel: MainScreenViewModel by viewModels { MainScreenViewModel.factory() }
    private var floatingMicState by mutableStateOf(FloatingMicState.OFF)
    private val requestMicrophone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        Log.d(FloatingMicSettings.LOG_TAG, "setup microphone_granted=$granted")
        refreshFloatingMicState()
        if (granted && floatingMicState == FloatingMicState.NEEDS_ACCESSIBILITY) openAccessibilitySettings()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            WhisperCppDemoTheme {
                MainScreen(
                    viewModel,
                    floatingMicState = floatingMicState,
                    onFloatingMicChanged = ::setFloatingMic,
                    onSetUpFloatingMic = ::continueFloatingMicSetup
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (resources.getBoolean(R.bool.push_to_talk_supported)) refreshFloatingMicState()
    }

    private fun setFloatingMic(enabled: Boolean) {
        FloatingMicSettings.preferences(this).edit().putBoolean(FloatingMicSettings.ENABLED, enabled).apply()
        Log.d(FloatingMicSettings.LOG_TAG, "setup requested=$enabled")
        refreshFloatingMicState()
        if (enabled) continueFloatingMicSetup()
    }

    private fun continueFloatingMicSetup() {
        when (floatingMicState) {
            FloatingMicState.NEEDS_MICROPHONE -> requestMicrophone.launch(Manifest.permission.RECORD_AUDIO)
            FloatingMicState.NEEDS_ACCESSIBILITY -> openAccessibilitySettings()
            else -> Unit
        }
    }

    private fun refreshFloatingMicState() {
        floatingMicState = FloatingMicSettings.state(this)
        Log.d(FloatingMicSettings.LOG_TAG, "setup state=$floatingMicState")
    }

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }
}
