package com.midive.agent.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.midive.agent.MainActivity
import com.midive.agent.MiDiveApp
import com.midive.agent.R
import com.midive.agent.agent.AgentStateHolder
import com.midive.agent.agent.AgentUiState
import com.midive.agent.data.AgentStatus
import com.midive.agent.ui.AgentCharacterView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

class AgentOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var charParams: WindowManager.LayoutParams
    private lateinit var pillParams: WindowManager.LayoutParams

    private var characterView: AgentCharacterView? = null
    private var cursorView: AgentCursorView? = null
    private var statusView: LinearLayout? = null
    private var statusLabel: TextView? = null
    private var confirmRow: LinearLayout? = null
    private var currentSnapAnimator: ValueAnimator? = null

    private var charSizePx: Int = 0
    private var edgeMarginPx: Int = 0
    private var lastTextShown: String = ""
    private var lastNotifiedRunning: Boolean? = null
    private var thinkingAnimJob: Job? = null
    private var typewriterJob: Job? = null
    private var lastTypedTarget: String = ""
    private var repositionPending: Boolean = false
    private var pillLingerJob: Job? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        charSizePx = dp(82)
        edgeMarginPx = dp(8)
        createNotificationChannel()
        startForegroundCompat(buildNotification(running = false))

        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }

        setupCursorOverlay()
        setupCharacterBubble()
        setupAttachedPill()
        AgentStateHolder.setOverlayRunning(true)

        scope.launch {
            AgentStateHolder.state.collectLatest { state ->
                renderState(state)
            }
        }
        scope.launch {
            var lastTs = 0L
            AgentStateHolder.cursorEvent.collectLatest { event ->
                val cv = cursorView ?: return@collectLatest
                if (event == null || event.timestampMs == lastTs) return@collectLatest
                lastTs = event.timestampMs
                val show = (application as MiDiveApp).settingsStore.settings.value.showCursor
                if (!show) {
                    cv.hideNow()
                    return@collectLatest
                }
                if (event.isSwipe) {
                    cv.showSwipe(event.x, event.y, event.endX, event.endY)
                } else {
                    cv.showTap(event.x, event.y)
                }
            }
        }
        scope.launch {
            var lastHighlightTs = 0L
            AgentStateHolder.highlightEvent.collectLatest { event ->
                val cv = cursorView ?: return@collectLatest
                if (event == null) {
                    cv.clearHighlight()
                    return@collectLatest
                }
                if (event.timestampMs == lastHighlightTs) return@collectLatest
                lastHighlightTs = event.timestampMs
                cv.showHighlight(event)
            }
        }
    }

    private fun setupCursorOverlay() {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // Strictly non-touchable & non-focusable, edge-to-edge matching screen coordinates!
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val cv = AgentCursorView(this)
        cursorView = cv
        windowManager.addView(cv, params)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_AGENT) {
            (application as MiDiveApp).orchestrator.stop(reason = "overlay_notification_stop", cancelTask = true)
            (application as MiDiveApp).voiceController.stopListening()
        } else if (intent?.action == ACTION_HIDE) {
            (application as MiDiveApp).settingsStore.updateOverlayEnabled(false)
            stopSelf()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        currentSnapAnimator?.cancel()
        thinkingAnimJob?.cancel()
        typewriterJob?.cancel()
        scope.cancel()
        characterView?.let { runCatching { windowManager.removeView(it) } }
        cursorView?.let { runCatching { windowManager.removeView(it) } }
        statusView?.let { runCatching { windowManager.removeView(it) } }
        characterView = null
        cursorView = null
        statusView = null
        AgentStateHolder.setOverlayRunning(false)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val cv = characterView ?: return
        val maxX = (resources.displayMetrics.widthPixels - charSizePx - edgeMarginPx).coerceAtLeast(edgeMarginPx)
        val maxY = (resources.displayMetrics.heightPixels - charSizePx - dp(24)).coerceAtLeast(dp(24))
        charParams.x = charParams.x.coerceIn(edgeMarginPx, maxX)
        charParams.y = charParams.y.coerceIn(dp(24), maxY)
        runCatching { windowManager.updateViewLayout(cv, charParams) }
        repositionAttachedPill()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupCharacterBubble() {
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels

        val savedSettings = (application as MiDiveApp).settingsStore.settings.value
        val maxX = (screenW - charSizePx - edgeMarginPx).coerceAtLeast(edgeMarginPx)
        val maxY = (screenH - charSizePx - dp(24)).coerceAtLeast(dp(24))
        val initX = if (savedSettings.orbX >= 0) savedSettings.orbX.coerceIn(edgeMarginPx, maxX) else maxX
        val initY = if (savedSettings.orbY >= 0) savedSettings.orbY.coerceIn(dp(24), maxY) else (screenH * 0.46f).toInt().coerceIn(dp(24), maxY)

        val overlayType = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        charParams = WindowManager.LayoutParams(
            charSizePx,
            charSizePx,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initX
            y = initY
        }

        val charView = AgentCharacterView(this)
        val touchSlop = (ViewConfiguration.get(this).scaledTouchSlop * 1.25f).toInt().coerceAtLeast(dp(12))
        var startX = 0
        var startY = 0
        var downRawX = 0f
        var downRawY = 0f
        var downTimeMs = 0L
        var maxMovePx = 0
        var dragging = false

        charView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    currentSnapAnimator?.cancel()
                    startX = charParams.x
                    startY = charParams.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    downTimeMs = event.eventTime
                    maxMovePx = 0
                    dragging = false
                    charView.setPressedScale(true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    val dist = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toInt()
                    if (dist > maxMovePx) maxMovePx = dist
                    if (!dragging && maxMovePx > touchSlop) {
                        dragging = true
                    }
                    if (dragging) {
                        val maxX = resources.displayMetrics.widthPixels - charSizePx
                        val maxY = resources.displayMetrics.heightPixels - charSizePx - dp(24)
                        charParams.x = (startX + dx).coerceIn(0, maxX.coerceAtLeast(0))
                        charParams.y = (startY + dy).coerceIn(dp(24), maxY.coerceAtLeast(dp(24)))
                        runCatching { windowManager.updateViewLayout(charView, charParams) }
                        repositionAttachedPill()
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    charView.setPressedScale(false)
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    val finalDist = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toInt()
                    if (finalDist > maxMovePx) maxMovePx = finalDist
                    val elapsedMs = event.eventTime - downTimeMs
                    val moved = dragging || maxMovePx > touchSlop
                    if (moved) {
                        snapCharacterToEdge(charView)
                    } else if (elapsedMs < 380L) {
                        onCharacterTapped()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    charView.setPressedScale(false)
                    // Never trigger a tap/listen interrupt when the gesture was cancelled or intercepted!
                    if (dragging || maxMovePx > touchSlop) {
                        snapCharacterToEdge(charView)
                    }
                    true
                }
                else -> false
            }
        }

        characterView = charView
        windowManager.addView(charView, charParams)
    }

    /**
     * Fit-content text bubble anchored directly above the character's bottom-left/top edge.
     */
    private fun setupAttachedPill() {
        val overlayType = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        pillParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = charParams.x
            y = charParams.y - dp(36)
        }

        val maxPillWidth = (resources.displayMetrics.widthPixels * 0.68f).toInt()
        val rLarge = dp(16).toFloat()
        val rTail = dp(4).toFloat()

        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            alpha = 0f
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                // Attached cleanly below character with subtle upward anchor corner
                cornerRadii = floatArrayOf(
                    rTail, rTail,
                    rLarge, rLarge,
                    rLarge, rLarge,
                    rLarge, rLarge
                )
                setColor(Color.parseColor("#F5141413"))
                setStroke(dp(1), Color.parseColor("#2EFFFFFF"))
            }
            setPadding(dp(12), dp(8), dp(12), dp(8))
            elevation = dp(4).toFloat()
        }

        val text = TextView(this).apply {
            setTextColor(Color.parseColor("#F8F7F4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 5
            maxWidth = maxPillWidth
        }
        pill.addView(
            text,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            setPadding(0, dp(7), 0, 0)
        }

        val cancelBtn = buildPillButton("Cancel", "#2C2C29", "#F3F2EE") {
            AgentStateHolder.state.value.confirmRequest?.onDecision?.invoke(false)
        }
        val allowBtn = buildPillButton("Allow", "#F8F7F4", "#141413") {
            AgentStateHolder.state.value.confirmRequest?.onDecision?.invoke(true)
        }

        val spacing = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(6) }
        buttons.addView(cancelBtn, spacing)
        buttons.addView(allowBtn)

        pill.addView(
            buttons,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        pill.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (!repositionPending) {
                repositionPending = true
                pill.post {
                    repositionPending = false
                    repositionAttachedPill()
                }
            }
        }

        statusView = pill
        statusLabel = text
        confirmRow = buttons
        windowManager.addView(pill, pillParams)
    }

    private fun repositionAttachedPill() {
        val pill = statusView ?: return
        if (pill.visibility != View.VISIBLE) return

        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        val pad = dp(10)
        val pillW = pill.measuredWidth.takeIf { it > 0 } ?: dp(96)
        val pillH = pill.measuredHeight.takeIf { it > 0 } ?: dp(38)

        val onRightHalf = (charParams.x + charSizePx / 2) > (screenW / 2)
        val rLarge = dp(15).toFloat()
        val rTail = dp(4).toFloat()

        // Positioned BELOW the floating character, tightly attached with minimal gap
        val targetX = if (onRightHalf) {
            (charParams.x + charSizePx - pillW - dp(8)).coerceIn(pad, (screenW - pillW - pad).coerceAtLeast(pad))
        } else {
            (charParams.x + dp(10)).coerceIn(pad, (screenW - pillW - pad).coerceAtLeast(pad))
        }
        val belowY = charParams.y + charSizePx - dp(6)
        val targetY = if (belowY + pillH > screenH - dp(24)) {
            (charParams.y - pillH + dp(4)).coerceAtLeast(dp(28))
        } else {
            belowY
        }

        val bg = pill.background as? GradientDrawable
        if (bg != null) {
            bg.cornerRadii = if (onRightHalf) {
                floatArrayOf(rLarge, rLarge, rTail, rTail, rLarge, rLarge, rLarge, rLarge)
            } else {
                floatArrayOf(rTail, rTail, rLarge, rLarge, rLarge, rLarge, rLarge, rLarge)
            }
        }

        if (pillParams.x != targetX || pillParams.y != targetY) {
            pillParams.x = targetX
            pillParams.y = targetY
            runCatching { windowManager.updateViewLayout(pill, pillParams) }
        }
    }

    private fun buildPillButton(
        label: String,
        bgHex: String,
        fgHex: String,
        onClick: () -> Unit
    ): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.parseColor(fgHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(9).toFloat()
                setColor(Color.parseColor(bgHex))
            }
            setPadding(dp(12), dp(5), dp(12), dp(5))
            setOnClickListener { onClick() }
        }
    }

    private fun snapCharacterToEdge(view: View) {
        val screenW = resources.displayMetrics.widthPixels
        val targetX = if (charParams.x + charSizePx / 2 < screenW / 2) {
            edgeMarginPx
        } else {
            screenW - charSizePx - edgeMarginPx
        }
        val start = charParams.x
        currentSnapAnimator?.cancel()
        currentSnapAnimator = ValueAnimator.ofInt(start, targetX).apply {
            duration = 210L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                charParams.x = anim.animatedValue as Int
                runCatching { windowManager.updateViewLayout(view, charParams) }
                repositionAttachedPill()
            }
            start()
        }
        (application as MiDiveApp).settingsStore.updateOrbPosition(targetX, charParams.y)
    }

    private fun onCharacterTapped() {
        val state = AgentStateHolder.state.value
        val app = application as MiDiveApp
        app.cancelPendingAutoListen()
        if (state.isListening) {
            app.voiceController.stopListening()
            AgentStateHolder.setIdle()
            return
        }
        if (state.isSpeaking) {
            app.voiceController.stopSpeaking()
        }
        if (state.isRunning) {
            // Pause current run without wiping task so user can give a correction, side question, or say stop.
            app.orchestrator.stop(reason = "orb_tap_pause", cancelTask = false)
        }

        app.orchestrator.prewarm()
        val intent = Intent(this, VoiceCaptureActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        startActivity(intent)
    }

    private fun renderState(state: AgentUiState) {
        val charView = characterView
        val pill = statusView ?: return
        val label = statusLabel ?: return
        val buttons = confirmRow ?: return

        // Hide floating character and pill when MiDive app is open OR during a screenshot capture
        if (state.isAppInForeground || state.isCapturingScreen) {
            charView?.visibility = View.GONE
            pill.visibility = View.GONE
            lastTextShown = ""
            return
        } else if (charView != null && charView.visibility != View.VISIBLE) {
            charView.visibility = View.VISIBLE
        }

        charView?.setAgentState(
            status = state.status,
            rmsLevel = state.rmsLevel,
            isSpeaking = state.isSpeaking
        )

        val showHeardNow = state.status == AgentStatus.THINKING && state.stepCount == 0 && state.heardText.isNotBlank()
        if (state.status == AgentStatus.THINKING && !showHeardNow) {
            startThinkingDots(label)
        } else {
            stopThinkingDots()
        }

        val text = when {
            showHeardNow -> state.heardText
            state.status == AgentStatus.LISTENING -> state.partialTranscript.ifBlank { "Listening" }
            state.status == AgentStatus.THINKING -> "Thinking..."
            state.status == AgentStatus.ACTING -> state.lastActionLabel.ifBlank { "Working" }
            state.status == AgentStatus.SPEAKING -> state.summary.ifBlank { "Speaking" }
            state.status == AgentStatus.AWAITING_CONFIRM -> state.confirmRequest?.reason ?: "Confirm action"
            state.status == AgentStatus.ERROR -> state.error.ifBlank { "Error" }
            state.status == AgentStatus.DONE -> state.summary
            else -> ""
        }

        val showButtons = state.status == AgentStatus.AWAITING_CONFIRM && state.confirmRequest != null
        buttons.visibility = if (showButtons) View.VISIBLE else View.GONE

        if (text.isNotBlank()) {
            pillLingerJob?.cancel()
            if (state.status == AgentStatus.SPEAKING || state.status == AgentStatus.DONE) {
                if (text != lastTypedTarget) {
                    startProgressiveReveal(label, text)
                }
            } else {
                stopProgressiveReveal()
                if (state.status != AgentStatus.THINKING && text != lastTextShown) {
                    lastTextShown = text
                    label.text = text
                    pill.measure(
                        View.MeasureSpec.makeMeasureSpec(
                            (resources.displayMetrics.widthPixels * 0.68f).toInt(),
                            View.MeasureSpec.AT_MOST
                        ),
                        View.MeasureSpec.UNSPECIFIED
                    )
                }
            }
            if (pill.visibility != View.VISIBLE) {
                pill.visibility = View.VISIBLE
                pill.scaleX = 0.88f
                pill.scaleY = 0.88f
                pill.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(170L).start()
            }
            repositionAttachedPill()
        } else if (pill.visibility == View.VISIBLE) {
            if (state.status == AgentStatus.IDLE && lastTypedTarget.isNotEmpty() && pillLingerJob?.isActive != true) {
                // Ensure the full reply is shown (never stuck at 5%) and keep it readable for a few seconds!
                typewriterJob?.cancel()
                label.text = lastTypedTarget
                repositionAttachedPill()
                pillLingerJob = scope.launch {
                    delay(4_200L)
                    stopProgressiveReveal()
                    lastTextShown = ""
                    pill.animate().alpha(0f).scaleX(0.9f).scaleY(0.9f).setDuration(180L).withEndAction {
                        pill.visibility = View.GONE
                    }.start()
                }
            } else if (state.status != AgentStatus.IDLE) {
                pillLingerJob?.cancel()
                stopProgressiveReveal()
                lastTextShown = ""
                pill.animate().alpha(0f).scaleX(0.9f).scaleY(0.9f).setDuration(140L).withEndAction {
                    pill.visibility = View.GONE
                }.start()
            }
        }

        // Only update foreground notification when running state actually changes
        // (avoids spamming NotificationManager 30x/sec during live RMS updates!)
        if (lastNotifiedRunning != state.isRunning) {
            lastNotifiedRunning = state.isRunning
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification(running = state.isRunning))
        }
    }

    private fun startThinkingDots(label: TextView) {
        if (thinkingAnimJob?.isActive == true) return
        val frames = listOf("Thinking.", "Thinking..", "Thinking...")
        thinkingAnimJob = scope.launch {
            var idx = 0
            while (isActive) {
                label.text = frames[idx % frames.size]
                lastTextShown = label.text.toString()
                idx++
                delay(380L)
            }
        }
    }

    private fun stopThinkingDots() {
        thinkingAnimJob?.cancel()
        thinkingAnimJob = null
    }

    /**
     * Reveals floating bubble words progressively as the assistant speaks,
     * never dumping a full paragraph all at once.
     */
    private fun startProgressiveReveal(label: TextView, fullText: String) {
        val currentDisplayed = label.text?.toString().orEmpty()
        val isStreamingExtension = lastTypedTarget.isNotEmpty() &&
            fullText.startsWith(lastTypedTarget) &&
            currentDisplayed.isNotEmpty()

        lastTypedTarget = fullText
        lastTextShown = fullText

        if (isStreamingExtension) {
            // Already streaming chunk by chunk — append smoothly!
            label.text = fullText
            return
        }

        typewriterJob?.cancel()
        val words = fullText.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.size <= 1) {
            label.text = fullText
            return
        }

        typewriterJob = scope.launch {
            val sb = StringBuilder()
            for (i in words.indices) {
                if (i > 0) sb.append(' ')
                sb.append(words[i])
                label.text = sb.toString()
                val pause = if (words[i].endsWith('.') || words[i].endsWith('?') || words[i].endsWith('!') || words[i].endsWith('।')) {
                    180L
                } else {
                    95L
                }
                delay(pause)
            }
        }
    }

    private fun stopProgressiveReveal() {
        typewriterJob?.cancel()
        typewriterJob = null
        lastTypedTarget = ""
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.overlay_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply { setShowBadge(false) }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(running: Boolean): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopTaskIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AgentOverlayService::class.java).apply { action = ACTION_STOP_AGENT },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val hideIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, AgentOverlayService::class.java).apply { action = ACTION_HIDE },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic_overlay)
            .setContentTitle(
                if (running) getString(R.string.overlay_notification_running)
                else getString(R.string.overlay_notification_title)
            )
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(0, getString(R.string.overlay_action_stop), stopTaskIntent)
            .addAction(0, getString(R.string.overlay_action_hide), hideIntent)
            .build()
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    companion object {
        private const val CHANNEL_ID = "midive_overlay"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_STOP_AGENT = "com.midive.agent.ACTION_STOP_AGENT"
        const val ACTION_HIDE = "com.midive.agent.ACTION_HIDE_OVERLAY"

        fun start(context: Context) {
            if (!Settings.canDrawOverlays(context)) return
            val intent = Intent(context, AgentOverlayService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AgentOverlayService::class.java))
        }
    }
}
