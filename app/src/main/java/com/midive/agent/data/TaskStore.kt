package com.midive.agent.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

class TaskStore(
    private val storageFile: File
) {
    constructor(context: Context) : this(
        File(context.applicationContext.filesDir, "task_state/active_task.json")
    )

    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _activeTask = MutableStateFlow(loadInitial())
    val activeTask: StateFlow<AgentTask?> = _activeTask.asStateFlow()

    private fun loadInitial(): AgentTask? {
        if (!storageFile.exists()) return null
        return runCatching {
            val loaded = json.decodeFromString<AgentTask>(storageFile.readText(Charsets.UTF_8))
            // After process/service restart, never auto-resume an in-flight task — surface it as PAUSED.
            when (loaded.status) {
                TaskStatus.ACTIVE -> loaded.copy(status = TaskStatus.PAUSED, updatedAtMs = System.currentTimeMillis())
                TaskStatus.PAUSED, TaskStatus.WAITING_USER -> loaded
                else -> null
            }
        }.getOrNull()
    }

    fun startTask(
        sessionId: String,
        goal: String,
        stepBudget: Int
    ): AgentTask {
        val now = System.currentTimeMillis()
        val task = AgentTask(
            id = UUID.randomUUID().toString(),
            sessionId = sessionId,
            originalGoal = goal.trim(),
            stepBudget = stepBudget.coerceIn(10, 60),
            status = TaskStatus.ACTIVE,
            createdAtMs = now,
            updatedAtMs = now
        )
        save(task)
        return task
    }

    fun update(transform: (AgentTask) -> AgentTask): AgentTask? {
        synchronized(lock) {
            val current = _activeTask.value ?: return null
            val next = transform(current).copy(updatedAtMs = System.currentTimeMillis())
            _activeTask.value = next
            writeAtomically(next)
            return next
        }
    }

    fun pause(reasonQuestion: String = ""): AgentTask? {
        return update { t ->
            t.copy(
                status = if (reasonQuestion.isNotBlank()) TaskStatus.WAITING_USER else TaskStatus.PAUSED,
                pendingQuestion = reasonQuestion.ifBlank { t.pendingQuestion }
            )
        }
    }

    fun markCompleted(status: TaskStatus = TaskStatus.DONE) {
        synchronized(lock) {
            val current = _activeTask.value
            if (current != null) {
                val finished = current.copy(status = status, updatedAtMs = System.currentTimeMillis())
                writeAtomically(finished)
            }
            _activeTask.value = null
            if (status == TaskStatus.DONE || status == TaskStatus.CANCELLED || status == TaskStatus.FAILED) {
                runCatching { storageFile.delete() }
            }
        }
    }

    fun dismiss() {
        synchronized(lock) {
            _activeTask.value = null
            runCatching { storageFile.delete() }
        }
    }

    private fun save(task: AgentTask) {
        synchronized(lock) {
            _activeTask.value = task
            writeAtomically(task)
        }
    }

    private fun writeAtomically(task: AgentTask) {
        runCatching {
            storageFile.parentFile?.mkdirs()
            val encoded = json.encodeToString(task)
            val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
            tmp.writeText(encoded, Charsets.UTF_8)
            if (!tmp.renameTo(storageFile)) {
                storageFile.writeText(encoded, Charsets.UTF_8)
                runCatching { tmp.delete() }
            }
        }
    }
}
