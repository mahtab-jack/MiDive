package com.midive.agent.agent

import com.midive.agent.data.AgentStatus
import com.midive.agent.data.ConfirmRequest
import com.midive.agent.data.CursorEvent
import com.midive.agent.data.HighlightEvent
import com.midive.agent.data.HistoryStep
import com.midive.agent.data.MAX_AGENT_STEPS
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class AgentUiState(
    val status: AgentStatus = AgentStatus.IDLE,
    val currentCommand: String = "",
    val partialTranscript: String = "",
    val rmsLevel: Float = 0f,
    val stepCount: Int = 0,
    val maxSteps: Int = MAX_AGENT_STEPS,
    val lastActionLabel: String = "",
    val heardText: String = "",
    val summary: String = "",
    val error: String = "",
    val isSpeaking: Boolean = false,
    val steps: List<HistoryStep> = emptyList(),
    val confirmRequest: ConfirmRequest? = null,
    val isAccessibilityConnected: Boolean = false,
    val isOverlayRunning: Boolean = false,
    val isAppInForeground: Boolean = false,
    val isCapturingScreen: Boolean = false
) {
    val isRunning: Boolean
        get() = status == AgentStatus.THINKING ||
            status == AgentStatus.ACTING ||
            status == AgentStatus.AWAITING_CONFIRM

    val isListening: Boolean
        get() = status == AgentStatus.LISTENING
}

object AgentStateHolder {
    private val _state = MutableStateFlow(AgentUiState())
    val state: StateFlow<AgentUiState> = _state.asStateFlow()

    private val _cursorEvent = MutableStateFlow<CursorEvent?>(null)
    val cursorEvent: StateFlow<CursorEvent?> = _cursorEvent.asStateFlow()

    private val _highlightEvent = MutableStateFlow<HighlightEvent?>(null)
    val highlightEvent: StateFlow<HighlightEvent?> = _highlightEvent.asStateFlow()

    fun emitCursorTap(x: Float, y: Float) {
        _cursorEvent.value = CursorEvent(x = x, y = y, isSwipe = false)
    }

    fun emitCursorSwipe(x1: Float, y1: Float, x2: Float, y2: Float) {
        _cursorEvent.value = CursorEvent(x = x1, y = y1, endX = x2, endY = y2, isSwipe = true)
    }

    fun emitHighlight(event: HighlightEvent) {
        _highlightEvent.value = event
    }

    fun clearHighlight() {
        _highlightEvent.value = null
    }

    fun setHeard(text: String) {
        _state.update {
            it.copy(
                partialTranscript = text,
                heardText = text,
                currentCommand = text
            )
        }
    }

    fun setAccessibilityConnected(connected: Boolean) {
        _state.update { it.copy(isAccessibilityConnected = connected) }
    }

    fun setOverlayRunning(running: Boolean) {
        _state.update { it.copy(isOverlayRunning = running) }
    }

    fun setAppInForeground(inForeground: Boolean) {
        _state.update { it.copy(isAppInForeground = inForeground) }
    }

    fun setCapturingScreen(capturing: Boolean) {
        _state.update { it.copy(isCapturingScreen = capturing) }
    }

    fun updateLiveReply(text: String) {
        _state.update {
            it.copy(
                summary = text,
                status = if (it.isSpeaking) AgentStatus.SPEAKING else AgentStatus.DONE
            )
        }
    }

    fun setListening(partial: String = "", rms: Float = 0f) {
        _state.update {
            it.copy(
                status = AgentStatus.LISTENING,
                partialTranscript = partial,
                rmsLevel = rms,
                error = "",
                summary = "",
                isSpeaking = false,
                confirmRequest = null
            )
        }
    }

    fun updateTranscript(partial: String, rms: Float) {
        _state.update {
            it.copy(
                partialTranscript = partial,
                rmsLevel = rms
            )
        }
    }

    fun beginRun(command: String) {
        _state.update {
            it.copy(
                status = AgentStatus.THINKING,
                currentCommand = command,
                heardText = command,
                partialTranscript = "",
                rmsLevel = 0f,
                stepCount = 0,
                lastActionLabel = "",
                summary = "",
                error = "",
                isSpeaking = false,
                steps = emptyList(),
                confirmRequest = null
            )
        }
    }

    fun setThinking(step: Int) {
        _state.update {
            it.copy(
                status = AgentStatus.THINKING,
                stepCount = step,
                confirmRequest = null
            )
        }
    }

    fun setActing(step: Int, actionLabel: String) {
        _state.update {
            it.copy(
                status = AgentStatus.ACTING,
                stepCount = step,
                lastActionLabel = actionLabel,
                confirmRequest = null
            )
        }
    }

    fun setSpeaking(speaking: Boolean) {
        _state.update { current ->
            val nextStatus = when {
                speaking && (current.status == AgentStatus.DONE || current.status == AgentStatus.IDLE) ->
                    AgentStatus.SPEAKING
                !speaking && current.status == AgentStatus.SPEAKING ->
                    if (current.summary.isNotBlank()) AgentStatus.DONE else AgentStatus.IDLE
                else -> current.status
            }
            current.copy(isSpeaking = speaking, status = nextStatus)
        }
    }

    fun appendStep(step: HistoryStep) {
        _state.update { it.copy(steps = it.steps + step) }
    }

    fun setConfirmRequest(request: ConfirmRequest?) {
        _state.update {
            it.copy(
                status = if (request != null) AgentStatus.AWAITING_CONFIRM else it.status,
                confirmRequest = request
            )
        }
    }

    fun setDone(summary: String) {
        _state.update {
            it.copy(
                status = if (it.isSpeaking) AgentStatus.SPEAKING else AgentStatus.DONE,
                summary = summary,
                error = "",
                rmsLevel = 0f,
                confirmRequest = null
            )
        }
    }

    fun setError(message: String) {
        _state.update {
            it.copy(
                status = AgentStatus.ERROR,
                error = message,
                rmsLevel = 0f,
                confirmRequest = null
            )
        }
    }

    fun setIdle() {
        _state.update {
            it.copy(
                status = AgentStatus.IDLE,
                partialTranscript = "",
                rmsLevel = 0f,
                error = "",
                isSpeaking = false,
                confirmRequest = null
            )
        }
    }
}
