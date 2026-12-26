package com.whispercppdemo.bench

import android.app.Application
import com.whispercppdemo.WhisperModel
import com.whispercppdemo.recorder.HoldPolicy
import com.whispercppdemo.recorder.HoldSettings
import org.json.JSONObject
import java.io.File

class LabApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val dir = File(filesDir, "ptt")
        val active = File(dir, "active.json")
        val spec = if (active.isFile) JSONObject(active.readText()) else JSONObject()
        val model = spec.optString("model", "base")
        require(model in setOf("base", "base.en", "tiny.en-q5_1"))
        WhisperModel.experiment = WhisperModel.Experiment(File(dir, "$model.bin"), HoldSettings(
            HoldPolicy.valueOf(spec.optString("policy", "AFTER_2S")),
            spec.optInt("rms", 128), spec.optString("prompt").ifBlank { null }
        ))
    }
}
