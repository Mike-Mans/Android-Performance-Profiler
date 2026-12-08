package com.example.profiler

import org.json.JSONArray
import org.json.JSONObject

/** Version of the run record; see schema/run.schema.json. */
internal const val RUN_SCHEMA_VERSION = 1

/** The Perfetto config the bridge records with (backend/session_service.py). */
internal const val TRACE_CONFIG_NAME = "cpu_mem.pbtxt"

/** done: the recording ended (time limit or Stop) and was analyzed. failed: no usable result. */
internal enum class RunStatus(val value: String) {
    DONE("done"), FAILED("failed");

    companion object {
        /** Rows saved before "stopped" was folded into "done" still read as done. */
        fun fromStored(value: String?): RunStatus = when (value) {
            "done", "stopped" -> DONE
            "failed" -> FAILED
            else -> error("unknown run status: $value")
        }
    }
}

internal data class DeviceInfo(
    val serial: String,
    val manufacturer: String?,
    val model: String?,
    val androidVersion: String?,
    val sdk: Int?,
    val abi: String?,
)

/**
 * The activity performed during a recording, chosen by the user: the ground truth
 * that behavior inference is checked against. Every repetition of one workload must
 * follow its instructions, so its runs are comparable. Stored as [value].
 */
internal enum class Workload(val value: String, val label: String, val instructions: String) {
    IDLE("idle", "Idle",
        "Have the page open. Switch to the target and leave it untouched for 60 s, then return and tap Stop."),
    PAGE_LOAD("page_load", "Page load",
        "Switch to the target. At 10 s, open the page once, then leave it untouched until 60 s. Return and tap Stop."),
    SCROLL("scroll", "Scroll",
        "Have the page open. Switch to the target and swipe up once every 2 s for 60 s, then return and tap Stop."),
    PLAYBACK("playback", "Playback",
        "Have the video ready. Switch to the target, start it at 5 s and let it play until 60 s, then return and tap Stop."),
}

/** The activities in a stored label such as "page_load+scroll"; empty for "active" or unknown values. */
internal fun parseWorkloads(value: String): Set<Workload> {
    val parts = value.split('+')
    val found = parts.mapNotNull { part -> Workload.entries.firstOrNull { it.value == part } }
    return if (found.size == parts.size) found.toSet() else emptySet()
}

/** The stored form of a set of activities, in enum order. */
internal fun workloadValue(workloads: Set<Workload>): String = workloads.sorted().joinToString("+") { it.value }

/** Tap on a label chip: several activities can be combined, but Idle only stands alone. */
internal fun toggleWorkload(value: String, tapped: Workload): String {
    val now = parseWorkloads(value)
    val next = when {
        tapped == Workload.IDLE -> setOf(tapped)
        tapped in now -> now - tapped
        else -> now - Workload.IDLE + tapped
    }
    return workloadValue(next.ifEmpty { now })  // at least one stays selected
}

/** Display name of a stored workload; "active" is from runs recorded before the four workloads. */
internal fun workloadLabel(value: String): String =
    parseWorkloads(value).takeIf { it.isNotEmpty() }?.joinToString(" + ") { it.label }
        ?: if (value == "active") "Active (earlier label)" else value

internal data class RunLabels(
    val workload: String,            // Workload values joined by "+", or "active" for earlier runs
    val screenState: String?,        // "on", "off", or null when not specified
    val network: String?,            // "wifi", "cellular", "ethernet", "none", "other", or null
    val charging: Boolean?,
    val launch: String?,             // see readLaunch(); null for a run without a target
    val traceConfig: String,
    val traceConfigSha256: String?,
)

internal data class RunMeasurements(
    val traceSpanNs: Long?,
    val cpuNs: Long?,
    val processCount: Long?,
    val sliceCount: Long?,
    val rssPeakBytes: Long?,
    val pssPeakKib: Long?,
    val chargeUsedMah: Double?,
    val appEstimateMah: Double?,
)

/** One saved run. Every null measurement or label has its reason in [unsupported]. */
internal data class RunRecord(
    val runId: String,
    val sessionId: String?,
    val createdAt: String,
    val status: RunStatus,
    val error: String?,
    val device: DeviceInfo,
    val packageName: String?,
    val uid: Int?,
    val labels: RunLabels,
    val requestedDurationS: Int,
    val measurements: RunMeasurements,
    val unsupported: Map<String, String>,
    val tracePath: String?,
    val rawFile: String?,
)

/** What the APK knows when a run ends. Bridge payloads are null when they were not fetched. */
internal data class RunInput(
    val runId: String,
    val createdAt: String,
    val status: RunStatus,
    val error: String?,
    val device: DeviceInfo,
    val packageName: String?,
    val workload: String,
    val screenState: String?,
    val network: String?,
    val requestedDurationS: Int,
    val session: JSONObject?,   // GET /sessions/{id}
    val results: JSONObject?,   // "results" of GET /sessions/{id}/results
    val meminfo: JSONObject?,   // GET /sessions/{id}/meminfo
    val battery: JSONObject?,   // GET /sessions/{id}/battery
    val rawFile: String?,
)

/** Device info from one entry of GET /devices. */
internal fun readDeviceInfo(device: JSONObject): DeviceInfo = DeviceInfo(
    serial = device.getString("serial"),
    manufacturer = device.optStringOrNull("manufacturer"),
    model = device.optStringOrNull("model"),
    androidVersion = device.optStringOrNull("android_version"),
    sdk = device.optStringOrNull("sdk")?.toIntOrNull(),
    abi = device.optStringOrNull("abi"),
)

/**
 * Build the record of a finished or failed run from the bridge responses.
 * Pure: does no I/O, so the same function works on fresh data and on a saved raw file.
 */
internal fun buildRunRecord(input: RunInput): RunRecord {
    val unsupported = linkedMapOf<String, String>()
    val pkg = input.packageName
    val results = input.results
    val failed = input.status == RunStatus.FAILED
    fun missing(name: String, reason: String) { unsupported[name] = reason }
    val noResults = if (failed) "run failed" else "results unavailable"

    // CPU summary: the one result the bridge always validates.
    val cpu = results?.optStringOrNull("cpu")?.let { runCatching { readCpuSummary(it) }.getOrNull() }
    if (cpu == null) {
        val reason = if (results == null) noResults else "invalid CPU summary"
        listOf("trace_span_ns", "cpu_ns", "process_count", "slice_count").forEach { missing(it, reason) }
    }

    // Launch: from the creation time of the target's main process in the trace.
    val launch = when {
        pkg == null -> null
        results == null -> "unknown".also { missing("launch", noResults) }
        else -> readLaunch(readMetricTable(results, "target_start"), pkg) { missing("launch", it) }
    }

    // RSS peak of the main process, sampled by Perfetto.
    val rssPeak = when {
        pkg == null -> null.also { missing("rss_peak_bytes", "no target app") }
        results == null -> null.also { missing("rss_peak_bytes", noResults) }
        else -> {
            val table = readMetricTable(results, "rss")
            val peak = table.rows.filter { it["process_name"] == pkg }
                .mapNotNull { it["rss_bytes"]?.toLongOrNull()?.takeIf { bytes -> bytes >= 0 } }.maxOrNull()
            if (peak == null) missing("rss_peak_bytes", table.error ?: "no RSS samples for the main process")
            peak
        }
    }

    // PSS peak of the main process, from the dumpsys meminfo snapshots.
    val pssPeak = when {
        pkg == null -> null.also { missing("pss_peak_kib", "no target app") }
        input.meminfo == null -> null.also { missing("pss_peak_kib", if (failed) "run failed" else "meminfo unavailable") }
        else -> {
            val samples = input.meminfo.optJSONArray("samples")
            val values = (0 until (samples?.length() ?: 0)).flatMap { index ->
                val stdout = samples?.optJSONObject(index)?.optStringOrNull("stdout") ?: return@flatMap emptyList()
                parseMeminfo(stdout).orEmpty().filter { it.name == pkg }.mapNotNull { it.pssKib }
            }
            val peak = values.maxOrNull()
            if (peak == null) missing("pss_peak_kib", "no readable PSS for the main process")
            peak
        }
    }

    // Charging, from dumpsys battery before and after the run (same rule as EnergyCard).
    val snapshots = input.battery?.optJSONObject("snapshots")
    fun snapshot(name: String, key: String): String? = snapshots?.optJSONObject(name)?.optStringOrNull(key)
    val plugged = listOf("battery_before", "battery_after")
        .mapNotNull { name -> snapshot(name, "stdout")?.let(::parseDumpsysBattery)?.plugged }
    val charging = if (plugged.isEmpty()) null else plugged.any { it }
    if (charging == null) missing("charging", "dumpsys battery unavailable")

    // Device-wide charge used, measured by the battery counter in the trace.
    val chargeUsed = if (results == null) null.also { missing("charge_used_mah", noResults) } else {
        val table = readMetricTable(results, "battery")
        if (table.error != null) null.also { missing("charge_used_mah", table.error) }
        else {
            val reading = counterReading(
                table.rows.associateBy { it["name"].orEmpty() }, "batt.charge_uah", charging, true, -1e-3,
            )
            reading.unsupported?.let { missing("charge_used_mah", it) }
            reading.value
        }
    }

    // Per-app estimate from the batterystats power model.
    val uid = input.session?.optIntOrNull("uid") ?: input.battery?.optIntOrNull("uid")
    val appEstimate = run {
        val stats = snapshot("batterystats", "stdout")
        val reason = when {
            pkg == null -> "no target app"
            input.battery == null -> if (failed) "run failed" else "battery data unavailable"
            charging == true -> "phone was charging; batterystats counts only time on battery"
            uid == null -> "target UID unknown"
            stats == null -> snapshot("batterystats", "error") ?: "batterystats not collected"
            else -> null
        }
        if (reason != null) null.also { missing("app_estimate_mah", reason) }
        else {
            val reading = parseAppEstimate(stats!!, uid!!).reading
            reading.unsupported?.let { missing("app_estimate_mah", it) }
            reading.value
        }
    }

    if (input.network == null) missing("network", "could not be read")

    return RunRecord(
        runId = input.runId,
        sessionId = input.session?.optStringOrNull("id"),
        createdAt = input.createdAt,
        status = input.status,
        error = input.error,
        device = input.device,
        packageName = pkg,
        uid = uid,
        labels = RunLabels(
            workload = input.workload,
            screenState = input.screenState,
            network = input.network,
            charging = charging,
            launch = launch,
            traceConfig = TRACE_CONFIG_NAME,
            traceConfigSha256 = input.session?.optStringOrNull("trace_config_sha256"),
        ),
        requestedDurationS = input.requestedDurationS,
        measurements = RunMeasurements(
            traceSpanNs = cpu?.spanNs,
            cpuNs = cpu?.ns,
            processCount = cpu?.processes,
            sliceCount = cpu?.slices,
            rssPeakBytes = rssPeak,
            pssPeakKib = pssPeak,
            chargeUsedMah = chargeUsed,
            appEstimateMah = appEstimate,
        ),
        unsupported = unsupported,
        tracePath = input.session?.optStringOrNull("trace_path"),
        rawFile = input.rawFile,
    )
}

/**
 * Launch label from the `target_start` result (on_device/process_start.sql). Only the
 * main process (name equal to the package) counts: a :subprocess starting later says
 * nothing about how the app itself was launched. Trace Processor prints NULL as "[NULL]".
 */
internal fun readLaunch(table: MetricTable, pkg: String, onUnknown: (String) -> Unit): String {
    if (table.error != null) return "unknown".also { onUnknown(table.error) }
    val main = table.rows.filter { it["process_name"] == pkg }
    return when {
        main.isEmpty() -> "not_running"
        main.any { it["start_offset_ns"]?.toLongOrNull() != null } -> "cold_start_observed"
        else -> "already_running"
    }
}

/** The run as one element of the export file's `runs` array (schema/run.schema.json). */
internal fun RunRecord.toExportJson(): JSONObject = JSONObject()
    .put("run_id", runId)
    .put("session_id", sessionId.orNull())
    .put("created_at", createdAt)
    .put("status", status.value)
    .put("error", error.orNull())
    .put("device", JSONObject()
        .put("serial", device.serial)
        .put("manufacturer", device.manufacturer.orNull())
        .put("model", device.model.orNull())
        .put("android_version", device.androidVersion.orNull())
        .put("sdk", device.sdk.orNull())
        .put("abi", device.abi.orNull()))
    .put("target", JSONObject().put("package", packageName.orNull()).put("uid", uid.orNull()))
    .put("labels", JSONObject()
        .put("workload", labels.workload)
        .put("screen_state", labels.screenState.orNull())
        .put("network", labels.network.orNull())
        .put("charging", labels.charging.orNull())
        .put("launch", labels.launch.orNull())
        .put("trace_config", labels.traceConfig)
        .put("trace_config_sha256", labels.traceConfigSha256.orNull()))
    .put("requested_duration_s", requestedDurationS)
    .put("measurements", JSONObject()
        .put("trace_span_ns", measurements.traceSpanNs.orNull())
        .put("cpu_ns", measurements.cpuNs.orNull())
        .put("process_count", measurements.processCount.orNull())
        .put("slice_count", measurements.sliceCount.orNull())
        .put("rss_peak_bytes", measurements.rssPeakBytes.orNull())
        .put("pss_peak_kib", measurements.pssPeakKib.orNull())
        .put("charge_used_mah", measurements.chargeUsedMah.orNull())
        .put("app_estimate_mah", measurements.appEstimateMah.orNull()))
    .put("unsupported", JSONObject(unsupported as Map<*, *>))
    .put("provenance", JSONObject()
        .put("analysis_location", "android_shell")
        .put("trace_path", tracePath.orNull())
        .put("raw_file", rawFile.orNull()))

/**
 * The whole export file: {"schema_version", "exported_at", "runs": [...]}. With [raw]
 * (run id -> saved raw responses), each run also gets a "raw" field; null when a run
 * has no saved raw file.
 */
internal fun exportJson(runs: List<RunRecord>, exportedAt: String, raw: Map<String, JSONObject?>? = null): String =
    JSONObject()
        .put("schema_version", RUN_SCHEMA_VERSION)
        .put("exported_at", exportedAt)
        .put("runs", JSONArray(runs.map { run ->
            run.toExportJson().also { if (raw != null) it.put("raw", raw[run.runId] ?: JSONObject.NULL) }
        }))
        .toString(2)

/** One row per run, with the same flat columns as the database table. */
internal fun exportCsv(runs: List<RunRecord>): String = buildString {
    appendLine(RUN_COLUMNS.joinToString(",") { it.name })
    for (run in runs) {
        val values = run.toColumnValues()
        appendLine(RUN_COLUMNS.joinToString(",") { csvField(values[it.name]) })
    }
}

private fun csvField(value: Any?): String {
    val text = when (value) {
        null -> ""
        is Double -> if (value.isFinite()) value.toString() else ""
        else -> value.toString()
    }
    return if (text.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
        "\"" + text.replace("\"", "\"\"") + "\""
    } else text
}

private fun Any?.orNull(): Any = this ?: JSONObject.NULL

internal fun JSONObject.optStringOrNull(name: String): String? =
    if (!has(name) || isNull(name)) null else optString(name)

private fun JSONObject.optIntOrNull(name: String): Int? =
    if (!has(name) || isNull(name)) null else optString(name).toIntOrNull()
