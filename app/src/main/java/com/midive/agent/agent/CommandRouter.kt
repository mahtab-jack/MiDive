package com.midive.agent.agent

sealed interface LocalRouteMatch {
    data object ClearHighlight : LocalRouteMatch
    data object ResumeReply : LocalRouteMatch
    data object Screenshot : LocalRouteMatch
    data class Flashlight(val enabled: Boolean) : LocalRouteMatch
    data class Volume(val stream: String, val operation: String, val percent: Int? = null) : LocalRouteMatch
    data class MediaControl(val command: String) : LocalRouteMatch
    data class Brightness(val mode: String, val percent: Int? = null) : LocalRouteMatch
    data class DeviceStatus(val topic: String) : LocalRouteMatch
    data object NotificationsPanel : LocalRouteMatch
    data object QuickSettings : LocalRouteMatch
    data object Recents : LocalRouteMatch
    data object LockScreen : LocalRouteMatch
    data class SetAlarm(val hour: Int, val minute: Int, val message: String = "") : LocalRouteMatch
    data class SetTimer(val seconds: Int, val message: String = "") : LocalRouteMatch
    data class CloseApp(val target: String) : LocalRouteMatch
    data class OpenSetting(val settingKey: String) : LocalRouteMatch
    data class OpenApp(val target: String) : LocalRouteMatch
    data class VisualScreenQuestion(val question: String) : LocalRouteMatch
}

enum class ModelRouteKind {
    ANSWER,
    ACT,
    ASK_USER
}

data class RouteDecision(
    val route: ModelRouteKind,
    val reply: String = "",
    val reason: String = ""
)

/**
 * Handles only unambiguous zero-token local shortcuts (English and Hindi).
 * Anything multi-step, conversational, or ambiguous is routed through the
 * structured model decision (`answer` | `act` | `ask_user`) instead of
 * guessing with English-only regexes.
 */
object CommandRouter {

    private val LEADING_FILLERS = Regex(
        "^(?:please|hey|ok|okay|hi|hello|can you|could you|would you|just|kindly|please can you|भाई|यार|कृपया|ज़रा|जरा)\\s+",
        RegexOption.IGNORE_CASE
    )
    private val TRAILING_FILLERS = Regex(
        "\\s+(?:please|for me|now|right now|karo|kar do|kardo|करो|कर दो|दो|ना)$",
        RegexOption.IGNORE_CASE
    )
    private val TRAILING_APP_FILLERS = Regex(
        "\\s+(?:app|application|ऐप|एप्लिकेशन)$",
        RegexOption.IGNORE_CASE
    )

    private val MULTI_STEP_MARKERS = listOf(
        "and", "then", "after", "search", "find", "send", "type", "play", "message",
        "call", "click", "tap", "press", "take", "photo", "picture", "profile", "avatar",
        "selfie", "video", "record", "turn", "set", "check", "scroll", "swipe", "delete",
        "buy", "order", "post", "reply", "write", "read", "show me", "go to",
        "aur", "phir", "bhejo", "kheecho", "lagao", "chala", "chalao", "dhundo", "likho",
        "और", "फिर", "उसके बाद", "सर्च", "खोजो", "चलाओ", "भेजो", "लिखो", "क्लिक", "टैप",
        "दबाओ", "प्रोफाइल", "फोटो", "वीडियो", "स्क्रॉल", "मैसेज", "कॉल"
    )

    private val SETTING_KEYWORDS = listOf(
        "accessibility" to "accessibility",
        "एक्सेसिबिलिटी" to "accessibility",
        "wifi" to "wifi",
        "wi-fi" to "wifi",
        "वाईफाई" to "wifi",
        "वाई-फाई" to "wifi",
        "bluetooth" to "bluetooth",
        "ब्लूटूथ" to "bluetooth",
        "display" to "display",
        "brightness" to "display",
        "डिस्प्ले" to "display",
        "ब्राइटनेस" to "display",
        "sound" to "sound",
        "volume" to "sound",
        "साउंड" to "sound",
        "वॉल्यूम" to "sound",
        "battery" to "battery",
        "बैटरी" to "battery",
        "storage" to "storage",
        "स्टोरेज" to "storage",
        "notifications" to "notifications",
        "notification" to "notifications",
        "नोटिफिकेशन" to "notifications",
        "location" to "location",
        "लोकेशन" to "location",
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
        "apps" to "apps",
        "settings" to "settings",
        "setting" to "settings",
        "सेटिंग्स" to "settings",
        "सेटिंग" to "settings"
    )

    private val QUESTION_PREFIX = Regex(
        "^(?:what|how|why|where|when|does|is|are|can you explain|क्या|कैसे|क्यों|कब|कहाँ|कहां)\\b",
        RegexOption.IGNORE_CASE
    )

    fun matchUnambiguousShortcut(rawCommand: String): LocalRouteMatch? {
        val trimmed = rawCommand.trim()
        if (trimmed.isEmpty()) return null

        if (isClearHighlightCommand(trimmed)) return LocalRouteMatch.ClearHighlight
        if (isContinuePreviousCommand(trimmed)) return LocalRouteMatch.ResumeReply
        if (isScreenshotCommand(trimmed)) return LocalRouteMatch.Screenshot

        matchFlashlight(trimmed)?.let { return it }
        matchVolume(trimmed)?.let { return it }
        matchMediaControl(trimmed)?.let { return it }
        matchBrightness(trimmed)?.let { return it }
        matchSystemPanel(trimmed)?.let { return it }
        matchAlarmOrTimer(trimmed)?.let { return it }
        matchDeviceStatus(trimmed)?.let { return it }

        val closeTarget = extractDirectCloseApp(trimmed)
        if (closeTarget != null) return LocalRouteMatch.CloseApp(closeTarget)

        if (isVisualScreenQuestion(trimmed)) return LocalRouteMatch.VisualScreenQuestion(trimmed)

        val settingKey = extractDirectSetting(trimmed)
        if (settingKey != null) return LocalRouteMatch.OpenSetting(settingKey)

        val openTarget = extractDirectOpenApp(trimmed)
        if (openTarget != null) return LocalRouteMatch.OpenApp(openTarget)

        return null
    }

    fun matchFlashlight(command: String): LocalRouteMatch.Flashlight? {
        val lower = command.trim().lowercase().trimEnd('.', '!', '?', '।')
        if (QUESTION_PREFIX.containsMatchIn(lower) && !lower.contains("kya") && !lower.contains("can you")) return null
        val mentionsLight = lower.contains("flashlight") || lower.contains("flash light") ||
            lower.contains("torch") || lower.contains("टॉर्च") || lower.contains("फ्लैशलाइट") || lower.contains("फ्लैश लाइट")
        if (!mentionsLight) return null
        val turnOff = Regex("\\b(off|disable|close|band|bujha|stop)\\b").containsMatchIn(lower) ||
            lower.contains("बंद") || lower.contains("बुझा") || lower.contains("ऑफ")
        val turnOn = Regex("\\b(on|enable|open|start|jala|jalao|chalu|on karo)\\b").containsMatchIn(lower) ||
            lower.contains("जला") || lower.contains("चालू") || lower.contains("ऑन") || lower.contains("खोल")
        return when {
            turnOff && !turnOn -> LocalRouteMatch.Flashlight(false)
            turnOn && !turnOff -> LocalRouteMatch.Flashlight(true)
            else -> null
        }
    }

    fun matchVolume(command: String): LocalRouteMatch.Volume? {
        val lower = command.trim().lowercase().trimEnd('.', '!', '?', '।')
        val mentionsVol = lower.contains("volume") || lower.contains("awaz") || lower.contains("awaaz") ||
            lower.contains("sound") || lower.contains("आवाज़") || lower.contains("आवाज") || lower.contains("वॉल्यूम") ||
            lower == "mute" || lower == "unmute"
        if (!mentionsVol) return null
        if (lower.contains("setting") || lower.contains("सेटिंग")) return null
        val stream = when {
            lower.contains("ring") || lower.contains("ringer") -> "ring"
            lower.contains("alarm") -> "alarm"
            lower.contains("notif") -> "notif"
            lower.contains("call") -> "call"
            else -> "music"
        }
        val pctMatch = Regex("\\b(\\d{1,3})\\s*%?\\b").find(lower)?.groupValues?.get(1)?.toIntOrNull()
        return when {
            lower.contains("unmute") || lower.contains("अनम्यूट") -> LocalRouteMatch.Volume(stream, "unmute")
            lower.contains("mute") || lower.contains("silent") || lower.contains("म्यूट") -> LocalRouteMatch.Volume(stream, "mute")
            lower.contains("max") || lower.contains("full") || lower.contains("फुल") -> LocalRouteMatch.Volume(stream, "max")
            pctMatch != null && pctMatch in 0..100 -> LocalRouteMatch.Volume(stream, "set", pctMatch)
            Regex("\\b(up|increase|raise|higher|badhao|badha|zyada)\\b").containsMatchIn(lower) || lower.contains("बढ़ा") || lower.contains("तेज") ->
                LocalRouteMatch.Volume(stream, "up")
            Regex("\\b(down|decrease|lower|kam|slow|ghatao)\\b").containsMatchIn(lower) || lower.contains("कम") || lower.contains("धीमा") ->
                LocalRouteMatch.Volume(stream, "down")
            else -> null
        }
    }

    fun matchMediaControl(command: String): LocalRouteMatch.MediaControl? {
        val lower = command.trim().lowercase().trimEnd('.', '!', '?', '।')
        return when {
            lower in setOf("pause", "pause music", "pause song", "stop music", "gaana roko", "गाना रोको") ->
                LocalRouteMatch.MediaControl("pause")
            lower in setOf("resume music", "play music", "play song", "gaana chalao", "गाना चलाओ") ->
                LocalRouteMatch.MediaControl("play")
            lower in setOf("next song", "next track", "skip song", "agla gaana", "अगला गाना") ->
                LocalRouteMatch.MediaControl("next")
            lower in setOf("previous song", "prev song", "last song", "pichla gaana", "पिछला गाना") ->
                LocalRouteMatch.MediaControl("previous")
            else -> null
        }
    }

    fun matchBrightness(command: String): LocalRouteMatch.Brightness? {
        val lower = command.trim().lowercase().trimEnd('.', '!', '?', '।')
        if (!lower.contains("brightness") && !lower.contains("ब्राइटनेस")) return null
        if (lower.contains("setting") || lower.contains("सेटिंग")) return null
        val pct = Regex("\\b(\\d{1,3})\\s*%?\\b").find(lower)?.groupValues?.get(1)?.toIntOrNull()
        return when {
            lower.contains("auto") || lower.contains("ऑटो") -> LocalRouteMatch.Brightness("auto")
            lower.contains("max") || lower.contains("full") -> LocalRouteMatch.Brightness("max")
            lower.contains("min") || lower.contains("lowest") -> LocalRouteMatch.Brightness("min")
            pct != null && pct in 0..100 -> LocalRouteMatch.Brightness("set", pct)
            Regex("\\b(up|increase|raise|higher|badhao)\\b").containsMatchIn(lower) || lower.contains("बढ़ा") -> LocalRouteMatch.Brightness("up")
            Regex("\\b(down|decrease|lower|kam)\\b").containsMatchIn(lower) || lower.contains("कम") -> LocalRouteMatch.Brightness("down")
            else -> null
        }
    }

    fun matchSystemPanel(command: String): LocalRouteMatch? {
        val lower = command.trim().lowercase().trimEnd('.', '!', '?', '।')
        return when (lower) {
            "open notifications", "show notifications", "notifications panel", "नोटिफिकेशन दिखाओ" ->
                LocalRouteMatch.NotificationsPanel
            "quick settings", "open quick settings", "show quick settings", "क्विक सेटिंग्स" ->
                LocalRouteMatch.QuickSettings
            "recents", "recent apps", "open recents", "show recent apps", "रीसेंट ऐप्स" ->
                LocalRouteMatch.Recents
            "lock screen", "lock phone", "lock the phone", "स्क्रीन लॉक करो", "फोन लॉक करो" ->
                LocalRouteMatch.LockScreen
            else -> null
        }
    }

    fun matchAlarmOrTimer(command: String): LocalRouteMatch? {
        val lower = command.trim().lowercase().trimEnd('.', '!', '?', '।')
        if (lower.contains("alarm") || lower.contains("अलार्म")) {
            val m = Regex("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm|a\\.m\\.|p\\.m\\.|baje|बजे)?").find(lower) ?: return null
            var h = m.groupValues[1].toIntOrNull() ?: return null
            val min = m.groupValues[2].toIntOrNull() ?: 0
            val suffix = m.groupValues[3].replace(".", "")
            if (suffix == "pm" && h in 1..11) h += 12
            if (suffix == "am" && h == 12) h = 0
            if (h in 0..23 && min in 0..59) {
                return LocalRouteMatch.SetAlarm(h, min, "")
            }
        }
        if (lower.contains("timer") || lower.contains("टाइमर")) {
            val m = Regex("(\\d{1,4})\\s*(second|sec|seconds|minute|min|minutes|hour|hr|hours|मिनट|सेकंड)").find(lower) ?: return null
            val n = m.groupValues[1].toIntOrNull() ?: return null
            val unit = m.groupValues[2]
            val secs = when {
                unit.startsWith("hour") || unit.startsWith("hr") -> n * 3600
                unit.startsWith("min") || unit.contains("मिनट") -> n * 60
                else -> n
            }
            if (secs in 1..86_400) return LocalRouteMatch.SetTimer(secs, "")
        }
        return null
    }

    fun matchDeviceStatus(command: String): LocalRouteMatch.DeviceStatus? {
        val lower = command.trim().lowercase().trimEnd('.', '!', '?', '।')
        return when {
            lower.contains("battery") || lower.contains("बैटरी") -> {
                if (lower.contains("setting") || lower.contains("सेटिंग") || lower.contains("open") || lower.contains("खोल")) null
                else LocalRouteMatch.DeviceStatus("battery")
            }
            lower in setOf("what time is it", "what's the time", "whats the time", "time", "tell me the time", "time kya hua", "time kya hua hai", "समय क्या हुआ", "कितने बजे हैं") ->
                LocalRouteMatch.DeviceStatus("time")
            lower in setOf("what's the date", "what is the date", "today's date", "date", "aaj kya tarikh hai", "आज क्या तारीख है") ->
                LocalRouteMatch.DeviceStatus("date")
            lower in setOf("device status", "phone status") -> LocalRouteMatch.DeviceStatus("all")
            else -> null
        }
    }

    fun hasMultiStepIntent(rawCommand: String): Boolean {
        val lower = normalizeCommand(rawCommand).lowercase()
        return MULTI_STEP_MARKERS.any { marker ->
            if (marker.any { it in '\u0900'..'\u097F' } || marker.contains(' ')) {
                lower.contains(marker)
            } else {
                Regex("\\b${Regex.escape(marker)}\\b").containsMatchIn(lower)
            }
        }
    }

    fun isStopCommand(rawCommand: String): Boolean {
        val lower = rawCommand.trim().lowercase().trimEnd('.', '!', '?', ',')
        return lower in setOf(
            "stop", "cancel", "abort", "halt", "quit", "never mind", "nevermind", "stop it",
            "stop task", "cancel task", "stop everything",
            "रुको", "रुक जाओ", "बंद करो इसे", "कैंसल", "रद्द करो", "रोको"
        )
    }

    fun isResumeTaskCommand(rawCommand: String): Boolean {
        val lower = rawCommand.trim().lowercase().trimEnd('.', '!', '?', ',')
        return lower in setOf(
            "resume", "resume task", "continue task", "continue", "keep going", "go on",
            "yes continue", "yes, continue", "yes keep going", "carry on",
            "आगे बढ़ो", "जारी रखो", "पूरा करो", "हाँ जारी रखो", "हाँ आगे बढ़ो"
        )
    }

    fun isContinuePreviousCommand(command: String): Boolean {
        val lower = command.trim().lowercase().trimEnd('.', '!', '?')
        return lower in setOf(
            "repeat", "repeat that", "say that again", "what were you saying", "finish talking",
            "फिर से बोलो", "दोहराओ"
        )
    }

    fun isClearHighlightCommand(command: String): Boolean {
        val lower = command.trim().lowercase().trimEnd('.', '!', '?')
        return lower in setOf(
            "clear highlight", "remove highlight", "hide highlight",
            "clear circle", "remove circle", "clear arrow", "remove arrow",
            "clear box", "remove box", "clear drawing",
            "हाईलाइट हटाओ", "सर्कल हटाओ"
        )
    }

    fun isScreenshotCommand(command: String): Boolean {
        val lower = command.trim().lowercase().trimEnd('.', '!', '?')
        if (QUESTION_PREFIX.containsMatchIn(lower)) return false
        val mentionsShot = lower.contains("screenshot") ||
            lower.contains("screen shot") ||
            lower.contains("screen capture") ||
            lower.contains("स्क्रीनशॉट")
        if (!mentionsShot) return false
        val actionHint = Regex("\\b(?:take|took|capture|grab|make|save|get|snap|can\\s+you|could\\s+you|please|lo|le)\\b")
            .containsMatchIn(lower) || lower == "screenshot" || lower == "screen shot"
        return actionHint || lower.contains("स्क्रीनशॉट")
    }

    fun isVisualScreenQuestion(command: String): Boolean {
        val lower = command.lowercase()
        // Exclude imperative screen actions like "click search icon on screen"
        val isImperative = Regex("^(?:click|tap|press|scroll|swipe|open|close|search|type|find|draw|circle|highlight)\\b")
            .containsMatchIn(lower.trim())
        if (isImperative) return false

        val exact = listOf(
            "what's on my screen", "whats on my screen", "what is on my screen",
            "what's on screen", "whats on screen", "what is on screen",
            "what's on the screen", "what is on the screen",
            "describe this screen", "describe my screen", "describe the screen",
            "see my screen", "look at my screen", "check my screen", "view my screen",
            "read this screen", "read the screen", "read my screen", "analyze my screen",
            "what do you see", "what app is open", "which app is open",
            "स्क्रीन पर क्या है", "मेरी स्क्रीन देखो", "स्क्रीन पढ़ो", "ये क्या है स्क्रीन पर"
        )
        if (exact.any { lower.contains(it) }) return true
        return Regex("\\b(?:my|this|the|current)\\s+screen\\b").containsMatchIn(lower) &&
            !Regex("\\b(?:screenshot|screen\\s*shot|brightness|lock|timeout|saver|wallpaper|rotate|record)\\b").containsMatchIn(lower)
    }

    fun extractDirectCloseApp(command: String): String? {
        val cleaned = normalizeCommand(command)
        val lower = cleaned.lowercase()
        if (lower.contains(" and ") || lower.contains(" then ") || lower.contains(" tab ") ||
            lower.contains(" और ") || lower.contains(" फिर ")
        ) {
            return null
        }

        val currentAppPatterns = setOf(
            "close this app", "close current app", "close the app", "close app",
            "exit this app", "exit app", "quit this app", "quit app",
            "इसे बंद करो", "इस ऐप को बंद करो", "ऐप बंद करो"
        )
        if (currentAppPatterns.contains(lower)) {
            return ""
        }

        val engMatch = Regex("^(?:close|exit|quit|shut)\\s+(.{2,28})$", RegexOption.IGNORE_CASE)
            .matchEntire(cleaned)
        if (engMatch != null) {
            return stripTargetNoise(engMatch.groupValues[1])
                .takeIf { it.isNotEmpty() && !it.equals("door", true) && !it.equals("eyes", true) }
        }

        val hiMatch = Regex("^(.{2,28})\\s+(?:बंद|क्लोज़|क्लोज|एग्जिट|band)(?:\\s+(?:करो|कर\\s*दो|कीजिए|karo|kardo))?$", RegexOption.IGNORE_CASE)
            .matchEntire(cleaned)
        if (hiMatch != null) {
            return stripTargetNoise(hiMatch.groupValues[1])
                .takeIf { it.isNotEmpty() }
        }
        return null
    }

    fun isCloseOnlyGoal(command: String): Boolean = extractDirectCloseApp(command) != null

    fun extractDirectSetting(command: String): String? {
        val cleaned = normalizeCommand(command)
        val lower = cleaned.lowercase()
        if (hasMultiStepIntent(cleaned)) return null
        if (Regex("\\b(?:turn|toggle|enable|disable|switch|band|on|off|चालू|ऑन|ऑफ)\\b").containsMatchIn(lower)) {
            return null
        }

        val engOpen = Regex("^(?:open|go to|show|launch|start)\\s+(.{2,32})$", RegexOption.IGNORE_CASE)
            .matchEntire(cleaned)
        val hiOpen = Regex("^(.{2,32})\\s+(?:खोलो|खोलिए|खोलना|ओपन)$")
            .matchEntire(cleaned)

        val target = (engOpen?.groupValues?.get(1) ?: hiOpen?.groupValues?.get(1))
            ?.let { stripTargetNoise(it) }
            ?.lowercase()
            ?: return null

        // Exact or clean setting phrase only (avoid matching "WhatsApp notifications" or "Instagram settings")
        for ((kw, settingKey) in SETTING_KEYWORDS) {
            if (target == kw || target == "$kw settings" || target == "$kw setting" || target == "$kw सेटिंग") {
                return settingKey
            }
        }
        return null
    }

    fun extractDirectOpenApp(command: String): String? {
        val cleaned = normalizeCommand(command)
        val lower = cleaned.lowercase()
        if (hasMultiStepIntent(cleaned)) return null
        if (lower.contains("setting") || lower.contains("सेटिंग")) return null
        if (extractDirectSetting(cleaned) != null) return null

        val engMatch = Regex("^(?:open|launch|start)\\s+(.{2,28})$", RegexOption.IGNORE_CASE)
            .matchEntire(cleaned)
        if (engMatch != null) {
            val candidate = stripTargetNoise(engMatch.groupValues[1])
            return candidate.takeIf { it.isNotEmpty() && !it.contains(",") }
        }

        val hiMatch = Regex("^(.{2,28})\\s+(?:खोलो|खोलिए|खोल\\s*दो|चालू\\s*करो|ओपन\\s*करो|ओपन|kholo|khol|open\\s*karo|chalu\\s*karo)$", RegexOption.IGNORE_CASE)
            .matchEntire(cleaned)
        if (hiMatch != null) {
            val candidate = stripTargetNoise(hiMatch.groupValues[1])
            return candidate.takeIf { it.isNotEmpty() && !it.contains(",") }
        }

        return null
    }

    private fun stripTargetNoise(raw: String): String {
        return raw.trim()
            .replace(Regex("^(?:the|my|a|an)\\s+", RegexOption.IGNORE_CASE), "")
            .replace(TRAILING_APP_FILLERS, "")
            .trim()
    }

    fun isOpenOnlyGoal(command: String): Boolean {
        return extractDirectOpenApp(command) != null || extractDirectSetting(command) != null
    }

    fun normalizeCommand(raw: String): String {
        var s = raw.trim().trimEnd('.', '!', '?', ',', '।')
        repeat(2) {
            val next = s.replace(LEADING_FILLERS, "").trim()
            s = next
        }
        s = s.replace(TRAILING_FILLERS, "").trim()
        s = s.replace(Regex("^(?:the|my|please)\\s+", RegexOption.IGNORE_CASE), "").trim()
        return s
    }

    fun isHindiText(text: String): Boolean = text.any { it in '\u0900'..'\u097F' }

    fun looksLikeYes(command: String): Boolean {
        val lower = command.trim().lowercase().trimEnd('.', '!', '?', ',')
        return lower in setOf(
            "yes", "yeah", "yep", "sure", "ok", "okay", "go ahead", "do it", "proceed",
            "हाँ", "हां", "जी", "ठीक है", "कर दो", "आगे बढ़ो"
        )
    }

    fun looksLikeNo(command: String): Boolean {
        val lower = command.trim().lowercase().trimEnd('.', '!', '?', ',')
        return lower in setOf(
            "no", "nope", "nah", "cancel", "stop", "skip", "dismiss", "don't",
            "नहीं", "मत करो", "रुक जाओ", "बंद करो"
        )
    }

    const val TOOL_CAPABILITIES_SUMMARY = """Available MiDive Android tools (prefer direct APIs over opening Settings!):
- flashlight: Turn torch/flashlight ON or OFF directly via CameraManager.
- volume: Set, raise, lower, mute, unmute, or max media/ring/alarm/notification/call volume directly.
- media: Play, pause, next, previous, or stop media playback directly.
- brightness: Set, raise, lower, min, max, or auto brightness directly (uses Write Settings when granted).
- device_status: Read live time, date, battery %, charging, volume, brightness, Wi-Fi/network, Bluetooth, and free storage.
- set_alarm / set_timer / create_event: Native Android alarms, timers, and calendar event drafts.
- call / draft_sms / draft_email / open_maps / web_search / open_url / share: Native Android intents (drafts never send silently).
- file_op: Scoped file list, search, read, write, append, rename, delete (with confirm), and open inside MiDive/Downloads.
- list_notifications / reply_notification / dismiss_notification: Opt-in NotificationListenerService access (replies need confirm).
- open_app / close_app / open_setting: Launch any installed app, go home from current app, or open 21 Android Settings pages.
- UI & gestures: click_node, tap, long_press, double_tap, swipe_coords, drag, pinch, scroll, wait, read_screen, highlight.
- Text & clipboard: type_text (mode='replace'|'append'|'clear', submit=true/false), clear_text, press_enter, copy_text, paste_text, read_clipboard.
- System: back, home, recents, notifications_panel, quick_settings, lock_screen, take_screenshot.
- Memory: save_memory / forget_memory (including reply language: Auto, English, Hindi, Hinglish).
- Safety: ask_confirm before payments, sending, deleting, calls, installs, or security changes.
Not possible directly: bypassing lock screens, entering passwords/OTPs, force-killing background apps, or reading FLAG_SECURE screens."""
}
