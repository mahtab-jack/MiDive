package com.midive.agent.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.midive.agent.ui.theme.LocalMiDivePalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

private object FaviconCache {
    private val memory = ConcurrentHashMap<String, Bitmap>()
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    suspend fun load(cacheDir: File, domain: String): Bitmap? {
        val cleanDomain = domain.trim().lowercase()
        if (cleanDomain.isEmpty()) return null
        memory[cleanDomain]?.let { return it }

        return withContext(Dispatchers.IO) {
            val dir = File(cacheDir, "favicons").apply { mkdirs() }
            val safeName = cleanDomain.replace(Regex("[^a-z0-9._-]"), "_")
            val file = File(dir, "$safeName.png")

            if (file.exists() && file.length() > 64L) {
                val disk = BitmapFactory.decodeFile(file.absolutePath)
                if (disk != null) {
                    memory[cleanDomain] = disk
                    return@withContext disk
                }
            }

            val url = "https://www.google.com/s2/favicons?domain=$cleanDomain&sz=128"
            runCatching {
                val req = Request.Builder().url(url).build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val bytes = resp.body?.bytes() ?: return@use null
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@use null
                    runCatching { file.writeBytes(bytes) }
                    memory[cleanDomain] = bmp
                    bmp
                }
            }.getOrNull()
        }
    }
}

@Composable
fun ProviderFavicon(
    domain: String,
    fallbackLabel: String,
    size: Dp = 28.dp
) {
    val context = LocalContext.current
    val palette = LocalMiDivePalette.current
    var bitmap by remember(domain) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(domain) {
        bitmap = FaviconCache.load(context.cacheDir, domain)
    }

    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(8.dp))
            .background(palette.canvas)
            .border(1.dp, palette.border, RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center
    ) {
        val loaded = bitmap
        if (loaded != null) {
            Image(
                bitmap = loaded.asImageBitmap(),
                contentDescription = fallbackLabel,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Text(
                text = fallbackLabel.firstOrNull()?.uppercase() ?: "?",
                style = MaterialTheme.typography.labelMedium,
                color = palette.ink
            )
        }
    }
}
