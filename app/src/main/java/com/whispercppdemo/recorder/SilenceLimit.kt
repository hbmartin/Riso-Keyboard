package com.whispercppdemo.recorder

internal fun ShortArray.meanSquare(): Long = sumOf { it.toLong() * it } / size

/** Count captured samples independently of the decoder queue or UI timer. */
internal class SilenceLimit(seconds: Int, rms: Int) {
    private val limit = seconds * SAMPLE_RATE
    private val threshold = rms.toLong() * rms
    private var quietSamples = 0

    fun reached(frame: ShortArray): Boolean {
        if (quietSamples >= limit) return false
        quietSamples = if (frame.meanSquare() < threshold) quietSamples + frame.size else 0
        return quietSamples >= limit
    }
}
