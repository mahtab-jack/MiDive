package com.midive.agent.device

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.midive.agent.accessibility.ExecutionResult
import java.io.File

/**
 * Scoped-storage-safe file operations (no legacy storage hacks).
 * Operates inside `Documents/MiDive` / `Downloads/MiDive` and queries readable MediaStore entries.
 */
object FileController {

    private const val APP_FOLDER = "MiDive"

    private fun appDocsDir(context: Context): File {
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir, APP_FOLDER)
        dir.mkdirs()
        return dir
    }

    fun listFiles(context: Context, query: String = ""): ExecutionResult {
        val q = query.trim().lowercase()
        val found = mutableListOf<String>()

        // 1. App-scoped MiDive notes/files
        appDocsDir(context).listFiles()?.sortedByDescending { it.lastModified() }?.forEach { file ->
            if (file.isFile && (q.isEmpty() || file.name.lowercase().contains(q))) {
                found.add("${file.name} (${formatSize(file.length())}, MiDive)")
            }
        }

        // 2. Query MediaStore Downloads on Android 10+ (scoped safely)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val projection = arrayOf(
                    MediaStore.Downloads.DISPLAY_NAME,
                    MediaStore.Downloads.SIZE,
                    MediaStore.Downloads.MIME_TYPE
                )
                val selection = if (q.isNotEmpty()) "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?" else null
                val args = if (q.isNotEmpty()) arrayOf("%$q%") else null
                context.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    args,
                    "${MediaStore.Downloads.DATE_MODIFIED} DESC"
                )?.use { cursor ->
                    var count = 0
                    while (cursor.moveToNext() && count < 20) {
                        val name = cursor.getString(0) ?: continue
                        val size = cursor.getLong(1)
                        found.add("$name (${formatSize(size)}, Downloads)")
                        count++
                    }
                }
            }
        }

        val summary = if (found.isEmpty()) {
            if (q.isEmpty()) "No files found in MiDive or Downloads." else "No files matching \"$query\"."
        } else {
            "Files (${found.size}): " + found.take(20).joinToString("; ")
        }
        return ExecutionResult(true, summary, method = "file_list")
    }

    fun writeTextFile(context: Context, rawFileName: String, content: String, append: Boolean): ExecutionResult {
        val safeName = sanitizeFileName(rawFileName).ifBlank { "note_${System.currentTimeMillis()}.txt" }
        val file = File(appDocsDir(context), safeName)
        return runCatching {
            if (append && file.exists()) {
                val existing = file.readText(Charsets.UTF_8)
                val sep = if (existing.isEmpty() || existing.endsWith("\n")) "" else "\n"
                file.writeText(existing + sep + content, Charsets.UTF_8)
            } else {
                file.writeText(content, Charsets.UTF_8)
            }

            // Mirror a copy into public Downloads/MiDive on Android 10+ when writing new notes.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !append) {
                runCatching {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                        put(MediaStore.Downloads.MIME_TYPE, guessMime(safeName))
                        put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$APP_FOLDER")
                    }
                    val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    if (uri != null) {
                        context.contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
                    }
                }
            }
            val verb = if (append) "Appended to" else "Saved"
            ExecutionResult(true, "$verb $safeName (${formatSize(file.length())})", method = "file_write")
        }.getOrElse { err ->
            ExecutionResult(false, "Could not write file: ${err.message?.take(50) ?: "error"}", method = "file_write")
        }
    }

    fun readTextFile(context: Context, query: String): ExecutionResult {
        val q = query.trim().lowercase()
        val appMatch = appDocsDir(context).listFiles()
            ?.firstOrNull { it.isFile && (it.name.equals(query, true) || (q.isNotEmpty() && it.name.lowercase().contains(q))) }
        if (appMatch != null) {
            return runCatching {
                val text = appMatch.readText(Charsets.UTF_8).take(3_500)
                ExecutionResult(true, "${appMatch.name}: $text", method = "file_read")
            }.getOrElse {
                ExecutionResult(false, "Could not read ${appMatch.name}", method = "file_read")
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val found = runCatching {
                context.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME),
                    "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?",
                    arrayOf("%$q%"),
                    "${MediaStore.Downloads.DATE_MODIFIED} DESC"
                )?.use { c ->
                    if (c.moveToFirst()) {
                        val id = c.getLong(0)
                        val name = c.getString(1)
                        val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                        val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText().take(3_500) }.orEmpty()
                        name to text
                    } else null
                }
            }.getOrNull()
            if (found != null) {
                return ExecutionResult(true, "${found.first}: ${found.second}", method = "file_read_mediastore")
            }
        }

        return ExecutionResult(false, "File not found: $query", method = "file_read")
    }

    fun renameFile(context: Context, oldName: String, newName: String): ExecutionResult {
        val safeNew = sanitizeFileName(newName)
        if (safeNew.isBlank()) return ExecutionResult(false, "Invalid new file name", method = "file_rename")
        val target = appDocsDir(context).listFiles()?.firstOrNull { it.name.equals(oldName, true) || it.name.contains(oldName, true) }
            ?: return ExecutionResult(false, "File not found in MiDive folder: $oldName", method = "file_rename")
        val dest = File(target.parentFile, safeNew)
        return if (target.renameTo(dest)) {
            ExecutionResult(true, "Renamed ${target.name} to ${dest.name}", method = "file_rename")
        } else {
            ExecutionResult(false, "Could not rename ${target.name}", method = "file_rename")
        }
    }

    fun deleteFile(context: Context, name: String): ExecutionResult {
        val target = appDocsDir(context).listFiles()?.firstOrNull { it.name.equals(name, true) || it.name.contains(name, true) }
            ?: return ExecutionResult(false, "File not found in MiDive folder: $name", method = "file_delete")
        return if (target.delete()) {
            ExecutionResult(true, "Deleted ${target.name}", method = "file_delete")
        } else {
            ExecutionResult(false, "Could not delete ${target.name}", method = "file_delete")
        }
    }

    fun openFile(context: Context, query: String): ExecutionResult {
        val q = query.trim().lowercase()
        val appMatch = appDocsDir(context).listFiles()
            ?.firstOrNull { it.isFile && (it.name.equals(query, true) || it.name.lowercase().contains(q)) }

        val pair: Pair<Uri, String>? = if (appMatch != null) {
            runCatching {
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", appMatch)
                uri to guessMime(appMatch.name)
            }.getOrNull()
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                context.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads.MIME_TYPE),
                    "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?",
                    arrayOf("%$q%"),
                    "${MediaStore.Downloads.DATE_MODIFIED} DESC"
                )?.use { c ->
                    if (c.moveToFirst()) {
                        val id = c.getLong(0)
                        val name = c.getString(1).orEmpty()
                        val mime = c.getString(2) ?: guessMime(name)
                        ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id) to mime
                    } else null
                }
            }.getOrNull()
        } else null

        if (pair == null) return ExecutionResult(false, "File not found: $query", method = "file_open")

        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(pair.first, pair.second)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            ExecutionResult(true, "Opened $query", method = "file_open")
        }.getOrElse {
            ExecutionResult(false, "No app available to open $query", method = "file_open")
        }
    }

    private fun sanitizeFileName(raw: String): String {
        return raw.trim()
            .replace(Regex("""[\\/:*?"<>|]"""), "_")
            .replace("..", "_")
            .take(80)
    }

    private fun guessMime(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase()) {
            "txt", "log", "md" -> "text/plain"
            "json" -> "application/json"
            "csv" -> "text/csv"
            "pdf" -> "application/pdf"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            else -> "*/*"
        }
    }

    private fun formatSize(bytes: Long): String {
        return when {
            bytes < 1024 -> "${bytes}B"
            bytes < 1024 * 1024 -> "${bytes / 1024}KB"
            else -> String.format(java.util.Locale.US, "%.1fMB", bytes / (1024.0 * 1024.0))
        }
    }
}
