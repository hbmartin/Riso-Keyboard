package com.whispercppdemo.ui.main

import android.app.Application
import android.content.Context
import android.media.MediaPlayer
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.whispercpp.whisper.WhisperContext
import com.whispercppdemo.WhisperModel
import com.whispercppdemo.media.decodeWaveFile
import com.whispercppdemo.recorder.Recorder
import com.whispercppdemo.recorder.SAMPLE_RATE
import com.whispercppdemo.recorder.transcribeLive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private const val LOG_TAG = "MainScreenViewModel"
private const val STREAM_TOKENS_KEY = "stream_tokens"
private const val LIVE_TRANSCRIPTION_KEY = "live_transcription"

class MainScreenViewModel(private val application: Application) : ViewModel() {
    var canTranscribe by mutableStateOf(false)
        private set
    var dataLog by mutableStateOf("")
        private set
    var isRecording by mutableStateOf(false)
        private set
    var partialTranscript by mutableStateOf("")
        private set

    private val transcriptionPreferences = application.getSharedPreferences("transcription", Context.MODE_PRIVATE)
    var streamTokens by mutableStateOf(transcriptionPreferences.getBoolean(STREAM_TOKENS_KEY, false))
        private set
    var liveTranscription by mutableStateOf(transcriptionPreferences.getBoolean(LIVE_TRANSCRIPTION_KEY, false))
        private set

    private val samplesPath = File(application.filesDir, "samples")
    private var recorder: Recorder? = null
    private var whisperContext: WhisperContext? = null
    private var mediaPlayer: MediaPlayer? = null

    init {
        viewModelScope.launch {
            printSystemInfo()
            loadData()
        }
    }

    private suspend fun printSystemInfo() {
        printMessage(String.format("System Info: %s\n", com.whispercpp.whisper.WhisperContext.getSystemInfo()))
    }

    private suspend fun loadData() {
        printMessage("Loading data...\n")
        try {
            copyAssets()
            loadBaseModel()
            canTranscribe = true
        } catch (e: Exception) {
            Log.w(LOG_TAG, e)
            printMessage("${e.localizedMessage}\n")
        }
    }

    private suspend fun printMessage(msg: String) = withContext(Dispatchers.Main) {
        dataLog += msg
    }

    private suspend fun copyAssets() = withContext(Dispatchers.IO) {
        samplesPath.mkdirs()
        application.copyData("samples", samplesPath, ::printMessage)
        printMessage("All data copied to working directory.\n")
    }

    private suspend fun loadBaseModel() {
        printMessage("Loading model...\n")
        val model = WhisperModel.load(application.assets)
        whisperContext = model.context
        printMessage("Loaded model ${model.name}.\n")
    }

    fun benchmark() = viewModelScope.launch {
        runWhileBusy { runBenchmark(6) }
    }

    fun transcribeSample() = viewModelScope.launch {
        runWhileBusy { transcribeAudio(getFirstSample()) }
    }

    fun setTokenStreamingEnabled(enabled: Boolean) {
        streamTokens = enabled
        transcriptionPreferences.edit().putBoolean(STREAM_TOKENS_KEY, enabled).apply()
    }

    fun setLiveTranscriptionEnabled(enabled: Boolean) {
        liveTranscription = enabled
        transcriptionPreferences.edit().putBoolean(LIVE_TRANSCRIPTION_KEY, enabled).apply()
    }

    private suspend fun runBenchmark(nthreads: Int) {
        printMessage("Running benchmark. This will take minutes...\n")
        whisperContext?.benchMemory(nthreads)?.let{ printMessage(it) }
        printMessage("\n")
        whisperContext?.benchGgmlMulMat(nthreads)?.let{ printMessage(it) }
    }

    private suspend fun getFirstSample(): File = withContext(Dispatchers.IO) {
        samplesPath.listFiles()!!.first()
    }

    private suspend fun readAudioSamples(file: File): FloatArray = withContext(Dispatchers.IO) {
        stopPlayback()
        startPlayback(file)
        return@withContext decodeWaveFile(file)
    }

    private suspend fun stopPlayback() = withContext(Dispatchers.Main) {
        mediaPlayer?.stop()
        mediaPlayer?.release()
        mediaPlayer = null
    }

    private suspend fun startPlayback(file: File) = withContext(Dispatchers.Main) {
        mediaPlayer = MediaPlayer.create(application, file.absolutePath.toUri())
        mediaPlayer?.start()
    }

    private suspend fun transcribeAudio(file: File) {
        printMessage("Reading wave samples... ")
        val data = readAudioSamples(file)
        printMessage("${data.size / (SAMPLE_RATE / 1000)} ms\n")
        printMessage("Transcribing data...\n")
        val start = System.currentTimeMillis()
        val context = checkNotNull(whisperContext) { "Whisper model is unavailable" }
        val text = transcribeSamples(context, data, live = false) { partialTranscript = it }
        val elapsed = System.currentTimeMillis() - start
        partialTranscript = ""
        printMessage("Done ($elapsed ms): \n$text\n")
    }

    private suspend fun runWhileBusy(action: suspend () -> Unit) {
        if (!canTranscribe) return
        canTranscribe = false
        try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(LOG_TAG, e)
            printMessage("${e.localizedMessage}\n")
        } finally {
            partialTranscript = ""
            canTranscribe = true
        }
    }

    private suspend fun transcribeSamples(
        context: WhisperContext,
        data: FloatArray,
        live: Boolean,
        onPreview: (String) -> Unit
    ): String = coroutineScope {
        if (!streamTokens) return@coroutineScope context.transcribeData(data, printTimestamp = !live, live = live)
        val updates = Channel<String>(Channel.CONFLATED)
        val collector = launch {
            for (text in updates) {
                onPreview(text)
            }
        }
        try {
            context.transcribeData(data, printTimestamp = !live, live = live) { updates.trySend(it) }
        } finally {
            updates.cancel()
            collector.cancel()
        }
    }

    fun toggleRecord() = viewModelScope.launch {
        if (isRecording) {
            recorder?.stop()
            isRecording = false
            return@launch
        }
        runWhileBusy {
            val recording = Recorder()
            recorder = recording
            isRecording = true
            try {
                stopPlayback()
                if (liveTranscription) {
                    transcribeLiveRecording(recording)
                } else {
                    val file = withContext(Dispatchers.IO) {
                        File.createTempFile("recording", ".wav", application.cacheDir)
                    }
                    try {
                        recording.recordToFile(file)
                        transcribeAudio(file)
                    } finally {
                        file.delete()
                    }
                }
            } finally {
                isRecording = false
                recorder = null
            }
        }
    }

    private suspend fun transcribeLiveRecording(recording: Recorder) {
        val context = checkNotNull(whisperContext) { "Whisper model is unavailable" }
        printMessage("Live transcription: listening…\n")
        val transcript = recording.transcribeLive(
            decode = { audio, onPreview -> transcribeSamples(context, audio, live = true, onPreview = onPreview) },
            onTranscript = { partialTranscript = it }
        )
        partialTranscript = ""
        printMessage(if (transcript.isBlank()) "No speech detected.\n" else "Done:\n$transcript\n")
    }

    override fun onCleared() {
        recorder?.stop()
        mediaPlayer?.release()
        mediaPlayer = null
    }

    companion object {
        fun factory() = viewModelFactory {
            initializer {
                val application =
                    this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as Application
                MainScreenViewModel(application)
            }
        }
    }
}

private suspend fun Context.copyData(
    assetDirName: String,
    destDir: File,
    printMessage: suspend (String) -> Unit
) = withContext(Dispatchers.IO) {
    assets.list(assetDirName)?.forEach { name ->
        val assetPath = "$assetDirName/$name"
        Log.v(LOG_TAG, "Processing $assetPath...")
        val destination = File(destDir, name)
        Log.v(LOG_TAG, "Copying $assetPath to $destination...")
        printMessage("Copying $name...\n")
        assets.open(assetPath).use { input ->
            destination.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        Log.v(LOG_TAG, "Copied $assetPath to $destination")
    }
}
