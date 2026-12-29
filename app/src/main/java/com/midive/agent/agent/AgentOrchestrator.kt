package com.midive.agent.agent

import com.midive.agent.accessibility.MiDiveAccessibilityService
import com.midive.agent.ai.AiAgentClient
import com.midive.agent.data.AgentAction
import com.midive.agent.data.AgentStatus
import com.midive.agent.data.ConfirmRequest
import com.midive.agent.data.HistoryStep
import com.midive.agent.data.HighlightShape
import com.midive.agent.data.HighlightStyle
import com.midive.agent.data.MAX_AGENT_STEPS
import com.midive.agent.data.MessageRole
import com.midive.agent.data.ReplyLanguage
import com.midive.agent.data.ScreenSnapshot
import com.midive.agent.data.SettingsStore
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
import kotlin.coroutines.resume

class AgentOrchestrator(
    private val settingsStore: SettingsStore,
    private val voiceController: VoiceController,
    private val aiClient: AiAgentClient = AiAgentClient(),
    private val runLogStore: RunLogStore? = null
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

    fun startCommand(rawCommand: String, inputSource: String = "voice") {
        val command = rawCommand.trim()
        if (command.isEmpty()) return

        // Guard only accidental sub-second double-triggers (never ignore deliberate retries!)
        val now = System.currentTimeMillis()
        if (command.equals(lastCommandText, ignoreCase = true) && now - lastCommandTimeMs < 550L) {
            return
        }
        lastCommandText = command
        lastCommandTimeMs = now

        // Snapshot any unfinished previous reply BEFORE stop() cancels active speech/coroutines!
        val interruptedReply = if (!lastReplyCompleted && lastFullReply.isNotBlank()) lastFullReply else ""
        val interruptedCommand = lastReplyCommand
        val isResumeRequest = isContinuePreviousCommand(command)

        val hadActiveRun = activeRunId != null
        stop(reason = "cancelled_by_new_command")

        val initSettings = settingsStore.settings.value
        val initProvider = initSettings.activeProvider
        val runId = runLogStore?.startRun(
            transcript = command,
            inputSource = inputSource,
            providerName = initProvider?.name.orEmpty(),
            model = initProvider?.activeModel.orEmpty(),
            visionMode = initSettings.visionMode.name,
            speechEngine = initSettings.speechEngine.name
        )
        activeRunId = runId
        if (hadActiveRun) {
            runLogStore?.addEntry(runId, 0, LogEntryKind.INFO, "Replaced previous active run")
        }

        // 0. Clear highlight annotation if asked
        if (isClearHighlightCommand(command)) {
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

        // 0.0 Resume unfinished previous reply immediately when asked
        if (isResumeRequest && lastFullReply.isNotBlank()) {
            runLogStore?.setRoute(runId, "shortcut_resume_reply", "Resumed unfinished reply")
            val session = settingsStore.ensureActiveSession(command)
            settingsStore.appendMessage(session.id, MessageRole.USER, command)
            AgentStateHolder.beginRun(command)
            activeJob = scope.launch {
                AgentStateHolder.setHeard("\"$command\"")
                finishWithSummary(session.id, lastFullReply, alreadyAppended = true, stopReason = "shortcut_done", runId = runId)
            }
            return
        }

        // 0A. Direct persistent memory & reply language commands (saved in app storage, zero tokens!)
        val memoryHandled = tryHandleMemoryCommand(command)
        if (memoryHandled != null) {
            runLogStore?.setRoute(runId, "shortcut_memory", "Handled locally (0 tokens)")
            val session = settingsStore.ensureActiveSession(command)
            settingsStore.appendMessage(session.id, MessageRole.USER, command)
            AgentStateHolder.beginRun(command)
            activeJob = scope.launch {
                AgentStateHolder.setHeard("\"$command\"")
                delay(180L)
                runLogStore?.addEntry(runId, 1, LogEntryKind.EXECUTION, "memory update ok", memoryHandled)
                finishWithSummary(session.id, memoryHandled, stopReason = "shortcut_done", runId = runId)
            }
            return
        }

        // 0B. Direct screenshot shortcut (instant, NEVER opens Camera!)
        if (isScreenshotCommand(command)) {
            if (MiDiveAccessibilityService.instance == null) {
                runLogStore?.setRoute(runId, "blocked_no_accessibility", "Screenshot shortcut requires Accessibility")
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

        // 0C. Direct close-app shortcut (instant, verifies exit, never falsely claims failure!)
        val directCloseTarget = extractDirectCloseApp(command)
        if (directCloseTarget != null) {
            if (MiDiveAccessibilityService.instance == null) {
                runLogStore?.setRoute(runId, "blocked_no_accessibility", "Close-app shortcut requires Accessibility")
                finishRunLog(runId, "blocked_no_accessibility", "Turn on Accessibility first so I can close apps.")
                AgentStateHolder.setError("Turn on Accessibility first so I can close apps.")
                return
            }
            runLogStore?.setRoute(runId, "shortcut_close_app", "target=\"$directCloseTarget\"")
            val session = settingsStore.ensureActiveSession(command)
            settingsStore.appendMessage(session.id, MessageRole.USER, command)
            AgentStateHolder.beginRun(command)
            activeJob = scope.launch {
                AgentStateHolder.setHeard("\"$command\"")
                val label = directCloseTarget.ifBlank { "app" }.replaceFirstChar { it.titlecase() }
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
                    service.performAction(AgentAction.CloseApp(directCloseTarget), snap)
                } finally {
                    snap?.release()
                }
                runLogStore?.addEntry(
                    runId,
                    1,
                    LogEntryKind.EXECUTION,
                    "CloseApp($directCloseTarget) success=${res.success} (${System.currentTimeMillis() - execStartMs}ms)",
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

        // 0D. Direct Q&A + Visual Screen Q&A router (default for non-phone-control & non-search prompts!)
        val visualQuestion = isVisualScreenQuestion(command)
        if (visualQuestion || shouldAnswerConversationally(command)) {
            val settings = settingsStore.settings.value
            val provider = settings.activeProvider
            if (provider != null && provider.hasKey) {
                runLogStore?.setRoute(
                    runId,
                    if (visualQuestion) "visual_screen_qa" else "conversational_qa",
                    "visualQuestion=$visualQuestion, visionMode=${settings.visionMode}, appInForeground=${AgentStateHolder.state.value.isAppInForeground}"
                )
                val session = settingsStore.ensureActiveSession(command)
                val recentHistory = settingsStore.recentConversationTurns(session.id, limit = 6)
                val memoryContext = settingsStore.memoryContextBlock()
                settingsStore.appendMessage(session.id, MessageRole.USER, command)
                AgentStateHolder.beginRun(command)
                activeJob = scope.launch {
                    AgentStateHolder.setHeard("\"$command\"")
                    delay(120L)
                    AgentStateHolder.setThinking(1)
                    try {
                        val svc = MiDiveAccessibilityService.instance
                        val wantsScreen = visualQuestion ||
                            (settings.visionMode == VisionMode.ALWAYS && !AgentStateHolder.state.value.isAppInForeground) ||
                            (settings.visionMode == VisionMode.ALWAYS && Regex("\\b(?:this|here|screen|page|post|photo|image|pic|picture|video|chat|message|text|error|button|menu|app)\\b", RegexOption.IGNORE_CASE).containsMatchIn(command))

                        if (visualQuestion && svc == null) {
                            val errReply = localizedText(
                                command,
                                en = "Turn on Accessibility in Permissions so I can see your screen.",
                                hi = "मेरी स्क्रीन देखने के लिए कृपया Permissions में Accessibility चालू करें।"
                            )
                            finishWithSummary(session.id, errReply, stopReason = "blocked_no_accessibility", runId = runId)
                            return@launch
                        }

                        var screenTextSummary = ""
                        val shotData = if (wantsScreen && svc != null) {
                            val snap = withContext(Dispatchers.Default) { svc.captureSnapshot() }
                            val safe = snap == null || isSafeForScreenshot(snap)
                            if (snap != null) {
                                runLogStore?.addEntry(
                                    runId,
                                    1,
                                    LogEntryKind.SNAPSHOT,
                                    "QA screen snapshot (safeForShot=$safe)",
                                    snap.debugSummary()
                                )
                                val appName = snap.appLabel.ifBlank { snap.packageName }
                                val visibleItems = snap.nodes.asSequence()
                                    .mapNotNull { n -> (n.text.ifBlank { n.description }).trim().takeIf { it.isNotEmpty() } }
                                    .distinct()
                                    .take(40)
                                    .joinToString(" | ")
                                screenTextSummary = "Current app: $appName. Visible text on screen: $visibleItems"
                            }
                            snap?.release()
                            if (safe && settings.visionMode != VisionMode.OFF) {
                                captureCleanScreenshotData(svc).also { shot ->
                                    if (shot != null) {
                                        runLogStore?.addEntry(
                                            runId,
                                            1,
                                            LogEntryKind.INFO,
                                            "Screenshot captured ${shot.originalWidth}x${shot.originalHeight} -> ${shot.scaledWidth}x${shot.scaledHeight} (${shot.byteCount}B)"
                                        )
                                    } else {
                                        runLogStore?.addEntry(runId, 1, LogEntryKind.INFO, "Screenshot capture returned null (API<30 or FLAG_SECURE)")
                                    }
                                }
                            } else null
                        } else null
                        val shotB64 = shotData?.base64

                        val basePrompt = when {
                            wantsScreen && shotB64 != null && screenTextSummary.isNotBlank() ->
                                "A live screenshot of the user's Android screen is attached. ($screenTextSummary). Answer directly using the screenshot: $command"
                            wantsScreen && shotB64 != null ->
                                "A live screenshot of the user's Android screen is attached. Answer directly using the screenshot: $command"
                            wantsScreen && screenTextSummary.isNotBlank() ->
                                "The user's current Android screen content is: $screenTextSummary. Answer directly based on this screen: $command"
                            else -> command
                        }
                        val promptText = if (interruptedReply.isNotBlank()) {
                            "NOTE: Your previous response (to \"$interruptedCommand\") was interrupted before finishing. " +
                                "Previous unfinished response: \"$interruptedReply\". " +
                                "Now the user says: \"$basePrompt\". " +
                                "Decide intelligently: if the user's new message completely replaces the topic, just answer the new message cleanly. " +
                                "If the new message is related, a quick aside, or asks to keep going, answer the new request AND smoothly finish the relevant part of the previous response."
                        } else {
                            basePrompt
                        }

                        val useSingleTtsCall = settings.ttsEnabled && settings.voiceEngine == VoiceEngine.GEMINI_TTS
                        val displayAcc = StringBuilder()
                        val speakBuf = StringBuilder()
                        val revealedAcc = StringBuilder()
                        var firstChunkEnqueued = false
                        var bargeInStartedForReply = false
                        var savedFinal = false

                        val enqueueWithSync: (String) -> Unit = { chunk ->
                            firstChunkEnqueued = true
                            voiceController.enqueueSpeechChunk(chunk) {
                                // Do NOT run raw-RMS bargeInMonitor during speaker playback (causes false cutoffs).
                                // Users can tap the floating orb anytime to interrupt immediately.
                                if (revealedAcc.isNotEmpty()) revealedAcc.append(' ')
                                revealedAcc.append(chunk)
                                AgentStateHolder.updateLiveReply(revealedAcc.toString())
                            }
                        }

                        val finalAnswer = aiClient.answerQuestionStreaming(
                            provider = provider,
                            assistantName = settings.displayAssistantName,
                            question = promptText,
                            screenshotBase64 = shotB64,
                            memoryContext = memoryContext,
                            recentConversation = recentHistory,
                            onRawResponse = { attempt, raw, latencyMs, usedShot ->
                                runLogStore?.addEntry(
                                    runId,
                                    1,
                                    LogEntryKind.MODEL_RAW,
                                    "$attempt (${latencyMs}ms, shot=$usedShot)",
                                    raw
                                )
                            },
                            onDelta = { delta ->
                                displayAcc.append(delta)
                                speakBuf.append(delta)
                                val visible = displayAcc.toString()
                                    .replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
                                    .replace(Regex("[*_#`]"), "")
                                    .trimStart()
                                if (settings.ttsEnabled && !useSingleTtsCall) {
                                    // Flush phrase quickly for local/system TTS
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

                        // For Gemini TTS, send ONE single request for the whole reply to avoid quota exhaustion & tone breaks!
                        if (useSingleTtsCall) {
                            if (finalAnswer.isNotBlank()) {
                                savedFinal = true
                                settingsStore.appendMessage(session.id, MessageRole.AGENT, finalAnswer)
                                finishWithSummary(session.id, finalAnswer, alreadyAppended = true, stopReason = "done", runId = runId)
                            } else {
                                finishRunLog(runId, "empty_reply", "")
                                AgentStateHolder.setIdle()
                            }
                            return@launch
                        }

                        // Flush any remaining tail words into TTS queue (System TTS mode)
                        val remaining = speakBuf.toString()
                            .replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
                            .replace(Regex("[*_#`]"), "")
                            .trim()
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
                            finishRunLog(runId, "done", finalAnswer)
                            if (finalAnswer.isNotBlank()) {
                                AgentStateHolder.updateLiveReply(finalAnswer)
                                if (!savedFinal) {
                                    savedFinal = true
                                    settingsStore.appendMessage(session.id, MessageRole.AGENT, finalAnswer)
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
                                settingsStore.appendMessage(session.id, MessageRole.AGENT, finalAnswer)
                            }
                            delay(550L)
                            afterAll()
                        }
                    } catch (e: CancellationException) {
                        bargeInMonitor.stop()
                        finishRunLog(runId, "cancelled", "")
                        AgentStateHolder.setIdle()
                    } catch (e: Exception) {
                        bargeInMonitor.stop()
                        val msg = e.message?.take(80).orEmpty().ifEmpty { "Couldn't answer that right now." }
                        runLogStore?.addEntry(runId, 1, LogEntryKind.ERROR, msg, e.stackTraceToString().take(800))
                        finishRunLog(runId, "api_error", msg)
                        settingsStore.appendMessage(session.id, MessageRole.ERROR, msg)
                        AgentStateHolder.setError(msg)
                    }
                }
                return
            }
        }

        if (MiDiveAccessibilityService.instance == null) {
            runLogStore?.setRoute(runId, "blocked_no_accessibility", "Accessibility service not connected")
            finishRunLog(runId, "blocked_no_accessibility", "Turn on Accessibility first so I can help.")
            AgentStateHolder.setError("Turn on Accessibility first so I can help.")
            return
        }

        // 1. Check for direct Android system setting shortcuts (instant, zero scroll loops!)
        val directSetting = extractDirectSetting(command)
        if (directSetting != null) {
            runLogStore?.setRoute(runId, "shortcut_open_setting", "target=\"$directSetting\"")
            val session = settingsStore.ensureActiveSession(command)
            settingsStore.appendMessage(session.id, MessageRole.USER, command)
            AgentStateHolder.beginRun(command)
            activeJob = scope.launch {
                AgentStateHolder.setHeard("\"$command\"")
                delay(420L)
                val service = MiDiveAccessibilityService.instance ?: run {
                    finishRunLog(runId, "accessibility_disconnected", "")
                    return@launch
                }
                // Strict header-only verification so a list row in Settings main screen never falsely says "already open"!
                val preSnap = withContext(Dispatchers.Default) {
                    service.captureSnapshot()
                }
                if (preSnap != null) {
                    runLogStore?.addEntry(runId, 1, LogEntryKind.SNAPSHOT, "Pre-setting snapshot", preSnap.debugSummary())
                }
                val alreadyHere = preSnap != null &&
                    preSnap.packageName.contains("settings", ignoreCase = true) &&
                    preSnap.nodes.any { node ->
                        node.bounds.top < preSnap.screenHeight * 0.22 &&
                            "${node.text} ${node.description}".contains(directSetting, ignoreCase = true)
                    }
                preSnap?.release()

                if (alreadyHere) {
                    val label = directSetting.replaceFirstChar { it.titlecase() }
                    val reply = localizedText(command, en = "Looks like $label is already open.", hi = "अरे, $label पहले से खुला हुआ है।")
                    runLogStore?.addEntry(runId, 1, LogEntryKind.EXECUTION, "Already open: $directSetting")
                    finishWithSummary(session.id, reply, stopReason = "shortcut_done", runId = runId)
                    return@launch
                }

                AgentStateHolder.setActing(1, "Opening $directSetting")
                val execStart = System.currentTimeMillis()
                val res = service.performAction(AgentAction.OpenSetting(directSetting), null)
                runLogStore?.addEntry(
                    runId,
                    1,
                    LogEntryKind.EXECUTION,
                    "OpenSetting($directSetting) success=${res.success} (${System.currentTimeMillis() - execStart}ms)",
                    res.detail
                )
                if (res.success) {
                    delay(420L)
                    // Verify foreground actually switched into Settings
                    val postPkg = withContext(Dispatchers.Default) {
                        service.rootInActiveWindow?.packageName?.toString().orEmpty()
                    }
                    runLogStore?.addEntry(runId, 1, LogEntryKind.INFO, "Post-openSetting foreground pkg=$postPkg")
                    if (postPkg.contains("settings", ignoreCase = true)) {
                        val label = directSetting.replaceFirstChar { it.titlecase() }
                        val reply = localizedText(command, en = "Done, opened $label for you.", hi = "हो गया, $label खोल दिया है।")
                        finishWithSummary(session.id, reply, stopReason = "open_only_done", runId = runId)
                        return@launch
                    }
                }
                runLogStore?.addEntry(runId, 1, LogEntryKind.INFO, "Shortcut verification fell through to agent_loop")
                runAiLoop(command, session.id, runId)
            }
            return
        }

        // 2. Fast zero-token local shortcut for pure "open <app>" / "<app> kholo" commands
        val directAppTarget = extractDirectOpenApp(command)
        if (directAppTarget != null) {
            runLogStore?.setRoute(runId, "shortcut_open_app", "target=\"$directAppTarget\"")
            val session = settingsStore.ensureActiveSession(command)
            settingsStore.appendMessage(session.id, MessageRole.USER, command)
            AgentStateHolder.beginRun(command)
            activeJob = scope.launch {
                AgentStateHolder.setHeard("\"$command\"")
                delay(420L)
                val service = MiDiveAccessibilityService.instance ?: run {
                    finishRunLog(runId, "accessibility_disconnected", "")
                    return@launch
                }
                // Strict check: never claim "already open" while on a launcher home screen!
                val preSnap = withContext(Dispatchers.Default) {
                    service.captureSnapshot()
                }
                if (preSnap != null) {
                    runLogStore?.addEntry(runId, 1, LogEntryKind.SNAPSHOT, "Pre-open snapshot", preSnap.debugSummary())
                }
                val isLauncher = preSnap != null && isLauncherPackage(preSnap.packageName)
                val alreadyOpen = preSnap != null && !isLauncher && (
                    preSnap.appLabel.equals(directAppTarget, ignoreCase = true) ||
                        preSnap.packageName.substringAfterLast('.').equals(directAppTarget.replace(" ", ""), ignoreCase = true)
                    )
                preSnap?.release()

                if (alreadyOpen) {
                    val label = directAppTarget.replaceFirstChar { it.titlecase() }
                    val reply = localizedText(command, en = "Looks like $label is already open.", hi = "अरे, $label पहले से खुला हुआ है।")
                    runLogStore?.addEntry(runId, 1, LogEntryKind.EXECUTION, "Already open: $directAppTarget")
                    finishWithSummary(session.id, reply, stopReason = "shortcut_done", runId = runId)
                    return@launch
                }

                AgentStateHolder.setActing(1, "Opening $directAppTarget")
                val execStart = System.currentTimeMillis()
                val res = service.performAction(AgentAction.OpenApp(directAppTarget), null)
                runLogStore?.addEntry(
                    runId,
                    1,
                    LogEntryKind.EXECUTION,
                    "OpenApp($directAppTarget) success=${res.success} (${System.currentTimeMillis() - execStart}ms)",
                    res.detail
                )
                if (res.success) {
                    delay(480L)
                    val postPkg = withContext(Dispatchers.Default) {
                        service.rootInActiveWindow?.packageName?.toString().orEmpty()
                    }
                    runLogStore?.addEntry(runId, 1, LogEntryKind.INFO, "Post-openApp foreground pkg=$postPkg")
                    if (postPkg.isNotBlank() && !isLauncherPackage(postPkg)) {
                        val label = directAppTarget.replaceFirstChar { it.titlecase() }
                        val reply = localizedText(command, en = "Done, opened $label for you.", hi = "हो गया, $label खोल दिया है।")
                        finishWithSummary(session.id, reply, stopReason = "open_only_done", runId = runId)
                        return@launch
                    }
                }
                runLogStore?.addEntry(runId, 1, LogEntryKind.INFO, "Open-app shortcut fell through to agent_loop")
                runAiLoop(command, session.id, runId)
            }
            return
        }

        val settings = settingsStore.settings.value
        val provider = settings.activeProvider
        if (provider == null || !provider.hasKey) {
            runLogStore?.setRoute(runId, "blocked_no_key", "Active provider missing API key")
            finishRunLog(runId, "blocked_no_key", "Please add an API key in Settings.")
            AgentStateHolder.setError("Please add an API key in Settings.")
            return
        }

        runLogStore?.setRoute(runId, "agent_loop", "Passed shortcuts and conversational filter")
        val session = settingsStore.ensureActiveSession(command)
        settingsStore.appendMessage(session.id, MessageRole.USER, command)
        AgentStateHolder.beginRun(command)

        activeJob = scope.launch {
            AgentStateHolder.setHeard("\"$command\"")
            delay(500L)
            runAiLoop(command, session.id, runId)
        }
    }

    private suspend fun runAiLoop(command: String, sessionId: String, runId: String? = null) {
        val history = mutableListOf<HistoryStep>()
        val recentSignatures = mutableListOf<String>()
        val recentSemanticTargets = mutableListOf<String>()
        var lastScreenHash = 0
        var consecutiveScrolls = 0
        var repeatWarning = ""
        val openOnlyGoal = isOpenOnlyGoal(command)
        val hindiGoal = isHindiText(command)

        try {
            startBargeInIfEnabled(runId = runId)
            delay(100L)

            for (step in 1..MAX_AGENT_STEPS) {
                val service = MiDiveAccessibilityService.instance
                    ?: throw IllegalStateException("Accessibility disconnected")

                AgentStateHolder.setThinking(step)
                val snapshot = withContext(Dispatchers.Default) {
                    service.captureSnapshot()
                } ?: throw IllegalStateException("Could not read screen")

                val screenHash = snapshot.compactJson.hashCode()
                val unchanged = step > 1 && screenHash == lastScreenHash
                lastScreenHash = screenHash
                runLogStore?.addEntry(
                    runId,
                    step,
                    LogEntryKind.SNAPSHOT,
                    "pkg=${snapshot.packageName} nodes=${snapshot.nodes.size}" + (if (unchanged) " [unchanged]" else ""),
                    snapshot.debugSummary(unchanged)
                )

                val activeSettings = settingsStore.settings.value
                val activeProvider = activeSettings.activeProvider
                    ?: run {
                        snapshot.release()
                        throw IllegalStateException("No provider selected")
                    }

                val currentAppDesc = if (snapshot.appLabel.isNotBlank()) {
                    "${snapshot.appLabel} (${snapshot.packageName})"
                } else {
                    snapshot.packageName
                }

                val wantShot = shouldCaptureScreenshot(
                    mode = activeSettings.visionMode,
                    snapshot = snapshot,
                    unchanged = unchanged,
                    consecutiveScrolls = consecutiveScrolls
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
                val screenshotB64 = shotData?.base64

                val action = try {
                    aiClient.nextAction(
                        provider = activeProvider,
                        assistantName = activeSettings.displayAssistantName,
                        command = command,
                        currentApp = currentAppDesc,
                        screenJson = snapshot.compactJson,
                        history = history,
                        stepIndex = step,
                        maxSteps = MAX_AGENT_STEPS,
                        screenUnchanged = unchanged,
                        consecutiveScrolls = consecutiveScrolls,
                        repeatWarning = repeatWarning,
                        screenshotBase64 = screenshotB64,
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
                    snapshot.release()
                    throw e
                }
                repeatWarning = ""
                runLogStore?.addEntry(
                    runId,
                    step,
                    LogEntryKind.PARSED_ACTION,
                    action.javaClass.simpleName,
                    describeActionForLog(action, snapshot)
                )

                val currentSettings = settingsStore.settings.value
                when (action) {
                    is AgentAction.Done -> {
                        snapshot.release()
                        finishWithSummary(sessionId, action.summary, stopReason = "done", runId = runId)
                        return
                    }

                    is AgentAction.SaveMemory -> {
                        snapshot.release()
                        settingsStore.addMemory(action.note)
                        val reply = localizedText(
                            command,
                            en = "Got it, I'll remember that.",
                            hi = "ठीक है, मैं ये याद रखूँगा।"
                        )
                        finishWithSummary(sessionId, reply, stopReason = "memory_saved", runId = runId)
                        return
                    }

                    is AgentAction.ForgetMemory -> {
                        snapshot.release()
                        val removed = settingsStore.forgetMemoryMatching(action.query)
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
                        snapshot.release()
                        runLogStore?.addEntry(runId, step, LogEntryKind.CONFIRM, "Asked: ${action.reason}")
                        settingsStore.appendMessage(sessionId, MessageRole.CONFIRM, action.reason)
                        if (currentSettings.ttsEnabled) {
                            voiceController.speak(action.reason)
                        }
                        val approved = awaitUserConfirmation(action.reason, action)
                        runLogStore?.addEntry(runId, step, LogEntryKind.CONFIRM, if (approved) "User approved" else "User declined")
                        if (!approved) {
                            finishWithSummary(sessionId, "Okay, cancelled.", stopReason = "user_declined_confirm", runId = runId)
                            return
                        }
                        history.add(
                            HistoryStep(
                                index = step,
                                actionSummary = "Confirmed",
                                result = "approved",
                                packageName = snapshot.packageName
                            )
                        )
                        consecutiveScrolls = 0
                        startBargeInIfEnabled(runId = runId)
                        delay(150L)
                        continue
                    }

                    else -> {
                        // Universal duplicate-action & toggle/cycle circuit breaker (independent of shifting node IDs!)
                        val sig = actionSignature(action, snapshot)
                        val semSig = semanticSignature(action, snapshot)
                        val sameExactCount = recentSignatures.takeLast(3).count { it == sig }
                        val sameSemanticCount = recentSemanticTargets.takeLast(4).count { it == semSig }

                        // Detect A -> B -> A oscillation (e.g. toggling back_0 <-> front_1 camera switch!)
                        val isOscillating = recentSemanticTargets.size >= 3 &&
                            semSig == recentSemanticTargets[recentSemanticTargets.size - 2] &&
                            recentSemanticTargets[recentSemanticTargets.size - 1] == recentSemanticTargets[recentSemanticTargets.size - 3]

                        val isCameraSwitchRepeat = semSig.contains("switch") &&
                            recentSemanticTargets.any { it.contains("switch") } &&
                            recentSemanticTargets.size >= 2 &&
                            recentSemanticTargets.last().contains("switch") &&
                            recentSemanticTargets[recentSemanticTargets.size - 2].contains("switch")

                        if (sameExactCount >= 2 || sameSemanticCount >= 2 || isOscillating || isCameraSwitchRepeat) {
                            val stopReason = when {
                                isCameraSwitchRepeat -> "loop_camera_switch"
                                isOscillating -> "loop_oscillation"
                                else -> "loop_duplicate_action"
                            }
                            runLogStore?.addEntry(
                                runId,
                                step,
                                LogEntryKind.INFO,
                                "Circuit breaker: $stopReason",
                                "sig=$sig semSig=$semSig exact=$sameExactCount sem=$sameSemanticCount"
                            )
                            snapshot.release()
                            val stuckMsg = if (hindiGoal) {
                                "मैं एक ही स्टेप दोहरा रहा था, इसलिए रुक गया। अब क्या करूँ?"
                            } else {
                                "I noticed I was repeating the same step, so I stopped. What should I try next?"
                            }
                            finishWithSummary(sessionId, stuckMsg, stopReason = stopReason, runId = runId)
                            return
                        }
                        if (sameExactCount == 1 || sameSemanticCount == 1 ||
                            (recentSemanticTargets.size >= 2 && semSig == recentSemanticTargets[recentSemanticTargets.size - 2])
                        ) {
                            repeatWarning = "STOP: You already toggled/clicked this recently. Verify the CURRENT screen state before acting — do NOT toggle back and forth! Pick a different element (like shutter/next/done)."
                        }
                        recentSignatures.add(sig)
                        recentSemanticTargets.add(semSig)

                        // Circuit breaker against blind scrolling loops
                        if (action is AgentAction.Scroll) {
                            consecutiveScrolls++
                            if (consecutiveScrolls >= 3) {
                                snapshot.release()
                                val msg = if (hindiGoal) {
                                    "यहाँ स्क्रॉल करने पर वह नहीं मिला।"
                                } else {
                                    "I couldn't spot that on this screen."
                                }
                                finishWithSummary(sessionId, msg, stopReason = "loop_scroll_limit", runId = runId)
                                return
                            }
                        } else {
                            consecutiveScrolls = 0
                        }

                        val sensitiveReason = if (currentSettings.confirmSensitive) {
                            detectSensitiveReason(action, snapshot)
                        } else {
                            null
                        }

                        if (sensitiveReason != null) {
                            bargeInMonitor.stop()
                            runLogStore?.addEntry(runId, step, LogEntryKind.CONFIRM, "Sensitive guard: $sensitiveReason")
                            settingsStore.appendMessage(sessionId, MessageRole.CONFIRM, sensitiveReason)
                            if (currentSettings.ttsEnabled) {
                                voiceController.speak(sensitiveReason)
                            }
                            val approved = awaitUserConfirmation(sensitiveReason, action)
                            runLogStore?.addEntry(runId, step, LogEntryKind.CONFIRM, if (approved) "User approved" else "User declined")
                            if (!approved) {
                                snapshot.release()
                                finishWithSummary(sessionId, "Okay, cancelled.", stopReason = "user_declined_confirm", runId = runId)
                                return
                            }
                            startBargeInIfEnabled(runId = runId)
                        }

                        val effectiveAction = if (action is AgentAction.Highlight) {
                            if (!currentSettings.screenGuidanceEnabled) {
                                snapshot.release()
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

                        val label = formatActionLabel(effectiveAction, snapshot)
                        AgentStateHolder.setActing(step, label)

                        val execStartMs = System.currentTimeMillis()
                        val result = try {
                            service.performAction(effectiveAction, snapshot)
                        } finally {
                            snapshot.release()
                        }
                        runLogStore?.addEntry(
                            runId,
                            step,
                            LogEntryKind.EXECUTION,
                            "${effectiveAction.javaClass.simpleName} success=${result.success} (${System.currentTimeMillis() - execStartMs}ms)",
                            result.detail
                        )

                        // Stop cleanly after opening, closing, or taking a screenshot when that was the full request
                        if (action is AgentAction.OpenApp && result.success && openOnlyGoal) {
                            finishWithSummary(sessionId, "Opened ${action.packageOrName}.", stopReason = "open_only_done", runId = runId)
                            return
                        }
                        if (action is AgentAction.OpenSetting && result.success && openOnlyGoal) {
                            finishWithSummary(sessionId, result.detail, stopReason = "open_only_done", runId = runId)
                            return
                        }
                        if (action is AgentAction.Highlight && result.success) {
                            val hlLabel = action.label.ifBlank { "right there" }
                            val reply = localizedText(
                                command,
                                en = "Highlighted it for you — $hlLabel.",
                                hi = "मैंने उसे हाईलाइट कर दिया है — $hlLabel।"
                            )
                            finishWithSummary(sessionId, reply, stopReason = "highlight_done", runId = runId)
                            return
                        }
                        if (action is AgentAction.TakeScreenshot && result.success) {
                            val reply = localizedText(command, en = "Done, took a screenshot.", hi = "हो गया, स्क्रीनशॉट ले लिया।")
                            finishWithSummary(sessionId, reply, stopReason = "screenshot_done", runId = runId)
                            return
                        }
                        if (action is AgentAction.CloseApp && result.success && isCloseOnlyGoal(command)) {
                            val closedName = result.detail.removePrefix("Closed").trim().ifBlank { action.packageOrName.ifBlank { "app" } }
                            val reply = if (result.detail.startsWith("Closed", ignoreCase = true)) {
                                localizedText(command, en = "Done, closed $closedName.", hi = "हो गया, $closedName बंद कर दिया।")
                            } else {
                                result.detail
                            }
                            finishWithSummary(sessionId, reply, stopReason = "close_only_done", runId = runId)
                            return
                        }

                        val historyEntry = HistoryStep(
                            index = step,
                            actionSummary = label,
                            result = result.detail,
                            packageName = snapshot.packageName
                        )
                        history.add(historyEntry)
                        AgentStateHolder.appendStep(historyEntry)
                        settingsStore.appendMessage(sessionId, MessageRole.ACTION, result.detail)

                        val waitMs = when (action) {
                            is AgentAction.OpenApp, is AgentAction.OpenSetting -> 700L
                            is AgentAction.Scroll -> 380L
                            is AgentAction.Back, is AgentAction.Home -> 320L
                            else -> 260L
                        }
                        delay(waitMs)
                    }
                }
            }

            finishWithSummary(sessionId, "I stopped after $MAX_AGENT_STEPS steps.", stopReason = "max_steps_reached", runId = runId)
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
        bargeInMonitor.start(duringPlayback = duringPlayback) {
            scope.launch {
                val st = AgentStateHolder.state.value
                runLogStore?.addEntry(
                    runId,
                    st.stepCount,
                    LogEntryKind.BARGE_IN,
                    "Voice activity triggered stop during ${st.status}"
                )
                stop(reason = "barge_in_interrupt")
                // Brief release pause so BargeInMonitor frees AudioRecord cleanly before SpeechRecognizer starts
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
            // Sync text reveal with actual audio playback start so voice and text start together!
            // NOTE: Do NOT run BargeInMonitor during playback — phone speaker output false-triggers it
            // and cuts replies off right at the start! Tap the orb anytime to interrupt cleanly.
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

    private suspend fun captureCleanScreenshotData(service: MiDiveAccessibilityService): MiDiveAccessibilityService.ScreenshotData? {
        AgentStateHolder.setCapturingScreen(true)
        delay(65L)
        return try {
            service.captureScreenshot()
        } finally {
            AgentStateHolder.setCapturingScreen(false)
        }
    }

    private fun finishRunLog(runId: String?, stopReason: String, finalReply: String) {
        if (runId == null) return
        runLogStore?.finishRun(runId, stopReason = stopReason, finalReply = finalReply)
        if (activeRunId == runId) {
            activeRunId = null
        }
    }

    private fun describeActionForLog(action: AgentAction, snapshot: ScreenSnapshot): String {
        val thoughtPart = if (action.thought.isNotBlank()) " thought=\"${action.thought}\"" else ""
        return when (action) {
            is AgentAction.ClickNode -> {
                val item = snapshot.itemForId(action.id)
                val target = if (item?.isPassword == true) SecretMasker.PASSWORD_MASK else item?.displayLabel().orEmpty()
                "click_node id=${action.id} target=\"$target\" xy=(${item?.centerX ?: -1},${item?.centerY ?: -1}) res=\"${item?.viewId.orEmpty()}\"$thoughtPart"
            }
            is AgentAction.Tap -> "tap x=${action.x} y=${action.y}$thoughtPart"
            is AgentAction.TypeText -> {
                val item = snapshot.itemForId(action.id)
                val masked = SecretMasker.maskActionText(action.text, isPassword = item?.isPassword == true)
                "type_text id=${action.id} text=\"$masked\" isPassword=${item?.isPassword == true}$thoughtPart"
            }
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
            is AgentAction.Done -> "done summary=\"${action.summary}\"$thoughtPart"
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

        // AUTO mode: capture only when screen is sparse/unlabeled or agent is stuck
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

    private fun isVisualScreenQuestion(command: String): Boolean {
        val lower = command.lowercase()
        val exact = listOf(
            "what's on my screen", "whats on my screen", "what is on my screen",
            "what's on screen", "whats on screen", "what is on screen",
            "what's on the screen", "what is on the screen",
            "describe this screen", "describe my screen", "describe the screen",
            "see my screen", "look at my screen", "check my screen", "view my screen",
            "read this screen", "read the screen", "read my screen", "analyze my screen",
            "what do you see", "what app is open", "which app is open",
            "स्क्रीन पर क्या है", "मेरी स्क्रीन देखो", "स्क्रीन पढ़ो"
        )
        if (exact.any { lower.contains(it) }) return true
        return Regex("\\b(?:my|this|the|current)\\s+screen\\b").containsMatchIn(lower) &&
            !Regex("\\b(?:screenshot|screen\\s*shot|brightness|lock|timeout|saver|wallpaper|rotate)\\b").containsMatchIn(lower)
    }

    private fun extractSpeakableChunk(buffer: StringBuilder, isFirstChunk: Boolean): String? {
        val s = buffer.toString()
        // Flush immediately on sentence terminator (. ! ? or Devanagari purna viram)
        val endIdx = s.indexOfFirst { it == '.' || it == '!' || it == '?' || it == '।' }
        if (endIdx >= 6) {
            val chunk = s.substring(0, endIdx + 1).trim()
            buffer.delete(0, endIdx + 1)
            return chunk.takeIf { it.isNotEmpty() }
        }
        // Flush first chunk sooner so audio starts fast without waiting for the entire reply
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

    /**
     * Inverts the old broken default:
     * Only send commands to the phone-control UI agent when the user actually asks
     * to control the device OR explicitly asks to search/google/browse.
     * Everything else (questions, explanations, advice, chat) answers directly!
     */
    private fun shouldAnswerConversationally(command: String): Boolean {
        val lower = command.trim().lowercase().trimEnd('?', '.', '!')
        if (lower.isEmpty()) return false

        // Visual guidance / drawing requests (circle, box/square, arrow, highlight, "where to click") -> phone agent!
        val isAnnotationRequest = Regex(
            "\\b(?:where\\s+(?:to|do\\s+i|should\\s+i|can\\s+i)\\s+(?:click|tap|press|find|go)|show\\s+me\\s+where|highlight|circle\\s+(?:it|that|the)|draw\\s+(?:a\\s+|an\\s+)?(?:circle|box|square|arrow|highlight)|point\\s+(?:an\\s+)?arrow|mark\\s+(?:it|that|the))\\b"
        ).containsMatchIn(lower) || lower.contains("कहाँ क्लिक") || lower.contains("कहां क्लिक") || lower.contains("हाईलाइट")
        if (isAnnotationRequest) return false

        // Explicit search requests DO go to the phone/browser agent
        val explicitSearch = Regex(
            "\\b(?:search(?:\\s+for|\\s+on)?|google|look\\s+up|browse|search\\s+karo|dhundo|khojo)\\b"
        ).containsMatchIn(lower)
        if (explicitSearch) return false

        // Questions that happen to mention phone terms (e.g. "what is bluetooth", "how to save battery")
        // should ALWAYS be answered conversationally, never searched in browser!
        val clearQuestion = Regex(
            "^(?:who|what|when|where|why|how|which|whose|whom|is|are|was|were|do|does|did|can|could|should|would|will|explain|define|describe|tell\\s+me|summarize|translate|calculate|convert|compare|suggest|recommend|give\\s+me|list|difference|meaning)\\b"
        ).containsMatchIn(lower) ||
            command.trim().endsWith("?") ||
            Regex("^(?:कौन|क्या|कब|कहाँ|क्यों|कैसे|बताओ|समझाओ)\\b").containsMatchIn(command.trim())
        if (clearQuestion && !Regex("^(?:open|launch|close|exit|turn\\s+on|turn\\s+off|toggle|enable|disable|call|dial|send|tap|click|press|scroll|swipe|type)\\b").containsMatchIn(lower)) {
            return true
        }

        // Phone control action verbs -> route to phone agent
        val phoneControlPatterns = listOf(
            "\\b(?:open|launch|start|close|exit|quit|kill)\\b",
            "\\b(?:scroll|swipe|tap|click|press|hold|long\\s+press|go\\s+back|go\\s+home|back|home)\\b",
            "\\b(?:type|enter|send\\s+message|send\\s+whatsapp|send\\s+sms|call|dial|ring|text\\s+to|message\\s+to)\\b",
            "\\b(?:turn\\s+on|turn\\s+off|switch\\s+on|switch\\s+off|toggle|enable|disable|mute|unmute|increase|decrease|set\\s+volume|set\\s+brightness|set\\s+alarm|set\\s+timer|play\\s+on|pause|resume|next\\s+song|previous\\s+song)\\b",
            "\\b(?:screenshot|take\\s+a?\\s*photo|take\\s+a?\\s*selfie|record\\s+a?\\s*video|uninstall|install)\\b",
            "\\b(?:on\\s+youtube|on\\s+whatsapp|on\\s+chrome|on\\s+instagram|on\\s+spotify|on\\s+maps|in\\s+settings)\\b"
        )
        if (phoneControlPatterns.any { Regex(it).containsMatchIn(lower) }) {
            return false
        }

        // Default: answer directly instead of blindly searching the browser!
        return true
    }

    private fun isScreenshotCommand(command: String): Boolean {
        val lower = command.trim().lowercase().trimEnd('.', '!', '?')
        val isQuestion = Regex("^(?:what|how|why|where|when|does|is|are)\\b").containsMatchIn(lower)
        if (isQuestion) return false
        val mentionsShot = lower.contains("screenshot") ||
            lower.contains("screen shot") ||
            lower.contains("screen capture") ||
            lower.contains("स्क्रीनशॉट")
        if (!mentionsShot) return false
        val actionHint = Regex("\\b(?:take|took|capture|grab|make|save|get|snap|can\\s+you|could\\s+you|please|lo|le)\\b")
            .containsMatchIn(lower) || lower == "screenshot" || lower == "screen shot"
        return actionHint || lower.contains("स्क्रीनशॉट")
    }

    private fun extractDirectCloseApp(command: String): String? {
        val cleaned = normalizeOpenCommand(command)
        val lower = cleaned.lowercase()
        if (lower.contains(" and ") || lower.contains(" then ") || lower.contains(" tab ")) {
            return null
        }

        val currentAppPatterns = listOf(
            "close this app", "close current app", "close the app", "close app",
            "exit this app", "exit app", "quit this app", "quit app",
            "इसे बंद करो", "ऐप बंद करो"
        )
        if (currentAppPatterns.any { lower == it }) {
            return ""
        }

        val engMatch = Regex("^(?:close|exit|quit|shut)\\s+(.{2,28})$", RegexOption.IGNORE_CASE)
            .matchEntire(cleaned)
        if (engMatch != null) {
            return engMatch.groupValues[1]
                .replace(TRAILING_APP_FILLERS, "")
                .trim()
                .takeIf { it.isNotEmpty() && !it.equals("door", true) && !it.equals("eyes", true) }
        }

        val hiMatch = Regex("^(.{2,28})\\s+(?:बंद\\s+करो)$", RegexOption.IGNORE_CASE)
            .matchEntire(cleaned)
        if (hiMatch != null) {
            return hiMatch.groupValues[1]
                .replace(TRAILING_APP_FILLERS, "")
                .trim()
                .takeIf { it.isNotEmpty() }
        }
        return null
    }

    private fun isCloseOnlyGoal(command: String): Boolean {
        val lower = normalizeOpenCommand(command).lowercase()
        return Regex("^(?:close|exit|quit|shut)\\s+").containsMatchIn(lower) ||
            Regex("(?:बंद\\s+करो)$").containsMatchIn(lower)
    }

    private fun tryHandleMemoryCommand(command: String): String? {
        val raw = command.trim().trimEnd('.', '!', '?')
        val lower = raw.lowercase()

        // 1. Reply language preference (remembered across restarts — English or Hindi only)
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

        if (lower in listOf("reset language", "auto language", "match my language")) {
            settingsStore.updateReplyLanguage(ReplyLanguage.AUTO)
            return "Okay, I'll match whatever language you use."
        }

        // 2. Clear / show memories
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

        // 3. Explicit "remember ..."
        val rememberMatch = Regex("^(?:please\\s+)?(?:remember\\s+that|remember|save\\s+to\\s+memory(?:\\s+that)?|याद\\s+रखना)\\s+(.{3,160})$", RegexOption.IGNORE_CASE)
            .matchEntire(raw)
        if (rememberMatch != null) {
            val note = rememberMatch.groupValues[1].trim()
            settingsStore.addMemory(note)
            return localizedText(command, en = "Got it, I'll remember that.", hi = "ठीक है, मैं इसे याद रखूँगा।")
        }

        // 4. Explicit "forget ..."
        val forgetMatch = Regex("^(?:please\\s+)?forget(?:\\s+about|\\s+that)?\\s+(.{2,80})$", RegexOption.IGNORE_CASE)
            .matchEntire(raw)
        if (forgetMatch != null) {
            val query = forgetMatch.groupValues[1].trim()
            val removed = settingsStore.forgetMemoryMatching(query)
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
            ReplyLanguage.AUTO -> if (isHindiText(command)) hi else en
        }
    }

    private fun isContinuePreviousCommand(command: String): Boolean {
        val lower = command.trim().lowercase().trimEnd('.', '!', '?')
        return lower in listOf(
            "continue", "go on", "keep going", "finish", "finish that", "finish talking",
            "resume", "repeat", "repeat that", "say that again", "what were you saying",
            "आगे बोलो", "जारी रखो", "पूरा करो", "फिर से बोलो"
        )
    }

    private fun isClearHighlightCommand(command: String): Boolean {
        val lower = command.trim().lowercase().trimEnd('.', '!', '?')
        return lower in listOf(
            "clear highlight", "remove highlight", "hide highlight",
            "clear circle", "remove circle", "clear arrow", "remove arrow",
            "clear box", "remove box", "clear drawing"
        )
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
            is AgentAction.TypeText -> "type:${action.text.lowercase()}"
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

    private fun actionSignature(action: AgentAction, snapshot: ScreenSnapshot): String {
        return when (action) {
            is AgentAction.ClickNode -> {
                val label = snapshot.itemForId(action.id)?.displayLabel().orEmpty().lowercase()
                "click:${action.id}:$label"
            }
            is AgentAction.Tap -> "tap:${action.x / 30}:${action.y / 30}"
            is AgentAction.TypeText -> "type:${action.id}:${action.text.lowercase()}"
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

    private fun isHindiText(text: String): Boolean {
        return text.any { it in '\u0900'..'\u097F' }
    }

    private fun extractDirectSetting(command: String): String? {
        val lower = normalizeOpenCommand(command).lowercase()
        if (lower.contains(" and ") || lower.contains(" then ") || lower.contains(" turn ") ||
            lower.contains(" toggle ") || lower.contains(" enable ") || lower.contains(" disable ") ||
            lower.contains(" switch ") || lower.contains(" band ") || lower.contains(" on ") ||
            lower.contains(" off ")
        ) {
            return null
        }

        val settingKeywords = listOf(
            "accessibility" to "accessibility",
            "wifi" to "wifi",
            "wi-fi" to "wifi",
            "bluetooth" to "bluetooth",
            "display" to "display",
            "brightness" to "display",
            "sound" to "sound",
            "volume" to "sound",
            "battery" to "battery",
            "storage" to "storage",
            "notifications" to "notifications",
            "notification" to "notifications",
            "location" to "location",
            "developer options" to "developer options",
            "developer" to "developer options",
            "about phone" to "about phone",
            "date and time" to "date and time",
            "language" to "language",
            "privacy" to "privacy",
            "security" to "security",
            "keyboard" to "keyboard",
            "airplane mode" to "airplane mode",
            "usage access" to "usage access",
            "apps" to "apps"
        )

        val hasOpenVerb = Regex("^(?:open|go to|show|launch|start)\\s+").containsMatchIn(lower)
        if (!hasOpenVerb) return null

        for ((kw, target) in settingKeywords) {
            if (Regex("\\b${Regex.escape(kw)}\\b").containsMatchIn(lower)) {
                return target
            }
        }
        return null
    }

    private fun isOpenOnlyGoal(command: String): Boolean {
        val lower = normalizeOpenCommand(command).lowercase()
        if (SECONDARY_ACTION_WORDS.any { Regex("\\b${Regex.escape(it)}\\b").containsMatchIn(lower) }) {
            return false
        }
        return Regex("^(?:open|launch|start|go to)\\s+").containsMatchIn(lower)
    }

    private fun extractDirectOpenApp(command: String): String? {
        val cleaned = normalizeOpenCommand(command)
        val lower = cleaned.lowercase()
        if (SECONDARY_ACTION_WORDS.any { Regex("\\b${Regex.escape(it)}\\b").containsMatchIn(lower) }) {
            return null
        }

        // Skip "<app> settings" so AI navigates into the app's own settings instead of just opening the app
        if (lower.contains("setting")) return null

        val engMatch = Regex("^(?:open|launch|start)\\s+(.{2,28})$", RegexOption.IGNORE_CASE)
            .matchEntire(cleaned)
        if (engMatch != null) {
            return engMatch.groupValues[1]
                .replace(TRAILING_APP_FILLERS, "")
                .trim()
                .takeIf { it.isNotEmpty() }
        }

        return null
    }

    private fun normalizeOpenCommand(raw: String): String {
        var s = raw.trim().trimEnd('.', '!', '?', ',')
        s = s.replace(LEADING_FILLERS, "").trim()
        s = s.replace(TRAILING_FILLERS, "").trim()
        s = s.replace(Regex("^(?:the|my)\\s+", RegexOption.IGNORE_CASE), "").trim()
        return s
    }

    fun stop(reason: String = "user_stop") {
        bargeInMonitor.stop()
        val runToClose = activeRunId
        activeRunId = null
        activeJob?.cancel()
        activeJob = null
        voiceController.stopSpeaking()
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
        val label = when (action) {
            is AgentAction.ClickNode -> {
                snapshot.itemForId(action.id)?.let { "${it.text} ${it.description} ${it.viewId}" }
            }
            else -> null
        } ?: return null

        val lower = label.lowercase()
        val match = SENSITIVE_KEYWORDS.firstOrNull { kw ->
            Regex("\\b${Regex.escape(kw)}\\b").containsMatchIn(lower)
        } ?: return null

        val display = snapshot.itemForId((action as AgentAction.ClickNode).id)
            ?.displayLabel()
            ?.take(28)
            .orEmpty()
        return if (display.isNotBlank()) "Confirm tap: $display?" else "Confirm $match?"
    }

    private fun formatActionLabel(
        action: AgentAction,
        snapshot: ScreenSnapshot
    ): String {
        return when (action) {
            is AgentAction.Tap -> "Tap screen"
            is AgentAction.ClickNode -> {
                val target = snapshot.itemForId(action.id)?.displayLabel() ?: "button"
                "Tap $target"
            }
            is AgentAction.TypeText -> {
                val item = snapshot.itemForId(action.id)
                if (item?.isPassword == true) "Type password"
                else "Type \"${action.text.take(18)}\""
            }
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
        private val LEADING_FILLERS = Regex(
            "^(?:please|hey|ok|okay|hi|hello|can you|could you|would you|just|kindly|please can you)\\s+",
            RegexOption.IGNORE_CASE
        )
        private val TRAILING_FILLERS = Regex(
            "\\s+(?:please|for me|now|right now|karo)$",
            RegexOption.IGNORE_CASE
        )
        private val TRAILING_APP_FILLERS = Regex(
            "\\s+(?:app|application)$",
            RegexOption.IGNORE_CASE
        )
        private val SECONDARY_ACTION_WORDS = listOf(
            "and", "then", "search", "find", "send", "type", "play", "message",
            "call", "click", "tap", "take", "photo", "picture", "selfie", "video",
            "record", "turn", "set", "check", "scroll", "delete", "buy", "order",
            "post", "reply", "write", "aur", "phir", "bhejo", "kheecho", "lagao"
        )
        private val SENSITIVE_KEYWORDS = listOf(
            "pay", "purchase", "buy now", "place order", "confirm order",
            "checkout", "transfer", "send", "delete", "remove", "uninstall"
        )
    }
}
