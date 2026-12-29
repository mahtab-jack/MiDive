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

class ScreenSnapshotExtractor(private val appPackage: String) {

    private val labelCache = ConcurrentHashMap<String, String>()

    fun capture(service: AccessibilityService): ScreenSnapshot? {
        val (screenWidth, screenHeight) = getScreenSize(service)
        val selection = selectTargetRoot(service) ?: return null
        val root = selection.root

        val packageName = root.packageName?.toString().orEmpty()
        val appLabel = resolveAppLabel(service.packageManager, packageName)

        val items = mutableListOf<UiNodeItem>()
        val nodeRefs = LinkedHashMap<Int, AccessibilityNodeInfo>()
        var nextId = 1
        var truncatedByNodeCap = false
        var hitMaxDepth = false

        fun traverse(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null) return
            if (depth > MAX_DEPTH) {
                hitMaxDepth = true
                return
            }
            if (items.size >= MAX_NODES) {
                truncatedByNodeCap = true
                return
            }

            if (!node.isVisibleToUser) {
                return
            }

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
                val hasMeaningfulText = text.isNotEmpty() || desc.isNotEmpty()
                val keep = isInteractive || hasMeaningfulText || (isPassword && editable)

                if (keep) {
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

                    val clampedLeft = rect.left.coerceIn(0, screenWidth)
                    val clampedTop = rect.top.coerceIn(0, screenHeight)
                    val clampedRight = rect.right.coerceIn(0, screenWidth)
                    val clampedBottom = rect.bottom.coerceIn(0, screenHeight)
                    val clampedRect = Rect(clampedLeft, clampedTop, clampedRight, clampedBottom)

                    val id = nextId++
                    val item = UiNodeItem(
                        id = id,
                        className = shortClass,
                        text = text,
                        description = if (desc.equals(text, ignoreCase = true)) "" else desc,
                        viewId = shortResId,
                        flags = flags,
                        bounds = clampedRect,
                        centerX = clampedRect.centerX(),
                        centerY = clampedRect.centerY(),
                        isClickable = clickable,
                        isEditable = editable,
                        isScrollable = scrollable,
                        isPassword = isPassword
                    )
                    items.add(item)
                    nodeRefs[id] = obtainCopy(node)
                }
            }

            val childCount = node.childCount
            for (i in 0 until childCount) {
                if (items.size >= MAX_NODES) {
                    truncatedByNodeCap = true
                    break
                }
                val child = try {
                    node.getChild(i)
                } catch (_: Exception) {
                    null
                }
                if (child != null) {
                    traverse(child, depth + 1)
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        try {
                            @Suppress("DEPRECATION")
                            child.recycle()
                        } catch (_: IllegalStateException) {
                        }
                    }
                }
            }
        }

        traverse(root, 0)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            try {
                @Suppress("DEPRECATION")
                root.recycle()
            } catch (_: IllegalStateException) {
            }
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
            windowSource = selection.source,
            windowCount = selection.windowCount,
            interactiveWindowCount = selection.interactiveWindowCount
        )
    }

    private data class RootSelection(
        val root: AccessibilityNodeInfo,
        val source: String,
        val windowCount: Int,
        val interactiveWindowCount: Int
    )

    private fun selectTargetRoot(service: AccessibilityService): RootSelection? {
        val windows = try {
            service.windows
        } catch (_: Exception) {
            null
        }
        val totalWindows = windows?.size ?: 1
        val interactiveWindows = windows?.count {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
        } ?: 1

        val activeRoot = service.rootInActiveWindow
        if (activeRoot != null && activeRoot.packageName?.toString() != appPackage) {
            return RootSelection(activeRoot, "active", totalWindows, interactiveWindows)
        }

        if (windows == null) {
            return activeRoot?.let { RootSelection(it, "active_only", totalWindows, interactiveWindows) }
        }

        val candidate = windows
            .asSequence()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION || it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            .sortedByDescending { it.layer }
            .mapNotNull { window ->
                try {
                    window.root
                } catch (_: Exception) {
                    null
                }
            }
            .firstOrNull { root ->
                val pkg = root.packageName?.toString()
                pkg != null && pkg != appPackage
            }

        if (candidate != null) {
            if (activeRoot != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                try {
                    @Suppress("DEPRECATION")
                    activeRoot.recycle()
                } catch (_: IllegalStateException) {
                }
            }
            return RootSelection(candidate, "windows_fallback", totalWindows, interactiveWindows)
        }
        return activeRoot?.let { RootSelection(it, "active_self", totalWindows, interactiveWindows) }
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
                                if (item.className.isNotEmpty()) put("cls", item.className)
                                if (item.text.isNotEmpty()) put("t", item.text)
                                if (item.description.isNotEmpty()) put("d", item.description)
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
            "TextView" -> "tv"
            "AppCompatTextView" -> "tv"
            "Button" -> "btn"
            "AppCompatButton" -> "btn"
            "MaterialButton" -> "btn"
            "ImageButton" -> "ib"
            "AppCompatImageButton" -> "ib"
            "ImageView" -> "iv"
            "AppCompatImageView" -> "iv"
            "EditText" -> "et"
            "AppCompatEditText" -> "et"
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
        private const val MAX_DEPTH = 18
        private const val MAX_NODES = 80
        private const val MAX_TEXT_LEN = 72
        private const val MAX_DESC_LEN = 48
        private const val MAX_RES_LEN = 24
        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}
