package com.midive.agent.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Expressive open-source (Apache-2.0) human TTS powered by Canopy Labs Orpheus v1 hosted on Groq LPU.
 * Supports 6 distinct human voices: autumn, diana, hannah, troy, daniel, austin.
 */
class GroqTtsClient(context: Context) {

    private val cacheDir = context.applicationContext.cacheDir
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var activePlayer: MediaPlayer? = null

    @Volatile
    var lastError: String = ""
        private set

    fun stop() {
        runCatching {
            activePlayer?.let { p ->
                if (p.isPlaying) p.stop()
                p.release()
            }
        }
        activePlayer = null
    }

    suspend fun synthesize(
        apiKey: String,
        text: String,
        voiceId: String
    ): ByteArray? {
        val cleanKey = apiKey.trim()
        val trimmedText = clampForOrpheus(text.trim(), 195)
        if (cleanKey.isEmpty() || trimmedText.isEmpty()) return null
        lastError = ""
        return withContext(Dispatchers.IO) {
            fetchWavBytes(cleanKey, trimmedText, voiceId.ifBlank { "autumn" }.lowercase())
        }?.takeIf { it.size >= 100 }
    }

    suspend fun playBytes(
        wavBytes: ByteArray,
        onStarted: () -> Unit,
        onFinished: () -> Unit
    ): Boolean {
        if (wavBytes.size < 100) return false
        return withContext(Dispatchers.IO) {
            playWavBytes(wavBytes, onStarted, onFinished)
        }
    }

    suspend fun speak(
        apiKey: String,
        text: String,
        voiceId: String,
        onStarted: () -> Unit,
        onFinished: () -> Unit
    ): Boolean {
        val wavBytes = synthesize(apiKey, text, voiceId) ?: return false
        return playBytes(wavBytes, onStarted, onFinished)
    }

    private fun clampForOrpheus(input: String, maxLen: Int): String {
        if (input.length <= maxLen) return input
        val cut = input.substring(0, maxLen)
        val lastPeriod = maxOf(cut.lastIndexOf('.'), cut.lastIndexOf('!'), cut.lastIndexOf('?'))
        if (lastPeriod > 40) return cut.substring(0, lastPeriod + 1).trim()
        val lastSpace = cut.lastIndexOf(' ')
        return if (lastSpace > 40) cut.substring(0, lastSpace).trim() else cut.trim()
    }

    private fun fetchWavBytes(
        apiKey: String,
        text: String,
        voice: String
    ): ByteArray? {
        val body = buildJsonObject {
            put("model", "canopylabs/orpheus-v1-english")
            put("input", text)
            put("voice", voice)
            put("response_format", "wav")
        }

        val req = Request.Builder()
            .url(SPEECH_URL)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .post(body.toString().toRequestBody(jsonMediaType))
            .build()

        return try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    lastError = "Orpheus HTTP ${resp.code}"
                    return@use null
                }
                resp.body?.bytes()
            }
        } catch (_: Exception) {
            lastError = "Orpheus connection failed"
            null
        }
    }

    private fun playWavBytes(
        bytes: ByteArray,
        onStarted: () -> Unit,
        onFinished: () -> Unit
    ): Boolean {
        stop()
        val tempFile = File(cacheDir, "groq_tts_${System.currentTimeMillis()}.wav")
        return try {
            tempFile.writeBytes(bytes)
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(tempFile.absolutePath)
                setOnCompletionListener { mp ->
                    if (activePlayer === mp) activePlayer = null
                    runCatching { mp.release() }
                    runCatching { tempFile.delete() }
                    onFinished()
                }
                setOnErrorListener { mp, _, _ ->
                    if (activePlayer === mp) activePlayer = null
                    runCatching { mp.release() }
                    runCatching { tempFile.delete() }
                    onFinished()
                    true
                }
                prepare()
                start()
            }
            activePlayer = player
            onStarted()
            true
        } catch (_: Exception) {
            runCatching { tempFile.delete() }
            onFinished()
            false
        }
    }

    companion object {
        private const val SPEECH_URL = "https://api.groq.com/openai/v1/audio/speech"
    }
}
