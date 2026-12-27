package com.whispercppdemo.bench

import com.whispercppdemo.recorder.HoldPolicy
import com.whispercppdemo.recorder.HoldSettings
import org.json.JSONObject

internal fun JSONObject.holdConfig() = HoldSettings(
    policy = HoldPolicy.valueOf(optString("policy", "AFTER_2S")),
    silenceRms = optInt("rms", 128),
    prompt = optString("prompt").ifBlank { null },
    releaseTimeoutMs = optLong("release_timeout_ms", 0),
    segmentTimeoutMs = optLong("segment_timeout_ms", 0),
    noFallback = optBoolean("no_fallback", false),
    previews = optBoolean("previews", true),
    verbatim = optBoolean("verbatim", false)
)
