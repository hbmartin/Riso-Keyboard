package com.whispercpp.whisper

import android.content.res.AssetManager
import android.os.Build
import android.util.Log
import androidx.annotation.Keep
import kotlinx.coroutines.*
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors

private const val LOG_TAG = "LibWhisper"

class DecodeTimeout : Exception("Whisper deadline reached")

data class DecodeTrace(
    val attempts: Int, val fallbacks: Int, val status: String, val abortLatencyMs: Double?
)

/** One per hold. Release may shorten an in-flight call's deadline, never extend it. */
class DecodeControl {
    private var signal: ByteBuffer? = null
    private var releaseDeadline = Long.MAX_VALUE
    private var callDeadline = Long.MAX_VALUE
    private val deadline get() = minOf(releaseDeadline, callDeadline)
    private var cancelledAt: Long? = null

    @Synchronized fun limitAt(timeNs: Long) {
        releaseDeadline = minOf(releaseDeadline, timeNs)
        signal?.let { WhisperLib.setDeadline(it, deadline) }
    }

    @Synchronized fun cancel() {
        if (cancelledAt == null) cancelledAt = System.nanoTime()
        limitAt(0)
    }

    @Synchronized internal fun begin(callDeadline: Long): ByteBuffer {
        check(signal == null)
        this.callDeadline = callDeadline
        return ByteBuffer.allocateDirect(Long.SIZE_BYTES).also {
            WhisperLib.setDeadline(it, deadline)
            signal = it
        }
    }

    @Synchronized internal fun end(status: Int, counts: IntArray): DecodeTrace {
        signal = null
        val now = System.nanoTime()
        val cancelled = cancelledAt
        val stoppedAt = cancelled ?: deadline.takeIf { now >= it }
        val result = when {
            cancelled != null -> "cancelled"
            stoppedAt != null -> "timed_out"
            status != 0 -> "failed"
            else -> "completed"
        }
        callDeadline = Long.MAX_VALUE
        return DecodeTrace(counts[0], counts[1], result, stoppedAt?.let { (now - it) / 1e6 })
    }
}

class WhisperContext private constructor(private var ptr: Long) {
    // Meet Whisper C++ constraint: Don't access from more than one thread at a time.
    private val worker = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    suspend fun transcribeData(
        data: FloatArray,
        printTimestamp: Boolean = true,
        live: Boolean = false,
        onPartialTranscript: ((String) -> Unit)? = null
    ): String = transcribeWithPrompt(data, printTimestamp, live, null, onPartialTranscript)

    suspend fun transcribeWithPrompt(
        data: FloatArray,
        printTimestamp: Boolean,
        live: Boolean,
        initialPrompt: String?,
        onPartialTranscript: ((String) -> Unit)? = null
    ): String = transcribe(data, printTimestamp, live, initialPrompt, onPartialTranscript)

    suspend fun decodeHold(
        data: FloatArray,
        prompt: String?,
        control: DecodeControl,
        timeoutMs: Long,
        noFallback: Boolean,
        trace: (DecodeTrace) -> Unit
    ): String = transcribe(data, false, true, prompt, null, control,
        if (timeoutMs > 0) System.nanoTime() + timeoutMs * 1_000_000 else Long.MAX_VALUE,
        noFallback, trace)

    private suspend fun transcribe(
        data: FloatArray, printTimestamp: Boolean, live: Boolean, initialPrompt: String?,
        onPartialTranscript: ((String) -> Unit)?, control: DecodeControl? = null,
        callDeadline: Long = Long.MAX_VALUE, noFallback: Boolean = false,
        trace: ((DecodeTrace) -> Unit)? = null
    ): String = withContext(worker) {
        require(ptr != 0L)
        val numThreads = WhisperCpuConfig.preferredThreadCount
        Log.d(LOG_TAG, "Selecting $numThreads threads")
        val listener = onPartialTranscript?.let { publish ->
            val confirmed = StringBuilder()
            TranscriptListener { bytes, isFinalSegment ->
                val text = bytes.decodeToString()
                if (isFinalSegment) {
                    confirmed.appendLine(text)
                    publish(confirmed.toString())
                } else {
                    // A token can end in the middle of a UTF-8 character.
                    publish(confirmed.toString() + text.trimEnd('\uFFFD'))
                }
            }
        }
        val prompt = initialPrompt?.takeIf { it.isNotBlank() }?.let {
            require('\u0000' !in it)
            (it + '\u0000').encodeToByteArray()
        }
        val counts = if (control != null) IntArray(2) else null
        val signal = control?.begin(callDeadline)
        var result = -1
        try {
            result = WhisperLib.fullTranscribe(ptr, numThreads, data, listener, live, prompt,
                signal, noFallback, counts)
        } finally {
            if (control != null) {
                val record = control.end(result, checkNotNull(counts))
                trace?.invoke(record)
                when (record.status) {
                    "cancelled" -> throw CancellationException("Hold cancelled")
                    "timed_out" -> throw DecodeTimeout()
                }
            }
        }
        check(result == 0) { "Whisper transcription failed (error $result)" }
        val textCount = WhisperLib.getTextSegmentCount(ptr)
        return@withContext buildString {
            for (i in 0 until textCount) {
                if (printTimestamp) {
                    val textTimestamp = "[${toTimestamp(WhisperLib.getTextSegmentT0(ptr, i))} --> ${toTimestamp(WhisperLib.getTextSegmentT1(ptr, i))}]"
                    val textSegment = WhisperLib.getTextSegment(ptr, i)
                    append("$textTimestamp: $textSegment\n")
                } else {
                    append(WhisperLib.getTextSegment(ptr, i))
                }
            }
        }
    }

    suspend fun benchMemory(nthreads: Int): String = withContext(worker) {
        return@withContext WhisperLib.benchMemcpy(nthreads)
    }

    suspend fun benchGgmlMulMat(nthreads: Int): String = withContext(worker) {
        return@withContext WhisperLib.benchGgmlMulMat(nthreads)
    }

    suspend fun release() = withContext(worker) {
        if (ptr != 0L) {
            WhisperLib.freeContext(ptr)
            ptr = 0
        }
    }

    protected fun finalize() {
        runBlocking {
            release()
        }
    }

    companion object {
        fun createContextFromFile(filePath: String): WhisperContext {
            val ptr = WhisperLib.initContext(filePath)
            if (ptr == 0L) {
                throw java.lang.RuntimeException("Couldn't create context with path $filePath")
            }
            return WhisperContext(ptr)
        }

        fun createContextFromInputStream(stream: InputStream): WhisperContext {
            val ptr = WhisperLib.initContextFromInputStream(stream)

            if (ptr == 0L) {
                throw java.lang.RuntimeException("Couldn't create context from input stream")
            }
            return WhisperContext(ptr)
        }

        fun createContextFromAsset(assetManager: AssetManager, assetPath: String): WhisperContext {
            val ptr = WhisperLib.initContextFromAsset(assetManager, assetPath)

            if (ptr == 0L) {
                throw java.lang.RuntimeException("Couldn't create context from asset $assetPath")
            }
            return WhisperContext(ptr)
        }

        fun getSystemInfo(): String {
            return WhisperLib.getSystemInfo()
        }
    }
}

@Keep
internal fun interface TranscriptListener {
    fun onUpdate(text: ByteArray, isFinalSegment: Boolean)
}

private class WhisperLib {
    companion object {
        init {
            Log.d(LOG_TAG, "Primary ABI: ${Build.SUPPORTED_ABIS[0]}")
            var loadVfpv4 = false
            var loadV8fp16 = false
            if (isArmEabiV7a()) {
                // armeabi-v7a needs runtime detection support
                val cpuInfo = cpuInfo()
                cpuInfo?.let {
                    Log.d(LOG_TAG, "CPU info: $cpuInfo")
                    if (cpuInfo.contains("vfpv4")) {
                        Log.d(LOG_TAG, "CPU supports vfpv4")
                        loadVfpv4 = true
                    }
                }
            } else if (isArmEabiV8a()) {
                // ARMv8.2a needs runtime detection support
                val cpuInfo = cpuInfo()
                cpuInfo?.let {
                    Log.d(LOG_TAG, "CPU info: $cpuInfo")
                    if (cpuInfo.contains("fphp")) {
                        Log.d(LOG_TAG, "CPU supports fp16 arithmetic")
                        loadV8fp16 = true
                    }
                }
            }

            if (loadVfpv4) {
                Log.d(LOG_TAG, "Loading libwhisper_vfpv4.so")
                System.loadLibrary("whisper_vfpv4")
            } else if (loadV8fp16) {
                Log.d(LOG_TAG, "Loading libwhisper_v8fp16_va.so")
                System.loadLibrary("whisper_v8fp16_va")
            } else {
                Log.d(LOG_TAG, "Loading libwhisper.so")
                System.loadLibrary("whisper")
            }
        }

        // JNI methods
        external fun initContextFromInputStream(inputStream: InputStream): Long
        external fun initContextFromAsset(assetManager: AssetManager, assetPath: String): Long
        external fun initContext(modelPath: String): Long
        external fun freeContext(contextPtr: Long)
        external fun setDeadline(signal: ByteBuffer, deadlineNs: Long)
        external fun fullTranscribe(
            contextPtr: Long,
            numThreads: Int,
            audioData: FloatArray,
            listener: TranscriptListener?,
            live: Boolean,
            prompt: ByteArray?,
            signal: ByteBuffer?,
            noFallback: Boolean,
            counts: IntArray?
        ): Int
        external fun getTextSegmentCount(contextPtr: Long): Int
        external fun getTextSegment(contextPtr: Long, index: Int): String
        external fun getTextSegmentT0(contextPtr: Long, index: Int): Long
        external fun getTextSegmentT1(contextPtr: Long, index: Int): Long
        external fun getSystemInfo(): String
        external fun benchMemcpy(nthread: Int): String
        external fun benchGgmlMulMat(nthread: Int): String
    }
}

//  500 -> 00:05.000
// 6000 -> 01:00.000
private fun toTimestamp(t: Long, comma: Boolean = false): String {
    var msec = t * 10
    val hr = msec / (1000 * 60 * 60)
    msec -= hr * (1000 * 60 * 60)
    val min = msec / (1000 * 60)
    msec -= min * (1000 * 60)
    val sec = msec / 1000
    msec -= sec * 1000

    val delimiter = if (comma) "," else "."
    return String.format("%02d:%02d:%02d%s%03d", hr, min, sec, delimiter, msec)
}

private fun isArmEabiV7a(): Boolean {
    return Build.SUPPORTED_ABIS[0].equals("armeabi-v7a")
}

private fun isArmEabiV8a(): Boolean {
    return Build.SUPPORTED_ABIS[0].equals("arm64-v8a")
}

private fun cpuInfo(): String? {
    return try {
        File("/proc/cpuinfo").inputStream().bufferedReader().use {
            it.readText()
        }
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Couldn't read /proc/cpuinfo", e)
        null
    }
}
