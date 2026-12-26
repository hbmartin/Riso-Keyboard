package com.whispercppdemo

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.lifecycleScope
import com.whispercppdemo.dictation.BooxFreezeRecovery
import com.whispercppdemo.dictation.FloatingMicSettings
import com.whispercppdemo.dictation.FloatingMicState
import com.whispercppdemo.ui.main.MainScreen
import com.whispercppdemo.ui.main.MainScreenViewModel
import com.whispercppdemo.ui.theme.WhisperCppDemoTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val viewModel: MainScreenViewModel by viewModels { MainScreenViewModel.factory() }
    private var floatingMicState by mutableStateOf(FloatingMicState.OFF)
    private var suspectedFreezeAt by mutableStateOf<Long?>(null)
    private val requestMicrophone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        Log.d(FloatingMicSettings.LOG_TAG, "setup microphone_granted=$granted")
        refreshFloatingMicState()
        if (granted && floatingMicState == FloatingMicState.NEEDS_ACCESSIBILITY) openAccessibilitySettings()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            lifecycleScope.launch {
                suspectedFreezeAt = withContext(Dispatchers.IO) {
                    BooxFreezeRecovery.suspectedExit(this@MainActivity)
                }
            }
        }
        setContent {
            WhisperCppDemoTheme {
                MainScreen(
                    viewModel,
                    floatingMicState = floatingMicState,
                    onFloatingMicChanged = ::setFloatingMic,
                    onSetUpFloatingMic = ::continueFloatingMicSetup
                )
                if (suspectedFreezeAt != null && floatingMicState != FloatingMicState.OFF) {
                    val needsAccessibility = floatingMicState == FloatingMicState.NEEDS_ACCESSIBILITY
                    val actionLabel = if (needsAccessibility) {
                        R.string.push_to_talk_freeze_accessibility
                    } else {
                        android.R.string.ok
                    }
                    AlertDialog(
                        onDismissRequest = ::dismissFreezeHint,
                        title = { Text(stringResource(R.string.push_to_talk_freeze_title)) },
                        text = {
                            val appName = stringResource(R.string.app_name)
                            Text(stringResource(R.string.push_to_talk_freeze_hint, appName))
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                dismissFreezeHint()
                                if (needsAccessibility) openAccessibilitySettings()
                            }) {
                                Text(stringResource(actionLabel))
                            }
                        },
                        dismissButton = if (needsAccessibility) {
                            {
                                TextButton(onClick = ::dismissFreezeHint) {
                                    Text(stringResource(android.R.string.cancel))
                                }
                            }
                        } else null
                    )
                }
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

    private fun dismissFreezeHint() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            suspectedFreezeAt?.let { BooxFreezeRecovery.dismiss(this, it) }
        }
        suspectedFreezeAt = null
    }
}
