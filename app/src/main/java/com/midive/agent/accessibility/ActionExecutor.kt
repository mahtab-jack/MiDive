package com.midive.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.midive.agent.agent.AgentStateHolder
import com.midive.agent.data.AgentAction
import com.midive.agent.data.HighlightEvent
import com.midive.agent.data.HighlightShape
import com.midive.agent.data.ScreenSnapshot
import com.midive.agent.data.ScrollDirection
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

data class ExecutionResult(
    val success: Boolean,
    val detail: String
)

class ActionExecutor {

    suspend fun execute(
        service: AccessibilityService,
        action: AgentAction,
        snapshot: ScreenSnapshot?
    ): ExecutionResult {
        return when (action) {
            is AgentAction.Tap -> performTap(service, action.x, action.y, snapshot)
            is AgentAction.ClickNode -> performClickNode(service, action.id, snapshot)
            is AgentAction.TypeText -> performTypeText(service, action.id, action.text, snapshot)
            is AgentAction.Scroll -> performScroll(service, action.direction, snapshot)
            is AgentAction.Back -> {
                val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                ExecutionResult(ok, if (ok) "back" else "back failed")
            }
            is AgentAction.Home -> {
                val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                ExecutionResult(ok, if (ok) "home" else "home failed")
            }
            is AgentAction.OpenApp -> performOpenApp(service, action.packageOrName)
            is AgentAction.CloseApp -> performCloseApp(service, action.packageOrName, snapshot)
            is AgentAction.TakeScreenshot -> performTakeScreenshot(service)
            is AgentAction.OpenSetting -> performOpenSetting(service, action.settingName)
            is AgentAction.SaveMemory -> ExecutionResult(true, "Saved memory: ${action.note}")
            is AgentAction.ForgetMemory -> ExecutionResult(true, "Forgot memory: ${action.query}")
            is AgentAction.Highlight -> performHighlight(service, action, snapshot)
            is AgentAction.AskConfirm -> ExecutionResult(true, "awaiting confirmation")
            is AgentAction.Done -> ExecutionResult(true, action.summary)
        }
    }

    private suspend fun performClickNode(
        service: AccessibilityService,
        id: Int,
        snapshot: ScreenSnapshot?
    ): ExecutionResult {
        if (snapshot == null) {
            return ExecutionResult(false, "no screen snapshot")
        }
        val item = snapshot.itemForId(id)
        val node = snapshot.nodeForId(id)
        if (node != null) {
            if (item != null) {
                AgentStateHolder.emitCursorTap(item.centerX.toFloat(), item.centerY.toFloat())
            }
            val clicked = tryClickWithParentFallback(node)
            if (clicked) {
                val label = item?.displayLabel()?.ifBlank { "button" } ?: "button"
                return ExecutionResult(true, "Clicked $label")
            }
        }
        if (item != null) {
            val tapRes = performTap(service, item.centerX, item.centerY, snapshot)
            return if (tapRes.success) {
                ExecutionResult(true, "Tapped ${item.displayLabel()}")
            } else {
                tapRes
            }
        }
        return ExecutionResult(false, "Item not found")
    }

    private fun tryClickWithParentFallback(start: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = start
        var hops = 0
        while (current != null && hops < 4) {
            if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            current = try {
                current.parent
            } catch (_: Exception) {
                null
            }
            hops++
        }
        return start.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private suspend fun performTypeText(
        service: AccessibilityService,
        id: Int,
        text: String,
        snapshot: ScreenSnapshot?
    ): ExecutionResult {
        if (snapshot == null) {
            return ExecutionResult(false, "no screen snapshot")
        }
        val node = snapshot.nodeForId(id)
        val item = snapshot.itemForId(id)
        if (node != null) {
            if (item != null) {
                AgentStateHolder.emitCursorTap(item.centerX.toFloat(), item.centerY.toFloat())
            }
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            if (!node.isFocused && item != null) {
                performTap(service, item.centerX, item.centerY, snapshot)
            }
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (ok) {
                val preview = if (item?.isPassword == true) "password" else text.take(20)
                return ExecutionResult(true, "Typed $preview")
            }
            val focused = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return ExecutionResult(true, "Typed text")
            }
        }
        return ExecutionResult(false, "Could not type")
    }

    private suspend fun performScroll(
        service: AccessibilityService,
        direction: ScrollDirection,
        snapshot: ScreenSnapshot?
    ): ExecutionResult {
        val scrollables = snapshot?.allScrollableNodes().orEmpty()
        val nodeAction = when (direction) {
            ScrollDirection.DOWN, ScrollDirection.RIGHT -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            ScrollDirection.UP, ScrollDirection.LEFT -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        for (scrollable in scrollables) {
            if (scrollable.performAction(nodeAction)) {
                return ExecutionResult(true, "scrolled ${direction.name.lowercase()}")
            }
        }

        val w = (snapshot?.screenWidth ?: service.resources.displayMetrics.widthPixels).toFloat()
        val h = (snapshot?.screenHeight ?: service.resources.displayMetrics.heightPixels).toFloat()

        val (startX, startY, endX, endY) = when (direction) {
            ScrollDirection.DOWN -> Quad(w * 0.5f, h * 0.74f, w * 0.5f, h * 0.26f)
            ScrollDirection.UP -> Quad(w * 0.5f, h * 0.28f, w * 0.5f, h * 0.76f)
            ScrollDirection.RIGHT -> Quad(w * 0.80f, h * 0.5f, w * 0.20f, h * 0.5f)
            ScrollDirection.LEFT -> Quad(w * 0.20f, h * 0.5f, w * 0.80f, h * 0.5f)
        }

        val ok = dispatchSwipe(service, startX, startY, endX, endY, 320L)
        return ExecutionResult(ok, if (ok) "swiped ${direction.name.lowercase()}" else "scroll failed")
    }

    private suspend fun performTap(
        service: AccessibilityService,
        x: Int,
        y: Int,
        snapshot: ScreenSnapshot?
    ): ExecutionResult {
        val maxW = (snapshot?.screenWidth ?: service.resources.displayMetrics.widthPixels) - 1
        val maxH = (snapshot?.screenHeight ?: service.resources.displayMetrics.heightPixels) - 1
        val safeX = x.coerceIn(1, maxW.coerceAtLeast(1)).toFloat()
        val safeY = y.coerceIn(1, maxH.coerceAtLeast(1)).toFloat()
        val ok = dispatchTap(service, safeX, safeY)
        return ExecutionResult(ok, if (ok) "tapped (${safeX.toInt()}, ${safeY.toInt()})" else "tap failed")
    }

    private fun performOpenApp(
        service: AccessibilityService,
        packageOrName: String
    ): ExecutionResult {
        val target = packageOrName.trim()
        if (target.isEmpty()) return ExecutionResult(false, "empty app name")

        val pm = service.packageManager

        // 1. Direct package launch
        val directIntent = pm.getLaunchIntentForPackage(target)
        if (directIntent != null) {
            directIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            service.startActivity(directIntent)
            return ExecutionResult(true, "opened $target")
        }

        // 2. Match launchable app labels (exact, startsWith, contains)
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val launchables = pm.queryIntentActivities(mainIntent, 0)
        val needle = target.lowercase().replace(Regex("[^a-z0-9\\u0900-\\u097f]+"), "")

        val bestMatch = launchables
            .map { info ->
                val label = info.loadLabel(pm).toString()
                val pkg = info.activityInfo.packageName
                val cleanLabel = label.lowercase().replace(Regex("[^a-z0-9\\u0900-\\u097f]+"), "")
                val cleanPkg = pkg.lowercase()
                val score = when {
                    label.equals(target, ignoreCase = true) -> 100
                    cleanLabel == needle && needle.isNotEmpty() -> 98
                    pkg.equals(target, ignoreCase = true) -> 95
                    label.lowercase().startsWith(target.lowercase()) -> 85
                    cleanLabel.startsWith(needle) && needle.length >= 2 -> 80
                    label.lowercase().contains(target.lowercase()) -> 70
                    cleanLabel.contains(needle) && needle.length >= 3 -> 60
                    cleanPkg.contains(needle) && needle.length >= 3 -> 45
                    else -> 0
                }
                Triple(score, label, pkg)
            }
            .filter { it.first > 0 }
            .maxByOrNull { it.first }

        if (bestMatch != null) {
            val intent = pm.getLaunchIntentForPackage(bestMatch.third)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                return runCatching {
                    service.startActivity(intent)
                    ExecutionResult(true, "opened ${bestMatch.second}")
                }.getOrElse {
                    ExecutionResult(false, "could not open ${bestMatch.second}")
                }
            }
        }

        // 3. Fallback across all installed applications (requires QUERY_ALL_PACKAGES on Android 11+)
        val allApps = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
        val fallbackApp = allApps
            .mapNotNull { appInfo ->
                val launch = pm.getLaunchIntentForPackage(appInfo.packageName) ?: return@mapNotNull null
                val label = pm.getApplicationLabel(appInfo).toString()
                val cleanLabel = label.lowercase().replace(Regex("[^a-z0-9\\u0900-\\u097f]+"), "")
                val score = when {
                    label.equals(target, ignoreCase = true) -> 100
                    cleanLabel == needle && needle.isNotEmpty() -> 95
                    label.lowercase().contains(target.lowercase()) -> 70
                    appInfo.packageName.lowercase().contains(needle) && needle.length >= 3 -> 50
                    else -> 0
                }
                if (score > 0) Triple(score, label, launch) else null
            }
            .maxByOrNull { it.first }

        if (fallbackApp != null) {
            fallbackApp.third.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            return runCatching {
                service.startActivity(fallbackApp.third)
                ExecutionResult(true, "opened ${fallbackApp.second}")
            }.getOrElse {
                ExecutionResult(false, "could not open ${fallbackApp.second}")
            }
        }

        return ExecutionResult(false, "app not found: $target")
    }

    private suspend fun performCloseApp(
        service: AccessibilityService,
        packageOrName: String,
        snapshot: ScreenSnapshot?
    ): ExecutionResult {
        val currentPkg = snapshot?.packageName?.ifBlank { null }
            ?: service.rootInActiveWindow?.packageName?.toString().orEmpty()
        val pm = service.packageManager
        val currentLabel = snapshot?.appLabel?.ifBlank { null }
            ?: runCatching {
                val ai = pm.getApplicationInfo(currentPkg, 0)
                pm.getApplicationLabel(ai).toString()
            }.getOrDefault(currentPkg.substringAfterLast('.'))

        val isLauncher = currentPkg.lowercase().let {
            it.contains("launcher") || it.contains("miui.home") ||
                it.contains("trebuchet") || it.endsWith(".home")
        }
        val target = packageOrName.trim()
        val genericCurrent = target.isEmpty() ||
            target.equals("this app", ignoreCase = true) ||
            target.equals("current app", ignoreCase = true) ||
            target.equals("the app", ignoreCase = true) ||
            target.equals("app", ignoreCase = true)

        if (isLauncher && genericCurrent) {
            return ExecutionResult(true, "Already on home screen")
        }

        val matchesCurrent = !isLauncher && (
            genericCurrent ||
                currentLabel.contains(target, ignoreCase = true) ||
                currentPkg.contains(target.replace(" ", ""), ignoreCase = true)
            )

        if (matchesCurrent) {
            val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            delay(280L)
            val afterPkg = service.rootInActiveWindow?.packageName?.toString().orEmpty()
            val closed = ok || (afterPkg.isNotBlank() && afterPkg != currentPkg)
            val label = currentLabel.ifBlank { target.ifBlank { "app" } }
            return if (closed) {
                ExecutionResult(true, "Closed $label")
            } else {
                ExecutionResult(false, "Could not close $label")
            }
        }

        // If target app isn't currently on screen, check if we're already on Home so we report honestly
        return if (isLauncher) {
            ExecutionResult(true, "$target is not open")
        } else {
            val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            delay(240L)
            if (ok) ExecutionResult(true, "Closed $currentLabel")
            else ExecutionResult(false, "Could not close $target")
        }
    }

    private suspend fun performTakeScreenshot(service: AccessibilityService): ExecutionResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return ExecutionResult(false, "Screenshot requires Android 9 or newer")
        }
        AgentStateHolder.setCapturingScreen(true)
        delay(120L)
        return try {
            val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT)
            delay(220L)
            ExecutionResult(ok, if (ok) "Screenshot taken" else "Could not take screenshot")
        } finally {
            AgentStateHolder.setCapturingScreen(false)
        }
    }

    private fun performOpenSetting(
        service: AccessibilityService,
        rawName: String
    ): ExecutionResult {
        val key = rawName.trim().lowercase()
        val (action, label) = resolveSettingIntent(key)
        return runCatching {
            val intent = Intent(action).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            service.startActivity(intent)
            ExecutionResult(true, "Opened $label")
        }.getOrElse {
            // Fallback to main Settings app
            runCatching {
                val fallback = Intent(android.provider.Settings.ACTION_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                service.startActivity(fallback)
                ExecutionResult(true, "Opened Settings")
            }.getOrElse {
                ExecutionResult(false, "Could not open $label")
            }
        }
    }

    private fun resolveSettingIntent(key: String): Pair<String, String> {
        return when {
            key.contains("accessib") -> android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS to "Accessibility"
            key.contains("wifi") || key.contains("wi-fi") -> android.provider.Settings.ACTION_WIFI_SETTINGS to "Wi-Fi settings"
            key.contains("bluetooth") -> android.provider.Settings.ACTION_BLUETOOTH_SETTINGS to "Bluetooth settings"
            key.contains("display") || key.contains("brightness") || key.contains("screen") -> android.provider.Settings.ACTION_DISPLAY_SETTINGS to "Display settings"
            key.contains("sound") || key.contains("volume") || key.contains("audio") -> android.provider.Settings.ACTION_SOUND_SETTINGS to "Sound settings"
            key.contains("battery") || key.contains("power") -> android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS to "Battery settings"
            key.contains("storage") || key.contains("memory") -> android.provider.Settings.ACTION_INTERNAL_STORAGE_SETTINGS to "Storage settings"
            key.contains("notif") -> android.provider.Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS to "Notifications"
            key.contains("location") || key.contains("gps") -> android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS to "Location settings"
            key.contains("developer") || key.contains("usb debug") -> android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS to "Developer options"
            key.contains("app") -> android.provider.Settings.ACTION_APPLICATION_SETTINGS to "Apps settings"
            key.contains("date") || key.contains("time") -> android.provider.Settings.ACTION_DATE_SETTINGS to "Date & Time"
            key.contains("lang") || key.contains("locale") -> android.provider.Settings.ACTION_LOCALE_SETTINGS to "Language settings"
            key.contains("security") || key.contains("lock") -> android.provider.Settings.ACTION_SECURITY_SETTINGS to "Security settings"
            key.contains("network") || key.contains("mobile") || key.contains("data") -> android.provider.Settings.ACTION_WIRELESS_SETTINGS to "Network settings"
            key.contains("airplane") || key.contains("flight") -> android.provider.Settings.ACTION_AIRPLANE_MODE_SETTINGS to "Airplane mode"
            key.contains("about") -> android.provider.Settings.ACTION_DEVICE_INFO_SETTINGS to "About phone"
            key.contains("privacy") -> android.provider.Settings.ACTION_PRIVACY_SETTINGS to "Privacy settings"
            key.contains("overlay") -> android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION to "Overlay settings"
            key.contains("keyboard") || key.contains("input") -> android.provider.Settings.ACTION_INPUT_METHOD_SETTINGS to "Keyboard settings"
            else -> android.provider.Settings.ACTION_SETTINGS to "Settings"
        }
    }

    private fun performHighlight(
        service: AccessibilityService,
        action: AgentAction.Highlight,
        snapshot: ScreenSnapshot?
    ): ExecutionResult {
        val screenW = (snapshot?.screenWidth ?: service.resources.displayMetrics.widthPixels).toFloat()
        val screenH = (snapshot?.screenHeight ?: service.resources.displayMetrics.heightPixels).toFloat()
        val density = service.resources.displayMetrics.density
        val item = action.id?.let { snapshot?.itemForId(it) }

        val targetLeft: Float
        val targetTop: Float
        val targetRight: Float
        val targetBottom: Float
        if (item != null) {
            targetLeft = item.bounds.left.toFloat()
            targetTop = item.bounds.top.toFloat()
            targetRight = item.bounds.right.toFloat()
            targetBottom = item.bounds.bottom.toFloat()
        } else if (action.width > 0 && action.height > 0) {
            val halfW = action.width / 2f
            val halfH = action.height / 2f
            targetLeft = (action.x - halfW).coerceIn(0f, screenW)
            targetTop = (action.y - halfH).coerceIn(0f, screenH)
            targetRight = (action.x + halfW).coerceIn(0f, screenW)
            targetBottom = (action.y + halfH).coerceIn(0f, screenH)
        } else {
            val r = 42f * density
            val cx = action.x.toFloat().coerceIn(r, (screenW - r).coerceAtLeast(r))
            val cy = action.y.toFloat().coerceIn(r, (screenH - r).coerceAtLeast(r))
            targetLeft = cx - r
            targetTop = cy - r
            targetRight = cx + r
            targetBottom = cy + r
        }

        val cx = (targetLeft + targetRight) / 2f
        val cy = (targetTop + targetBottom) / 2f
        val (startL, startT, endX, endY) = if (action.shape == HighlightShape.ARROW) {
            if (action.endX > 0 && action.endY > 0 && action.x > 0 && action.y > 0) {
                listOf(action.x.toFloat(), action.y.toFloat(), action.endX.toFloat(), action.endY.toFloat())
            } else {
                // Default arrow approaches cleanly from above/side toward the target element
                val offset = 110f * density
                val sx = if (cx > screenW * 0.5f) (cx - offset * 0.65f).coerceAtLeast(36f) else (cx + offset * 0.65f).coerceAtMost(screenW - 36f)
                val sy = if (cy > screenH * 0.35f) (targetTop - offset * 0.85f).coerceAtLeast(60f) else (targetBottom + offset * 0.85f).coerceAtMost(screenH - 60f)
                listOf(sx, sy, cx, cy)
            }
        } else {
            listOf(targetLeft, targetTop, targetRight, targetBottom)
        }

        val chipLabel = action.label.trim().ifBlank {
            if (action.shape == HighlightShape.ARROW) "Click here" else (item?.displayLabel()?.take(20).orEmpty())
        }
        val event = HighlightEvent(
            shape = action.shape,
            left = startL,
            top = startT,
            right = if (action.shape == HighlightShape.ARROW) endX else targetRight,
            bottom = if (action.shape == HighlightShape.ARROW) endY else targetBottom,
            endX = endX,
            endY = endY,
            label = chipLabel
        )
        AgentStateHolder.emitHighlight(event)
        return ExecutionResult(true, "Highlighted ${chipLabel.ifBlank { action.shape.name.lowercase() }}")
    }

    private suspend fun dispatchTap(
        service: AccessibilityService,
        x: Float,
        y: Float
    ): Boolean {
        AgentStateHolder.emitCursorTap(x, y)
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 65L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureAwait(service, gesture)
    }

    private suspend fun dispatchSwipe(
        service: AccessibilityService,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long
    ): Boolean {
        AgentStateHolder.emitCursorSwipe(x1, y1, x2, y2)
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureAwait(service, gesture)
    }

    private suspend fun dispatchGestureAwait(
        service: AccessibilityService,
        gesture: GestureDescription
    ): Boolean {
        return withTimeoutOrNull(2_000L) {
            suspendCancellableCoroutine { cont ->
                val dispatched = service.dispatchGesture(
                    gesture,
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                    null
                )
                if (!dispatched && cont.isActive) {
                    cont.resume(false)
                }
            }
        } ?: false
    }

    private data class Quad(val x1: Float, val y1: Float, val x2: Float, val y2: Float)
}
