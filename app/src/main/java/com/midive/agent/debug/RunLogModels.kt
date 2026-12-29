package com.midive.agent.debug

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Serializable
enum class LogEntryKind(val label: String) {
    ROUTE("Route"),
    SNAPSHOT("Snapshot"),
    MODEL_RAW("Model"),
    PARSED_ACTION("Action"),
    EXECUTION("Result"),
    CONFIRM("Confirm"),
    BARGE_IN("Barge-in"),
    STOP("Stop"),
    ERROR("Error"),
    INFO("Info")
}

@Serializable
data class RunLogEntry(
    val timestampMs: Long,
    val step: Int = 0,
    val kind: LogEntryKind,
    val summary: String,
    val detail: String = ""
)

@Serializable
data class RunLog(
    val id: String,
    val startedAtMs: Long,
    val endedAtMs: Long? = null,
    val transcript: String,
    val inputSource: String = "voice",
    val providerName: String = "",
    val model: String = "",
    val visionMode: String = "",
    val speechEngine: String = "",
    val route: String = "pending",
    val stopReason: String = "running",
    val finalReply: String = "",
    val stepCount: Int = 0,
    val entries: List<RunLogEntry> = emptyList()
) {
    val durationMs: Long
        get() = ((endedAtMs ?: System.currentTimeMillis()) - startedAtMs).coerceAtLeast(0L)

    fun redacted(knownSecrets: Collection<String>): RunLog {
        return copy(
            transcript = SecretMasker.mask(transcript, knownSecrets),
            finalReply = SecretMasker.mask(finalReply, knownSecrets),
            stopReason = SecretMasker.mask(stopReason, knownSecrets),
            entries = entries.map { entry ->
                entry.copy(
                    summary = SecretMasker.mask(entry.summary, knownSecrets),
                    detail = SecretMasker.mask(entry.detail, knownSecrets)
                )
            }
        )
    }
}

object RunLogFormatter {

    private val prettyJson = Json {
        prettyPrint = true
        encodeDefaults = true
    }

    fun toJson(runs: List<RunLog>, knownSecrets: Collection<String> = emptyList()): String {
        val safe = runs.map { it.redacted(knownSecrets) }
        return prettyJson.encodeToString(safe)
    }

    fun toText(runs: List<RunLog>, knownSecrets: Collection<String> = emptyList()): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        return buildString {
            runs.forEachIndexed { idx, rawRun ->
                val run = rawRun.redacted(knownSecrets)
                if (idx > 0) append("\n========================================\n\n")
                append("Run ID: ").append(run.id).append('\n')
                append("Started: ").append(sdf.format(Date(run.startedAtMs))).append('\n')
                append("Duration: ").append(formatDuration(run.durationMs)).append('\n')
                append("Input: ").append(run.inputSource).append('\n')
                append("Transcript: ").append(run.transcript).append('\n')
                append("Provider: ").append(run.providerName.ifBlank { "-" })
                    .append(" / ").append(run.model.ifBlank { "-" }).append('\n')
                append("Vision / Speech: ").append(run.visionMode.ifBlank { "-" })
                    .append(" / ").append(run.speechEngine.ifBlank { "-" }).append('\n')
                append("Route: ").append(run.route).append('\n')
                append("Stop Reason: ").append(run.stopReason).append('\n')
                append("Steps: ").append(run.stepCount).append('\n')
                if (run.finalReply.isNotBlank()) {
                    append("Final Reply: ").append(run.finalReply).append('\n')
                }
                append("Timeline:\n")
                run.entries.forEach { entry ->
                    val offsetSec = ((entry.timestampMs - run.startedAtMs).coerceAtLeast(0L)) / 1000.0
                    val stepTag = if (entry.step > 0) " step=${entry.step}" else ""
                    append(String.format(Locale.US, "  [+%.2fs]%s [%s] %s", offsetSec, stepTag, entry.kind.name, entry.summary))
                    append('\n')
                    if (entry.detail.isNotBlank()) {
                        entry.detail.lines().forEach { line ->
                            append("    ").append(line).append('\n')
                        }
                    }
                }
            }
        }
    }

    fun formatDuration(durationMs: Long): String {
        return when {
            durationMs < 1_000L -> "${durationMs}ms"
            durationMs < 60_000L -> String.format(Locale.US, "%.1fs", durationMs / 1000.0)
            else -> {
                val mins = durationMs / 60_000L
                val secs = (durationMs % 60_000L) / 1000L
                "${mins}m ${secs}s"
            }
        }
    }
}
