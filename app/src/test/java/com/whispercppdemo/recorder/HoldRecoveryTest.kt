package com.whispercppdemo.recorder

import com.whispercpp.whisper.DecodeTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class HoldRecoveryTest {
    private val speech = ShortArray(FRAME_SAMPLES) { 900 }
    private val quiet = ShortArray(FRAME_SAMPLES)
    private val regular = HoldSettings.floating

    @Test fun unchangedLoopsAndIntentionalRepeats() = runBlocking {
        for ((words, flagged) in listOf(
            "very, very good" to false,
            "lectures lectures lectures lectures lectures lectures lectures lectures" to true,
            "Send it. Send it. Send it. Send it." to true,
            "Is that the time? Is that the time?" to true
        )) {
            val observation = ObserveRepetitions.inspect(words)
            assertEquals(flagged, observation.repeated)
            assertTrue(observation.accept)
            val stream = HoldStream(regular, { _, _ -> words }, {})
            stream.feed(speech)
            assertEquals(words, stream.finish())
        }
    }

    @Test fun finalWindowTimeoutAndFutureRejectionKeepOnlyConfirmedPrefix() = runBlocking {
        for (reject in listOf(false, true)) {
            val hold = HoldSession(regular, 0)
            var calls = 0
            val stream = HoldStream(regular, { _, update ->
                if (++calls == 1) "First sentence." else {
                    update("unconfirmed draft")
                    if (!reject) throw DecodeTimeout()
                    "bad"
                }
            }, {}, policy = TranscriptPolicy { TranscriptPolicy.Verdict(it != "bad", it == "bad") })
            val result = hold.resolve({}) {
                repeat(50) { stream.feed(speech) }
                repeat(5) { stream.feed(quiet) }
                stream.feed(speech)
                hold.release(6_000_000_000)
                stream.finish()
            }
            assertEquals(2, calls)
            assertEquals(HoldResult(HoldOutcome.INTERRUPTED, "First sentence."), result)
            assertTrue(hold.claim(result, true))
            assertFalse(hold.claim(result, true))
        }
    }

    @Test fun noPartialOnShortReplyAndNoFabricatedText() = runBlocking {
        for ((ns, prefix) in listOf(4_999_999_999L to "early", 9_000_000_000L to "")) {
            val hold = HoldSession(regular, 0)
            hold.release(ns)
            val result = hold.resolve({}) { throw HoldInterrupted(prefix, true) }
            assertEquals(HoldResult(HoldOutcome.TIMED_OUT), result)
            assertFalse(hold.claim(result, true))
        }
    }

    @Test fun interruptionWaitsForReleaseAndCancellationWins() = runBlocking {
        withTimeout(2000) {
            for (cancel in listOf(false, true)) {
                val hold = HoldSession(regular, 0)
                val stopped = CompletableDeferred<Unit>()
                val result = async {
                    hold.resolve({ stopped.complete(Unit) }) { throw HoldInterrupted("First.", true) }
                }
                stopped.await()
                assertTrue(hold.interrupted)
                assertFalse(result.isCompleted)
                if (cancel) hold.cancel()
                hold.release(HoldSession.SHORT_HOLD_NS)
                val final = result.await()
                assertEquals(if (cancel) HoldOutcome.CANCELLED else HoldOutcome.INTERRUPTED, final.outcome)
                assertEquals(!cancel, hold.claim(final, true))
                assertFalse(hold.claim(final, true))
            }
        }
    }

    @Test fun cancellationAndIneligibleFieldsCannotBeRevived() = runBlocking {
        val dropped = HoldSession(regular)
        dropped.cancel()
        dropped.release()
        assertTrue(dropped.invalidated)
        assertNull(dropped.releaseNs)
        val late = HoldSession(regular)
        late.release()
        late.cancel()
        val result = late.resolve({}) { "late result" }
        assertEquals(HoldOutcome.CANCELLED, result.outcome)
        assertFalse(late.claim(result, true))
        val moved = HoldSession(regular)
        moved.release()
        val ready = moved.resolve({}) { "ready" }
        assertFalse(moved.claim(ready, false))
        assertFalse(moved.claim(ready, true))
        val next = HoldSession(regular)
        next.release()
        val fresh = next.resolve({}) { "fresh" }
        assertTrue(next.claim(fresh, true))
        assertFalse(next.claim(fresh, true))
    }

    @Test fun noOptionalPreviewWorkWithAnyStartPolicy() = runBlocking {
        for (policy in HoldPolicy.values()) {
            var calls = 0
            val stream = HoldStream(regular.copy(policy = policy), { _, _ -> calls++; "hello" }, {})
            repeat(51) { stream.feed(speech) }
            assertEquals(0, calls)
            assertEquals("hello", stream.finish())
            assertEquals(1, calls)
        }
    }
}
