package com.whispercppdemo.recorder

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.whispercppdemo.media.encodeWaveFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal const val SAMPLE_RATE = 16_000
internal const val FRAME_SAMPLES = SAMPLE_RATE / 10
internal const val AUDIO_LOG_TAG = "WhisperAudio"
private val nextRecordingId = AtomicInteger()

internal class Recorder {
    val id: Int = nextRecordingId.incrementAndGet()
    private val stopRequested = AtomicBoolean(false)
    val isStopping: Boolean
        get() = stopRequested.get()

    fun stop() {
        if (stopRequested.compareAndSet(false, true)) Log.d(AUDIO_LOG_TAG, "capture=$id stop_requested")
    }

    suspend fun recordToFile(outputFile: File) {
        val frames = mutableListOf<ShortArray>()
        capture { frames.add(it) }
        withContext(Dispatchers.IO) {
            val audio = ShortArray(frames.sumOf { it.size })
            var offset = 0
            for (frame in frames) {
                frame.copyInto(audio, offset)
                offset += frame.size
            }
            encodeWaveFile(outputFile, audio)
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun capture(onFrame: (ShortArray) -> Unit) = withContext(Dispatchers.IO) {
        if (stopRequested.get()) {
            Log.d(AUDIO_LOG_TAG, "capture=$id stopped_before_open")
            return@withContext
        }

        val startedAt = SystemClock.elapsedRealtime()
        var framesSent = 0
        var samplesRead = 0
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, channel, encoding)
        check(minBufferSize > 0) { "The microphone does not support 16 kHz mono audio" }
        val bufferBytes = maxOf(minBufferSize * 4, FRAME_SAMPLES * Short.SIZE_BYTES)
        Log.d(AUDIO_LOG_TAG, "capture=$id open rate=$SAMPLE_RATE frame_samples=$FRAME_SAMPLES buffer_bytes=$bufferBytes")
        val audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE,
            channel,
            encoding,
            bufferBytes
        )
        try {
            check(audioRecord.state == AudioRecord.STATE_INITIALIZED) { "Could not open the microphone" }
            audioRecord.startRecording()
            check(audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Could not start microphone recording" }
            Log.d(AUDIO_LOG_TAG, "capture=$id started audio_session=${audioRecord.audioSessionId}")

            var frame = ShortArray(FRAME_SAMPLES)
            var filled = 0
            try {
                while (isActive && !stopRequested.get()) {
                    val count = audioRecord.read(frame, filled, frame.size - filled, AudioRecord.READ_BLOCKING)
                    check(count >= 0) { "Microphone input failed ($count)" }
                    if (samplesRead == 0 && count > 0) {
                        val silenced = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            audioRecord.activeRecordingConfiguration?.isClientSilenced
                        } else null
                        Log.d(AUDIO_LOG_TAG, "capture=$id first_read samples=$count silenced=$silenced")
                    }
                    samplesRead += count
                    filled += count
                    if (filled == frame.size) {
                        onFrame(frame)
                        framesSent++
                        frame = ShortArray(FRAME_SAMPLES)
                        filled = 0
                    }
                }
                if (isActive && filled > 0) {
                    onFrame(frame.copyOf(filled))
                    framesSent++
                }
            } finally {
                audioRecord.stop()
            }
        } finally {
            audioRecord.release()
            Log.d(AUDIO_LOG_TAG, "capture=$id closed frames=$framesSent samples=$samplesRead elapsed_ms=${SystemClock.elapsedRealtime() - startedAt}")
        }
    }
}
