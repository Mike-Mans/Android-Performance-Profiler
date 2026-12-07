# Repo structure

```
android-profiler/
├── README.md
├── docs/
├── schema/
│   └── run.schema.json
├── on_device/
│   ├── cpu_mem.pbtxt
│   └── *.sql
├── scripts/
│   └── build_trace_processor.sh
├── backend/
│   ├── requirements.txt
│   ├── server.py
│   ├── session_service.py
│   ├── sessions.py
│   └── adb.py
└── app/                      (Gradle project)
    └── .../profiler/
        ├── MainActivity.kt
        ├── HistoryScreen.kt
        ├── Runs.kt
        ├── Db.kt
        ├── Api.kt
        ├── Analysis.kt
        └── charts and parsers (TimeSeries, LineChart, Memory, Energy, CpuDetails, ...)
```

## Where each part runs

| Folder | Runs on | As |
|---|---|---|
| `app/` | Phone | Normal sandboxed app |
| `on_device/` | Phone | Shell user, sent by the backend |
| `backend/` | Laptop | ADB host |
| `scripts/` | Laptop | One-time build/setup |
| `schema/` | Both | Shared contract |
| `docs/` | Neither | Reports and notes |

## Files

### `README.md`
Setup and run steps. How to pair the phone, build and push the Trace Processor binary, start the bridge, install the APK, and run one experiment.

### `docs/`
Checkpoint reports (Week 1, 3, 5), the final report, and notes on which metrics work on which phone.

### `schema/run.schema.json`
JSON Schema (version 1) of the run history the APK exports: device, target, labels (workload, screen state, network, charging, launch, trace config), summary measurements, and the reason for every missing value. The same fields are the columns of the APK's SQLite table and of the CSV export. Change this file first whenever the run record changes.

### `on_device/cpu_mem.pbtxt`
Perfetto trace config. Declares which data sources to record (starting with `linux.ftrace` `sched_switch`, later `linux.process_stats`, `android.power`, `android.surfaceflinger.frametimeline`, `linux.sys_stats` for disk IO, `android.network_packets` for per-UID network traffic) and buffer size. The bridge pipes it to `perfetto` on the phone over stdin, because SELinux may block reading configs from `/data/local/tmp`.

### `on_device/*.sql`
PerfettoSQL queries. The backend replaces `__PACKAGE__` with the target, writes each query to the phone, and `trace_processor_shell` runs it there against the trace; each output is a small CSV relayed under the query's name. `cpu.sql` (CPU summary), `cpu_details.sql` (per process and thread), `cpu_bins.sql` (one-second bins), `activity_bins.sql` (CPU in 250 ms bins by target, display, media, audio and whole device), `frames.sql` (FrameTimeline frame counts in 250 ms bins), `io_bins.sql` (disk bytes, page-in/out and IO wait in 1 s bins), `network_bins.sql` (network bytes of the target UID and the whole device in 250 ms bins, Android 14+), `rss.sql`, `trace_bounds.sql`, `battery.sql` (battery counters and power rails), `process_start.sql` (creation time of the target's processes, for the cold-start label). A new query is one `.sql` file plus one line in `SessionService._run`.

### `scripts/build_trace_processor.sh`
Clones Perfetto at a pinned commit and cross-compiles `trace_processor_shell` for ARM64 in release mode. Runs on the laptop. The output binary is gitignored. Pinning the commit keeps query results reproducible.

### `backend/requirements.txt`
Python dependencies: FastAPI, Uvicorn and Pydantic.

### `backend/server.py`
FastAPI app. Routes the APK calls: `/health`, `/devices`, `/devices/connect` (wireless pairing and connecting), `/packages`, `/sessions`, `/sessions/{id}`, `/sessions/{id}/stop`, `/sessions/{id}/results`, `/sessions/{id}/meminfo`, `/sessions/{id}/battery`. Listens on 127.0.0.1 by default; there is no API token. Never computes metrics itself.

### `backend/session_service.py`
Lifecycle of one session in a background thread: start Perfetto, sample `dumpsys meminfo`, take battery snapshots, stop early on request, run the on-device queries, and keep their raw output.

### `backend/sessions.py`
In-memory session store with the session state machine. Sessions are lost when the backend restarts; the APK's history is the permanent record.

### `backend/adb.py`
The only file that calls `subprocess`. Wraps a fixed set of ADB commands: list packages, push files, start `perfetto`, run `trace_processor_shell`, run `dumpsys`. Validates package names before use. Never passes raw input from the APK into a shell command.

### `app/.../MainActivity.kt`
Compose UI. Pick the target app, choose the workload and optional screen label, start/stop a run, and show its results and charts. Saves every finished or failed run to the history.

### `app/.../HistoryScreen.kt`
The saved runs: list, details with charts redrawn from the saved raw data, delete, and JSON/CSV export through the system "save as" picker.

### `app/.../Runs.kt`
The run record (`schema/run.schema.json`): builds it from the backend responses, with a reason for every missing value, and writes the JSON and CSV exports.

### `app/.../Db.kt`
The `runs` table on Android's built-in SQLite, and the raw-response files kept per run. Both live in the app's private storage on the phone, not in the repo.

### `app/.../Api.kt`
Minimal HTTP client (HttpURLConnection) for the backend routes, at `http://127.0.0.1:9095` through `adb reverse`.

### `app/.../Analysis.kt`
Parses the CPU summary CSV. Behavior inference (Week 5) is not implemented yet.

## Added later
- `fixtures/`: small known-good trace and expected CSVs for offline tests (around Week 3).
- `experiments/`: workload protocols and exported runs (Week 4).
- More configs and `.sql` files, one per metric, as each is implemented.
