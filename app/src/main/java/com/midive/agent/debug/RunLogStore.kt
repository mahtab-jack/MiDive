package com.midive.agent.debug

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class RunLogStore(
    private val storageFile: File,
    private val secretsProvider: () -> Collection<String> = { emptyList() },
    private val maxRuns: Int = MAX_RUNS,
    private val maxEntriesPerRun: Int = MAX_ENTRIES_PER_RUN,
    private val maxDetailChars: Int = MAX_DETAIL_CHARS,
    asyncPersist: Boolean = true
) {
    constructor(
        context: Context,
        secretsProvider: () -> Collection<String>
    ) : this(
        storageFile = File(context.applicationContext.filesDir, "debug_logs/runs.json"),
        secretsProvider = secretsProvider
    )

    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val writer = if (asyncPersist) {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "midive-run-log-writer").apply { isDaemon = true }
        }
    } else {
        null
    }

    private val _runs = MutableStateFlow(readFromDisk())
    val runs: StateFlow<List<RunLog>> = _runs.asStateFlow()

    private fun readFromDisk(): List<RunLog> {
        if (!storageFile.exists()) return emptyList()
        return runCatching {
            val raw = storageFile.readText(Charsets.UTF_8)
            json.decodeFromString<List<RunLog>>(raw)
                .sortedByDescending { it.startedAtMs }
                .take(maxRuns)
        }.getOrDefault(emptyList())
    }

    private fun currentSecrets(): Collection<String> {
        return runCatching { secretsProvider() }.getOrDefault(emptyList())
    }

    fun startRun(
        transcript: String,
        inputSource: String,
        providerName: String,
        model: String,
        visionMode: String,
        speechEngine: String
    ): String {
        val secrets = currentSecrets()
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val newRun = RunLog(
            id = id,
            startedAtMs = now,
            transcript = SecretMasker.mask(transcript.trim(), secrets),
            inputSource = inputSource,
            providerName = providerName,
            model = model,
            visionMode = visionMode,
            speechEngine = speechEngine,
            route = "pending",
            stopReason = "running",
            entries = emptyList()
        )
        mutateAndPersist { list ->
            (listOf(newRun) + list).take(maxRuns)
        }
        return id
    }

    fun setRoute(runId: String?, route: String, detail: String = "") {
        if (runId.isNullOrBlank()) return
        val secrets = currentSecrets()
        val cleanRoute = SecretMasker.mask(route, secrets)
        val cleanDetail = clampDetail(SecretMasker.mask(detail, secrets))
        val entry = RunLogEntry(
            timestampMs = System.currentTimeMillis(),
            step = 0,
            kind = LogEntryKind.ROUTE,
            summary = cleanRoute,
            detail = cleanDetail
        )
        updateRun(runId) { run ->
            run.copy(
                route = cleanRoute,
                entries = appendEntry(run.entries, entry)
            )
        }
    }

    fun addEntry(
        runId: String?,
        step: Int,
        kind: LogEntryKind,
        summary: String,
        detail: String = ""
    ) {
        if (runId.isNullOrBlank()) return
        val secrets = currentSecrets()
        val entry = RunLogEntry(
            timestampMs = System.currentTimeMillis(),
            step = step,
            kind = kind,
            summary = SecretMasker.mask(summary.trim(), secrets).take(MAX_SUMMARY_CHARS),
            detail = clampDetail(SecretMasker.mask(detail.trim(), secrets))
        )
        updateRun(runId) { run ->
            run.copy(
                stepCount = maxOf(run.stepCount, step),
                entries = appendEntry(run.entries, entry)
            )
        }
    }

    fun finishRun(
        runId: String?,
        stopReason: String,
        finalReply: String = "",
        detail: String = ""
    ) {
        if (runId.isNullOrBlank()) return
        val secrets = currentSecrets()
        val safeReason = SecretMasker.mask(stopReason.trim().ifBlank { "unknown" }, secrets)
        val safeReply = SecretMasker.mask(finalReply.trim(), secrets).take(1_200)
        val safeDetail = clampDetail(SecretMasker.mask(detail.trim(), secrets))
        val now = System.currentTimeMillis()
        updateRun(runId) { run ->
            if (run.endedAtMs != null && run.stopReason != "running") {
                return@updateRun run
            }
            val stopEntry = RunLogEntry(
                timestampMs = now,
                step = run.stepCount,
                kind = LogEntryKind.STOP,
                summary = safeReason,
                detail = safeDetail.ifBlank { safeReply }
            )
            run.copy(
                endedAtMs = now,
                stopReason = safeReason,
                finalReply = safeReply.ifBlank { run.finalReply },
                entries = appendEntry(run.entries, stopEntry)
            )
        }
    }

    fun deleteRun(runId: String) {
        mutateAndPersist { list -> list.filterNot { it.id == runId } }
    }

    fun clearAll() {
        synchronized(lock) {
            _runs.value = emptyList()
            scheduleWrite(emptyList())
        }
    }

    fun exportJson(runId: String? = null): String {
        val target = selectRuns(runId)
        return RunLogFormatter.toJson(target, currentSecrets())
    }

    fun exportText(runId: String? = null): String {
        val target = selectRuns(runId)
        return RunLogFormatter.toText(target, currentSecrets())
    }

    fun flushBlocking(timeoutMs: Long = 3_000L) {
        val exec = writer ?: return
        runCatching {
            val future = exec.submit { }
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    fun close() {
        writer?.shutdown()
        runCatching { writer?.awaitTermination(2, TimeUnit.SECONDS) }
    }

    private fun selectRuns(runId: String?): List<RunLog> {
        val all = _runs.value
        return if (runId == null) all else all.filter { it.id == runId }
    }

    private fun updateRun(runId: String, transform: (RunLog) -> RunLog) {
        mutateAndPersist { list ->
            var changed = false
            val updated = list.map { run ->
                if (run.id == runId) {
                    val next = transform(run)
                    if (next != run) changed = true
                    next
                } else {
                    run
                }
            }
            if (changed) updated else list
        }
    }

    private fun appendEntry(existing: List<RunLogEntry>, entry: RunLogEntry): List<RunLogEntry> {
        val combined = existing + entry
        return if (combined.size <= maxEntriesPerRun) combined else combined.takeLast(maxEntriesPerRun)
    }

    private fun clampDetail(value: String): String {
        return if (value.length <= maxDetailChars) value else value.take(maxDetailChars) + "\n...[truncated]"
    }

    private fun mutateAndPersist(transform: (List<RunLog>) -> List<RunLog>) {
        synchronized(lock) {
            val next = transform(_runs.value)
            if (next === _runs.value) return
            _runs.value = next
            scheduleWrite(next)
        }
    }

    private fun scheduleWrite(snapshot: List<RunLog>) {
        if (writer != null) {
            writer.execute { writeAtomically(snapshot) }
        } else {
            writeAtomically(snapshot)
        }
    }

    private fun writeAtomically(snapshot: List<RunLog>) {
        runCatching {
            storageFile.parentFile?.mkdirs()
            val encoded = json.encodeToString(snapshot)
            val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
            tmp.writeText(encoded, Charsets.UTF_8)
            if (!tmp.renameTo(storageFile)) {
                storageFile.writeText(encoded, Charsets.UTF_8)
                runCatching { tmp.delete() }
            }
        }
    }

    companion object {
        const val MAX_RUNS = 50
        const val MAX_ENTRIES_PER_RUN = 160
        const val MAX_SUMMARY_CHARS = 240
        const val MAX_DETAIL_CHARS = 4_000
    }
}
