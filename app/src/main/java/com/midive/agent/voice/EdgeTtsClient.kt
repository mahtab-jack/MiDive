package com.midive.agent.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Free, unlimited neural TTS client with 18 distinct human-like voices (Multilingual EN+HI,
 * Hindi, Indian English, US, UK). Zero API key needed, zero APK bloat.
 */
class EdgeTtsClient(context: Context) {

    private val cacheDir = context.applicationContext.cacheDir
    private val client = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(14, TimeUnit.SECONDS)
        .writeTimeout(7, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var activePlayer: MediaPlayer? = null

    @Volatile
    private var activeSocket: WebSocket? = null

    @Volatile
    var lastError: String = ""
        private set

    fun stop() {
        runCatching { activeSocket?.cancel() }
        activeSocket = null
        runCatching {
            activePlayer?.let { p ->
                if (p.isPlaying) p.stop()
                p.release()
            }
        }
        activePlayer = null
    }

    suspend fun synthesize(text: String, voiceId: String): ByteArray? {
        val clean = text.trim()
        if (clean.isEmpty()) return null
        lastError = ""
        return withContext(Dispatchers.IO) {
            fetchAudioBytes(clean, voiceId)
        }?.takeIf { it.isNotEmpty() }
    }

    suspend fun playBytes(
        mp3Bytes: ByteArray,
        onStarted: () -> Unit,
        onFinished: () -> Unit
    ): Boolean {
        if (mp3Bytes.isEmpty()) return false
        return withContext(Dispatchers.IO) {
            playMp3Bytes(mp3Bytes, onStarted, onFinished)
        }
    }

    suspend fun speak(
        text: String,
        voiceId: String,
        onStarted: () -> Unit,
        onFinished: () -> Unit
    ): Boolean {
        val bytes = synthesize(text, voiceId) ?: return false
        return playBytes(bytes, onStarted, onFinished)
    }

    private suspend fun fetchAudioBytes(
        text: String,
        voiceId: String
    ): ByteArray? = withTimeoutOrNull(11_000L) {
        suspendCancellableCoroutine { cont ->
            val gec = generateSecMsGec()
            val url = "$WSS_BASE?TrustedClientToken=$TRUSTED_TOKEN&Sec-MS-GEC=$gec&Sec-MS-GEC-Version=$GEC_VERSION"
            val req = Request.Builder()
                .url(url)
                .addHeader("Origin", ORIGIN)
                .addHeader("User-Agent", USER_AGENT)
                .addHeader("Pragma", "no-cache")
                .addHeader("Cache-Control", "no-cache")
                .build()

            val buffer = ByteArrayOutputStream(48 * 1024)
            val requestId = UUID.randomUUID().toString().replace("-", "")
            val timestamp = rfcDateNow()

            val ws = client.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val configMsg = buildString {
                        append("X-Timestamp:").append(timestamp).append("\r\n")
                        append("Content-Type:application/json; charset=utf-8\r\n")
                        append("Path:speech.config\r\n\r\n")
                        append("""{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"false"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}""")
                    }
                    webSocket.send(configMsg)

                    val lang = voiceId.split("-").take(2).joinToString("-").ifBlank { "en-US" }
                    val escaped = escapeXml(text)
                    val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='$lang'>" +
                        "<voice name='$voiceId'>" +
                        "<prosody pitch='+0Hz' rate='+0%' volume='+0%'>$escaped</prosody>" +
                        "</voice></speak>"

                    val ssmlMsg = buildString {
                        append("X-RequestId:").append(requestId).append("\r\n")
                        append("Content-Type:application/ssml+xml\r\n")
                        append("X-Timestamp:").append(timestamp).append("Z\r\n")
                        append("Path:ssml\r\n\r\n")
                        append(ssml)
                    }
                    webSocket.send(ssmlMsg)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text.contains("Path:turn.end")) {
                        val bytes = buffer.toByteArray()
                        runCatching { webSocket.close(1000, null) }
                        if (activeSocket === webSocket) activeSocket = null
                        if (cont.isActive) cont.resume(bytes)
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val data = bytes.toByteArray()
                    if (data.size <= 2) return
                    val headerLen = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                    val payloadStart = 2 + headerLen
                    if (payloadStart < data.size) {
                        val header = String(data, 2, headerLen, Charsets.UTF_8)
                        if (header.contains("Path:audio")) {
                            buffer.write(data, payloadStart, data.size - payloadStart)
                        }
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    lastError = response?.code?.let { "Edge TTS HTTP $it" } ?: "Edge TTS connection failed"
                    if (activeSocket === webSocket) activeSocket = null
                    if (cont.isActive) cont.resume(null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (activeSocket === webSocket) activeSocket = null
                    if (cont.isActive) {
                        val bytes = buffer.toByteArray()
                        cont.resume(if (bytes.isNotEmpty()) bytes else null)
                    }
                }
            })

            activeSocket = ws
            cont.invokeOnCancellation {
                runCatching { ws.cancel() }
                if (activeSocket === ws) activeSocket = null
            }
        }
    }

    private fun playMp3Bytes(
        bytes: ByteArray,
        onStarted: () -> Unit,
        onFinished: () -> Unit
    ): Boolean {
        stop()
        val tempFile = File(cacheDir, "edge_tts_${System.currentTimeMillis()}.mp3")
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

    private fun generateSecMsGec(): String {
        var ticks = (System.currentTimeMillis() / 1000L) + WIN_EPOCH_OFFSET
        ticks -= ticks % 300L
        val winFileTime = ticks * 10_000_000L
        val input = "$winFileTime$TRUSTED_TOKEN".toByteArray(Charsets.US_ASCII)
        val digest = MessageDigest.getInstance("SHA-256").digest(input)
        return buildString(digest.size * 2) {
            for (b in digest) {
                append(String.format(Locale.US, "%02X", b))
            }
        }
    }

    private fun rfcDateNow(): String {
        val sdf = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT'Z", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }

    private fun escapeXml(input: String): String {
        return input
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }

    companion object {
        private const val WSS_BASE =
            "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1"
        private const val TRUSTED_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
        private const val GEC_VERSION = "1-143.0.3650.75"
        private const val WIN_EPOCH_OFFSET = 11644473600L
        private const val ORIGIN = "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0"
    }
}
