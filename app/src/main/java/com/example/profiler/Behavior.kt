package com.example.profiler

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import java.util.Locale
import kotlin.math.sqrt

// Features use only device-wide / system-service signals and OS-measured totals of the
// target's processes, never app-internal details such as thread names, so the same rules
// can be tried on any app. Mirrored by scripts/derive_rules.py; keep the two in step.
private const val BIN_NS = 250_000_000L
private const val TRIM_NS = 5_000_000_000L   // drop the switch to and from the target app
private const val MIN_FRAME_SDK = 31          // FrameTimeline needs Android 12

// Midpoints between neighbouring workloads' training ranges: the first two runs of each
// Chrome workload, Pixel 9a, 2026-12-04 (scripts/derive_rules.py). The other runs were held out.
private const val MEDIA_CORES_PLAYBACK = 0.106
private const val SCREEN_FPS_SCROLL = 27.7
private const val SCREEN_FPS_PAGE_LOAD = 3.0
private const val TARGET_CORES_IDLE = 0.170

internal data class BehaviorFeatures(
    val windowS: Double,
    val targetCpuCores: Double,   // mean CPU of the target's processes, in cores
    val cpuBurstiness: Double,    // coefficient of variation of the target's 250 ms CPU
    val mediaCores: Double,       // system media decoders (any app's playback)
    val displayCores: Double,     // surfaceflinger + hardware composer
    val screenFps: Double?,       // screen updates per second; null without FrameTimeline
    val frameActive: Double?,     // share of 250 ms bins with at least one screen update
)

/** [inferred] is null when the rules cannot decide; [reason] then says why. */
internal data class Inference(
    val features: BehaviorFeatures?,
    val inferred: Workload?,
    val reason: String,
    val alternatives: String?,
)

internal fun inferBehavior(results: JSONObject?, spanNs: Long?, sdk: Int?): Inference {
    if (results == null || spanNs == null) return Inference(null, null, "No analysis results for this run.", null)
    return inferBehavior(readMetricTable(results, "activity_bins"), readMetricTable(results, "frames"), spanNs, sdk)
}

internal fun inferBehavior(activity: MetricTable, frames: MetricTable, spanNs: Long, sdk: Int?): Inference {
    val features = computeFeatures(activity, frames, spanNs, sdk)
        ?: return Inference(null, null, activity.error?.let { "No 250 ms CPU data: $it" }
            ?: "Recording too short: less than one 250 ms bin remains after trimming 5 s at each end.", null)
    val f = features
    val fps = f.screenFps
    return when {
        f.mediaCores >= MEDIA_CORES_PLAYBACK -> Inference(f, Workload.PLAYBACK,
            "System media decoders used ${cores(f.mediaCores)} (≥ ${cores(MEDIA_CORES_PLAYBACK)}).",
            "The decoders serve every app, so playback elsewhere (or a notification sound) also counts. " +
                "An app that decodes inside its own process shows no media CPU at all.")
        fps == null -> Inference(f, null,
            "No media decoding, and no frame data (Android 12+ needed) to tell idle, page load and scroll apart.", null)
        fps >= SCREEN_FPS_SCROLL -> Inference(f, Workload.SCROLL,
            "Screen updated ${fpsText(fps)} (≥ ${fpsText(SCREEN_FPS_SCROLL)}) without media decoding.",
            "Anything that redraws continuously looks the same: an animated page, a game, or video " +
                "decoded inside the app. An animated Wikipedia page left untouched was inferred as Scroll.")
        fps >= SCREEN_FPS_PAGE_LOAD -> Inference(f, Workload.PAGE_LOAD,
            "Screen updated ${fpsText(fps)}, between ${fpsText(SCREEN_FPS_PAGE_LOAD)} and ${fpsText(SCREEN_FPS_SCROLL)}: " +
                "occasional redraws.",
            "Small periodic animations, a blinking cursor or slow, infrequent scrolling redraw occasionally too.")
        f.targetCpuCores >= TARGET_CORES_IDLE -> Inference(f, null,
            "Screen did not change, but the target used ${cores(f.targetCpuCores)} (≥ ${cores(TARGET_CORES_IDLE)}): " +
                "background work or computation without drawing, which none of the four activities covers.", null)
        else -> Inference(f, Workload.IDLE,
            "Screen almost never updated (${fpsText(fps)}) and the target used only ${cores(f.targetCpuCores)}.",
            "The app may still work off-screen at a low rate (sync, prefetch); idle means no visible activity.")
    }
}

private fun computeFeatures(activity: MetricTable, frames: MetricTable, spanNs: Long, sdk: Int?): BehaviorFeatures? {
    if (activity.error != null) return null
    val window = activity.rows.filter { row ->
        val start = row["start_ns"]?.toLongOrNull() ?: return@filter false
        start >= TRIM_NS && start < spanNs - TRIM_NS
    }
    if (window.isEmpty()) return null
    fun cores(row: Map<String, String>, key: String) = (row[key]?.toDoubleOrNull() ?: 0.0) / BIN_NS
    val target = window.map { cores(it, "target_cpu_ns") }
    val mean = target.average()
    val sd = sqrt(target.sumOf { (it - mean) * (it - mean) } / target.size)
    // Screen updates come from surfaceflinger, so they count once per refresh whatever the
    // app's layer count. A static screen has no frames, so 0 is real data on Android 12+.
    val screen = if ((sdk ?: 0) < MIN_FRAME_SDK || frames.error != null) null else {
        val byStart = frames.rows.associateBy { it["start_ns"] }
        window.map { byStart[it["start_ns"]]?.get("display_frames")?.toDoubleOrNull() ?: 0.0 }
    }
    return BehaviorFeatures(
        windowS = window.size * BIN_NS / 1e9,
        targetCpuCores = mean,
        cpuBurstiness = if (mean > 0) sd / mean else 0.0,
        mediaCores = window.map { cores(it, "media_cpu_ns") }.average(),
        displayCores = window.map { cores(it, "display_cpu_ns") }.average(),
        screenFps = screen?.let { it.average() / (BIN_NS / 1e9) },
        frameActive = screen?.let { s -> s.count { it > 0 }.toDouble() / s.size },
    )
}

private fun cores(value: Double) = String.format(Locale.US, "%.3f cores", value)
private fun fpsText(value: Double) = String.format(Locale.US, "%.1f updates/s", value)

/** "Matches", "Does not match", or why the run cannot be checked against its label. */
internal fun validation(inference: Inference, label: String): String = when {
    Workload.entries.none { it.value == label } -> "Not checked: label \"${workloadLabel(label)}\" is not one of the four activities"
    inference.inferred == null -> "Not checked: no inference"
    inference.inferred.value == label -> "Matches the label"
    else -> "Does not match the label"
}

/** Observed signal → inferred behavior → ground truth → validation → alternative explanations. */
@Composable
internal fun BehaviorCard(inference: Inference, label: String) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Behavior inference", style = MaterialTheme.typography.titleMedium)
            val f = inference.features
            if (f != null) {
                Section("Observed (measured, middle ${String.format(Locale.US, "%.0f", f.windowS)} s)")
                Line("Screen updates · device", f.screenFps?.let(::fpsText) ?: "No frame data")
                Line("Time with screen updates · device",
                    f.frameActive?.let { String.format(Locale.US, "%.0f %%", it * 100) } ?: "No frame data")
                Line("Media decoding · system", cores(f.mediaCores))
                Line("Compositing · system", cores(f.displayCores))
                Line("Target CPU · app processes", cores(f.targetCpuCores))
                Line("Target CPU burstiness", String.format(Locale.US, "%.2f", f.cpuBurstiness))
            }
            Section("Inferred (not measured)")
            Text(inference.inferred?.label ?: "Uncertain", style = MaterialTheme.typography.titleLarge)
            Text(inference.reason, style = MaterialTheme.typography.bodyMedium)
            Section("Ground truth")
            Text(workloadLabel(label))
            Section("Validation")
            Text(validation(inference, label))
            inference.alternatives?.let {
                Section("Alternative explanations")
                Text(it, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

/** How often the inference agrees with the label, per labelled activity. */
@Composable
internal fun InferenceSummary(checks: List<Pair<String, Inference>>) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Inference vs label", style = MaterialTheme.typography.titleMedium)
            val labelled = checks.filter { (label, _) -> Workload.entries.any { it.value == label } }
            if (labelled.isEmpty()) {
                Text("No runs with saved 250 ms data and one of the four labels yet.")
                return@Column
            }
            Text("${labelled.count { (l, i) -> i.inferred?.value == l }} of ${labelled.size} runs match their label")
            for (workload in Workload.entries) {
                val runs = labelled.filter { it.first == workload.value }
                if (runs.isEmpty()) continue
                val inferred = runs.groupingBy { it.second.inferred?.label ?: "Uncertain" }.eachCount()
                    .entries.sortedByDescending { it.value }
                    .joinToString(", ") { "${it.key} ${it.value}" }
                Line(workload.label, "${runs.count { it.second.inferred == workload }} / ${runs.size} · $inferred")
            }
            Text("Thresholds were set from 8 Chrome runs on a Pixel 9a (the first two of each activity, " +
                "2026-12-04). Those runs are counted here too; every other run is a held-out test.",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun Section(title: String) {
    Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 6.dp))
}

@Composable
private fun Line(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}
