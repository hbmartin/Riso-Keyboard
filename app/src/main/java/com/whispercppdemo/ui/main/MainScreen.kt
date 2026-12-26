package com.whispercppdemo.ui.main

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.booleanResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.isGranted
import com.google.accompanist.permissions.rememberPermissionState
import com.whispercppdemo.R
import com.whispercppdemo.dictation.FloatingMicState

@Composable
internal fun MainScreen(
    viewModel: MainScreenViewModel,
    floatingMicState: FloatingMicState,
    onFloatingMicChanged: (Boolean) -> Unit,
    onSetUpFloatingMic: () -> Unit
) {
    MainScreen(
        canTranscribe = viewModel.canTranscribe,
        isRecording = viewModel.isRecording,
        messageLog = viewModel.dataLog + viewModel.partialTranscript,
        liveTranscription = viewModel.liveTranscription,
        onLiveTranscriptionChanged = viewModel::setLiveTranscriptionEnabled,
        streamTokens = viewModel.streamTokens,
        onStreamTokensChanged = viewModel::setTokenStreamingEnabled,
        onBenchmarkTapped = viewModel::benchmark,
        onTranscribeSampleTapped = viewModel::transcribeSample,
        floatingMicState = floatingMicState,
        onFloatingMicChanged = onFloatingMicChanged,
        onSetUpFloatingMic = onSetUpFloatingMic,
        onRecordTapped = viewModel::toggleRecord
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScreen(
    canTranscribe: Boolean,
    isRecording: Boolean,
    messageLog: String,
    liveTranscription: Boolean,
    onLiveTranscriptionChanged: (Boolean) -> Unit,
    streamTokens: Boolean,
    onStreamTokensChanged: (Boolean) -> Unit,
    onBenchmarkTapped: () -> Unit,
    onTranscribeSampleTapped: () -> Unit,
    floatingMicState: FloatingMicState,
    onFloatingMicChanged: (Boolean) -> Unit,
    onSetUpFloatingMic: () -> Unit,
    onRecordTapped: () -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) }
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .padding(innerPadding)
                .padding(16.dp)
        ) {
            Column(verticalArrangement = Arrangement.SpaceBetween) {
                Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    BenchmarkButton(enabled = canTranscribe, onClick = onBenchmarkTapped)
                    TranscribeSampleButton(enabled = canTranscribe, onClick = onTranscribeSampleTapped)
                }
                RecordButton(
                    enabled = canTranscribe || isRecording,
                    isRecording = isRecording,
                    onClick = onRecordTapped
                )
                TranscriptionSwitch(
                    label = stringResource(R.string.live_transcription),
                    checked = liveTranscription,
                    enabled = canTranscribe,
                    onCheckedChange = onLiveTranscriptionChanged
                )
                TranscriptionSwitch(
                    label = stringResource(R.string.stream_tokens),
                    checked = streamTokens,
                    enabled = canTranscribe,
                    onCheckedChange = onStreamTokensChanged
                )
                if (booleanResource(R.bool.push_to_talk_supported)) {
                    TranscriptionSwitch(
                        label = stringResource(R.string.push_to_talk_option),
                        checked = floatingMicState != FloatingMicState.OFF,
                        enabled = !isRecording,
                        onCheckedChange = onFloatingMicChanged
                    )
                    when (floatingMicState) {
                        FloatingMicState.NEEDS_MICROPHONE -> TextButton(onClick = onSetUpFloatingMic) {
                            Text(stringResource(R.string.push_to_talk_grant_microphone))
                        }
                        FloatingMicState.NEEDS_ACCESSIBILITY -> TextButton(onClick = onSetUpFloatingMic) {
                            Text(stringResource(R.string.push_to_talk_open_accessibility))
                        }
                        else -> Unit
                    }
                }
            }
            MessageLog(messageLog)
        }
    }
}

@Composable
private fun TranscriptionSwitch(label: String, checked: Boolean, enabled: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().toggleable(
            value = checked,
            enabled = enabled,
            role = Role.Switch,
            onValueChange = onCheckedChange
        ),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label)
        Switch(checked = checked, enabled = enabled, onCheckedChange = null)
    }
}

@Composable
private fun MessageLog(log: String) {
    SelectionContainer {
        Text(modifier = Modifier.verticalScroll(rememberScrollState(), reverseScrolling = true), text = log)
    }
}

@Composable
private fun BenchmarkButton(enabled: Boolean, onClick: () -> Unit) {
    Button(onClick = onClick, enabled = enabled) {
        Text("Benchmark")
    }
}

@Composable
private fun TranscribeSampleButton(enabled: Boolean, onClick: () -> Unit) {
    Button(onClick = onClick, enabled = enabled) {
        Text("Transcribe sample")
    }
}

@OptIn(ExperimentalPermissionsApi::class)
@Composable
private fun RecordButton(enabled: Boolean, isRecording: Boolean, onClick: () -> Unit) {
    val micPermissionState = rememberPermissionState(
        permission = android.Manifest.permission.RECORD_AUDIO,
        onPermissionResult = { granted ->
            if (granted) {
                onClick()
            }
        }
    )
    Button(onClick = {
        if (micPermissionState.status.isGranted) {
            onClick()
        } else {
            micPermissionState.launchPermissionRequest()
        }
     }, enabled = enabled) {
        Text(
            if (isRecording) {
                "Stop recording"
            } else {
                "Start recording"
            }
        )
    }
}
