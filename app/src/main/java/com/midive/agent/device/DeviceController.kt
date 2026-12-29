package com.midive.agent.device

import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.Settings
import android.view.KeyEvent
import com.midive.agent.accessibility.ExecutionResult
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Direct native Android hardware, audio, status, clipboard, and intent controller.
 * Executes real APIs directly without fumbling through Settings UI whenever possible.
 */
object DeviceController {

    @Volatile
    private var torchEnabledState: Boolean? = null

    fun setFlashlight(context: Context, enabled: Boolean): ExecutionResult {
        return runCatching {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = cm.cameraIdList.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                hasFlash && facing == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return ExecutionResult(false, "This device has no flashlight", method = "camera_manager")

            cm.setTorchMode(cameraId, enabled)
            torchEnabledState = enabled
            ExecutionResult(
                success = true,
                detail = if (enabled) "Flashlight turned on" else "Flashlight turned off",
                method = "camera_manager_torch"
            )
        }.getOrElse { err ->
            ExecutionResult(false, "Could not control flashlight: ${err.message?.take(60) ?: "error"}", method = "camera_manager_torch")
        }
    }

    fun toggleFlashlight(context: Context): ExecutionResult {
        val next = !(torchEnabledState ?: false)
        return setFlashlight(context, next)
    }

    fun controlVolume(
        context: Context,
        streamName: String,
        action: String,
        percent: Int?
    ): ExecutionResult {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = when (streamName.lowercase()) {
            "ring", "ringer", "ringtone" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            "notif", "notification", "notifications" -> AudioManager.STREAM_NOTIFICATION
            "call", "voice" -> AudioManager.STREAM_VOICE_CALL
            else -> AudioManager.STREAM_MUSIC
        }
        val streamLabel = when (stream) {
            AudioManager.STREAM_RING -> "Ring"
            AudioManager.STREAM_ALARM -> "Alarm"
            AudioManager.STREAM_NOTIFICATION -> "Notification"
            AudioManager.STREAM_VOICE_CALL -> "Call"
            else -> "Media"
        }

        return runCatching {
            val max = audio.getStreamMaxVolume(stream).coerceAtLeast(1)
            val current = audio.getStreamVolume(stream)
            when (action.lowercase()) {
                "mute", "silent" -> {
                    if (stream == AudioManager.STREAM_RING && !hasDndAccess(context)) {
                        audio.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                    } else {
                        audio.setStreamVolume(stream, 0, AudioManager.FLAG_SHOW_UI)
                    }
                    ExecutionResult(true, "$streamLabel volume muted (0%)", method = "audio_manager")
                }
                "unmute" -> {
                    val target = (max * 0.5f).toInt().coerceAtLeast(1)
                    if (current == 0) audio.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI)
                    else audio.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                    val pct = (audio.getStreamVolume(stream) * 100) / max
                    ExecutionResult(true, "$streamLabel volume unmuted ($pct%)", method = "audio_manager")
                }
                "max" -> {
                    audio.setStreamVolume(stream, max, AudioManager.FLAG_SHOW_UI)
                    ExecutionResult(true, "$streamLabel volume set to 100%", method = "audio_manager")
                }
                "up", "increase", "raise" -> {
                    val step = (max / 5).coerceAtLeast(1)
                    val target = (current + step).coerceAtMost(max)
                    audio.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI)
                    val pct = (audio.getStreamVolume(stream) * 100) / max
                    ExecutionResult(true, "$streamLabel volume raised to $pct%", method = "audio_manager")
                }
                "down", "decrease", "lower" -> {
                    val step = (max / 5).coerceAtLeast(1)
                    val target = (current - step).coerceAtLeast(0)
                    audio.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI)
                    val pct = (audio.getStreamVolume(stream) * 100) / max
                    ExecutionResult(true, "$streamLabel volume lowered to $pct%", method = "audio_manager")
                }
                "set" -> {
                    val targetPct = (percent ?: 50).coerceIn(0, 100)
                    val targetVol = ((targetPct / 100f) * max).toInt().coerceIn(0, max)
                    audio.setStreamVolume(stream, targetVol, AudioManager.FLAG_SHOW_UI)
                    val actualPct = (audio.getStreamVolume(stream) * 100) / max
                    ExecutionResult(true, "$streamLabel volume set to $actualPct%", method = "audio_manager")
                }
                else -> {
                    val pct = (current * 100) / max
                    ExecutionResult(true, "$streamLabel volume is at $pct%", method = "audio_manager")
                }
            }
        }.getOrElse { err ->
            ExecutionResult(false, "Could not change volume: ${err.message?.take(50) ?: "restricted"}", method = "audio_manager")
        }
    }

    fun mediaControl(context: Context, command: String): ExecutionResult {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val (keyCode, label) = when (command.lowercase().trim()) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY to "Resumed playback"
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE to "Paused media"
            "next", "skip" -> KeyEvent.KEYCODE_MEDIA_NEXT to "Skipped to next track"
            "previous", "prev", "back" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS to "Went to previous track"
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP to "Stopped media"
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE to "Toggled play/pause"
        }
        return runCatching {
            val now = SystemClock.uptimeMillis()
            audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            audio.dispatchMediaKeyEvent(KeyEvent(now, now + 10L, KeyEvent.ACTION_UP, keyCode, 0))
            ExecutionResult(true, label, method = "media_key_event")
        }.getOrElse {
            ExecutionResult(false, "Could not send media control", method = "media_key_event")
        }
    }

    fun setBrightness(context: Context, mode: String, percent: Int?): ExecutionResult {
        if (!Settings.System.canWrite(context)) {
            val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
            return ExecutionResult(
                success = false,
                detail = "Allow Modify system settings for MiDive to change brightness directly.",
                method = "write_settings_required"
            )
        }
        return runCatching {
            val cr = context.contentResolver
            val current = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128).coerceIn(0, 255)
            val target = when (mode.lowercase()) {
                "auto" -> {
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
                    return ExecutionResult(true, "Auto brightness enabled", method = "settings_system")
                }
                "up", "increase", "higher" -> (current + 51).coerceAtMost(255)
                "down", "decrease", "lower" -> (current - 51).coerceAtLeast(10)
                "max" -> 255
                "min", "low" -> 20
                else -> (((percent ?: 50).coerceIn(5, 100) / 100f) * 255).toInt().coerceIn(5, 255)
            }
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, target)
            val pct = (target * 100) / 255
            ExecutionResult(true, "Brightness set to $pct%", method = "settings_system")
        }.getOrElse {
            ExecutionResult(false, "Could not adjust brightness", method = "settings_system")
        }
    }

    fun getDeviceStatus(context: Context, topic: String = "all"): ExecutionResult {
        val t = topic.lowercase().trim()
        val parts = mutableListOf<String>()

        if (t == "all" || t.contains("time") || t.contains("clock")) {
            val timeStr = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
            parts.add("Time is $timeStr")
        }
        if (t == "all" || t.contains("date") || t.contains("day")) {
            val dateStr = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.getDefault()).format(Date())
            parts.add("Today is $dateStr")
        }
        if (t == "all" || t.contains("battery") || t.contains("charge") || t.contains("power")) {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
            if (pct >= 0) {
                parts.add("Battery is at $pct%${if (charging) " (charging)" else ""}")
            }
        }
        if (t == "all" || t.contains("volume") || t.contains("sound")) {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val mMax = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val mPct = (audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100) / mMax
            val rMax = audio.getStreamMaxVolume(AudioManager.STREAM_RING).coerceAtLeast(1)
            val rPct = (audio.getStreamVolume(AudioManager.STREAM_RING) * 100) / rMax
            parts.add("Media volume $mPct%, ring volume $rPct%")
        }
        if (t == "all" || t.contains("bright")) {
            val b = runCatching { Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS) }.getOrNull()
            if (b != null) parts.add("Brightness ${(b * 100) / 255}%")
        }
        if (t == "all" || t.contains("network") || t.contains("wifi") || t.contains("internet")) {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            val netLabel = when {
                caps == null -> "Offline"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Connected to Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Connected to mobile data"
                else -> "Connected"
            }
            parts.add(netLabel)
        }
        if (t == "all" || t.contains("bluetooth")) {
            val bt = runCatching {
                val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
                mgr.adapter?.isEnabled
            }.getOrNull()
            if (bt != null) parts.add(if (bt) "Bluetooth is on" else "Bluetooth is off")
        }
        if (t == "all" || t.contains("storage") || t.contains("space")) {
            runCatching {
                val stat = StatFs(Environment.getDataDirectory().path)
                val freeGb = stat.availableBytes / (1024.0 * 1024.0 * 1024.0)
                val totalGb = stat.totalBytes / (1024.0 * 1024.0 * 1024.0)
                parts.add(String.format(Locale.US, "Storage: %.1f GB free of %.1f GB", freeGb, totalGb))
            }
        }

        val detail = if (parts.isEmpty()) "Could not read device status" else parts.joinToString(". ")
        return ExecutionResult(parts.isNotEmpty(), detail, method = "device_status")
    }

    fun copyToClipboard(context: Context, text: String): ExecutionResult {
        return runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("MiDive", text))
            ExecutionResult(true, "Copied to clipboard", method = "clipboard_write")
        }.getOrElse {
            ExecutionResult(false, "Could not copy to clipboard", method = "clipboard_write")
        }
    }

    fun readClipboard(context: Context): ExecutionResult {
        return runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
            if (text.isBlank()) ExecutionResult(true, "Clipboard is empty", method = "clipboard_read")
            else ExecutionResult(true, "Clipboard: ${text.take(500)}", method = "clipboard_read")
        }.getOrElse {
            ExecutionResult(false, "Could not read clipboard", method = "clipboard_read")
        }
    }

    fun setAlarm(context: Context, hour: Int, minute: Int, message: String): ExecutionResult {
        val safeHour = hour.coerceIn(0, 23)
        val safeMin = minute.coerceIn(0, 59)
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, safeHour)
            putExtra(AlarmClock.EXTRA_MINUTES, safeMin)
            if (message.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, message.take(80))
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return launchIntent(context, intent, "Alarm set for %02d:%02d%s".format(safeHour, safeMin, if (message.isNotBlank()) " ($message)" else ""), "alarm_intent")
    }

    fun setTimer(context: Context, seconds: Int, message: String): ExecutionResult {
        val safeSeconds = seconds.coerceIn(1, 86_400)
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, safeSeconds)
            if (message.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, message.take(80))
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val label = if (safeSeconds >= 60 && safeSeconds % 60 == 0) "${safeSeconds / 60} min" else "${safeSeconds}s"
        return launchIntent(context, intent, "Timer set for $label", "timer_intent")
    }

    fun createCalendarEvent(
        context: Context,
        title: String,
        startMs: Long?,
        endMs: Long?,
        location: String,
        description: String
    ): ExecutionResult {
        val start = startMs ?: (Calendar.getInstance().apply { add(Calendar.HOUR_OF_DAY, 1); set(Calendar.MINUTE, 0) }.timeInMillis)
        val end = endMs ?: (start + 3_600_000L)
        val intent = Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            putExtra(CalendarContract.Events.TITLE, title.ifBlank { "Event" })
            putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, start)
            putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end)
            if (location.isNotBlank()) putExtra(CalendarContract.Events.EVENT_LOCATION, location)
            if (description.isNotBlank()) putExtra(CalendarContract.Events.DESCRIPTION, description)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return launchIntent(context, intent, "Opened calendar event draft: $title", "calendar_intent")
    }

    fun dialNumber(context: Context, number: String): ExecutionResult {
        val clean = number.replace(Regex("[^+0-9*#]"), "")
        if (clean.isBlank()) return ExecutionResult(false, "Missing phone number", method = "dial_intent")
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$clean")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return launchIntent(context, intent, "Opened dialer for $clean", "dial_intent")
    }

    fun draftSms(context: Context, number: String, body: String): ExecutionResult {
        val clean = number.replace(Regex("[^+0-9]"), "")
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$clean")).apply {
            putExtra("sms_body", body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return launchIntent(context, intent, "Opened SMS draft${if (clean.isNotBlank()) " to $clean" else ""}", "sms_intent")
    }

    fun draftEmail(context: Context, to: String, subject: String, body: String): ExecutionResult {
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).apply {
            if (to.isNotBlank()) putExtra(Intent.EXTRA_EMAIL, arrayOf(to.trim()))
            if (subject.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, subject)
            if (body.isNotBlank()) putExtra(Intent.EXTRA_TEXT, body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return launchIntent(context, intent, "Opened email draft${if (to.isNotBlank()) " to $to" else ""}", "email_intent")
    }

    fun openMaps(context: Context, query: String, navigate: Boolean): ExecutionResult {
        val q = query.trim()
        if (q.isEmpty()) return ExecutionResult(false, "Missing map destination", method = "maps_intent")
        val uri = if (navigate) Uri.parse("google.navigation:q=${Uri.encode(q)}")
        else Uri.parse("geo:0,0?q=${Uri.encode(q)}")
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return launchIntent(context, intent, if (navigate) "Started navigation to $q" else "Opened maps for $q", "maps_intent")
    }

    fun webSearch(context: Context, query: String): ExecutionResult {
        val q = query.trim()
        if (q.isEmpty()) return ExecutionResult(false, "Missing search query", method = "web_search")
        val url = "https://www.google.com/search?q=${Uri.encode(q)}"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return launchIntent(context, intent, "Searched web for \"$q\"", "web_search_intent")
    }

    fun openUrl(context: Context, rawUrl: String): ExecutionResult {
        val trimmed = rawUrl.trim()
        val withScheme = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) trimmed else "https://$trimmed"
        val parsed = runCatching { Uri.parse(withScheme) }.getOrNull()
        val scheme = parsed?.scheme?.lowercase().orEmpty()
        if (parsed == null || (scheme != "http" && scheme != "https") || parsed.host.isNullOrBlank()) {
            return ExecutionResult(false, "Invalid web URL", method = "url_intent")
        }
        val intent = Intent(Intent.ACTION_VIEW, parsed).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return launchIntent(context, intent, "Opened ${parsed.host}", "url_intent")
    }

    fun shareText(context: Context, text: String, subject: String = ""): ExecutionResult {
        if (text.isBlank()) return ExecutionResult(false, "Nothing to share", method = "share_intent")
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            if (subject.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, subject)
        }
        val chooser = Intent.createChooser(send, "Share").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return launchIntent(context, chooser, "Opened share sheet", "share_intent")
    }

    private fun hasDndAccess(context: Context): Boolean {
        return runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            Build.VERSION.SDK_INT < Build.VERSION_CODES.M || nm.isNotificationPolicyAccessGranted
        }.getOrDefault(false)
    }

    private fun launchIntent(context: Context, intent: Intent, successMsg: String, method: String): ExecutionResult {
        return runCatching {
            context.startActivity(intent)
            ExecutionResult(true, successMsg, method = method)
        }.getOrElse { err ->
            ExecutionResult(false, "No app available for this action (${err.javaClass.simpleName})", method = method)
        }
    }
}
