package com.midive.agent.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Expressive human-like TTS powered by Gemini 3.8 Flash-Lite TTS via the user's Gemini API key.
 * Gracefully returns false if quota is reached or offline so caller falls back to Edge Neural.
 */
class GeminiTtsClient(context: Context) {

    private val cacheDir = context.applicationContext.cacheDir
    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(16, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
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
        voiceName: String,
        isHindi: Boolean
    ): ByteArray? {
        val cleanKey = apiKey.trim()
        val cleanText = text.trim()
        if (cleanKey.isEmpty() || cleanText.isEmpty()) return null
        return withContext(Dispatchers.IO) {
            fetchWavBytes(cleanKey, cleanText, voiceName, isHindi)
        }?.takeIf { it.isNotEmpty() }
    }

    suspend fun playBytes(
        wavBytes: ByteArray,
        onStarted: () -> Unit,
        onFinished: () -> Unit
    ): Boolean {
        if (wavBytes.isEmpty()) return false
        return withContext(Dispatchers.IO) {
            playWavBytes(wavBytes, onStarted, onFinished)
        }
    }

    suspend fun speak(
        apiKey: String,
        text: String,
        voiceName: String,
        isHindi: Boolean,
        onStarted: () -> Unit,
        onFinished: () -> Unit
    ): Boolean {
        val wavBytes = synthesize(apiKey, text, voiceName, isHindi) ?: return false
        return playBytes(wavBytes, onStarted, onFinished)
    }

    private fun fetchWavBytes(
        apiKey: String,
        text: String,
        voiceName: String,
        isHindi: Boolean
    ): ByteArray? {
        lastError = ""
        val models = listOf("gemini-3.8-flash-lite-tts", "gemini-3.8-flash-tts")
        for (model in models) {
            val result = requestTtsFromModel(apiKey, model, text, voiceName, isHindi)
            if (result != null) return result
        }
        return null
    }

    private fun requestTtsFromModel(
        apiKey: String,
        model: String,
        text: String,
        voiceName: String,
        isHindi: Boolean
    ): ByteArray? {
        val style = if (isHindi) {
            "warm, calm, natural friendly Hindi assistant speaking clearly"
        } else {
            "warm, calm, natural conversational friend speaking softly and clearly"
        }

        val payload = buildJsonObject {
            put("model", model)
            put(
                "input",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("type", "user_input")
                            put(
                                "content",
                                buildJsonArray {
                                    add(
                                        buildJsonObject {
                                            put("type", "text")
                                            put("text", text)
                                            put(
                                                "annotations",
                                                buildJsonArray {
                                                    add(
                                                        buildJsonObject {
                                                            put("type", "speech_metadata")
                                                            put("style", style)
                                                        }
                                                    )
                                                }
                                            )
                                        }
                                    )
                                }
                            )
                        }
                    )
                }
            )
            put("response_format", buildJsonObject { put("type", "audio") })
            put(
                "generation_config",
                buildJsonObject {
                    put(
                        "speech_config",
                        buildJsonArray {
                            add(buildJsonObject { put("voice", voiceName.ifBlank { "Kore" }) })
                        }
                    )
                }
            )
        }

        val req = Request.Builder()
            .url(TTS_URL)
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        return try {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    lastError = when (resp.code) {
                        401, 403 -> "Invalid Gemini API key"
                        429 -> "Gemini voice quota reached"
                        else -> "Gemini voice error (${resp.code})"
                    }
                    return@use null
                }
                val root = json.parseToJsonElement(body).jsonObject
                val b64 = extractAudioBase64(root) ?: run {
                    lastError = "No audio returned"
                    return@use null
                }
                Base64.decode(b64, Base64.DEFAULT)
            }
        } catch (_: Exception) {
            lastError = "Network error"
            null
        }
    }

    private fun extractAudioBase64(root: JsonObject): String? {
        val steps = root["steps"]?.jsonArray ?: return null
        for (i in steps.size - 1 downTo 0) {
            val stepObj = steps[i] as? JsonObject ?: continue
            if (stepObj["type"]?.jsonPrimitive?.contentOrNull == "model_output") {
                val content = stepObj["content"] as? JsonArray ?: continue
                for (j in content.size - 1 downTo 0) {
                    val part = content[j] as? JsonObject ?: continue
                    if (part["type"]?.jsonPrimitive?.contentOrNull == "audio") {
                        return part["data"]?.jsonPrimitive?.contentOrNull
                    }
                }
            }
        }
        return null
    }

    private fun playWavBytes(
        bytes: ByteArray,
        onStarted: () -> Unit,
        onFinished: () -> Unit
    ): Boolean {
        stop()
        val tempFile = File(cacheDir, "gemini_tts_${System.currentTimeMillis()}.wav")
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
        private const val TTS_URL =
            "https://generativelanguage.googleapis.com/v1beta/interactions"
    }
}
