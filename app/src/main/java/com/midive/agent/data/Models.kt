package com.midive.agent.data

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.serialization.Serializable

enum class AgentStatus {
    IDLE,
    LISTENING,
    THINKING,
    ACTING,
    SPEAKING,
    AWAITING_CONFIRM,
    DONE,
    ERROR
}

@Serializable
enum class ProviderKind(val label: String) {
    GEMINI("Gemini"),
    OPENAI_COMPATIBLE("OpenAI API"),
    ANTHROPIC("Anthropic")
}

@Serializable
enum class VoiceEngine(val label: String) {
    EDGE_TTS("Neural (Free)"),
    GROQ_ORPHEUS("Orpheus"),
    GEMINI_TTS("Gemini Voice"),
    SYSTEM_TTS("System")
}

@Serializable
enum class ReplyLanguage(val label: String) {
    AUTO("Auto"),
    ENGLISH("English"),
    HINDI("Hindi"),
    HINGLISH("Hinglish")
}

@Serializable
data class MemoryItem(
    val id: String,
    val text: String,
    val createdAtMs: Long
)

val EDGE_VOICE_PRESETS = listOf(
    VoiceOption("en-US-AvaMultilingualNeural", "Ava", "Multi F", VoiceEngine.EDGE_TTS),
    VoiceOption("en-US-AndrewMultilingualNeural", "Andrew", "Multi M", VoiceEngine.EDGE_TTS),
    VoiceOption("en-US-EmmaMultilingualNeural", "Emma", "Multi F", VoiceEngine.EDGE_TTS),
    VoiceOption("en-US-BrianMultilingualNeural", "Brian", "Multi M", VoiceEngine.EDGE_TTS),
    VoiceOption("de-DE-SeraphinaMultilingualNeural", "Seraphina", "Multi F", VoiceEngine.EDGE_TTS),
    VoiceOption("de-DE-FlorianMultilingualNeural", "Florian", "Multi M", VoiceEngine.EDGE_TTS),
    VoiceOption("fr-FR-VivienneMultilingualNeural", "Vivienne", "Multi F", VoiceEngine.EDGE_TTS),
    VoiceOption("fr-FR-RemyMultilingualNeural", "Remy", "Multi M", VoiceEngine.EDGE_TTS),
    VoiceOption("hi-IN-SwaraNeural", "Swara", "HI F", VoiceEngine.EDGE_TTS),
    VoiceOption("hi-IN-MadhurNeural", "Madhur", "HI M", VoiceEngine.EDGE_TTS),
    VoiceOption("en-IN-NeerjaExpressiveNeural", "Neerja", "IN F", VoiceEngine.EDGE_TTS),
    VoiceOption("en-IN-PrabhatNeural", "Prabhat", "IN M", VoiceEngine.EDGE_TTS),
    VoiceOption("en-US-AriaNeural", "Aria", "US F", VoiceEngine.EDGE_TTS),
    VoiceOption("en-US-JennyNeural", "Jenny", "US F", VoiceEngine.EDGE_TTS),
    VoiceOption("en-US-GuyNeural", "Guy", "US M", VoiceEngine.EDGE_TTS),
    VoiceOption("en-US-ChristopherNeural", "Chris", "US M", VoiceEngine.EDGE_TTS),
    VoiceOption("en-GB-SoniaNeural", "Sonia", "UK F", VoiceEngine.EDGE_TTS),
    VoiceOption("en-GB-RyanNeural", "Ryan", "UK M", VoiceEngine.EDGE_TTS)
)

const val DEFAULT_EDGE_VOICE = "en-US-AvaMultilingualNeural"

val GROQ_VOICE_PRESETS = listOf(
    VoiceOption("autumn", "Autumn", "Warm F", VoiceEngine.GROQ_ORPHEUS),
    VoiceOption("diana", "Diana", "Clear F", VoiceEngine.GROQ_ORPHEUS),
    VoiceOption("hannah", "Hannah", "Soft F", VoiceEngine.GROQ_ORPHEUS),
    VoiceOption("troy", "Troy", "Calm M", VoiceEngine.GROQ_ORPHEUS),
    VoiceOption("daniel", "Daniel", "Crisp M", VoiceEngine.GROQ_ORPHEUS),
    VoiceOption("austin", "Austin", "Deep M", VoiceEngine.GROQ_ORPHEUS)
)

const val DEFAULT_GROQ_VOICE = "autumn"

val GEMINI_VOICE_PRESETS = listOf(
    VoiceOption("Kore", "Kore", "Warm", VoiceEngine.GEMINI_TTS),
    VoiceOption("Zephyr", "Zephyr", "Bright", VoiceEngine.GEMINI_TTS),
    VoiceOption("Aoede", "Aoede", "Soft", VoiceEngine.GEMINI_TTS),
    VoiceOption("Leda", "Leda", "Calm", VoiceEngine.GEMINI_TTS),
    VoiceOption("Puck", "Puck", "Lively", VoiceEngine.GEMINI_TTS),
    VoiceOption("Charon", "Charon", "Deep", VoiceEngine.GEMINI_TTS)
)

const val DEFAULT_GEMINI_VOICE = "Kore"

@Serializable
enum class SpeechEngine(val label: String) {
    AUTO("Auto"),
    LOCAL_WHISPER("whisper.cpp"),
    GEMINI_TRANSCRIBE("Gemini STT"),
    GROQ_WHISPER("Whisper"),
    GOOGLE_SPEECH("Google")
}

data class LocalWhisperModel(
    val id: String,
    val label: String,
    val fileName: String,
    val downloadUrl: String,
    val sizeMb: Int,
    val note: String
)

val LOCAL_WHISPER_MODELS = listOf(
    LocalWhisperModel(
        id = "tiny-q5_1",
        label = "Tiny",
        fileName = "ggml-tiny-q5_1.bin",
        downloadUrl = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny-q5_1.bin",
        sizeMb = 32,
        note = "Fastest · EN+HI"
    ),
    LocalWhisperModel(
        id = "base-q5_1",
        label = "Base",
        fileName = "ggml-base-q5_1.bin",
        downloadUrl = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q5_1.bin",
        sizeMb = 57,
        note = "Balanced · EN+HI"
    ),
    LocalWhisperModel(
        id = "small-q5_1",
        label = "Small",
        fileName = "ggml-small-q5_1.bin",
        downloadUrl = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-small-q5_1.bin",
        sizeMb = 181,
        note = "Best · EN+HI"
    )
)

const val DEFAULT_LOCAL_WHISPER_MODEL = "base-q5_1"

@Serializable
enum class VisionMode(val label: String) {
    OFF("Off"),
    AUTO("Auto"),
    ALWAYS("Always")
}

data class VoiceOption(
    val id: String,
    val label: String,
    val locale: String,
    val engine: VoiceEngine
)

data class VoiceLanguageOption(
    val tag: String,
    val label: String,
    val extraTags: List<String> = emptyList()
)

val VOICE_LANGUAGE_PRESETS = listOf(
    VoiceLanguageOption(
        tag = "auto",
        label = "Auto (EN+HI)",
        extraTags = listOf("hi-IN", "en-IN", "en-US", "bn-IN", "ta-IN", "te-IN", "mr-IN", "gu-IN", "ur-IN", "es-ES", "fr-FR", "ar-SA", "ja-JP")
    ),
    VoiceLanguageOption(
        tag = "hinglish",
        label = "Hinglish",
        extraTags = listOf("hi-IN", "en-IN", "en-US")
    ),
    VoiceLanguageOption("en-IN", "English (IN)"),
    VoiceLanguageOption("en-US", "English (US)"),
    VoiceLanguageOption("en-GB", "English (UK)"),
    VoiceLanguageOption("hi-IN", "Hindi"),
    VoiceLanguageOption("bn-IN", "Bengali"),
    VoiceLanguageOption("ta-IN", "Tamil"),
    VoiceLanguageOption("te-IN", "Telugu"),
    VoiceLanguageOption("mr-IN", "Marathi"),
    VoiceLanguageOption("gu-IN", "Gujarati"),
    VoiceLanguageOption("ur-IN", "Urdu"),
    VoiceLanguageOption("pa-IN", "Punjabi"),
    VoiceLanguageOption("es-ES", "Spanish"),
    VoiceLanguageOption("fr-FR", "French"),
    VoiceLanguageOption("de-DE", "German"),
    VoiceLanguageOption("ar-SA", "Arabic"),
    VoiceLanguageOption("ja-JP", "Japanese"),
    VoiceLanguageOption("pt-BR", "Portuguese")
)

const val DEFAULT_VOICE_LANG = "auto"
const val DEFAULT_ASSISTANT_NAME = "MiDive"
const val DEFAULT_GEMINI_MODEL = "gemini-3.5-flash-lite"
const val MAX_AGENT_STEPS = 20

data class ModelInfo(
    val id: String,
    val label: String,
    val inputTokens: String,
    val outputTokens: String,
    val rpm: String,
    val tpm: String,
    val rpd: String,
    val thinking: String,
    val badge: String,
    val recommended: Boolean = false
)

val ALL_MODEL_INFO = listOf(
    // Active Gemini models (sorted best/fastest and latest first)
    ModelInfo("gemini-3.5-flash-lite", "Gemini 3.5 Flash Lite", "1,048,576", "65,536", "15", "250K", "500", "minimal", "Best · Fastest", recommended = true),
    ModelInfo("gemini-3.1-flash-lite", "Gemini 3.1 Flash Lite", "1,048,576", "65,536", "15", "250K", "500", "minimal", "Fast · 500/day", recommended = true),
    ModelInfo("gemini-helium", "Gemini Helium", "1,048,576", "128,000", "5", "250K", "20", "low", "Smart · 20/day"),
    ModelInfo("gemini-4-hydrogen", "Gemini 4 Hydrogen", "1,048,576", "65,536", "5", "250K", "20", "low", "Strong · 20/day"),
    ModelInfo("gemini-3.8-flash", "Gemini 3.8 Flash", "1,048,576", "65,536", "5", "250K", "20", "low", "Balanced · 20/day"),
    ModelInfo("gemini-3.6-flash", "Gemini 3.6 Flash", "1,048,576", "65,536", "5", "250K", "20", "minimal", "Fast · 20/day"),
    ModelInfo("gemini-3-flash-preview", "Gemini 3 Flash", "1,048,576", "65,536", "5", "250K", "20", "minimal", "Preview · 20/day"),
    ModelInfo("gemma-4-31b-it", "Gemma 4 31B", "262,144", "128,000", "30", "16K", "14.4K", "none", "High Quota"),
    ModelInfo("gemma-4-26b-a4b-it", "Gemma 4 26B", "262,144", "128,000", "30", "16K", "14.4K", "none", "High Quota · Fast"),
    // Groq
    ModelInfo("llama-3.3-70b-versatile", "Llama 3.3 70B", "131,072", "32,768", "30", "12K", "1K", "none", "Fast · Groq", recommended = true),
    ModelInfo("llama-3.1-8b-instant", "Llama 3.1 8B Instant", "131,072", "131,072", "30", "6K", "14.4K", "none", "Ultra-fast"),
    // OpenAI
    ModelInfo("gpt-4o-mini", "GPT-4o mini", "128,000", "16,384", "varies", "varies", "varies", "none", "Balanced"),
    ModelInfo("gpt-4.1-mini", "GPT-4.1 mini", "1,047,576", "32,768", "varies", "varies", "varies", "none", "Fast"),
    ModelInfo("gpt-4.1", "GPT-4.1", "1,047,576", "32,768", "varies", "varies", "varies", "none", "Smart"),
    // OpenRouter
    ModelInfo("openai/gpt-4o-mini", "GPT-4o mini (OR)", "128,000", "16,384", "varies", "varies", "varies", "none", "Balanced"),
    ModelInfo("anthropic/claude-3.5-haiku", "Claude 3.5 Haiku (OR)", "200,000", "8,192", "varies", "varies", "varies", "none", "Fast"),
    // DeepSeek
    ModelInfo("deepseek-chat", "DeepSeek Chat", "1,000,000", "384,000", "varies", "varies", "varies", "none", "Smart"),
    // Anthropic
    ModelInfo("claude-3-5-haiku-latest", "Claude 3.5 Haiku", "200,000", "8,192", "varies", "varies", "varies", "none", "Fast"),
    ModelInfo("claude-sonnet-4-20250514", "Claude Sonnet 4", "200,000", "64,000", "varies", "varies", "varies", "none", "Smart")
)

val GEMINI_ACTIVE_MODELS = ALL_MODEL_INFO.filter {
    it.id.startsWith("gemini-") || it.id.startsWith("gemma-")
}

fun modelInfoFor(id: String): ModelInfo? =
    ALL_MODEL_INFO.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) }

@Serializable
data class ProviderConfig(
    val id: String,
    val name: String,
    val kind: ProviderKind,
    val baseUrl: String,
    val apiKey: String = "",
    val models: List<String> = emptyList(),
    val selectedModel: String = ""
) {
    val activeModel: String
        get() = selectedModel.trim().ifEmpty { models.firstOrNull().orEmpty() }

    val hasKey: Boolean
        get() = apiKey.isNotBlank() || (kind == ProviderKind.OPENAI_COMPATIBLE && baseUrl.contains("localhost"))

    fun faviconDomain(): String {
        val lowerName = name.lowercase()
        return when {
            lowerName.contains("gemini") || kind == ProviderKind.GEMINI -> "ai.google.dev"
            lowerName.contains("groq") -> "groq.com"
            lowerName.contains("openrouter") -> "openrouter.ai"
            lowerName.contains("openai") -> "openai.com"
            lowerName.contains("deepseek") -> "deepseek.com"
            lowerName.contains("anthropic") || kind == ProviderKind.ANTHROPIC -> "anthropic.com"
            else -> runCatching {
                val host = java.net.URI(baseUrl.trim()).host.orEmpty()
                host.removePrefix("api.").ifBlank { "openai.com" }
            }.getOrDefault("openai.com")
        }
    }
}

data class ProviderTemplate(
    val name: String,
    val kind: ProviderKind,
    val baseUrl: String,
    val models: List<String>
)

val PROVIDER_TEMPLATES = listOf(
    ProviderTemplate(
        name = "Gemini",
        kind = ProviderKind.GEMINI,
        baseUrl = "https://generativelanguage.googleapis.com/v1/interactions",
        models = GEMINI_ACTIVE_MODELS.map { it.id }
    ),
    ProviderTemplate(
        name = "Groq",
        kind = ProviderKind.OPENAI_COMPATIBLE,
        baseUrl = "https://api.groq.com/openai/v1",
        models = listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant")
    ),
    ProviderTemplate(
        name = "OpenAI",
        kind = ProviderKind.OPENAI_COMPATIBLE,
        baseUrl = "https://api.openai.com/v1",
        models = listOf("gpt-4o-mini", "gpt-4.1-mini", "gpt-4.1")
    ),
    ProviderTemplate(
        name = "OpenRouter",
        kind = ProviderKind.OPENAI_COMPATIBLE,
        baseUrl = "https://openrouter.ai/api/v1",
        models = listOf("openai/gpt-4o-mini", "anthropic/claude-3.5-haiku")
    ),
    ProviderTemplate(
        name = "DeepSeek",
        kind = ProviderKind.OPENAI_COMPATIBLE,
        baseUrl = "https://api.deepseek.com/v1",
        models = listOf("deepseek-chat")
    ),
    ProviderTemplate(
        name = "Anthropic",
        kind = ProviderKind.ANTHROPIC,
        baseUrl = "https://api.anthropic.com/v1",
        models = listOf("claude-3-5-haiku-latest", "claude-sonnet-4-20250514")
    ),
    ProviderTemplate(
        name = "Custom",
        kind = ProviderKind.OPENAI_COMPATIBLE,
        baseUrl = "",
        models = emptyList()
    )
)

data class AgentSettings(
    val assistantName: String = DEFAULT_ASSISTANT_NAME,
    val providers: List<ProviderConfig> = listOf(defaultGeminiProvider()),
    val defaultProviderId: String = "gemini",
    val confirmSensitive: Boolean = true,
    val ttsEnabled: Boolean = true,
    val voiceEngine: VoiceEngine = VoiceEngine.EDGE_TTS,
    val edgeVoiceId: String = DEFAULT_EDGE_VOICE,
    val groqVoiceId: String = DEFAULT_GROQ_VOICE,
    val geminiVoiceId: String = DEFAULT_GEMINI_VOICE,
    val systemVoiceName: String = "",
    val voiceLanguageTag: String = DEFAULT_VOICE_LANG,
    val replyLanguage: ReplyLanguage = ReplyLanguage.AUTO,
    val memories: List<MemoryItem> = emptyList(),
    val speechEngine: SpeechEngine = SpeechEngine.AUTO,
    val localWhisperModelId: String = DEFAULT_LOCAL_WHISPER_MODEL,
    val visionMode: VisionMode = VisionMode.AUTO,
    val maxStepBudget: Int = AgentTask.DEFAULT_STEP_BUDGET,
    val showListeningPill: Boolean = false,
    val showCursor: Boolean = true,
    val screenGuidanceEnabled: Boolean = true,
    val highlightStyle: HighlightStyle = HighlightStyle.AUTO,
    val keepListening: Boolean = false,
    val voiceBargeIn: Boolean = true,
    val overlayEnabled: Boolean = false,
    val orbX: Int = -1,
    val orbY: Int = -1
) {
    val activeProvider: ProviderConfig?
        get() = providers.firstOrNull { it.id == defaultProviderId } ?: providers.firstOrNull()

    val displayAssistantName: String
        get() = assistantName.trim().ifBlank { DEFAULT_ASSISTANT_NAME }
}

fun defaultGeminiProvider(
    apiKey: String = "",
    selectedModel: String = DEFAULT_GEMINI_MODEL
): ProviderConfig {
    return ProviderConfig(
        id = "gemini",
        name = "Gemini",
        kind = ProviderKind.GEMINI,
        baseUrl = "https://generativelanguage.googleapis.com/v1/interactions",
        apiKey = apiKey,
        models = GEMINI_ACTIVE_MODELS.map { it.id },
        selectedModel = selectedModel.ifBlank { DEFAULT_GEMINI_MODEL }
    )
}

@Serializable
enum class MessageRole {
    USER,
    AGENT,
    ACTION,
    CONFIRM,
    ERROR
}

@Serializable
data class SessionMessage(
    val id: String,
    val role: MessageRole,
    val text: String,
    val timestampMs: Long
)

@Serializable
data class AgentSession(
    val id: String,
    val title: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val providerName: String = "",
    val model: String = "",
    val messages: List<SessionMessage> = emptyList()
)

sealed interface AgentAction {
    val thought: String

    data class Tap(
        val x: Int,
        val y: Int,
        val coordSpace: String = "screen",
        override val thought: String = ""
    ) : AgentAction

    data class ClickNode(
        val id: Int,
        override val thought: String = ""
    ) : AgentAction

    data class TypeText(
        val id: Int,
        val text: String,
        val submit: Boolean = false,
        val mode: String = "replace",
        override val thought: String = ""
    ) : AgentAction

    data class ClearText(
        val id: Int? = null,
        override val thought: String = ""
    ) : AgentAction

    data class PressEnter(
        override val thought: String = ""
    ) : AgentAction

    data class LongPress(
        val id: Int? = null,
        val x: Int = 0,
        val y: Int = 0,
        val coordSpace: String = "screen",
        val durationMs: Int = 700,
        override val thought: String = ""
    ) : AgentAction

    data class DoubleTap(
        val id: Int? = null,
        val x: Int = 0,
        val y: Int = 0,
        val coordSpace: String = "screen",
        override val thought: String = ""
    ) : AgentAction

    data class Swipe(
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val durationMs: Int = 350,
        val coordSpace: String = "screen",
        override val thought: String = ""
    ) : AgentAction

    data class Drag(
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val durationMs: Int = 650,
        val coordSpace: String = "screen",
        override val thought: String = ""
    ) : AgentAction

    data class Pinch(
        val zoomIn: Boolean = true,
        val centerX: Int = 0,
        val centerY: Int = 0,
        val coordSpace: String = "screen",
        override val thought: String = ""
    ) : AgentAction

    data class CopyText(
        val id: Int? = null,
        val text: String = "",
        override val thought: String = ""
    ) : AgentAction

    data class PasteText(
        val id: Int? = null,
        override val thought: String = ""
    ) : AgentAction

    data class ReadClipboard(override val thought: String = "") : AgentAction

    data class ReadScreen(override val thought: String = "") : AgentAction

    data class Wait(
        val ms: Int = 1500,
        val reason: String = "",
        override val thought: String = ""
    ) : AgentAction

    data class Scroll(
        val direction: ScrollDirection,
        override val thought: String = ""
    ) : AgentAction

    data class Back(override val thought: String = "") : AgentAction

    data class Home(override val thought: String = "") : AgentAction

    data class Recents(override val thought: String = "") : AgentAction

    data class NotificationsPanel(override val thought: String = "") : AgentAction

    data class QuickSettings(override val thought: String = "") : AgentAction

    data class LockScreen(override val thought: String = "") : AgentAction

    data class Flashlight(
        val enabled: Boolean,
        override val thought: String = ""
    ) : AgentAction

    data class Volume(
        val stream: String = "music",
        val operation: String = "set",
        val percent: Int? = null,
        override val thought: String = ""
    ) : AgentAction

    data class MediaControl(
        val command: String = "play_pause",
        override val thought: String = ""
    ) : AgentAction

    data class Brightness(
        val mode: String = "set",
        val percent: Int? = null,
        override val thought: String = ""
    ) : AgentAction

    data class DeviceStatus(
        val topic: String = "all",
        override val thought: String = ""
    ) : AgentAction

    data class SetAlarm(
        val hour: Int,
        val minute: Int = 0,
        val message: String = "",
        override val thought: String = ""
    ) : AgentAction

    data class SetTimer(
        val seconds: Int,
        val message: String = "",
        override val thought: String = ""
    ) : AgentAction

    data class CreateCalendarEvent(
        val title: String,
        val startMs: Long? = null,
        val endMs: Long? = null,
        val location: String = "",
        val description: String = "",
        override val thought: String = ""
    ) : AgentAction

    data class CallNumber(
        val number: String,
        override val thought: String = ""
    ) : AgentAction

    data class DraftSms(
        val number: String,
        val body: String,
        override val thought: String = ""
    ) : AgentAction

    data class DraftEmail(
        val to: String = "",
        val subject: String = "",
        val body: String = "",
        override val thought: String = ""
    ) : AgentAction

    data class OpenMaps(
        val query: String,
        val navigate: Boolean = false,
        override val thought: String = ""
    ) : AgentAction

    data class WebSearch(
        val query: String,
        override val thought: String = ""
    ) : AgentAction

    data class OpenUrl(
        val url: String,
        override val thought: String = ""
    ) : AgentAction

    data class ShareText(
        val text: String,
        val subject: String = "",
        override val thought: String = ""
    ) : AgentAction

    data class FileOp(
        val operation: String,
        val fileName: String = "",
        val content: String = "",
        val newName: String = "",
        val append: Boolean = false,
        override val thought: String = ""
    ) : AgentAction

    data class ListNotifications(
        val appFilter: String = "",
        override val thought: String = ""
    ) : AgentAction

    data class ReplyNotification(
        val target: String,
        val message: String,
        override val thought: String = ""
    ) : AgentAction

    data class DismissNotification(
        val target: String,
        override val thought: String = ""
    ) : AgentAction

    data class OpenApp(
        val packageOrName: String,
        override val thought: String = ""
    ) : AgentAction

    data class CloseApp(
        val packageOrName: String = "",
        override val thought: String = ""
    ) : AgentAction

    data class TakeScreenshot(
        override val thought: String = ""
    ) : AgentAction

    data class OpenSetting(
        val settingName: String,
        override val thought: String = ""
    ) : AgentAction

    data class SaveMemory(
        val note: String,
        override val thought: String = ""
    ) : AgentAction

    data class ForgetMemory(
        val query: String,
        override val thought: String = ""
    ) : AgentAction

    data class Highlight(
        val shape: HighlightShape,
        val id: Int? = null,
        val x: Int = 0,
        val y: Int = 0,
        val width: Int = 0,
        val height: Int = 0,
        val endX: Int = 0,
        val endY: Int = 0,
        val label: String = "",
        override val thought: String = ""
    ) : AgentAction

    data class AskConfirm(
        val reason: String,
        val pendingAction: AgentAction? = null,
        override val thought: String = ""
    ) : AgentAction

    data class Done(
        val summary: String,
        val verified: Boolean = true,
        val evidence: String = "",
        override val thought: String = ""
    ) : AgentAction
}

enum class ScrollDirection {
    UP, DOWN, LEFT, RIGHT
}

enum class HighlightShape {
    CIRCLE, BOX, ARROW
}

@Serializable
enum class HighlightStyle(val label: String) {
    AUTO("Auto"),
    CIRCLE("Circle"),
    BOX("Box"),
    ARROW("Arrow")
}

data class HighlightEvent(
    val shape: HighlightShape,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val endX: Float = (left + right) / 2f,
    val endY: Float = (top + bottom) / 2f,
    val label: String = "",
    val durationMs: Long = 5_500L,
    val timestampMs: Long = System.currentTimeMillis()
)

data class UiNodeItem(
    val id: Int,
    val className: String,
    val text: String,
    val description: String,
    val viewId: String,
    val flags: String,
    val bounds: Rect,
    val centerX: Int,
    val centerY: Int,
    val isClickable: Boolean,
    val isEditable: Boolean,
    val isScrollable: Boolean,
    val isPassword: Boolean,
    val hintText: String = "",
    val windowId: Int = -1,
    val windowType: String = "app"
) {
    fun displayLabel(): String {
        return when {
            text.isNotBlank() -> text.trim().take(28)
            description.isNotBlank() -> description.trim().take(28)
            hintText.isNotBlank() -> hintText.trim().take(28)
            viewId.isNotBlank() -> humanizeViewId(viewId)
            isEditable -> "input field"
            isScrollable -> "list"
            else -> "button"
        }
    }

    private fun humanizeViewId(raw: String): String {
        return raw
            .replace(Regex("^(btn|iv|tv|et|ic|action|menu|nav|tab|fab)_?", RegexOption.IGNORE_CASE), "")
            .replace(Regex("[_-]+"), " ")
            .trim()
            .take(24)
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            .ifBlank { "button" }
    }
}

class ScreenSnapshot(
    val packageName: String,
    val appLabel: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val nodes: List<UiNodeItem>,
    val compactJson: String,
    private val nodeRefs: Map<Int, AccessibilityNodeInfo>,
    val truncatedByNodeCap: Boolean = false,
    val hitMaxDepth: Boolean = false,
    val windowSource: String = "active",
    val windowCount: Int = 1,
    val interactiveWindowCount: Int = 1,
    val scannedNodeCount: Int = 0,
    val maxDepthSeen: Int = 0,
    val windowPackages: List<String> = emptyList()
) {
    fun nodeForId(id: Int): AccessibilityNodeInfo? = nodeRefs[id]

    fun itemForId(id: Int): UiNodeItem? = nodes.firstOrNull { it.id == id }

    fun allScrollableNodes(): List<AccessibilityNodeInfo> {
        return nodes.asSequence()
            .filter { it.isScrollable }
            .mapNotNull { nodeRefs[it.id] }
            .toList()
    }

    fun debugSummary(unchanged: Boolean = false): String {
        val clickable = nodes.count { it.isClickable }
        val editable = nodes.count { it.isEditable }
        val scrollable = nodes.count { it.isScrollable }
        val password = nodes.count { it.isPassword }
        val sampleLabels = nodes.asSequence()
            .filter { !it.isPassword }
            .mapNotNull { n -> (n.text.ifBlank { n.description.ifBlank { n.hintText } }).trim().take(24).takeIf { it.isNotEmpty() } }
            .distinct()
            .take(14)
            .joinToString(" | ")
        return buildString {
            append("app=").append(appLabel.ifBlank { "-" }).append(" (").append(packageName.ifBlank { "unknown" }).append(")")
            append(" screen=").append(screenWidth).append('x').append(screenHeight)
            append(" win=").append(windowSource).append(" (").append(interactiveWindowCount).append('/').append(windowCount).append(")")
            append(" nodes=").append(nodes.size)
            if (scannedNodeCount > nodes.size) append('/').append(scannedNodeCount)
            append(" maxDepth=").append(maxDepthSeen)
            append(" [c=").append(clickable).append(" e=").append(editable).append(" s=").append(scrollable).append(" p=").append(password).append(']')
            if (truncatedByNodeCap) append(" [NODE_CAP_HIT]")
            if (hitMaxDepth) append(" [DEPTH_CAP_HIT]")
            if (unchanged) append(" [UNCHANGED]")
            append(" hash=").append(compactJson.hashCode())
            if (windowPackages.size > 1) append("\nwins: ").append(windowPackages.joinToString(", "))
            if (sampleLabels.isNotBlank()) append("\nlabels: ").append(sampleLabels)
        }
    }

    fun release() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) {
            nodeRefs.values.forEach { node ->
                try {
                    @Suppress("DEPRECATION")
                    node.recycle()
                } catch (_: IllegalStateException) {
                }
            }
        }
    }
}

data class HistoryStep(
    val index: Int,
    val actionSummary: String,
    val result: String,
    val packageName: String
)

data class ConfirmRequest(
    val reason: String,
    val pendingAction: AgentAction,
    val onDecision: (Boolean) -> Unit
)

data class CursorEvent(
    val x: Float,
    val y: Float,
    val endX: Float = x,
    val endY: Float = y,
    val isSwipe: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis()
)
