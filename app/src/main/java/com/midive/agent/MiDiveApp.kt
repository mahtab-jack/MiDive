package com.midive.agent

import android.app.Application
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.midive.agent.agent.AgentOrchestrator
import com.midive.agent.agent.AgentStateHolder
import com.midive.agent.data.SettingsStore
import com.midive.agent.data.TaskStore
import com.midive.agent.debug.RunLogStore
import com.midive.agent.overlay.VoiceCaptureActivity
import com.midive.agent.util.PermissionHelper
import com.midive.agent.voice.VoiceController

class MiDiveApp : Application() {

    lateinit var settingsStore: SettingsStore
        private set

    lateinit var runLogStore: RunLogStore
        private set

    lateinit var taskStore: TaskStore
        private set

    lateinit var voiceController: VoiceController
        private set

    lateinit var orchestrator: AgentOrchestrator
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private var autoListenRunnable: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        settingsStore = SettingsStore(this)
        runLogStore = RunLogStore(this) {
            settingsStore.settings.value.providers.map { it.apiKey }
        }
        taskStore = TaskStore(this)
        voiceController = VoiceController(this, settingsStore)
        orchestrator = AgentOrchestrator(
            settingsStore = settingsStore,
            voiceController = voiceController,
            runLogStore = runLogStore,
            taskStore = taskStore,
            appContext = this
        )
        orchestrator.hasMicrophoneCheck = { PermissionHelper.hasMicrophone(this) }
        orchestrator.onVoiceInterrupt = {
            triggerListeningNow(inputSource = "barge_in_voice")
        }

        orchestrator.onContinueListening = {
            cancelPendingAutoListen()
            val runnable = Runnable {
                if (!settingsStore.settings.value.keepListening) {
                    AgentStateHolder.setIdle()
                    return@Runnable
                }
                triggerListeningNow(inputSource = "auto_listen")
            }
            autoListenRunnable = runnable
            // Wait 580ms so MediaPlayer releases audio focus cleanly and speaker echo fades before reopening mic
            mainHandler.postDelayed(runnable, 580L)
        }
    }

    private fun triggerListeningNow(inputSource: String = "auto_listen") {
        if (!PermissionHelper.hasMicrophone(this)) {
            AgentStateHolder.setIdle()
            return
        }
        if (AgentStateHolder.state.value.isRunning || AgentStateHolder.state.value.isListening) {
            return
        }

        if (AgentStateHolder.state.value.isAppInForeground) {
            orchestrator.prewarm()
            voiceController.startListening(
                onResult = { transcript -> orchestrator.startCommand(transcript, inputSource = inputSource) },
                onError = { msg ->
                    if (msg == "No speech heard" || msg == "Timed out") {
                        AgentStateHolder.setIdle()
                    } else {
                        AgentStateHolder.setError(msg)
                    }
                }
            )
        } else if (settingsStore.settings.value.overlayEnabled && PermissionHelper.hasOverlay(this)) {
            runCatching {
                val intent = Intent(this, VoiceCaptureActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                startActivity(intent)
            }.onFailure {
                AgentStateHolder.setIdle()
            }
        } else {
            AgentStateHolder.setIdle()
        }
    }

    fun cancelPendingAutoListen() {
        autoListenRunnable?.let { mainHandler.removeCallbacks(it) }
        autoListenRunnable = null
    }
}
