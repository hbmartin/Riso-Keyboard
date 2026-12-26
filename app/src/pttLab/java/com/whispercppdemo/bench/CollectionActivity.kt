package com.whispercppdemo.bench

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.*
import com.whispercppdemo.recorder.Recorder
import com.whispercppdemo.recorder.SAMPLE_RATE
import java.io.File
import kotlinx.coroutines.*

/** Private WAVs and reference text. Nothing starts until the user taps Record. */
class CollectionActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val targets = listOf("under 2", "2 to <5", "5 to <15", "15 to <30", "30 to 60", "over 60")
    private val slots = buildList {
        for (i in 1..6) for (kind in listOf("ordinary", "term", "soft", "office", "empty"))
            add("personal/$i-$kind")
        for (track in listOf("room", "fan", "typing", "voices")) add("personal/$track")
        for (i in 1..6) for (kind in listOf("target", "similar", "unrelated"))
            add("vocabulary/$i-$kind")
    }
    private val root by lazy { filesDir.resolve("ptt/recordings") }
    private lateinit var slot: Spinner
    private lateinit var words: EditText
    private lateinit var status: TextView
    private lateinit var record: Button
    private lateinit var play: Button
    private lateinit var save: Button
    private lateinit var cancel: Button
    private var recorder: Recorder? = null
    private var player: MediaPlayer? = null
    private var pending: File? = null
    private val key get() = slots[slot.selectedItemPosition]
    private val group get() = key.substringAfter('/').substringBefore('-').toIntOrNull()
    private val spoken get() = group != null && !key.endsWith("-empty")
    private val audio get() = root.resolve("$key.wav")
    private val reference get() = root.resolve("$key.txt")

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        fun label(value: String, size: Float) = TextView(this).apply {
            textSize = size
            text = value
            body.addView(this)
        }
        fun button(value: String, action: () -> Unit) = Button(this).apply {
            isAllCaps = false
            text = value
            setOnClickListener { action() }
            body.addView(this)
        }
        label("PTT Lab recordings", 24f)
        label("Use fictional email text. Record the ordinary sentence again softly. Use staged voices only. Save after checking the audio and exact wording.", 16f)
        slot = Spinner(this).apply {
            adapter = ArrayAdapter(this@CollectionActivity, android.R.layout.simple_spinner_dropdown_item,
                slots.map { id ->
                    val i = id.substringAfter('/').substringBefore('-').toIntOrNull()
                    if (i == null) "Background · ${id.substringAfter('/')}"
                    else "${id.substringAfterLast('-').replaceFirstChar(Char::uppercase)} · ${targets[i-1]} s"
                })
            body.addView(this)
        }
        words = EditText(this).apply {
            hint = "Exactly what you said"
            minLines = 2
            body.addView(this)
        }
        status = label("", 18f)
        record = button("Record") {
            val active = recorder
            when {
                active != null -> {
                    active.stop()
                    record.isEnabled = false
                }
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
                else -> capture()
            }
        }
        play = button("Listen") {
            stopPlayback()
            runCatching {
                player = MediaPlayer().apply {
                    setDataSource((pending ?: audio).absolutePath)
                    prepare()
                    setOnCompletionListener { stopPlayback() }
                    start()
                }
            }.onFailure { status.text = "Could not play recording" }
        }
        save = button("Save") {
            val file = pending
            if (spoken && words.text.isBlank()) status.text = "Enter the spoken words before saving."
            else if (file != null && !file.renameTo(audio)) status.text = "Could not save audio."
            else {
                pending = null
                if (spoken) reference.writeText(words.text.toString().trim())
                refresh()
            }
        }
        cancel = button("Discard take") { discard() }
        slot.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) = refresh()
            override fun onNothingSelected(parent: AdapterView<*>) = Unit
        }
        setContentView(ScrollView(this).apply { addView(body) })
    }

    private fun refresh() {
        stopPlayback()
        val file = pending ?: audio
        val seconds = ((file.length() - 44).coerceAtLeast(0)) / (2.0 * SAMPLE_RATE)
        val actual = 1 + listOf(2, 5, 15, 30).count { seconds >= it } + if (seconds > 60) 1 else 0
        val valid = seconds > 0 && (group == null || group == actual)
        if (pending == null) {
            val ref = if (reference.exists()) reference else root.resolve("personal/$group-ordinary.txt")
            words.setText(if (reference.exists() || key.endsWith("-soft") && ref.isFile) ref.readText() else "")
        }
        words.visibility = if (spoken) View.VISIBLE else View.GONE
        slot.isEnabled = pending == null
        play.isEnabled = file.exists()
        record.text = "Record"
        record.isEnabled = pending == null
        save.isEnabled = valid && (pending != null || spoken)
        save.text = when {
            pending == null -> "Save wording"
            audio.exists() -> "Replace saved recording"
            else -> "Save recording"
        }
        cancel.isEnabled = pending != null
        status.text = when {
            !file.exists() -> "Ready · tap Record, then Stop"
            !valid -> "%.2f s · outside this range, discard and retry".format(seconds)
            pending == null -> "%.2f s · saved".format(seconds)
            else -> "%.2f s · check before saving".format(seconds)
        }
    }

    private fun capture() {
        stopPlayback()
        audio.parentFile!!.mkdirs()
        val temp = File.createTempFile("take", ".wav", cacheDir)
        val current = Recorder()
        recorder = current
        slot.isEnabled = false
        play.isEnabled = false
        save.isEnabled = false
        cancel.isEnabled = true
        record.text = "Stop"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        scope.launch {
            val start = SystemClock.elapsedRealtime()
            val timer = launch {
                while (isActive) {
                    val elapsed = SystemClock.elapsedRealtime() - start
                    status.text = "Recording · %.1f s".format(elapsed / 1000.0)
                    if (elapsed >= 125000) current.stop()
                    delay(200)
                }
            }
            var failed = false
            try {
                current.recordToFile(temp)
                if (current === recorder) pending = temp
            } catch (_: Exception) {
                failed = true
            } finally {
                timer.cancel()
                if (temp !== pending) temp.delete()
                if (current === recorder) {
                    recorder = null
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    refresh()
                    if (failed) status.text = "Could not record. Check microphone access."
                }
            }
        }
    }

    private fun stopPlayback() {
        player?.release()
        player = null
    }

    private fun discard() {
        recorder?.stop()
        recorder = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        pending?.delete()
        pending = null
        refresh()
    }

    override fun onPause() {
        if (recorder != null) discard()
        stopPlayback()
        super.onPause()
    }

    override fun onDestroy() {
        pending?.delete()
        scope.cancel()
        super.onDestroy()
    }
}
