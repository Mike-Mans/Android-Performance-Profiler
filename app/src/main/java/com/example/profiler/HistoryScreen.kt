package com.example.profiler

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.Card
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
import androidx.compose.ui.Modifier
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

private val EXPORT_NAME_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US).withZone(ZoneId.systemDefault())

private fun formatTime(createdAt: String): String =
    runCatching { TIME_FORMAT.format(Instant.parse(createdAt)) }.getOrDefault(createdAt)

private fun launchLabel(launch: String?): String = when (launch) {
    "cold_start_observed" -> "Cold start observed"
    "already_running" -> "Already running"
    "not_running" -> "Did not run"
    "unknown" -> "Unknown"
    else -> "No target"
}

private fun statusLabel(status: RunStatus): String = when (status) {
    RunStatus.DONE -> "Done"
    RunStatus.STOPPED -> "Stopped early"
    RunStatus.FAILED -> "Failed"
}

/** The saved runs, newest first; tapping one opens its details. */
@Composable
internal fun HistoryScreen(db: RunDb, context: Context, onBack: () -> Unit) {
    var reload by remember { mutableIntStateOf(0) }
    var runs by remember { mutableStateOf<List<RunRecord>?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<RunRecord?>(null) }

    LaunchedEffect(reload) {
        try {
            runs = withContext(Dispatchers.IO) { db.all() }
            loadError = null
        } catch (e: Exception) {
            loadError = e.message ?: "Could not read the history"
        }
    }

    // Export through the system "save as" picker: no storage permission needed.
    val scope = rememberCoroutineScope()
    var exportMessage by remember { mutableStateOf<String?>(null) }
    fun writeExport(uri: Uri?, content: () -> String) {
        if (uri == null) return  // the user cancelled the picker
        scope.launch {
            exportMessage = try {
                withContext(Dispatchers.IO) {
                    val stream = context.contentResolver.openOutputStream(uri) ?: error("could not open the file")
                    stream.use { it.write(content().toByteArray(Charsets.UTF_8)) }
                }
                val count = runs.orEmpty().size
                "Exported $count ${if (count == 1) "run" else "runs"}"
            } catch (e: Exception) {
                "Export failed: ${e.message}"
            }
        }
    }
    val jsonExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) {
        writeExport(it) { exportJson(runs.orEmpty(), Instant.now().toString()) }
    }
    val csvExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) {
        writeExport(it) { exportCsv(runs.orEmpty()) }
    }

    val open = selected
    if (open != null) {
        RunDetails(db, context, open, onBack = { selected = null }, onDeleted = { selected = null; reload++ })
        return
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TextButton(onClick = onBack) { Text("← Back to recording") }
        Text("Run history", style = MaterialTheme.typography.headlineMedium)
        loadError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val list = runs
        when {
            list == null -> Text("Loading…")
            list.isEmpty() -> Text("No runs saved yet. Finished, stopped and failed runs appear here.")
            else -> {
                Text("${list.size} ${if (list.size == 1) "run" else "runs"} · stored on this phone")
                val stamp = remember { EXPORT_NAME_FORMAT.format(Instant.now()) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { jsonExport.launch("profiler-runs-$stamp.json") }) { Text("Export JSON") }
                    OutlinedButton(onClick = { csvExport.launch("profiler-runs-$stamp.csv") }) { Text("Export CSV") }
                }
                Text("JSON: every field of every run (schema/run.schema.json). CSV: one row per run. " +
                    "Raw responses stay on the phone.", style = MaterialTheme.typography.bodySmall)
                exportMessage?.let { Text(it) }
                for (run in list) RunRow(run) { selected = run }
            }
        }
    }
}

@Composable
private fun RunRow(run: RunRecord, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("${formatTime(run.createdAt)} · ${statusLabel(run.status)}",
                style = MaterialTheme.typography.labelLarge)
            Text(run.packageName ?: "Whole device", style = MaterialTheme.typography.titleMedium)
            val cpu = run.measurements.cpuNs?.let(::formatCpuTime) ?: "CPU unavailable"
            Text("${run.labels.workload.replaceFirstChar { it.uppercase() }} · ${launchLabel(run.labels.launch)} · $cpu")
        }
    }
}

/** Everything saved for one run, and its charts redrawn from the raw file. */
@Composable
private fun RunDetails(db: RunDb, context: Context, run: RunRecord, onBack: () -> Unit, onDeleted: () -> Unit) {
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
        Text("${formatTime(run.createdAt)} · ${statusLabel(run.status)}")
        run.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        fun reason(name: String) = run.unsupported[name]?.let { "Unsupported · $it" } ?: "Unavailable"
        DetailCard("Labels", listOf(
            "Workload" to run.labels.workload.replaceFirstChar { it.uppercase() },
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
                CpuDetails(remember(results) { readMetricTable(results, "cpu_details") })
            }
        }

        run.tracePath?.let {
            Text("Trace on the phone: $it", style = MaterialTheme.typography.bodySmall)
        }
        deleteError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        OutlinedButton(onClick = { confirmDelete = true }) { Text("Delete this run") }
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
