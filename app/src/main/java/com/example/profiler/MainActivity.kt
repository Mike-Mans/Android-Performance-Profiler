package com.example.profiler

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant
import java.util.Locale
import java.util.UUID

// Recording runs until the user stops it, or at most this long.
private const val MAX_DURATION_S = 1200
// Extra time allowed after recording for the phone to finalize and analyze the trace.
private const val ANALYSIS_TIMEOUT_MS = 120_000L

private fun runKey(serial: String, target: String, workload: Workload): String =
    "$serial/$target/${workload.name}"

/** Pages of the bottom navigation bar. */
private enum class Tab(val label: String, val icon: ImageVector) {
    SESSION("Session", Icons.Filled.PlayArrow),
    HISTORY("History", Icons.AutoMirrored.Filled.List),
}

/** What is known about a run when it starts; saved to the history when it ends. */
private data class PendingRun(
    val runId: String,
    val createdAt: String,
    val device: DeviceInfo,
    val packageName: String,
    val workload: String,
    val screenState: String?,
    val network: String?,
    val requestedDurationS: Int,
)

/** The phone's active network type, or null if it cannot be read. */
private fun currentNetwork(context: Context): String? = runCatching {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
    val capabilities = manager.getNetworkCapabilities(manager.activeNetwork) ?: return "none"
    when {
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
        else -> "other"
    }
}.getOrNull()

internal fun networkLabel(network: String?): String = when (network) {
    "wifi" -> "Wi-Fi"
    "cellular" -> "Cellular"
    "ethernet" -> "Ethernet"
    "none" -> "No network"
    "other" -> "Other"
    else -> "Unknown"
}

@OptIn(ExperimentalLayoutApi::class)  // FlowRow for the workload chips
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) { Profiler() } } }
    }

    /**
     * Save a finished or failed run to the local history: its raw bridge responses
     * as a file, its summary as a database row. Returns a message for the screen; a failure
     * to save is reported, never thrown, so it cannot hide the run's own result.
     */
    private suspend fun saveRun(
        db: RunDb, run: PendingRun, status: RunStatus, error: String?,
        session: JSONObject?, results: JSONObject?, meminfo: JSONObject?, battery: JSONObject?,
    ): String = withContext(Dispatchers.IO) {
        try {
            val rawFile = if (session == null && results == null && meminfo == null && battery == null) null
            else RunFiles.save(applicationContext, run.runId, JSONObject()
                .put("session", session ?: JSONObject.NULL)
                .put("results", results ?: JSONObject.NULL)
                .put("meminfo", meminfo ?: JSONObject.NULL)
                .put("battery", battery ?: JSONObject.NULL))
            db.insert(buildRunRecord(RunInput(
                runId = run.runId,
                createdAt = run.createdAt,
                status = status,
                error = error,
                device = run.device,
                packageName = run.packageName,
                workload = run.workload,
                screenState = run.screenState,
                network = run.network,
                requestedDurationS = run.requestedDurationS,
                session = session,
                results = results,
                meminfo = meminfo,
                battery = battery,
                rawFile = rawFile,
            )))
            "Saved to history"
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { "Could not save this run to the history: ${e.message}" }
    }

    @Composable
    private fun Profiler() {
        val scope = rememberCoroutineScope()
        var target by rememberSaveable { mutableStateOf("com.google.android.calculator") }
        var workload by rememberSaveable { mutableStateOf(Workload.IDLE) }
        var submittedWorkload by rememberSaveable { mutableStateOf(Workload.IDLE) }
        var runs by rememberSaveable { mutableStateOf(Bundle()) }
        var device by remember { mutableStateOf("Checking USB bridge…") }
        var serial by remember { mutableStateOf<String?>(null) }
        var sessionId by rememberSaveable { mutableStateOf<String?>(null) }
        var starting by remember { mutableStateOf(false) }
        var status by remember { mutableStateOf("Ready") }
        var errorMessage by remember { mutableStateOf<String?>(null) }
        var latestMetrics by remember { mutableStateOf<JSONObject?>(null) }
        var latestMeminfo by remember { mutableStateOf<JSONObject?>(null) }
        var meminfoError by remember { mutableStateOf<String?>(null) }
        var latestBattery by remember { mutableStateOf<JSONObject?>(null) }
        var batteryError by remember { mutableStateOf<String?>(null) }
        var resultCsv by rememberSaveable { mutableStateOf<String?>(null) }
        val result = remember(resultCsv) { resultCsv?.let(::readCpuSummary) }
        var submittedTarget by rememberSaveable { mutableStateOf("") }
        var refresh by remember { mutableIntStateOf(0) }
        var packages by remember { mutableStateOf<List<InstalledPackage>?>(null) }
        var packagesError by remember { mutableStateOf<String?>(null) }
        var packagesReload by remember { mutableIntStateOf(0) }
        var stopRequested by remember { mutableStateOf(false) }
        var recordingStartedAt by remember { mutableStateOf<Long?>(null) }
        var recordingSeconds by remember { mutableIntStateOf(0) }
        val runDb = remember { RunDb(applicationContext) }
        var deviceInfo by remember { mutableStateOf<DeviceInfo?>(null) }
        var screenState by rememberSaveable { mutableStateOf<String?>(null) }
        var networkNow by remember { mutableStateOf(currentNetwork(applicationContext)) }
        var pendingRun by remember { mutableStateOf<PendingRun?>(null) }
        var saveMessage by remember { mutableStateOf<String?>(null) }
        var tab by rememberSaveable { mutableStateOf(Tab.SESSION) }

        LaunchedEffect(refresh) {
            try {
                val devices = Api.request("/devices").getJSONArray("devices")
                val online = (0 until devices.length()).map { devices.getJSONObject(it) }
                    .filter { it.getString("state") == "device" }
                val connected = online.singleOrNull()
                serial = connected?.getString("serial")
                deviceInfo = connected?.let { runCatching { readDeviceInfo(it) }.getOrNull() }
                device = when {
                    connected != null -> connected.optString("model", "Android phone") + " • USB bridge"
                    online.isNotEmpty() -> "Connect only one authorized device for this demo"
                    else -> "No authorized device"
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { serial = null; deviceInfo = null; device = "USB bridge unavailable" }
        }

        // Installed packages of the connected device, for the target picker.
        LaunchedEffect(serial, packagesReload) {
            packages = null
            packagesError = null
            val selected = serial ?: return@LaunchedEffect
            try {
                packages = readPackages(Api.request("/packages?serial=" + URLEncoder.encode(selected, "UTF-8")))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { packagesError = e.message ?: "Could not load packages" }
        }

        LaunchedEffect(sessionId) {
            val id = sessionId ?: return@LaunchedEffect
            var lastSession: JSONObject? = null
            try {
                val deadline = SystemClock.elapsedRealtime() + MAX_DURATION_S * 1000L + ANALYSIS_TIMEOUT_MS
                while (SystemClock.elapsedRealtime() < deadline) {
                    val session = Api.request("/sessions/$id")
                    lastSession = session
                    status = when (session.getString("state")) {
                        "pending" -> "Preparing"
                        "capturing" -> {
                            val now = SystemClock.elapsedRealtime()
                            val since = recordingStartedAt ?: now.also { recordingStartedAt = it }
                            recordingSeconds = ((now - since) / 1000).toInt()
                            "Recording on phone"
                        }
                        "stopping" -> "Stopping recording"
                        "analyzing" -> "Analyzing on phone"
                        "done" -> {
                            val payload = Api.request("/sessions/$id/results")
                            require(payload.getString("analysis_location") == "android_shell")
                            val metrics = payload.getJSONObject("results")
                            val csv = metrics.getString("cpu")
                            readCpuSummary(csv)
                            val key = runKey(session.getString("serial"), submittedTarget, submittedWorkload)
                            runs = Bundle(runs).apply { putString(key, csv) }
                            // Raw dumpsys meminfo samples; parsed on the phone by MemoryTimeline.
                            // A failure here only affects the memory chart, not the CPU results.
                            latestMeminfo = try {
                                Api.request("/sessions/$id/meminfo")
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) { meminfoError = e.message ?: "Meminfo request failed"; null }
                            // Raw dumpsys battery / batterystats snapshots; parsed on the phone by EnergyCard.
                            // A failure here only affects the energy card.
                            latestBattery = try {
                                Api.request("/sessions/$id/battery")
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) { batteryError = e.message ?: "Battery request failed"; null }
                            latestMetrics = metrics
                            resultCsv = csv
                            // Save before sessionId is cleared: clearing it cancels this effect.
                            pendingRun?.let { run ->
                                // Done whether it reached the time limit or was stopped: the
                                // recorded length is saved as trace_span_ns.
                                saveMessage = saveRun(runDb, run, RunStatus.DONE, null,
                                    session, metrics, latestMeminfo, latestBattery)
                            }
                            pendingRun = null
                            "Complete"
                        }
                        "failed" -> error(session.optString("error", "Recording failed"))
                        else -> "Finalizing"
                    }
                    if (status == "Complete") { sessionId = null; return@LaunchedEffect }
                    delay(900)
                }
                error("Timed out waiting for the result")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                status = "Failed"; errorMessage = e.message
                pendingRun?.let { run ->
                    saveMessage = saveRun(runDb, run, RunStatus.FAILED, e.message ?: "Recording failed",
                        lastSession, null, null, null)
                }
                pendingRun = null
                sessionId = null
            }
        }

        val busy = starting || sessionId != null
        val cpuByWorkload = remember(runs, serial, target) {
            val connected = serial
            Workload.entries.associateWith { condition ->
                connected?.let { runs.getString(runKey(it, target.trim(), condition)) }
                    ?.let(::readCpuSummary)
            }
        }
        // Bottom navigation: the recording screen and the run history. The session
        // above keeps being polled whichever tab is shown.
        Scaffold(bottomBar = {
            NavigationBar {
                Tab.entries.forEach { item ->
                    NavigationBarItem(
                        selected = tab == item,
                        onClick = { tab = item },
                        icon = { Icon(item.icon, contentDescription = null) },
                        label = { Text(item.label) },
                    )
                }
            }
        }) { innerPadding ->
            Box(Modifier.fillMaxSize().padding(innerPadding)) {
                when (tab) {
                    Tab.HISTORY -> HistoryScreen(runDb, applicationContext)
                    Tab.SESSION -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text("Performance Profiler", style = MaterialTheme.typography.headlineMedium)
                        Text(device)
                        if (serial == null) TextButton(onClick = { refresh++ }) { Text("Reconnect") }
                        PackagePicker(
                            value = target,
                            onValueChange = { target = it },
                            packages = packages,
                            loadError = packagesError,
                            enabled = !busy && serial != null,
                            onRetry = { packagesReload++ },
                        )
                        // Once the list is known, only an installed package can be started.
                        val targetInstalled = packages?.any { it.name == target.trim() } ?: true
                        // Four choices: wrap onto a second line on narrow screens.
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Workload.entries.forEach { condition ->
                                FilterChip(
                                    selected = workload == condition,
                                    onClick = { workload = condition },
                                    label = { Text(condition.label) },
                                    enabled = !busy,
                                )
                            }
                        }
                        Text(workload.instructions, style = MaterialTheme.typography.bodyMedium)
                        // Optional label: whether the screen stayed on during the recording.
                        Text("Screen during recording (optional)", style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(null to "Not specified", "on" to "On", "off" to "Off").forEach { (value, label) ->
                                FilterChip(
                                    selected = screenState == value,
                                    onClick = { screenState = value },
                                    label = { Text(label) },
                                    enabled = !busy,
                                )
                            }
                        }
                        Text("Network: ${networkLabel(networkNow)} · recorded automatically when the run starts",
                            style = MaterialTheme.typography.bodySmall)
                        Button(enabled = serial != null && !busy && target.isNotBlank() && targetInstalled, onClick = {
                            val selected = serial ?: return@Button
                            val requestedTarget = target.trim()
                            val requestedWorkload = workload
                            starting = true; status = "Starting"; errorMessage = null; resultCsv = null
                            latestMetrics = null; latestMeminfo = null; meminfoError = null
                            latestBattery = null; batteryError = null
                            stopRequested = false; recordingStartedAt = null; recordingSeconds = 0
                            networkNow = currentNetwork(applicationContext)
                            val run = PendingRun(
                                runId = UUID.randomUUID().toString(),
                                createdAt = Instant.now().toString(),
                                device = deviceInfo ?: DeviceInfo(selected, null, null, null, null, null),
                                packageName = requestedTarget,
                                workload = requestedWorkload.value,
                                screenState = screenState,
                                network = networkNow,
                                requestedDurationS = MAX_DURATION_S,
                            )
                            pendingRun = run; saveMessage = null
                            scope.launch {
                                try {
                                    val response = Api.request("/sessions", JSONObject()
                                        .put("serial", selected).put("package", requestedTarget).put("duration_s", MAX_DURATION_S))
                                    submittedTarget = requestedTarget
                                    submittedWorkload = requestedWorkload
                                    sessionId = response.getString("id")
                                } catch (e: CancellationException) { throw e }
                                catch (e: Exception) {
                                    status = "Failed"; errorMessage = e.message
                                    // The session was never created; the attempt is still kept in the history.
                                    saveMessage = saveRun(runDb, run, RunStatus.FAILED, e.message ?: "Could not start the run",
                                        null, null, null, null)
                                    pendingRun = null
                                }
                                finally { starting = false }
                            }
                        }) { Text("Start recording (up to ${MAX_DURATION_S / 60} min)") }
                        if (sessionId != null && (status == "Preparing" || status == "Recording on phone")) {
                            // The trace recorded so far is kept and analyzed as usual.
                            Button(enabled = !stopRequested, onClick = {
                                val id = sessionId ?: return@Button
                                stopRequested = true
                                scope.launch {
                                    try { Api.request("/sessions/$id/stop", JSONObject()) }
                                    catch (e: CancellationException) { throw e }
                                    catch (e: Exception) { stopRequested = false; errorMessage = e.message }
                                }
                            }) { Text(if (stopRequested) "Stopping…" else "Stop recording") }
                        }
                        if (busy && status == "Recording on phone") {
                            OutlinedButton(onClick = {
                                val intent = packageManager.getLaunchIntentForPackage(submittedTarget)
                                if (intent != null) startActivity(intent)
                                else errorMessage = "Open the target from your Android launcher."
                            }) { Text("Open target app") }
                        }
                        Text(status, style = MaterialTheme.typography.titleLarge)
                        if (busy && status == "Recording on phone") {
                            Text(String.format(Locale.US, "%d:%02d / %d:%02d", recordingSeconds / 60, recordingSeconds % 60,
                                MAX_DURATION_S / 60, MAX_DURATION_S % 60))
                        }
                        errorMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        saveMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        if (cpuByWorkload.values.any { it != null }) {
                            CpuComparison(cpuByWorkload)
                        }
                        result?.let { cpu ->
                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("${submittedWorkload.label} run", style = MaterialTheme.typography.titleMedium)
                                    Text(submittedTarget)
                                    if (cpu.slices == 0L) Text("No target CPU activity observed")
                                    else {
                                        Text(String.format(Locale.US, "%.9f CPU seconds", cpu.ns / 1e9),
                                            style = MaterialTheme.typography.titleLarge)
                                        Text(String.format(Locale.US, "%,d ns • %,d slices • %d processes",
                                            cpu.ns, cpu.slices, cpu.processes))
                                    }
                                    Text(String.format(Locale.US, "Trace span: %.3f seconds", cpu.spanNs / 1e9))
                                    Text("Computed on Android")
                                }
                            }
                        }
                        latestMetrics?.let { metrics ->
                            val spanNs = result?.spanNs ?: return@let
                            BehaviorCard(
                                remember(metrics) { inferBehavior(metrics, spanNs, deviceInfo?.sdk) },
                                submittedWorkload.value,
                            )
                            CpuTimeline(remember(metrics) { readMetricTable(metrics, "cpu_bins") }, spanNs)
                            MemoryTimeline(
                                rss = remember(metrics) { readMetricTable(metrics, "rss") },
                                bounds = remember(metrics) { readMetricTable(metrics, "trace_bounds") },
                                meminfo = latestMeminfo,
                                meminfoError = meminfoError,
                                spanNs = spanNs,
                            )
                            EnergyCard(
                                table = remember(metrics) { readMetricTable(metrics, "battery") },
                                battery = latestBattery,
                                batteryError = batteryError,
                                spanNs = spanNs,
                            )
                            CpuDetails(remember(metrics) { readMetricTable(metrics, "cpu_details") })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CpuComparison(results: Map<Workload, CpuResult?>) {
    val idle = results[Workload.IDLE]
    val maxNs = maxOf(results.values.maxOfOrNull { it?.ns ?: 0L } ?: 0L, 1L)
    val colors = MaterialTheme.colorScheme

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("CPU time by workload", style = MaterialTheme.typography.titleMedium)
            Workload.entries.forEach { workload ->
                val cpu = results[workload]
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(workload.label)
                    // Each activity is also shown relative to the idle baseline, once both exist.
                    val versusIdle = if (cpu != null && idle != null && workload != Workload.IDLE)
                        String.format(Locale.US, " (%+.3f s vs idle)", (cpu.ns - idle.ns) / 1e9) else ""
                    Text(cpu?.let { formatCpuTime(it.ns) + versusIdle } ?: "Awaiting run")
                }
                if (cpu != null) {
                    val shape = RoundedCornerShape(4.dp)
                    val barColor = if (workload == Workload.IDLE) colors.secondary else colors.primary
                    Box(Modifier.fillMaxWidth().height(12.dp).background(colors.surfaceVariant, shape)) {
                        Box(Modifier.fillMaxWidth((cpu.ns.toDouble() / maxNs).toFloat())
                            .fillMaxHeight().background(barColor, shape))
                    }
                }
            }
        }
    }
}

internal fun formatCpuTime(ns: Long): String = String.format(Locale.US, "%.6f CPU s", ns / 1e9)
