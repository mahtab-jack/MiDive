package com.midive.agent.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import com.midive.agent.data.AgentStatus
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Sculpted 3D-shaded 60fps animated companion character.
 * Renders a volumetric glossy orb with soft ground shadow, ambient rim glow,
 * directional specular glass sheen, expressive catchlight eyes, and voice waveforms.
 */
class AgentCharacterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var status: AgentStatus = AgentStatus.IDLE
    private var rmsLevel: Float = 0f
    private var smoothRms: Float = 0f
    private var pressScale: Float = 1f
    private var isSpeaking: Boolean = false

    private var startTimeMs: Long = SystemClock.uptimeMillis()
    private var blinkStartMs: Long = startTimeMs + 2800L
    private var errorEnteredMs: Long = 0L
    private var wasError: Boolean = false

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bouncePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val visorPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val specularPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val eyeGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        strokeCap = Paint.Cap.ROUND
    }
    private val glintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(235, 255, 255, 255)
        style = Paint.Style.FILL
    }
    private val mouthPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        strokeCap = Paint.Cap.ROUND
    }
    private val orbitDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val eyeRect = RectF()
    private val arcRect = RectF()
    private val shadowRect = RectF()
    private val visorRect = RectF()

    private var lastGlowKey = 0
    private var lastRadius = -1f
    private var lastBodyAccent = Color.TRANSPARENT

    // Smooth RGB accent blending
    private var curR = 138f
    private var curG = 165f
    private var curB = 200f

    fun setAgentState(status: AgentStatus, rmsLevel: Float, isSpeaking: Boolean) {
        if (status == AgentStatus.ERROR && !wasError) {
            errorEnteredMs = SystemClock.uptimeMillis()
            wasError = true
        } else if (status != AgentStatus.ERROR) {
            wasError = false
        }
        this.status = status
        this.rmsLevel = rmsLevel.coerceIn(0f, 1f)
        this.isSpeaking = isSpeaking
        invalidate()
    }

    fun setPressedScale(pressed: Boolean) {
        pressScale = if (pressed) 0.91f else 1f
        invalidate()
    }

    private fun effectiveStatus(): AgentStatus {
        if (status == AgentStatus.ERROR && errorEnteredMs > 0L) {
            val elapsed = SystemClock.uptimeMillis() - errorEnteredMs
            if (elapsed > 2600L) {
                return AgentStatus.IDLE
            }
        }
        return if (isSpeaking && (status == AgentStatus.IDLE || status == AgentStatus.DONE || status == AgentStatus.SPEAKING)) {
            AgentStatus.SPEAKING
        } else {
            status
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val now = SystemClock.uptimeMillis()
        val t = (now - startTimeMs) / 1000f
        val state = effectiveStatus()

        smoothRms += (rmsLevel - smoothRms) * 0.28f

        val (targetR, targetG, targetB) = when (state) {
            AgentStatus.IDLE -> Triple(148f, 178f, 212f)
            AgentStatus.LISTENING -> Triple(86f, 182f, 248f)
            AgentStatus.THINKING -> Triple(156f, 152f, 248f)
            AgentStatus.ACTING -> Triple(74f, 214f, 194f)
            AgentStatus.SPEAKING -> Triple(112f, 204f, 248f)
            AgentStatus.AWAITING_CONFIRM -> Triple(242f, 186f, 76f)
            AgentStatus.DONE -> Triple(112f, 210f, 138f)
            AgentStatus.ERROR -> Triple(236f, 108f, 104f)
        }
        curR += (targetR - curR) * 0.14f
        curG += (targetG - curG) * 0.14f
        curB += (targetB - curB) * 0.14f
        val accentR = curR.toInt()
        val accentG = curG.toInt()
        val accentB = curB.toInt()
        val accentColor = Color.rgb(accentR, accentG, accentB)

        val cx = width * 0.5f
        val cy = height * 0.46f
        val minDim = width.coerceAtMost(height).toFloat()
        val baseRadius = minDim * 0.33f

        // Smooth physical motion per state
        val breath = sin(t * 2.0f)
        val (offsetX, offsetY, scaleX, scaleY, tiltDeg) = when (state) {
            AgentStatus.IDLE -> Motion(0f, breath * minDim * 0.014f, 1f + breath * 0.012f, 1f - breath * 0.012f, sin(t * 0.9f) * 2.2f)
            AgentStatus.LISTENING -> {
                val amp = 0.025f + smoothRms * 0.095f
                Motion(0f, sin(t * 3.8f) * minDim * 0.01f, 1f + amp, 1f + amp * 0.85f, sin(t * 2.4f) * 3.2f)
            }
            AgentStatus.THINKING -> Motion(
                cos(t * 1.9f) * minDim * 0.012f,
                sin(t * 3.2f) * minDim * 0.024f,
                1f + sin(t * 3.2f) * 0.018f,
                1f - sin(t * 3.2f) * 0.016f,
                sin(t * 1.8f) * 5.0f
            )
            AgentStatus.ACTING -> {
                val bounce = sin(t * 7.2f)
                Motion(cos(t * 3.6f) * minDim * 0.018f, bounce * minDim * 0.026f, 1f + bounce * 0.028f, 1f - bounce * 0.025f, cos(t * 3.6f) * 4.5f)
            }
            AgentStatus.SPEAKING -> {
                val pulse = sin(t * 10.5f) * 0.5f + 0.5f
                Motion(0f, -pulse * minDim * 0.016f, 1f + pulse * 0.042f, 1f + pulse * 0.028f, sin(t * 3.0f) * 2.5f)
            }
            AgentStatus.AWAITING_CONFIRM -> Motion(0f, sin(t * 4.5f) * minDim * 0.012f, 1.02f, 1.02f, sin(t * 2.5f) * 3.5f)
            AgentStatus.DONE -> {
                val hop = sin(t * 4.0f).coerceAtLeast(0f)
                Motion(0f, -hop * minDim * 0.024f, 1.01f, 1.01f, sin(t * 2.5f) * 2.8f)
            }
            AgentStatus.ERROR -> {
                val errElapsed = SystemClock.uptimeMillis() - errorEnteredMs
                if (errElapsed < 750L) {
                    val decay = 1f - (errElapsed / 750f)
                    Motion(sin(t * 26f) * minDim * 0.022f * decay, 0f, 1f, 1f, sin(t * 26f) * 4.2f * decay)
                } else {
                    Motion(0f, 0f, 1f, 1f, 0f)
                }
            }
        }

        // Ground contact shadow beneath the hovering orb
        val heightFactor = (1f - (offsetY / (minDim * 0.08f))).coerceIn(0.72f, 1.18f)
        val shadowW = baseRadius * 0.92f * heightFactor
        val shadowH = baseRadius * 0.16f * heightFactor
        val shadowY = cy + baseRadius * 1.18f
        val shadowAlpha = (62f * (1.28f - heightFactor * 0.35f)).toInt().coerceIn(22, 72)
        shadowRect.set(cx + offsetX * 0.5f - shadowW, shadowY - shadowH, cx + offsetX * 0.5f + shadowW, shadowY + shadowH)
        shadowPaint.shader = RadialGradient(
            shadowRect.centerX(), shadowRect.centerY(), shadowW.coerceAtLeast(1f),
            Color.argb(shadowAlpha, 12, 12, 14),
            Color.argb(0, 12, 12, 14),
            Shader.TileMode.CLAMP
        )
        canvas.drawOval(shadowRect, shadowPaint)

        // Outer soft aurora glow
        val glowAlpha = when (state) {
            AgentStatus.IDLE -> 44
            AgentStatus.LISTENING -> (96 + smoothRms * 76).toInt().coerceAtMost(180)
            AgentStatus.THINKING, AgentStatus.ACTING, AgentStatus.SPEAKING -> 122
            AgentStatus.AWAITING_CONFIRM -> 128
            AgentStatus.DONE -> 108
            AgentStatus.ERROR -> 118
        }
        val glowRadius = baseRadius * (1.50f + if (state == AgentStatus.LISTENING) smoothRms * 0.14f else sin(t * 2.6f) * 0.04f)
        val glowKey = (glowAlpha shl 24) or (accentR shl 16) or (accentG shl 8) or accentB
        if (glowKey != lastGlowKey || abs(glowRadius - lastRadius) > 2f) {
            lastGlowKey = glowKey
            lastRadius = glowRadius
            haloPaint.shader = RadialGradient(
                cx + offsetX, cy + offsetY, glowRadius,
                Color.argb(glowAlpha, accentR, accentG, accentB),
                Color.argb(0, accentR, accentG, accentB),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawCircle(cx + offsetX, cy + offsetY, glowRadius, haloPaint)

        // Orbiting luminous particles while thinking/working
        if (state == AgentStatus.THINKING || state == AgentStatus.ACTING) {
            val orbitR = baseRadius * 1.24f
            val dotCount = if (state == AgentStatus.THINKING) 3 else 4
            val speed = if (state == AgentStatus.THINKING) 2.7f else 4.6f
            for (i in 0 until dotCount) {
                val angle = (t * speed) + (i * (2.0 * PI / dotCount)).toFloat()
                val depth = sin(angle) // -1 back to +1 front
                val dx = cx + offsetX + cos(angle) * orbitR
                val dy = cy + offsetY + sin(angle) * orbitR * 0.56f
                val alpha = ((125 + depth * 115).toInt()).coerceIn(60, 245)
                val dotSize = baseRadius * (0.068f + (depth + 1f) * 0.022f)
                orbitDotPaint.color = Color.argb(alpha, accentR, accentG, accentB)
                canvas.drawCircle(dx, dy, dotSize, orbitDotPaint)
            }
        }

        // Expanding ripple rings for listening / speaking
        if (state == AgentStatus.LISTENING || state == AgentStatus.SPEAKING) {
            val speed = if (state == AgentStatus.SPEAKING) 2.1f else 1.45f
            for (ringIdx in 0..1) {
                val phase = (t * speed + ringIdx * 0.5f) % 1f
                val rippleR = baseRadius * (1.03f + phase * (0.36f + smoothRms * 0.14f))
                ringPaint.strokeWidth = (minDim * 0.018f) * (1f - phase * 0.5f)
                ringPaint.color = Color.argb(((1f - phase) * 120f).toInt(), accentR, accentG, accentB)
                canvas.drawCircle(cx + offsetX, cy + offsetY, rippleR, ringPaint)
            }
        }

        // Sculpted 3D glossy companion orb
        canvas.save()
        canvas.translate(cx + offsetX, cy + offsetY)
        canvas.rotate(tiltDeg)
        canvas.scale(scaleX * pressScale, scaleY * pressScale)

        // Core volumetric ceramic/obsidian sphere gradient
        if (accentColor != lastBodyAccent) {
            lastBodyAccent = accentColor
            bodyPaint.shader = RadialGradient(
                -baseRadius * 0.28f, -baseRadius * 0.34f, baseRadius * 1.48f,
                intArrayOf(
                    Color.rgb(66, 68, 72),
                    Color.rgb(30, 31, 34),
                    Color.rgb(16, 16, 18),
                    Color.rgb(22, 24, 28)
                ),
                floatArrayOf(0f, 0.38f, 0.78f, 1f),
                Shader.TileMode.CLAMP
            )
            // Lower colored rim bounce light inside the orb
            bouncePaint.shader = RadialGradient(
                0f, baseRadius * 0.85f, baseRadius * 1.1f,
                Color.argb(120, accentR, accentG, accentB),
                Color.argb(0, accentR, accentG, accentB),
                Shader.TileMode.CLAMP
            )
            // Soft curved top glass specular reflection
            visorPaint.shader = LinearGradient(
                0f, -baseRadius * 0.92f, 0f, -baseRadius * 0.10f,
                intArrayOf(Color.argb(95, 255, 255, 255), Color.argb(12, 255, 255, 255), Color.argb(0, 255, 255, 255)),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            specularPaint.shader = RadialGradient(
                -baseRadius * 0.34f, -baseRadius * 0.44f, baseRadius * 0.32f,
                Color.argb(145, 255, 255, 255),
                Color.argb(0, 255, 255, 255),
                Shader.TileMode.CLAMP
            )
        }

        // Draw sphere base + inner rim bounce
        canvas.drawCircle(0f, 0f, baseRadius, bodyPaint)
        canvas.drawCircle(0f, 0f, baseRadius, bouncePaint)

        // Subtle recessed dark glass face visor
        visorRect.set(-baseRadius * 0.74f, -baseRadius * 0.52f, baseRadius * 0.74f, baseRadius * 0.54f)
        val visorBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(110, 8, 9, 12)
        }
        canvas.drawRoundRect(visorRect, baseRadius * 0.46f, baseRadius * 0.46f, visorBg)

        // Curved top glass reflection sheen
        canvas.save()
        canvas.translate(-baseRadius * 0.04f, -baseRadius * 0.08f)
        canvas.scale(0.84f, 0.56f)
        canvas.drawCircle(0f, -baseRadius * 0.48f, baseRadius * 0.88f, visorPaint)
        canvas.restore()

        // Crisp specular highlight droplet
        canvas.drawCircle(-baseRadius * 0.34f, -baseRadius * 0.44f, baseRadius * 0.24f, specularPaint)

        // Subtle metallic outer rim
        ringPaint.strokeWidth = (baseRadius * 0.045f).coerceAtLeast(1.4f)
        ringPaint.color = if (state == AgentStatus.IDLE) {
            Color.argb(95, 220, 226, 236)
        } else {
            Color.argb(215, accentR, accentG, accentB)
        }
        canvas.drawCircle(0f, 0f, baseRadius - ringPaint.strokeWidth * 0.5f, ringPaint)

        // Natural blink cycle
        if (now > blinkStartMs + 165L) {
            blinkStartMs = now + 2600L + (now % 1900L)
        }
        val blinkFactor = if (now >= blinkStartMs && now <= blinkStartMs + 165L) {
            val p = (now - blinkStartMs) / 165f
            1f - sin(p * PI.toFloat())
        } else {
            1f
        }

        // Expressive glowing eyes with subtle catchlight glint
        val eyeColor = blendWhite(accentColor, 0.62f)
        val eyeSpacing = baseRadius * 0.31f
        val gazeX = when (state) {
            AgentStatus.THINKING -> sin(t * 2.0f) * baseRadius * 0.14f
            AgentStatus.ACTING -> cos(t * 3.8f) * baseRadius * 0.12f
            AgentStatus.IDLE -> sin(t * 0.7f) * baseRadius * 0.05f
            else -> 0f
        }
        val gazeY = when (state) {
            AgentStatus.THINKING -> -baseRadius * 0.10f
            AgentStatus.LISTENING -> -baseRadius * 0.04f
            else -> -baseRadius * 0.05f
        }

        // Soft eye bloom behind luminous eyes
        eyeGlowPaint.shader = RadialGradient(
            gazeX, gazeY, baseRadius * 0.62f,
            Color.argb(if (state == AgentStatus.IDLE) 45 else 95, accentR, accentG, accentB),
            Color.argb(0, accentR, accentG, accentB),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(gazeX, gazeY, baseRadius * 0.62f, eyeGlowPaint)

        eyePaint.color = eyeColor
        if (state == AgentStatus.DONE) {
            eyePaint.style = Paint.Style.STROKE
            eyePaint.strokeWidth = baseRadius * 0.105f
            val r = baseRadius * 0.145f
            arcRect.set(-eyeSpacing - r, gazeY - r * 0.6f, -eyeSpacing + r, gazeY + r * 1.15f)
            canvas.drawArc(arcRect, 192f, 156f, false, eyePaint)
            arcRect.set(eyeSpacing - r, gazeY - r * 0.6f, eyeSpacing + r, gazeY + r * 1.15f)
            canvas.drawArc(arcRect, 192f, 156f, false, eyePaint)
            eyePaint.style = Paint.Style.FILL
        } else if (state == AgentStatus.ERROR) {
            eyePaint.style = Paint.Style.STROKE
            eyePaint.strokeWidth = baseRadius * 0.095f
            val e = baseRadius * 0.115f
            canvas.drawLine(-eyeSpacing - e, gazeY - e * 0.5f, -eyeSpacing + e, gazeY + e * 0.5f, eyePaint)
            canvas.drawLine(eyeSpacing - e, gazeY + e * 0.5f, eyeSpacing + e, gazeY - e * 0.5f, eyePaint)
            eyePaint.style = Paint.Style.FILL
        } else {
            val eyeW = baseRadius * 0.21f
            val baseEyeH = when (state) {
                AgentStatus.LISTENING -> baseRadius * (0.31f + smoothRms * 0.055f)
                AgentStatus.AWAITING_CONFIRM -> baseRadius * 0.34f
                AgentStatus.ACTING -> baseRadius * 0.25f
                else -> baseRadius * 0.285f
            }
            val eyeH = (baseEyeH * blinkFactor).coerceAtLeast(baseRadius * 0.055f)
            val corner = eyeW * 0.5f

            for (sign in listOf(-1f, 1f)) {
                val ex = sign * eyeSpacing + gazeX
                eyeRect.set(ex - eyeW * 0.5f, gazeY - eyeH * 0.5f, ex + eyeW * 0.5f, gazeY + eyeH * 0.5f)
                canvas.drawRoundRect(eyeRect, corner, corner, eyePaint)
                // Tiny crisp catchlight glint when eyes are open
                if (blinkFactor > 0.55f) {
                    canvas.drawCircle(ex - eyeW * 0.16f, gazeY - eyeH * 0.22f, eyeW * 0.18f, glintPaint)
                }
            }
        }

        // Expressive lower voice / smile indicator
        mouthPaint.color = eyeColor
        val mouthY = baseRadius * 0.32f
        when (state) {
            AgentStatus.SPEAKING, AgentStatus.LISTENING -> {
                val barCount = 5
                val barGap = baseRadius * 0.115f
                val barW = baseRadius * 0.062f
                for (i in 0 until barCount) {
                    val x = (i - 2) * barGap
                    val centerBias = 1f - abs(i - 2) * 0.22f
                    val wave = if (state == AgentStatus.SPEAKING) {
                        0.32f + 0.68f * (sin(t * 14f + i * 1.15f) * 0.5f + 0.5f)
                    } else {
                        0.26f + (smoothRms * 0.74f) * (sin(t * 9.5f + i * 1.0f) * 0.5f + 0.5f)
                    }
                    val h = (baseRadius * 0.24f * wave * centerBias).coerceAtLeast(barW)
                    eyeRect.set(x - barW * 0.5f, mouthY - h * 0.5f, x + barW * 0.5f, mouthY + h * 0.5f)
                    canvas.drawRoundRect(eyeRect, barW * 0.5f, barW * 0.5f, mouthPaint)
                }
            }
            AgentStatus.AWAITING_CONFIRM -> {
                canvas.drawCircle(0f, mouthY, baseRadius * 0.08f, mouthPaint)
            }
            AgentStatus.DONE -> {
                mouthPaint.style = Paint.Style.STROKE
                mouthPaint.strokeWidth = baseRadius * 0.07f
                arcRect.set(-baseRadius * 0.16f, mouthY - baseRadius * 0.12f, baseRadius * 0.16f, mouthY + baseRadius * 0.09f)
                canvas.drawArc(arcRect, 18f, 144f, false, mouthPaint)
                mouthPaint.style = Paint.Style.FILL
            }
            AgentStatus.IDLE -> {
                // Subtle calm curved micro-smile
                mouthPaint.style = Paint.Style.STROKE
                mouthPaint.strokeWidth = baseRadius * 0.05f
                mouthPaint.color = Color.argb(135, Color.red(eyeColor), Color.green(eyeColor), Color.blue(eyeColor))
                arcRect.set(-baseRadius * 0.12f, mouthY - baseRadius * 0.08f, baseRadius * 0.12f, mouthY + baseRadius * 0.05f)
                canvas.drawArc(arcRect, 20f, 140f, false, mouthPaint)
                mouthPaint.style = Paint.Style.FILL
            }
            else -> Unit
        }

        canvas.restore()

        if (isAttachedToWindow && visibility == VISIBLE) {
            postInvalidateOnAnimation()
        }
    }

    private fun blendWhite(color: Int, whiteRatio: Float): Int {
        val inv = 1f - whiteRatio
        val r = (Color.red(color) * inv + 255f * whiteRatio).toInt().coerceIn(0, 255)
        val g = (Color.green(color) * inv + 255f * whiteRatio).toInt().coerceIn(0, 255)
        val b = (Color.blue(color) * inv + 255f * whiteRatio).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    private data class Motion(val x: Float, val y: Float, val sx: Float, val sy: Float, val tilt: Float)
}
