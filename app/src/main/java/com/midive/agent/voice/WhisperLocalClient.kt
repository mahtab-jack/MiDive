package com.midive.agent.voice

import android.content.Context
import android.util.Log
import com.midive.agent.data.LOCAL_WHISPER_MODELS
import com.midive.agent.data.LocalWhisperModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Fully offline on-device speech-to-text powered by whisper.cpp (native JNI).
 * Quantized models are downloaded on demand into app storage so the APK stays tiny (~3-4 MB).
 */
class WhisperLocalClient(context: Context) {

    private val modelsDir = File(context.applicationContext.filesDir, "whisper_models").apply {
        mkdirs()
    }
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val mutex = Mutex()
    private var loadedModelId: String? = null
    private var ctxPtr: Long = 0L

    private val _downloadedIds = MutableStateFlow(scanDownloadedModels())
    val downloadedIds: StateFlow<Set<String>> = _downloadedIds.asStateFlow()

    private val _downloadProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val downloadProgress: StateFlow<Map<String, Float>> = _downloadProgress.asStateFlow()

    private val _lastError = MutableStateFlow("")
    val lastError: StateFlow<String> = _lastError.asStateFlow()

    private external fun nativeInitContext(modelPath: String): Long
    private external fun nativeFreeContext(ctxPtr: Long)
    private external fun nativeTranscribe(
        ctxPtr: Long,
        audioSamples: FloatArray,
        language: String,
        initialPrompt: String,
        numThreads: Int
    ): String

    private val nativeReady: Boolean by lazy {
        runCatching {
            System.loadLibrary("midive_whisper")
            true
        }.onFailure { err ->
            Log.e(TAG, "Failed to load libmidive_whisper.so", err)
            _lastError.value = "whisper.cpp native library failed to load"
        }.getOrDefault(false)
    }

    fun isModelReady(modelId: String): Boolean {
        val model = LOCAL_WHISPER_MODELS.firstOrNull { it.id == modelId } ?: return false
        val file = File(modelsDir, model.fileName)
        return file.exists() && file.length() > 5_000_000L
    }

    fun anyReadyModelId(preferredId: String): String? {
        if (isModelReady(preferredId)) return preferredId
        return LOCAL_WHISPER_MODELS.firstOrNull { isModelReady(it.id) }?.id
    }

    suspend fun downloadModel(modelId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val model = LOCAL_WHISPER_MODELS.firstOrNull { it.id == modelId }
            ?: return@withContext Result.failure(IllegalArgumentException("Unknown model"))

        if (_downloadProgress.value.containsKey(modelId)) {
            return@withContext Result.success(Unit)
        }

        _lastError.value = ""
        _downloadProgress.value = _downloadProgress.value + (modelId to 0f)
        val tempFile = File(modelsDir, "${model.fileName}.part")
        val finalFile = File(modelsDir, model.fileName)

        try {
            val req = Request.Builder().url(model.downloadUrl).build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Download failed (HTTP ${resp.code})")
                }
                val body = resp.body ?: throw IllegalStateException("Empty download body")
                val totalBytes = body.contentLength().takeIf { it > 0 } ?: (model.sizeMb * 1024L * 1024L)
                var readTotal = 0L
                var lastPct = -1

                FileOutputStream(tempFile).use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            readTotal += n
                            val frac = (readTotal.toFloat() / totalBytes.toFloat()).coerceIn(0f, 0.99f)
                            val pct = (frac * 100f).toInt()
                            if (pct != lastPct) {
                                lastPct = pct
                                _downloadProgress.value = _downloadProgress.value + (modelId to frac)
                            }
                        }
                    }
                }
            }

            if (finalFile.exists()) finalFile.delete()
            if (!tempFile.renameTo(finalFile)) {
                throw IllegalStateException("Could not save model file")
            }

            _downloadedIds.value = scanDownloadedModels()
            _lastError.value = ""
            Result.success(Unit)
        } catch (e: Exception) {
            runCatching { tempFile.delete() }
            val msg = e.message?.take(64) ?: "Download failed"
            _lastError.value = msg
            Result.failure(e)
        } finally {
            _downloadProgress.value = _downloadProgress.value - modelId
        }
    }

    fun deleteModel(modelId: String) {
        val model = LOCAL_WHISPER_MODELS.firstOrNull { it.id == modelId } ?: return
        if (loadedModelId == modelId && ctxPtr != 0L) {
            runCatching { nativeFreeContext(ctxPtr) }
            ctxPtr = 0L
            loadedModelId = null
        }
        runCatching { File(modelsDir, model.fileName).delete() }
        _downloadedIds.value = scanDownloadedModels()
    }

    suspend fun transcribePcm(
        modelId: String,
        pcm16kMono: ByteArray,
        languageTag: String,
        promptHint: String
    ): Result<String> = withContext(Dispatchers.IO) {
        if (!nativeReady) {
            return@withContext Result.failure(IllegalStateException("whisper.cpp unavailable"))
        }
        val model = LOCAL_WHISPER_MODELS.firstOrNull { it.id == modelId }
            ?: return@withContext Result.failure(IllegalArgumentException("Model not found"))
        val file = File(modelsDir, model.fileName)
        if (!file.exists() || file.length() < 5_000_000L) {
            return@withContext Result.failure(IllegalStateException("Download model first"))
        }

        val floatSamples = pcm16ToFloat(pcm16kMono)
        val langIso = when {
            languageTag == "auto" || languageTag == "hinglish" -> "auto"
            languageTag.startsWith("hi", ignoreCase = true) -> "hi"
            languageTag.startsWith("en", ignoreCase = true) -> "en"
            else -> languageTag.substringBefore("-").lowercase()
        }
        val threads = Runtime.getRuntime().availableProcessors().let { cores ->
            (cores / 2).coerceIn(2, 4)
        }

        mutex.withLock {
            if (loadedModelId != model.id || ctxPtr == 0L) {
                if (ctxPtr != 0L) {
                    runCatching { nativeFreeContext(ctxPtr) }
                    ctxPtr = 0L
                    loadedModelId = null
                }
                val newPtr = nativeInitContext(file.absolutePath)
                if (newPtr == 0L) {
                    _lastError.value = "Could not load ${model.label}"
                    return@withLock Result.failure(IllegalStateException("Could not load model"))
                }
                ctxPtr = newPtr
                loadedModelId = model.id
            }

            val raw = nativeTranscribe(ctxPtr, floatSamples, langIso, promptHint, threads)
            val cleaned = raw
                .replace(Regex("\\[.*?\\]|\\(.*?\\)"), "")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (cleaned.isEmpty()) {
                Result.failure(WhisperSttClient.NoSpeechException("No speech heard"))
            } else {
                _lastError.value = ""
                Result.success(cleaned)
            }
        }
    }

    private fun pcm16ToFloat(pcm: ByteArray): FloatArray {
        val sampleCount = pcm.size / 2
        val out = FloatArray(sampleCount)
        var i = 0
        while (i < sampleCount) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt()
            val sample = (hi shl 8) or lo
            out[i] = (sample.toShort().toFloat() / 32768f).coerceIn(-1f, 1f)
            i++
        }
        return out
    }

    private fun scanDownloadedModels(): Set<String> {
        return LOCAL_WHISPER_MODELS
            .filter { model ->
                val f = File(modelsDir, model.fileName)
                f.exists() && f.length() > 5_000_000L
            }
            .map { it.id }
            .toSet()
    }

    companion object {
        private const val TAG = "WhisperLocalClient"
    }
}
