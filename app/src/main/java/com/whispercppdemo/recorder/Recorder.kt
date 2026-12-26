package com.whispercppdemo.recorder

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.whispercppdemo.media.encodeWaveFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal const val SAMPLE_RATE = 16_000
internal const val FRAME_SAMPLES = SAMPLE_RATE / 10

internal class Recorder {
    private val stopRequested = AtomicBoolean(false)

    fun stop() {
        stopRequested.set(true)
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
        if (stopRequested.get()) return@withContext

        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, channel, encoding)
        check(minBufferSize > 0) { "The microphone does not support 16 kHz mono audio" }
        val audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE,
            channel,
            encoding,
            maxOf(minBufferSize * 4, FRAME_SAMPLES * Short.SIZE_BYTES)
        )
        try {
            check(audioRecord.state == AudioRecord.STATE_INITIALIZED) { "Could not open the microphone" }
            audioRecord.startRecording()
            check(audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Could not start microphone recording" }

            var frame = ShortArray(FRAME_SAMPLES)
            var filled = 0
            try {
                while (isActive && !stopRequested.get()) {
                    val count = audioRecord.read(frame, filled, frame.size - filled, AudioRecord.READ_BLOCKING)
                    check(count >= 0) { "Microphone input failed ($count)" }
                    filled += count
                    if (filled == frame.size) {
                        onFrame(frame)
                        frame = ShortArray(FRAME_SAMPLES)
                        filled = 0
                    }
                }
                if (isActive && filled > 0) {
                    onFrame(frame.copyOf(filled))
                }
            } finally {
                audioRecord.stop()
            }
        } finally {
            audioRecord.release()
        }
    }
}
