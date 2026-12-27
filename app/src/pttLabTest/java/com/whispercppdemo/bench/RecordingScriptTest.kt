package com.whispercppdemo.bench

import androidx.test.platform.app.InstrumentationRegistry
import com.whispercppdemo.R
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecordingScriptTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    @get:Rule val temp = TemporaryFolder(context.cacheDir)
    private val script by lazy {
        val data = context.resources.openRawResource(R.raw.personal_script).bufferedReader().use { it.readText() }
        RecordingScript(temp.root, JSONObject(data))
    }

    @Test fun allPersonalSlotsHaveTheRightDefaultsWithoutWritingFiles() {
        assertEquals(30, script.personal.distinct().size)
        assertTrue(script.personal.take(24).none { it.endsWith("-office") })
        assertTrue(script.personal.takeLast(6).all { it.endsWith("-office") })
        for (i in 1..6) {
            val prefix = "personal/$i-"
            for (kind in listOf("ordinary", "term", "office")) {
                assertTrue(script.wording(prefix + kind).isNotBlank())
            }
            assertEquals(script.wording(prefix + "ordinary"), script.wording(prefix + "soft"))
            assertEquals("", script.wording(prefix + "empty"))
            assertTrue(script.cue(prefix + "empty").contains("Stay silent"))
        }
        assertEquals("Sounds good.", script.wording("personal/1-ordinary"))
        assertEquals("", script.wording("personal/fan"))
        assertEquals("", script.wording("vocabulary/1-target"))
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test fun shortSetUsesExistingTakesAndSkipsTheLongGroup() {
        val short = script.shortPersonal
        assertEquals(25, short.distinct().size)
        assertEquals(script.personal.take(20) + script.personal.takeLast(6).take(5), short)
        assertEquals("personal/5-office", short.last())
        assertTrue(short.none { it.contains("/6-") })
        assertTrue(short.all { it.endsWith("-empty") || script.wording(it).isNotBlank() })
    }

    @Test fun correctionsOverrideTheScriptAndSoftInheritsOnlyUntilSaved() {
        val dir = temp.newFolder("personal")
        dir.resolve("1-ordinary.txt").writeText("See you.")
        assertFalse(script.saved("personal/1-ordinary"))
        dir.resolve("1-ordinary.wav").createNewFile()
        assertTrue(script.saved("personal/1-ordinary"))
        assertEquals("See you.", script.wording("personal/1-ordinary"))
        assertEquals("See you.", script.wording("personal/1-soft"))
        dir.resolve("1-soft.txt").writeText("Saved soft take.")
        assertEquals("Saved soft take.", script.wording("personal/1-soft"))
        dir.resolve("1-empty.wav").createNewFile()
        assertTrue(script.saved("personal/1-empty"))
        temp.newFolder("vocabulary").resolve("2-target.txt").writeText("My own example.")
        assertEquals("My own example.", script.wording("vocabulary/2-target"))
    }
}
