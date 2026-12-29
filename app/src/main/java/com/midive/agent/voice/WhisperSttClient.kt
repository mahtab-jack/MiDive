package com.midive.agent.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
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
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * High-accuracy free speech-to-text using Groq Whisper Large v3 Turbo (or OpenAI Whisper fallback)
 * with VOICE_RECOGNITION capture, 300ms pre-roll buffer, and natural sentence-pause VAD.
 */
class WhisperSttClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(16, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }
    private val recordingFlag = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)

    val isRecording: Boolean
        get() = recordingFlag.get()

    fun stop() {
        stopRequested.set(true)
    }

    fun cancel() {
        stopRequested.set(true)
        recordingFlag.set(false)
    }

    @SuppressLint("MissingPermission")
    suspend fun recordPcm16k(
        onReady: () -> Unit,
        onRms: (Float) -> Unit,
        onTranscribing: () -> Unit
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        recordRawPcm(onReady, onRms, onTranscribing)
    }

    @SuppressLint("MissingPermission")
    suspend fun recordAndTranscribeGemini(
        apiKey: String,
        languageTag: String,
        customVocab: List<String>,
        onReady: () -> Unit,
        onRms: (Float) -> Unit,
        onTranscribing: () -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        val pcmResult = recordRawPcm(onReady, onRms, onTranscribing)
        val pcmBytes = pcmResult.getOrElse { return@withContext Result.failure(it) }
        transcribeGemini(apiKey, languageTag, customVocab, encodeWav(pcmBytes, 16_000))
    }

    @SuppressLint("MissingPermission")
    suspend fun recordAndTranscribe(
        endpointUrl: String,
        apiKey: String,
        model: String,
        languageTag: String,
        appHints: String,
        onReady: () -> Unit,
        onRms: (Float) -> Unit,
        onTranscribing: () -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        val pcmResult = recordRawPcm(onReady, onRms, onTranscribing)
        val pcmBytes = pcmResult.getOrElse { return@withContext Result.failure(it) }
        transcribeWav(endpointUrl, apiKey, model, languageTag, appHints, encodeWav(pcmBytes, 16_000))
    }

    @SuppressLint("MissingPermission")
    private fun recordRawPcm(
        onReady: () -> Unit,
        onRms: (Float) -> Unit,
        onTranscribing: () -> Unit
    ): Result<ByteArray> {
        val sampleRate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3_200)
        val bufferSize = minBuf * 2

        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        } catch (_: Exception) {
            return Result.failure(IllegalStateException("Mic unavailable"))
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return Result.failure(IllegalStateException("Mic failed"))
        }

        stopRequested.set(false)
        recordingFlag.set(true)

        // Attach hardware DSP noise suppression, echo cancellation, and auto-gain (Pixel-style clarity)
        val sessionId = recorder.audioSessionId
        val ns = runCatching {
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sessionId)?.apply { enabled = true } else null
        }.getOrNull()
        val aec = runCatching {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(sessionId)?.apply { enabled = true } else null
        }.getOrNull()
        val agc = runCatching {
            if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(sessionId)?.apply { enabled = true } else null
        }.getOrNull()

        val pcmOut = ByteArrayOutputStream(sampleRate * 2 * 6)
        // Rolling 320ms pre-roll buffer so the very first syllable is never clipped
        val preRollBytes = (sampleRate * 2 * 0.32).toInt()
        val preRoll = ByteArrayOutputStream(preRollBytes * 2)

        val chunk = ShortArray(800) // 50ms frames at 16kHz
        var speechStarted = false
        var speechStartMs = 0L
        var lastVoiceMs = 0L
        var lastRmsEmitMs = 0L
        val recordStartMs = System.currentTimeMillis()

        try {
            recorder.startRecording()
            onReady()

            while (recordingFlag.get() && !stopRequested.get()) {
                val readCount = recorder.read(chunk, 0, chunk.size)
                if (readCount <= 0) continue

                val bytes = ByteArray(readCount * 2)
                ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(chunk, 0, readCount)

                // Compute normalized RMS energy
                var sumSq = 0.0
                for (i in 0 until readCount) {
                    val sample = chunk[i].toDouble() / 32768.0
                    sumSq += sample * sample
                }
                val rms = sqrt(sumSq / readCount).toFloat()
                val now = System.currentTimeMillis()

                // Throttle RMS callback to ~14Hz to keep overlay & UI silky smooth
                if (now - lastRmsEmitMs >= 70L) {
                    lastRmsEmitMs = now
                    val uiLevel = (rms * 11f).coerceIn(0f, 1f)
                    onRms(uiLevel)
                }

                if (!speechStarted) {
                    preRoll.write(bytes)
                    if (preRoll.size() > preRollBytes) {
                        val all = preRoll.toByteArray()
                        preRoll.reset()
                        preRoll.write(all, all.size - preRollBytes, preRollBytes)
                    }

                    if (rms > SPEECH_START_THRESHOLD) {
                        speechStarted = true
                        speechStartMs = now
                        lastVoiceMs = now
                        pcmOut.write(preRoll.toByteArray())
                        preRoll.reset()
                    } else if (now - recordStartMs > WAIT_FOR_SPEECH_MS) {
                        return Result.failure(NoSpeechException("No speech heard"))
                    }
                } else {
                    pcmOut.write(bytes)
                    if (rms > SPEECH_CONTINUE_THRESHOLD) {
                        lastVoiceMs = now
                    }
                    val spokenMs = now - speechStartMs
                    val silentMs = now - lastVoiceMs
                    if (spokenMs >= MIN_SPEECH_MS && silentMs >= END_SILENCE_MS) {
                        break
                    }
                    if (spokenMs >= MAX_RECORD_MS) {
                        break
                    }
                }
            }
        } finally {
            recordingFlag.set(false)
            runCatching { recorder.stop() }
            runCatching { ns?.release() }
            runCatching { aec?.release() }
            runCatching { agc?.release() }
            runCatching { recorder.release() }
        }

        if (!speechStarted || pcmOut.size() < sampleRate) {
            return Result.failure(NoSpeechException("No speech heard"))
        }

        onTranscribing()
        return Result.success(pcmOut.toByteArray())
    }

    private fun transcribeGemini(
        apiKey: String,
        languageTag: String,
        customVocab: List<String>,
        wavBytes: ByteArray
    ): Result<String> {
        val b64Audio = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val jsonMediaType = "application/json; charset=utf-8".toMediaType()
        val payload = buildJsonObject {
            put("model", "gemini-3.5-transcribe")
            put("store", false)
            put(
                "input",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("type", "audio")
                            put("data", b64Audio)
                            put("mime_type", "audio/wav")
                        }
                    )
                }
            )
            put(
                "generation_config",
                buildJsonObject {
                    put(
                        "transcription_config",
                        buildJsonObject {
                            put("mode", "smart")
                            if (languageTag == "hinglish" || languageTag == "auto") {
                                put(
                                    "language_codes",
                                    buildJsonArray {
                                        add(kotlinx.serialization.json.JsonPrimitive("hi-IN"))
                                        add(kotlinx.serialization.json.JsonPrimitive("en-IN"))
                                        add(kotlinx.serialization.json.JsonPrimitive("en-US"))
                                    }
                                )
                            } else {
                                put(
                                    "language_codes",
                                    buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(languageTag)) }
                                )
                            }
                            if (customVocab.isNotEmpty()) {
                                put(
                                    "custom_vocabulary",
                                    buildJsonArray {
                                        customVocab.distinct().take(60).forEach {
                                            add(kotlinx.serialization.json.JsonPrimitive(it))
                                        }
                                    }
                                )
                            }
                        }
                    )
                }
            )
        }

        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/interactions")
            .addHeader("x-goog-api-key", apiKey.trim())
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        return runCatching {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Gemini STT HTTP ${resp.code}")
                }
                val root = json.parseToJsonElement(body).jsonObject
                val text = extractGeminiTranscript(root).trim()
                if (text.isEmpty()) throw NoSpeechException("No speech heard")
                text
            }
        }
    }

    private fun extractGeminiTranscript(root: JsonObject): String {
        val steps = root["steps"]?.jsonArray
        if (steps != null) {
            for (i in steps.size - 1 downTo 0) {
                val stepObj = steps[i] as? JsonObject ?: continue
                if (stepObj["type"]?.jsonPrimitive?.contentOrNull == "model_output") {
                    val content = stepObj["content"] as? JsonArray ?: continue
                    val combined = content.mapNotNull { part ->
                        val p = part as? JsonObject ?: return@mapNotNull null
                        if (p["type"]?.jsonPrimitive?.contentOrNull == "text") {
                            p["text"]?.jsonPrimitive?.contentOrNull
                        } else null
                    }.joinToString("").trim()
                    if (combined.isNotEmpty()) return combined
                }
            }
        }
        return root["output_text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    }

    private fun transcribeWav(
        endpointUrl: String,
        apiKey: String,
        model: String,
        languageTag: String,
        appHints: String,
        wavBytes: ByteArray
    ): Result<String> {
        val builder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                "audio.wav",
                wavBytes.toRequestBody("audio/wav".toMediaType())
            )
            .addFormDataPart("model", model)
            .addFormDataPart("response_format", "json")
            .addFormDataPart("temperature", "0")

        // Leave language blank for "auto" / "hinglish" so Whisper handles Hindi + English code-switching cleanly.
        if (languageTag != "auto" && languageTag != "hinglish") {
            val iso = languageTag.substringBefore("-").lowercase()
            if (iso.length == 2) {
                builder.addFormDataPart("language", iso)
            }
        }

        if (languageTag == "en-US" || languageTag == "en-GB" || languageTag == "en-IN") {
            val promptHint = buildString {
                append("Android voice command. Apps: ")
                append(appHints.ifBlank { "Discord, Camera, Settings, YouTube, WhatsApp, Instagram, Chrome, Gmail, Phone, Maps, Spotify" })
                append(". Actions: open, close, flashlight on, volume up, alarm, timer, screenshot, search, scroll, back, home.")
            }
            builder.addFormDataPart("prompt", promptHint.take(240))
        } else if (languageTag == "hi-IN") {
            val hindiHint = "यूट्यूब खोलो, डिस्कॉर्ड खोलो, टॉर्च जलाओ, फ्लैशलाइट बंद करो, आवाज़ बढ़ाओ, स्क्रीनशॉट लो, सेटिंग खोलो, बैटरी कितनी है।"
            builder.addFormDataPart("prompt", hindiHint)
        } else {
            val bilingualHint = "Hindi, Hinglish, and English voice commands. Examples: YouTube kholo, torch jalao, flashlight on karo, volume badhao, यूट्यूब खोलो, टॉर्च जलाओ, ${appHints.take(60)}"
            builder.addFormDataPart("prompt", bilingualHint.take(240))
        }

        val req = Request.Builder()
            .url(endpointUrl)
            .addHeader("Authorization", "Bearer ${apiKey.trim()}")
            .post(builder.build())
            .build()

        return runCatching {
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Whisper HTTP ${resp.code}")
                }
                val root = json.parseToJsonElement(body).jsonObject
                val text = root["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (text.isEmpty()) throw NoSpeechException("No speech heard")
                text
            }
        }
    }

    private fun encodeWav(pcmData: ByteArray, sampleRate: Int): ByteArray {
        val channels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val totalDataLen = pcmData.size + 36
        val out = ByteArray(44 + pcmData.size)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII))
        bb.putInt(totalDataLen)
        bb.put("WAVE".toByteArray(Charsets.US_ASCII))
        bb.put("fmt ".toByteArray(Charsets.US_ASCII))
        bb.putInt(16)
        bb.putShort(1) // PCM
        bb.putShort(channels.toShort())
        bb.putInt(sampleRate)
        bb.putInt(byteRate)
        bb.putShort((channels * bitsPerSample / 8).toShort())
        bb.putShort(bitsPerSample.toShort())
        bb.put("data".toByteArray(Charsets.US_ASCII))
        bb.putInt(pcmData.size)
        bb.put(pcmData)
        return out
    }

    class NoSpeechException(message: String) : Exception(message)

    companion object {
        private const val SPEECH_START_THRESHOLD = 0.032f
        private const val SPEECH_CONTINUE_THRESHOLD = 0.022f
        private const val WAIT_FOR_SPEECH_MS = 5_200L
        private const val MIN_SPEECH_MS = 450L
        private const val END_SILENCE_MS = 1_450L
        private const val MAX_RECORD_MS = 18_000L
    }
}
