package com.midive.agent.agent

import android.content.Context
import com.midive.agent.accessibility.CoordinateMapper
import com.midive.agent.accessibility.MiDiveAccessibilityService
import com.midive.agent.ai.AiAgentClient
import com.midive.agent.data.AgentAction
import com.midive.agent.device.DeviceController
import com.midive.agent.data.AgentStatus
import com.midive.agent.data.AgentTask
import com.midive.agent.data.ConfirmRequest
import com.midive.agent.data.HighlightShape
import com.midive.agent.data.HighlightStyle
import com.midive.agent.data.HistoryStep
import com.midive.agent.data.MessageRole
import com.midive.agent.data.ReplyLanguage
import com.midive.agent.data.ScreenSnapshot
import com.midive.agent.data.SettingsStore
import com.midive.agent.data.TaskStatus
import com.midive.agent.data.TaskStore
import com.midive.agent.data.UtteranceIntent
import com.midive.agent.data.VisionMode
import com.midive.agent.data.VoiceEngine
import com.midive.agent.debug.LogEntryKind
import com.midive.agent.debug.RunLogStore
import com.midive.agent.debug.SecretMasker
import com.midive.agent.voice.BargeInMonitor
import com.midive.agent.voice.VoiceController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.coroutines.resume

class AgentOrchestrator(
    private val settingsStore: SettingsStore,
    private val voiceController: VoiceController,
    private val aiClient: AiAgentClient = AiAgentClient(),
    private val runLogStore: RunLogStore? = null,
    private val taskStore: TaskStore? = null,
    private val appContext: Context? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val bargeInMonitor = BargeInMonitor()
    private var activeJob: Job? = null
    private var activeRunId: String? = null
    private var lastCommandText: String = ""
    private var lastCommandTimeMs: Long = 0L
    private var lastFullReply: String = ""
    private var lastReplyCommand: String = ""
    private var lastReplyCompleted: Boolean = true

    var onContinueListening: (() -> Unit)? = null
    var onVoiceInterrupt: (() -> Unit)? = null
    var hasMicrophoneCheck: () -> Boolean = { false }

    fun prewarm() {
        aiClient.prewarm(settingsStore.settings.value.activeProvider)
    }

    fun resumeActiveTask(inputSource: String = "ui_resume") {
        val task = taskStore?.activeTask?.value ?: return
        if (MiDiveAccessibilityService.instance == null) {
            AgentStateHolder.setError("Turn on Accessibility first so I can resume.")
            return
        }
        val extended = if (task.lastStepIndex >= task.stepBudget) {
            taskStore.update {
                it.copy(
                    stepBudget = (it.stepBudget + AgentTask.BUDGET_INCREMENT).coerceAtMost(60),
                    status = TaskStatus.ACTIVE,
                    pendingQuestion = ""
                )
            } ?: task
        } else {
            taskStore.update {
                it.copy(status = TaskStatus.ACTIVE, pendingQuestion = "")
            } ?: task
        }

        val runId = startRunLog("Resume: ${extended.originalGoal}", inputSource)
        runLogStore?.setRoute(runId, "resume_task", "taskId=${extended.id} fromStep=${extended.lastStepIndex}/${extended.stepBudget}")
        AgentStateHolder.beginRun(extended.originalGoal)
        activeJob = scope.launch {
            runAiLoop(
                command = extended.originalGoal,
                sessionId = extended.sessionId.ifBlank { settingsStore.ensureActiveSession(extended.originalGoal).id },
                runId = runId,
                initialTask = extended,
                startFromStep = extended.lastStepIndex + 1
            )
        }
    }

    fun dismissActiveTask() {
        taskStore?.dismiss()
    }

    fun startCommand(rawCommand: String, inputSource: String = "voice") {
        val command = rawCommand.trim()
        if (command.isEmpty()) return

        val now = System.currentTimeMillis()
        if (command.equals(lastCommandText, ignoreCase = true) && now - lastCommandTimeMs < 550L) {
            return
        }
        lastCommandText = command
        lastCommandTimeMs = now

        // Explicit immediate Stop / Cancel always halts right away.
        if (CommandRouter.isStopCommand(command)) {
            val hadTask = taskStore?.activeTask?.value != null
            stop(reason = "user_stop_command", cancelTask = true)
            val runId = startRunLog(command, inputSource)
            runLogStore?.setRoute(runId, "stop_command", "hadTask=$hadTask")
            val session = settingsStore.ensureActiveSession(command)
            settingsStore.appendMessage(session.id, MessageRole.USER, command)
            val reply = localizedText(command, en = "Stopped.", hi = "रोक दिया।")
            finishWithSummary(session.id, reply, stopReason = "user_stop_command", runId = runId)
            return
        }

        val interruptedReply = if (!lastReplyCompleted && lastFullReply.isNotBlank()) lastFullReply else ""
        val interruptedCommand = lastReplyCommand
        val existingTask = taskStore?.activeTask?.value?.takeIf { it.isResumable }

        // Pause any currently running coroutine WITHOUT deleting an existing resumable task yet.
        val hadActiveRun = activeRunId != null
        stop(reason = "superseded_by_new_command", cancelTask = false)

        val runId = startRunLog(command, inputSource)
        if (hadActiveRun) {
            runLogStore?.addEntry(runId, 0, LogEntryKind.INFO, "Paused previous active run to evaluate utterance")
        }

        // If an ongoing/paused task exists, classify utterance before overwriting or cancelling it!
        if (existingTask != null) {
            handleWithActiveTask(command, existingTask, runId, interruptedReply, interruptedCommand)
            return
        }

        dispatchFreshCommand(command, runId, interruptedReply, interruptedCommand)
    }

    private fun handleWithActiveTask(
        command: String,
        task: AgentTask,
        runId: String?,
        interruptedReply: String,
        interruptedCommand: String
    ) {
        // Fast unambiguous local checks before calling classifier LLM
        if (CommandRouter.isResumeTaskCommand(command) ||
            (task.status == TaskStatus.WAITING_USER && CommandRouter.looksLikeYes(command))
        ) {
            finishRunLog(runId, "forwarded_to_resume", "")
            resumeActiveTask(inputSource = "voice_resume")
            return
        }
        if (task.status == TaskStatus.WAITING_USER && CommandRouter.looksLikeNo(command)) {
            taskStore?.markCompleted(TaskStatus.CANCELLED)
            runLogStore?.setRoute(runId, "cancel_waiting_task", "User declined to continue task")
            val session = settingsStore.ensureActiveSession(command)
            settingsStore.appendMessage(session.id, MessageRole.USER, command)
            val reply = localizedText(command, en = "Okay, cancelled the task.", hi = "ठीक है, टास्क रद्द कर दिया।")
            finishWithSummary(session.id, reply, stopReason = "user_cancelled_task", runId = runId)
            return
        }

        val settings = settingsStore.settings.value
        val provider = settings.activeProvider
        if (provider == null || !provider.hasKey) {
            dispatchFreshCommand(command, runId, interruptedReply, interruptedCommand)
            return
        }

        // Keep task paused safely while classifying.
        taskStore?.pause()

        activeJob = scope.launch {
            val (intent, note) = runCatching {
                aiClient.classifyUtteranceWithActiveTask(
                    provider = provider,
                    taskBlock = task.toPromptBlock(),
                    utterance = command,
                    onRawResponse = { attempt, raw, latencyMs, usedShot ->
                        runLogStore?.addEntry(runId, 0, LogEntryKind.MODEL_RAW, "$attempt (${latencyMs}ms, shot=$usedShot)", raw)
                    }
                )
            }.getOrDefault(UtteranceIntent.NEW_TASK to "")

            runLogStore?.addEntry(runId, 0, LogEntryKind.INFO, "Task utterance intent=${intent.name}", note)

            when (intent) {
                UtteranceIntent.CANCEL -> {
                    taskStore?.markCompleted(TaskStatus.CANCELLED)
                    runLogStore?.setRoute(runId, "task_cancel", "Cancelled task ${task.id}")
                    val session = settingsStore.ensureActiveSession(command)
                    settingsStore.appendMessage(session.id, MessageRole.USER, command)
                    val reply = localizedText(command, en = "Okay, stopped that task.", hi = "ठीक है, वह काम रोक दिया।")
                    finishWithSummary(session.id, reply, stopReason = "user_cancelled_task", runId = runId)
                }

                UtteranceIntent.RESUME_TASK, UtteranceIntent.CONTINUE_BUDGET -> {
                    finishRunLog(runId, "forwarded_to_resume", "")
                    resumeActiveTask(inputSource = "voice_resume")
                }

                UtteranceIntent.ANSWER_TO_QUESTION -> {
                    val updated = taskStore?.update {
                        it.withStepUpdate(fact = "User answered: $command").copy(
                            pendingQuestion = "",
                            status = TaskStatus.ACTIVE
                        )
                    } ?: task
                    runLogStore?.setRoute(runId, "task_answer", "Recorded answer and resuming task")
                    val session = settingsStore.ensureActiveSession(command)
                    settingsStore.appendMessage(session.id, MessageRole.USER, command)
                    AgentStateHolder.beginRun(updated.originalGoal)
                    runAiLoop(updated.originalGoal, updated.sessionId.ifBlank { session.id }, runId, updated, startFromStep = updated.lastStepIndex + 1)
                }

                UtteranceIntent.CORRECTION -> {
                    val updatedGoal = "${task.originalGoal} (Update: $command)"
                    val updated = taskStore?.update {
                        it.withStepUpdate(fact = "Correction: $command").copy(
                            originalGoal = updatedGoal,
                            pendingQuestion = "",
                            status = TaskStatus.ACTIVE
                        )
                    } ?: task.copy(originalGoal = updatedGoal)
                    runLogStore?.setRoute(runId, "task_correction", "Applied correction and resuming task")
                    val session = settingsStore.ensureActiveSession(command)
                    settingsStore.appendMessage(session.id, MessageRole.USER, command)
                    AgentStateHolder.beginRun(updated.originalGoal)
                    runAiLoop(updated.originalGoal, updated.sessionId.ifBlank { session.id }, runId, updated, startFromStep = updated.lastStepIndex + 1)
                }

                UtteranceIntent.SIDE_QUESTION -> {
                    runLogStore?.setRoute(runId, "side_question_task_paused", "Preserved task: ${task.originalGoal}")
                    val session = settingsStore.ensureActiveSession(command)
                    settingsStore.appendMessage(session.id, MessageRole.USER, command)
                    AgentStateHolder.beginRun(command)
                    AgentStateHolder.setThinking(1)
                    runConversationalQa(
                        command = command,
                        sessionId = session.id,
                        runId = runId,
                        wantsScreen = CommandRouter.isVisualScreenQuestion(command),
                        interruptedReply = "",
                        interruptedCommand = "",
                        pausedTaskHint = task.originalGoal
                    )
                }

                UtteranceIntent.NEW_TASK -> {
                    taskStore?.markCompleted(TaskStatus.CANCELLED)
                    dispatchFreshCommand(command, runId, interruptedReply, interruptedCommand)
                }
            }
        }
    }

    private fun dispatchFreshCommand(
        command: String,
        runId: String?,
        interruptedReply: String,
        interruptedCommand: String
    ) {
        // 0A. Persistent memory & reply language shortcuts (0 tokens)
        val memoryHandled = tryHandleMemoryCommand(command)
        if (memoryHandled != null) {
            runLogStore?.setRoute(runId, "shortcut_memory", "Handled locally (0 tokens)")
            val session = settingsStore.ensureActiveSession(command)
            settingsStore.appendMessage(session.id, MessageRole.USER, command)
            AgentStateHolder.beginRun(command)
            activeJob = scope.launch {
                AgentStateHolder.setHeard("\"$command\"")
                delay(140L)
                runLogStore?.addEntry(runId, 1, LogEntryKind.EXECUTION, "memory update ok", memoryHandled)
                finishWithSummary(session.id, memoryHandled, stopReason = "shortcut_done", runId = runId)
            }
            return
        }

        // 0B. Unambiguous local shortcuts (English + Hindi)
        val shortcut = CommandRouter.matchUnambiguousShortcut(command)
        when (shortcut) {
            LocalRouteMatch.ClearHighlight -> {
                runLogStore?.setRoute(runId, "shortcut_clear_highlight", "Matched clear-highlight phrase")
                AgentStateHolder.clearHighlight()
                val session = settingsStore.ensureActiveSession(command)
                settingsStore.appendMessage(session.id, MessageRole.USER, command)
                AgentStateHolder.beginRun(command)
                activeJob = scope.launch {
                    val reply = localizedText(command, en = "Cleared.", hi = "हटा दिया।")
                    runLogStore?.addEntry(runId, 1, LogEntryKind.EXECUTION, "clearHighlight ok")
                    finishWithSummary(session.id, reply, stopReason = "shortcut_done", runId = runId)
                }
                return
            }

            LocalRouteMatch.ResumeReply -> {
                if (lastFullReply.isNotBlank()) {
                    runLogStore?.setRoute(runId, "shortcut_resume_reply", "Repeated last reply")
                    val session = settingsStore.ensureActiveSession(command)
                    settingsStore.appendMessage(session.id, MessageRole.USER, command)
                    AgentStateHolder.beginRun(command)
                    activeJob = scope.launch {
                        AgentStateHolder.setHeard("\"$command\"")
                        finishWithSummary(session.id, lastFullReply, alreadyAppended = true, stopReason = "shortcut_done", runId = runId)
                    }
                    return
                }
            }

            LocalRouteMatch.Screenshot -> {
                if (MiDiveAccessibilityService.instance == null) {
                    runLogStore?.setRoute(runId, "blocked_no_accessibility", "Screenshot requires Accessibility")
                    finishRunLog(runId, "blocked_no_accessibility", "Turn on Accessibility first so I can take a screenshot.")
                    AgentStateHolder.setError("Turn on Accessibility first so I can take a screenshot.")
                    return
                }
                runLogStore?.setRoute(runId, "shortcut_screenshot", "Matched screenshot phrase")
                val session = settingsStore.ensureActiveSession(command)
                settingsStore.appendMessage(session.id, MessageRole.USER, command)
                AgentStateHolder.beginRun(command)
                activeJob = scope.launch {
                    AgentStateHolder.setHeard("\"$command\"")
                    AgentStateHolder.setActing(1, "Taking screenshot")
                    val service = MiDiveAccessibilityService.instance ?: run {
                        finishRunLog(runId, "accessibility_disconnected", "")
                        return@launch
                    }
                    val startMs = System.currentTimeMillis()
                    val res = service.performAction(AgentAction.TakeScreenshot(), null)
                    runLogStore?.addEntry(
                        runId,
                        1,
                        LogEntryKind.EXECUTION,
                        "TakeScreenshot success=${res.success} (${System.currentTimeMillis() - startMs}ms)",
                        res.detail
                    )
                    val reply = if (res.success) {
                        localizedText(command, en = "Done, took a screenshot.", hi = "हो गया, स्क्रीनशॉट ले लिया।")
                    } else {
                        res.detail.ifBlank { "Could not take a screenshot." }
                    }
                    finishWithSummary(session.id, reply, stopReason = if (res.success) "screenshot_done" else "execution_failed", runId = runId)
                }
                return
            }

            is LocalRouteMatch.Flashlight -> {
                val ctx = appContext ?: MiDiveAccessibilityService.instance ?: return
                runLogStore?.setRoute(runId, "shortcut_flashlight", "enabled=${shortcut.enabled}")
                val session = settingsStore.ensureActiveSession(command)
                settingsStore.appendMessage(session.id, MessageRole.USER, command)
                AgentStateHolder.beginRun(command)
                activeJob = scope.launch {
                    val res = DeviceController.setFlashlight(ctx, shortcut.enabled)
                    runLogStore?.addEntry(runId, 1, LogEntryKind.EXECUTION, "Flashlight success=${res.success}", res.detail)
                    val reply = if (res.success) {
                        if (shortcut.enabled) localizedText(command, en = "Flashlight is on.", hi = "टॉर्च चालू कर दी।")
                        else localizedText(command, en = "Flashlight is off.", hi = "टॉर्च बंद कर दी।")
                    } else res.detail
                    finishWithSummary(session.id, reply, stopReason = if (res.success) "shortcut_done" else "execution_failed", runId = runId)
                }
                return
            }

            is LocalRouteMatch.Volume -> {
                val ctx = appContext ?: MiDiveAccessibilityService.instance ?: return
                runLogStore?.setRoute(runId, "shortcut_volume", "${shortcut.stream} ${shortcut.operation} ${shortcut.percent ?: ""}")
                val session = settingsStore.ensureActiveSession(command)
                settingsStore.appendMessage(session.id, MessageRole.USER, command)
                AgentStateHolder.beginRun(command)
                activeJob = scope.launch {
                    val res = DeviceController.controlVolume(ctx, shortcut.stream, shortcut.operation, shortcut.percent)
                    runLogStore?.addEntry(runId, 1, LogEntryKind.EXECUTION, "Volume success=${res.success}", res.detail)
                    finishWithSummary(session.id, res.detail, stopReason = if (res.success) "shortcut_done" else "execution_failed", runId = runId)
                }
                return
            }

            is LocalRouteMatch.MediaControl -> {
                val ctx = appContext ?: MiDiveAccessibilityService.instance ?: return
                runLogStore?.setRoute(runId, "shortcut_media", shortcut.command)
                val session = settingsStore.ensureActiveSession(command)
                settingsStore.appendMessage(session.id, MessageRole.USER, command)
                AgentStateHolder.beginRun(command)
                activeJob = scope.launch {
                    val res = DeviceController.mediaControl(ctx, shortcut.command)
                    runLogStore?.addEntry(runId, 1, LogEntryKind.EXECUTION, "Media success=${res.success}", res.detail)
                    finishWithSummary(session.id, res.detail, stopReason = if (res.success) "shortcut_done" else "execution_failed", runId = runId)
                }
                return
            }

            is LocalRouteMatch.Brightness -> {
                val ctx = appContext ?: MiDiveAccessibilityService.instance ?: return
                runLogStore?.setRoute(runId, "shortcut_brightness", "${shortcut.mode} ${shortcut.percent ?: ""}")
                val session = settingsStore.ensureActiveSession(command)
                settingsStore.appendMessage(session.id, MessageRole.USER, command)
                AgentStateHolder.beginRun(command)
                activeJob = scope.launch {
                    val res = DeviceController.setBrightness(ctx, shortcut.mode, shortcut.percent)
                    runLogStore?.addEntry(runId, 1, LogEntryKind.EXECUTION, "Brightness success=${res.success}", res.detail)
                    finishWithSummary(session.id, res.detail, stopReason = if (res.success) "shortcut_done" else "execution_failed", runId = runId)
                }
                return
            }

            is LocalRouteMatch.DeviceStatus -> {
                val ctx = appContext ?: MiDiveAccessibilityService.instance ?: return
                runLogStore?.setRoute(runId, "shortcut_device_status", shortcut.topic)
                val session = settingsStore.ensureActiveSession(command)
                settingsStore.appendMessage(session.id, MessageRole.USER, command)
                AgentStateHolder.beginRun(command)
                activeJob = scope.launch {
                    val res = DeviceController.getDeviceStatus(ctx, shortcut.topic)
                    runLogStore?.addEntry(runId, 1, LogEntryKind.EXECUTION, "DeviceStatus ok", res.detail)
                    finishWithSummary(session.id, res.detail, stopReason = "shortcut_done", runId = runId)
                }
                return
            }

            is LocalRouteMatch.SetAlarm -> {
                val ctx = appContext ?: MiDiveAccessibilityService.instance ?: return
                runLogStore?.setRoute(runId, "shortcut_alarm", "${shortcut.hour}:${shortcut.minute}")
                val session = settingsStore.ensureActiveSession(command)
                settingsStore.appendMessage(session.id, MessageRole.USER, command)
                AgentStateHolder.beginRun(command)
                activeJob = scope.launch {
                    val res = DeviceController.setAlarm(ctx, shortcut.hour, shortcut.minute, shortcut.message)
                    runLogStore?.addEntry(runId, 1, LogEntryKind.EXECUTION, "SetAlarm success=${res.success}", res.detail)
                    finishWithSummary(session.id, res.detail, stopReason = if (res.success) "shortcut_done" else "execution_failed", runId = runId)
                }
                return
            }

            is LocalRouteMatch.SetTimer -> {
                val ctx = appContext ?: MiDiveAccessibilityService.instance ?: return
                runLogStore?.setRoute(runId, "shortcut_timer", "${shortcut.seconds}s")
                val session = settingsStore.ensureActiveSession(command)
                settingsStore.appendMessage(session.id, MessageRole.USER, command)
                AgentStateHolder.beginRun(command)
                activeJob = scope.launch {
                    val res = DeviceController.setTimer(ctx, shortcut.seconds, shortcut.message)
                    runLogStore?.addEntry(runId, 1, LogEntryKind.EXECUTION, "SetTimer success=${res.success}", res.detail)
                    finishWithSummary(session.id, res.detail, stopReason = if (res.success) "shortcut_done" else "execution_failed", runId = runId)
                }
                return
            }

            LocalRouteMatch.NotificationsPanel,
            LocalRouteMatch.QuickSettings,
            LocalRouteMatch.Recents,
            LocalRouteMatch.LockScreen -> {
                val svc = MiDiveAccessibilityService.instance ?: run {
                    runLogStore?.setRoute(runId, "blocked_no_accessibility", "System panel requires Accessibility")
                    finishRunLog(runId, "blocked_no_accessibility", "Turn on Accessibility first.")
                    AgentStateHolder.setError("Turn on Accessibility first.")
                    return
                }
                val act = when (shortcut) {
                    LocalRouteMatch.NotificationsPanel -> AgentAction.NotificationsPanel()
                    LocalRouteMatch.QuickSettings -> AgentAction.QuickSettings()
                    LocalRouteMatch.Recents -> AgentAction.Recents()
                    else -> AgentAction.LockScreen()
                }
                runLogStore?.setRoute(runId, "shortcut_system_action", act.javaClass.simpleName)
                val session = settingsStore.ensureActiveSession(command)
                settingsStore.appendMessage(session.id, MessageRole.USER, command)
                AgentStateHolder.beginRun(command)
                activeJob = scope.launch {
                    val res = svc.performAction(act, null)
                    runLogStore?.addEntry(runId, 1, LogEntryKind.EXECUTION, "${act.javaClass.simpleName} success=${res.success}", res.detail)
                    finishWithSummary(session.id, res.detail, stopReason = if (res.success) "shortcut_done" else "execution_failed", runId = runId)
                }
                return
            }

            is LocalRouteMatch.CloseApp -> {
                if (MiDiveAccessibilityService.instance == null) {
                    runLogStore?.setRoute(runId, "blocked_no_accessibility", "Close app requires Accessibility")
                    finishRunLog(runId, "blocked_no_accessibility", "Turn on Accessibility first so I can close apps.")
                    AgentStateHolder.setError("Turn on Accessibility first so I can close apps.")
                    return
                }
                runLogStore?.setRoute(runId, "shortcut_close_app", "target=\"${shortcut.target}\"")
                val session = settingsStore.ensureActiveSession(command)
                settingsStore.appendMessage(session.id, MessageRole.USER, command)
                AgentStateHolder.beginRun(command)
                activeJob = scope.launch {
                    AgentStateHolder.setHeard("\"$command\"")
                    val label = shortcut.target.ifBlank { "app" }.replaceFirstChar { it.titlecase() }
                    AgentStateHolder.setActing(1, "Closing $label")
                    val service = MiDiveAccessibilityService.instance ?: run {
                        finishRunLog(runId, "accessibility_disconnected", "")
                        return@launch
                    }
                    val snap = withContext(Dispatchers.Default) { service.captureSnapshot() }
                    if (snap != null) {
                        runLogStore?.addEntry(runId, 1, LogEntryKind.SNAPSHOT, "Pre-close snapshot", snap.debugSummary())
                    }
                    val execStartMs = System.currentTimeMillis()
                    val res = try {
                        service.performAction(AgentAction.CloseApp(shortcut.target), snap)
                    } finally {
                        snap?.release()
                    }
                    runLogStore?.addEntry(
                        runId,
                        1,
                        LogEntryKind.EXECUTION,
                        "CloseApp(${shortcut.target}) success=${res.success} (${System.currentTimeMillis() - execStartMs}ms)",
                        res.detail
                    )
                    val reply = when {
                        res.success && res.detail.startsWith("Closed", ignoreCase = true) -> {
                            val closedName = res.detail.removePrefix("Closed").trim().ifBlank { label }
                            localizedText(command, en = "Done, closed $closedName.", hi = "हो गया, $closedName बंद कर दिया।")
                        }
                        res.success && res.detail.contains("not open", ignoreCase = true) -> {
                            localizedText(command, en = "$label doesn't seem to be open right now.", hi = "$label अभी खुला नहीं है।")
                        }
                        res.success && res.detail.contains("home", ignoreCase = true) -> {
                            localizedText(command, en = "You're already on the home screen.", hi = "आप पहले से होम स्क्रीन पर हैं।")
                        }
                        res.success -> res.detail
                        else -> res.detail.ifBlank { "Could not close $label." }
                    }
                    finishWithSummary(session.id, reply, stopReason = if (res.success) "close_only_done" else "execution_failed", runId = runId)
                }
                return
            }

            is LocalRouteMatch.VisualScreenQuestion -> {
                val settings = settingsStore.settings.value
                val provider = settings.activeProvider
                if (provider == null || !provider.hasKey) {
                    runLogStore?.setRoute(runId, "blocked_no_key", "Active provider missing API key")
                    finishRunLog(runId, "blocked_no_key", "Please add an API key in Settings.")
                    AgentStateHolder.setError("Please add an API key in Settings.")
                    return
                }
                runLogStore?.setRoute(runId, "visual_screen_qa", "visionMode=${settings.visionMode}")
                val session = settingsStore.ensureActiveSession(command)
                settingsStore.appendMessage(session.id, MessageRole.USER, command)
                AgentStateHolder.beginRun(command)
                activeJob = scope.launch {
                    AgentStateHolder.setHeard("\"$command\"")
                    delay(100L)
                    AgentStateHolder.setThinking(1)
                    runConversationalQa(
                        command = command,
                        sessionId = session.id,
                        runId = runId,
                        wantsScreen = true,
                        interruptedReply = interruptedReply,
                        interruptedCommand = interruptedCommand,
                        pausedTaskHint = ""
                    )
                }
                return
            }

            is LocalRouteMatch.OpenSetting -> {
                if (MiDiveAccessibilityService.instance == null) {
                    runLogStore?.setRoute(runId, "blocked_no_accessibility", "Open setting requires Accessibility")
                    finishRunLog(runId, "blocked_no_accessibility", "Turn on Accessibility first so I can help.")
                    AgentStateHolder.setError("Turn on Accessibility first so I can help.")
                    return
                }
                runLogStore?.setRoute(runId, "shortcut_open_setting", "target=\"${shortcut.settingKey}\"")
                val session = settingsStore.ensureActiveSession(command)
                settingsStore.appendMessage(session.id, MessageRole.USER, command)
                AgentStateHolder.beginRun(command)
                activeJob = scope.launch {
                    AgentStateHolder.setHeard("\"$command\"")
                    val service = MiDiveAccessibilityService.instance ?: run {
                        finishRunLog(runId, "accessibility_disconnected", "")
                        return@launch
                    }
                    val preSnap = withContext(Dispatchers.Default) { service.captureSnapshot() }
                    val prePkg = preSnap?.packageName.orEmpty()
                    if (preSnap != null) {
                        runLogStore?.addEntry(runId, 1, LogEntryKind.SNAPSHOT, "Pre-setting snapshot", preSnap.debugSummary())
                    }
                    val alreadyHere = preSnap != null &&
                        shortcut.settingKey != "settings" &&
                        preSnap.packageName.contains("settings", ignoreCase = true) &&
                        preSnap.nodes.any { node ->
                            node.bounds.top < preSnap.screenHeight * 0.22 &&
                                "${node.text} ${node.description}".contains(shortcut.settingKey, ignoreCase = true)
                        }
                    preSnap?.release()

                    if (alreadyHere) {
                        val label = shortcut.settingKey.replaceFirstChar { it.titlecase() }
                        val reply = localizedText(command, en = "Looks like $label is already open.", hi = "अरे, $label पहले से खुला हुआ है।")
                        finishWithSummary(session.id, reply, stopReason = "shortcut_done", runId = runId)
                        return@launch
                    }

                    AgentStateHolder.setActing(1, "Opening ${shortcut.settingKey}")
                    val res = service.performAction(AgentAction.OpenSetting(shortcut.settingKey), null)
                    val settledMs = if (res.success) {
                        service.awaitUiSettle(minWaitMs = 400L, quietMs = 260L, maxWaitMs = 3_000L, waitToLeavePackage = prePkg.ifBlank { null }, minNodesWhenLeaving = 2)
                    } else 0L
                    val postPkg = withContext(Dispatchers.Default) { service.rootInActiveWindow?.packageName?.toString().orEmpty() }
                    runLogStore?.addEntry(
                        runId,
                        1,
                        LogEntryKind.EXECUTION,
                        "OpenSetting(${shortcut.settingKey}) success=${res.success} settled=${settledMs}ms postPkg=$postPkg",
                        res.detail
                    )
                    if (res.success && postPkg.contains("settings", ignoreCase = true)) {
                        val label = shortcut.settingKey.replaceFirstChar { it.titlecase() }
                        val reply = localizedText(command, en = "Done, opened $label.", hi = "हो गया, $label खोल दिया।")
                        finishWithSummary(session.id, reply, stopReason = "open_only_done", runId = runId)
                        return@launch
                    }
                    startNewTaskLoop(command, session.id, runId)
                }
                return
            }

            is LocalRouteMatch.OpenApp -> {
                if (MiDiveAccessibilityService.instance == null) {
                    runLogStore?.setRoute(runId, "blocked_no_accessibility", "Open app requires Accessibility")
                    finishRunLog(runId, "blocked_no_accessibility", "Turn on Accessibility first so I can help.")
                    AgentStateHolder.setError("Turn on Accessibility first so I can help.")
                    return
                }
                runLogStore?.setRoute(runId, "shortcut_open_app", "target=\"${shortcut.target}\"")
                val session = settingsStore.ensureActiveSession(command)
                settingsStore.appendMessage(session.id, MessageRole.USER, command)
                AgentStateHolder.beginRun(command)
                activeJob = scope.launch {
                    AgentStateHolder.setHeard("\"$command\"")
                    val service = MiDiveAccessibilityService.instance ?: run {
                        finishRunLog(runId, "accessibility_disconnected", "")
                        return@launch
                    }
                    val preSnap = withContext(Dispatchers.Default) { service.captureSnapshot() }
                    val prePkg = preSnap?.packageName.orEmpty()
                    if (preSnap != null) {
                        runLogStore?.addEntry(runId, 1, LogEntryKind.SNAPSHOT, "Pre-open snapshot", preSnap.debugSummary())
                    }
                    val isLauncher = preSnap != null && isLauncherPackage(preSnap.packageName)
                    val alreadyOpen = preSnap != null && !isLauncher && (
                        preSnap.appLabel.equals(shortcut.target, ignoreCase = true) ||
                            preSnap.packageName.substringAfterLast('.').equals(shortcut.target.replace(" ", ""), ignoreCase = true)
                        )
                    preSnap?.release()

                    if (alreadyOpen) {
                        val label = shortcut.target.replaceFirstChar { it.titlecase() }
                        val reply = localizedText(command, en = "Looks like $label is already open.", hi = "अरे, $label पहले से खुला हुआ है।")
                        finishWithSummary(session.id, reply, stopReason = "shortcut_done", runId = runId)
                        return@launch
                    }

                    AgentStateHolder.setActing(1, "Opening ${shortcut.target}")
                    val res = service.performAction(AgentAction.OpenApp(shortcut.target), null)
                    val settledMs = if (res.success) {
                        service.awaitUiSettle(
                            minWaitMs = 500L,
                            quietMs = 280L,
                            maxWaitMs = 4_000L,
                            waitToLeavePackage = prePkg.ifBlank { null },
                            minNodesWhenLeaving = 3
                        )
                    } else 0L
                    val postPkg = withContext(Dispatchers.Default) { service.rootInActiveWindow?.packageName?.toString().orEmpty() }
                    runLogStore?.addEntry(
                        runId,
                        1,
                        LogEntryKind.EXECUTION,
                        "OpenApp(${shortcut.target}) success=${res.success} settled=${settledMs}ms postPkg=$postPkg",
                        res.detail
                    )
                    if (res.success && postPkg.isNotBlank() && !isLauncherPackage(postPkg)) {
                        val label = shortcut.target.replaceFirstChar { it.titlecase() }
                        val reply = localizedText(command, en = "Done, opened $label.", hi = "हो गया, $label खोल दिया।")
                        finishWithSummary(session.id, reply, stopReason = "open_only_done", runId = runId)
                        return@launch
                    }
                    startNewTaskLoop(command, session.id, runId)
                }
                return
            }

            null -> Unit
        }

        // Everything not matching an unambiguous shortcut goes through the structured model router!
        val settings = settingsStore.settings.value
        val provider = settings.activeProvider
        if (provider == null || !provider.hasKey) {
            runLogStore?.setRoute(runId, "blocked_no_key", "Active provider missing API key")
            finishRunLog(runId, "blocked_no_key", "Please add an API key in Settings.")
            AgentStateHolder.setError("Please add an API key in Settings.")
            return
        }

        val session = settingsStore.ensureActiveSession(command)
        settingsStore.appendMessage(session.id, MessageRole.USER, command)
        AgentStateHolder.beginRun(command)

        // Multi-step phone requests jump straight into the agent loop without wasting a router round-trip.
        if (CommandRouter.hasMultiStepIntent(command) && MiDiveAccessibilityService.instance != null) {
            runLogStore?.setRoute(runId, "agent_loop", "Direct multi-step action intent detected")
            activeJob = scope.launch {
                AgentStateHolder.setHeard("\"$command\"")
                startNewTaskLoop(command, session.id, runId)
            }
            return
        }

        activeJob = scope.launch {
            AgentStateHolder.setHeard("\"$command\"")
            AgentStateHolder.setThinking(0)
            try {
                val recentHistory = settingsStore.recentConversationTurns(session.id, limit = 6)
                val decision = aiClient.routeUtterance(
                    provider = provider,
                    assistantName = settings.displayAssistantName,
                    utterance = command,
                    memoryContext = settingsStore.memoryContextBlock(),
                    recentConversation = recentHistory,
                    onRawResponse = { attempt, raw, latencyMs, usedShot ->
                        runLogStore?.addEntry(runId, 0, LogEntryKind.MODEL_RAW, "$attempt (${latencyMs}ms, shot=$usedShot)", raw)
                    }
                )
                runLogStore?.setRoute(runId, "model_route:${decision.route.name.lowercase()}", decision.reason)

                when (decision.route) {
                    ModelRouteKind.ACT -> {
                        if (MiDiveAccessibilityService.instance == null) {
                            finishWithSummary(
                                session.id,
                                localizedText(
                                    command,
                                    en = "Turn on Accessibility in Permissions first so I can control your phone.",
                                    hi = "फ़ोन कंट्रोल करने के लिए पहले Permissions में Accessibility चालू करें।"
                                ),
                                stopReason = "blocked_no_accessibility",
                                runId = runId
                            )
                        } else {
                            startNewTaskLoop(command, session.id, runId)
                        }
                    }

                    ModelRouteKind.ASK_USER -> {
                        val prompt = decision.reply.ifBlank {
                            localizedText(command, en = "Could you tell me a bit more about what you want?", hi = "थोड़ा और बताइए, क्या करना है?")
                        }
                        finishWithSummary(session.id, prompt, stopReason = "needs_user_input", runId = runId)
                    }

                    ModelRouteKind.ANSWER -> {
                        if (decision.reply.isNotBlank()) {
                            finishWithSummary(session.id, decision.reply, stopReason = "done", runId = runId)
                        } else {
                            runConversationalQa(
                                command = command,
                                sessionId = session.id,
                                runId = runId,
                                wantsScreen = settings.visionMode == VisionMode.ALWAYS && !AgentStateHolder.state.value.isAppInForeground,
                                interruptedReply = interruptedReply,
                                interruptedCommand = interruptedCommand,
                                pausedTaskHint = ""
                            )
                        }
                    }
                }
            } catch (_: CancellationException) {
                finishRunLog(runId, "cancelled", "")
                AgentStateHolder.setIdle()
            } catch (e: Exception) {
                val msg = e.message?.take(80).orEmpty().ifEmpty { "Couldn't process that right now." }
                runLogStore?.addEntry(runId, 0, LogEntryKind.ERROR, msg, e.stackTraceToString().take(800))
                finishRunLog(runId, "api_error", msg)
                settingsStore.appendMessage(session.id, MessageRole.ERROR, msg)
                AgentStateHolder.setError(msg)
            }
        }
    }

    private suspend fun startNewTaskLoop(command: String, sessionId: String, runId: String?) {
        val budget = settingsStore.settings.value.maxStepBudget.coerceIn(10, 60)
        val task = taskStore?.startTask(sessionId, command, budget)
        runAiLoop(command, sessionId, runId, task, startFromStep = 1)
    }

    private suspend fun runConversationalQa(
        command: String,
        sessionId: String,
        runId: String?,
        wantsScreen: Boolean,
        interruptedReply: String,
        interruptedCommand: String,
        pausedTaskHint: String
    ) {
        val settings = settingsStore.settings.value
        val provider = settings.activeProvider ?: run {
            finishRunLog(runId, "blocked_no_key", "Please add an API key in Settings.")
            AgentStateHolder.setError("Please add an API key in Settings.")
            return
        }
        val recentHistory = settingsStore.recentConversationTurns(sessionId, limit = 6)
        val memoryContext = settingsStore.memoryContextBlock()
        try {
            val svc = MiDiveAccessibilityService.instance
            val checkScreen = wantsScreen ||
                (settings.visionMode == VisionMode.ALWAYS && !AgentStateHolder.state.value.isAppInForeground)

            if (wantsScreen && svc == null) {
                val errReply = localizedText(
                    command,
                    en = "Turn on Accessibility in Permissions so I can see your screen.",
                    hi = "आपकी स्क्रीन देखने के लिए कृपया Permissions में Accessibility चालू करें।"
                )
                finishWithSummary(sessionId, errReply, stopReason = "blocked_no_accessibility", runId = runId)
                return
            }

            var screenTextSummary = ""
            val shotData = if (checkScreen && svc != null) {
                val snap = withContext(Dispatchers.Default) { svc.captureSnapshot() }
                val safe = snap == null || isSafeForScreenshot(snap)
                if (snap != null) {
                    runLogStore?.addEntry(runId, 1, LogEntryKind.SNAPSHOT, "QA screen snapshot (safeForShot=$safe)", snap.debugSummary())
                    val appName = snap.appLabel.ifBlank { snap.packageName }
                    val visibleItems = snap.nodes.asSequence()
                        .mapNotNull { n -> (n.text.ifBlank { n.description.ifBlank { n.hintText } }).trim().takeIf { it.isNotEmpty() } }
                        .distinct()
                        .take(40)
                        .joinToString(" | ")
                    screenTextSummary = "Current app: $appName. Visible text on screen: $visibleItems"
                }
                snap?.release()
                if (safe && settings.visionMode != VisionMode.OFF) {
                    captureCleanScreenshotData(svc).also { shot ->
                        if (shot != null) {
                            runLogStore?.addEntry(runId, 1, LogEntryKind.INFO, "Screenshot ${shot.originalWidth}x${shot.originalHeight} -> ${shot.scaledWidth}x${shot.scaledHeight} (${shot.byteCount}B)")
                        }
                    }
                } else null
            } else null

            val basePrompt = when {
                checkScreen && shotData != null && screenTextSummary.isNotBlank() ->
                    "A live screenshot of the user's Android screen is attached. ($screenTextSummary). Answer directly using the screenshot: $command"
                checkScreen && shotData != null ->
                    "A live screenshot of the user's Android screen is attached. Answer directly using the screenshot: $command"
                checkScreen && screenTextSummary.isNotBlank() ->
                    "The user's current Android screen content is: $screenTextSummary. Answer directly based on this screen: $command"
                else -> command
            }
            val promptText = if (interruptedReply.isNotBlank()) {
                "NOTE: Previous response to \"$interruptedCommand\" was interrupted: \"$interruptedReply\". Now user says: \"$basePrompt\"."
            } else basePrompt

            val useSingleTtsCall = settings.ttsEnabled && settings.voiceEngine == VoiceEngine.GEMINI_TTS
            val displayAcc = StringBuilder()
            val speakBuf = StringBuilder()
            val revealedAcc = StringBuilder()
            var firstChunkEnqueued = false
            var savedFinal = false

            val enqueueWithSync: (String) -> Unit = { chunk ->
                firstChunkEnqueued = true
                voiceController.enqueueSpeechChunk(chunk) {
                    if (revealedAcc.isNotEmpty()) revealedAcc.append(' ')
                    revealedAcc.append(chunk)
                    AgentStateHolder.updateLiveReply(revealedAcc.toString())
                }
            }

            val rawFinalAnswer = aiClient.answerQuestionStreaming(
                provider = provider,
                assistantName = settings.displayAssistantName,
                question = promptText,
                screenshotBase64 = shotData?.base64,
                memoryContext = memoryContext,
                recentConversation = recentHistory,
                onRawResponse = { attempt, raw, latencyMs, usedShot ->
                    runLogStore?.addEntry(runId, 1, LogEntryKind.MODEL_RAW, "$attempt (${latencyMs}ms, shot=$usedShot)", raw)
                },
                onDelta = { delta ->
                    displayAcc.append(delta)
                    speakBuf.append(delta)
                    val visible = displayAcc.toString()
                        .replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
                        .replace(Regex("[*_#`]"), "")
                        .trimStart()
                    if (settings.ttsEnabled && !useSingleTtsCall) {
                        val flushChunk = extractSpeakableChunk(speakBuf, isFirstChunk = !firstChunkEnqueued)
                        if (flushChunk != null) {
                            val cleanChunk = flushChunk
                                .replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
                                .replace(Regex("[*_#`]"), "")
                                .trim()
                            if (cleanChunk.isNotEmpty()) {
                                enqueueWithSync(cleanChunk)
                            }
                        }
                    } else if (!settings.ttsEnabled && visible.isNotBlank()) {
                        AgentStateHolder.updateLiveReply(visible)
                    }
                }
            )

            val taskSuffix = if (pausedTaskHint.isNotBlank()) {
                localizedText(
                    command,
                    en = " Your task is paused — say continue whenever you want to resume.",
                    hi = " आपका काम अभी रुका हुआ है — जारी रखने के लिए आगे बढ़ो बोलें।"
                )
            } else ""
            val finalAnswer = (rawFinalAnswer + taskSuffix).trim()

            if (useSingleTtsCall) {
                if (finalAnswer.isNotBlank()) {
                    savedFinal = true
                    settingsStore.appendMessage(sessionId, MessageRole.AGENT, finalAnswer)
                    finishWithSummary(sessionId, finalAnswer, alreadyAppended = true, stopReason = "done", runId = runId)
                } else {
                    finishRunLog(runId, "empty_reply", "")
                    AgentStateHolder.setIdle()
                }
                return
            }

            val remaining = (speakBuf.toString()
                .replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
                .replace(Regex("[*_#`]"), "")
                .trim() + if (taskSuffix.isNotBlank()) taskSuffix else "").trim()
            if (settings.ttsEnabled && remaining.isNotEmpty()) {
                enqueueWithSync(remaining)
            }

            if (finalAnswer.isNotBlank()) {
                lastFullReply = finalAnswer
                lastReplyCommand = command
                lastReplyCompleted = false
            }

            val afterAll: () -> Unit = {
                bargeInMonitor.stop()
                lastReplyCompleted = true
                finishRunLog(runId, if (pausedTaskHint.isNotBlank()) "side_question_done" else "done", finalAnswer)
                if (finalAnswer.isNotBlank()) {
                    AgentStateHolder.updateLiveReply(finalAnswer)
                    if (!savedFinal) {
                        savedFinal = true
                        settingsStore.appendMessage(sessionId, MessageRole.AGENT, finalAnswer)
                    }
                }
                if (settingsStore.settings.value.keepListening) {
                    onContinueListening?.invoke()
                } else if (AgentStateHolder.state.value.status == AgentStatus.DONE ||
                    AgentStateHolder.state.value.status == AgentStatus.SPEAKING
                ) {
                    AgentStateHolder.setIdle()
                }
            }

            if (settings.ttsEnabled) {
                voiceController.finishSpeechQueue(afterAll)
            } else {
                if (finalAnswer.isNotBlank()) {
                    AgentStateHolder.updateLiveReply(finalAnswer)
                    savedFinal = true
                    settingsStore.appendMessage(sessionId, MessageRole.AGENT, finalAnswer)
                }
                delay(550L)
                afterAll()
            }
        } catch (_: CancellationException) {
            bargeInMonitor.stop()
            finishRunLog(runId, "cancelled", "")
            AgentStateHolder.setIdle()
        } catch (e: Exception) {
            bargeInMonitor.stop()
            val msg = e.message?.take(80).orEmpty().ifEmpty { "Couldn't answer that right now." }
            runLogStore?.addEntry(runId, 1, LogEntryKind.ERROR, msg, e.stackTraceToString().take(800))
            finishRunLog(runId, "api_error", msg)
            settingsStore.appendMessage(sessionId, MessageRole.ERROR, msg)
            AgentStateHolder.setError(msg)
        }
    }

    private suspend fun runAiLoop(
        command: String,
        sessionId: String,
        runId: String?,
        initialTask: AgentTask?,
        startFromStep: Int = 1
    ) {
        val history = mutableListOf<HistoryStep>()
        val bannedTargets = LinkedHashSet<String>()
        val attemptCounts = HashMap<String, Int>()
        val recentSemTargets = mutableListOf<String>()
        var lastScreenHash = 0
        var noNewContentScrolls = 0
        var totalConsecutiveScrolls = 0
        var prematureDoneBlocks = 0
        var repeatWarning = ""
        var currentTask = initialTask
        val openOnlyGoal = CommandRouter.isOpenOnlyGoal(command)
        val hindiGoal = CommandRouter.isHindiText(command)
        val stepBudget = (currentTask?.stepBudget ?: settingsStore.settings.value.maxStepBudget).coerceIn(10, 60)

        try {
            startBargeInIfEnabled(runId = runId)
            delay(80L)

            for (step in startFromStep.coerceAtLeast(1)..stepBudget) {
                val service = MiDiveAccessibilityService.instance
                    ?: throw IllegalStateException("Accessibility disconnected")

                AgentStateHolder.setThinking(step)

                // Wait briefly if window is mid-transition / blank splash before taking snapshot.
                var snapshot = withContext(Dispatchers.Default) { service.captureSnapshot() }
                if (snapshot == null || snapshot.nodes.isEmpty()) {
                    runLogStore?.addEntry(runId, step, LogEntryKind.INFO, "Empty/splash snapshot, waiting for UI to settle")
                    service.awaitUiSettle(minWaitMs = 450L, quietMs = 280L, maxWaitMs = 2_400L)
                    snapshot?.release()
                    snapshot = withContext(Dispatchers.Default) { service.captureSnapshot() }
                }
                val activeSnap = snapshot ?: throw IllegalStateException("Could not read screen")

                val screenHash = activeSnap.compactJson.hashCode()
                val unchanged = step > startFromStep && screenHash == lastScreenHash
                lastScreenHash = screenHash
                runLogStore?.addEntry(
                    runId,
                    step,
                    LogEntryKind.SNAPSHOT,
                    "pkg=${activeSnap.packageName} nodes=${activeSnap.nodes.size}" + (if (unchanged) " [unchanged]" else ""),
                    activeSnap.debugSummary(unchanged)
                )

                val activeSettings = settingsStore.settings.value
                val activeProvider = activeSettings.activeProvider
                    ?: run {
                        activeSnap.release()
                        throw IllegalStateException("No provider selected")
                    }

                val currentAppDesc = if (activeSnap.appLabel.isNotBlank()) {
                    "${activeSnap.appLabel} (${activeSnap.packageName})"
                } else {
                    activeSnap.packageName
                }

                val wantShot = shouldCaptureScreenshot(
                    mode = activeSettings.visionMode,
                    snapshot = activeSnap,
                    unchanged = unchanged,
                    consecutiveScrolls = noNewContentScrolls
                )
                val shotData = if (wantShot) {
                    captureCleanScreenshotData(service).also { shot ->
                        if (shot != null) {
                            runLogStore?.addEntry(
                                runId,
                                step,
                                LogEntryKind.INFO,
                                "Screenshot ${shot.originalWidth}x${shot.originalHeight} -> ${shot.scaledWidth}x${shot.scaledHeight} (${shot.byteCount}B)"
                            )
                        } else {
                            runLogStore?.addEntry(runId, step, LogEntryKind.INFO, "Screenshot requested but returned null")
                        }
                    }
                } else null

                val stepReply = try {
                    aiClient.nextActionWithTask(
                        provider = activeProvider,
                        assistantName = activeSettings.displayAssistantName,
                        command = command,
                        currentApp = currentAppDesc,
                        screenJson = activeSnap.compactJson,
                        history = history,
                        stepIndex = step,
                        maxSteps = stepBudget,
                        taskContext = currentTask?.toPromptBlock().orEmpty(),
                        bannedTargets = bannedTargets.toList(),
                        screenWidth = activeSnap.screenWidth,
                        screenHeight = activeSnap.screenHeight,
                        screenshotWidth = shotData?.scaledWidth ?: 0,
                        screenshotHeight = shotData?.scaledHeight ?: 0,
                        screenUnchanged = unchanged,
                        consecutiveScrolls = noNewContentScrolls,
                        repeatWarning = repeatWarning,
                        screenshotBase64 = shotData?.base64,
                        memoryContext = settingsStore.memoryContextBlock(),
                        recentConversation = settingsStore.recentConversationTurns(sessionId, limit = 6),
                        onRawResponse = { attempt, raw, latencyMs, usedShot ->
                            runLogStore?.addEntry(
                                runId,
                                step,
                                LogEntryKind.MODEL_RAW,
                                "$attempt (${latencyMs}ms, shot=$usedShot)",
                                raw
                            )
                        }
                    )
                } catch (e: Throwable) {
                    activeSnap.release()
                    throw e
                }
                repeatWarning = ""

                // Update persisted Task memory with plan/progress/facts from model.
                if (currentTask != null) {
                    currentTask = taskStore?.update { t ->
                        t.withStepUpdate(
                            newPlan = stepReply.plan,
                            newCurrentIndex = stepReply.currentStep,
                            completedStep = stepReply.completedStep,
                            fact = stepReply.fact,
                            pkg = activeSnap.packageName,
                            stepIndex = step
                        )
                    } ?: currentTask
                }

                val rawAction = stepReply.action
                val action: AgentAction = when (rawAction) {
                    is AgentAction.Tap -> {
                        val (mappedX, mappedY) = CoordinateMapper.toScreenPx(
                            rawAction.x, rawAction.y, rawAction.coordSpace,
                            activeSnap.screenWidth, activeSnap.screenHeight,
                            shotData?.scaledWidth ?: 0, shotData?.scaledHeight ?: 0
                        )
                        if (rawAction.coordSpace != "screen") {
                            runLogStore?.addEntry(runId, step, LogEntryKind.INFO, "Mapped tap (${rawAction.x},${rawAction.y}) [${rawAction.coordSpace}] -> ($mappedX,$mappedY)")
                        }
                        rawAction.copy(x = mappedX, y = mappedY, coordSpace = "screen")
                    }
                    is AgentAction.LongPress -> if (rawAction.id == null) {
                        val (mx, my) = CoordinateMapper.toScreenPx(rawAction.x, rawAction.y, rawAction.coordSpace, activeSnap.screenWidth, activeSnap.screenHeight, shotData?.scaledWidth ?: 0, shotData?.scaledHeight ?: 0)
                        rawAction.copy(x = mx, y = my, coordSpace = "screen")
                    } else rawAction
                    is AgentAction.DoubleTap -> if (rawAction.id == null) {
                        val (mx, my) = CoordinateMapper.toScreenPx(rawAction.x, rawAction.y, rawAction.coordSpace, activeSnap.screenWidth, activeSnap.screenHeight, shotData?.scaledWidth ?: 0, shotData?.scaledHeight ?: 0)
                        rawAction.copy(x = mx, y = my, coordSpace = "screen")
                    } else rawAction
                    is AgentAction.Swipe -> {
                        val (x1, y1) = CoordinateMapper.toScreenPx(rawAction.x1, rawAction.y1, rawAction.coordSpace, activeSnap.screenWidth, activeSnap.screenHeight, shotData?.scaledWidth ?: 0, shotData?.scaledHeight ?: 0)
                        val (x2, y2) = CoordinateMapper.toScreenPx(rawAction.x2, rawAction.y2, rawAction.coordSpace, activeSnap.screenWidth, activeSnap.screenHeight, shotData?.scaledWidth ?: 0, shotData?.scaledHeight ?: 0)
                        rawAction.copy(x1 = x1, y1 = y1, x2 = x2, y2 = y2, coordSpace = "screen")
                    }
                    is AgentAction.Drag -> {
                        val (x1, y1) = CoordinateMapper.toScreenPx(rawAction.x1, rawAction.y1, rawAction.coordSpace, activeSnap.screenWidth, activeSnap.screenHeight, shotData?.scaledWidth ?: 0, shotData?.scaledHeight ?: 0)
                        val (x2, y2) = CoordinateMapper.toScreenPx(rawAction.x2, rawAction.y2, rawAction.coordSpace, activeSnap.screenWidth, activeSnap.screenHeight, shotData?.scaledWidth ?: 0, shotData?.scaledHeight ?: 0)
                        rawAction.copy(x1 = x1, y1 = y1, x2 = x2, y2 = y2, coordSpace = "screen")
                    }
                    is AgentAction.Pinch -> if (rawAction.centerX > 0 && rawAction.centerY > 0) {
                        val (cx, cy) = CoordinateMapper.toScreenPx(rawAction.centerX, rawAction.centerY, rawAction.coordSpace, activeSnap.screenWidth, activeSnap.screenHeight, shotData?.scaledWidth ?: 0, shotData?.scaledHeight ?: 0)
                        rawAction.copy(centerX = cx, centerY = cy, coordSpace = "screen")
                    } else rawAction
                    else -> rawAction
                }

                runLogStore?.addEntry(
                    runId,
                    step,
                    LogEntryKind.PARSED_ACTION,
                    action.javaClass.simpleName,
                    describeActionForLog(action, activeSnap)
                )

                val currentSettings = settingsStore.settings.value
                when (action) {
                    is AgentAction.Done -> {
                        if (prematureDoneBlocks < 3 && PrematureDoneDetector.isPremature(action.summary, currentTask, activeSnap.nodes.size)) {
                            prematureDoneBlocks++
                            runLogStore?.addEntry(
                                runId,
                                step,
                                LogEntryKind.INFO,
                                "Blocked premature done (#$prematureDoneBlocks) — waiting for UI and continuing task",
                                action.summary
                            )
                            activeSnap.release()
                            service.awaitUiSettle(minWaitMs = 900L, quietMs = 300L, maxWaitMs = 2_400L)
                            repeatWarning = "DO NOT return done yet! The app was still loading or subgoals remain. Inspect the NEW screen and complete the next step now."
                            continue
                        }
                        activeSnap.release()
                        taskStore?.markCompleted(TaskStatus.DONE)
                        finishWithSummary(sessionId, action.summary, stopReason = "done", runId = runId)
                        return
                    }

                    is AgentAction.SaveMemory -> {
                        activeSnap.release()
                        settingsStore.addMemory(action.note)
                        taskStore?.markCompleted(TaskStatus.DONE)
                        val reply = localizedText(command, en = "Got it, I'll remember that.", hi = "ठीक है, मैं ये याद रखूँगा।")
                        finishWithSummary(sessionId, reply, stopReason = "memory_saved", runId = runId)
                        return
                    }

                    is AgentAction.ForgetMemory -> {
                        activeSnap.release()
                        val removed = settingsStore.forgetMemoryMatching(action.query)
                        taskStore?.markCompleted(TaskStatus.DONE)
                        val reply = if (removed > 0) {
                            localizedText(command, en = "Done, forgot that.", hi = "ठीक है, भूल गया।")
                        } else {
                            localizedText(command, en = "I didn't have that saved.", hi = "मेरे पास ऐसा कुछ सेव नहीं था।")
                        }
                        finishWithSummary(sessionId, reply, stopReason = "memory_forgotten", runId = runId)
                        return
                    }

                    is AgentAction.AskConfirm -> {
                        bargeInMonitor.stop()
                        activeSnap.release()
                        taskStore?.pause(reasonQuestion = action.reason)
                        runLogStore?.addEntry(runId, step, LogEntryKind.CONFIRM, "Asked: ${action.reason}")
                        settingsStore.appendMessage(sessionId, MessageRole.CONFIRM, action.reason)
                        if (currentSettings.ttsEnabled) {
                            voiceController.speak(action.reason)
                        }
                        val approved = awaitUserConfirmation(action.reason, action)
                        runLogStore?.addEntry(runId, step, LogEntryKind.CONFIRM, if (approved) "User approved" else "User declined")
                        if (!approved) {
                            taskStore?.markCompleted(TaskStatus.CANCELLED)
                            finishWithSummary(sessionId, "Okay, cancelled.", stopReason = "user_declined_confirm", runId = runId)
                            return
                        }
                        currentTask = taskStore?.update { it.copy(status = TaskStatus.ACTIVE, pendingQuestion = "") } ?: currentTask
                        history.add(HistoryStep(step, "Confirmed", "approved", activeSnap.packageName))
                        startBargeInIfEnabled(runId = runId)
                        delay(150L)
                        continue
                    }

                    else -> {
                        val semSig = semanticSignature(action, activeSnap)
                        val priorAttempts = attemptCounts[semSig] ?: 0

                        // Force a different strategy before ever quitting!
                        val isOscillating = recentSemTargets.size >= 3 &&
                            semSig == recentSemTargets[recentSemTargets.size - 2] &&
                            recentSemTargets[recentSemTargets.size - 1] == recentSemTargets[recentSemTargets.size - 3]
                        val isCameraSwitchRepeat = semSig.contains("switch") &&
                            recentSemTargets.size >= 2 &&
                            recentSemTargets.last().contains("switch")

                        if ((priorAttempts >= 2 && semSig in bannedTargets) || isCameraSwitchRepeat || (isOscillating && priorAttempts >= 2)) {
                            val stopReason = when {
                                isCameraSwitchRepeat -> "loop_camera_switch"
                                isOscillating -> "loop_oscillation"
                                else -> "loop_duplicate_action"
                            }
                            val targetName = formatActionLabel(action, activeSnap)
                            runLogStore?.addEntry(
                                runId,
                                step,
                                LogEntryKind.INFO,
                                "Circuit breaker after retries: $stopReason",
                                "semSig=$semSig attempts=$priorAttempts banned=${bannedTargets.size}"
                            )
                            activeSnap.release()
                            taskStore?.pause(reasonQuestion = "Got stuck trying $targetName. What should I try instead?")
                            val stuckMsg = if (hindiGoal) {
                                "$targetName पर कोशिश करने के बाद भी स्क्रीन नहीं बदली, इसलिए मैं रुक गया। अब क्या करूँ?"
                            } else {
                                "I tried $targetName more than once and the screen did not respond, so I stopped. What should I try next?"
                            }
                            finishWithSummary(sessionId, stuckMsg, stopReason = stopReason, runId = runId)
                            return
                        }

                        if (priorAttempts == 1 || (action is AgentAction.ClickNode && bannedTargets.any { it.startsWith("id=${action.id} ") })) {
                            repeatWarning = "STRATEGY SWITCH REQUIRED: You already tried ${formatActionLabel(action, activeSnap)}! Do NOT repeat it — look at the attached screenshot and use tap(x,y) with coord_space:'norm', or scroll/back/wait."
                        }

                        if (action is AgentAction.Scroll) {
                            totalConsecutiveScrolls++
                            if (noNewContentScrolls >= 3 || totalConsecutiveScrolls >= 12) {
                                activeSnap.release()
                                taskStore?.markCompleted(TaskStatus.FAILED)
                                val msg = if (hindiGoal) {
                                    "आगे स्क्रॉल करने पर कोई नया आइटम नहीं मिला।"
                                } else {
                                    "Scrolling stopped showing new content before I found that."
                                }
                                finishWithSummary(sessionId, msg, stopReason = "loop_scroll_limit", runId = runId)
                                return
                            }
                        } else {
                            totalConsecutiveScrolls = 0
                            noNewContentScrolls = 0
                        }

                        val sensitiveReason = if (currentSettings.confirmSensitive) {
                            detectSensitiveReason(action, activeSnap)
                        } else null

                        if (sensitiveReason != null) {
                            bargeInMonitor.stop()
                            taskStore?.pause(reasonQuestion = sensitiveReason)
                            runLogStore?.addEntry(runId, step, LogEntryKind.CONFIRM, "Sensitive guard: $sensitiveReason")
                            settingsStore.appendMessage(sessionId, MessageRole.CONFIRM, sensitiveReason)
                            if (currentSettings.ttsEnabled) {
                                voiceController.speak(sensitiveReason)
                            }
                            val approved = awaitUserConfirmation(sensitiveReason, action)
                            runLogStore?.addEntry(runId, step, LogEntryKind.CONFIRM, if (approved) "User approved" else "User declined")
                            if (!approved) {
                                activeSnap.release()
                                taskStore?.markCompleted(TaskStatus.CANCELLED)
                                finishWithSummary(sessionId, "Okay, cancelled.", stopReason = "user_declined_confirm", runId = runId)
                                return
                            }
                            currentTask = taskStore?.update { it.copy(status = TaskStatus.ACTIVE, pendingQuestion = "") } ?: currentTask
                            startBargeInIfEnabled(runId = runId)
                        }

                        val effectiveAction = if (action is AgentAction.Highlight) {
                            if (!currentSettings.screenGuidanceEnabled) {
                                activeSnap.release()
                                taskStore?.markCompleted(TaskStatus.FAILED)
                                finishWithSummary(
                                    sessionId,
                                    localizedText(command, en = "Screen guidance is turned off in Settings.", hi = "Settings में Screen guidance बंद है।"),
                                    stopReason = "guidance_disabled",
                                    runId = runId
                                )
                                return
                            }
                            val forcedShape = when (currentSettings.highlightStyle) {
                                HighlightStyle.AUTO -> action.shape
                                HighlightStyle.CIRCLE -> HighlightShape.CIRCLE
                                HighlightStyle.BOX -> HighlightShape.BOX
                                HighlightStyle.ARROW -> HighlightShape.ARROW
                            }
                            action.copy(shape = forcedShape)
                        } else action

                        val label = formatActionLabel(effectiveAction, activeSnap)
                        AgentStateHolder.setActing(step, label)

                        val beforePkg = activeSnap.packageName
                        val beforeHash = screenHash
                        val launchingFromLauncher = effectiveAction is AgentAction.ClickNode && isLauncherPackage(beforePkg)

                        val execStartMs = System.currentTimeMillis()
                        val result = try {
                            service.performAction(effectiveAction, activeSnap)
                        } finally {
                            activeSnap.release()
                        }
                        val execMs = System.currentTimeMillis() - execStartMs

                        // Wait for actual UI settle via accessibility events instead of blind 260ms delay!
                        val settledMs = when {
                            effectiveAction is AgentAction.Wait -> 0L
                            effectiveAction is AgentAction.OpenApp || launchingFromLauncher ->
                                service.awaitUiSettle(minWaitMs = 550L, quietMs = 320L, maxWaitMs = 4_500L, waitToLeavePackage = beforePkg, minNodesWhenLeaving = 3)
                            effectiveAction is AgentAction.OpenSetting ->
                                service.awaitUiSettle(minWaitMs = 420L, quietMs = 260L, maxWaitMs = 3_000L, waitToLeavePackage = beforePkg, minNodesWhenLeaving = 2)
                            effectiveAction is AgentAction.Scroll ->
                                service.awaitUiSettle(minWaitMs = 260L, quietMs = 240L, maxWaitMs = 1_400L)
                            effectiveAction is AgentAction.Back || effectiveAction is AgentAction.Home ->
                                service.awaitUiSettle(minWaitMs = 260L, quietMs = 240L, maxWaitMs = 1_800L)
                            else ->
                                service.awaitUiSettle(minWaitMs = 220L, quietMs = 240L, maxWaitMs = 1_800L)
                        }

                        // Verify expected UI change honestly (a dispatched gesture is not proof of change!).
                        val uiChanged: Boolean? = if (effectiveAction is AgentAction.Wait ||
                            effectiveAction is AgentAction.TakeScreenshot ||
                            effectiveAction is AgentAction.Highlight
                        ) {
                            null
                        } else {
                            val verifySnap = withContext(Dispatchers.Default) { service.captureSnapshot() }
                            val changed = verifySnap != null && (
                                verifySnap.compactJson.hashCode() != beforeHash ||
                                    verifySnap.packageName != beforePkg
                                )
                            verifySnap?.release()
                            changed
                        }

                        val methodPart = if (result.method.isNotBlank()) " method=${result.method}" else ""
                        val chainPart = if (result.fallbackChain.isNotEmpty()) " chain=${result.fallbackChain.joinToString(">")}" else ""
                        val verifyPart = uiChanged?.let { " uiChanged=$it" }.orEmpty()
                        runLogStore?.addEntry(
                            runId,
                            step,
                            LogEntryKind.EXECUTION,
                            "${effectiveAction.javaClass.simpleName} success=${result.success}$methodPart$verifyPart (${execMs}ms, settled=${settledMs}ms)",
                            "${result.detail}$chainPart"
                        )

                        attemptCounts[semSig] = priorAttempts + 1
                        recentSemTargets.add(semSig)

                        if (effectiveAction is AgentAction.Scroll) {
                            if (uiChanged == false) noNewContentScrolls++ else noNewContentScrolls = 0
                        }

                        // Record no-change/failed targets so the model switches strategy instead of repeating blindly!
                        if ((!result.success || uiChanged == false) && effectiveAction !is AgentAction.Wait) {
                            val targetNote = if (effectiveAction is AgentAction.ClickNode) {
                                "id=${effectiveAction.id} $label (no screen change)"
                            } else {
                                "$label (no screen change)"
                            }
                            if (bannedTargets.size >= 6) bannedTargets.remove(bannedTargets.first())
                            bannedTargets.add(targetNote)
                            repeatWarning = "LAST ACTION '$label' DID NOT CHANGE THE SCREEN ($verifyPart). Do NOT repeat it — try tap(x,y) using the attached screenshot (coord_space:'norm'), scroll, back, or wait!"
                        } else if (uiChanged == true && currentTask != null) {
                            // Clear stale bans once we navigate to a fresh screen.
                            val nowPkg = runCatching { service.rootInActiveWindow?.packageName?.toString().orEmpty() }.getOrDefault("")
                            if (nowPkg.isNotBlank() && nowPkg != beforePkg) {
                                bannedTargets.clear()
                                repeatWarning = ""
                            }
                        }

                        // Immediate clean stop only when that single action WAS the full goal
                        if (effectiveAction is AgentAction.OpenApp && result.success && openOnlyGoal) {
                            taskStore?.markCompleted(TaskStatus.DONE)
                            finishWithSummary(sessionId, "Opened ${effectiveAction.packageOrName}.", stopReason = "open_only_done", runId = runId)
                            return
                        }
                        if (effectiveAction is AgentAction.OpenSetting && result.success && openOnlyGoal) {
                            taskStore?.markCompleted(TaskStatus.DONE)
                            finishWithSummary(sessionId, result.detail, stopReason = "open_only_done", runId = runId)
                            return
                        }
                        if (effectiveAction is AgentAction.Highlight && result.success) {
                            taskStore?.markCompleted(TaskStatus.DONE)
                            val hlLabel = effectiveAction.label.ifBlank { "right there" }
                            val reply = localizedText(command, en = "Highlighted it for you — $hlLabel.", hi = "मैंने उसे हाईलाइट कर दिया है — $hlLabel।")
                            finishWithSummary(sessionId, reply, stopReason = "highlight_done", runId = runId)
                            return
                        }
                        if (effectiveAction is AgentAction.TakeScreenshot && result.success) {
                            taskStore?.markCompleted(TaskStatus.DONE)
                            val reply = localizedText(command, en = "Done, took a screenshot.", hi = "हो गया, स्क्रीनशॉट ले लिया।")
                            finishWithSummary(sessionId, reply, stopReason = "screenshot_done", runId = runId)
                            return
                        }
                        if (effectiveAction is AgentAction.CloseApp && result.success && CommandRouter.isCloseOnlyGoal(command)) {
                            taskStore?.markCompleted(TaskStatus.DONE)
                            val closedName = result.detail.removePrefix("Closed").trim().ifBlank { effectiveAction.packageOrName.ifBlank { "app" } }
                            val reply = if (result.detail.startsWith("Closed", ignoreCase = true)) {
                                localizedText(command, en = "Done, closed $closedName.", hi = "हो गया, $closedName बंद कर दिया।")
                            } else result.detail
                            finishWithSummary(sessionId, reply, stopReason = "close_only_done", runId = runId)
                            return
                        }

                        val verifiedDetail = if (uiChanged == false) "${result.detail} [screen unchanged]" else result.detail
                        val historyEntry = HistoryStep(step, label, verifiedDetail, beforePkg)
                        history.add(historyEntry)
                        AgentStateHolder.appendStep(historyEntry)
                        settingsStore.appendMessage(sessionId, MessageRole.ACTION, verifiedDetail)

                        if (currentTask != null && result.success && uiChanged == true && effectiveAction !is AgentAction.Wait) {
                            currentTask = taskStore?.update {
                                it.withStepUpdate(completedStep = label, pkg = beforePkg, stepIndex = step)
                            } ?: currentTask
                        }
                    }
                }
            }

            // Reached step budget: pause and ask instead of silently throwing away task progress!
            val progressDesc = currentTask?.currentSubgoal?.takeIf { it.isNotBlank() }?.let { " at \"$it\"" }.orEmpty()
            val q = if (hindiGoal) {
                "मैंने $stepBudget स्टेप्स पूरे किए$progressDesc। क्या मैं आगे जारी रखूँ?"
            } else {
                "I reached $stepBudget steps$progressDesc. Want me to keep going?"
            }
            taskStore?.pause(reasonQuestion = q)
            finishWithSummary(sessionId, q, stopReason = "budget_checkpoint", runId = runId)
        } catch (_: CancellationException) {
            finishRunLog(runId, "cancelled", "")
            AgentStateHolder.setIdle()
        } catch (e: Exception) {
            val msg = e.message?.take(80).orEmpty().ifEmpty { "Something went wrong." }
            val stopReason = when {
                msg.contains("Accessibility disconnected", ignoreCase = true) -> "accessibility_disconnected"
                msg.contains("Could not read screen", ignoreCase = true) -> "snapshot_failed"
                else -> "exception"
            }
            taskStore?.pause(reasonQuestion = msg)
            runLogStore?.addEntry(runId, AgentStateHolder.state.value.stepCount, LogEntryKind.ERROR, msg, e.stackTraceToString().take(800))
            finishRunLog(runId, stopReason, msg)
            settingsStore.appendMessage(sessionId, MessageRole.ERROR, msg)
            AgentStateHolder.setError(msg)
            if (settingsStore.settings.value.ttsEnabled) {
                voiceController.speak(msg)
            }
        } finally {
            bargeInMonitor.stop()
            AgentStateHolder.setConfirmRequest(null)
        }
    }

    private fun startBargeInIfEnabled(duringPlayback: Boolean = false, runId: String? = activeRunId) {
        if (!settingsStore.settings.value.voiceBargeIn || !hasMicrophoneCheck()) return
        bargeInMonitor.stop()
        bargeInMonitor.start(duringPlayback = duringPlayback) { peakRms ->
            scope.launch {
                val st = AgentStateHolder.state.value
                runLogStore?.addEntry(
                    runId,
                    st.stepCount,
                    LogEntryKind.BARGE_IN,
                    String.format(Locale.US, "Voice activity triggered pause during %s (peakRms=%.3f)", st.status, peakRms)
                )
                // Pause the task instead of deleting it so stray noise never destroys multi-step progress.
                taskStore?.pause()
                stop(reason = "barge_in_interrupt", cancelTask = false)
                delay(180L)
                onVoiceInterrupt?.invoke()
            }
        }
    }

    private fun finishWithSummary(
        sessionId: String,
        summary: String,
        alreadyAppended: Boolean = false,
        stopReason: String = "done",
        runId: String? = activeRunId
    ) {
        bargeInMonitor.stop()
        finishRunLog(runId, stopReason, summary)
        val currentSettings = settingsStore.settings.value
        lastFullReply = summary
        lastReplyCommand = AgentStateHolder.state.value.currentCommand
        lastReplyCompleted = false

        var textRevealed = false
        var revealedAtMs = 0L
        val revealTextNow: () -> Unit = {
            if (!textRevealed) {
                textRevealed = true
                revealedAtMs = System.currentTimeMillis()
                if (!alreadyAppended) {
                    settingsStore.appendMessage(sessionId, MessageRole.AGENT, summary)
                }
                AgentStateHolder.setDone(summary)
            }
        }

        val afterReply: () -> Unit = {
            bargeInMonitor.stop()
            lastReplyCompleted = true
            revealTextNow()
            val elapsedMs = System.currentTimeMillis() - revealedAtMs
            val minReadMs = if (elapsedMs < 1_200L) (2_800L - elapsedMs).coerceAtLeast(1_500L) else 0L
            val proceed: () -> Unit = {
                if (settingsStore.settings.value.keepListening) {
                    onContinueListening?.invoke()
                } else if (AgentStateHolder.state.value.status == AgentStatus.DONE ||
                    AgentStateHolder.state.value.status == AgentStatus.SPEAKING
                ) {
                    AgentStateHolder.setIdle()
                }
            }
            if (minReadMs > 0L) {
                scope.launch {
                    delay(minReadMs)
                    proceed()
                }
            } else {
                proceed()
            }
        }

        if (currentSettings.ttsEnabled) {
            val fallbackJob = scope.launch {
                delay(4_000L)
                revealTextNow()
            }
            voiceController.speak(
                text = summary,
                onStarted = {
                    fallbackJob.cancel()
                    revealTextNow()
                },
                onComplete = {
                    fallbackJob.cancel()
                    afterReply()
                }
            )
        } else {
            revealTextNow()
            scope.launch {
                delay(2_400L)
                afterReply()
            }
        }
    }

    private fun startRunLog(command: String, inputSource: String): String? {
        val s = settingsStore.settings.value
        val p = s.activeProvider
        val id = runLogStore?.startRun(
            transcript = command,
            inputSource = inputSource,
            providerName = p?.name.orEmpty(),
            model = p?.activeModel.orEmpty(),
            visionMode = s.visionMode.name,
            speechEngine = s.speechEngine.name
        )
        activeRunId = id
        return id
    }

    private fun finishRunLog(runId: String?, stopReason: String, finalReply: String) {
        if (runId == null) return
        runLogStore?.finishRun(runId, stopReason = stopReason, finalReply = finalReply)
        if (activeRunId == runId) activeRunId = null
    }

    private suspend fun captureCleanScreenshotData(service: MiDiveAccessibilityService): MiDiveAccessibilityService.ScreenshotData? {
        AgentStateHolder.setCapturingScreen(true)
        delay(65L)
        return try {
            service.captureScreenshot()
        } finally {
            AgentStateHolder.setCapturingScreen(false)
        }
    }

    private fun shouldCaptureScreenshot(
        mode: VisionMode,
        snapshot: ScreenSnapshot,
        unchanged: Boolean,
        consecutiveScrolls: Int
    ): Boolean {
        if (mode == VisionMode.OFF) return false
        if (!isSafeForScreenshot(snapshot)) return false
        if (mode == VisionMode.ALWAYS) return true
        val labeledInteractive = snapshot.nodes.count {
            (it.isClickable || it.isEditable) && (it.text.isNotBlank() || it.description.isNotBlank())
        }
        return labeledInteractive < 8 || unchanged || consecutiveScrolls >= 1
    }

    private fun isSafeForScreenshot(snapshot: ScreenSnapshot): Boolean {
        if (snapshot.nodes.any { it.isPassword }) return false
        val pkg = snapshot.packageName.lowercase()
        val sensitiveApps = listOf(
            "bank", "pay", "wallet", "upi", "phonepe", "paytm", "gpay", "bhim",
            "cred", "authenticator", "lastpass", "bitwarden", "1password", "keychain"
        )
        return sensitiveApps.none { pkg.contains(it) }
    }

    private fun extractSpeakableChunk(buffer: StringBuilder, isFirstChunk: Boolean): String? {
        val s = buffer.toString()
        val endIdx = s.indexOfFirst { it == '.' || it == '!' || it == '?' || it == '।' }
        if (endIdx >= 6) {
            val chunk = s.substring(0, endIdx + 1).trim()
            buffer.delete(0, endIdx + 1)
            return chunk.takeIf { it.isNotEmpty() }
        }
        val minClauseLen = if (isFirstChunk) 22 else 42
        val minCommaPos = if (isFirstChunk) 12 else 18
        if (s.length >= minClauseLen) {
            val commaIdx = s.indexOfFirst { it == ',' || it == ';' || it == ':' }
            if (commaIdx >= minCommaPos) {
                val chunk = s.substring(0, commaIdx + 1).trim()
                buffer.delete(0, commaIdx + 1)
                return chunk.takeIf { it.isNotEmpty() }
            }
            val spaceLimit = if (isFirstChunk) 42 else 62
            val spaceIdx = s.lastIndexOf(' ', spaceLimit.coerceAtMost(s.lastIndex))
            if (spaceIdx >= (if (isFirstChunk) 18 else 28)) {
                val chunk = s.substring(0, spaceIdx).trim()
                buffer.delete(0, spaceIdx)
                return chunk.takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    private fun isLauncherPackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return lower.contains("launcher") || lower.contains("miui.home") ||
            lower.contains("trebuchet") || lower.endsWith(".home")
    }

    private fun tryHandleMemoryCommand(command: String): String? {
        val raw = command.trim().trimEnd('.', '!', '?')
        val lower = raw.lowercase()

        val setsHindi = Regex("\\b(?:reply|respond|speak|talk|answer|chat)\\s+(?:to\\s+me\\s+)?in\\s+hindi\\b").containsMatchIn(lower) ||
            raw.contains("हिंदी में बोलो") || raw.contains("हिंदी में जवाब") || raw.contains("हिंदी में बात")
        if (setsHindi) {
            settingsStore.updateReplyLanguage(ReplyLanguage.HINDI)
            return "ठीक है, अब से मैं हमेशा हिंदी में ही जवाब दूँगा।"
        }

        val setsEnglish = Regex("\\b(?:reply|respond|speak|talk|answer|chat)\\s+(?:to\\s+me\\s+)?in\\s+english\\b").containsMatchIn(lower)
        if (setsEnglish) {
            settingsStore.updateReplyLanguage(ReplyLanguage.ENGLISH)
            return "Got it, I'll reply in English from now on."
        }

        val setsHinglish = Regex("\\b(?:reply|respond|speak|talk|answer|chat)\\s+(?:to\\s+me\\s+)?in\\s+hinglish\\b").containsMatchIn(lower) ||
            lower.contains("hinglish mein") || raw.contains("हिंग्लिश में")
        if (setsHinglish) {
            settingsStore.updateReplyLanguage(ReplyLanguage.HINGLISH)
            return "Theek hai, ab se main Hinglish mein reply karunga."
        }

        if (lower in listOf("reset language", "auto language", "match my language")) {
            settingsStore.updateReplyLanguage(ReplyLanguage.AUTO)
            return "Okay, I'll match whatever language you use."
        }

        if (lower in listOf("clear memory", "clear all memory", "clear your memory", "forget everything")) {
            settingsStore.clearMemories()
            settingsStore.updateReplyLanguage(ReplyLanguage.AUTO)
            return localizedText(command, en = "Done, I cleared my saved memory.", hi = "ठीक है, मैंने अपनी सारी सेव की हुई यादें साफ कर दीं।")
        }

        if (lower.contains("what do you remember") || lower == "show memory" || lower == "my memory") {
            val lang = settingsStore.settings.value.replyLanguage
            val notes = settingsStore.settings.value.memories.map { it.text }
            if (lang == ReplyLanguage.AUTO && notes.isEmpty()) {
                return "I don't have anything saved yet."
            }
            val parts = buildList {
                if (lang != ReplyLanguage.AUTO) add("Reply in ${lang.label}")
                addAll(notes.take(5))
            }
            return "Here's what I remember: ${parts.joinToString(", ")}."
        }

        val rememberMatch = Regex("^(?:please\\s+)?(?:remember\\s+that|remember|save\\s+to\\s+memory(?:\\s+that)?|याद\\s+रखना)\\s+(.{3,160})$", RegexOption.IGNORE_CASE)
            .matchEntire(raw)
        if (rememberMatch != null) {
            settingsStore.addMemory(rememberMatch.groupValues[1].trim())
            return localizedText(command, en = "Got it, I'll remember that.", hi = "ठीक है, मैं इसे याद रखूँगा।")
        }

        val forgetMatch = Regex("^(?:please\\s+)?forget(?:\\s+about|\\s+that)?\\s+(.{2,80})$", RegexOption.IGNORE_CASE)
            .matchEntire(raw)
        if (forgetMatch != null) {
            val removed = settingsStore.forgetMemoryMatching(forgetMatch.groupValues[1].trim())
            return if (removed > 0) {
                localizedText(command, en = "Done, I forgot that.", hi = "ठीक है, मैंने उसे भुला दिया।")
            } else {
                localizedText(command, en = "I didn't have that saved.", hi = "मेरे पास ऐसा कुछ सेव नहीं था।")
            }
        }
        return null
    }

    private fun localizedText(command: String, en: String, hi: String): String {
        return when (settingsStore.settings.value.replyLanguage) {
            ReplyLanguage.HINDI -> hi
            ReplyLanguage.ENGLISH -> en
            ReplyLanguage.HINGLISH -> en
            ReplyLanguage.AUTO -> if (CommandRouter.isHindiText(command)) hi else en
        }
    }

    private fun describeActionForLog(action: AgentAction, snapshot: ScreenSnapshot): String {
        val thoughtPart = if (action.thought.isNotBlank()) " thought=\"${action.thought}\"" else ""
        return when (action) {
            is AgentAction.ClickNode -> {
                val item = snapshot.itemForId(action.id)
                val target = if (item?.isPassword == true) SecretMasker.PASSWORD_MASK else item?.displayLabel().orEmpty()
                "click_node id=${action.id} target=\"$target\" xy=(${item?.centerX ?: -1},${item?.centerY ?: -1}) res=\"${item?.viewId.orEmpty()}\" win=${item?.windowType ?: "?"}$thoughtPart"
            }
            is AgentAction.Tap -> "tap x=${action.x} y=${action.y} space=${action.coordSpace}$thoughtPart"
            is AgentAction.TypeText -> {
                val item = snapshot.itemForId(action.id)
                val masked = SecretMasker.maskActionText(action.text, isPassword = item?.isPassword == true)
                "type_text id=${action.id} mode=${action.mode} text=\"$masked\" submit=${action.submit} isPassword=${item?.isPassword == true}$thoughtPart"
            }
            is AgentAction.ClearText -> "clear_text id=${action.id}$thoughtPart"
            is AgentAction.PressEnter -> "press_enter$thoughtPart"
            is AgentAction.LongPress -> "long_press id=${action.id} xy=(${action.x},${action.y})$thoughtPart"
            is AgentAction.DoubleTap -> "double_tap id=${action.id} xy=(${action.x},${action.y})$thoughtPart"
            is AgentAction.Swipe -> "swipe (${action.x1},${action.y1})->(${action.x2},${action.y2})$thoughtPart"
            is AgentAction.Drag -> "drag (${action.x1},${action.y1})->(${action.x2},${action.y2})$thoughtPart"
            is AgentAction.Pinch -> "pinch zoomIn=${action.zoomIn}$thoughtPart"
            is AgentAction.CopyText -> "copy_text id=${action.id}$thoughtPart"
            is AgentAction.PasteText -> "paste_text id=${action.id}$thoughtPart"
            is AgentAction.ReadClipboard -> "read_clipboard$thoughtPart"
            is AgentAction.ReadScreen -> "read_screen$thoughtPart"
            is AgentAction.Recents -> "recents$thoughtPart"
            is AgentAction.NotificationsPanel -> "notifications_panel$thoughtPart"
            is AgentAction.QuickSettings -> "quick_settings$thoughtPart"
            is AgentAction.LockScreen -> "lock_screen$thoughtPart"
            is AgentAction.Flashlight -> "flashlight enabled=${action.enabled}$thoughtPart"
            is AgentAction.Volume -> "volume ${action.stream} ${action.operation} ${action.percent ?: ""}$thoughtPart"
            is AgentAction.MediaControl -> "media ${action.command}$thoughtPart"
            is AgentAction.Brightness -> "brightness ${action.mode} ${action.percent ?: ""}$thoughtPart"
            is AgentAction.DeviceStatus -> "device_status topic=${action.topic}$thoughtPart"
            is AgentAction.SetAlarm -> "set_alarm ${action.hour}:${action.minute} msg=\"${action.message}\"$thoughtPart"
            is AgentAction.SetTimer -> "set_timer ${action.seconds}s msg=\"${action.message}\"$thoughtPart"
            is AgentAction.CreateCalendarEvent -> "create_event title=\"${action.title}\"$thoughtPart"
            is AgentAction.CallNumber -> "call number=\"${action.number}\"$thoughtPart"
            is AgentAction.DraftSms -> "draft_sms to=\"${action.number}\"$thoughtPart"
            is AgentAction.DraftEmail -> "draft_email to=\"${action.to}\" subj=\"${action.subject}\"$thoughtPart"
            is AgentAction.OpenMaps -> "open_maps q=\"${action.query}\" nav=${action.navigate}$thoughtPart"
            is AgentAction.WebSearch -> "web_search q=\"${action.query}\"$thoughtPart"
            is AgentAction.OpenUrl -> "open_url url=\"${action.url}\"$thoughtPart"
            is AgentAction.ShareText -> "share_text len=${action.text.length}$thoughtPart"
            is AgentAction.FileOp -> "file_op op=${action.operation} name=\"${action.fileName}\"$thoughtPart"
            is AgentAction.ListNotifications -> "list_notifications filter=\"${action.appFilter}\"$thoughtPart"
            is AgentAction.ReplyNotification -> "reply_notification target=\"${action.target}\"$thoughtPart"
            is AgentAction.DismissNotification -> "dismiss_notification target=\"${action.target}\"$thoughtPart"
            is AgentAction.Wait -> "wait ms=${action.ms} reason=\"${action.reason}\"$thoughtPart"
            is AgentAction.Scroll -> "scroll dir=${action.direction.name}$thoughtPart"
            is AgentAction.Back -> "back$thoughtPart"
            is AgentAction.Home -> "home$thoughtPart"
            is AgentAction.OpenApp -> "open_app target=\"${action.packageOrName}\"$thoughtPart"
            is AgentAction.CloseApp -> "close_app target=\"${action.packageOrName}\"$thoughtPart"
            is AgentAction.TakeScreenshot -> "take_screenshot$thoughtPart"
            is AgentAction.OpenSetting -> "open_setting setting=\"${action.settingName}\"$thoughtPart"
            is AgentAction.SaveMemory -> "save_memory note=\"${action.note}\"$thoughtPart"
            is AgentAction.ForgetMemory -> "forget_memory query=\"${action.query}\"$thoughtPart"
            is AgentAction.Highlight -> "highlight shape=${action.shape.name} id=${action.id} x=${action.x} y=${action.y} label=\"${action.label}\"$thoughtPart"
            is AgentAction.AskConfirm -> "ask_confirm reason=\"${action.reason}\"$thoughtPart"
            is AgentAction.Done -> "done verified=${action.verified} summary=\"${action.summary}\" evidence=\"${action.evidence}\"$thoughtPart"
        }
    }

    private fun semanticSignature(action: AgentAction, snapshot: ScreenSnapshot): String {
        return when (action) {
            is AgentAction.ClickNode -> {
                val item = snapshot.itemForId(action.id)
                val label = item?.displayLabel().orEmpty().lowercase()
                val res = item?.viewId.orEmpty().lowercase()
                "click_sem:$res:$label"
            }
            is AgentAction.Tap -> "tap:${action.x / 40}:${action.y / 40}"
            is AgentAction.TypeText -> "type:${action.mode}:${action.text.lowercase()}:${action.submit}"
            is AgentAction.ClearText -> "clear:${action.id}"
            is AgentAction.PressEnter -> "enter"
            is AgentAction.LongPress -> "long_press:${action.id}:${action.x / 40}:${action.y / 40}"
            is AgentAction.DoubleTap -> "double_tap:${action.id}:${action.x / 40}:${action.y / 40}"
            is AgentAction.Swipe -> "swipe:${action.x1 / 50}:${action.y1 / 50}:${action.x2 / 50}:${action.y2 / 50}"
            is AgentAction.Drag -> "drag:${action.x1 / 50}:${action.y1 / 50}:${action.x2 / 50}:${action.y2 / 50}"
            is AgentAction.Pinch -> "pinch:${action.zoomIn}"
            is AgentAction.CopyText -> "copy:${action.id}"
            is AgentAction.PasteText -> "paste:${action.id}"
            is AgentAction.ReadClipboard -> "read_clipboard"
            is AgentAction.ReadScreen -> "read_screen"
            is AgentAction.Recents -> "recents"
            is AgentAction.NotificationsPanel -> "notif_panel"
            is AgentAction.QuickSettings -> "quick_settings"
            is AgentAction.LockScreen -> "lock_screen"
            is AgentAction.Flashlight -> "flashlight:${action.enabled}"
            is AgentAction.Volume -> "volume:${action.stream}:${action.operation}:${action.percent}"
            is AgentAction.MediaControl -> "media:${action.command}"
            is AgentAction.Brightness -> "brightness:${action.mode}:${action.percent}"
            is AgentAction.DeviceStatus -> "status:${action.topic}"
            is AgentAction.SetAlarm -> "alarm:${action.hour}:${action.minute}"
            is AgentAction.SetTimer -> "timer:${action.seconds}"
            is AgentAction.CreateCalendarEvent -> "event:${action.title}"
            is AgentAction.CallNumber -> "call:${action.number}"
            is AgentAction.DraftSms -> "sms:${action.number}"
            is AgentAction.DraftEmail -> "email:${action.to}"
            is AgentAction.OpenMaps -> "maps:${action.query}"
            is AgentAction.WebSearch -> "web:${action.query}"
            is AgentAction.OpenUrl -> "url:${action.url}"
            is AgentAction.ShareText -> "share:${action.text.take(20)}"
            is AgentAction.FileOp -> "file:${action.operation}:${action.fileName}"
            is AgentAction.ListNotifications -> "list_notif:${action.appFilter}"
            is AgentAction.ReplyNotification -> "reply_notif:${action.target}"
            is AgentAction.DismissNotification -> "dismiss_notif:${action.target}"
            is AgentAction.Wait -> "wait:${action.ms / 500}"
            is AgentAction.Scroll -> "scroll:${action.direction.name}"
            is AgentAction.Back -> "back"
            is AgentAction.Home -> "home"
            is AgentAction.OpenApp -> "open_app:${action.packageOrName.lowercase()}"
            is AgentAction.CloseApp -> "close_app:${action.packageOrName.lowercase()}"
            is AgentAction.TakeScreenshot -> "take_screenshot"
            is AgentAction.OpenSetting -> "open_setting:${action.settingName.lowercase()}"
            is AgentAction.SaveMemory -> "save_memory:${action.note.lowercase()}"
            is AgentAction.ForgetMemory -> "forget_memory:${action.query.lowercase()}"
            is AgentAction.Highlight -> "highlight:${action.shape.name}:${action.id}:${action.label.lowercase()}"
            is AgentAction.AskConfirm -> "confirm"
            is AgentAction.Done -> "done"
        }
    }

    fun stop(reason: String = "user_stop", cancelTask: Boolean = true) {
        bargeInMonitor.stop()
        val runToClose = activeRunId
        activeRunId = null
        activeJob?.cancel()
        activeJob = null
        voiceController.stopSpeaking()
        if (cancelTask) {
            taskStore?.markCompleted(TaskStatus.CANCELLED)
        }
        if (runToClose != null) {
            runLogStore?.finishRun(runToClose, stopReason = reason)
        }
        AgentStateHolder.setConfirmRequest(null)
        val current = AgentStateHolder.state.value.status
        if (current != AgentStatus.IDLE) {
            AgentStateHolder.setIdle()
        }
    }

    private suspend fun awaitUserConfirmation(
        reason: String,
        action: AgentAction
    ): Boolean = suspendCancellableCoroutine { cont ->
        val request = ConfirmRequest(
            reason = reason,
            pendingAction = action,
            onDecision = { approved ->
                AgentStateHolder.setConfirmRequest(null)
                if (cont.isActive) cont.resume(approved)
            }
        )
        AgentStateHolder.setConfirmRequest(request)
        cont.invokeOnCancellation {
            AgentStateHolder.setConfirmRequest(null)
        }
    }

    private fun detectSensitiveReason(
        action: AgentAction,
        snapshot: ScreenSnapshot
    ): String? {
        return when (action) {
            is AgentAction.ReplyNotification -> "Reply to ${action.target}: \"${action.message.take(40)}\"?"
            is AgentAction.FileOp -> if (action.operation.lowercase() in setOf("delete", "remove")) {
                "Delete file \"${action.fileName}\"?"
            } else null
            is AgentAction.CallNumber -> "Open dialer to call ${action.number}?"
            is AgentAction.OpenSetting -> {
                val s = action.settingName.lowercase()
                if (s.contains("security") || s.contains("lock") || s.contains("biometric") || s.contains("admin") || s.contains("privacy")) {
                    "Open security setting: ${action.settingName}?"
                } else null
            }
            is AgentAction.ClickNode -> checkNodeSensitive(snapshot.itemForId(action.id))
            is AgentAction.LongPress -> {
                val item = action.id?.let { snapshot.itemForId(it) } ?: findNodeAt(snapshot, action.x, action.y)
                checkNodeSensitive(item)
            }
            is AgentAction.Tap -> {
                // Guard coordinate taps too (never let coordinate taps bypass sensitive confirmation!).
                checkNodeSensitive(findNodeAt(snapshot, action.x, action.y))
            }
            else -> null
        }
    }

    private fun findNodeAt(snapshot: ScreenSnapshot, x: Int, y: Int): com.midive.agent.data.UiNodeItem? {
        return snapshot.nodes
            .filter { it.isClickable && it.bounds.contains(x, y) }
            .minByOrNull { it.bounds.width() * it.bounds.height() }
    }

    private fun checkNodeSensitive(item: com.midive.agent.data.UiNodeItem?): String? {
        item ?: return null
        val label = "${item.text} ${item.description} ${item.viewId}".lowercase()
        val match = SENSITIVE_KEYWORDS.firstOrNull { kw ->
            if (kw.any { it in '\u0900'..'\u097F' }) label.contains(kw)
            else Regex("\\b${Regex.escape(kw)}\\b").containsMatchIn(label)
        } ?: return null
        val display = item.displayLabel().take(28)
        return if (display.isNotBlank()) "Confirm tap: $display?" else "Confirm $match?"
    }

    private fun formatActionLabel(action: AgentAction, snapshot: ScreenSnapshot): String {
        return when (action) {
            is AgentAction.Tap -> "Tap screen"
            is AgentAction.ClickNode -> "Tap ${snapshot.itemForId(action.id)?.displayLabel() ?: "button"}"
            is AgentAction.TypeText -> {
                val item = snapshot.itemForId(action.id)
                if (item?.isPassword == true) "Type password"
                else if (action.mode == "clear") "Clear text"
                else "Type \"${action.text.take(18)}\""
            }
            is AgentAction.ClearText -> "Clear text"
            is AgentAction.PressEnter -> "Press Enter"
            is AgentAction.LongPress -> "Long press"
            is AgentAction.DoubleTap -> "Double tap"
            is AgentAction.Swipe -> "Swipe"
            is AgentAction.Drag -> "Drag"
            is AgentAction.Pinch -> if (action.zoomIn) "Zoom in" else "Zoom out"
            is AgentAction.CopyText -> "Copy text"
            is AgentAction.PasteText -> "Paste text"
            is AgentAction.ReadClipboard -> "Read clipboard"
            is AgentAction.ReadScreen -> "Read screen"
            is AgentAction.Recents -> "Recents"
            is AgentAction.NotificationsPanel -> "Notifications panel"
            is AgentAction.QuickSettings -> "Quick settings"
            is AgentAction.LockScreen -> "Lock screen"
            is AgentAction.Flashlight -> if (action.enabled) "Flashlight on" else "Flashlight off"
            is AgentAction.Volume -> "Volume ${action.operation}"
            is AgentAction.MediaControl -> "Media ${action.command}"
            is AgentAction.Brightness -> "Brightness"
            is AgentAction.DeviceStatus -> "Status"
            is AgentAction.SetAlarm -> "Set alarm"
            is AgentAction.SetTimer -> "Set timer"
            is AgentAction.CreateCalendarEvent -> "Calendar event"
            is AgentAction.CallNumber -> "Call"
            is AgentAction.DraftSms -> "SMS draft"
            is AgentAction.DraftEmail -> "Email draft"
            is AgentAction.OpenMaps -> "Maps"
            is AgentAction.WebSearch -> "Web search"
            is AgentAction.OpenUrl -> "Open URL"
            is AgentAction.ShareText -> "Share"
            is AgentAction.FileOp -> "File ${action.operation}"
            is AgentAction.ListNotifications -> "Read notifications"
            is AgentAction.ReplyNotification -> "Reply notification"
            is AgentAction.DismissNotification -> "Dismiss notification"
            is AgentAction.Wait -> "Waiting"
            is AgentAction.Scroll -> "Scroll ${action.direction.name.lowercase()}"
            is AgentAction.Back -> "Back"
            is AgentAction.Home -> "Home"
            is AgentAction.OpenApp -> "Open ${action.packageOrName}"
            is AgentAction.CloseApp -> "Close ${action.packageOrName.ifBlank { "app" }}"
            is AgentAction.TakeScreenshot -> "Take screenshot"
            is AgentAction.OpenSetting -> "Open ${action.settingName}"
            is AgentAction.SaveMemory -> "Remember"
            is AgentAction.ForgetMemory -> "Forget"
            is AgentAction.Highlight -> "Highlight"
            is AgentAction.AskConfirm -> "Confirm"
            is AgentAction.Done -> "Done"
        }
    }

    companion object {
        private val SENSITIVE_KEYWORDS = listOf(
            "pay", "purchase", "buy", "buy now", "place order", "confirm order",
            "checkout", "transfer", "send", "delete", "remove", "uninstall",
            "install", "publish", "post", "reset", "erase", "factory",
            "भुगतान", "पेमेंट", "खरीद", "भेज", "हटा", "डिलीट", "इंस्टॉल",
            "bhejo", "khareedo", "hatao", "bhugtan"
        )
    }
}
