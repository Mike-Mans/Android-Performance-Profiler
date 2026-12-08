package com.example.profiler

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val TIME_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US).withZone(ZoneId.systemDefault())

private fun formatTime(createdAt: String): String =
    runCatching { TIME_FORMAT.format(Instant.parse(createdAt)) }.getOrDefault(createdAt)

private fun launchLabel(launch: String?): String = when (launch) {
    "cold_start_observed" -> "Cold start observed"
    "already_running" -> "Already running"
    "not_running" -> "Did not run"
    "unknown" -> "Unknown"
    else -> "No target"
}

private val DONE_COLOR = Color(0xFF2E7D32)  // green: run done

/** "Done · recorded 42.3 s" or "Failed". */
private fun statusText(run: RunRecord): String = when (run.status) {
    RunStatus.DONE -> run.measurements.traceSpanNs?.let { "Done · recorded ${formatDuration(it)}" } ?: "Done"
    RunStatus.FAILED -> "Failed"
}

private fun formatDuration(ns: Long): String {
    val seconds = ns / 1e9
    return if (seconds < 60) String.format(Locale.US, "%.1f s", seconds)
    else String.format(Locale.US, "%d:%04.1f", (seconds / 60).toInt(), seconds % 60)
}

/** Start time, then the status in green (done) or red (failed). */
@Composable
private fun StatusLine(run: RunRecord, style: TextStyle) {
    Row {
        Text("${formatTime(run.createdAt)} · ", style = style)
        Text(
            statusText(run),
            style = style,
            fontWeight = FontWeight.SemiBold,
            color = if (run.status == RunStatus.DONE) DONE_COLOR else MaterialTheme.colorScheme.error,
        )
    }
}

/** The saved runs, newest first; tapping one opens its details. */
@Composable
internal fun HistoryScreen(db: RunDb, context: Context) {
    var reload by remember { mutableIntStateOf(0) }
    var runs by remember { mutableStateOf<List<RunRecord>?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<RunRecord?>(null) }
    var inferences by remember { mutableStateOf<Map<String, Inference>>(emptyMap()) }

    LaunchedEffect(reload) {
        try {
            val loaded = withContext(Dispatchers.IO) { db.all() }
            runs = loaded
            loadError = null
            inferences = withContext(Dispatchers.Default) {
                loaded.filter { it.status == RunStatus.DONE && it.rawFile != null }.associate { run ->
                    val raw = withContext(Dispatchers.IO) { RunFiles.load(context, run.rawFile!!) }
                    run.runId to inferBehavior(raw?.optJSONObject("results"), raw?.optJSONObject("battery"),
                        raw?.optJSONObject("meminfo"), run.measurements.traceSpanNs, run.device.sdk)
                }
            }
        } catch (e: Exception) {
            loadError = e.message ?: "Could not read the history"
        }
    }

    // One export flow (options dialog, then "save as") for the list and the details.
    val exporter = rememberRunExporter(context)
    RunExportDialog(exporter)
    // Selection mode on the list: tap rows to choose which runs to export.
    var selecting by remember { mutableStateOf(false) }
    var chosen by remember { mutableStateOf(emptySet<String>()) }

    val open = selected
    if (open != null) {
        RunDetails(db, context, open, exporter, onBack = { selected = null }, onDeleted = { selected = null; reload++ })
        return
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Run history", style = MaterialTheme.typography.headlineMedium)
        loadError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val list = runs
        when {
            list == null -> Text("Loading…")
            list.isEmpty() -> Text("No runs saved yet. Finished and failed runs appear here.")
            else -> {
                Text("${list.size} ${if (list.size == 1) "run" else "runs"} · stored on this phone")
                if (!selecting) {
                    OutlinedButton(onClick = { selecting = true; chosen = emptySet() }) { Text("Export…") }
                } else {
                    Text("Select the runs to export · ${chosen.size} selected")
                    val all = chosen.size == list.size
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(enabled = chosen.isNotEmpty(), onClick = {
                            // Selection mode ends once the export is confirmed, not on cancel.
                            exporter.open(list.filter { it.runId in chosen }) { selecting = false; chosen = emptySet() }
                        }) { Text("Export") }
                        TextButton(onClick = { chosen = if (all) emptySet() else list.map { it.runId }.toSet() }) {
                            Text(if (all) "Select none" else "Select all")
                        }
                        TextButton(onClick = { selecting = false; chosen = emptySet() }) { Text("Cancel") }
                    }
                }
                exporter.message?.let { Text(it) }
                if (inferences.isNotEmpty()) {
                    InferenceSummary(list.mapNotNull { run -> inferences[run.runId]?.let { run.labels.workload to it } })
                }
                for (run in list) {
                    RunRow(run, inferences[run.runId], selecting, run.runId in chosen) {
                        if (selecting) chosen = if (run.runId in chosen) chosen - run.runId else chosen + run.runId
                        else selected = run
                    }
                }
            }
        }
    }
}

/** One run in the list. In selection mode it shows a checkbox and a tap toggles it. */
@Composable
private fun RunRow(run: RunRecord, inference: Inference?, selecting: Boolean, checked: Boolean, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            if (selecting) Checkbox(checked = checked, onCheckedChange = null, modifier = Modifier.padding(end = 12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                StatusLine(run, MaterialTheme.typography.labelLarge)
                Text(run.packageName ?: "Whole device", style = MaterialTheme.typography.titleMedium)
                val cpu = run.measurements.cpuNs?.let(::formatCpuTime) ?: "CPU unavailable"
                Text("${workloadLabel(run.labels.workload)} · ${launchLabel(run.labels.launch)} · $cpu")
                inference?.takeIf { it.detectors.isNotEmpty() }?.let {
                    Text("Inferred: ${it.summary}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

/** Everything saved for one run, and its charts redrawn from the raw file. */
@Composable
private fun RunDetails(
    db: RunDb, context: Context, run: RunRecord, exporter: RunExporter,
    onBack: () -> Unit, onDeleted: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var raw by remember(run.runId) { mutableStateOf<JSONObject?>(null) }
    var rawLoaded by remember(run.runId) { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var deleteError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(run.runId) {
        raw = run.rawFile?.let { file -> withContext(Dispatchers.IO) { RunFiles.load(context, file) } }
        rawLoaded = true
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TextButton(onClick = onBack) { Text("← All runs") }
        Text(run.packageName ?: "Whole device", style = MaterialTheme.typography.headlineSmall)
        StatusLine(run, MaterialTheme.typography.bodyLarge)
        run.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        fun reason(name: String) = run.unsupported[name]?.let { "Unsupported · $it" } ?: "Unavailable"
        DetailCard("Labels", listOf(
            "Workload" to workloadLabel(run.labels.workload),
            "Launch" to launchLabel(run.labels.launch),
            "Screen" to (run.labels.screenState?.replaceFirstChar { it.uppercase() } ?: "Not specified"),
            "Network" to (run.labels.network?.let(::networkLabel) ?: reason("network")),
            "Charging" to (run.labels.charging?.let { if (it) "Yes" else "No" } ?: reason("charging")),
            "Trace config" to run.labels.traceConfig + (run.labels.traceConfigSha256?.let { " · ${it.take(12)}" } ?: ""),
            "Device" to listOfNotNull(run.device.manufacturer, run.device.model).joinToString(" ")
                .ifEmpty { run.device.serial } + (run.device.androidVersion?.let { " · Android $it" } ?: ""),
        ))
        val m = run.measurements
        DetailCard("Measurements", listOf(
            "Trace span" to (m.traceSpanNs?.let { String.format(Locale.US, "%.3f s", it / 1e9) } ?: reason("trace_span_ns")),
            "CPU time" to (m.cpuNs?.let(::formatCpuTime) ?: reason("cpu_ns")),
            "Processes · slices" to (if (m.processCount != null && m.sliceCount != null)
                "${m.processCount} · ${m.sliceCount}" else reason("process_count")),
            "Peak RSS (main process)" to (m.rssPeakBytes?.let { String.format(Locale.US, "%.1f MiB", it / 1048576.0) }
                ?: reason("rss_peak_bytes")),
            "Peak PSS (main process)" to (m.pssPeakKib?.let { String.format(Locale.US, "%.1f MiB", it / 1024.0) }
                ?: reason("pss_peak_kib")),
            "Charge used · device-wide, measured" to (m.chargeUsedMah?.let { String.format(Locale.US, "%.1f mAh", it) }
                ?: reason("charge_used_mah")),
            "Target app · estimated" to (m.appEstimateMah?.let { String.format(Locale.US, "%.3f mAh", it) }
                ?: reason("app_estimate_mah")),
        ))

        val results = raw?.optJSONObject("results")
        val spanNs = m.traceSpanNs
        when {
            !rawLoaded -> Text("Loading charts…")
            results == null || spanNs == null -> Text("No charts: the raw results of this run were not saved.")
            else -> {
                BehaviorCard(remember(raw) {
                    inferBehavior(results, raw?.optJSONObject("battery"), raw?.optJSONObject("meminfo"), spanNs, run.device.sdk)
                }, run.labels.workload)
                CpuTimeline(remember(results) { readMetricTable(results, "cpu_bins") }, spanNs)
                MemoryTimeline(
                    rss = remember(results) { readMetricTable(results, "rss") },
                    bounds = remember(results) { readMetricTable(results, "trace_bounds") },
                    meminfo = raw?.optJSONObject("meminfo"),
                    meminfoError = null,
                    spanNs = spanNs,
                )
                EnergyCard(
                    table = remember(results) { readMetricTable(results, "battery") },
                    battery = raw?.optJSONObject("battery"),
                    batteryError = null,
                    spanNs = spanNs,
                )
                NetworkTimeline(remember(results) { readMetricTable(results, "network_bins") }, spanNs)
                DiskTimeline(remember(results) { readMetricTable(results, "io_bins") }, spanNs)
                CpuDetails(remember(results) { readMetricTable(results, "cpu_details") })
            }
        }

        run.tracePath?.let {
            Text("Trace on the phone: $it", style = MaterialTheme.typography.bodySmall)
        }
        exporter.message?.let { Text(it) }
        deleteError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { exporter.open(listOf(run)) }) { Text("Export this run") }
            OutlinedButton(onClick = { confirmDelete = true }) { Text("Delete this run") }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete this run?") },
            text = { Text("Its summary and saved raw data are removed from this phone. This cannot be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                db.delete(run.runId)
                                RunFiles.delete(context, run.rawFile)
                            }
                            onDeleted()
                        } catch (e: Exception) {
                            deleteError = "Could not delete: ${e.message}"
                        }
                    }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun DetailCard(title: String, rows: List<Pair<String, String>>) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            for ((label, value) in rows) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Text(value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}
