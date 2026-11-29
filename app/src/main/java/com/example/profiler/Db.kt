package com.example.profiler

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject
import java.io.File

internal data class RunColumn(val name: String, val sqlType: String)

/**
 * The `runs` table: one row per saved run, flattened from RunRecord. The same list
 * defines the table, the values written and read, and the CSV export header.
 * Adding a column means a new database version and a migration in RunDb.onUpgrade.
 */
internal val RUN_COLUMNS = listOf(
    RunColumn("run_id", "TEXT PRIMARY KEY"),
    RunColumn("schema_version", "INTEGER NOT NULL"),
    RunColumn("session_id", "TEXT"),
    RunColumn("created_at", "TEXT NOT NULL"),
    RunColumn("status", "TEXT NOT NULL"),
    RunColumn("error", "TEXT"),
    RunColumn("device_serial", "TEXT NOT NULL"),
    RunColumn("device_manufacturer", "TEXT"),
    RunColumn("device_model", "TEXT"),
    RunColumn("android_version", "TEXT"),
    RunColumn("sdk", "INTEGER"),
    RunColumn("abi", "TEXT"),
    RunColumn("package", "TEXT"),
    RunColumn("uid", "INTEGER"),
    RunColumn("workload", "TEXT NOT NULL"),
    RunColumn("screen_state", "TEXT"),
    RunColumn("network", "TEXT"),
    RunColumn("charging", "INTEGER"),          // 1, 0, or NULL when unknown
    RunColumn("launch", "TEXT"),
    RunColumn("trace_config", "TEXT NOT NULL"),
    RunColumn("trace_config_sha256", "TEXT"),
    RunColumn("requested_duration_s", "INTEGER NOT NULL"),
    RunColumn("trace_span_ns", "INTEGER"),
    RunColumn("cpu_ns", "INTEGER"),
    RunColumn("process_count", "INTEGER"),
    RunColumn("slice_count", "INTEGER"),
    RunColumn("rss_peak_bytes", "INTEGER"),
    RunColumn("pss_peak_kib", "INTEGER"),
    RunColumn("charge_used_mah", "REAL"),
    RunColumn("app_estimate_mah", "REAL"),
    RunColumn("unsupported", "TEXT NOT NULL"),  // JSON object: name -> reason
    RunColumn("analysis_location", "TEXT NOT NULL"),
    RunColumn("trace_path", "TEXT"),
    RunColumn("raw_file", "TEXT"),
)

/** Column name -> value, for every column in RUN_COLUMNS and in the same order. */
internal fun RunRecord.toColumnValues(): Map<String, Any?> = linkedMapOf(
    "run_id" to runId,
    "schema_version" to RUN_SCHEMA_VERSION,
    "session_id" to sessionId,
    "created_at" to createdAt,
    "status" to status.value,
    "error" to error,
    "device_serial" to device.serial,
    "device_manufacturer" to device.manufacturer,
    "device_model" to device.model,
    "android_version" to device.androidVersion,
    "sdk" to device.sdk,
    "abi" to device.abi,
    "package" to packageName,
    "uid" to uid,
    "workload" to labels.workload,
    "screen_state" to labels.screenState,
    "network" to labels.network,
    "charging" to labels.charging,
    "launch" to labels.launch,
    "trace_config" to labels.traceConfig,
    "trace_config_sha256" to labels.traceConfigSha256,
    "requested_duration_s" to requestedDurationS,
    "trace_span_ns" to measurements.traceSpanNs,
    "cpu_ns" to measurements.cpuNs,
    "process_count" to measurements.processCount,
    "slice_count" to measurements.sliceCount,
    "rss_peak_bytes" to measurements.rssPeakBytes,
    "pss_peak_kib" to measurements.pssPeakKib,
    "charge_used_mah" to measurements.chargeUsedMah,
    "app_estimate_mah" to measurements.appEstimateMah,
    "unsupported" to JSONObject(unsupported as Map<*, *>).toString(),
    "analysis_location" to "android_shell",
    "trace_path" to tracePath,
    "raw_file" to rawFile,
).also { check(it.keys.toList() == RUN_COLUMNS.map(RunColumn::name)) { "run columns out of sync" } }

private fun readRun(c: Cursor): RunRecord {
    fun index(name: String) = c.getColumnIndexOrThrow(name)
    fun string(name: String): String? = index(name).let { if (c.isNull(it)) null else c.getString(it) }
    fun long(name: String): Long? = index(name).let { if (c.isNull(it)) null else c.getLong(it) }
    fun double(name: String): Double? = index(name).let { if (c.isNull(it)) null else c.getDouble(it) }
    val unsupported = JSONObject(string("unsupported") ?: "{}")
    return RunRecord(
        runId = string("run_id")!!,
        sessionId = string("session_id"),
        createdAt = string("created_at")!!,
        status = RunStatus.entries.first { it.value == string("status") },
        error = string("error"),
        device = DeviceInfo(
            serial = string("device_serial")!!,
            manufacturer = string("device_manufacturer"),
            model = string("device_model"),
            androidVersion = string("android_version"),
            sdk = long("sdk")?.toInt(),
            abi = string("abi"),
        ),
        packageName = string("package"),
        uid = long("uid")?.toInt(),
        labels = RunLabels(
            workload = string("workload")!!,
            screenState = string("screen_state"),
            network = string("network"),
            charging = long("charging")?.let { it != 0L },
            launch = string("launch"),
            traceConfig = string("trace_config")!!,
            traceConfigSha256 = string("trace_config_sha256"),
        ),
        requestedDurationS = long("requested_duration_s")!!.toInt(),
        measurements = RunMeasurements(
            traceSpanNs = long("trace_span_ns"),
            cpuNs = long("cpu_ns"),
            processCount = long("process_count"),
            sliceCount = long("slice_count"),
            rssPeakBytes = long("rss_peak_bytes"),
            pssPeakKib = long("pss_peak_kib"),
            chargeUsedMah = double("charge_used_mah"),
            appEstimateMah = double("app_estimate_mah"),
        ),
        unsupported = unsupported.keys().asSequence().associateWith { unsupported.getString(it) },
        tracePath = string("trace_path"),
        rawFile = string("raw_file"),
    )
}

/** Local run history. The APK is the permanent store; the bridge keeps sessions only in memory. */
internal class RunDb(context: Context) : SQLiteOpenHelper(context, "runs.db", null, RUN_SCHEMA_VERSION) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE runs (" + RUN_COLUMNS.joinToString(", ") { "${it.name} ${it.sqlType}" } + ")")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Only version 1 exists. A later version must migrate the table here, not drop it.
    }

    fun insert(run: RunRecord) {
        val values = ContentValues()
        for ((name, value) in run.toColumnValues()) when (value) {
            null -> values.putNull(name)
            is String -> values.put(name, value)
            is Int -> values.put(name, value)
            is Long -> values.put(name, value)
            is Double -> values.put(name, value)
            is Boolean -> values.put(name, if (value) 1 else 0)
            else -> error("unsupported column type for $name")
        }
        writableDatabase.insertOrThrow("runs", null, values)
    }

    /** All runs, newest first. */
    fun all(): List<RunRecord> =
        readableDatabase.query("runs", null, null, null, null, null, "created_at DESC").use { c ->
            buildList { while (c.moveToNext()) add(readRun(c)) }
        }

    fun delete(runId: String) {
        writableDatabase.delete("runs", "run_id = ?", arrayOf(runId))
    }
}

/**
 * Raw bridge responses of a run (session, query CSVs, meminfo and battery snapshots),
 * kept as one JSON file in the APK's private storage so the run's charts can be drawn
 * again after the bridge has forgotten the session.
 */
internal object RunFiles {
    private const val DIR = "runs"

    /** Write the file and return its path relative to filesDir, as stored in the database. */
    fun save(context: Context, runId: String, raw: JSONObject): String {
        val dir = File(context.filesDir, DIR).apply { mkdirs() }
        val file = File(dir, "$runId.json")
        val partial = File(dir, "$runId.json.partial")
        partial.writeText(raw.toString())
        check(partial.renameTo(file)) { "could not save the raw data of run $runId" }
        return "$DIR/${file.name}"
    }

    fun load(context: Context, rawFile: String): JSONObject? =
        runCatching { JSONObject(File(context.filesDir, rawFile).readText()) }.getOrNull()

    fun delete(context: Context, rawFile: String?) {
        if (rawFile != null) File(context.filesDir, rawFile).delete()
    }
}
