package com.midive.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.midive.agent.agent.AgentStateHolder
import com.midive.agent.data.AgentAction
import com.midive.agent.data.HighlightEvent
import com.midive.agent.data.HighlightShape
import com.midive.agent.data.ScreenSnapshot
import com.midive.agent.data.ScrollDirection
import com.midive.agent.device.DeviceController
import com.midive.agent.device.FileController
import com.midive.agent.notifications.MiDiveNotificationListener
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

data class ExecutionResult(
    val success: Boolean,
    val detail: String,
    val method: String = "",
    val fallbackChain: List<String> = emptyList()
)

class ActionExecutor {

    suspend fun execute(
        service: AccessibilityService,
        action: AgentAction,
        snapshot: ScreenSnapshot?
    ): ExecutionResult {
        return when (action) {
            is AgentAction.Tap -> performTap(service, action.x, action.y, snapshot, method = "gesture_tap")
            is AgentAction.ClickNode -> performClickNode(service, action.id, snapshot)
            is AgentAction.TypeText -> performTypeText(service, action.id, action.text, action.submit, action.mode, snapshot)
            is AgentAction.ClearText -> performClearText(service, action.id, snapshot)
            is AgentAction.PressEnter -> performPressEnter(service)
            is AgentAction.LongPress -> performLongPress(service, action, snapshot)
            is AgentAction.DoubleTap -> performDoubleTap(service, action, snapshot)
            is AgentAction.Swipe -> performCustomSwipe(service, action, snapshot, isDrag = false)
            is AgentAction.Drag -> performCustomSwipe(
                service,
                AgentAction.Swipe(action.x1, action.y1, action.x2, action.y2, action.durationMs, action.coordSpace, action.thought),
                snapshot,
                isDrag = true
            )
            is AgentAction.Pinch -> performPinch(service, action, snapshot)
            is AgentAction.CopyText -> performCopyText(service, action, snapshot)
            is AgentAction.PasteText -> performPasteText(service, action, snapshot)
            is AgentAction.ReadClipboard -> DeviceController.readClipboard(service)
            is AgentAction.ReadScreen -> performReadScreen(snapshot)
            is AgentAction.Wait -> performWait(action.ms, action.reason)
            is AgentAction.Scroll -> performScroll(service, action.direction, snapshot)
            is AgentAction.Back -> {
                val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                ExecutionResult(ok, if (ok) "back" else "back failed", method = "global_action")
            }
            is AgentAction.Home -> {
                val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                ExecutionResult(ok, if (ok) "home" else "home failed", method = "global_action")
            }
            is AgentAction.Recents -> {
                val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
                ExecutionResult(ok, if (ok) "Opened recents" else "Recents failed", method = "global_action")
            }
            is AgentAction.NotificationsPanel -> {
                val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                ExecutionResult(ok, if (ok) "Opened notifications panel" else "Failed to open notifications", method = "global_action")
            }
            is AgentAction.QuickSettings -> {
                val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
                ExecutionResult(ok, if (ok) "Opened quick settings" else "Failed to open quick settings", method = "global_action")
            }
            is AgentAction.LockScreen -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
                    ExecutionResult(ok, if (ok) "Screen locked" else "Could not lock screen", method = "global_action")
                } else {
                    ExecutionResult(false, "Lock screen requires Android 9+", method = "global_action")
                }
            }
            is AgentAction.Flashlight -> DeviceController.setFlashlight(service, action.enabled)
            is AgentAction.Volume -> DeviceController.controlVolume(service, action.stream, action.operation, action.percent)
            is AgentAction.MediaControl -> DeviceController.mediaControl(service, action.command)
            is AgentAction.Brightness -> DeviceController.setBrightness(service, action.mode, action.percent)
            is AgentAction.DeviceStatus -> DeviceController.getDeviceStatus(service, action.topic)
            is AgentAction.SetAlarm -> DeviceController.setAlarm(service, action.hour, action.minute, action.message)
            is AgentAction.SetTimer -> DeviceController.setTimer(service, action.seconds, action.message)
            is AgentAction.CreateCalendarEvent -> DeviceController.createCalendarEvent(
                service, action.title, action.startMs, action.endMs, action.location, action.description
            )
            is AgentAction.CallNumber -> DeviceController.dialNumber(service, action.number)
            is AgentAction.DraftSms -> DeviceController.draftSms(service, action.number, action.body)
            is AgentAction.DraftEmail -> DeviceController.draftEmail(service, action.to, action.subject, action.body)
            is AgentAction.OpenMaps -> DeviceController.openMaps(service, action.query, action.navigate)
            is AgentAction.WebSearch -> DeviceController.webSearch(service, action.query)
            is AgentAction.OpenUrl -> DeviceController.openUrl(service, action.url)
            is AgentAction.ShareText -> DeviceController.shareText(service, action.text, action.subject)
            is AgentAction.FileOp -> performFileOp(service, action)
            is AgentAction.ListNotifications -> performListNotifications(action.appFilter)
            is AgentAction.ReplyNotification -> performReplyNotification(action.target, action.message)
            is AgentAction.DismissNotification -> performDismissNotification(action.target)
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

    private suspend fun performWait(ms: Int, reason: String): ExecutionResult {
        val safeMs = ms.coerceIn(250, 5_000)
        delay(safeMs.toLong())
        val suffix = reason.trim().take(48).let { if (it.isNotEmpty()) " ($it)" else "" }
        return ExecutionResult(true, "Waited ${safeMs}ms$suffix", method = "wait")
    }

    private suspend fun performClickNode(
        service: AccessibilityService,
        id: Int,
        snapshot: ScreenSnapshot?
    ): ExecutionResult {
        if (snapshot == null) {
            return ExecutionResult(false, "no screen snapshot", method = "missing_snapshot")
        }
        val item = snapshot.itemForId(id)
        val cachedNode = snapshot.nodeForId(id)
        val attempts = mutableListOf<String>()

        val liveNode = if (item != null && service is MiDiveAccessibilityService) {
            service.refreshNodeFor(item, cachedNode)
        } else {
            cachedNode
        }

        val label = item?.displayLabel()?.ifBlank { "button" } ?: "button"

        if (liveNode != null) {
            val liveRect = Rect()
            liveNode.getBoundsInScreen(liveRect)
            val cx = if (liveRect.width() > 0) liveRect.centerX() else (item?.centerX ?: 0)
            val cy = if (liveRect.height() > 0) liveRect.centerY() else (item?.centerY ?: 0)
            if (cx > 0 && cy > 0) {
                AgentStateHolder.emitCursorTap(cx.toFloat(), cy.toFloat())
            }

            // 1. Direct node click
            if (liveNode.isClickable && liveNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return ExecutionResult(true, "Clicked $label", method = "node_click", fallbackChain = attempts)
            }
            attempts.add("node_click_fail")

            // 2. Clickable parent ancestor (up to 6 hops)
            val parentHop = tryClickParentAncestors(liveNode, maxHops = 6)
            if (parentHop > 0) {
                attempts.add("parent_click_h$parentHop")
                return ExecutionResult(true, "Clicked $label", method = "parent_click", fallbackChain = attempts)
            }
            attempts.add("parent_click_fail")

            // 3. Try scroll-into-view if node appears clipped/off-screen, then click again
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && (liveRect.top <= 0 || liveRect.bottom >= snapshot.screenHeight)) {
                val shown = liveNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
                attempts.add(if (shown) "show_on_screen_ok" else "show_on_screen_fail")
                if (shown) {
                    delay(200L)
                    liveNode.refresh()
                    if (liveNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return ExecutionResult(true, "Clicked $label", method = "scroll_into_view+node_click", fallbackChain = attempts)
                    }
                    liveNode.getBoundsInScreen(liveRect)
                }
            }

            // 4. Gesture tap at refreshed center
            if (cx > 0 && cy > 0) {
                val tapX = if (liveRect.width() > 0) liveRect.centerX() else cx
                val tapY = if (liveRect.height() > 0) liveRect.centerY() else cy
                val tapRes = performTap(service, tapX, tapY, snapshot, method = "gesture_tap")
                attempts.add(if (tapRes.success) "gesture_tap_ok" else "gesture_tap_fail")
                return if (tapRes.success) {
                    ExecutionResult(true, "Tapped $label", method = "gesture_tap", fallbackChain = attempts)
                } else {
                    tapRes.copy(fallbackChain = attempts)
                }
            }
        }

        if (item != null) {
            attempts.add("stale_node_fallback_tap")
            val tapRes = performTap(service, item.centerX, item.centerY, snapshot, method = "cached_bounds_tap")
            return if (tapRes.success) {
                ExecutionResult(true, "Tapped $label", method = "cached_bounds_tap", fallbackChain = attempts)
            } else {
                tapRes.copy(fallbackChain = attempts)
            }
        }
        return ExecutionResult(false, "Item #$id not found on current screen", method = "not_found", fallbackChain = attempts)
    }

    private fun tryClickParentAncestors(start: AccessibilityNodeInfo, maxHops: Int): Int {
        var current: AccessibilityNodeInfo? = runCatching { start.parent }.getOrNull()
        var hops = 1
        while (current != null && hops <= maxHops) {
            if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return hops
            }
            current = runCatching { current.parent }.getOrNull()
            hops++
        }
        return if (start.performAction(AccessibilityNodeInfo.ACTION_CLICK)) 0 else -1
    }

    private suspend fun performTypeText(
        service: AccessibilityService,
        id: Int,
        text: String,
        submit: Boolean,
        mode: String,
        snapshot: ScreenSnapshot?
    ): ExecutionResult {
        if (snapshot == null) {
            return ExecutionResult(false, "no screen snapshot", method = "missing_snapshot")
        }
        val item = snapshot.itemForId(id)
        val cachedNode = snapshot.nodeForId(id)
        val attempts = mutableListOf<String>()

        var node = if (item != null && service is MiDiveAccessibilityService) {
            service.refreshNodeFor(item, cachedNode)
        } else {
            cachedNode
        } ?: service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

        if (node == null) {
            return ExecutionResult(false, "Input field not found", method = "not_found")
        }

        val liveRect = Rect()
        node.getBoundsInScreen(liveRect)
        val cx = if (liveRect.width() > 0) liveRect.centerX() else (item?.centerX ?: 0)
        val cy = if (liveRect.height() > 0) liveRect.centerY() else (item?.centerY ?: 0)
        if (cx > 0 && cy > 0) {
            AgentStateHolder.emitCursorTap(cx.toFloat(), cy.toFloat())
        }

        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        if (!node.isFocused && cx > 0 && cy > 0) {
            performTap(service, cx, cy, snapshot, method = "focus_tap")
            delay(180L)
            node = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: node
        }

        val isPw = item?.isPassword == true || node.isPassword
        val normalizedMode = mode.trim().lowercase()
        val finalText = when (normalizedMode) {
            "clear" -> ""
            "append" -> {
                val hintStr = node.hintText?.toString()?.trim().orEmpty()
                val existingRaw = if (isPw) "" else node.text?.toString().orEmpty()
                val existing = if (existingRaw.isNotEmpty() && existingRaw == hintStr) "" else existingRaw
                when {
                    existing.isEmpty() -> text
                    existing.endsWith(" ") || text.startsWith(" ") || text.firstOrNull() in setOf(',', '.', '!', '?', ':', ';') ->
                        existing + text
                    else -> "$existing $text"
                }
            }
            else -> text
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText)
        }
        val preview = if (isPw) "[PASSWORD]" else if (normalizedMode == "clear") "(cleared)" else finalText.take(28)

        var typedMethod = ""
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            typedMethod = "set_text:$normalizedMode"
        } else {
            attempts.add("set_text_fail")
            val focused = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                typedMethod = "focused_set_text:$normalizedMode"
                node = focused
            } else if (!isPw) {
                attempts.add("focused_set_text_fail")
                val pasted = runCatching {
                    val cm = service.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("midive_input", finalText))
                    if (normalizedMode == "append") {
                        val len = node.text?.length ?: 0
                        val selArgs = Bundle().apply {
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, len)
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
                        }
                        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
                    }
                    (focused ?: node).performAction(AccessibilityNodeInfo.ACTION_PASTE)
                }.getOrDefault(false)
                if (pasted) {
                    typedMethod = "clipboard_paste:$normalizedMode"
                    node = focused ?: node
                }
            }
        }

        if (typedMethod.isEmpty()) {
            return ExecutionResult(false, "Could not type into field", method = "type_failed", fallbackChain = attempts)
        }

        // Verify actual text landed when readable (not password).
        if (!isPw && finalText.isNotEmpty()) {
            delay(80L)
            runCatching { node.refresh() }
            val actual = node.text?.toString().orEmpty()
            if (actual.isNotEmpty() && !actual.contains(text, ignoreCase = true) && normalizedMode == "append") {
                attempts.add("append_verify_mismatch")
            }
        }

        var submitNote = ""
        if (submit) {
            delay(140L)
            val imeOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            } else false
            if (imeOk) {
                submitNote = " + enter"
            } else {
                val tappedKey = tryTapImeSubmitKey(service)
                submitNote = if (tappedKey) " + ime_key" else " (submit not triggered)"
            }
        }

        return ExecutionResult(
            success = true,
            detail = "Typed ($normalizedMode) $preview$submitNote",
            method = typedMethod,
            fallbackChain = attempts
        )
    }

    private suspend fun performClearText(
        service: AccessibilityService,
        id: Int?,
        snapshot: ScreenSnapshot?
    ): ExecutionResult {
        val targetId = id ?: snapshot?.nodes?.firstOrNull { it.isEditable }?.id
            ?: run {
                val focused = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return ExecutionResult(false, "No input field found")
                val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "") }
                val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                return ExecutionResult(ok, if (ok) "Cleared text" else "Could not clear text", method = "clear_focused")
            }
        return performTypeText(service, targetId, "", submit = false, mode = "clear", snapshot = snapshot)
    }

    private suspend fun performPressEnter(service: AccessibilityService): ExecutionResult {
        val focused = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                return ExecutionResult(true, "Pressed Enter/Search", method = "ime_enter")
            }
        }
        return if (tryTapImeSubmitKey(service)) {
            ExecutionResult(true, "Tapped keyboard Enter/Search", method = "ime_key_tap")
        } else {
            ExecutionResult(false, "Could not trigger Enter/Search", method = "ime_enter")
        }
    }

    private suspend fun performLongPress(
        service: AccessibilityService,
        action: AgentAction.LongPress,
        snapshot: ScreenSnapshot?
    ): ExecutionResult {
        val item = action.id?.let { snapshot?.itemForId(it) }
        val node = action.id?.let { id ->
            val cached = snapshot?.nodeForId(id)
            if (item != null && service is MiDiveAccessibilityService) service.refreshNodeFor(item, cached) else cached
        }
        if (node != null && node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) {
            return ExecutionResult(true, "Long pressed ${item?.displayLabel() ?: "item"}", method = "node_long_click")
        }
        val tx = (item?.centerX ?: action.x).toFloat()
        val ty = (item?.centerY ?: action.y).toFloat()
        val safeW = (snapshot?.screenWidth ?: service.resources.displayMetrics.widthPixels) - 1
        val safeH = (snapshot?.screenHeight ?: service.resources.displayMetrics.heightPixels) - 1
        val sx = tx.coerceIn(1f, safeW.coerceAtLeast(1).toFloat())
        val sy = ty.coerceIn(1f, safeH.coerceAtLeast(1).toFloat())
        AgentStateHolder.emitCursorTap(sx, sy)
        val path = Path().apply { moveTo(sx, sy) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, action.durationMs.coerceIn(500, 2_000).toLong())
        val ok = dispatchGestureAwait(service, GestureDescription.Builder().addStroke(stroke).build())
        return ExecutionResult(ok, if (ok) "Long pressed (${sx.toInt()}, ${sy.toInt()})" else "Long press failed", method = "gesture_long_press")
    }

    private suspend fun performDoubleTap(
        service: AccessibilityService,
        action: AgentAction.DoubleTap,
        snapshot: ScreenSnapshot?
    ): ExecutionResult {
        val item = action.id?.let { snapshot?.itemForId(it) }
        val safeW = (snapshot?.screenWidth ?: service.resources.displayMetrics.widthPixels) - 1
        val safeH = (snapshot?.screenHeight ?: service.resources.displayMetrics.heightPixels) - 1
        val sx = (item?.centerX ?: action.x).coerceIn(1, safeW.coerceAtLeast(1)).toFloat()
        val sy = (item?.centerY ?: action.y).coerceIn(1, safeH.coerceAtLeast(1)).toFloat()
        AgentStateHolder.emitCursorTap(sx, sy)
        val p1 = Path().apply { moveTo(sx, sy) }
        val p2 = Path().apply { moveTo(sx, sy) }
        val s1 = GestureDescription.StrokeDescription(p1, 0L, 45L)
        val s2 = GestureDescription.StrokeDescription(p2, 115L, 45L)
        val ok = dispatchGestureAwait(service, GestureDescription.Builder().addStroke(s1).addStroke(s2).build())
        return ExecutionResult(ok, if (ok) "Double tapped (${sx.toInt()}, ${sy.toInt()})" else "Double tap failed", method = "gesture_double_tap")
    }

    private suspend fun performCustomSwipe(
        service: AccessibilityService,
        action: AgentAction.Swipe,
        snapshot: ScreenSnapshot?,
        isDrag: Boolean
    ): ExecutionResult {
        val maxW = (snapshot?.screenWidth ?: service.resources.displayMetrics.widthPixels) - 1
        val maxH = (snapshot?.screenHeight ?: service.resources.displayMetrics.heightPixels) - 1
        val x1 = action.x1.coerceIn(1, maxW.coerceAtLeast(1)).toFloat()
        val y1 = action.y1.coerceIn(1, maxH.coerceAtLeast(1)).toFloat()
        val x2 = action.x2.coerceIn(1, maxW.coerceAtLeast(1)).toFloat()
        val y2 = action.y2.coerceIn(1, maxH.coerceAtLeast(1)).toFloat()
        val dur = action.durationMs.coerceIn(120, 2_000).toLong()
        val ok = dispatchSwipe(service, x1, y1, x2, y2, dur)
        val verb = if (isDrag) "Dragged" else "Swiped"
        return ExecutionResult(ok, if (ok) "$verb (${x1.toInt()},${y1.toInt()})->(${x2.toInt()},${y2.toInt()})" else "$verb failed", method = if (isDrag) "gesture_drag" else "gesture_swipe")
    }

    private suspend fun performPinch(
        service: AccessibilityService,
        action: AgentAction.Pinch,
        snapshot: ScreenSnapshot?
    ): ExecutionResult {
        val w = (snapshot?.screenWidth ?: service.resources.displayMetrics.widthPixels).toFloat()
        val h = (snapshot?.screenHeight ?: service.resources.displayMetrics.heightPixels).toFloat()
        val cx = if (action.centerX > 0) action.centerX.toFloat() else w * 0.5f
        val cy = if (action.centerY > 0) action.centerY.toFloat() else h * 0.5f
        val inner = (w * 0.08f).coerceAtLeast(40f)
        val outer = (w * 0.30f).coerceAtLeast(140f)
        val (s1, e1, s2, e2) = if (action.zoomIn) {
            Quad(cx - inner, cy, cx - outer, cy)
        } else {
            Quad(cx - outer, cy, cx - inner, cy)
        }
        val path1 = Path().apply { moveTo(s1, e1); lineTo(s2, e2) }
        val path2 = Path().apply {
            if (action.zoomIn) {
                moveTo(cx + inner, cy); lineTo(cx + outer, cy)
            } else {
                moveTo(cx + outer, cy); lineTo(cx + inner, cy)
            }
        }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path1, 0L, 420L))
            .addStroke(GestureDescription.StrokeDescription(path2, 0L, 420L))
            .build()
        val ok = dispatchGestureAwait(service, g)
        return ExecutionResult(ok, if (ok) (if (action.zoomIn) "Pinched to zoom in" else "Pinched to zoom out") else "Pinch failed", method = "gesture_pinch")
    }

    private fun performCopyText(
        service: AccessibilityService,
        action: AgentAction.CopyText,
        snapshot: ScreenSnapshot?
    ): ExecutionResult {
        val text = action.text.ifBlank {
            action.id?.let { id -> snapshot?.itemForId(id)?.let { it.text.ifBlank { it.description } } }.orEmpty()
        }
        return if (text.isBlank()) ExecutionResult(false, "No text to copy", method = "clipboard_write")
        else DeviceController.copyToClipboard(service, text)
    }

    private fun performPasteText(
        service: AccessibilityService,
        action: AgentAction.PasteText,
        snapshot: ScreenSnapshot?
    ): ExecutionResult {
        val cached = action.id?.let { snapshot?.nodeForId(it) }
        val target = cached ?: service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return ExecutionResult(false, "No input field focused to paste into", method = "paste")
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        return ExecutionResult(ok, if (ok) "Pasted clipboard text" else "Paste failed", method = "paste")
    }

    private fun performReadScreen(snapshot: ScreenSnapshot?): ExecutionResult {
        if (snapshot == null) return ExecutionResult(false, "Could not read screen", method = "read_screen")
        val text = snapshot.nodes.asSequence()
            .filter { !it.isPassword }
            .mapNotNull { n -> (n.text.ifBlank { n.description.ifBlank { n.hintText } }).trim().takeIf { it.isNotEmpty() } }
            .distinct()
            .joinToString("\n")
            .take(3_500)
        return if (text.isBlank()) {
            ExecutionResult(true, "Screen (${snapshot.appLabel.ifBlank { snapshot.packageName }}) has no readable text.", method = "read_screen")
        } else {
            ExecutionResult(true, "Screen (${snapshot.appLabel.ifBlank { snapshot.packageName }}):\n$text", method = "read_screen")
        }
    }

    private fun performFileOp(context: Context, action: AgentAction.FileOp): ExecutionResult {
        return when (action.operation.trim().lowercase()) {
            "list", "search", "find" -> FileController.listFiles(context, action.fileName)
            "read", "cat" -> FileController.readTextFile(context, action.fileName)
            "write", "create", "save" -> FileController.writeTextFile(context, action.fileName, action.content, append = action.append)
            "append" -> FileController.writeTextFile(context, action.fileName, action.content, append = true)
            "rename" -> FileController.renameFile(context, action.fileName, action.newName)
            "delete", "remove" -> FileController.deleteFile(context, action.fileName)
            "open", "view" -> FileController.openFile(context, action.fileName)
            else -> ExecutionResult(false, "Unknown file operation: ${action.operation}", method = "file_op")
        }
    }

    private fun performListNotifications(appFilter: String): ExecutionResult {
        val listener = MiDiveNotificationListener.instance
            ?: return ExecutionResult(false, "Enable Notification access in Permissions to read notifications.", method = "notif_list")
        val items = listener.listActive(limit = 12, appFilter = appFilter)
        if (items.isEmpty()) {
            return ExecutionResult(true, if (appFilter.isBlank()) "No active notifications." else "No notifications from $appFilter.", method = "notif_list")
        }
        val text = items.joinToString("\n") { n ->
            "[${n.appLabel}] ${n.title}: ${n.text}${if (n.canReply) " (replyable)" else ""}"
        }
        return ExecutionResult(true, "Notifications (${items.size}):\n$text", method = "notif_list")
    }

    private fun performReplyNotification(target: String, message: String): ExecutionResult {
        val listener = MiDiveNotificationListener.instance
            ?: return ExecutionResult(false, "Enable Notification access in Permissions to reply to notifications.", method = "notif_reply")
        return listener.reply(target, message)
    }

    private fun performDismissNotification(target: String): ExecutionResult {
        val listener = MiDiveNotificationListener.instance
            ?: return ExecutionResult(false, "Enable Notification access in Permissions to dismiss notifications.", method = "notif_dismiss")
        return listener.dismiss(target)
    }

    private suspend fun tryTapImeSubmitKey(service: AccessibilityService): Boolean {
        val windows = runCatching { service.windows }.getOrNull() ?: return false
        val imeWin = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } ?: return false
        val root = runCatching { imeWin.root }.getOrNull() ?: return false
        val targetKeywords = listOf("search", "enter", "send", "go", "done")
        var hit: Rect? = null

        fun scan(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 20 || hit != null) return
            if (n.isVisibleToUser && n.isClickable) {
                val label = "${n.text?.toString().orEmpty()} ${n.contentDescription?.toString().orEmpty()} ${n.viewIdResourceName.orEmpty()}".lowercase()
                if (targetKeywords.any { label.contains(it) }) {
                    val r = Rect()
                    n.getBoundsInScreen(r)
                    if (r.width() > 0 && r.height() > 0) hit = r
                    return
                }
            }
            for (i in 0 until n.childCount) {
                val c = runCatching { n.getChild(i) }.getOrNull() ?: continue
                scan(c, depth + 1)
            }
        }

        scan(root, 0)
        val rect = hit ?: return false
        return dispatchTap(service, rect.centerX().toFloat(), rect.centerY().toFloat())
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
        snapshot: ScreenSnapshot?,
        method: String = "gesture_tap"
    ): ExecutionResult {
        val maxW = (snapshot?.screenWidth ?: service.resources.displayMetrics.widthPixels) - 1
        val maxH = (snapshot?.screenHeight ?: service.resources.displayMetrics.heightPixels) - 1
        val safeX = x.coerceIn(1, maxW.coerceAtLeast(1)).toFloat()
        val safeY = y.coerceIn(1, maxH.coerceAtLeast(1)).toFloat()
        val ok = dispatchTap(service, safeX, safeY)
        return ExecutionResult(
            success = ok,
            detail = if (ok) "tapped (${safeX.toInt()}, ${safeY.toInt()})" else "tap failed",
            method = method
        )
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

        // If target app isn't currently on screen, report honestly instead of closing an unrelated app!
        return if (isLauncher) {
            ExecutionResult(true, "$target is not open", method = "close_not_open")
        } else {
            ExecutionResult(true, "$target is not open on screen right now ($currentLabel is open)", method = "close_wrong_foreground")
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
