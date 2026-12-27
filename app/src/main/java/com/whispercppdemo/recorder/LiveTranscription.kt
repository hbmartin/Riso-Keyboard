package com.whispercppdemo.recorder

import android.util.Log
import com.whispercpp.whisper.DecodeTimeout
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private const val LEADING_SILENCE_SAMPLES = SAMPLE_RATE / 5
private const val PAUSE_SAMPLES = SAMPLE_RATE / 2
private const val FIRST_PREVIEW_SAMPLES = SAMPLE_RATE * 2
private const val PREVIEW_STEP_SAMPLES = SAMPLE_RATE * 3 / 2
private const val MAX_CHUNK_SAMPLES = SAMPLE_RATE * 8
private const val MIN_DECODE_SAMPLES = SAMPLE_RATE + FRAME_SAMPLES
internal enum class HoldPolicy(val startSamples: Int) {
    LIVE(0), RELEASE(Int.MAX_VALUE), AFTER_2S(2 * SAMPLE_RATE), AFTER_5S(5 * SAMPLE_RATE)
}

internal data class HoldSettings(
    val policy: HoldPolicy = HoldPolicy.LIVE,
    val silenceRms: Int = 128,
    val prompt: String? = null,
    val releaseTimeoutMs: Long = 0,
    val segmentTimeoutMs: Long = 0,
    val noFallback: Boolean = false,
    val previews: Boolean = true,
    val verbatim: Boolean = false
) {
    init {
        require(silenceRms in 1..32767)
        require(releaseTimeoutMs in 0L..60_000 && segmentTimeoutMs in 0L..60_000)
    }

    companion object {
        // Provisional limits for the Note trial. Allow the 9.46 s segment seen in
        // public-6-4 to finish. A short release still shortens an active deadline.
        val floating = HoldSettings(releaseTimeoutMs = 5000, segmentTimeoutMs = 10000,
            previews = false, verbatim = true)
    }
}

internal interface StreamObserver {
    fun consumed(samples: Int)
    fun discarded(samples: Int)
    fun decoding(kind: String, samples: Int)
    fun repetition() {}
}

internal suspend fun Recorder.transcribeLive(
    decode: suspend (FloatArray, (String) -> Unit) -> String,
    onTranscript: (String) -> Unit,
    previewWhileRecording: Boolean = true,
    settings: HoldSettings = HoldSettings(),
    onCaptured: ((ShortArray) -> Unit)? = null
): String = coroutineScope {
    // Buffer up to 30 seconds while inference runs on Whisper's worker.
    val frames = Channel<ShortArray>(capacity = 300)
    launch {
        try {
            capture { frame ->
                onCaptured?.invoke(frame)
                check(frames.trySend(frame).isSuccess) { "Transcription could not keep up with the microphone" }
            }
        } finally {
            frames.close()
        }
    }
    transcribeLiveFrames(frames, decode, onTranscript, shouldPreview = { previewWhileRecording },
        captureId = id, settings = settings, released = { isStopping })
}

internal suspend fun transcribeLiveFrames(
    frames: ReceiveChannel<ShortArray>,
    decode: suspend (FloatArray, (String) -> Unit) -> String,
    onTranscript: (String) -> Unit,
    shouldPreview: () -> Boolean = { true },
    captureId: Int? = null,
    settings: HoldSettings = HoldSettings(),
    released: () -> Boolean = { false },
    observer: StreamObserver? = null
): String {
    val stream = HoldStream(settings, decode, onTranscript, captureId, observer)
    var next = frames.receiveCatching()
    while (next.isSuccess) {
        val frame = next.getOrThrow()
        next = frames.tryReceive()
        // Drain every frame. Drop optional previews when inference is behind capture.
        val caughtUp = next.isFailure && !next.isClosed
        stream.feed(frame, caughtUp && shouldPreview(), released() || next.isClosed)
        if (caughtUp) next = frames.receiveCatching()
    }
    next.exceptionOrNull()?.let { throw it }
    return stream.finish()
}

/** Shared by real capture, paced replay and deterministic, unpaced frame tests. */
internal class HoldStream(
    private val settings: HoldSettings,
    private val decode: suspend (FloatArray, (String) -> Unit) -> String,
    private val onTranscript: (String) -> Unit,
    private val captureId: Int? = null,
    private val observer: StreamObserver? = null,
    private val policy: TranscriptPolicy = ObserveRepetitions
) {
    private val audio = AudioWindow(settings.silenceRms, observer)
    private val confirmed = StringBuilder()
    private var lastPreviewAt = 0
    private var lastPreview = ""
    private var pass = 0
    private var elapsed = 0
    private var live = settings.policy == HoldPolicy.LIVE

    private fun confirmedText() = if (settings.verbatim) confirmed.toString() else confirmed.toString().trimEnd()

    private suspend fun decodeWindow(samples: FloatArray, kind: String): String {
        currentCoroutineContext().ensureActive()
        observer?.decoding(kind, samples.size)
        val currentPass = ++pass
        val startedAt = System.nanoTime()
        if (captureId != null) {
            Log.d(AUDIO_LOG_TAG, "capture=$captureId decode=$currentPass start kind=$kind samples=${samples.size}")
        }
        val text = try {
            decode(samples) { onTranscript(confirmed.toString() + it) }
        } catch (_: DecodeTimeout) {
            throw HoldInterrupted(confirmedText(), timedOut = true)
        }
        currentCoroutineContext().ensureActive()
        if (captureId != null) {
            val elapsed = (System.nanoTime() - startedAt) / 1_000_000
            Log.d(AUDIO_LOG_TAG, "capture=$captureId decode=$currentPass done elapsed_ms=$elapsed chars=${text.length}")
        }
        return if (settings.verbatim) text else text.trim()
    }

    suspend fun feed(frame: ShortArray, allowPreview: Boolean = true, released: Boolean = false) {
        require(frame.size in 1..FRAME_SAMPLES)
        elapsed += frame.size
        observer?.consumed(frame.size)
        audio.add(frame)
        // The gate covers pause-triggered decodes too. Use elapsed audio, including silence.
        if (!live && elapsed >= settings.policy.startSamples && !released) live = true
        if (!live) return
        updateTranscript(finishing = false, allowPreview = allowPreview && !released)
    }

    private suspend fun updateTranscript(finishing: Boolean, allowPreview: Boolean) {
        audio.trimLeadingSilence()
        while (true) {
            val boundary = if (live) audio.commitBoundary(finishing) else audio.wholeSpeech()
            if (boundary == 0) break
            // A preview is final only if its exact audio is still the entire window.
            val text = if (finishing && lastPreviewAt > 0 && lastPreviewAt == audio.sampleCount &&
                boundary == audio.size && settings.policy != HoldPolicy.LIVE) {
                lastPreview
            } else decodeWindow(audio.samples(boundary), if (finishing) "final" else "segment")
            if (text.isNotEmpty()) {
                val verdict = policy.inspect(text)
                if (verdict.repeated) {
                    observer?.repetition()
                    if (captureId != null) Log.d(AUDIO_LOG_TAG, "capture=$captureId repetition_detected")
                }
                if (!verdict.accept) throw HoldInterrupted(confirmedText(), timedOut = false)
                if (settings.verbatim) confirmed.append(text) else confirmed.appendLine(text)
            }
            audio.discard(boundary)
            lastPreviewAt = 0
            onTranscript(confirmed.toString())
            audio.trimLeadingSilence()
        }
        if (settings.previews && allowPreview && audio.sampleCount >= FIRST_PREVIEW_SAMPLES &&
            (lastPreviewAt == 0 || audio.sampleCount - lastPreviewAt >= PREVIEW_STEP_SAMPLES)
        ) {
            val text = decodeWindow(audio.samples(), "preview")
            lastPreviewAt = audio.sampleCount
            lastPreview = text
            onTranscript(confirmed.toString() + text)
        }
    }

    suspend fun finish(): String {
        currentCoroutineContext().ensureActive()
        updateTranscript(finishing = true, allowPreview = false)
        if (captureId != null) Log.d(AUDIO_LOG_TAG, "capture=$captureId stream_finished decodes=$pass chars=${confirmed.length}")
        return confirmedText()
    }
}

private class AudioWindow(silenceRms: Int, private val observer: StreamObserver?) {
    private val silencePower = silenceRms * silenceRms
    private inner class Frame(val samples: ShortArray) {
        val power = samples.meanSquare()
        val quiet = power < silencePower
    }

    private val frames = ArrayDeque<Frame>()
    val size get() = frames.size
    fun wholeSpeech() = if (frames.any { !it.quiet }) frames.size else 0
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
        val before = sampleCount
        repeat(count) {
            sampleCount -= frames.removeFirst().samples.size
        }
        observer?.discarded(before - sampleCount)
    }
}
