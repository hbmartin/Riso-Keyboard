package com.whispercppdemo.bench

import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import com.whispercpp.whisper.WhisperContext
import com.whispercpp.whisper.WhisperCpuConfig
import com.whispercppdemo.recorder.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test

private fun now() = SystemClock.elapsedRealtimeNanos()
private fun millis(ns: Long) = ns / 1_000_000.0

private fun File.hash(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().buffered().use { input ->
        val bytes = ByteArray(65536)
        while (true) {
            val n = input.read(bytes)
            if (n < 0) break
            digest.update(bytes, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private fun File.pcm(): ShortArray {
    require(length() > 0 && length() % 2 == 0L)
    val data = ByteBuffer.wrap(readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    return ShortArray(data.remaining()).also { data.get(it) }
}

/** One process per block. Inputs and transcripts stay in the lab app's private directory. */
class ReplayTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(app.filesDir, "ptt")
    private val power get() = app.getSystemService(PowerManager::class.java)

    @Test fun replay() = runBlocking {
        check(app.packageName == "com.whispercppdemo.pttlab")
        val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WhisperLab:replay")
        lock.acquire(2L * 60 * 60 * 1000)
        try {
            val plan = JSONObject(File(root, "block.json").readText())
            val token = plan.getString("attempt")
            fun status(message: String) {
                val temp = File(root, "status.tmp")
                temp.writeText(message)
                check(temp.renameTo(File(root, "status")))
            }
            // am instrument can lose its USB connection while the Note keeps working.
            // Publish completion only after the output streams and model are closed.
            status("running $token ${Process.myPid()}")
            try {
                runBlock(plan)
                status("done $token")
            } catch (failure: Throwable) {
                status("failed $token")
                throw failure
            }
        } finally {
            if (lock.isHeld) lock.release()
        }
    }

    private suspend fun coolBetweenTrials(metrics: JSONObject) {
        if (Build.VERSION.SDK_INT < 29) return
        val initial = power.currentThermalStatus
        metrics.put("cooldown_ms", 0)
        if (initial >= PowerManager.THERMAL_STATUS_MODERATE) {
            val start = now()
            while (power.currentThermalStatus > PowerManager.THERMAL_STATUS_LIGHT) {
                check(millis(now() - start) < 15 * 60_000) { "Thermal cooldown timed out" }
                delay(15_000)
            }
            metrics.put("thermal_before_cooldown", initial)
                .put("cooldown_ms", millis(now() - start))
        }
        metrics.put("thermal", power.currentThermalStatus)
    }

    private suspend fun runBlock(plan: JSONObject) {
        val model = File(root, plan.getString("model") + ".bin")
        val checksum = model.hash()
        check(checksum == plan.getString("sha256")) { "Model checksum mismatch" }
        val started = now()
        val ctx = WhisperContext.createContextFromFile(model.absolutePath)
        val loaded = now()
        var probe: EditorProbe? = null
        try {
            val warmup = File(root, "jfk.pcm").pcm()
            val samples = FloatArray(warmup.size) { warmup[it] / 32768f }
            val warm = now()
            val words = ctx.transcribeData(samples, printTimestamp = false, live = true)
            val meta = JSONObject().put("block", plan.getString("block"))
                .put("attempt", plan.getString("attempt"))
                .put("device", Build.MODEL).put("sdk", Build.VERSION.SDK_INT)
                .put("threads", WhisperCpuConfig.preferredThreadCount)
                .put("model", plan.getString("model")).put("sha256", checksum)
                .put("bytes", model.length()).put("load_ms", millis(loaded - started))
                .put("process_to_ready_ms", loaded / 1000000 - Process.getStartElapsedRealtime())
                .put("first_decode_ms", millis(now() - warm)).put("warmup", words)
                .put("power_save", power.isPowerSaveMode)
            File(root, "setup.json").writeText(meta.toString())
            check(words.contains("country", ignoreCase = true)) { "JFK warmup did not transcribe" }
            val trials = plan.getJSONArray("trials")
            for (i in 0 until trials.length()) {
                val trial = trials.getJSONObject(i)
                val id = trial.getString("id")
                val clip = File(root, trial.getString("clip") + ".pcm")
                check(clip.hash() == trial.getString("audio_sha256"))
                val data = clip.pcm()
                check(data.size == trial.getInt("samples"))
                val metrics = JSONObject().put("id", id).put("block", plan.getString("block"))
                    .put("samples", data.size)
                coolBetweenTrials(metrics)
                val sleepStart = SystemClock.elapsedRealtime() - SystemClock.uptimeMillis()
                val result = try {
                    val editor = trial.getString("stage") == "F"
                    if (editor && probe == null) probe = EditorProbe()
                    Replay(ctx, metrics, trial, if (editor) probe else null).run(data)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    metrics.put("error", e.javaClass.simpleName + ": " + e.message)
                    ""
                }
                // Persist each attempt before the next one so disconnects are recoverable.
                metrics.put("sleep_ms", maxOf(0L, SystemClock.elapsedRealtime() -
                    SystemClock.uptimeMillis() - sleepStart))
                File(root, "outputs.jsonl").appendText(JSONObject().put("id", id)
                    .put("text", result).toString() + "\n")
                File(root, "events.jsonl").appendText(metrics.toString() + "\n")
            }
        } finally {
            probe?.close()
            ctx.release()
        }
    }
}

private class Replay(
    private val model: WhisperContext,
    private val metrics: JSONObject,
    private val trial: JSONObject,
    private val probe: EditorProbe?
) : StreamObserver {
    private val settings = HoldSettings(HoldPolicy.valueOf(trial.getString("policy")),
        trial.getInt("rms"), trial.optString("prompt").ifBlank { null })
    private val calls = JSONArray()
    private val consumed = AtomicInteger()
    private val discarded = AtomicInteger()
    private var kind = ""
    private var start = 0L
    @Volatile private var release = 0L
    private var peak = 0
    private var pendingAtRelease = 0
    private var unconfirmedAtRelease = 0
    private var firstFrame = 0L
    private var lastFrame = 0L
    private var busy = 0L
    private var decodeTime = 0L
    private var lastDraft = ""
    private var revisions = 0

    override fun consumed(samples: Int) { consumed.addAndGet(samples) }
    override fun discarded(samples: Int) { discarded.addAndGet(samples) }
    override fun decoding(kind: String, samples: Int) { this.kind = kind }

    private suspend fun decode(samples: FloatArray, @Suppress("UNUSED_PARAMETER") ignored: (String) -> Unit): String {
        val before = now()
        val result = model.transcribeWithPrompt(samples, false, true, settings.prompt)
        val after = now()
        decodeTime += after - before
        if (release in (before + 1)..after) busy = after - release
        calls.put(JSONObject().put("kind", kind).put("samples", samples.size)
            .put("prompted", settings.prompt != null)
            .put("start_ms", millis(before - start)).put("end_ms", millis(after - start)))
        return result
    }

    private fun draft(text: String) {
        if (text.isBlank() || text == lastDraft) return
        if (lastDraft.isNotEmpty() && !text.startsWith(lastDraft)) revisions++
        if (release == 0L && !metrics.has("first_draft_ms")) {
            metrics.put("first_draft_ms", millis(now() - start))
        }
        if (release == 0L) probe?.preview(text)
        lastDraft = text
    }

    suspend fun run(data: ShortArray): String {
        val paced = trial.getBoolean("paced")
        probe?.press(trial.getString("path"))
        start = now()
        try {
            val result = if (paced) pacedReplay(data) else {
                val stream = HoldStream(settings, ::decode, ::draft, observer = this)
                for (offset in data.indices step FRAME_SAMPLES) {
                    val end = minOf(data.size, offset + FRAME_SAMPLES)
                    stream.feed(data.copyOfRange(offset, end), released = end == data.size)
                }
                stream.finish()
            }
            val end = now()
            if (paced) {
                metrics.put("release_ms", millis(release - start))
                    .put("unconfirmed_samples_at_release", unconfirmedAtRelease)
                    .put("queued_samples_at_release", pendingAtRelease)
                    .put("busy_after_release_ms", millis(busy))
                    .put("first_frame_ms", millis(firstFrame - start))
                    .put("last_frame_ms", millis(lastFrame - start))
                    .put("release_to_transcript_ms", millis(end - release))
            } else {
                metrics.remove("first_draft_ms")
            }
            val finalText = result.asPhrase()
            probe?.finish(finalText, metrics)
            return finalText
        } finally {
            metrics.put("calls", calls).put("decode_ms", millis(decodeTime))
                .put("unconsumed_samples", data.size - consumed.get())
                .put("consumed_samples", consumed.get()).put("peak_queue_frames", peak)
                .put("revisions", revisions)
        }
    }

    private suspend fun pacedReplay(data: ShortArray): String = coroutineScope {
        val channel = Channel<ShortArray>(300)
        launch(Dispatchers.IO) {
            try {
                for (offset in data.indices step FRAME_SAMPLES) {
                    val end = minOf(data.size, offset + FRAME_SAMPLES)
                    val deadline = start + end.toLong() * 1_000_000_000 / SAMPLE_RATE
                    val wait = deadline - now()
                    if (wait > 0) delay((wait + 999999) / 1000000)
                    val pending = end - consumed.get()
                    lastFrame = now()
                    if (firstFrame == 0L) firstFrame = lastFrame
                    if (end == data.size) {
                        pendingAtRelease = pending
                        unconfirmedAtRelease = end - discarded.get()
                        release = now()
                        probe?.release(release)
                    }
                    peak = maxOf(peak, (pending + FRAME_SAMPLES - 1) / FRAME_SAMPLES)
                    check(channel.trySend(data.copyOfRange(offset, end)).isSuccess) { "Capture queue overflow" }
                }
            } finally {
                channel.close()
            }
        }
        transcribeLiveFrames(channel, ::decode, ::draft, settings = settings,
            released = { release != 0L }, observer = this@Replay)
    }
}
