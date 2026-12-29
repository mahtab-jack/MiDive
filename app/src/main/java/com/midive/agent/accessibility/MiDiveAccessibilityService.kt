package com.midive.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import com.midive.agent.agent.AgentStateHolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

class MiDiveAccessibilityService : AccessibilityService() {

    private lateinit var extractor: ScreenSnapshotExtractor
    private val executor = ActionExecutor()
    private val screenshotExecutor = Executors.newSingleThreadExecutor()
    private val lastEventMs = AtomicLong(0L)
    private val eventSeq = AtomicLong(0L)

    @Volatile
    var lastEventPackage: String = ""
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        extractor = ScreenSnapshotExtractor(packageName)
        instance = this
        _connected.value = true
        AgentStateHolder.setAccessibilityConnected(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isNotEmpty() && pkg != packageName) {
            lastEventPackage = pkg
            lastEventMs.set(System.currentTimeMillis())
            eventSeq.incrementAndGet()
        }
    }

    fun currentEventSeq(): Long = eventSeq.get()

    /**
     * Waits for UI transitions/animations/splash screens to settle using live accessibility
     * events instead of blind fixed delays. Optionally waits to leave a source package (e.g. launcher)
     * and see at least [minNodesWhenLeaving] populated nodes.
     */
    suspend fun awaitUiSettle(
        minWaitMs: Long = 220L,
        quietMs: Long = 260L,
        maxWaitMs: Long = 1_800L,
        waitToLeavePackage: String? = null,
        minNodesWhenLeaving: Int = 3
    ): Long {
        val startMs = System.currentTimeMillis()
        if (minWaitMs > 0L) delay(minWaitMs)

        while (true) {
            val now = System.currentTimeMillis()
            val elapsed = now - startMs
            if (elapsed >= maxWaitMs) return elapsed

            val leavePkg = waitToLeavePackage?.takeIf { it.isNotBlank() }
            if (leavePkg != null) {
                val snapPkg = runCatching { rootInActiveWindow?.packageName?.toString().orEmpty() }.getOrDefault("")
                val stillOnSource = snapPkg.isBlank() || snapPkg == leavePkg || snapPkg == packageName
                if (stillOnSource) {
                    delay(110L)
                    continue
                }
                // App switched, now wait until it renders actual content (not a blank splash screen).
                val quickNodes = runCatching {
                    val r = rootInActiveWindow
                    if (r == null) 0 else countQuickVisibleNodes(r, 0, 12)
                }.getOrDefault(0)
                if (quickNodes < minNodesWhenLeaving && elapsed < maxWaitMs - 200L) {
                    delay(140L)
                    continue
                }
            }

            val quietFor = now - lastEventMs.get()
            if (quietFor >= quietMs) {
                return elapsed
            }
            delay(80L)
        }
    }

    private fun countQuickVisibleNodes(node: android.view.accessibility.AccessibilityNodeInfo, depth: Int, cap: Int): Int {
        if (depth > 20 || !node.isVisibleToUser) return 0
        var count = 0
        if (!node.text.isNullOrBlank() || !node.contentDescription.isNullOrBlank() || node.isClickable) {
            count++
            if (count >= cap) return count
        }
        val childCount = node.childCount
        for (i in 0 until childCount) {
            val c = runCatching { node.getChild(i) }.getOrNull() ?: continue
            count += countQuickVisibleNodes(c, depth + 1, cap - count)
            if (count >= cap) return count
        }
        return count
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        _connected.value = false
        AgentStateHolder.setAccessibilityConnected(false)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        screenshotExecutor.shutdown()
        instance = null
        _connected.value = false
        AgentStateHolder.setAccessibilityConnected(false)
    }

    fun captureSnapshot() = extractor.capture(this)

    fun refreshNodeFor(item: com.midive.agent.data.UiNodeItem, fallback: android.view.accessibility.AccessibilityNodeInfo?) =
        extractor.findMatchingLiveNode(this, item, fallback)

    suspend fun performAction(
        action: com.midive.agent.data.AgentAction,
        snapshot: com.midive.agent.data.ScreenSnapshot?
    ) = executor.execute(this, action, snapshot)

    data class ScreenshotData(
        val base64: String,
        val originalWidth: Int,
        val originalHeight: Int,
        val scaledWidth: Int,
        val scaledHeight: Int,
        val byteCount: Int
    )

    /**
     * Captures a compact downscaled JPEG (max 720px wide, quality 70%) via Android 11+
     * AccessibilityService.takeScreenshot() for Vision Mode.
     * Returns null safely on API < 30 or FLAG_SECURE / banking screens.
     */
    suspend fun captureScreenshotBase64(): String? = captureScreenshot()?.base64

    suspend fun captureScreenshot(): ScreenshotData? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null

        val rawBitmap = requestScreenshotBitmap() ?: run {
            // Android throttles takeScreenshot() briefly; retry once after a short pause
            kotlinx.coroutines.delay(350L)
            requestScreenshotBitmap()
        } ?: return null

        return withContext(Dispatchers.Default) {
            try {
                val origW = rawBitmap.width
                val origH = rawBitmap.height
                val maxW = 720
                val scaled = if (origW > maxW) {
                    val ratio = maxW.toFloat() / origW.toFloat()
                    val targetH = (origH * ratio).toInt().coerceAtLeast(1)
                    Bitmap.createScaledBitmap(rawBitmap, maxW, targetH, true)
                } else {
                    rawBitmap
                }
                val scaledW = scaled.width
                val scaledH = scaled.height
                val out = ByteArrayOutputStream(64 * 1024)
                scaled.compress(Bitmap.CompressFormat.JPEG, 70, out)
                val bytes = out.toByteArray()
                if (scaled !== rawBitmap) scaled.recycle()
                rawBitmap.recycle()
                ScreenshotData(
                    base64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
                    originalWidth = origW,
                    originalHeight = origH,
                    scaledWidth = scaledW,
                    scaledHeight = scaledH,
                    byteCount = bytes.size
                )
            } catch (_: Exception) {
                runCatching { rawBitmap.recycle() }
                null
            }
        }
    }

    private suspend fun requestScreenshotBitmap(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return withTimeoutOrNull(3_000L) {
            suspendCancellableCoroutine<Bitmap?> { cont ->
                runCatching {
                    takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        screenshotExecutor,
                        object : TakeScreenshotCallback {
                            override fun onSuccess(result: ScreenshotResult) {
                                val hwBmp = Bitmap.wrapHardwareBuffer(
                                    result.hardwareBuffer,
                                    result.colorSpace
                                )
                                val softBmp = hwBmp?.copy(Bitmap.Config.ARGB_8888, false)
                                runCatching { hwBmp?.recycle() }
                                runCatching { result.hardwareBuffer.close() }
                                if (cont.isActive) cont.resume(softBmp)
                                else softBmp?.recycle()
                            }

                            override fun onFailure(errorCode: Int) {
                                if (cont.isActive) cont.resume(null)
                            }
                        }
                    )
                }.onFailure {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    companion object {
        @Volatile
        var instance: MiDiveAccessibilityService? = null
            private set

        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected.asStateFlow()
    }
}
