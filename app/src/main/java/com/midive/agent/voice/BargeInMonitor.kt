package com.midive.agent.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Lightweight local voice-activity monitor that lets the user speak to interrupt
 * the agent while it is THINKING or ACTING (switches straight to LISTENING mode).
 * Uses zero network/API calls and stops cleanly before active recording or TTS playback.
 */
class BargeInMonitor {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null
    private val running = AtomicBoolean(false)

    @SuppressLint("MissingPermission")
    fun start(duringPlayback: Boolean = false, onUserSpoke: (peakRms: Float) -> Unit) {
        if (running.getAndSet(true)) return

        val threshold = if (duringPlayback) PLAYBACK_TRIGGER_THRESHOLD else TRIGGER_THRESHOLD
        val requiredFrames = if (duringPlayback) PLAYBACK_REQUIRED_LOUD_FRAMES else REQUIRED_LOUD_FRAMES

        monitorJob = scope.launch {
            val sampleRate = 16_000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(3_200)

            val audioSource = if (duringPlayback) {
                MediaRecorder.AudioSource.VOICE_COMMUNICATION
            } else {
                MediaRecorder.AudioSource.VOICE_RECOGNITION
            }

            val recorder = try {
                AudioRecord(
                    audioSource,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
            } catch (_: Exception) {
                running.set(false)
                return@launch
            }

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                running.set(false)
                return@launch
            }

            val ns = runCatching {
                if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true } else null
            }.getOrNull()
            val aec = runCatching {
                if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true } else null
            }.getOrNull()

            val chunk = ShortArray(800) // 50ms
            var loudFrames = 0
            var peakRms = 0f

            try {
                recorder.startRecording()
                // Brief warm-up discard so mic activation pop doesn't self-trigger
                repeat(if (duringPlayback) 6 else 4) {
                    if (!running.get()) return@launch
                    recorder.read(chunk, 0, chunk.size)
                }

                while (running.get()) {
                    val read = recorder.read(chunk, 0, chunk.size)
                    if (read <= 0) continue

                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val s = chunk[i].toDouble() / 32768.0
                        sumSq += s * s
                    }
                    val rms = sqrt(sumSq / read).toFloat()

                    if (rms > threshold) {
                        if (rms > peakRms) peakRms = rms
                        loudFrames++
                        if (loudFrames >= requiredFrames) {
                            running.set(false)
                            onUserSpoke(peakRms)
                            return@launch
                        }
                    } else {
                        loudFrames = (loudFrames - 1).coerceAtLeast(0)
                    }
                }
            } finally {
                running.set(false)
                runCatching { recorder.stop() }
                runCatching { ns?.release() }
                runCatching { aec?.release() }
                runCatching { recorder.release() }
            }
        }
    }

    fun stop() {
        running.set(false)
        monitorJob?.cancel()
        monitorJob = null
    }

    companion object {
        // Requires ~350ms of sustained speech energy well above ambient room noise
        private const val TRIGGER_THRESHOLD = 0.095f
        private const val REQUIRED_LOUD_FRAMES = 7
        // Higher threshold while speaker is playing to avoid echo self-triggering
        private const val PLAYBACK_TRIGGER_THRESHOLD = 0.135f
        private const val PLAYBACK_REQUIRED_LOUD_FRAMES = 8
    }
}
