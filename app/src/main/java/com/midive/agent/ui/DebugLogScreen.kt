package com.midive.agent.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.midive.agent.R
import com.midive.agent.debug.LogEntryKind
import com.midive.agent.debug.RunLog
import com.midive.agent.debug.RunLogEntry
import com.midive.agent.debug.RunLogFormatter
import com.midive.agent.ui.theme.LocalMiDivePalette
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DebugLogScreen(
    runs: List<RunLog>,
    onBack: () -> Unit,
    onExportJson: (String?) -> String,
    onExportText: (String?) -> String,
    onDeleteRun: (String) -> Unit,
    onClearAll: () -> Unit
) {
    val context = LocalContext.current
    val palette = LocalMiDivePalette.current
    var selectedRunId by remember { mutableStateOf<String?>(null) }
    var pendingClearAll by remember { mutableStateOf(false) }
    var pendingDeleteRun by remember { mutableStateOf<RunLog?>(null) }
    var pendingSavePayload by remember { mutableStateOf<String?>(null) }

    val selectedRun = remember(runs, selectedRunId) {
        selectedRunId?.let { id -> runs.firstOrNull { it.id == id } }
    }

    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val payload = pendingSavePayload
        pendingSavePayload = null
        if (uri != null && payload != null) {
            val saved = runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(payload.toByteArray(Charsets.UTF_8))
                }
            }.isSuccess
            Toast.makeText(
                context,
                if (saved) "Log saved" else "Save failed",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    BackHandler(enabled = selectedRun != null) {
        selectedRunId = null
    }

    val triggerSave: (String?) -> Unit = { runId ->
        val payload = onExportJson(runId)
        pendingSavePayload = payload
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = if (runId == null) "midive_logs_$stamp.json" else "midive_run_$stamp.json"
        saveLauncher.launch(name)
    }

    val triggerShare: (String?) -> Unit = { runId ->
        val payload = onExportJson(runId)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = if (runId == null) "midive_logs_$stamp.json" else "midive_run_$stamp.json"
        shareJsonFile(context, name, payload)
    }

    val triggerCopy: (String?) -> Unit = { runId ->
        val text = onExportText(runId)
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("MiDive Debug Log", text))
        Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.canvas)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp)
    ) {
        if (selectedRun == null) {
            // List Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                IconSquareButton(R.drawable.ic_arrow_back, "Back", onBack)
                Text(
                    text = "Debug log",
                    style = MaterialTheme.typography.titleLarge,
                    color = palette.ink,
                    modifier = Modifier.weight(1f)
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(palette.surface)
                        .border(1.dp, palette.border, RoundedCornerShape(999.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = runs.size.toString(),
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = palette.muted
                    )
                }
                if (runs.isNotEmpty()) {
                    IconSquareButton(R.drawable.ic_download, "Save JSON") { triggerSave(null) }
                    IconSquareButton(R.drawable.ic_share, "Share JSON") { triggerShare(null) }
                    IconSquareButton(R.drawable.ic_delete_outline, "Clear logs") { pendingClearAll = true }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            if (runs.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "No runs logged yet",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.muted
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(runs, key = { it.id }) { run ->
                        RunSummaryCard(
                            run = run,
                            onClick = { selectedRunId = run.id }
                        )
                    }
                    item(key = "bottom_pad") { Spacer(modifier = Modifier.height(16.dp)) }
                }
            }
        } else {
            // Detail Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                IconSquareButton(R.drawable.ic_arrow_back, "Back") { selectedRunId = null }
                Text(
                    text = "Run details",
                    style = MaterialTheme.typography.titleLarge,
                    color = palette.ink,
                    modifier = Modifier.weight(1f)
                )
                IconSquareButton(R.drawable.ic_copy, "Copy") { triggerCopy(selectedRun.id) }
                IconSquareButton(R.drawable.ic_download, "Save JSON") { triggerSave(selectedRun.id) }
                IconSquareButton(R.drawable.ic_share, "Share JSON") { triggerShare(selectedRun.id) }
                IconSquareButton(R.drawable.ic_delete_outline, "Delete") { pendingDeleteRun = selectedRun }
            }

            Spacer(modifier = Modifier.height(8.dp))

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item(key = "meta") {
                    RunMetadataCard(run = selectedRun)
                }
                item(key = "timeline_label") {
                    Text(
                        text = "Timeline (${selectedRun.entries.size})",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.muted,
                        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp)
                    )
                }
                items(
                    items = selectedRun.entries.withIndex().toList(),
                    key = { (idx, entry) -> "${selectedRun.id}_${idx}_${entry.timestampMs}" }
                ) { (_, entry) ->
                    TimelineEntryCard(
                        runStartMs = selectedRun.startedAtMs,
                        entry = entry
                    )
                }
                item(key = "detail_bottom_pad") { Spacer(modifier = Modifier.height(20.dp)) }
            }
        }
    }

    if (pendingClearAll) {
        AlertDialog(
            onDismissRequest = { pendingClearAll = false },
            containerColor = palette.surface,
            titleContentColor = palette.ink,
            textContentColor = palette.muted,
            title = { Text("Clear debug logs?", style = MaterialTheme.typography.titleLarge) },
            text = { Text("All saved run logs will be deleted.") },
            dismissButton = {
                TextButton(onClick = { pendingClearAll = false }) {
                    Text("Cancel", color = palette.muted)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onClearAll()
                        selectedRunId = null
                        pendingClearAll = false
                    }
                ) {
                    Text("Delete", color = palette.accentRedFg)
                }
            }
        )
    }

    val delRun = pendingDeleteRun
    if (delRun != null) {
        AlertDialog(
            onDismissRequest = { pendingDeleteRun = null },
            containerColor = palette.surface,
            titleContentColor = palette.ink,
            textContentColor = palette.muted,
            title = { Text("Delete run log?", style = MaterialTheme.typography.titleLarge) },
            text = { Text(delRun.transcript, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            dismissButton = {
                TextButton(onClick = { pendingDeleteRun = null }) {
                    Text("Cancel", color = palette.muted)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteRun(delRun.id)
                        selectedRunId = null
                        pendingDeleteRun = null
                    }
                ) {
                    Text("Delete", color = palette.accentRedFg)
                }
            }
        )
    }
}

@Composable
private fun RunSummaryCard(
    run: RunLog,
    onClick: () -> Unit
) {
    val palette = LocalMiDivePalette.current
    val (stopBg, stopFg) = stopReasonColors(run.stopReason)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(palette.surface)
            .border(1.dp, palette.border, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = run.transcript.ifBlank { "(empty)" },
                style = MaterialTheme.typography.titleMedium,
                color = palette.ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Icon(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = palette.muted,
                modifier = Modifier.size(18.dp)
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(palette.canvas)
                    .border(1.dp, palette.border, RoundedCornerShape(6.dp))
                    .padding(horizontal = 7.dp, vertical = 2.dp)
            ) {
                Text(
                    text = run.route,
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(stopBg)
                    .padding(horizontal = 7.dp, vertical = 2.dp)
            ) {
                Text(
                    text = run.stopReason,
                    style = MaterialTheme.typography.labelMedium,
                    color = stopFg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "${run.stepCount} step${if (run.stepCount == 1) "" else "s"} · ${RunLogFormatter.formatDuration(run.durationMs)} · ${run.inputSource}",
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                color = palette.muted
            )
            Text(
                text = formatRunTimestamp(run.startedAtMs),
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                color = palette.muted
            )
        }
    }
}

@Composable
private fun RunMetadataCard(run: RunLog) {
    val palette = LocalMiDivePalette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(palette.surface)
            .border(1.dp, palette.border, RoundedCornerShape(12.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = run.transcript,
            style = MaterialTheme.typography.titleMedium,
            color = palette.ink
        )
        HorizontalDivider(color = palette.border)
        MetaRow("Route", run.route)
        MetaRow("Stop", run.stopReason)
        MetaRow("Input", run.inputSource)
        MetaRow("Provider", "${run.providerName.ifBlank { "-" }} / ${run.model.ifBlank { "-" }}")
        MetaRow("Vision", run.visionMode.ifBlank { "-" })
        MetaRow("Speech", run.speechEngine.ifBlank { "-" })
        MetaRow("Steps", run.stepCount.toString())
        MetaRow("Duration", RunLogFormatter.formatDuration(run.durationMs))
        MetaRow("Started", formatRunTimestamp(run.startedAtMs))
        if (run.finalReply.isNotBlank()) {
            HorizontalDivider(color = palette.border)
            Text(
                text = "Final reply",
                style = MaterialTheme.typography.labelMedium,
                color = palette.muted
            )
            Text(
                text = run.finalReply,
                style = MaterialTheme.typography.bodyMedium,
                color = palette.ink
            )
        }
    }
}

@Composable
private fun TimelineEntryCard(
    runStartMs: Long,
    entry: RunLogEntry
) {
    val palette = LocalMiDivePalette.current
    var expanded by remember(entry.timestampMs, entry.summary) {
        mutableStateOf(
            entry.kind == LogEntryKind.ERROR ||
                entry.kind == LogEntryKind.PARSED_ACTION ||
                entry.kind == LogEntryKind.EXECUTION
        )
    }
    val (chipBg, chipFg) = kindColors(entry.kind)
    val offsetSec = ((entry.timestampMs - runStartMs).coerceAtLeast(0L)) / 1000.0

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(palette.surface)
            .border(1.dp, palette.border, RoundedCornerShape(10.dp))
            .clickable(enabled = entry.detail.isNotBlank()) { expanded = !expanded }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(chipBg)
                    .padding(horizontal = 7.dp, vertical = 2.dp)
            ) {
                Text(
                    text = entry.kind.label,
                    style = MaterialTheme.typography.labelMedium,
                    color = chipFg
                )
            }
            if (entry.step > 0) {
                Text(
                    text = "S${entry.step}",
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    color = palette.muted
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = String.format(Locale.US, "+%.2fs", offsetSec),
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                color = palette.muted
            )
        }

        Text(
            text = entry.summary,
            style = MaterialTheme.typography.bodyMedium,
            color = palette.ink
        )

        AnimatedVisibility(visible = expanded && entry.detail.isNotBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.canvas)
                    .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                    .padding(10.dp)
            ) {
                Text(
                    text = entry.detail,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp
                    ),
                    color = palette.ink
                )
            }
        }
    }
}

@Composable
private fun MetaRow(label: String, value: String) {
    val palette = LocalMiDivePalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = palette.muted,
            modifier = Modifier.width(72.dp)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
            color = palette.ink,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun IconSquareButton(
    iconRes: Int,
    contentDescription: String,
    onClick: () -> Unit
) {
    val palette = LocalMiDivePalette.current
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(palette.surface)
            .border(1.dp, palette.border, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = contentDescription,
            tint = palette.ink,
            modifier = Modifier.size(19.dp)
        )
    }
}

@Composable
private fun stopReasonColors(reason: String): Pair<androidx.compose.ui.graphics.Color, androidx.compose.ui.graphics.Color> {
    val palette = LocalMiDivePalette.current
    val r = reason.lowercase()
    return when {
        r == "running" -> palette.accentBlueBg to palette.accentBlueFg
        r.endsWith("done") || r == "memory_saved" || r == "memory_forgotten" ->
            palette.accentGreenBg to palette.accentGreenFg
        r.contains("error") || r.contains("failed") || r.contains("blocked") || r.contains("exception") || r.contains("disconnected") ->
            palette.accentRedBg to palette.accentRedFg
        else -> palette.accentAmberBg to palette.accentAmberFg
    }
}

@Composable
private fun kindColors(kind: LogEntryKind): Pair<androidx.compose.ui.graphics.Color, androidx.compose.ui.graphics.Color> {
    val palette = LocalMiDivePalette.current
    return when (kind) {
        LogEntryKind.ERROR -> palette.accentRedBg to palette.accentRedFg
        LogEntryKind.CONFIRM, LogEntryKind.BARGE_IN -> palette.accentAmberBg to palette.accentAmberFg
        LogEntryKind.EXECUTION, LogEntryKind.STOP -> palette.accentGreenBg to palette.accentGreenFg
        LogEntryKind.ROUTE, LogEntryKind.PARSED_ACTION, LogEntryKind.MODEL_RAW -> palette.accentBlueBg to palette.accentBlueFg
        LogEntryKind.SNAPSHOT, LogEntryKind.INFO -> palette.canvas to palette.muted
    }
}

private fun shareJsonFile(context: Context, fileName: String, content: String) {
    runCatching {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val file = File(dir, fileName)
        file.writeText(content, Charsets.UTF_8)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, fileName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Export debug log"))
    }.onFailure {
        Toast.makeText(context, "Share failed", Toast.LENGTH_SHORT).show()
    }
}

private fun formatRunTimestamp(ts: Long): String {
    val sdf = SimpleDateFormat("MMM d, HH:mm:ss", Locale.getDefault())
    return sdf.format(Date(ts))
}
