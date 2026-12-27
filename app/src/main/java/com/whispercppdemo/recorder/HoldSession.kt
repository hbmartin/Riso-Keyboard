package com.whispercppdemo.recorder

import com.whispercpp.whisper.DecodeControl
import kotlinx.coroutines.CompletableDeferred

/** Only a confirmed window passes this boundary. Never rewrite the words. */
internal fun interface TranscriptPolicy {
    fun inspect(text: String): Verdict
    data class Verdict(val accept: Boolean, val repeated: Boolean)
}

internal object ObserveRepetitions : TranscriptPolicy {
    private val word = Regex("[\\p{L}\\p{N}]+")
    override fun inspect(text: String): TranscriptPolicy.Verdict {
        val words = word.findAll(text.lowercase().replace("'", "").replace("’", "")).map { it.value }.toList()
        // Flag short phrases after four copies, longer phrases after two.
        val loop = (1..minOf(32, words.size / 2)).any { width ->
            val needed = width * (if (width < 4) 3 else 1)
            var matching = 0
            (width until words.size).any { i ->
                matching = if (words[i] == words[i - width]) matching + 1 else 0
                matching >= needed
            }
        }
        return TranscriptPolicy.Verdict(accept = true, repeated = loop)
    }
}

internal enum class HoldOutcome { COMPLETED, INTERRUPTED, TIMED_OUT, CANCELLED, FAILED }
internal data class HoldResult(val outcome: HoldOutcome, val text: String = "")
internal class HoldInterrupted(val confirmed: String, val timedOut: Boolean) : Exception()

/** All field and gesture transitions run on the main thread. Only control crosses into JNI. */
internal class HoldSession(val settings: HoldSettings, private val pressedNs: Long = System.nanoTime()) {
    val control = DecodeControl()
    private val released = CompletableDeferred<Unit>()
    private var short = false
    private var consumed = false
    var invalidated = false
        private set
    var releaseNs: Long? = null
        private set
    var interrupted = false
        private set

    fun release(atNs: Long = System.nanoTime()) {
        if (invalidated || releaseNs != null) return
        releaseNs = atNs
        short = atNs - pressedNs < SHORT_HOLD_NS
        if (short && settings.releaseTimeoutMs > 0) {
            control.limitAt(atNs + settings.releaseTimeoutMs * 1_000_000)
        }
        released.complete(Unit)
    }

    fun cancel() {
        invalidated = true
        control.cancel()
        released.complete(Unit)
    }

    suspend fun resolve(onInterrupted: () -> Unit, record: suspend () -> String): HoldResult {
        val result = try {
            HoldResult(HoldOutcome.COMPLETED, record())
        } catch (stop: HoldInterrupted) {
            if (invalidated) return HoldResult(HoldOutcome.CANCELLED)
            interrupted = true
            onInterrupted()
            released.await()
            recover(stop, short)
        }
        return if (invalidated || releaseNs == null) HoldResult(HoldOutcome.CANCELLED) else result
    }

    /** Claim at most once, immediately before the synchronous commit request. */
    fun claim(result: HoldResult, eligible: Boolean): Boolean {
        if (consumed || invalidated || releaseNs == null) return false
        consumed = true
        return eligible && result.text.isNotBlank() &&
            (result.outcome == HoldOutcome.COMPLETED || result.outcome == HoldOutcome.INTERRUPTED)
    }

    companion object {
        const val SHORT_HOLD_NS = 5_000_000_000L

        fun recover(stop: HoldInterrupted, short: Boolean): HoldResult {
            val prefix = if (short) "" else stop.confirmed
            return if (prefix.isNotBlank()) HoldResult(HoldOutcome.INTERRUPTED, prefix)
            else HoldResult(if (stop.timedOut) HoldOutcome.TIMED_OUT else HoldOutcome.INTERRUPTED)
        }
    }
}
