package com.midive.agent

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.midive.agent.agent.AgentStateHolder
import com.midive.agent.overlay.AgentOverlayService
import com.midive.agent.ui.DebugLogScreen
import com.midive.agent.ui.HomeScreen
import com.midive.agent.ui.PermissionsScreen
import com.midive.agent.ui.SettingsScreen
import com.midive.agent.ui.theme.MiDiveTheme
import com.midive.agent.util.PermissionHelper

private enum class AppRoute {
    HOME,
    PERMISSIONS,
    SETTINGS,
    DEBUG_LOG
}

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val app = application as MiDiveApp

        setContent {
            MiDiveTheme {
                val context = LocalContext.current
                val lifecycleOwner = LocalLifecycleOwner.current

                val agentState by AgentStateHolder.state.collectAsState()
                val settings by app.settingsStore.settings.collectAsState()
                val sessions by app.settingsStore.sessions.collectAsState()
                val debugRuns by app.runLogStore.runs.collectAsState()
                val activeTask by app.taskStore.activeTask.collectAsState()
                val activeSessionId by app.settingsStore.activeSessionId.collectAsState()
                val activeSession = remember(sessions, activeSessionId) {
                    sessions.firstOrNull { it.id == activeSessionId }
                }

                var route by remember { mutableStateOf(AppRoute.HOME) }
                var permissions by remember {
                    mutableStateOf(PermissionHelper.checkAll(context))
                }

                // System back steps back through sub-screens instead of closing the app
                BackHandler(enabled = route != AppRoute.HOME) {
                    route = if (route == AppRoute.DEBUG_LOG) AppRoute.SETTINGS else AppRoute.HOME
                }

                val micLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) {
                    permissions = PermissionHelper.checkAll(context)
                }

                val notifLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) {
                    permissions = PermissionHelper.checkAll(context)
                }

                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        when (event) {
                            Lifecycle.Event.ON_START -> AgentStateHolder.setAppInForeground(true)
                            Lifecycle.Event.ON_STOP -> AgentStateHolder.setAppInForeground(false)
                            Lifecycle.Event.ON_RESUME -> {
                                AgentStateHolder.setAppInForeground(true)
                                val updated = PermissionHelper.checkAll(context)
                                permissions = updated
                                AgentStateHolder.setAccessibilityConnected(updated.accessibility)
                            }
                            else -> Unit
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose {
                        AgentStateHolder.setAppInForeground(false)
                        lifecycleOwner.lifecycle.removeObserver(observer)
                    }
                }

                LaunchedEffect(settings.overlayEnabled, permissions.overlay) {
                    if (settings.overlayEnabled && permissions.overlay) {
                        AgentOverlayService.start(context)
                    } else if (!settings.overlayEnabled) {
                        AgentOverlayService.stop(context)
                    }
                }

                val onMicTap: () -> Unit = {
                    app.cancelPendingAutoListen()
                    when {
                        agentState.isListening -> {
                            app.voiceController.stopListening()
                            AgentStateHolder.setIdle()
                        }
                        else -> {
                            if (agentState.isSpeaking) {
                                app.voiceController.stopSpeaking()
                            }
                            if (agentState.isRunning) {
                                // Pause current run without erasing the persisted task so voice can correct, answer, or stop
                                app.orchestrator.stop(reason = "user_pause_for_voice", cancelTask = false)
                            }
                            if (!permissions.microphone) {
                                micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            } else {
                                app.orchestrator.prewarm()
                                app.voiceController.startListening(
                                    onResult = { transcript -> app.orchestrator.startCommand(transcript, inputSource = "voice") },
                                    onError = { msg ->
                                        if (msg == "No speech heard" || msg == "Timed out") {
                                            AgentStateHolder.setIdle()
                                        } else {
                                            AgentStateHolder.setError(msg)
                                        }
                                    }
                                )
                            }
                        }
                    }
                }

                AnimatedContent(
                    targetState = route,
                    transitionSpec = {
                        val forward = targetState.ordinal >= initialState.ordinal
                        if (forward) {
                            (fadeIn(tween(200)) + slideInHorizontally(tween(200)) { it / 14 }) togetherWith
                                (fadeOut(tween(150)) + slideOutHorizontally(tween(150)) { -it / 18 })
                        } else {
                            (fadeIn(tween(200)) + slideInHorizontally(tween(200)) { -it / 14 }) togetherWith
                                (fadeOut(tween(150)) + slideOutHorizontally(tween(150)) { it / 18 })
                        }
                    },
                    label = "routeTransition"
                ) { activeRoute ->
                    when (activeRoute) {
                        AppRoute.HOME -> {
                            HomeScreen(
                                assistantName = settings.displayAssistantName,
                                state = agentState,
                                permissions = permissions,
                                activeProvider = settings.activeProvider,
                                sessions = sessions,
                                activeSession = activeSession,
                                activeTask = activeTask,
                                onMicTap = onMicTap,
                                onRunCommand = { cmd -> app.orchestrator.startCommand(cmd, inputSource = "text") },
                                onResumeTask = { app.orchestrator.resumeActiveTask(inputSource = "home_resume") },
                                onDismissTask = { app.orchestrator.dismissActiveTask() },
                                onNewSession = {
                                    app.orchestrator.stop(reason = "new_session", cancelTask = true)
                                    app.settingsStore.startNewSession()
                                    AgentStateHolder.setIdle()
                                },
                                onOpenSession = { id -> app.settingsStore.openSession(id) },
                                onDeleteSession = { id -> app.settingsStore.deleteSession(id) },
                                onClearSessions = { app.settingsStore.clearAllSessions() },
                                onOpenPermissions = { route = AppRoute.PERMISSIONS },
                                onOpenSettings = { route = AppRoute.SETTINGS }
                            )
                        }

                        AppRoute.PERMISSIONS -> {
                            PermissionsScreen(
                                permissions = permissions,
                                onBack = { route = AppRoute.HOME },
                                onRequestMic = {
                                    if (!permissions.microphone) {
                                        micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                    } else {
                                        PermissionHelper.openAppDetailsSettings(context)
                                    }
                                },
                                onOpenAccessibility = { PermissionHelper.openAccessibilitySettings(context) },
                                onOpenOverlay = { PermissionHelper.openOverlaySettings(context) },
                                onRequestNotifications = {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                        !permissions.notifications
                                    ) {
                                        notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    } else {
                                        PermissionHelper.openAppDetailsSettings(context)
                                    }
                                },
                                onOpenBattery = { PermissionHelper.openBatteryOptimizationSettings(context) },
                                onOpenNotificationAccess = { PermissionHelper.openNotificationListenerSettings(context) },
                                onOpenWriteSettings = { PermissionHelper.openWriteSettings(context) }
                            )
                        }

                        AppRoute.SETTINGS -> {
                            val systemVoices = remember(activeRoute) {
                                app.voiceController.availableSystemVoices()
                            }
                            val voiceStatus by app.voiceController.activeVoiceStatus.collectAsState()
                            val localWhisperDownloaded by app.voiceController.localWhisperDownloadedIds.collectAsState()
                            val localWhisperProgress by app.voiceController.localWhisperDownloadProgress.collectAsState()
                            val localWhisperError by app.voiceController.localWhisperLastError.collectAsState()
                            SettingsScreen(
                                settings = settings,
                                permissions = permissions,
                                systemVoices = systemVoices,
                                activeVoiceStatus = voiceStatus,
                                debugLogCount = debugRuns.size,
                                localWhisperDownloadedIds = localWhisperDownloaded,
                                localWhisperProgress = localWhisperProgress,
                                localWhisperError = localWhisperError,
                                onBack = { route = AppRoute.HOME },
                                onOpenPermissions = { route = AppRoute.PERMISSIONS },
                                onOpenDebugLog = { route = AppRoute.DEBUG_LOG },
                                onAssistantNameChange = { app.settingsStore.updateAssistantName(it) },
                                onSetDefaultProvider = { app.settingsStore.setDefaultProvider(it) },
                                onSelectModel = { pid, model ->
                                    app.settingsStore.selectProviderModel(pid, model)
                                },
                                onSaveProvider = { provider, makeDefault ->
                                    app.settingsStore.upsertProvider(provider, makeDefault)
                                },
                                onDeleteProvider = { app.settingsStore.deleteProvider(it) },
                                onConfirmSensitiveChange = {
                                    app.settingsStore.updateConfirmSensitive(it)
                                },
                                onTtsChange = { app.settingsStore.updateTtsEnabled(it) },
                                onVoiceEngineChange = { app.settingsStore.updateVoiceEngine(it) },
                                onEdgeVoiceChange = { app.settingsStore.updateEdgeVoice(it) },
                                onGroqVoiceChange = { app.settingsStore.updateGroqVoice(it) },
                                onGeminiVoiceChange = { app.settingsStore.updateGeminiVoice(it) },
                                onSystemVoiceChange = { app.settingsStore.updateSystemVoice(it) },
                                onVoiceLanguageChange = { app.settingsStore.updateVoiceLanguage(it) },
                                onReplyLanguageChange = { app.settingsStore.updateReplyLanguage(it) },
                                onAddMemory = { app.settingsStore.addMemory(it) },
                                onDeleteMemory = { app.settingsStore.deleteMemory(it) },
                                onClearMemories = { app.settingsStore.clearMemories() },
                                onSpeechEngineChange = { app.settingsStore.updateSpeechEngine(it) },
                                onLocalWhisperModelChange = { app.settingsStore.updateLocalWhisperModel(it) },
                                onDownloadLocalWhisper = { app.voiceController.downloadLocalWhisperModel(it) },
                                onDeleteLocalWhisper = { app.voiceController.deleteLocalWhisperModel(it) },
                                onDownloadLanguagePack = {
                                    app.voiceController.openLanguageDownloadSettings()
                                },
                                onShowListeningPillChange = {
                                    app.settingsStore.updateShowListeningPill(it)
                                },
                                onShowCursorChange = {
                                    app.settingsStore.updateShowCursor(it)
                                },
                                onScreenGuidanceChange = {
                                    app.settingsStore.updateScreenGuidanceEnabled(it)
                                },
                                onHighlightStyleChange = {
                                    app.settingsStore.updateHighlightStyle(it)
                                },
                                onKeepListeningChange = {
                                    app.settingsStore.updateKeepListening(it)
                                },
                                onVoiceBargeInChange = {
                                    app.settingsStore.updateVoiceBargeIn(it)
                                },
                                onVisionModeChange = {
                                    app.settingsStore.updateVisionMode(it)
                                },
                                onMaxStepBudgetChange = {
                                    app.settingsStore.updateMaxStepBudget(it)
                                },
                                onPreviewVoice = {
                                    app.voiceController.previewVoice(
                                        engine = settings.voiceEngine,
                                        edgeVoiceId = settings.edgeVoiceId,
                                        groqVoiceId = settings.groqVoiceId,
                                        geminiVoiceId = settings.geminiVoiceId,
                                        systemVoiceName = settings.systemVoiceName
                                    )
                                },
                                onOverlayChange = { desired ->
                                    if (desired && !permissions.overlay) {
                                        PermissionHelper.openOverlaySettings(context)
                                    } else {
                                        app.settingsStore.updateOverlayEnabled(desired)
                                        if (desired) AgentOverlayService.start(context)
                                        else AgentOverlayService.stop(context)
                                    }
                                }
                            )
                        }

                        AppRoute.DEBUG_LOG -> {
                            DebugLogScreen(
                                runs = debugRuns,
                                onBack = { route = AppRoute.SETTINGS },
                                onExportJson = { runId -> app.runLogStore.exportJson(runId) },
                                onExportText = { runId -> app.runLogStore.exportText(runId) },
                                onDeleteRun = { runId -> app.runLogStore.deleteRun(runId) },
                                onClearAll = { app.runLogStore.clearAll() }
                            )
                        }
                    }
                }
            }
        }
    }
}
