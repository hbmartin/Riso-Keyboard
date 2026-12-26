package com.whispercppdemo.recorder

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LiveTranscriptionTest {
    @Test
    fun previewsAndCommitsBeforeStopThenFlushesTheTail() = runBlocking {
        withTimeout(3_000) {
            val frames = Channel<ShortArray>(Channel.UNLIMITED)
            val updates = Channel<String>(Channel.UNLIMITED)
            val decodedLengths = mutableListOf<Int>()
            val transcript = async {
                transcribeLiveFrames(
                    frames,
                    decode = { audio, _ ->
                        decodedLengths.add(audio.size)
                        when (decodedLengths.size) {
                            1 -> "first preview"
                            2 -> "first phrase"
                            else -> "final phrase"
                        }
                    },
                    onTranscript = { updates.trySend(it) }
                )
            }

            val speech = ShortArray(FRAME_SAMPLES) { 1024 }
            repeat(20) { frames.send(speech) }
            assertEquals("first preview", updates.receive())

            repeat(5) { frames.send(ShortArray(FRAME_SAMPLES)) }
            assertEquals("first phrase\n", updates.receive())
            assertFalse(transcript.isCompleted)

            repeat(4) { frames.send(speech) }
            frames.close()
            assertEquals("first phrase\nfinal phrase", transcript.await())
            assertEquals(listOf(32_000, 40_000, 17_600), decodedLengths)
        }
    }

    @Test
    fun bufferedSpeechGoesStraightToFinalDecodeAfterStop() = runBlocking {
        withTimeout(3_000) {
            val frames = Channel<ShortArray>(Channel.UNLIMITED)
            val previewStarted = CompletableDeferred<Unit>()
            val finishPreview = CompletableDeferred<Unit>()
            val decodedLengths = mutableListOf<Int>()
            val transcript = async {
                transcribeLiveFrames(frames, { audio, _ ->
                    decodedLengths.add(audio.size)
                    if (decodedLengths.size == 1) {
                        previewStarted.complete(Unit)
                        finishPreview.await()
                        "preview"
                    } else {
                        "complete phrase"
                    }
                }, {})
            }

            val speech = ShortArray(FRAME_SAMPLES) { 1024 }
            repeat(20) { frames.send(speech) }
            previewStarted.await()
            repeat(45) { frames.send(speech) }
            frames.close()
            finishPreview.complete(Unit)

            assertEquals("complete phrase", transcript.await())
            assertEquals(listOf(32_000, 104_000), decodedLengths)
        }
    }

    @Test
    fun silenceDoesNotRunWhisper() = runBlocking {
        val frames = Channel<ShortArray>(Channel.UNLIMITED)
        repeat(100) { frames.send(ShortArray(FRAME_SAMPLES)) }
        frames.close()

        val transcript = transcribeLiveFrames(frames, { _, _ -> error("Unexpected decode") }, {})
        assertEquals("", transcript)
    }
}
