package com.whispercppdemo

import android.content.res.AssetManager
import com.whispercpp.whisper.WhisperContext
import com.whispercppdemo.recorder.HoldSettings
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object WhisperModel {
    data class Loaded(val name: String, val context: WhisperContext)
    data class Experiment(val file: File, val settings: HoldSettings)
    // Set once during application startup by the opt-in lab build only.
    var experiment: Experiment? = null

    private val lock = Mutex()
    private var loaded: Loaded? = null

    // Both the demo screen and the floating mic use the same model for the life of the process.
    suspend fun load(assets: AssetManager): Loaded = lock.withLock {
        loaded ?: withContext(Dispatchers.IO + NonCancellable) {
            experiment?.file?.let { file ->
                return@withContext Loaded(file.name, WhisperContext.createContextFromFile(file.path))
                    .also { loaded = it }
            }
            val name = checkNotNull(assets.list("models")?.firstOrNull()) { "No Whisper model was bundled" }
            Loaded(name, WhisperContext.createContextFromAsset(assets, "models/$name"))
                .also { loaded = it }
        }
    }
}
