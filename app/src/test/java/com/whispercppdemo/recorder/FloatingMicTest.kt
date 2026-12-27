package com.whispercppdemo.recorder

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class FloatingMicTest {
    private val settings = HoldSettings.floating
    private val quiet = ShortArray(FRAME_SAMPLES) { 127 }
    private val voice = ShortArray(FRAME_SAMPLES) { 128 }

    @Test fun silenceIsContinuousSampleTimeAndFiresOnce() {
        val limit = SilenceLimit(10, settings.silenceRms)
        repeat(99) { assertFalse(limit.reached(quiet)) }
        assertFalse(limit.reached(voice))
        repeat(99) { assertFalse(limit.reached(quiet)) }
        assertFalse(limit.reached(ShortArray(FRAME_SAMPLES - 1)))
        assertTrue(limit.reached(shortArrayOf(0)))
        assertFalse(limit.reached(quiet))
        val shorter = SilenceLimit(5, settings.silenceRms)
        repeat(49) { assertFalse(shorter.reached(quiet)) }
        assertTrue(shorter.reached(quiet))
    }

    @Test fun floatingTextKeepsWhisperWhitespaceAndPunctuationAcrossWindows() = runBlocking {
        val segments = ArrayDeque(listOf("  First", ", then\nsecond. "))
        val stream = HoldStream(settings, { _, _ -> segments.removeFirst() }, {})
        stream.feed(voice)
        repeat(5) { stream.feed(quiet) }
        stream.feed(voice)
        assertEquals("  First, then\nsecond. ", stream.finish())
    }

    @Test fun handsFreeInterruptionCanFinishWithoutAnotherFingerUp() = runBlocking {
        val session = HoldSession(settings, 0L)
        val result = withTimeout(1000) {
            session.resolve({ session.release(8_000_000_000) }) {
                throw HoldInterrupted(" Confirmed. ", timedOut = true)
            }
        }
        session.release(9_000_000_000)
        assertEquals(8_000_000_000, session.releaseNs)
        assertEquals(HoldResult(HoldOutcome.INTERRUPTED, " Confirmed. "), result)
        assertTrue(session.claim(result, true))
        assertFalse(session.claim(result, true))
    }
}
