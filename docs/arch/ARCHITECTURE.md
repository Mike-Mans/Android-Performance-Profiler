# Architecture and setup

## Where each step runs

```mermaid
flowchart LR
  subgraph Laptop["Laptop: ADB transport only"]
    B["backend/server.py<br/>FastAPI bridge, port 9095"]
  end
  subgraph Phone["Android phone (stock, no root)"]
    subgraph Shell["ADB shell user"]
      P["perfetto<br/>on-device collection<br/>(on_device/cpu_mem.pbtxt)"]
      T[".pftrace in<br/>/data/misc/perfetto-traces"]
      Q["trace_processor_shell<br/>Android shell SQL analysis<br/>(on_device/*.sql)"]
      D["dumpsys meminfo / battery /<br/>batterystats"]
    end
    subgraph APK["Profiler APK (normal app)"]
      UI["Session screen<br/>target, workload label, Start / Stop"]
      F["Feature extraction + rule inference<br/>(Behavior.kt)"]
      H["Run history (SQLite + raw files)<br/>charts, export (schema/run.schema.json)"]
    end
  end
  UI -- "HTTP over adb reverse tcp:9095" --> B
  B -- "adb shell: start/stop perfetto" --> P
  P --> T
  B -- "adb shell: run query on trace" --> Q
  T --> Q
  B -- "adb shell" --> D
  Q -- "small CSVs, relayed unchanged" --> B
  D -- "raw stdout, relayed unchanged" --> B
  B -- "JSON responses" --> UI
  UI --> F --> H
```

| Stage | Runs on | Code | Output |
|---|---|---|---|
| Perfetto on-device collection | phone, `perfetto` as the shell user | `on_device/cpu_mem.pbtxt` (piped over stdin) | `.pftrace` on the phone; never copied to the laptop |
| Android shell SQL analysis | phone, pinned `trace_processor_shell` | `on_device/*.sql` | one small CSV per query |
| Laptop ADB transport | laptop | `backend/` | relays commands and the CSV / dumpsys text unchanged; no analysis |
| APK feature / inference analysis | phone, the APK | `app/src/main/java/com/example/profiler/` | features, inferred activity, charts, history, export |

The trace never leaves the phone. The bridge only starts and stops Perfetto, asks the
phone to run each SQL file against the trace, and returns what the phone printed.
The APK parses those CSVs, computes features (`Behavior.kt`, `Memory.kt`, `Energy.kt`)
and infers the activity.

### Recorded data (trace config `on_device/cpu_mem.pbtxt`)

| Data source | What | Scope |
|---|---|---|
| `linux.ftrace` sched / task events | CPU scheduling, process lifecycle | per thread, summed per process or device |
| `sched_blocked_reason` | why a thread is in uninterruptible sleep (IO wait or not) | per thread |
| `power/cpu_frequency`, `cpu_idle` | CPU frequency and idle states | device |
| `linux.process_stats` (1 s) | RSS of every process | per process |
| `android.power` (250 ms) | battery charge, current, voltage; power rails where the phone has them (Pixel) | device |
| `android.surfaceflinger.frametimeline` | app frames and screen updates (Android 12+) | per app, device |
| `linux.sys_stats` (1 s) | disk bytes (`/proc/diskstats`), page-in / page-out | device |
| `android.network_packets` | packets with owning UID, direction, interface (Android 14+) | per UID |

Outside the trace, the bridge takes `dumpsys meminfo <package>` every 5 s (PSS),
`dumpsys battery` before and after, and `batterystats` for the target UID.

### Queries (`on_device/`)

| File | Result name | Content |
|---|---|---|
| `cpu.sql` | `cpu` | target CPU total, process and slice counts, trace span |
| `cpu_details.sql` | `cpu_details` | CPU per process and thread |
| `cpu_bins.sql` | `cpu_bins` | target CPU in 1 s bins |
| `activity_bins.sql` | `activity_bins` | CPU in 250 ms bins: target, display, media, audio, device |
| `frames.sql` | `frames` | FrameTimeline counts in 250 ms bins |
| `io_bins.sql` | `io_bins` | disk bytes, page-in/out, IO wait in 1 s bins |
| `network_bins.sql` | `network_bins` | target UID and device bytes in 250 ms bins |
| `battery.sql` | `battery` | battery counters and power rails: first, last, delta, mean |
| `rss.sql` | `rss` | RSS samples of the target |
| `trace_bounds.sql` | `trace_bounds` | trace start/end on CLOCK_BOOTTIME, to align meminfo samples |
| `process_start.sql` | `target_start` | creation time of target processes (cold start label) |

### Behavior inference (`Behavior.kt`)

Four independent yes/no detectors, one per activity. The output is n-hot: every detector
that fires is reported, and a label can combine page load, scroll and playback. A check without data is
unavailable, not zero. No app-internal details such as thread names are used.

| Detector | All of these must hold |
|---|---|
| Playback | app video energy (batterystats) > 0; video decoder rail ≥ 29 mW or audio DSP rail ≥ 16.5 mW |
| Scroll | screen updates ≥ 27.7 /s; GPU rail ≥ 15 mW; app RSS grew ≥ 25 MiB |
| Page load | screen updates ≥ 3 /s; spread of ~1 s RSS steps ≥ 22.7 MiB |
| Idle | no other detector; app CPU < 0.17 cores; device CPU < 1.15 cores; screen updates < 3 /s; battery power < 1560 mW; app PSS range < 134 MiB |

Screen, CPU and RSS values use the middle of the recording (5 s trimmed at each end).
Power rails exist only on some phones (Pixel). Decision trees and thresholds: [WORKLOAD_CLASSIFER_DESIGN.md](../WORKLOAD_CLASSIFER_DESIGN.md).

## Setup from a fresh clone

Tested on macOS (Apple silicon) with a Pixel 9a on Android 16, and on Windows for
the Week 2 USB demo. Linux is untested.

Requirements: Python 3.11+, JDK 17, Android SDK command-line tools with platform-tools
and API 34, a phone on Android 11+ (frame data needs 12+, network packets 14+) with
Developer options enabled, phone and laptop on the same Wi-Fi.

1. **Backend**

   ```bash
   python3 -m venv backend/.venv
   backend/.venv/bin/pip install -r backend/requirements-dev.txt
   backend/.venv/bin/python -m pytest -q backend        # smoke test, no phone needed
   PROFILER_ADB="$ANDROID_HOME/platform-tools/adb" backend/.venv/bin/python backend/server.py
   ```

   The service listens on 127.0.0.1:9095 only. Do not expose it on the LAN.

2. **Trace Processor for the phone** (pinned Perfetto revision
   `936f1383538f2858707a1c35faff6c6809f68503`, ARM64 release):

   ```bash
   scripts/build_trace_processor.sh          # first build downloads toolchains; slow
   adb push scripts/perfetto-src/out/android/trace_processor_shell /data/local/tmp/pp_week1_trace_processor
   adb shell chmod 755 /data/local/tmp/pp_week1_trace_processor
   ```

3. **APK**

   ```bash
   cd app
   JAVA_HOME=<jdk17> ANDROID_HOME=<sdk> ./gradlew testDebugUnitTest assembleDebug
   adb install -r build/outputs/apk/debug/app-debug.apk
   ```

4. **Connect the phone over wireless ADB**: see §3.3 of the [README](../../README.md)
   (`POST /devices/connect` at <http://127.0.0.1:9095/docs>). The bridge sets up
   `adb reverse` so the APK reaches it. Unplug USB before measuring.

5. **Record**: in the APK choose the target package and the workload label, follow the
   steps shown for that workload, return and tap Stop. Results, the inference and the
   history appear on the phone; export from History.

## Reproducing the behavior-inference result

Input: an APK export with raw data (History → Export… → include raw data).

```bash
python3 scripts/check_detectors.py profiler-runs-<main>.json   # the detectors in the APK
python3 scripts/derive_rules.py profiler-runs-<main>.json      # earlier three-feature baseline
```

Both need only the Python standard library. `check_detectors.py` assumes the target is
Chrome on our phone (UID u0a213) and that every run has frame, rail and memory data.
