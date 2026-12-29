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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.coroutines.resume

class MiDiveAccessibilityService : AccessibilityService() {

    private lateinit var extractor: ScreenSnapshotExtractor
    private val executor = ActionExecutor()
    private val screenshotExecutor = Executors.newSingleThreadExecutor()

    override fun onServiceConnected() {
        super.onServiceConnected()
        extractor = ScreenSnapshotExtractor(packageName)
        instance = this
        _connected.value = true
        AgentStateHolder.setAccessibilityConnected(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Snapshots are pulled on demand during active commands.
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
