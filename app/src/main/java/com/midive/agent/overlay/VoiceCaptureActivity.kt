package com.midive.agent.overlay

import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.midive.agent.MiDiveApp
import com.midive.agent.R
import com.midive.agent.agent.AgentStateHolder
import com.midive.agent.util.PermissionHelper

/**
 * Lightweight, non-blocking voice capture host for background overlay triggers.
 * NEVER covers the full screen or intercepts touches on the underlying app.
 */
class VoiceCaptureActivity : ComponentActivity() {

    private var started = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val app = application as MiDiveApp
        if (!PermissionHelper.hasMicrophone(this)) {
            AgentStateHolder.setError("Allow microphone")
            closeImmediately()
            return
        }

        val showBottomPill = app.settingsStore.settings.value.showListeningPill

        // Shrink window to zero/wrap-content so all touches pass straight through to the app behind!
        window?.apply {
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            if (showBottomPill) {
                setLayout(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT
                )
                addFlags(
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                )
                attributes = attributes.apply {
                    y = (36 * resources.displayMetrics.density).toInt()
                }
            } else {
                setLayout(1, 1)
                addFlags(
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                )
            }
        }

        if (showBottomPill) {
            setContent {
                val state by AgentStateHolder.state.collectAsState()
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(24.dp))
                        .background(Color(0xF5141413))
                        .border(1.dp, Color(0x30FFFFFF), RoundedCornerShape(24.dp))
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_graphic_eq),
                        contentDescription = null,
                        tint = Color(0xFFE4F0FA),
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = state.partialTranscript.ifBlank { "Listening" },
                        color = Color(0xFFF8F7F4),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Icon(
                        painter = painterResource(R.drawable.ic_close),
                        contentDescription = "Cancel",
                        tint = Color(0xFF9A9891),
                        modifier = Modifier
                            .size(18.dp)
                            .clickable { cancelAndClose() }
                    )
                }
            }
        }

        if (!started) {
            started = true
            app.orchestrator.prewarm()
            app.voiceController.startListening(
                onResult = { transcript ->
                    closeImmediately()
                    app.orchestrator.startCommand(transcript, inputSource = "overlay_voice")
                },
                onError = { err ->
                    if (err == "No speech heard" || err == "Timed out") {
                        AgentStateHolder.setIdle()
                    } else {
                        AgentStateHolder.setError(err)
                    }
                    closeImmediately()
                }
            )
            // Keep the non-touchable 1x1 host alive until recording finishes (Android 14/15 mic rules).
            // Safety cap guarantees it can never linger if a recognizer stalls.
            if (!showBottomPill) {
                window?.decorView?.postDelayed({
                    if (!isFinishing) closeImmediately()
                }, 25_000L)
            }
        }
    }

    private fun cancelAndClose() {
        (application as MiDiveApp).voiceController.stopListening()
        AgentStateHolder.setIdle()
        closeImmediately()
    }

    private fun closeImmediately() {
        if (isFinishing) return
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
