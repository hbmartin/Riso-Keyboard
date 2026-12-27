package com.whispercppdemo.bench

import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import com.whispercpp.whisper.DecodeControl
import com.whispercpp.whisper.DecodeTimeout
import com.whispercpp.whisper.DecodeTrace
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
    private val settings = trial.holdConfig()
    private val control = DecodeControl()
    private val short = trial.getInt("samples") < 5 * SAMPLE_RATE
    private var repetitionCount = 0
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
    override fun repetition() { repetitionCount++ }
    override fun decoding(kind: String, samples: Int) { this.kind = kind }

    private suspend fun decode(samples: FloatArray, @Suppress("UNUSED_PARAMETER") ignored: (String) -> Unit): String {
        val before = now()
        val call = JSONObject().put("kind", kind).put("samples", samples.size)
            .put("prompted", settings.prompt != null).put("start_ms", millis(before - start))
        try {
            return model.decodeHold(samples, settings.prompt, control,
                settings.segmentTimeoutMs, settings.noFallback) { trace ->
                call.put("attempts", trace.attempts).put("fallbacks", trace.fallbacks)
                    .put("status", trace.status)
                trace.abortLatencyMs?.let { metrics.put("abort_latency_ms", it) }
            }
        } finally {
            val after = now()
            decodeTime += after - before
            if (release in (before + 1)..after) busy = after - release
            calls.put(call.put("end_ms", millis(after - start)))
        }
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
            val result = try {
                val text = if (paced) pacedReplay(data) else {
                    val stream = HoldStream(settings, ::decode, ::draft, observer = this)
                    for (offset in data.indices step FRAME_SAMPLES) {
                        val end = minOf(data.size, offset + FRAME_SAMPLES)
                        stream.feed(data.copyOfRange(offset, end), released = end == data.size)
                    }
                    stream.finish()
                }
                HoldResult(HoldOutcome.COMPLETED, text)
            } catch (stop: HoldInterrupted) {
                metrics.put("timed_out", stop.timedOut).put("stopped_before_release", paced && release == 0L)
                HoldSession.recover(stop, short)
            }
            val end = now()
            metrics.put("outcome", result.outcome.name).put("previews", settings.previews)
                .put("verbatim", settings.verbatim)
                .put("no_fallback", settings.noFallback).put("repeated_segments", repetitionCount)
            if (paced && release == 0L) {
                // Capture stopped on an interruption. Wait for the scripted finger-up
                // without feeding more audio. There was no successful transcript time.
                val remaining = start + data.size.toLong() * 1_000_000_000 / SAMPLE_RATE - now()
                if (remaining > 0) delay((remaining + 999999) / 1000000)
                release = now()
                pendingAtRelease = data.size - consumed.get()
                unconfirmedAtRelease = data.size - discarded.get()
                probe?.release(release)
            }
            if (paced) {
                metrics.put("release_ms", millis(release - start))
                    .put("unconfirmed_samples_at_release", unconfirmedAtRelease)
                    .put("queued_samples_at_release", pendingAtRelease)
                    .put("busy_after_release_ms", millis(busy))
                    .put("first_frame_ms", millis(firstFrame - start))
                    .put("last_frame_ms", millis(lastFrame - start))
                if (result.outcome == HoldOutcome.COMPLETED) {
                    metrics.put("release_to_transcript_ms", millis(end - release))
                }
            } else {
                metrics.remove("first_draft_ms")
            }
            val finalText = if (settings.verbatim) result.text.ifBlank { "" } else result.text.asPhrase()
            probe?.finish(finalText, metrics)
            if (paced) metrics.put("release_to_ready_ms", millis(now() - release))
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
                        if (short && settings.releaseTimeoutMs > 0) {
                            control.limitAt(System.nanoTime() + settings.releaseTimeoutMs * 1_000_000)
                        }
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

/** Uses the base and JFK fixtures provisioned by a base smoke run. */
class NativeRecoveryTest {
    @Test fun stoppedCaptureWaitsForReleaseInEditor() = runBlocking {
        EditorProbe().use { probe ->
            for (cancel in listOf(false, true)) {
                probe.press("floating")
                val hold = HoldSession(HoldSettings.floating, 0L)
                val stopped = CompletableDeferred<Unit>()
                val pending = async {
                    hold.resolve({ stopped.complete(Unit) }) {
                        var first = true
                        val stream = HoldStream(hold.settings, { _, _ ->
                            if (!first) throw DecodeTimeout()
                            first = false
                            "First"
                        }, {})
                        repeat(160) { stream.feed(ShortArray(FRAME_SAMPLES) { 1000 }) }
                        error("Second window should time out")
                    }
                }
                withTimeout(3000) { stopped.await() }
                check(!pending.isCompleted && hold.interrupted)
                if (cancel) hold.cancel()
                probe.release(now())
                hold.release(16_000_000_000L)
                val result = pending.await()
                val text = if (hold.claim(result, true)) result.text else ""
                check(text == if (cancel) "" else "First")
                val metrics = JSONObject()
                probe.finish(text, metrics)
                check(metrics.getBoolean("editor_matches") && metrics.getBoolean("ready"))
                check(metrics.getInt("commits") == if (cancel) 0 else 1)
                check(!hold.claim(result, true))
            }
        }
    }


    @Test fun abortAndReuseWarmContext() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(app.packageName == "com.whispercppdemo.pttlab")
        val root = File(app.filesDir, "ptt")
        val model = File(root, "base.bin")
        check(model.hash() == "60ed5bc3dd14eea856493d334349b405782ddcaf0028d4b5df4088345fba2efe")
        val pcm = File(root, "jfk.pcm").pcm()
        val audio = FloatArray(pcm.size) { pcm[it] / 32768f }
        val context = WhisperContext.createContextFromFile(model.path)
        try {
            suspend fun checkReady() {
                val text = context.decodeHold(audio, null, DecodeControl(), 0, false) {
                    check(it.status == "completed" && it.attempts > 0)
                }
                check("country" in text.lowercase())
            }
            checkReady()
            for (cancel in listOf(true, false)) {
                val control = DecodeControl()
                val trace = CompletableDeferred<DecodeTrace>()
                val decode = async(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        context.decodeHold(audio, null, control, 0, false) { trace.complete(it) }
                        error("Unexpected successful decode after interruption")
                    } catch (_: CancellationException) {
                        check(cancel)
                    } catch (_: DecodeTimeout) {
                        check(!cancel)
                    }
                }
                delay(50)
                if (cancel) control.cancel() else control.limitAt(System.nanoTime())
                decode.await()
                val result = trace.await()
                check(result.status == if (cancel) "cancelled" else "timed_out")
                check(checkNotNull(result.abortLatencyMs) >= 0)
                android.util.Log.d("WhisperRecovery", "status=${result.status} abort_latency_ms=${result.abortLatencyMs}")
                checkReady()
            }
        } finally {
            context.release()
        }
    }
}
