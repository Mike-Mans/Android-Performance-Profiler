package com.example.profiler

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class ExportFormat(val label: String, val mimeType: String, val extension: String) {
    JSON("JSON · every field (schema/run.schema.json)", "application/json", "json"),
    CSV("CSV · one row per run", "text/csv", "csv"),
}

internal data class ExportOptions(val format: ExportFormat, val includeRaw: Boolean)

private val FILE_STAMP: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US).withZone(ZoneId.systemDefault())

/** "profiler-run-<package>-<run time>.json" for one run, "profiler-runs-<now>.csv" for several. */
private fun exportFileName(runs: List<RunRecord>, format: ExportFormat): String {
    val single = runs.singleOrNull()
    val name = if (single != null) {
        val time = runCatching { FILE_STAMP.format(Instant.parse(single.createdAt)) }.getOrDefault(single.runId)
        "profiler-run-${single.packageName ?: "device"}-$time"
    } else "profiler-runs-${FILE_STAMP.format(Instant.now())}"
    return "$name.${format.extension}"
}

/**
 * Export flow shared by the history list and the run details: an options dialog,
 * then the system "save as" picker (no storage permission needed).
 */
internal class RunExporter {
    /** Runs waiting in the options dialog; null while the dialog is closed. */
    var choosing by mutableStateOf<List<RunRecord>?>(null)
    /** Outcome of the last export, for the screen. */
    var message by mutableStateOf<String?>(null)

    internal var onConfirmed: () -> Unit = {}
    internal var pending: Pair<List<RunRecord>, ExportOptions>? = null
    internal var launchPicker: (ExportOptions, String) -> Unit = { _, _ -> }

    /** Open the options dialog for these runs. [onConfirmed] runs once the user confirms. */
    fun open(runs: List<RunRecord>, onConfirmed: () -> Unit = {}) {
        if (runs.isEmpty()) return
        message = null
        this.onConfirmed = onConfirmed
        choosing = runs
    }

    internal fun confirm(options: ExportOptions) {
        val runs = choosing ?: return
        choosing = null
        pending = runs to options
        onConfirmed()
        launchPicker(options, exportFileName(runs, options.format))
    }
}

@Composable
internal fun rememberRunExporter(context: Context): RunExporter {
    val exporter = remember { RunExporter() }
    val scope = rememberCoroutineScope()

    fun write(uri: Uri?) {
        val (runs, options) = exporter.pending ?: return
        exporter.pending = null
        if (uri == null) return  // the user cancelled the picker
        scope.launch {
            exporter.message = try {
                withContext(Dispatchers.IO) {
                    val text = when (options.format) {
                        ExportFormat.JSON -> exportJson(
                            runs, Instant.now().toString(),
                            raw = if (!options.includeRaw) null else runs.associate { run ->
                                run.runId to run.rawFile?.let { RunFiles.load(context, it) }
                            },
                        )
                        ExportFormat.CSV -> exportCsv(runs)
                    }
                    val stream = context.contentResolver.openOutputStream(uri) ?: error("could not open the file")
                    stream.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                }
                "Exported ${runs.size} ${if (runs.size == 1) "run" else "runs"}"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "Export failed: ${e.message}"
            }
        }
    }

    val json = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(ExportFormat.JSON.mimeType)) {
        write(it)
    }
    val csv = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(ExportFormat.CSV.mimeType)) {
        write(it)
    }
    exporter.launchPicker = { options, name ->
        if (options.format == ExportFormat.JSON) json.launch(name) else csv.launch(name)
    }
    return exporter
}

/** The export options dialog; shown while [RunExporter.choosing] is set. */
@Composable
internal fun RunExportDialog(exporter: RunExporter) {
    val runs = exporter.choosing ?: return
    var format by remember(runs) { mutableStateOf(ExportFormat.JSON) }
    var includeRaw by remember(runs) { mutableStateOf(false) }
    // CSV is one flat row per run, so raw responses can only go into JSON.
    val rawAllowed = format == ExportFormat.JSON

    AlertDialog(
        onDismissRequest = { exporter.choosing = null },
        title = { Text(if (runs.size == 1) "Export this run" else "Export ${runs.size} runs") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Format", style = MaterialTheme.typography.labelLarge)
                for (option in ExportFormat.entries) {
                    Row(
                        Modifier.fillMaxWidth().selectable(
                            selected = format == option, onClick = { format = option }, role = Role.RadioButton,
                        ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = format == option, onClick = null)
                        Text(option.label, Modifier.padding(start = 8.dp))
                    }
                }
                Text("Include", style = MaterialTheme.typography.labelLarge)
                Row(
                    Modifier.fillMaxWidth().toggleable(
                        value = includeRaw && rawAllowed, enabled = rawAllowed,
                        onValueChange = { includeRaw = it }, role = Role.Checkbox,
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = includeRaw && rawAllowed, onCheckedChange = null, enabled = rawAllowed)
                    Text("Raw data: query results, meminfo and battery snapshots (larger file)",
                        Modifier.padding(start = 8.dp))
                }
                if (!rawAllowed) {
                    Text("Raw data can only be included in JSON.", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { exporter.confirm(ExportOptions(format, includeRaw && rawAllowed)) }) {
                Text("Export")
            }
        },
        dismissButton = { TextButton(onClick = { exporter.choosing = null }) { Text("Cancel") } },
    )
}
