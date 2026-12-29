package com.midive.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.midive.agent.data.ScreenSnapshot
import com.midive.agent.data.UiNodeItem
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

class ScreenSnapshotExtractor(private val appPackage: String) {

    private val labelCache = ConcurrentHashMap<String, String>()

    private data class WindowCandidate(
        val root: AccessibilityNodeInfo,
        val windowId: Int,
        val windowType: String,
        val layer: Int,
        val packageName: String,
        val priorityBias: Int
    )

    private data class RawCandidate(
        val className: String,
        val text: String,
        val description: String,
        val hintText: String,
        val viewId: String,
        val flags: String,
        val bounds: Rect,
        val isClickable: Boolean,
        val isEditable: Boolean,
        val isScrollable: Boolean,
        val isCheckable: Boolean,
        val isFocused: Boolean,
        val isPassword: Boolean,
        val windowId: Int,
        val windowType: String,
        val priorityScore: Int,
        val nodeCopy: AccessibilityNodeInfo
    )

    fun capture(service: AccessibilityService): ScreenSnapshot? {
        val (screenWidth, screenHeight) = getScreenSize(service)
        val totalWindowsInfo = runCatching { service.windows }.getOrNull()
        val totalWindowCount = totalWindowsInfo?.size ?: 1

        val windowCandidates = collectWindows(service, totalWindowsInfo)
        if (windowCandidates.isEmpty()) return null

        val primaryWindow = windowCandidates.firstOrNull { it.windowType == "app" }
            ?: windowCandidates.first()
        val packageName = primaryWindow.packageName
        val appLabel = resolveAppLabel(service.packageManager, packageName)
        val windowSource = if (windowCandidates.size > 1) "multi_window" else if (totalWindowsInfo == null) "active_only" else "active"
        val windowPackages = windowCandidates.map { "${it.windowType}:${it.packageName}" }.distinct()

        val allCandidates = mutableListOf<RawCandidate>()
        val seenDedupKeys = HashSet<String>(256)
        var hitMaxDepth = false
        var maxDepthSeen = 0
        var scannedNodeCount = 0

        fun traverse(
            node: AccessibilityNodeInfo?,
            depth: Int,
            win: WindowCandidate
        ) {
            if (node == null) return
            if (depth > maxDepthSeen) maxDepthSeen = depth
            if (depth > MAX_DEPTH) {
                hitMaxDepth = true
                return
            }
            if (scannedNodeCount >= MAX_SCAN_NODES) return
            if (!node.isVisibleToUser) return

            val rect = Rect()
            node.getBoundsInScreen(rect)
            val outOfBounds = rect.width() <= 0 ||
                rect.height() <= 0 ||
                rect.right <= 0 ||
                rect.bottom <= 0 ||
                rect.left >= screenWidth ||
                rect.top >= screenHeight

            if (!outOfBounds) {
                val isPassword = node.isPassword
                val rawText = if (isPassword) "" else node.text?.toString()?.trim().orEmpty()
                val text = rawText.replace(WHITESPACE_REGEX, " ").take(MAX_TEXT_LEN)
                val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
                val desc = rawDesc.replace(WHITESPACE_REGEX, " ").take(MAX_DESC_LEN)
                val rawHint = if (isPassword) "" else node.hintText?.toString()?.trim().orEmpty()
                val hint = rawHint.replace(WHITESPACE_REGEX, " ").take(MAX_HINT_LEN)
                val fullResId = node.viewIdResourceName.orEmpty()
                val shortResId = fullResId.substringAfter("/", "").take(MAX_RES_LEN)

                val clickable = node.isClickable
                val editable = node.isEditable
                val scrollable = node.isScrollable
                val checkable = node.isCheckable
                val checked = node.isChecked
                val focused = node.isFocused
                val enabled = node.isEnabled

                val isInteractive = clickable || editable || scrollable || checkable
                val hasMeaningfulText = text.isNotEmpty() || desc.isNotEmpty() || hint.isNotEmpty()
                val keep = isInteractive || hasMeaningfulText || (isPassword && editable)

                if (keep) {
                    val clampedLeft = rect.left.coerceIn(0, screenWidth)
                    val clampedTop = rect.top.coerceIn(0, screenHeight)
                    val clampedRight = rect.right.coerceIn(0, screenWidth)
                    val clampedBottom = rect.bottom.coerceIn(0, screenHeight)
                    val clampedRect = Rect(clampedLeft, clampedTop, clampedRight, clampedBottom)

                    val cleanDesc = if (desc.equals(text, ignoreCase = true)) "" else desc
                    val dedupKey = "${win.windowId}|${clampedRect.left / 4}|${clampedRect.top / 4}|${clampedRect.right / 4}|${clampedRect.bottom / 4}|$text|$cleanDesc|$shortResId|$clickable|$editable"
                    if (seenDedupKeys.add(dedupKey)) {
                        scannedNodeCount++
                        val flags = buildString(8) {
                            if (clickable) append('c')
                            if (editable) append('e')
                            if (scrollable) append('s')
                            if (checkable) append('k')
                            if (checked) append('K')
                            if (focused) append('x')
                            if (!enabled) append('D')
                            if (isPassword) append('p')
                        }
                        val shortClass = shortenClass(
                            node.className?.toString()?.substringAfterLast('.').orEmpty()
                        )
                        val score = scoreNode(
                            win = win,
                            shortClass = shortClass,
                            text = text,
                            desc = cleanDesc,
                            hint = hint,
                            resId = shortResId,
                            bounds = clampedRect,
                            screenWidth = screenWidth,
                            screenHeight = screenHeight,
                            clickable = clickable,
                            editable = editable,
                            scrollable = scrollable,
                            checkable = checkable,
                            focused = focused
                        )
                        allCandidates.add(
                            RawCandidate(
                                className = shortClass,
                                text = text,
                                description = cleanDesc,
                                hintText = hint,
                                viewId = shortResId,
                                flags = flags,
                                bounds = clampedRect,
                                isClickable = clickable,
                                isEditable = editable,
                                isScrollable = scrollable,
                                isCheckable = checkable,
                                isFocused = focused,
                                isPassword = isPassword,
                                windowId = win.windowId,
                                windowType = win.windowType,
                                priorityScore = score,
                                nodeCopy = obtainCopy(node)
                            )
                        )
                    }
                }
            }

            val childCount = node.childCount
            for (i in 0 until childCount) {
                if (scannedNodeCount >= MAX_SCAN_NODES) break
                val child = try {
                    node.getChild(i)
                } catch (_: Exception) {
                    null
                }
                if (child != null) {
                    traverse(child, depth + 1, win)
                    recycleQuietly(child)
                }
            }
        }

        for (win in windowCandidates) {
            traverse(win.root, 0, win)
            recycleQuietly(win.root)
        }

        val truncatedByNodeCap = allCandidates.size > MAX_NODES
        val selected = selectPrioritizedNodes(allCandidates)

        // Release unselected node copies cleanly on API < 33.
        val selectedSet = HashSet<AccessibilityNodeInfo>(selected.size)
        selected.forEach { selectedSet.add(it.nodeCopy) }
        allCandidates.forEach { candidate ->
            if (!selectedSet.contains(candidate.nodeCopy)) {
                recycleQuietly(candidate.nodeCopy)
            }
        }

        val items = ArrayList<UiNodeItem>(selected.size)
        val nodeRefs = LinkedHashMap<Int, AccessibilityNodeInfo>(selected.size)
        var nextId = 1
        for (cand in selected) {
            val id = nextId++
            items.add(
                UiNodeItem(
                    id = id,
                    className = cand.className,
                    text = cand.text,
                    description = cand.description,
                    viewId = cand.viewId,
                    flags = cand.flags,
                    bounds = cand.bounds,
                    centerX = cand.bounds.centerX(),
                    centerY = cand.bounds.centerY(),
                    isClickable = cand.isClickable,
                    isEditable = cand.isEditable,
                    isScrollable = cand.isScrollable,
                    isPassword = cand.isPassword,
                    hintText = cand.hintText,
                    windowId = cand.windowId,
                    windowType = cand.windowType
                )
            )
            nodeRefs[id] = cand.nodeCopy
        }

        val compactJson = buildCompactJson(
            packageName = packageName,
            appLabel = appLabel,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            items = items
        )

        return ScreenSnapshot(
            packageName = packageName,
            appLabel = appLabel,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            nodes = items,
            compactJson = compactJson,
            nodeRefs = nodeRefs,
            truncatedByNodeCap = truncatedByNodeCap,
            hitMaxDepth = hitMaxDepth,
            windowSource = windowSource,
            windowCount = totalWindowCount,
            interactiveWindowCount = windowCandidates.size,
            scannedNodeCount = scannedNodeCount,
            maxDepthSeen = maxDepthSeen,
            windowPackages = windowPackages
        )
    }

    /**
     * Re-resolves a live AccessibilityNodeInfo right before clicking/typing so stale node IDs
     * or recycled references after minor layout shifts do not break interaction.
     */
    fun findMatchingLiveNode(
        service: AccessibilityService,
        item: UiNodeItem,
        fallback: AccessibilityNodeInfo?
    ): AccessibilityNodeInfo? {
        if (fallback != null) {
            val refreshed = runCatching { fallback.refresh() }.getOrDefault(false)
            if (refreshed && fallback.isVisibleToUser) {
                val r = Rect()
                fallback.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0 && boundsClose(r, item.bounds, 120)) {
                    return fallback
                }
            }
        }

        val windows = runCatching { service.windows }.getOrNull()
        val roots = mutableListOf<AccessibilityNodeInfo>()
        if (windows != null) {
            windows
                .asSequence()
                .filter {
                    it.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                        it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                        it.type == AccessibilityWindowInfo.TYPE_SYSTEM
                }
                .sortedByDescending { it.layer }
                .forEach { w ->
                    val r = runCatching { w.root }.getOrNull()
                    if (r != null && r.packageName?.toString() != appPackage) roots.add(r)
                }
        }
        if (roots.isEmpty()) {
            service.rootInActiveWindow?.let { if (it.packageName?.toString() != appPackage) roots.add(it) }
        }

        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = 0
        var visited = 0

        fun search(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > MAX_DEPTH || visited >= MAX_SCAN_NODES) return
            if (!node.isVisibleToUser) return
            visited++

            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0) {
                val resShort = node.viewIdResourceName.orEmpty().substringAfter("/", "")
                val t = if (node.isPassword) "" else node.text?.toString()?.trim().orEmpty()
                val d = node.contentDescription?.toString()?.trim().orEmpty()
                val h = if (node.isPassword) "" else node.hintText?.toString()?.trim().orEmpty()

                var score = 0
                if (item.viewId.isNotEmpty() && resShort == item.viewId) score += 50
                if (item.text.isNotEmpty() && t.equals(item.text, ignoreCase = true)) score += 45
                if (item.description.isNotEmpty() && d.equals(item.description, ignoreCase = true)) score += 45
                if (item.hintText.isNotEmpty() && h.equals(item.hintText, ignoreCase = true)) score += 35
                if (item.isEditable && node.isEditable) score += 20
                if (item.isClickable && node.isClickable) score += 10
                if (boundsClose(r, item.bounds, 48)) score += 30
                else if (boundsClose(r, item.bounds, 140)) score += 12

                if (score >= 45 && score > bestScore) {
                    bestScore = score
                    bestNode?.let { recycleQuietly(it) }
                    bestNode = obtainCopy(node)
                }
            }

            for (i in 0 until node.childCount) {
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                search(child, depth + 1)
                recycleQuietly(child)
            }
        }

        for (root in roots) {
            search(root, 0)
            recycleQuietly(root)
        }
        return bestNode ?: fallback
    }

    private fun collectWindows(
        service: AccessibilityService,
        windows: List<AccessibilityWindowInfo>?
    ): List<WindowCandidate> {
        val result = mutableListOf<WindowCandidate>()
        if (windows != null && windows.isNotEmpty()) {
            val sorted = windows
                .filter {
                    it.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                        it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                        it.type == AccessibilityWindowInfo.TYPE_SYSTEM
                }
                .sortedByDescending { it.layer }

            for (w in sorted) {
                val root = runCatching { w.root }.getOrNull() ?: continue
                val pkg = root.packageName?.toString().orEmpty()
                if (pkg.isBlank() || pkg == appPackage) {
                    recycleQuietly(root)
                    continue
                }
                val typeLabel = when (w.type) {
                    AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "ime"
                    AccessibilityWindowInfo.TYPE_SYSTEM -> "sys"
                    else -> if (w.isFocused || w.isActive) "app" else "dlg"
                }
                // Skip thin system status/nav bar overlays unless they actually look like dialogs/panels
                if (typeLabel == "sys") {
                    val wb = Rect()
                    w.getBoundsInScreen(wb)
                    if (wb.height() < 180) {
                        recycleQuietly(root)
                        continue
                    }
                }
                val bias = when (typeLabel) {
                    "sys" -> 18
                    "dlg" -> 12
                    "ime" -> 0
                    else -> 8
                }
                result.add(
                    WindowCandidate(
                        root = root,
                        windowId = w.id,
                        windowType = typeLabel,
                        layer = w.layer,
                        packageName = pkg,
                        priorityBias = bias
                    )
                )
            }
        }

        if (result.isEmpty()) {
            val active = service.rootInActiveWindow ?: return emptyList()
            val pkg = active.packageName?.toString().orEmpty()
            result.add(
                WindowCandidate(
                    root = active,
                    windowId = -1,
                    windowType = "app",
                    layer = 0,
                    packageName = pkg,
                    priorityBias = 8
                )
            )
        }
        return result
    }

    private fun scoreNode(
        win: WindowCandidate,
        shortClass: String,
        text: String,
        desc: String,
        hint: String,
        resId: String,
        bounds: Rect,
        screenWidth: Int,
        screenHeight: Int,
        clickable: Boolean,
        editable: Boolean,
        scrollable: Boolean,
        checkable: Boolean,
        focused: Boolean
    ): Int {
        val label = "$text $desc $hint $resId".lowercase()
        val isKeyboard = win.windowType == "ime"

        if (isKeyboard) {
            // Keep only actionable IME keys (Search, Enter, Send, Done, Go, Next) high priority.
            val isImeAction = IME_ACTION_WORDS.any { label.contains(it) }
            return if (isImeAction) 96 else 4
        }

        val isPriorityControl = PRIORITY_KEYWORDS.any { label.contains(it) }
        val inTopBar = bounds.top < screenHeight * 0.16 && (clickable || shortClass == "ib" || shortClass == "iv")
        val inBottomBar = bounds.bottom > screenHeight * 0.84 && clickable
        val areaRatio = (bounds.width().toFloat() * bounds.height().toFloat()) /
            (screenWidth.toFloat() * screenHeight.toFloat()).coerceAtLeast(1f)

        var score = win.priorityBias
        when {
            editable && focused -> score += 105
            editable -> score += 98
            (clickable || checkable) && isPriorityControl -> score += 95
            (clickable || checkable) && (text.isNotEmpty() || desc.isNotEmpty() || hint.isNotEmpty()) -> score += 82
            inTopBar && (resId.isNotEmpty() || bounds.width() in 36..260) -> score += 78
            inBottomBar -> score += 74
            (clickable || checkable) && resId.isNotEmpty() -> score += 66
            (clickable || checkable) && areaRatio < 0.35f -> score += 50
            scrollable -> score += 42
            text.isNotEmpty() || desc.isNotEmpty() || hint.isNotEmpty() -> score += 32
            else -> score += 12
        }
        return score
    }

    private fun selectPrioritizedNodes(candidates: List<RawCandidate>): List<RawCandidate> {
        if (candidates.size <= MAX_NODES) {
            return candidates.sortedWith(compareBy({ windowSortOrder(it.windowType) }, { it.bounds.top }, { it.bounds.left }))
        }
        val chosen = mutableListOf<RawCandidate>()
        var scrollablesAdded = 0
        var imeAdded = 0

        val ranked = candidates.sortedWith(
            compareByDescending<RawCandidate> { it.priorityScore }
                .thenBy { it.bounds.top }
                .thenBy { it.bounds.left }
        )

        for (c in ranked) {
            if (chosen.size >= MAX_NODES) break
            if (c.isScrollable && !c.isClickable && !c.isEditable && c.text.isEmpty() && c.description.isEmpty()) {
                if (scrollablesAdded >= MAX_PURE_SCROLLABLES) continue
                scrollablesAdded++
            }
            if (c.windowType == "ime") {
                if (imeAdded >= MAX_IME_NODES) continue
                imeAdded++
            }
            chosen.add(c)
        }

        return chosen.sortedWith(compareBy({ windowSortOrder(it.windowType) }, { it.bounds.top }, { it.bounds.left }))
    }

    private fun windowSortOrder(type: String): Int = when (type) {
        "sys" -> 0
        "dlg" -> 1
        "app" -> 2
        "ime" -> 3
        else -> 4
    }

    private fun boundsClose(a: Rect, b: Rect, tol: Int): Boolean {
        return abs(a.centerX() - b.centerX()) <= tol && abs(a.centerY() - b.centerY()) <= tol
    }

    private fun buildCompactJson(
        packageName: String,
        appLabel: String,
        screenWidth: Int,
        screenHeight: Int,
        items: List<UiNodeItem>
    ): String {
        val obj = buildJsonObject {
            put("pkg", packageName)
            if (appLabel.isNotBlank() && appLabel != packageName) {
                put("app", appLabel)
            }
            put("scr", JsonArray(listOf(JsonPrimitive(screenWidth), JsonPrimitive(screenHeight))))
            put(
                "nodes",
                buildJsonArray {
                    for (item in items) {
                        add(
                            buildJsonObject {
                                put("id", item.id)
                                if (item.windowType != "app") put("win", item.windowType)
                                if (item.className.isNotEmpty()) put("cls", item.className)
                                if (item.text.isNotEmpty()) put("t", item.text)
                                if (item.description.isNotEmpty()) put("d", item.description)
                                if (item.hintText.isNotEmpty()) put("h", item.hintText)
                                if (item.viewId.isNotEmpty()) put("res", item.viewId)
                                if (item.flags.isNotEmpty()) put("f", item.flags)
                                if (item.isClickable || item.isEditable || item.isScrollable) {
                                    put(
                                        "xy",
                                        JsonArray(
                                            listOf(
                                                JsonPrimitive(item.centerX),
                                                JsonPrimitive(item.centerY)
                                            )
                                        )
                                    )
                                }
                            }
                        )
                    }
                }
            )
        }
        return obj.toString()
    }

    private fun obtainCopy(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            AccessibilityNodeInfo(node)
        } else {
            @Suppress("DEPRECATION")
            AccessibilityNodeInfo.obtain(node)
        }
    }

    private fun recycleQuietly(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            try {
                @Suppress("DEPRECATION")
                node.recycle()
            } catch (_: IllegalStateException) {
            }
        }
    }

    private fun resolveAppLabel(pm: PackageManager, packageName: String): String {
        if (packageName.isBlank()) return ""
        labelCache[packageName]?.let { return it }
        val label = runCatching {
            val info = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(info).toString()
        }.getOrDefault("")
        if (label.isNotBlank()) {
            labelCache[packageName] = label
        }
        return label
    }

    private fun getScreenSize(context: Context): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels.coerceAtLeast(1) to metrics.heightPixels.coerceAtLeast(1)
        }
    }

    private fun shortenClass(raw: String): String {
        return when (raw) {
            "TextView", "AppCompatTextView" -> "tv"
            "Button", "AppCompatButton", "MaterialButton" -> "btn"
            "ImageButton", "AppCompatImageButton" -> "ib"
            "ImageView", "AppCompatImageView" -> "iv"
            "EditText", "AppCompatEditText" -> "et"
            "CheckBox" -> "cb"
            "Switch", "SwitchCompat" -> "sw"
            "RecyclerView" -> "rv"
            "ScrollView", "NestedScrollView" -> "sv"
            "HorizontalScrollView" -> "hsv"
            "LinearLayout", "FrameLayout", "RelativeLayout", "ConstraintLayout", "ViewGroup" -> "vg"
            else -> raw.take(12)
        }
    }

    companion object {
        private const val MAX_DEPTH = 45
        private const val MAX_SCAN_NODES = 700
        private const val MAX_NODES = 120
        private const val MAX_PURE_SCROLLABLES = 6
        private const val MAX_IME_NODES = 10
        private const val MAX_TEXT_LEN = 140
        private const val MAX_DESC_LEN = 64
        private const val MAX_HINT_LEN = 48
        private const val MAX_RES_LEN = 32
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val PRIORITY_KEYWORDS = listOf(
            "search", "find", "menu", "profile", "avatar", "account", "you",
            "send", "submit", "allow", "deny", "ok", "cancel", "continue", "done",
            "next", "play", "pause", "close", "back", "home", "more", "options",
            "settings", "share", "notifications", "message", "chat", "add", "create",
            "skip", "skip ad", "ad_skip", "dismiss", "no thanks", "not now", "got it",
            "accept", "reject", "while using", "close_button", "interstitial", "×", "✕",
            "खोजें", "सर्च", "प्रोफाइल", "भेजें", "चलाएं", "अनुमति", "छोड़ें", "बंद"
        )
        private val IME_ACTION_WORDS = listOf(
            "search", "enter", "send", "done", "go", "next", "submit", "action"
        )
    }
}
