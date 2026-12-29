package com.midive.agent.data

import com.midive.agent.agent.PrematureDoneDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class TaskStoreAndPrematureDoneTest {

    private fun tempTaskFile(): File {
        val dir = Files.createTempDirectory("midive_task_test").toFile()
        dir.deleteOnExit()
        return File(dir, "active_task.json")
    }

    @Test
    fun persistsTaskAndMarksActiveAsPausedAfterRestart() {
        val file = tempTaskFile()
        val store = TaskStore(file)
        val started = store.startTask(
            sessionId = "s1",
            goal = "Open Discord and click my profile picture",
            stepBudget = 20
        )
        store.update {
            it.withStepUpdate(
                newPlan = listOf("Open Discord", "Wait for load", "Tap profile picture"),
                newCurrentIndex = 1,
                completedStep = "Opened Discord",
                fact = "Discord splash appeared",
                pkg = "com.discord",
                stepIndex = 2
            )
        }

        val reloaded = TaskStore(file).activeTask.value
        assertNotNull(reloaded)
        assertEquals(started.id, reloaded!!.id)
        assertEquals(TaskStatus.PAUSED, reloaded.status)
        val block = reloaded.toPromptBlock()
        assertTrue(block.contains("[x] 1. Open Discord"))
        assertTrue(block.contains("[>] 2. Wait for load"))
        assertTrue(block.contains("[ ] 3. Tap profile picture"))
        assertTrue(block.contains("Discord splash appeared"))
        assertTrue(block.contains("STEP BUDGET: 2/20"))

        store.markCompleted(TaskStatus.DONE)
        assertNull(TaskStore(file).activeTask.value)
    }

    @Test
    fun detectsExactDiscordPrematureDoneReply() {
        val task = AgentTask(
            id = "t1",
            sessionId = "s1",
            originalGoal = "Open Discord and click my profile picture",
            planSteps = listOf("Open Discord", "Tap profile picture"),
            currentSubgoalIndex = 0,
            createdAtMs = 0L,
            updatedAtMs = 0L
        )
        val actualBadReply = "I've opened Discord for you. It's currently showing the loading screen. Once it's fully loaded, I'll be able to click your profile picture."
        assertTrue(PrematureDoneDetector.isPremature(actualBadReply, task, nodeCount = 0))
        assertTrue(PrematureDoneDetector.isPremature("All set!", task, nodeCount = 0))
        assertFalse(PrematureDoneDetector.isPremature("Opened your Discord profile.", task, nodeCount = 24))
    }
}
