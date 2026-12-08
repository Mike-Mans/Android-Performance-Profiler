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

// Four independent whole-run detectors, one per activity, ported from scripts/check_detectors.py
// (design: docs/WORKLOAD_CLASSIFER_DESIGN.md); keep them in step. A check whose data is missing
// is "unavailable", never a stand-in zero. The power-rail checks need Pixel rails.
private const val BIN_NS = 250_000_000L
private const val TRIM_NS = 5_000_000_000L   // drop the switch to and from the target app
private const val MIN_FRAME_SDK = 31          // FrameTimeline needs Android 12
private const val MIB = 1048576.0

// Midpoints from the 13 Chrome runs on a Pixel 9a, 2026-12-04. All 13 were used to choose
// them, so those runs are not a test of these rules.
private const val MULTIMEDIA_MW_PLAYBACK = 29.0
private const val AOC_MW_PLAYBACK = 16.5
private const val SCREEN_FPS_SCROLL = 27.7
private const val GPU_MW_SCROLL = 15.0
private const val RSS_GROWTH_SCROLL_MIB = 25.0
private const val SCREEN_FPS_PAGE_LOAD = 3.0
private const val RSS_STEP_SD_LOAD_MIB = 22.7
private const val TARGET_CORES_IDLE = 0.170
private const val DEVICE_CORES_IDLE = 1.15
private const val POWER_MW_IDLE = 1560.0
private const val PSS_RANGE_IDLE_MIB = 134.0

/** Measured values for one run; null when the data for it is unavailable. */
internal data class BehaviorFeatures(
    val videoMah: Double? = null,       // batterystats video estimate for the target UID
    val multimediaMw: Double? = null,   // video decoder power rail
    val aocMw: Double? = null,          // audio DSP power rail
    val screenFps: Double? = null,      // screen updates per second, middle of the run
    val gpuMw: Double? = null,
    val rssGrowthMib: Double? = null,   // target RSS, last minus first sample
    val rssStepSdMib: Double? = null,   // spread of the ~1 s RSS steps
    val targetCpuCores: Double? = null,
    val deviceCpuCores: Double? = null,
    val batteryMw: Double? = null,
    val pssRangeMib: Double? = null,    // target PSS, max minus min over the whole run
)

/** One yes/no question of a detector; [passed] is null when the data is unavailable. */
internal data class Check(val name: String, val observed: String, val passed: Boolean?)

/** [fired] is null when missing data leaves the answer open. */
internal data class Detector(val workload: Workload, val fired: Boolean?, val checks: List<Check>)

/** n-hot: every activity whose detector fired; [open] are those missing data leaves undecided. */
internal data class Inference(
    val detectors: List<Detector>,
    val inferred: Set<Workload>,
    val reason: String,
    val alternatives: String?,
) {
    val open: Set<Workload> get() = detectors.filter { it.fired == null }.map { it.workload }.toSet()
    val summary: String get() = when {
        inferred.isNotEmpty() -> inferred.joinToString(" + ") { it.label } + if (open.isEmpty()) "" else " (+ ?)"
        detectors.isEmpty() || open.isNotEmpty() -> "Uncertain"
        else -> "None of the four"
    }
}

/** Takes the raw payloads as saved with a run: results, battery and meminfo. */
internal fun inferBehavior(
    results: JSONObject?, battery: JSONObject?, meminfo: JSONObject?, spanNs: Long?, sdk: Int?,
): Inference {
    if (results == null || spanNs == null) return Inference(emptyList(), emptySet(), "No analysis results for this run.", null)
    val activity = readMetricTable(results, "activity_bins")
    activity.error?.let { return Inference(emptyList(), emptySet(), "No 250 ms CPU data: $it", null) }
    val window = activity.rows.filter { inWindow(it["start_ns"]?.toLongOrNull(), spanNs) }
    if (window.isEmpty()) return Inference(emptyList(), emptySet(),
        "Recording too short: less than one 250 ms bin remains after trimming 5 s at each end.", null)
    return classify(computeFeatures(window, results, battery, meminfo, spanNs, sdk))
}

private fun inWindow(ns: Long?, spanNs: Long) = ns != null && ns >= TRIM_NS && ns < spanNs - TRIM_NS

private fun computeFeatures(
    window: List<Map<String, String>>, results: JSONObject, battery: JSONObject?, meminfo: JSONObject?,
    spanNs: Long, sdk: Int?,
): BehaviorFeatures {
    fun cores(key: String) = window.map { it[key]?.toDoubleOrNull() }.takeIf { null !in it }
        ?.let { values -> values.sumOf { it!! } / values.size / BIN_NS }

    // A static screen has no frames, so 0 is real data on Android 12+.
    val frames = readMetricTable(results, "frames")
    val fps = if ((sdk ?: 0) < MIN_FRAME_SDK || frames.error != null) null else {
        val byStart = frames.rows.associateBy { it["start_ns"] }
        window.sumOf { byStart[it["start_ns"]]?.get("display_frames")?.toDoubleOrNull() ?: 0.0 } /
            (window.size * BIN_NS / 1e9)
    }

    val snapshots = battery?.optJSONObject("snapshots")
    fun stdout(name: String) = snapshots?.optJSONObject(name)?.takeUnless { it.isNull("stdout") }?.getString("stdout")
    val plugged = listOfNotNull(stdout("battery_before"), stdout("battery_after"))
        .mapNotNull { parseDumpsysBattery(it).plugged }
    val charging = plugged.takeIf { it.isNotEmpty() }?.any { it }
    val uid = battery?.takeUnless { it.isNull("uid") }?.optInt("uid")
    val stats = stdout("batterystats")
    val estimate = if (charging == false && uid != null && stats != null) parseAppEstimate(stats, uid) else null
    // A listed UID without a "video" component used no video power.
    val video = estimate?.takeIf { it.reading.value != null }
        ?.let { e -> e.components.firstOrNull { it.first == "video" }?.second ?: 0.0 }

    val counters = readMetricTable(results, "battery").rows.associateBy { it["name"].orEmpty() }
    fun railMw(name: String): Double? {
        val millijoules = counterReading(counters, "power.rails.$name", charging, true, 1e-3).value ?: return null
        val first = counters["power.rails.$name"]?.get("first_offset_ns")?.toDoubleOrNull() ?: return null
        val last = counters["power.rails.$name"]?.get("last_offset_ns")?.toDoubleOrNull() ?: return null
        return millijoules / ((last - first) / 1e9)
    }

    // Total RSS of the target's processes at each sample time.
    val rss = sortedMapOf<Long, Double>()
    for (row in readMetricTable(results, "rss").rows) {
        val time = row["offset_ns"]?.toLongOrNull() ?: continue
        val bytes = row["rss_bytes"]?.toLongOrNull() ?: continue
        if (inWindow(time, spanNs)) rss.merge(time, bytes / MIB, Double::plus)
    }
    val totals = rss.values.toList()
    val steps = totals.zipWithNext { a, b -> b - a }
    val stepSd = if (steps.isEmpty()) null else {
        val mean = steps.average()
        sqrt(steps.sumOf { (it - mean) * (it - mean) } / steps.size)
    }

    val samples = meminfo?.optJSONArray("samples")
    val pss = (0 until (samples?.length() ?: 0)).mapNotNull { index ->
        val text = samples?.optJSONObject(index)?.takeUnless { it.isNull("stdout") }?.getString("stdout")
        text?.let(::parseMeminfo)?.mapNotNull { it.pssKib }?.sum()?.takeIf { it > 0 }?.div(1024.0)
    }

    return BehaviorFeatures(
        videoMah = video,
        multimediaMw = railMw("multimedia"),
        aocMw = railMw("aoc.logic"),
        screenFps = fps,
        gpuMw = railMw("gpu"),
        rssGrowthMib = if (totals.size < 2) null else totals.last() - totals.first(),
        rssStepSdMib = stepSd,
        targetCpuCores = cores("target_cpu_ns"),
        deviceCpuCores = cores("device_cpu_ns"),
        batteryMw = counterReading(counters, "batt.power_mw", charging, false, 1.0).value,
        pssRangeMib = if (pss.size < 2) null else pss.max() - pss.min(),
    )
}

private fun check(name: String, value: Double?, format: String, passes: (Double) -> Boolean) =
    Check(name, value?.let { String.format(Locale.US, format, it) } ?: "Unavailable", value?.let(passes))

/** Three-valued AND / OR: a decisive answer wins over missing data. */
private fun all(values: List<Boolean?>): Boolean? = when {
    false in values -> false
    null in values -> null
    else -> true
}

private fun any(values: List<Boolean?>): Boolean? = when {
    true in values -> true
    null in values -> null
    else -> false
}

internal fun classify(f: BehaviorFeatures): Inference {
    val video = check("App video energy above 0", f.videoMah, "%.3f mAh") { it > 0 }
    val multimedia = check("Video decoder rail ≥ $MULTIMEDIA_MW_PLAYBACK mW", f.multimediaMw, "%.1f mW") { it >= MULTIMEDIA_MW_PLAYBACK }
    val aoc = check("or audio DSP rail ≥ $AOC_MW_PLAYBACK mW", f.aocMw, "%.1f mW") { it >= AOC_MW_PLAYBACK }
    val playback = Detector(Workload.PLAYBACK,
        all(listOf(video.passed, any(listOf(multimedia.passed, aoc.passed)))), listOf(video, multimedia, aoc))

    val scrollChecks = listOf(
        check("Screen updates ≥ $SCREEN_FPS_SCROLL /s", f.screenFps, "%.1f /s") { it >= SCREEN_FPS_SCROLL },
        check("GPU rail ≥ $GPU_MW_SCROLL mW", f.gpuMw, "%.1f mW") { it >= GPU_MW_SCROLL },
        check("App memory grew ≥ $RSS_GROWTH_SCROLL_MIB MiB", f.rssGrowthMib, "%.1f MiB") { it >= RSS_GROWTH_SCROLL_MIB },
    )
    val scroll = Detector(Workload.SCROLL, all(scrollChecks.map { it.passed }), scrollChecks)

    val loadChecks = listOf(
        check("Screen updates ≥ $SCREEN_FPS_PAGE_LOAD /s", f.screenFps, "%.1f /s") { it >= SCREEN_FPS_PAGE_LOAD },
        check("App memory churn ≥ $RSS_STEP_SD_LOAD_MIB MiB", f.rssStepSdMib, "%.1f MiB") { it >= RSS_STEP_SD_LOAD_MIB },
    )
    val pageLoad = Detector(Workload.PAGE_LOAD, all(loadChecks.map { it.passed }), loadChecks)

    val others = any(listOf(playback.fired, scroll.fired, pageLoad.fired))
    val idleChecks = listOf(
        Check("No other activity detected", when (others) { true -> "one was"; false -> "none"; null -> "Unknown" },
            others?.not()),
        check("App CPU < $TARGET_CORES_IDLE cores", f.targetCpuCores, "%.3f cores") { it < TARGET_CORES_IDLE },
        check("Device CPU < $DEVICE_CORES_IDLE cores", f.deviceCpuCores, "%.2f cores") { it < DEVICE_CORES_IDLE },
        check("Screen updates < $SCREEN_FPS_PAGE_LOAD /s", f.screenFps, "%.1f /s") { it < SCREEN_FPS_PAGE_LOAD },
        check("Battery power < $POWER_MW_IDLE mW", f.batteryMw, "%.0f mW") { it < POWER_MW_IDLE },
        check("App memory range < $PSS_RANGE_IDLE_MIB MiB", f.pssRangeMib, "%.1f MiB") { it < PSS_RANGE_IDLE_MIB },
    )
    val idle = Detector(Workload.IDLE, all(idleChecks.map { it.passed }), idleChecks)

    val detectors = listOf(idle, pageLoad, scroll, playback)
    val fired = detectors.filter { it.fired == true }.map { it.workload }.toSet()
    val open = detectors.filter { it.fired == null }.map { it.workload }
    val reason = listOfNotNull(
        if (fired.isEmpty()) "No detector fired." else "Fired: ${fired.joinToString { it.label }}.",
        open.takeIf { it.isNotEmpty() }?.let { list -> "Missing data leaves open: ${list.joinToString { it.label }}." },
    ).joinToString(" ")
    val alternatives = fired.joinToString(" ") { workload ->
        when (workload) {
            Workload.PLAYBACK -> "Power rails are device-wide, so another app's video or sound also counts."
            Workload.SCROLL -> "A game or a feed that animates and loads new content by itself would look like scrolling."
            Workload.PAGE_LOAD -> "Redraws with large memory swings, such as switching screens in an app, look like page loads."
            Workload.IDLE -> "The app may still work off-screen at a low rate (sync, prefetch); idle means no visible activity."
        }
    }.ifEmpty { null }
    return Inference(detectors, fired, reason, alternatives)
}

/** Exact match, or which activities were missed, falsely reported or undecided. */
internal fun validation(inference: Inference, label: String): String {
    val truth = parseWorkloads(label)
    if (truth.isEmpty()) return "Not checked: label \"${workloadLabel(label)}\" is not one of the four activities"
    if (inference.detectors.isEmpty()) return "Not checked: no inference"
    fun names(set: Set<Workload>) = set.sorted().joinToString { it.label }
    val problems = listOfNotNull(
        (truth - inference.inferred - inference.open).takeIf { it.isNotEmpty() }?.let { "missed ${names(it)}" },
        (inference.inferred - truth).takeIf { it.isNotEmpty() }?.let { "false alarm ${names(it)}" },
        inference.open.takeIf { it.isNotEmpty() }?.let { "unknown ${names(it)}" },
    )
    return if (problems.isEmpty()) "Matches the label" else "Does not match fully: ${problems.joinToString(" · ")}"
}

/** Observed signal → inferred behavior → ground truth → validation → alternative explanations. */
@Composable
internal fun BehaviorCard(inference: Inference, label: String) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Behavior inference", style = MaterialTheme.typography.titleMedium)
            Section("Inferred (not measured)")
            Text(inference.summary, style = MaterialTheme.typography.titleLarge)
            Text(inference.reason, style = MaterialTheme.typography.bodyMedium)
            Section("Ground truth")
            Text(workloadLabel(label))
            Section("Validation")
            Text(validation(inference, label))
            inference.alternatives?.let {
                Section("Alternative explanations")
                Text(it, style = MaterialTheme.typography.bodyMedium)
            }
            if (inference.detectors.isNotEmpty()) {
                Section("Observed (measured) → decision path")
                DecisionTrees(inference.detectors)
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
            val labelled = checks.filter { (label, i) -> parseWorkloads(label).isNotEmpty() && i.detectors.isNotEmpty() }
            if (labelled.isEmpty()) {
                Text("No runs with saved 250 ms data and a label made of the four activities yet.")
                return@Column
            }
            val exact = labelled.count { (l, i) -> i.open.isEmpty() && i.inferred == parseWorkloads(l) }
            Text("$exact of ${labelled.size} runs match their label exactly")
            for (workload in Workload.entries) {
                val (present, absent) = labelled.partition { workload in parseWorkloads(it.first) }
                Line(workload.label, "found ${present.count { workload in it.second.inferred }} / ${present.size} · " +
                    "false alarms ${absent.count { workload in it.second.inferred }} / ${absent.size}")
            }
            Text("Thresholds were chosen from the 13 Chrome runs of 2026-12-04 (Pixel 9a). Those runs " +
                "are counted here too and are not a test; only other runs are.",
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
