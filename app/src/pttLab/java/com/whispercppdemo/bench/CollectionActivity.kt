package com.whispercppdemo.bench

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.MediaPlayer
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.EditorInfo
import android.widget.*
import com.whispercppdemo.R
import com.whispercppdemo.recorder.Recorder
import com.whispercppdemo.recorder.SAMPLE_RATE
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONObject

/** Private WAVs and reference text. Nothing starts until the user taps Record. */
class CollectionActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val targets = listOf("under 2", "2 to <5", "5 to <15", "15 to <30", "30 to 60", "over 60")
    private val root by lazy { filesDir.resolve("ptt/recordings") }
    private val script by lazy {
        val text = resources.openRawResource(R.raw.personal_script).bufferedReader().use { it.readText() }
        RecordingScript(root, JSONObject(text))
    }
    private val allSlots by lazy {
        buildList {
            addAll(script.personal)
            for (track in listOf("room", "fan", "typing", "voices")) add("personal/$track")
            for (i in 1..6) for (kind in listOf("target", "similar", "unrelated"))
                add("vocabulary/$i-$kind")
        }
    }
    private lateinit var shortSet: CheckBox
    private val personal get() = if (shortSet.isChecked) script.shortPersonal else script.personal
    private val slots get() = if (shortSet.isChecked) script.shortPersonal else allSlots
    private lateinit var slot: Spinner
    private lateinit var next: Button
    private lateinit var progress: TextView
    private lateinit var cue: TextView
    private lateinit var reading: ScrollView
    private lateinit var caption: TextView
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
        val pad = (16 * resources.displayMetrics.density).toInt()
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad / 2)
            isFocusableInTouchMode = true
        }
        fun row() = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            body.addView(this, -1, -2)
        }
        fun LinearLayout.label(value: String, size: Float) = TextView(context).apply {
            setTextColor(Color.BLACK)
            textSize = size
            text = value
            this@label.addView(this)
        }
        fun LinearLayout.button(value: String, action: () -> Unit) = Button(context).apply {
            isAllCaps = false
            text = value
            setOnClickListener { action() }
            this@button.addView(this, LinearLayout.LayoutParams(0, -2, 1f))
        }
        val header = row()
        header.label("PTT Lab recordings", 21f).apply {
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        progress = header.label("", 15f)
        val preferences = getPreferences(MODE_PRIVATE)
        shortSet = CheckBox(this).apply {
            text = "Short set · 25 takes up to 60 s"
            isChecked = state?.getBoolean("short_set")
                ?: intent.getBooleanExtra("short_set", preferences.getBoolean("short_set", false))
            body.addView(this)
        }
        val navigation = row()
        slot = Spinner(this)
        navigation.addView(slot, LinearLayout.LayoutParams(0, -2, 1f))
        fun selectSet(previous: String?) {
            preferences.edit().putBoolean("short_set", shortSet.isChecked).apply()
            slot.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
                slots.map { id ->
                    val i = id.substringAfter('/').substringBefore('-').toIntOrNull()
                    if (i == null) "Background · ${id.substringAfter('/')}"
                    else "${id.substringAfterLast('-').replaceFirstChar(Char::uppercase)} · ${targets[i-1]} s"
                })
            val resume = previous?.takeIf { it in slots } ?: personal.firstOrNull { !script.saved(it) }
            slot.setSelection(slots.indexOf(resume).coerceAtLeast(0))
        }
        selectSet(state?.getString("slot"))
        shortSet.setOnCheckedChangeListener { _, _ ->
            selectSet(null)
            refresh()
        }
        next = Button(this).apply {
            isAllCaps = false
            text = "Next"
            setOnClickListener { slot.setSelection(slot.selectedItemPosition + 1) }
            navigation.addView(this)
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, pad, 0, pad)
        }
        reading = ScrollView(this).apply {
            addView(page)
            body.addView(this, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        cue = page.label("", 18f).apply { setLineSpacing(0f, 1.2f) }
        caption = page.label("", 15f).apply { setPadding(0, pad, 0, pad / 2) }
        words = EditText(this).apply {
            hint = "Exactly what you said"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            minLines = 2
            textSize = 24f
            setLineSpacing(0f, 1.18f)
            gravity = Gravity.TOP or Gravity.START
            page.addView(this, -1, -2)
        }
        status = body.label("", 17f)
        val controls = row()
        record = controls.button("Record") {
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
        play = controls.button("Listen") {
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
        val actions = row()
        save = actions.button("Save") {
            val file = pending
            if (spoken && words.text.isBlank()) status.text = "Enter the spoken words before saving."
            else if (file != null && !file.renameTo(audio)) status.text = "Could not save audio."
            else {
                pending = null
                if (spoken) reference.writeText(words.text.toString().trim())
                refresh()
            }
        }
        cancel = actions.button("Discard take") { discard() }
        slot.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) = refresh()
            override fun onNothingSelected(parent: AdapterView<*>) = Unit
        }
        setContentView(body)
        body.requestFocus()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("slot", key)
        outState.putBoolean("short_set", shortSet.isChecked)
        super.onSaveInstanceState(outState)
    }

    private fun refresh() {
        stopPlayback()
        val file = pending ?: audio
        val seconds = ((file.length() - 44).coerceAtLeast(0)) / (2.0 * SAMPLE_RATE)
        val actual = 1 + listOf(2, 5, 15, 30).count { seconds >= it } + if (seconds > 60) 1 else 0
        val valid = seconds > 0 && (group == null || group == actual)
        progress.text = "${personal.count(script::saved)} / ${personal.size} saved"
        progress.visibility = if (key in personal) View.VISIBLE else View.GONE
        cue.text = script.cue(key)
        caption.text = if (pending == null) "Reference · tap to edit" else "Check the wording against your recording."
        caption.visibility = if (spoken) View.VISIBLE else View.GONE
        words.isFocusableInTouchMode = true
        if (pending == null) words.setText(if (spoken) script.wording(key) else "")
        words.visibility = if (spoken) View.VISIBLE else View.GONE
        reading.scrollTo(0, 0)
        slot.isEnabled = pending == null
        shortSet.isEnabled = pending == null
        next.isEnabled = pending == null && slot.selectedItemPosition < slots.lastIndex
        play.isEnabled = file.exists()
        record.text = "Record"
        record.isEnabled = pending == null
        save.isEnabled = valid && (pending != null || spoken)
        save.text = when {
            pending != null && audio.exists() -> "Replace saved recording"
            pending == null && spoken && audio.exists() -> "Save wording"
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
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(words.windowToken, 0)
        words.isFocusable = false
        reading.scrollTo(0, 0)
        caption.text = "Read aloud"
        audio.parentFile!!.mkdirs()
        val temp = File.createTempFile("take", ".wav", cacheDir)
        val current = Recorder()
        recorder = current
        shortSet.isEnabled = false
        slot.isEnabled = false
        next.isEnabled = false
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
