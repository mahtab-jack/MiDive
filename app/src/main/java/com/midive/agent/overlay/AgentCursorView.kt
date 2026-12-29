package com.midive.agent.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import com.midive.agent.data.HighlightEvent
import com.midive.agent.data.HighlightShape
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Non-touchable floating overlay canvas that renders:
 * - pixel-exact virtual cursor + swipe trail (offset-compensated via getLocationOnScreen)
 * - on-screen guidance annotations: circle, box/square, and arrow with optional label chip
 */
class AgentCursorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var curX = -100f
    private var curY = -100f
    private var cursorAlpha = 0f
    private var rippleProgress = 1f
    private var rippleX = 0f
    private var rippleY = 0f

    private var swipeActive = false
    private var swipeStartX = 0f
    private var swipeStartY = 0f

    // Highlight annotation state (circle, box, arrow + label)
    private var activeHighlight: HighlightEvent? = null
    private var highlightAlpha = 0f
    private var highlightPulse = 0f
    private var highlightFadeAnim: ValueAnimator? = null
    private var highlightPulseAnim: ValueAnimator? = null
    private val highlightHideRunnable = Runnable { fadeOutHighlight() }

    private val screenLoc = IntArray(2)
    private var moveAnim: ValueAnimator? = null
    private var rippleAnim: ValueAnimator? = null
    private var fadeAnim: ValueAnimator? = null
    private val handler = Handler(Looper.getMainLooper())
    private val hideRunnable = Runnable { fadeOut() }

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(95, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#56B6F8")
        style = Paint.Style.STROKE
        strokeWidth = dp(2.4f)
    }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#56B6F8")
        style = Paint.Style.STROKE
        strokeWidth = dp(3.0f)
        strokeCap = Paint.Cap.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#141413")
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F8F7F4")
        style = Paint.Style.STROKE
        strokeWidth = dp(2.2f)
    }
    private val centerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8CD0FF")
        style = Paint.Style.FILL
    }

    // Highlight paints (crisp high-contrast sky blue + subtle dark backing pill)
    private val hlFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3B82F6")
        style = Paint.Style.FILL
    }
    private val hlStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = dp(3.4f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val hlOuterStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0F172A")
        style = Paint.Style.STROKE
        strokeWidth = dp(6.0f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F2141413")
        style = Paint.Style.FILL
    }
    private val labelBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = dp(1.2f)
    }
    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F8F7F4")
        textSize = sp(12.5f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val arrowHeadPath = Path()
    private val boxRect = RectF()
    private val labelRect = RectF()

    private fun toLocal(screenX: Float, screenY: Float): Pair<Float, Float> {
        getLocationOnScreen(screenLoc)
        return (screenX - screenLoc[0]) to (screenY - screenLoc[1])
    }

    fun showTap(screenX: Float, screenY: Float) {
        handler.removeCallbacks(hideRunnable)
        fadeAnim?.cancel()
        moveAnim?.cancel()
        swipeActive = false
        cursorAlpha = 1f

        val (x, y) = toLocal(screenX, screenY)
        if (curX < 0f || curY < 0f) {
            curX = x
            curY = y
            triggerRipple(x, y)
            invalidate()
        } else {
            val startX = curX
            val startY = curY
            moveAnim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 190L
                interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
                addUpdateListener { anim ->
                    val f = anim.animatedValue as Float
                    curX = startX + (x - startX) * f
                    curY = startY + (y - startY) * f
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        curX = x
                        curY = y
                        triggerRipple(x, y)
                    }
                })
                start()
            }
        }

        handler.postDelayed(hideRunnable, 950L)
    }

    fun showSwipe(screenX1: Float, screenY1: Float, screenX2: Float, screenY2: Float) {
        handler.removeCallbacks(hideRunnable)
        fadeAnim?.cancel()
        moveAnim?.cancel()
        cursorAlpha = 1f

        val (x1, y1) = toLocal(screenX1, screenY1)
        val (x2, y2) = toLocal(screenX2, screenY2)
        swipeActive = true
        swipeStartX = x1
        swipeStartY = y1
        curX = x1
        curY = y1
        triggerRipple(x1, y1)

        moveAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 320L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                curX = x1 + (x2 - x1) * f
                curY = y1 + (y2 - y1) * f
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    curX = x2
                    curY = y2
                    triggerRipple(x2, y2)
                }
            })
            start()
        }

        handler.postDelayed(hideRunnable, 850L)
    }

    fun showHighlight(event: HighlightEvent) {
        handler.removeCallbacks(highlightHideRunnable)
        highlightFadeAnim?.cancel()
        highlightPulseAnim?.cancel()
        activeHighlight = event
        highlightAlpha = 1f

        highlightPulseAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 950L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                highlightPulse = anim.animatedValue as Float
                invalidate()
            }
            start()
        }

        invalidate()
        handler.postDelayed(highlightHideRunnable, event.durationMs.coerceIn(2_000L, 12_000L))
    }

    fun clearHighlight() {
        handler.removeCallbacks(highlightHideRunnable)
        highlightFadeAnim?.cancel()
        highlightPulseAnim?.cancel()
        activeHighlight = null
        highlightAlpha = 0f
        invalidate()
    }

    fun hideNow() {
        handler.removeCallbacks(hideRunnable)
        moveAnim?.cancel()
        rippleAnim?.cancel()
        fadeAnim?.cancel()
        swipeActive = false
        cursorAlpha = 0f
        rippleProgress = 1f
        clearHighlight()
        invalidate()
    }

    private fun triggerRipple(x: Float, y: Float) {
        rippleX = x
        rippleY = y
        rippleAnim?.cancel()
        rippleAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 360L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                rippleProgress = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun fadeOut() {
        fadeAnim?.cancel()
        val startAlpha = cursorAlpha
        fadeAnim = ValueAnimator.ofFloat(startAlpha, 0f).apply {
            duration = 260L
            addUpdateListener { anim ->
                cursorAlpha = anim.animatedValue as Float
                if (cursorAlpha <= 0.02f) swipeActive = false
                invalidate()
            }
            start()
        }
    }

    private fun fadeOutHighlight() {
        highlightFadeAnim?.cancel()
        val startAlpha = highlightAlpha
        highlightFadeAnim = ValueAnimator.ofFloat(startAlpha, 0f).apply {
            duration = 360L
            addUpdateListener { anim ->
                highlightAlpha = anim.animatedValue as Float
                if (highlightAlpha <= 0.02f) {
                    highlightPulseAnim?.cancel()
                    activeHighlight = null
                }
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // 1. Draw active highlight annotation (box, circle, arrow + label pill)
        val hl = activeHighlight
        if (hl != null && highlightAlpha > 0.01f) {
            drawHighlight(canvas, hl)
        }

        if (cursorAlpha <= 0.01f && rippleProgress >= 0.99f) return

        // 2. Scroll/swipe path trail showing exact movement
        if (swipeActive && cursorAlpha > 0.01f) {
            trailPaint.alpha = (cursorAlpha * 140f).toInt().coerceIn(0, 255)
            canvas.drawLine(swipeStartX, swipeStartY, curX, curY, trailPaint)
        }

        // 3. Expanding ripple ring centered on exact target coordinate
        if (rippleProgress < 1f) {
            val r = dp(8f) + dp(24f) * rippleProgress
            ringPaint.alpha = ((1f - rippleProgress) * 210f).toInt().coerceIn(0, 255)
            ringPaint.strokeWidth = dp(2.4f) * (1f - rippleProgress * 0.55f)
            canvas.drawCircle(rippleX, rippleY, r, ringPaint)
        }

        // 4. Cursor dot
        if (cursorAlpha > 0.01f) {
            val alpha = (cursorAlpha * 255f).toInt().coerceIn(0, 255)
            val radius = dp(8.5f)

            shadowPaint.alpha = (alpha * 0.35f).toInt()
            canvas.drawCircle(curX, curY + dp(1.5f), radius + dp(2f), shadowPaint)

            dotPaint.alpha = alpha
            canvas.drawCircle(curX, curY, radius, dotPaint)

            borderPaint.alpha = alpha
            canvas.drawCircle(curX, curY, radius, borderPaint)

            centerGlowPaint.alpha = alpha
            canvas.drawCircle(curX, curY, dp(2.6f), centerGlowPaint)
        }
    }

    private fun drawHighlight(canvas: Canvas, hl: HighlightEvent) {
        val (l, t) = toLocal(hl.left, hl.top)
        val (r, b) = toLocal(hl.right, hl.bottom)
        val (ex, ey) = toLocal(hl.endX, hl.endY)

        val alphaInt = (highlightAlpha * 255f).toInt().coerceIn(0, 255)
        val pulseExpand = dp(4f) * highlightPulse
        val pad = dp(8f) + pulseExpand

        hlOuterStrokePaint.alpha = (alphaInt * 0.45f).toInt()
        hlStrokePaint.alpha = alphaInt
        hlFillPaint.alpha = (alphaInt * (0.14f + 0.06f * highlightPulse)).toInt()

        val labelAnchorX: Float
        val labelAnchorY: Float

        when (hl.shape) {
            HighlightShape.BOX -> {
                val radius = dp(14f)
                boxRect.set(l - pad, t - pad, r + pad, b + pad)
                canvas.drawRoundRect(boxRect, radius, radius, hlFillPaint)
                canvas.drawRoundRect(boxRect, radius, radius, hlOuterStrokePaint)
                canvas.drawRoundRect(boxRect, radius, radius, hlStrokePaint)
                labelAnchorX = boxRect.centerX()
                labelAnchorY = boxRect.top - dp(10f)
            }
            HighlightShape.CIRCLE -> {
                val cx = (l + r) / 2f
                val cy = (t + b) / 2f
                val baseR = max(r - l, b - t) / 2f
                val radius = max(dp(26f), baseR) + pad
                canvas.drawCircle(cx, cy, radius, hlFillPaint)
                canvas.drawCircle(cx, cy, radius, hlOuterStrokePaint)
                canvas.drawCircle(cx, cy, radius, hlStrokePaint)
                labelAnchorX = cx
                labelAnchorY = cy - radius - dp(10f)
            }
            HighlightShape.ARROW -> {
                val tipX = ex
                val tipY = ey
                val startX = l
                val startY = t
                val shift = dp(6f) * highlightPulse
                val angle = atan2((tipY - startY).toDouble(), (tipX - startX).toDouble())
                val adjTipX = tipX - (cos(angle) * shift).toFloat()
                val adjTipY = tipY - (sin(angle) * shift).toFloat()

                canvas.drawLine(startX, startY, adjTipX, adjTipY, hlOuterStrokePaint)
                canvas.drawLine(startX, startY, adjTipX, adjTipY, hlStrokePaint)

                val headLen = dp(16f)
                val wing = 0.48
                arrowHeadPath.reset()
                arrowHeadPath.moveTo(adjTipX, adjTipY)
                arrowHeadPath.lineTo(
                    adjTipX - (headLen * cos(angle - wing)).toFloat(),
                    adjTipY - (headLen * sin(angle - wing)).toFloat()
                )
                arrowHeadPath.moveTo(adjTipX, adjTipY)
                arrowHeadPath.lineTo(
                    adjTipX - (headLen * cos(angle + wing)).toFloat(),
                    adjTipY - (headLen * sin(angle + wing)).toFloat()
                )
                canvas.drawPath(arrowHeadPath, hlOuterStrokePaint)
                canvas.drawPath(arrowHeadPath, hlStrokePaint)

                // Small target dot at tip
                canvas.drawCircle(tipX, tipY, dp(6f), hlFillPaint)
                labelAnchorX = startX
                labelAnchorY = startY - dp(12f)
            }
        }

        val text = hl.label.trim()
        if (text.isNotEmpty()) {
            drawLabelChip(canvas, text, labelAnchorX, labelAnchorY, alphaInt, fallbackBelowY = b + pad + dp(10f))
        }
    }

    private fun drawLabelChip(
        canvas: Canvas,
        text: String,
        anchorX: Float,
        preferredTopY: Float,
        alphaInt: Int,
        fallbackBelowY: Float
    ) {
        val textW = labelTextPaint.measureText(text)
        val fm = labelTextPaint.fontMetrics
        val padH = dp(12f)
        val padV = dp(7f)
        val chipW = textW + padH * 2
        val chipH = (fm.descent - fm.ascent) + padV * 2

        val left = (anchorX - chipW / 2f).coerceIn(dp(12f), max(dp(12f), width - chipW - dp(12f)))
        val top = if (preferredTopY - chipH < dp(36f)) {
            fallbackBelowY.coerceAtMost(max(dp(36f), height - chipH - dp(24f)))
        } else {
            preferredTopY - chipH
        }
        labelRect.set(left, top, left + chipW, top + chipH)

        labelBgPaint.alpha = (alphaInt * 0.94f).toInt()
        labelBorderPaint.alpha = alphaInt
        labelTextPaint.alpha = alphaInt

        canvas.drawRoundRect(labelRect, chipH / 2f, chipH / 2f, labelBgPaint)
        canvas.drawRoundRect(labelRect, chipH / 2f, chipH / 2f, labelBorderPaint)
        val baseline = labelRect.centerY() - (fm.ascent + fm.descent) / 2f
        canvas.drawText(text, left + padH, baseline, labelTextPaint)
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
    private fun sp(value: Float): Float = value * resources.displayMetrics.scaledDensity
}
