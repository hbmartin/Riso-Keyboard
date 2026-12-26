package com.whispercppdemo

import android.content.res.AssetManager
import com.whispercpp.whisper.WhisperContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object WhisperModel {
    data class Loaded(val name: String, val context: WhisperContext)

    private val lock = Mutex()
    private var loaded: Loaded? = null

    // Both the demo screen and the floating mic use the same model for the life of the process.
    suspend fun load(assets: AssetManager): Loaded = lock.withLock {
        loaded ?: withContext(Dispatchers.IO + NonCancellable) {
            val name = checkNotNull(assets.list("models")?.firstOrNull()) { "No Whisper model was bundled" }
            Loaded(name, WhisperContext.createContextFromAsset(assets, "models/$name"))
                .also { loaded = it }
        }
    }
}
