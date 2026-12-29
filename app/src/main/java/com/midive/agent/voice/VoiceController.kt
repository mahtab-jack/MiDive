package com.midive.agent.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.midive.agent.agent.AgentStateHolder
import com.midive.agent.data.ProviderConfig
import com.midive.agent.data.ProviderKind
import com.midive.agent.data.SettingsStore
import com.midive.agent.data.SpeechEngine
import com.midive.agent.data.VOICE_LANGUAGE_PRESETS
import com.midive.agent.data.VoiceEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.util.Locale

class VoiceController(
    context: Context,
    private val settingsStore: SettingsStore
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val edgeTts = EdgeTtsClient(appContext)
    private val groqTts = GroqTtsClient(appContext)
    private val geminiTts = GeminiTtsClient(appContext)
    private val whisperStt = WhisperSttClient()
    private val whisperLocal = WhisperLocalClient(appContext)

    val localWhisperDownloadedIds = whisperLocal.downloadedIds
    val localWhisperDownloadProgress = whisperLocal.downloadProgress
    val localWhisperLastError = whisperLocal.lastError

    fun downloadLocalWhisperModel(modelId: String) {
        scope.launch { whisperLocal.downloadModel(modelId) }
    }

    fun deleteLocalWhisperModel(modelId: String) {
        whisperLocal.deleteModel(modelId)
    }

    private val _activeVoiceStatus = kotlinx.coroutines.flow.MutableStateFlow("")
    val activeVoiceStatus: kotlinx.coroutines.flow.StateFlow<String> = _activeVoiceStatus

    private sealed interface PreparedAudio {
        data class EdgeMp3(val bytes: ByteArray, val voiceId: String, val note: String = "") : PreparedAudio
        data class GroqWav(val bytes: ByteArray, val voiceId: String) : PreparedAudio
        data class GeminiWav(val bytes: ByteArray, val voiceId: String) : PreparedAudio
        data class SystemVoice(val isHindi: Boolean) : PreparedAudio
    }

    private class QueuedSpeech(
        val text: String,
        val isHindi: Boolean,
        val deferred: Deferred<PreparedAudio>,
        val onStarted: (() -> Unit)?
    )

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var isListeningActive = false
    private var speakJob: Job? = null
    private var whisperJob: Job? = null
    private var lastRmsEmitMs = 0L
    private val speechQueue = ArrayDeque<QueuedSpeech>()
    private var queueActive = false
    private var queueEndCallback: (() -> Unit)? = null
    private var queueFinishedFlag = false

    private var onFinalResult: ((String) -> Unit)? = null
    private var onErrorResult: ((String) -> Unit)? = null
    private var onSystemTtsStart: (() -> Unit)? = null
    private var onSystemTtsDone: (() -> Unit)? = null

    private val cachedAppNames: List<String> by lazy {
        runCatching {
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            appContext.packageManager.queryIntentActivities(mainIntent, 0)
                .map { it.loadLabel(appContext.packageManager).toString().trim() }
                .filter { it.length in 2..22 }
                .distinct()
                .take(40)
        }.getOrDefault(emptyList())
    }

    init {
        initTts()
    }

    private fun initTts() {
        runCatching {
            tts = TextToSpeech(appContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts?.language = Locale.getDefault()
                    tts?.setSpeechRate(1.06f)
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            AgentStateHolder.setSpeaking(true)
                            val cb = onSystemTtsStart
                            onSystemTtsStart = null
                            cb?.let { mainHandler.post(it) }
                        }

                        override fun onDone(utteranceId: String?) {
                            AgentStateHolder.setSpeaking(false)
                            val cb = onSystemTtsDone
                            onSystemTtsDone = null
                            cb?.let { mainHandler.post(it) }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            AgentStateHolder.setSpeaking(false)
                            val cb = onSystemTtsDone
                            onSystemTtsDone = null
                            cb?.let { mainHandler.post(it) }
                        }
                    })
                    ttsReady = true
                }
            }
        }
    }

    fun availableSystemVoices(): List<String> {
        if (!ttsReady) return emptyList()
        return runCatching {
            tts?.voices
                ?.filter { it.locale.language == Locale.getDefault().language || it.locale.language == "en" || it.locale.language == "hi" }
                ?.sortedWith(compareBy({ it.locale.displayName }, { it.name }))
                ?.map { it.name }
                ?.take(20)
                .orEmpty()
        }.getOrDefault(emptyList())
    }

    fun startListening(
        onResult: (String) -> Unit,
        onError: (String) -> Unit,
        retryOnBusy: Boolean = true
    ) {
        mainHandler.post {
            stopSpeaking()
            stopWhisperOnly()

            val settings = settingsStore.settings.value
            val geminiKey = settings.providers
                .firstOrNull { it.kind == ProviderKind.GEMINI && it.hasKey }
                ?.apiKey
                .orEmpty()
            val whisperTarget = resolveWhisperProvider(settings.speechEngine, settings.providers)

            when (settings.speechEngine) {
                SpeechEngine.LOCAL_WHISPER -> {
                    val readyId = whisperLocal.anyReadyModelId(settings.localWhisperModelId)
                    if (readyId != null) {
                        startLocalWhisperListening(readyId, settings.voiceLanguageTag, onResult, onError)
                    } else {
                        onError("Download a whisper.cpp model in Settings")
                    }
                }
                SpeechEngine.GEMINI_TRANSCRIBE -> {
                    if (geminiKey.isNotBlank()) {
                        startGeminiListening(geminiKey, settings.voiceLanguageTag, null, onResult, onError)
                    } else {
                        onError("Add Gemini API key in Settings")
                    }
                }
                SpeechEngine.GROQ_WHISPER -> {
                    if (whisperTarget != null) {
                        startWhisperListening(whisperTarget, settings.voiceLanguageTag, onResult, onError)
                    } else {
                        onError("Add Groq API key in Settings")
                    }
                }
                SpeechEngine.GOOGLE_SPEECH -> {
                    startGoogleSpeechListening(onResult, onError, retryOnBusy)
                }
                SpeechEngine.AUTO -> {
                    val readyLocal = whisperLocal.anyReadyModelId(settings.localWhisperModelId)
                    when {
                        readyLocal != null ->
                            startLocalWhisperListening(readyLocal, settings.voiceLanguageTag, onResult, onError)
                        geminiKey.isNotBlank() ->
                            startGeminiListening(geminiKey, settings.voiceLanguageTag, whisperTarget, onResult, onError)
                        whisperTarget != null ->
                            startWhisperListening(whisperTarget, settings.voiceLanguageTag, onResult, onError)
                        else ->
                            startGoogleSpeechListening(onResult, onError, retryOnBusy)
                    }
                }
            }
        }
    }

    private fun startLocalWhisperListening(
        modelId: String,
        languageTag: String,
        onResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        destroyRecognizer()
        val hint = when {
            languageTag.startsWith("hi", ignoreCase = true) ->
                "कैमरा खोलो, सेटिंग खोलो, यूट्यूब खोलो, टॉर्च जलाओ, स्क्रीनशॉट लो, बंद करो, आवाज़ बढ़ाओ।"
            languageTag == "hinglish" || languageTag == "auto" ->
                "EN+HI+Hinglish: Open YouTube, YouTube kholo, torch jalao, flashlight on karo, Discord band karo, volume badhao, battery kitni hai, screenshot lo, कैमरा खोलो, यूट्यूब पर लोफ़ी चलाओ, ${cachedAppNames.take(10).joinToString(", ")}"
            else -> cachedAppNames.take(15).joinToString(", ").let { apps ->
                if (apps.isNotBlank()) "Open, close, screenshot, flashlight, volume, $apps." else "Open, close, screenshot, Discord, Camera, Settings."
            }
        }

        whisperJob = scope.launch {
            isListeningActive = true
            AgentStateHolder.setListening(partial = "", rms = 0f)

            val pcmRes = whisperStt.recordPcm16k(
                onReady = { AgentStateHolder.setListening(partial = "", rms = 0f) },
                onRms = { level -> AgentStateHolder.updateTranscript(partial = "", rms = level) },
                onTranscribing = { AgentStateHolder.setThinking(0) }
            )

            val res = pcmRes.fold(
                onSuccess = { pcm -> whisperLocal.transcribePcm(modelId, pcm, languageTag, hint) },
                onFailure = { Result.failure(it) }
            )

            isListeningActive = false
            res.onSuccess { text ->
                AgentStateHolder.setHeard(text)
                onResult(text)
            }.onFailure { err ->
                if (err is WhisperSttClient.NoSpeechException) {
                    onError("No speech heard")
                } else {
                    startGoogleSpeechListening(onResult, onError, retryOnBusy = false, compatMode = true)
                }
            }
        }
    }

    private fun startGeminiListening(
        apiKey: String,
        languageTag: String,
        whisperFallback: Triple<String, String, String>? = null,
        onResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        destroyRecognizer()
        val vocab = (cachedAppNames + listOf("Discord", "Screenshot", "Accessibility", "Wi-Fi", "Bluetooth", "Settings")).distinct()

        whisperJob = scope.launch {
            isListeningActive = true
            AgentStateHolder.setListening(partial = "", rms = 0f)

            val res = whisperStt.recordAndTranscribeGemini(
                apiKey = apiKey,
                languageTag = languageTag,
                customVocab = vocab,
                onReady = {
                    AgentStateHolder.setListening(partial = "", rms = 0f)
                },
                onRms = { level ->
                    AgentStateHolder.updateTranscript(partial = "", rms = level)
                },
                onTranscribing = {
                    AgentStateHolder.setThinking(0)
                }
            )

            isListeningActive = false
            res.onSuccess { text ->
                AgentStateHolder.setHeard(text)
                onResult(text)
            }.onFailure { err ->
                if (err is WhisperSttClient.NoSpeechException) {
                    onError("No speech heard")
                } else if (whisperFallback != null) {
                    startWhisperListening(whisperFallback, languageTag, onResult, onError)
                } else {
                    // Fallback to online Google SpeechRecognizer (without strict language-detection flags)
                    startGoogleSpeechListening(onResult, onError, retryOnBusy = false, compatMode = true)
                }
            }
        }
    }

    private fun resolveWhisperProvider(
        engine: SpeechEngine,
        providers: List<ProviderConfig>
    ): Triple<String, String, String>? {
        if (engine == SpeechEngine.GOOGLE_SPEECH) return null

        val groq = providers.firstOrNull {
            it.hasKey && (it.name.contains("groq", ignoreCase = true) || it.baseUrl.contains("groq.com", ignoreCase = true))
        }
        if (groq != null) {
            return Triple(
                "https://api.groq.com/openai/v1/audio/transcriptions",
                groq.apiKey,
                "whisper-large-v3"
            )
        }

        if (engine == SpeechEngine.AUTO) {
            val openAi = providers.firstOrNull {
                it.hasKey && (it.name.equals("openai", ignoreCase = true) || it.baseUrl.contains("api.openai.com", ignoreCase = true))
            }
            if (openAi != null) {
                return Triple(
                    "https://api.openai.com/v1/audio/transcriptions",
                    openAi.apiKey,
                    "whisper-1"
                )
            }
        }
        return null
    }

    private fun startWhisperListening(
        target: Triple<String, String, String>,
        languageTag: String,
        onResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        destroyRecognizer()
        val (endpoint, apiKey, model) = target
        val hints = cachedAppNames.take(18).joinToString(", ")

        whisperJob = scope.launch {
            isListeningActive = true
            AgentStateHolder.setListening(partial = "", rms = 0f)

            val res = whisperStt.recordAndTranscribe(
                endpointUrl = endpoint,
                apiKey = apiKey,
                model = model,
                languageTag = languageTag,
                appHints = hints,
                onReady = {
                    AgentStateHolder.setListening(partial = "", rms = 0f)
                },
                onRms = { level ->
                    AgentStateHolder.updateTranscript(partial = "", rms = level)
                },
                onTranscribing = {
                    AgentStateHolder.setThinking(0)
                }
            )

            isListeningActive = false
            res.onSuccess { text ->
                AgentStateHolder.setHeard(text)
                onResult(text)
            }.onFailure { err ->
                if (err is WhisperSttClient.NoSpeechException) {
                    onError("No speech heard")
                } else {
                    // Seamless fallback to Google SpeechRecognizer if Whisper network/HTTP fails
                    startGoogleSpeechListening(onResult, onError, retryOnBusy = false)
                }
            }
        }
    }

    private fun startGoogleSpeechListening(
        onResult: (String) -> Unit,
        onError: (String) -> Unit,
        retryOnBusy: Boolean,
        compatMode: Boolean = false
    ) {
        if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
            onError("Speech unavailable")
            return
        }

        destroyRecognizer()
        onFinalResult = onResult
        onErrorResult = onError

        val googleComponent = findPreferredGoogleRecognizer(preferCloud = compatMode)
        val speech = if (googleComponent != null) {
            SpeechRecognizer.createSpeechRecognizer(appContext, googleComponent)
        } else {
            SpeechRecognizer.createSpeechRecognizer(appContext)
        }
        recognizer = speech

        speech.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                isListeningActive = true
                AgentStateHolder.setListening(partial = "", rms = 0f)
            }

            override fun onBeginningOfSpeech() = Unit

            override fun onRmsChanged(rmsdB: Float) {
                val now = System.currentTimeMillis()
                if (now - lastRmsEmitMs < 70L) return // Throttle ~14Hz to prevent overlay/UI stalls
                lastRmsEmitMs = now
                val normalized = ((rmsdB + 2f) / 11f).coerceIn(0f, 1f)
                AgentStateHolder.updateTranscript(
                    partial = AgentStateHolder.state.value.partialTranscript,
                    rms = normalized
                )
            }

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() {
                isListeningActive = false
            }

            override fun onError(error: Int) {
                isListeningActive = false
                if (!compatMode && (
                        error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                            error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                        )
                ) {
                    // Retry in online compatibility mode without strict on-device language-pack requirements!
                    val savedResult = onFinalResult
                    val savedError = onErrorResult
                    clearCallbacks()
                    destroyRecognizer()
                    if (savedResult != null && savedError != null) {
                        mainHandler.postDelayed({
                            startGoogleSpeechListening(savedResult, savedError, retryOnBusy = false, compatMode = true)
                        }, 180L)
                        return
                    }
                }
                if (retryOnBusy && (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_AUDIO)) {
                    val savedResult = onFinalResult
                    val savedError = onErrorResult
                    clearCallbacks()
                    destroyRecognizer()
                    if (savedResult != null && savedError != null) {
                        mainHandler.postDelayed({
                            startGoogleSpeechListening(savedResult, savedError, retryOnBusy = false, compatMode = compatMode)
                        }, 480L)
                        return
                    }
                }

                val message = when (error) {
                    SpeechRecognizer.ERROR_AUDIO -> "Audio error"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Allow microphone"
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network error"
                    SpeechRecognizer.ERROR_NO_MATCH -> "No speech heard"
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Mic busy"
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Timed out"
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "Hindi pack missing in Google Voice"
                    else -> "Listen failed"
                }
                val cb = onErrorResult
                clearCallbacks()
                destroyRecognizer()
                cb?.invoke(message)
            }

            override fun onResults(results: Bundle?) {
                isListeningActive = false
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                val best = selectBestHypothesis(matches)
                val resultCb = onFinalResult
                val errorCb = onErrorResult
                clearCallbacks()
                destroyRecognizer()
                if (best.isNotEmpty()) {
                    AgentStateHolder.setHeard(best)
                    resultCb?.invoke(best)
                } else {
                    errorCb?.invoke("No speech heard")
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isNotEmpty()) {
                    AgentStateHolder.updateTranscript(
                        partial = partial,
                        rms = AgentStateHolder.state.value.rmsLevel
                    )
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val langTag = settingsStore.settings.value.voiceLanguageTag
        val preset = VOICE_LANGUAGE_PRESETS.firstOrNull { it.tag == langTag }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)

            // Context biasing with installed app labels (skip in compat mode so recognizer doesn't reject extras!)
            if (!compatMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                putExtra("android.speech.extra.ENABLE_BIASING_DEVICE_CONTEXT", true)
                val biasWords = ArrayList(
                    (cachedAppNames.take(35) + listOf("open", "close", "take a screenshot", "Discord", "Accessibility", "Wi-Fi", "Bluetooth", "Settings", "Camera", "scroll", "back", "home")).distinct()
                )
                putStringArrayListExtra("android.speech.extra.BIASING_STRINGS", biasWords)
            }

            if (langTag == "auto") {
                if (!compatMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    putExtra("android.speech.extra.ENABLE_LANGUAGE_DETECTION", true)
                    putExtra(
                        "android.speech.extra.LANGUAGE_DETECTION_ALLOWED_LANGUAGES",
                        ArrayList(listOf("hi-IN", "en-IN", "en-US"))
                    )
                    putExtra(
                        RecognizerIntent.EXTRA_SUPPORTED_LANGUAGES,
                        ArrayList(listOf("hi-IN", "en-IN", "en-US"))
                    )
                }
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
            } else if (langTag == "hinglish") {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
                if (!compatMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    putExtra("android.speech.extra.ENABLE_LANGUAGE_DETECTION", true)
                    putExtra(
                        "android.speech.extra.LANGUAGE_DETECTION_ALLOWED_LANGUAGES",
                        ArrayList(listOf("hi-IN", "en-IN", "en-US"))
                    )
                    putExtra(
                        RecognizerIntent.EXTRA_SUPPORTED_LANGUAGES,
                        ArrayList(listOf("hi-IN", "en-IN", "en-US"))
                    )
                }
            } else {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langTag)
                if (!compatMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                    preset != null && preset.extraTags.isNotEmpty()
                ) {
                    putExtra(
                        RecognizerIntent.EXTRA_SUPPORTED_LANGUAGES,
                        ArrayList(preset.extraTags)
                    )
                }
            }

            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1_200L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1_800L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2_200L)
        }

        isListeningActive = true
        AgentStateHolder.setListening(partial = "", rms = 0f)
        runCatching {
            speech.startListening(intent)
        }.onFailure {
            isListeningActive = false
            val cb = onErrorResult
            clearCallbacks()
            destroyRecognizer()
            cb?.invoke("Mic failed")
        }
    }

    /**
     * Picks the best match from N-best SpeechRecognizer candidates by preferring hypotheses
     * containing recognized installed app names or known command terms.
     */
    private fun selectBestHypothesis(matches: List<String>): String {
        if (matches.isEmpty()) return ""
        if (matches.size == 1) return matches[0].trim()

        val keywords = (cachedAppNames.map { it.lowercase() } +
            listOf("discord", "screenshot", "accessibility", "bluetooth", "wifi", "wi-fi", "settings", "camera", "youtube", "whatsapp", "scroll", "close"))
            .distinct()

        var bestText = matches[0].trim()
        var bestScore = -1
        for ((index, candidate) in matches.withIndex()) {
            val lower = candidate.lowercase()
            val hits = keywords.count { it.length >= 3 && lower.contains(it) }
            // Prefer top Google ranking slightly on ties
            val score = hits * 10 - index
            if (score > bestScore) {
                bestScore = score
                bestText = candidate.trim()
            }
        }
        return bestText
    }

    private fun findPreferredGoogleRecognizer(preferCloud: Boolean = false): ComponentName? {
        val pm = appContext.packageManager
        val services = runCatching {
            pm.queryIntentServices(Intent("android.speech.RecognitionService"), 0)
        }.getOrDefault(emptyList())

        // Google App (googlequicksearchbox) handles Hindi + English online with zero pack download!
        val preferred = if (preferCloud) {
            listOf("com.google.android.googlequicksearchbox", "com.google.android.tts", "com.google.android.as")
        } else {
            listOf("com.google.android.googlequicksearchbox", "com.google.android.as", "com.google.android.tts")
        }
        for (pkg in preferred) {
            val match = services.firstOrNull { it.serviceInfo.packageName == pkg }
            if (match != null) {
                return ComponentName(match.serviceInfo.packageName, match.serviceInfo.name)
            }
        }
        return null
    }

    fun stopListening() {
        mainHandler.post {
            stopWhisperOnly()
            if (isListeningActive) {
                runCatching { recognizer?.stopListening() }
            }
            isListeningActive = false
            clearCallbacks()
            destroyRecognizer()
        }
    }

    private fun stopWhisperOnly() {
        whisperJob?.cancel()
        whisperJob = null
        whisperStt.cancel()
    }

    fun enqueueSpeechChunk(text: String, onChunkStarted: (() -> Unit)? = null) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val isHindi = containsHindi(clean)
        mainHandler.post {
            // Prefetch audio immediately in parallel while earlier chunks play!
            val deferred = scope.async(Dispatchers.IO) {
                prepareAudio(clean, isHindi)
            }
            speechQueue.addLast(QueuedSpeech(clean, isHindi, deferred, onChunkStarted))
            if (!queueActive) {
                playNextQueuedChunk()
            }
        }
    }

    fun finishSpeechQueue(onAllDone: () -> Unit) {
        mainHandler.post {
            queueEndCallback = onAllDone
            queueFinishedFlag = true
            if (!queueActive && speechQueue.isEmpty()) {
                val cb = queueEndCallback
                queueEndCallback = null
                queueFinishedFlag = false
                cb?.invoke()
            }
        }
    }

    private fun playNextQueuedChunk() {
        val next = speechQueue.removeFirstOrNull()
        if (next == null) {
            queueActive = false
            if (queueFinishedFlag) {
                val cb = queueEndCallback
                queueEndCallback = null
                queueFinishedFlag = false
                cb?.invoke()
            }
            return
        }
        queueActive = true
        playQueuedItem(next)
    }

    private fun playQueuedItem(item: QueuedSpeech) {
        val settings = settingsStore.settings.value
        speakJob = scope.launch {
            var startedCalled = false
            val startOnce: () -> Unit = {
                AgentStateHolder.setSpeaking(true)
                if (!startedCalled) {
                    startedCalled = true
                    mainHandler.post { item.onStarted?.invoke() }
                }
            }
            var finishedCalled = false
            val finishOnce: () -> Unit = {
                if (speechQueue.isEmpty() && queueFinishedFlag) {
                    AgentStateHolder.setSpeaking(false)
                }
                if (!finishedCalled) {
                    finishedCalled = true
                    mainHandler.post { playNextQueuedChunk() }
                }
            }

            val prepared = runCatching { item.deferred.await() }
                .getOrDefault(PreparedAudio.SystemVoice(item.isHindi))

            playPreparedAudio(prepared, item.text, settings.systemVoiceName, startOnce, finishOnce)
        }
    }

    fun speak(
        text: String,
        onStarted: (() -> Unit)? = null,
        onComplete: (() -> Unit)? = null
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) {
            onStarted?.invoke()
            onComplete?.invoke()
            return
        }
        stopSpeaking()
        speakInternal(clean, onStarted, onComplete)
    }

    private fun resolveEdgeVoiceForLanguage(edgeVoiceId: String, isHindi: Boolean): String {
        val isMultilingual = edgeVoiceId.contains("Multilingual", ignoreCase = true)
        if (isHindi && !isMultilingual && !edgeVoiceId.startsWith("hi-IN")) {
            val male = edgeVoiceId.contains("Andrew") || edgeVoiceId.contains("Brian") ||
                edgeVoiceId.contains("Florian") || edgeVoiceId.contains("Remy") ||
                edgeVoiceId.contains("Guy") || edgeVoiceId.contains("Christopher") ||
                edgeVoiceId.contains("Ryan") || edgeVoiceId.contains("Prabhat") ||
                edgeVoiceId.contains("Madhur")
            return if (male) "hi-IN-MadhurNeural" else "hi-IN-SwaraNeural"
        }
        return edgeVoiceId
    }

    private suspend fun prepareAudio(clean: String, isHindi: Boolean): PreparedAudio {
        val settings = settingsStore.settings.value
        if (settings.voiceEngine == VoiceEngine.SYSTEM_TTS) {
            return PreparedAudio.SystemVoice(isHindi)
        }

        val groqKey = settings.providers
            .firstOrNull { it.hasKey && (it.name.contains("groq", ignoreCase = true) || it.baseUrl.contains("groq.com", ignoreCase = true)) }
            ?.apiKey
            .orEmpty()
        val geminiKey = settings.providers
            .firstOrNull { it.kind == ProviderKind.GEMINI && it.hasKey }
            ?.apiKey
            .orEmpty()
        val chosenEdge = resolveEdgeVoiceForLanguage(settings.edgeVoiceId, isHindi)

        // 1. Orpheus (Open-Source Apache-2.0 on Groq LPU) for English (skip for Hindi/Hinglish!)
        if (settings.voiceEngine == VoiceEngine.GROQ_ORPHEUS && !isHindi &&
            settings.replyLanguage != com.midive.agent.data.ReplyLanguage.HINGLISH && groqKey.isNotBlank()
        ) {
            val bytes = groqTts.synthesize(groqKey, clean, settings.groqVoiceId)
            if (bytes != null) return PreparedAudio.GroqWav(bytes, settings.groqVoiceId)
        }

        // 2. Gemini Voice (if selected and quota available)
        if (settings.voiceEngine == VoiceEngine.GEMINI_TTS && geminiKey.isNotBlank()) {
            val bytes = geminiTts.synthesize(geminiKey, clean, settings.geminiVoiceId, isHindi)
            if (bytes != null) return PreparedAudio.GeminiWav(bytes, settings.geminiVoiceId)
        }

        // 3. Free, unlimited Edge Neural human voice (also automatic human-like fallback if Gemini hits quota!)
        val edgeBytes = edgeTts.synthesize(clean, chosenEdge)
        if (edgeBytes != null) {
            val note = if (settings.voiceEngine == VoiceEngine.GEMINI_TTS) {
                "Gemini quota hit · Using Neural ($chosenEdge)"
            } else ""
            return PreparedAudio.EdgeMp3(edgeBytes, chosenEdge, note)
        }

        return PreparedAudio.SystemVoice(isHindi)
    }

    private suspend fun playPreparedAudio(
        prepared: PreparedAudio,
        clean: String,
        systemVoiceName: String,
        startOnce: () -> Unit,
        finishOnce: () -> Unit
    ) {
        when (prepared) {
            is PreparedAudio.GroqWav -> {
                val ok = groqTts.playBytes(
                    wavBytes = prepared.bytes,
                    onStarted = {
                        _activeVoiceStatus.value = "Playing Orpheus (${prepared.voiceId})"
                        startOnce()
                    },
                    onFinished = finishOnce
                )
                if (!ok) {
                    _activeVoiceStatus.value = "Playing System TTS"
                    speakSystem(clean, systemVoiceName, containsHindi(clean), startOnce, finishOnce)
                }
            }
            is PreparedAudio.GeminiWav -> {
                val ok = geminiTts.playBytes(
                    wavBytes = prepared.bytes,
                    onStarted = {
                        _activeVoiceStatus.value = "Playing Gemini (${prepared.voiceId})"
                        startOnce()
                    },
                    onFinished = finishOnce
                )
                if (!ok) {
                    _activeVoiceStatus.value = "Playing System TTS"
                    speakSystem(clean, systemVoiceName, containsHindi(clean), startOnce, finishOnce)
                }
            }
            is PreparedAudio.EdgeMp3 -> {
                val ok = edgeTts.playBytes(
                    mp3Bytes = prepared.bytes,
                    onStarted = {
                        _activeVoiceStatus.value = prepared.note.ifBlank { "Playing Neural (${prepared.voiceId})" }
                        startOnce()
                    },
                    onFinished = finishOnce
                )
                if (!ok) {
                    _activeVoiceStatus.value = "Playing System TTS"
                    speakSystem(clean, systemVoiceName, containsHindi(clean), startOnce, finishOnce)
                }
            }
            is PreparedAudio.SystemVoice -> {
                _activeVoiceStatus.value = "Playing System TTS"
                speakSystem(clean, systemVoiceName, prepared.isHindi, startOnce, finishOnce)
            }
        }
    }

    private fun speakInternal(
        clean: String,
        onStarted: (() -> Unit)? = null,
        onComplete: (() -> Unit)? = null
    ) {
        val settings = settingsStore.settings.value
        val isHindi = containsHindi(clean)

        speakJob = scope.launch {
            var startedCalled = false
            val startOnce: () -> Unit = {
                AgentStateHolder.setSpeaking(true)
                if (!startedCalled) {
                    startedCalled = true
                    mainHandler.post { onStarted?.invoke() }
                }
            }
            var finishedCalled = false
            val finishOnce: () -> Unit = {
                AgentStateHolder.setSpeaking(false)
                if (!finishedCalled) {
                    finishedCalled = true
                    mainHandler.post { onComplete?.invoke() }
                }
            }

            val prepared = prepareAudio(clean, isHindi)
            playPreparedAudio(prepared, clean, settings.systemVoiceName, startOnce, finishOnce)
        }
    }

    fun previewVoice(
        engine: VoiceEngine,
        edgeVoiceId: String,
        groqVoiceId: String,
        geminiVoiceId: String,
        systemVoiceName: String
    ) {
        stopSpeaking()
        val isHindi = (engine == VoiceEngine.EDGE_TTS && edgeVoiceId.startsWith("hi-IN")) ||
            settingsStore.settings.value.replyLanguage == com.midive.agent.data.ReplyLanguage.HINDI
        val sample = if (isHindi) "नमस्ते, मैं आपकी मदद के लिए तैयार हूँ।" else "Hey, I'm right here whenever you need me."
        val groqKey = settingsStore.settings.value.providers
            .firstOrNull { it.hasKey && (it.name.contains("groq", ignoreCase = true) || it.baseUrl.contains("groq.com", ignoreCase = true)) }
            ?.apiKey
            .orEmpty()
        val geminiKey = settingsStore.settings.value.providers
            .firstOrNull { it.kind == ProviderKind.GEMINI && it.hasKey }
            ?.apiKey
            .orEmpty()

        speakJob = scope.launch {
            val started: () -> Unit = { AgentStateHolder.setSpeaking(true) }
            val done: () -> Unit = { AgentStateHolder.setSpeaking(false) }

            when (engine) {
                VoiceEngine.EDGE_TTS -> {
                    val target = resolveEdgeVoiceForLanguage(edgeVoiceId, isHindi)
                    _activeVoiceStatus.value = "Generating Neural voice..."
                    val ok = edgeTts.speak(
                        sample, target,
                        onStarted = {
                            _activeVoiceStatus.value = "Playing Neural ($target)"
                            started()
                        },
                        onFinished = done
                    )
                    if (!ok) {
                        _activeVoiceStatus.value = edgeTts.lastError.ifBlank { "Neural voice failed" }
                    }
                }
                VoiceEngine.GROQ_ORPHEUS -> {
                    if (groqKey.isBlank()) {
                        _activeVoiceStatus.value = "Add Groq API key for Orpheus"
                        return@launch
                    }
                    _activeVoiceStatus.value = "Generating Orpheus..."
                    val ok = groqTts.speak(
                        groqKey, sample, groqVoiceId,
                        onStarted = {
                            _activeVoiceStatus.value = "Playing Orpheus ($groqVoiceId)"
                            started()
                        },
                        onFinished = done
                    )
                    if (!ok) {
                        _activeVoiceStatus.value = groqTts.lastError.ifBlank { "Orpheus failed" }
                    }
                }
                VoiceEngine.GEMINI_TTS -> {
                    if (geminiKey.isBlank()) {
                        _activeVoiceStatus.value = "Add Gemini API key in Settings"
                        return@launch
                    }
                    _activeVoiceStatus.value = "Generating Gemini..."
                    val ok = geminiTts.speak(
                        geminiKey, sample, geminiVoiceId, isHindi,
                        onStarted = {
                            _activeVoiceStatus.value = "Playing Gemini ($geminiVoiceId)"
                            started()
                        },
                        onFinished = done
                    )
                    if (!ok) {
                        _activeVoiceStatus.value = geminiTts.lastError.ifBlank { "Gemini voice failed" }
                    }
                }
                VoiceEngine.SYSTEM_TTS -> {
                    _activeVoiceStatus.value = "Playing System TTS"
                    speakSystem(sample, systemVoiceName, isHindi, started, done)
                }
            }
        }
    }

    private fun speakSystem(
        text: String,
        voiceName: String,
        isHindi: Boolean,
        onStarted: (() -> Unit)? = null,
        onComplete: (() -> Unit)? = null
    ) {
        mainHandler.post {
            if (!ttsReady) {
                AgentStateHolder.setSpeaking(false)
                onStarted?.invoke()
                onComplete?.invoke()
                return@post
            }
            onSystemTtsStart = onStarted
            onSystemTtsDone = onComplete
            runCatching {
                if (isHindi) {
                    tts?.language = Locale("hi", "IN")
                } else if (voiceName.isNotBlank()) {
                    val match = tts?.voices?.firstOrNull { it.name == voiceName }
                    if (match != null) tts?.voice = match
                } else {
                    tts?.language = Locale.getDefault()
                }
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "midive_reply")
            }.onFailure {
                onSystemTtsStart = null
                onSystemTtsDone = null
                AgentStateHolder.setSpeaking(false)
                onStarted?.invoke()
                onComplete?.invoke()
            }
        }
    }

    private fun containsHindi(text: String): Boolean {
        return text.any { ch -> ch in '\u0900'..'\u097F' }
    }

    fun openLanguageDownloadSettings() {
        val candidates = listOf(
            Intent("com.google.android.voicesearch.intent.action.VOICE_SEARCH_SETTINGS"),
            Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
            Intent(Settings.ACTION_LOCALE_SETTINGS)
        )
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { appContext.startActivity(intent) }.isSuccess) {
                return
            }
        }
    }

    fun stopSpeaking() {
        while (speechQueue.isNotEmpty()) {
            runCatching { speechQueue.removeFirst().deferred.cancel() }
        }
        queueActive = false
        queueFinishedFlag = false
        queueEndCallback = null
        speakJob?.cancel()
        speakJob = null
        onSystemTtsStart = null
        onSystemTtsDone = null
        edgeTts.stop()
        groqTts.stop()
        geminiTts.stop()
        mainHandler.post {
            runCatching { tts?.stop() }
        }
        AgentStateHolder.setSpeaking(false)
    }

    private fun clearCallbacks() {
        onFinalResult = null
        onErrorResult = null
    }

    private fun destroyRecognizer() {
        runCatching {
            recognizer?.cancel()
            recognizer?.destroy()
        }
        recognizer = null
    }
}
