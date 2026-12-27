package com.whispercppdemo.bench

import java.io.File
import org.json.JSONObject

/** Read-aloud copy for set B. Only the recorder sees it, never the decoder. */
internal class RecordingScript(private val root: File, private val prompts: JSONObject) {
    // Match the printed checklist. All filenames remain independent of presentation order.
    val personal = buildList {
        for (i in 1..6) for (kind in listOf("ordinary", "term", "soft", "empty"))
            add("personal/$i-$kind")
        for (i in 1..6) add("personal/$i-office")
    }
    val shortPersonal = personal.filterNot { it.startsWith("personal/6-") }

    fun saved(key: String): Boolean = root.resolve("$key.wav").isFile &&
        (key.endsWith("-empty") || root.resolve("$key.txt").isFile)

    fun wording(key: String): String {
        if (key.endsWith("-empty")) return ""
        val saved = root.resolve("$key.txt")
        if (saved.isFile) return saved.readText()
        if (key !in personal) return ""
        if (key.endsWith("-soft")) return wording(key.removeSuffix("-soft") + "-ordinary")
        return prompts.getString(key.substringAfter('/'))
    }

    fun cue(key: String): String {
        if (key.startsWith("vocabulary/")) return "Use a fresh example and enter what you say."
        if (key !in personal) return "Record the background only. Use staged voices with permission."
        val i = key.substringAfter('/').substringBefore('-').toInt() - 1
        val location = if (key.endsWith("-office")) "Office" else "Home"
        val instruction = when {
            key.endsWith("-empty") -> "Stay silent. " + emptyCues[i]
            key.endsWith("-soft") -> "Speak softly. Repeat the ordinary take word for word."
            else -> "Read in your normal voice."
        }
        return "$location · Aim for ${targets[i]} s\n$instruction"
    }

    private val targets = listOf("1.5", "3.5", "10", "22", "45", "90")
    private val emptyCues = listOf(
        "Record a quiet room.",
        "Leave a fan running.",
        "Type on a keyboard.",
        "Have a willing helper speak across the room about an imaginary trip.",
        "Leave a fan running.",
        "Record a quiet room."
    )
}
