package com.whispercppdemo.recorder

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
internal class HoldPolicyTest(private val policy: HoldPolicy, private val scenario: String) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0} {1}")
        fun cases() = HoldPolicy.values().flatMap { p ->
            listOf("19", "20", "21", "49", "50", "51", "79", "80", "81",
                "pause4", "pause5", "pause6", "silence", "partial", "busy", "cancel")
                .map { arrayOf(p, it) }
        }
    }

    @Test fun boundary() = runBlocking {
        withTimeout(3000) {
            var frame = 0
            var released = false
            val started = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val calls = mutableListOf<Pair<Int, Int>>()
            val updates = mutableListOf<String>()
            val stream = HoldStream(HoldSettings(policy), { data, _ ->
                if (!released) assertTrue(frame * FRAME_SAMPLES >= policy.startSamples)
                calls.add(frame to data.size)
                if (scenario in listOf("busy", "cancel")) {
                    started.complete(Unit)
                    resume.await()
                }
                "part${calls.size}"
            }, { updates.add(it) })
            suspend fun feed(count: Int, value: Short = 1024, size: Int = FRAME_SAMPLES) {
                repeat(count) {
                    frame++
                    stream.feed(ShortArray(size) { value }, released = released)
                }
            }
            when {
                scenario == "silence" -> {
                    feed(330, 0)
                    assertEquals("", stream.finish())
                    assertTrue(calls.isEmpty())
                }
                scenario == "partial" -> {
                    feed(12)
                    released = true
                    feed(1, size = 37)
                    assertEquals("part1", stream.finish())
                    assertEquals(12 * FRAME_SAMPLES + 37, calls.single().second)
                }
                scenario == "busy" || scenario == "cancel" -> {
                    val worker = async {
                        feed(51)
                        released = true
                        stream.finish()
                    }
                    started.await()
                    released = true
                    if (scenario == "cancel") {
                        worker.cancelAndJoin()
                        assertTrue(updates.isEmpty())
                    } else {
                        resume.complete(Unit)
                        val final = worker.await()
                        assertEquals("part${calls.size}", final)
                        assertEquals(51 * FRAME_SAMPLES, calls.last().second)
                    }
                }
                scenario.startsWith("pause") -> {
                    val gap = scenario.last().digitToInt()
                    feed(5)
                    feed(gap, 0)
                    feed(5)
                    val early = policy == HoldPolicy.LIVE && gap >= 5
                    assertEquals(if (early) 1 else 0, calls.size)
                    released = true
                    assertEquals(if (early) "part1\npart2" else "part1", stream.finish())
                    if (!early) assertEquals((10 + gap) * FRAME_SAMPLES, calls.single().second)
                }
                else -> {
                    val n = scenario.toInt()
                    feed(n - 1)
                    val first = maxOf(20, policy.startSamples / FRAME_SAMPLES)
                    assertEquals(n > first, calls.isNotEmpty())
                    if (calls.isNotEmpty()) assertEquals(first, calls.first().first)
                    released = true
                    feed(1)
                    val final = stream.finish()
                    if (n >= 80 && policy != HoldPolicy.RELEASE) {
                        assertEquals("part${calls.size-1}\npart${calls.size}", final)
                    } else {
                        assertEquals("part${calls.size}", final)
                        assertEquals(n * FRAME_SAMPLES, calls.last().second)
                    }
                    if (n <= first) assertEquals(1, calls.size)
                }
            }
        }
    }
}

class SilenceTest {
    @Test fun exactFrameThresholdAndLongRelease() = runBlocking {
        for (threshold in listOf(64, 128, 256)) {
            for (level in threshold-1..threshold+1) {
                var calls = 0
                val stream = HoldStream(HoldSettings(HoldPolicy.RELEASE, threshold), { audio, _ ->
                    calls++
                    assertEquals(610 * FRAME_SAMPLES, audio.size)
                    "end"
                }, {})
                repeat(610) { stream.feed(ShortArray(FRAME_SAMPLES) { level.toShort() }) }
                assertEquals(0, calls)
                assertEquals(if (level >= threshold) "end" else "", stream.finish())
                assertEquals(if (level >= threshold) 1 else 0, calls)
            }
        }
    }
}
