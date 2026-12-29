package com.midive.agent.debug

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RunLogStoreTest {

    private fun tempLogFile(): File {
        val dir = Files.createTempDirectory("midive_log_test").toFile()
        dir.deleteOnExit()
        return File(dir, "runs.json")
    }

    @Test
    fun persistsMasksAndReloadsRuns() {
        val secretKey = "gsk_test_secret_value_1234567890"
        val file = tempLogFile()
        val store = RunLogStore(
            storageFile = file,
            secretsProvider = { listOf(secretKey) },
            asyncPersist = false
        )

        val runId = store.startRun(
            transcript = "Open YouTube with $secretKey",
            inputSource = "voice",
            providerName = "Gemini",
            model = "gemini-3.5-flash-lite",
            visionMode = "AUTO",
            speechEngine = "AUTO"
        )
        store.setRoute(runId, "shortcut_open_app", "target=\"YouTube\"")
        store.addEntry(runId, 1, LogEntryKind.SNAPSHOT, "pkg=com.android.launcher", "labels: YouTube")
        store.addEntry(runId, 1, LogEntryKind.MODEL_RAW, "attempt_1", "Bearer $secretKey")
        store.addEntry(runId, 1, LogEntryKind.PARSED_ACTION, "TypeText", """{"password":"myPassword123"}""")
        store.finishRun(runId, "open_only_done", "Opened YouTube.")

        val reloaded = RunLogStore(
            storageFile = file,
            secretsProvider = { listOf(secretKey) },
            asyncPersist = false
        )
        assertEquals(1, reloaded.runs.value.size)
        val run = reloaded.runs.value.first()
        assertEquals("shortcut_open_app", run.route)
        assertEquals("open_only_done", run.stopReason)
        assertEquals(1, run.stepCount)
        assertFalse(run.transcript.contains(secretKey))

        val exportedJson = reloaded.exportJson()
        assertFalse(exportedJson.contains(secretKey))
        assertFalse(exportedJson.contains("myPassword123"))
        assertTrue(exportedJson.contains("[REDACTED]"))

        val exportedText = reloaded.exportText(runId)
        assertTrue(exportedText.contains("Route: shortcut_open_app"))
        assertTrue(exportedText.contains("Stop Reason: open_only_done"))
        assertFalse(exportedText.contains(secretKey))
    }

    @Test
    fun finishRunIsIdempotentAndCapsOldRunsAndDetails() {
        val file = tempLogFile()
        val store = RunLogStore(
            storageFile = file,
            maxRuns = 3,
            maxEntriesPerRun = 4,
            maxDetailChars = 20,
            asyncPersist = false
        )

        val ids = (1..5).map { i ->
            val id = store.startRun("cmd $i", "text", "Gemini", "m", "AUTO", "AUTO")
            store.addEntry(id, 1, LogEntryKind.INFO, "s$i", "x".repeat(50))
            store.finishRun(id, "user_stop")
            store.finishRun(id, "cancelled") // must not overwrite first stop reason
            id
        }

        assertEquals(3, store.runs.value.size)
        assertEquals("cmd 5", store.runs.value.first().transcript)
        assertEquals("user_stop", store.runs.value.first().stopReason)
        assertTrue(store.runs.value.first().entries.first().detail.endsWith("...[truncated]"))

        store.deleteRun(ids.last())
        assertEquals(2, store.runs.value.size)

        store.clearAll()
        assertEquals(0, store.runs.value.size)
    }
}
