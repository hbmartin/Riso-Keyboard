package com.whispercppdemo.recorder

import android.util.Log
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

private const val LEADING_SILENCE_SAMPLES = SAMPLE_RATE / 5
private const val PAUSE_SAMPLES = SAMPLE_RATE / 2
private const val FIRST_PREVIEW_SAMPLES = SAMPLE_RATE * 2
private const val PREVIEW_STEP_SAMPLES = SAMPLE_RATE * 3 / 2
private const val MAX_CHUNK_SAMPLES = SAMPLE_RATE * 8
private const val MIN_DECODE_SAMPLES = SAMPLE_RATE + FRAME_SAMPLES
private const val SILENCE_POWER = 128 * 128

internal suspend fun Recorder.transcribeLive(
    decode: suspend (FloatArray, (String) -> Unit) -> String,
    onTranscript: (String) -> Unit,
    previewWhileRecording: Boolean = true
): String = coroutineScope {
    // Buffer up to 30 seconds while inference runs on Whisper's worker.
    val frames = Channel<ShortArray>(capacity = 300)
    launch {
        try {
            capture { frame ->
                check(frames.trySend(frame).isSuccess) { "Transcription could not keep up with the microphone" }
            }
        } finally {
            frames.close()
        }
    }
    transcribeLiveFrames(frames, decode, onTranscript, shouldPreview = { previewWhileRecording && !isStopping }, captureId = id)
}

internal suspend fun transcribeLiveFrames(
    frames: ReceiveChannel<ShortArray>,
    decode: suspend (FloatArray, (String) -> Unit) -> String,
    onTranscript: (String) -> Unit,
    shouldPreview: () -> Boolean = { true },
    captureId: Int? = null
): String {
    val audio = AudioWindow()
    val confirmed = StringBuilder()
    var lastPreviewAt = 0
    var pass = 0

    suspend fun decodeWindow(samples: FloatArray, kind: String): String {
        val currentPass = ++pass
        val startedAt = System.nanoTime()
        if (captureId != null) {
            Log.d(AUDIO_LOG_TAG, "capture=$captureId decode=$currentPass start kind=$kind samples=${samples.size}")
        }
        val text = decode(samples) { onTranscript(confirmed.toString() + it) }.trim()
        if (captureId != null) {
            val elapsed = (System.nanoTime() - startedAt) / 1_000_000
            Log.d(AUDIO_LOG_TAG, "capture=$captureId decode=$currentPass done elapsed_ms=$elapsed chars=${text.length}")
        }
        return text
    }

    suspend fun updateTranscript(finishing: Boolean, allowPreview: Boolean) {
        audio.trimLeadingSilence()
        val boundary = audio.commitBoundary(finishing)
        if (boundary > 0) {
            val text = decodeWindow(audio.samples(boundary), if (finishing) "final" else "segment")
            if (text.isNotEmpty()) confirmed.appendLine(text)
            audio.discard(boundary)
            lastPreviewAt = 0
            onTranscript(confirmed.toString())
        } else if (allowPreview && audio.sampleCount >= FIRST_PREVIEW_SAMPLES &&
            (lastPreviewAt == 0 || audio.sampleCount - lastPreviewAt >= PREVIEW_STEP_SAMPLES)
        ) {
            val text = decodeWindow(audio.samples(), "preview")
            lastPreviewAt = audio.sampleCount
            onTranscript(confirmed.toString() + text)
        }
    }

    var next = frames.receiveCatching()
    while (next.isSuccess) {
        audio.add(next.getOrThrow())
        next = frames.tryReceive()
        // Keep every boundary, but skip previews while newer frames are already buffered.
        val caughtUp = next.isFailure && !next.isClosed
        updateTranscript(finishing = false, allowPreview = caughtUp && shouldPreview())
        if (caughtUp) next = frames.receiveCatching()
    }
    next.exceptionOrNull()?.let { throw it }
    updateTranscript(finishing = true, allowPreview = false)
    if (captureId != null) Log.d(AUDIO_LOG_TAG, "capture=$captureId stream_finished decodes=$pass chars=${confirmed.length}")
    return confirmed.toString().trimEnd()
}

private class AudioWindow {
    private class Frame(val samples: ShortArray) {
        val power = samples.sumOf { it.toLong() * it } / samples.size
        val quiet = power < SILENCE_POWER
    }

    private val frames = ArrayDeque<Frame>()
    var sampleCount = 0
        private set

    fun add(samples: ShortArray) {
        frames.addLast(Frame(samples))
        sampleCount += samples.size
    }

    fun trimLeadingSilence() {
        var leading = frames.takeWhile { it.quiet }.sumOf { it.samples.size }
        while (leading > LEADING_SILENCE_SAMPLES) {
            val first = frames.first().samples.size
            if (leading - first < LEADING_SILENCE_SAMPLES) break
            discard(1)
            leading -= first
        }
    }

    fun commitBoundary(finishing: Boolean): Int {
        var samplesSeen = 0
        var speechSeen = false
        var trailingSilence = 0
        var quietestPower = Long.MAX_VALUE
        var quietestBoundary = 0
        for ((index, frame) in frames.withIndex()) {
            samplesSeen += frame.samples.size
            speechSeen = speechSeen || !frame.quiet
            trailingSilence = if (frame.quiet) trailingSilence + frame.samples.size else 0
            if (speechSeen && trailingSilence >= PAUSE_SAMPLES) return index + 1

            // Split long utterances at the quietest frame in the final half second.
            if (samplesSeen >= MAX_CHUNK_SAMPLES - PAUSE_SAMPLES && frame.power < quietestPower) {
                quietestPower = frame.power
                quietestBoundary = index + 1
            }
            if (samplesSeen >= MAX_CHUNK_SAMPLES) return quietestBoundary
        }
        return if (finishing && speechSeen) frames.size else 0
    }

    fun samples(count: Int = frames.size): FloatArray {
        var length = 0
        for (index in 0 until count) length += frames[index].samples.size
        val audio = FloatArray(maxOf(MIN_DECODE_SAMPLES, length))
        var offset = 0
        for (index in 0 until count) {
            for (sample in frames[index].samples) {
                audio[offset++] = (sample / 32767f).coerceAtLeast(-1f)
            }
        }
        return audio
    }

    fun discard(count: Int) {
        repeat(count) {
            sampleCount -= frames.removeFirst().samples.size
        }
    }
}
