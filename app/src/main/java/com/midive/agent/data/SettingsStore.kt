package com.midive.agent.data

import android.content.Context
import android.content.SharedPreferences
import com.midive.agent.security.KeystoreCipher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

class SettingsStore(context: Context) {

    private val prefs: SharedPreferences = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _settings = MutableStateFlow(readSettings())
    val settings: StateFlow<AgentSettings> = _settings.asStateFlow()

    private val _sessions = MutableStateFlow(readSessions())
    val sessions: StateFlow<List<AgentSession>> = _sessions.asStateFlow()

    private val _activeSessionId = MutableStateFlow<String?>(null)
    val activeSessionId: StateFlow<String?> = _activeSessionId.asStateFlow()

    private fun readSettings(): AgentSettings {
        val rawProviders = prefs.getString(KEY_PROVIDERS, null)
        var migratedPlaintextKey = false
        val providers = if (!rawProviders.isNullOrBlank()) {
            runCatching {
                json.decodeFromString<List<ProviderConfig>>(rawProviders)
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }.map { p ->
            val decryptedKey = if (KeystoreCipher.isEncrypted(p.apiKey)) {
                KeystoreCipher.decrypt(p.apiKey)
            } else {
                if (p.apiKey.isNotBlank()) migratedPlaintextKey = true
                p.apiKey
            }
            val withDecrypted = p.copy(apiKey = decryptedKey)
            // Keep built-in Gemini provider refreshed with all active workable models
            if (withDecrypted.id == "gemini" && withDecrypted.kind == ProviderKind.GEMINI) {
                val merged = (GEMINI_ACTIVE_MODELS.map { it.id } + withDecrypted.models).distinct()
                    .filterNot { it == "gemini-4-neon" || it == "gemini-3-flash" }
                val validSelected = when {
                    withDecrypted.selectedModel == "gemini-3-flash" -> "gemini-3-flash-preview"
                    withDecrypted.selectedModel == "gemini-4-neon" -> DEFAULT_GEMINI_MODEL
                    withDecrypted.selectedModel.isBlank() -> DEFAULT_GEMINI_MODEL
                    else -> withDecrypted.selectedModel
                }
                withDecrypted.copy(models = merged, selectedModel = validSelected)
            } else withDecrypted
        }.ifEmpty {
            // Migrate legacy single Gemini key/model if present
            val legacyKey = prefs.getString(KEY_LEGACY_API_KEY, "") ?: ""
            val legacyModel = prefs.getString(KEY_LEGACY_MODEL, DEFAULT_GEMINI_MODEL)
                ?.trim()
                ?.ifEmpty { DEFAULT_GEMINI_MODEL }
                ?: DEFAULT_GEMINI_MODEL
            listOf(defaultGeminiProvider(apiKey = legacyKey, selectedModel = legacyModel))
        }

        val savedDefaultId = prefs.getString(KEY_DEFAULT_PROVIDER_ID, providers.first().id)
        val defaultId = if (providers.any { it.id == savedDefaultId }) {
            savedDefaultId!!
        } else {
            providers.first().id
        }

        val engineName = prefs.getString(KEY_VOICE_ENGINE, VoiceEngine.EDGE_TTS.name)
        val voiceEngine = if (engineName == "PIPER_OFFLINE" || engineName.isNullOrBlank()) {
            prefs.edit().putString(KEY_VOICE_ENGINE, VoiceEngine.EDGE_TTS.name).remove(KEY_LEGACY_PIPER_VOICE_ID).apply()
            VoiceEngine.EDGE_TTS
        } else {
            runCatching { VoiceEngine.valueOf(engineName) }.getOrDefault(VoiceEngine.EDGE_TTS)
        }

        val savedVoiceLang = prefs.getString(KEY_VOICE_LANG, DEFAULT_VOICE_LANG)
            ?.ifBlank { DEFAULT_VOICE_LANG }
            ?: DEFAULT_VOICE_LANG
        val voiceLang = savedVoiceLang

        val assistantName = prefs.getString(KEY_ASSISTANT_NAME, DEFAULT_ASSISTANT_NAME)
            ?.trim()
            ?.ifEmpty { DEFAULT_ASSISTANT_NAME }
            ?: DEFAULT_ASSISTANT_NAME

        val speechEngineName = prefs.getString(KEY_SPEECH_ENGINE, SpeechEngine.AUTO.name)
        val speechEngine = runCatching {
            SpeechEngine.valueOf(speechEngineName ?: SpeechEngine.AUTO.name)
        }.getOrDefault(SpeechEngine.AUTO)

        val visionModeName = prefs.getString(KEY_VISION_MODE, VisionMode.AUTO.name)
        val visionMode = runCatching {
            VisionMode.valueOf(visionModeName ?: VisionMode.AUTO.name)
        }.getOrDefault(VisionMode.AUTO)

        val replyLangName = prefs.getString(KEY_REPLY_LANGUAGE, ReplyLanguage.AUTO.name)
        val replyLanguage = runCatching {
            ReplyLanguage.valueOf(replyLangName ?: ReplyLanguage.AUTO.name)
        }.getOrDefault(ReplyLanguage.AUTO)

        val memories = readMemories()

        val hlStyleName = prefs.getString(KEY_HIGHLIGHT_STYLE, HighlightStyle.AUTO.name)
        val highlightStyle = runCatching {
            HighlightStyle.valueOf(hlStyleName ?: HighlightStyle.AUTO.name)
        }.getOrDefault(HighlightStyle.AUTO)

        if (migratedPlaintextKey) {
            val encryptedList = providers.map { it.copy(apiKey = KeystoreCipher.encrypt(it.apiKey)) }
            prefs.edit().putString(KEY_PROVIDERS, json.encodeToString(encryptedList)).apply()
        }

        return AgentSettings(
            assistantName = assistantName,
            providers = providers,
            defaultProviderId = defaultId,
            confirmSensitive = prefs.getBoolean(KEY_CONFIRM_SENSITIVE, true),
            ttsEnabled = prefs.getBoolean(KEY_TTS_ENABLED, true),
            voiceEngine = voiceEngine,
            edgeVoiceId = prefs.getString(KEY_EDGE_VOICE_ID, DEFAULT_EDGE_VOICE)
                ?.ifBlank { DEFAULT_EDGE_VOICE }
                ?: DEFAULT_EDGE_VOICE,
            groqVoiceId = prefs.getString(KEY_GROQ_VOICE_ID, DEFAULT_GROQ_VOICE)
                ?.ifBlank { DEFAULT_GROQ_VOICE }
                ?: DEFAULT_GROQ_VOICE,
            geminiVoiceId = prefs.getString(KEY_GEMINI_VOICE_ID, DEFAULT_GEMINI_VOICE)
                ?.ifBlank { DEFAULT_GEMINI_VOICE }
                ?: DEFAULT_GEMINI_VOICE,
            systemVoiceName = prefs.getString(KEY_SYSTEM_VOICE_NAME, "") ?: "",
            voiceLanguageTag = voiceLang,
            replyLanguage = replyLanguage,
            memories = memories,
            speechEngine = speechEngine,
            localWhisperModelId = prefs.getString(KEY_LOCAL_WHISPER_MODEL, DEFAULT_LOCAL_WHISPER_MODEL)
                ?.ifBlank { DEFAULT_LOCAL_WHISPER_MODEL }
                ?: DEFAULT_LOCAL_WHISPER_MODEL,
            visionMode = visionMode,
            maxStepBudget = prefs.getInt(KEY_MAX_STEP_BUDGET, AgentTask.DEFAULT_STEP_BUDGET).coerceIn(10, 60),
            showListeningPill = prefs.getBoolean(KEY_SHOW_LISTENING_PILL, false),
            showCursor = prefs.getBoolean(KEY_SHOW_CURSOR, true),
            screenGuidanceEnabled = prefs.getBoolean(KEY_SCREEN_GUIDANCE, true),
            highlightStyle = highlightStyle,
            keepListening = prefs.getBoolean(KEY_KEEP_LISTENING, false),
            voiceBargeIn = prefs.getBoolean(KEY_VOICE_BARGE_IN, true),
            overlayEnabled = prefs.getBoolean(KEY_OVERLAY_ENABLED, false),
            orbX = prefs.getInt(KEY_ORB_X, -1),
            orbY = prefs.getInt(KEY_ORB_Y, -1)
        )
    }

    private fun readSessions(): List<AgentSession> {
        val raw = prefs.getString(KEY_SESSIONS, null) ?: return emptyList()
        return runCatching {
            json.decodeFromString<List<AgentSession>>(raw)
                .sortedByDescending { it.updatedAtMs }
        }.getOrDefault(emptyList())
    }

    private fun persistProviders(providers: List<ProviderConfig>, defaultId: String) {
        val safeProviders = providers.ifEmpty { listOf(defaultGeminiProvider()) }
        val safeDefaultId = if (safeProviders.any { it.id == defaultId }) defaultId else safeProviders.first().id
        val encrypted = safeProviders.map { p -> p.copy(apiKey = KeystoreCipher.encrypt(p.apiKey)) }
        prefs.edit()
            .putString(KEY_PROVIDERS, json.encodeToString(encrypted))
            .putString(KEY_DEFAULT_PROVIDER_ID, safeDefaultId)
            .apply()
        _settings.value = _settings.value.copy(
            providers = safeProviders,
            defaultProviderId = safeDefaultId
        )
    }

    fun setDefaultProvider(providerId: String) {
        val current = _settings.value
        if (current.providers.none { it.id == providerId }) return
        persistProviders(current.providers, providerId)
    }

    fun upsertProvider(provider: ProviderConfig, makeDefault: Boolean = false) {
        val current = _settings.value
        val existingIdx = current.providers.indexOfFirst { it.id == provider.id }
        val updated = current.providers.toMutableList()
        val normalized = provider.copy(
            name = provider.name.trim().ifEmpty { provider.kind.label },
            baseUrl = provider.baseUrl.trim(),
            apiKey = provider.apiKey.trim(),
            models = provider.models.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
            selectedModel = provider.selectedModel.trim().ifEmpty { provider.models.firstOrNull().orEmpty() }
        )
        if (existingIdx >= 0) {
            updated[existingIdx] = normalized
        } else {
            updated.add(normalized)
        }
        val nextDefault = if (makeDefault) normalized.id else current.defaultProviderId
        persistProviders(updated, nextDefault)
    }

    fun deleteProvider(providerId: String) {
        val current = _settings.value
        if (current.providers.size <= 1) return
        val updated = current.providers.filterNot { it.id == providerId }
        persistProviders(updated, current.defaultProviderId)
    }

    fun selectProviderModel(providerId: String, model: String) {
        val clean = model.trim()
        if (clean.isEmpty()) return
        val current = _settings.value
        val updated = current.providers.map { p ->
            if (p.id == providerId) {
                val models = if (p.models.contains(clean)) p.models else p.models + clean
                p.copy(models = models, selectedModel = clean)
            } else {
                p
            }
        }
        persistProviders(updated, current.defaultProviderId)
    }

    fun updateConfirmSensitive(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_CONFIRM_SENSITIVE, enabled).apply()
        _settings.value = _settings.value.copy(confirmSensitive = enabled)
    }

    fun updateTtsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_TTS_ENABLED, enabled).apply()
        _settings.value = _settings.value.copy(ttsEnabled = enabled)
    }

    fun updateVoiceEngine(engine: VoiceEngine) {
        prefs.edit().putString(KEY_VOICE_ENGINE, engine.name).apply()
        _settings.value = _settings.value.copy(voiceEngine = engine)
    }

    fun updateEdgeVoice(voiceId: String) {
        val clean = voiceId.trim().ifEmpty { DEFAULT_EDGE_VOICE }
        prefs.edit().putString(KEY_EDGE_VOICE_ID, clean).apply()
        _settings.value = _settings.value.copy(edgeVoiceId = clean)
    }

    fun updateGroqVoice(voiceId: String) {
        val clean = voiceId.trim().ifEmpty { DEFAULT_GROQ_VOICE }
        prefs.edit().putString(KEY_GROQ_VOICE_ID, clean).apply()
        _settings.value = _settings.value.copy(groqVoiceId = clean)
    }

    fun updateGeminiVoice(voiceId: String) {
        val clean = voiceId.trim().ifEmpty { DEFAULT_GEMINI_VOICE }
        prefs.edit().putString(KEY_GEMINI_VOICE_ID, clean).apply()
        _settings.value = _settings.value.copy(geminiVoiceId = clean)
    }

    private fun readMemories(): List<MemoryItem> {
        val raw = prefs.getString(KEY_MEMORIES, null) ?: return emptyList()
        return runCatching {
            json.decodeFromString<List<MemoryItem>>(raw)
                .sortedByDescending { it.createdAtMs }
        }.getOrDefault(emptyList())
    }

    private fun saveMemories(list: List<MemoryItem>) {
        val capped = list.take(MAX_MEMORIES)
        prefs.edit().putString(KEY_MEMORIES, json.encodeToString(capped)).apply()
        _settings.value = _settings.value.copy(memories = capped)
    }

    fun updateReplyLanguage(language: ReplyLanguage) {
        prefs.edit().putString(KEY_REPLY_LANGUAGE, language.name).apply()
        _settings.value = _settings.value.copy(replyLanguage = language)
    }

    fun addMemory(rawNote: String): MemoryItem? {
        val clean = rawNote.trim().replace(Regex("\\s+"), " ").take(180)
        if (clean.isEmpty()) return null
        val existing = _settings.value.memories
        if (existing.any { it.text.equals(clean, ignoreCase = true) }) {
            return existing.first { it.text.equals(clean, ignoreCase = true) }
        }
        val item = MemoryItem(
            id = UUID.randomUUID().toString(),
            text = clean,
            createdAtMs = System.currentTimeMillis()
        )
        saveMemories(listOf(item) + existing)
        return item
    }

    fun deleteMemory(id: String) {
        val updated = _settings.value.memories.filterNot { it.id == id }
        saveMemories(updated)
    }

    fun forgetMemoryMatching(rawQuery: String): Int {
        val query = rawQuery.trim().lowercase()
        if (query.isEmpty()) return 0
        val current = _settings.value.memories
        val kept = current.filterNot { it.text.lowercase().contains(query) }
        val removed = current.size - kept.size
        if (removed > 0) saveMemories(kept)
        return removed
    }

    fun clearMemories() {
        prefs.edit().remove(KEY_MEMORIES).apply()
        _settings.value = _settings.value.copy(memories = emptyList())
    }

    fun memoryContextBlock(): String {
        val current = _settings.value
        val lines = mutableListOf<String>()
        when (current.replyLanguage) {
            ReplyLanguage.HINDI -> lines.add("ALWAYS reply in natural spoken Hindi (Devanagari script), regardless of what language the user speaks or types, unless they explicitly ask to switch.")
            ReplyLanguage.ENGLISH -> lines.add("ALWAYS reply in clear casual English, unless they explicitly ask to switch.")
            ReplyLanguage.HINGLISH -> lines.add("ALWAYS reply in natural casual Hinglish using Roman script (friendly everyday Hindi mixed with English words, like texting in India).")
            ReplyLanguage.AUTO -> Unit
        }
        current.memories.forEach { item ->
            lines.add("- ${item.text}")
        }
        return lines.joinToString("\n")
    }

    fun recentConversationTurns(sessionId: String?, limit: Int = 6): List<Pair<MessageRole, String>> {
        if (sessionId == null) return emptyList()
        val session = _sessions.value.firstOrNull { it.id == sessionId } ?: return emptyList()
        return session.messages
            .filter { it.role == MessageRole.USER || it.role == MessageRole.AGENT }
            .takeLast(limit)
            .map { it.role to it.text }
    }

    fun updateVoiceBargeIn(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_VOICE_BARGE_IN, enabled).apply()
        _settings.value = _settings.value.copy(voiceBargeIn = enabled)
    }

    fun updateShowCursor(show: Boolean) {
        prefs.edit().putBoolean(KEY_SHOW_CURSOR, show).apply()
        _settings.value = _settings.value.copy(showCursor = show)
    }

    fun updateScreenGuidanceEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SCREEN_GUIDANCE, enabled).apply()
        _settings.value = _settings.value.copy(screenGuidanceEnabled = enabled)
    }

    fun updateHighlightStyle(style: HighlightStyle) {
        prefs.edit().putString(KEY_HIGHLIGHT_STYLE, style.name).apply()
        _settings.value = _settings.value.copy(highlightStyle = style)
    }

    fun updateSystemVoice(voiceName: String) {
        prefs.edit().putString(KEY_SYSTEM_VOICE_NAME, voiceName).apply()
        _settings.value = _settings.value.copy(systemVoiceName = voiceName)
    }

    fun updateOverlayEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_OVERLAY_ENABLED, enabled).apply()
        _settings.value = _settings.value.copy(overlayEnabled = enabled)
    }

    fun updateOrbPosition(x: Int, y: Int) {
        prefs.edit().putInt(KEY_ORB_X, x).putInt(KEY_ORB_Y, y).apply()
        _settings.value = _settings.value.copy(orbX = x, orbY = y)
    }

    fun updateShowListeningPill(show: Boolean) {
        prefs.edit().putBoolean(KEY_SHOW_LISTENING_PILL, show).apply()
        _settings.value = _settings.value.copy(showListeningPill = show)
    }

    fun updateVoiceLanguage(tag: String) {
        val clean = tag.trim().ifEmpty { DEFAULT_VOICE_LANG }
        prefs.edit().putString(KEY_VOICE_LANG, clean).apply()
        _settings.value = _settings.value.copy(voiceLanguageTag = clean)
    }

    fun updateSpeechEngine(engine: SpeechEngine) {
        prefs.edit().putString(KEY_SPEECH_ENGINE, engine.name).apply()
        _settings.value = _settings.value.copy(speechEngine = engine)
    }

    fun updateLocalWhisperModel(modelId: String) {
        val clean = modelId.trim().ifEmpty { DEFAULT_LOCAL_WHISPER_MODEL }
        prefs.edit().putString(KEY_LOCAL_WHISPER_MODEL, clean).apply()
        _settings.value = _settings.value.copy(localWhisperModelId = clean)
    }

    fun updateVisionMode(mode: VisionMode) {
        prefs.edit().putString(KEY_VISION_MODE, mode.name).apply()
        _settings.value = _settings.value.copy(visionMode = mode)
    }

    fun updateMaxStepBudget(budget: Int) {
        val safe = budget.coerceIn(10, 60)
        prefs.edit().putInt(KEY_MAX_STEP_BUDGET, safe).apply()
        _settings.value = _settings.value.copy(maxStepBudget = safe)
    }

    fun updateKeepListening(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_KEEP_LISTENING, enabled).apply()
        _settings.value = _settings.value.copy(keepListening = enabled)
    }

    fun updateAssistantName(name: String) {
        val clean = name.trim().take(24)
        prefs.edit().putString(KEY_ASSISTANT_NAME, clean).apply()
        _settings.value = _settings.value.copy(
            assistantName = clean.ifBlank { DEFAULT_ASSISTANT_NAME }
        )
    }

    // Session history (separate chats)
    fun startNewSession() {
        _activeSessionId.value = null
    }

    fun openSession(sessionId: String) {
        if (_sessions.value.any { it.id == sessionId }) {
            _activeSessionId.value = sessionId
        }
    }

    fun ensureActiveSession(firstPrompt: String): AgentSession {
        val currentId = _activeSessionId.value
        val existing = _sessions.value.firstOrNull { it.id == currentId }
        if (existing != null) return existing

        val now = System.currentTimeMillis()
        val provider = _settings.value.activeProvider
        val title = firstPrompt.trim().take(36).ifEmpty { "Session" }
        val session = AgentSession(
            id = UUID.randomUUID().toString(),
            title = title,
            createdAtMs = now,
            updatedAtMs = now,
            providerName = provider?.name.orEmpty(),
            model = provider?.activeModel.orEmpty(),
            messages = emptyList()
        )
        val updated = (listOf(session) + _sessions.value).take(MAX_SESSIONS)
        saveSessions(updated)
        _activeSessionId.value = session.id
        return session
    }

    fun appendMessage(sessionId: String, role: MessageRole, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val now = System.currentTimeMillis()
        val msg = SessionMessage(
            id = UUID.randomUUID().toString(),
            role = role,
            text = clean,
            timestampMs = now
        )
        val updated = _sessions.value.map { session ->
            if (session.id == sessionId) {
                session.copy(
                    updatedAtMs = now,
                    messages = (session.messages + msg).takeLast(MAX_MESSAGES_PER_SESSION)
                )
            } else {
                session
            }
        }.sortedByDescending { it.updatedAtMs }
        saveSessions(updated)
    }

    fun deleteSession(sessionId: String) {
        val updated = _sessions.value.filterNot { it.id == sessionId }
        saveSessions(updated)
        if (_activeSessionId.value == sessionId) {
            _activeSessionId.value = null
        }
    }

    fun clearAllSessions() {
        _sessions.value = emptyList()
        _activeSessionId.value = null
        prefs.edit().remove(KEY_SESSIONS).apply()
    }

    private fun saveSessions(list: List<AgentSession>) {
        _sessions.value = list
        prefs.edit().putString(KEY_SESSIONS, json.encodeToString(list)).apply()
    }

    companion object {
        private const val PREFS_NAME = "midive_settings"
        private const val KEY_LEGACY_API_KEY = "api_key"
        private const val KEY_LEGACY_MODEL = "model"
        private const val KEY_PROVIDERS = "providers_v2"
        private const val KEY_DEFAULT_PROVIDER_ID = "default_provider_id"
        private const val KEY_CONFIRM_SENSITIVE = "confirm_sensitive"
        private const val KEY_TTS_ENABLED = "tts_enabled"
        private const val KEY_VOICE_ENGINE = "voice_engine"
        private const val KEY_LEGACY_PIPER_VOICE_ID = "piper_voice_id"
        private const val KEY_GROQ_VOICE_ID = "groq_voice_id"
        private const val KEY_GEMINI_VOICE_ID = "gemini_voice_id"
        private const val KEY_EDGE_VOICE_ID = "edge_voice_id"
        private const val KEY_SYSTEM_VOICE_NAME = "system_voice_name"
        private const val KEY_ASSISTANT_NAME = "assistant_name"
        private const val KEY_VOICE_LANG = "voice_language_tag"
        private const val KEY_REPLY_LANGUAGE = "reply_language"
        private const val KEY_MEMORIES = "agent_memories_v1"
        private const val KEY_SPEECH_ENGINE = "speech_engine"
        private const val KEY_LOCAL_WHISPER_MODEL = "local_whisper_model_id"
        private const val KEY_VISION_MODE = "vision_mode"
        private const val KEY_MAX_STEP_BUDGET = "max_step_budget"
        private const val KEY_SHOW_LISTENING_PILL = "show_listening_pill"
        private const val KEY_SHOW_CURSOR = "show_cursor"
        private const val KEY_SCREEN_GUIDANCE = "screen_guidance_enabled"
        private const val KEY_HIGHLIGHT_STYLE = "highlight_style"
        private const val KEY_KEEP_LISTENING = "keep_listening"
        private const val KEY_VOICE_BARGE_IN = "voice_barge_in"
        private const val KEY_OVERLAY_ENABLED = "overlay_enabled"
        private const val KEY_ORB_X = "orb_pos_x"
        private const val KEY_ORB_Y = "orb_pos_y"
        private const val KEY_SESSIONS = "sessions_v1"
        private const val MAX_SESSIONS = 40
        private const val MAX_MESSAGES_PER_SESSION = 80
        private const val MAX_MEMORIES = 40
    }
}
