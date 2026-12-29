package com.midive.agent

import android.app.Application
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.midive.agent.agent.AgentOrchestrator
import com.midive.agent.agent.AgentStateHolder
import com.midive.agent.data.SettingsStore
import com.midive.agent.overlay.VoiceCaptureActivity
import com.midive.agent.util.PermissionHelper
import com.midive.agent.voice.VoiceController

class MiDiveApp : Application() {

    lateinit var settingsStore: SettingsStore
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
        voiceController = VoiceController(this, settingsStore)
        orchestrator = AgentOrchestrator(settingsStore, voiceController)
        orchestrator.hasMicrophoneCheck = { PermissionHelper.hasMicrophone(this) }
        orchestrator.onVoiceInterrupt = {
            triggerListeningNow()
        }

        orchestrator.onContinueListening = {
            cancelPendingAutoListen()
            val runnable = Runnable {
                if (!settingsStore.settings.value.keepListening) {
                    AgentStateHolder.setIdle()
                    return@Runnable
                }
                triggerListeningNow()
            }
            autoListenRunnable = runnable
            // Wait 580ms so MediaPlayer releases audio focus cleanly and speaker echo fades before reopening mic
            mainHandler.postDelayed(runnable, 580L)
        }
    }

    private fun triggerListeningNow() {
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
                onResult = { transcript -> orchestrator.startCommand(transcript) },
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
