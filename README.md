# General-Purpose Android Performance Profiler

## 1. Overview

### 1.1 Introduction

This project aims to build a General-Purpose Android Performance Profiler that can reliably track how Android applications use CPU, memory, and battery resources and then make inferences about workloads running on the application. Our investigation leads us to measure consistent patterns across different workloads. The profiler runs on stock, non-rooted phones and requires no modification to the profiled app. It records system-wide traces through the ADB shell user and analyzes them on the device with Perfetto and SQL. A rule-based multi-hot classifier calibrated on 13 Chrome runs matched 3 of 6 held-out runs exactly and detected scroll and playback in every run that contained them.

### 1.2 Repo Layout

```
.
├── app/            Android app (the profiler you tap on the phone)
├── backend/        Small Python server on the laptop that sends ADB commands for the app
├── on_device/      Perfetto trace config and the SQL queries that run on the phone
├── schema/         JSON Schema for an exported run (the shared data format)
├── scripts/        One-off tools: build Trace Processor, check the rules, USB demo
├── data/runs/      The recorded runs behind the results in §2.2
├── docs/           Architecture, classifier design, project report, slides and checkpoints
└── .github/        CI that builds the APK on every push to main
```

- **`app/`** is where most of the logic lives. You pick a target app and a workload, start and stop a recording, and see the results. The app also turns the raw numbers into features (`Behavior.kt`, `Memory.kt`, `Energy.kt`, `IoNetwork.kt`), guesses what the target app was doing, and keeps every run in a local history you can chart and export (`Db.kt`, `HistoryScreen.kt`, `Export.kt`).
- **`backend/`** exists only because a normal app isn't allowed to run Perfetto or `dumpsys`. It's a FastAPI server (`server.py`) that starts and stops recordings (`session_service.py`) and runs a fixed, validated set of ADB commands (`adb.py`). It doesn't analyze anything.
- **`on_device/`** has `cpu_mem.pbtxt`, which tells Perfetto what to record, plus one `.sql` file per metric (CPU, frames, memory, battery and power rails, disk IO, network). The queries run on the phone, so the trace never leaves it.
- **`schema/run.schema.json`** describes what a saved run looks like, including why any value is missing. The app's database, JSON export and CSV export all follow it.
- **`scripts/`** has `build_trace_processor.sh`, which cross-compiles Perfetto's query engine for the phone; `check_detectors.py` and `derive_rules.py`, which re-run the classifier on an exported dataset; and `run_usb_demo.py`, an end-to-end smoke test over USB.
- **`data/runs/`** has the exported calibration and held-out runs (sanitized), so the results can be re-checked without a phone.
- **`docs/`** has [arch/ARCHITECTURE.md](docs/arch/ARCHITECTURE.md) (setup and full data flow) with the architecture diagram, [WORKLOAD_CLASSIFER_DESIGN.md](docs/WORKLOAD_CLASSIFER_DESIGN.md) (the detector decision trees), and in [project/](docs/project/) the final report, the slides, the project roadmap and the checkpoint reports.

### 1.3 Profiler Architecture

![Profiler architecture](docs/arch/architecture.svg)

The laptop is only a relay. Recording, querying and analysis all happen on the phone, split between the shell user (which can run system tools) and the sandboxed profiler app (which can't).

1. **Start.** In the app, you pick a target and tap Start. The app sends an HTTP request to the backend through an `adb reverse` port forward.
2. **Record.** The backend starts `perfetto` on the phone with `adb shell`, sending the trace config over stdin. While it records, the backend also takes `dumpsys meminfo` every 5 s and battery snapshots before and after.
3. **Trace.** Perfetto writes a `.pftrace` file to the phone's storage. It's never copied off the phone.
4. **Query.** After Stop, the backend asks the phone to run each `on_device/*.sql` query against the trace with `trace_processor_shell`.
5. **Return.** The phone prints small CSVs, which go back to the backend along with the raw `dumpsys` text, unchanged.
6. **Relay.** The backend sends them to the app as JSON.
7. **Infer.** The app parses the results, computes features and runs the workload detectors (§2).
8. **Save.** The run goes into the app's history (SQLite plus raw files), where you can chart it again or export it as JSON or CSV.

**Tools and technologies**

| Tool | Where | How we use it |
|---|---|---|
| ADB (wireless debugging) | Laptop ↔ phone | Connects the laptop to the phone. `adb shell` runs system tools as the shell user, and `adb reverse` lets the app reach the backend at `127.0.0.1:9095`. |
| Perfetto (`perfetto`) | Phone | Records CPU scheduling, frequency and idle states, per-process memory, battery counters and Pixel power rails, frame timeline, disk IO and per-app network packets into one trace. |
| Trace Processor + PerfettoSQL | Phone | `trace_processor_shell`, built for ARM64 from a pinned Perfetto commit, runs our SQL queries on the trace and outputs CSV. |
| `dumpsys` (`meminfo`, `battery`, `batterystats`) | Phone | Memory (PSS) samples while recording, battery state, and Android's per-app energy estimate. |
| FastAPI, Uvicorn, Pydantic | Laptop | The backend's HTTP API and request validation. |
| Kotlin + Jetpack Compose | Phone | The profiler app's UI, parsing, feature extraction, inference and charts. |
| Android SQLite | Phone | Stores run history in the app's private storage. |
| JSON Schema | Both | The format of exported runs (`schema/run.schema.json`). |
| Python (standard library) | Laptop | Offline scripts that re-check detector thresholds on exported data. |
| GitHub Actions | CI | Builds the APK and runs the unit tests on pushes to `main`. |

## 2. Workload Classification & Results

### 2.1 Classification

The profiler guesses what the target app was doing from resource usage alone. It never reads the app's code, thread names or screen. The guess comes from a **rule-based classifier**: four independent yes/no detectors, one each for **idle**, **page load**, **scroll** and **playback**. Each detector checks a few signals against fixed thresholds, for example:

- **Playback:** the video decoder or audio power rail is active, and Android charges video energy to the app.
- **Scroll:** the screen redraws continuously, the GPU is busy, and the app's memory grows as new content appears.
- **Page load:** some redrawing plus memory that jumps up and down with each new page.
- **Idle:** nothing else fired, and CPU, screen updates, power and memory all stay low.

Because the detectors are independent, a run can match several of them at once (n-hot). For example, an Instagram feed is page load + scroll + playback. If a detector's data isn't available on a device, that detector is left undecided rather than answering "no". We chose rules over a learned model so that every decision can be explained, and the app shows the path it took for each run. The thresholds come from 13 calibration runs in Chrome. The full decision trees are in [WORKLOAD_CLASSIFER_DESIGN.md](docs/WORKLOAD_CLASSIFER_DESIGN.md).

### 2.2 Experiments & Results

**Setup:** Pixel 9a, Android 16 (SDK 36), wireless ADB, phone unplugged, all other apps closed. Each run lasts about 60–100 s, and 5 s is trimmed from each end. Both datasets are in [data/runs/](data/runs/).

**Datasets**

| Set | Apps | Runs | Used for |
|---|---|---|---|
| Calibration (Dec 4) | Chrome: idle, page load, scroll, playback | 4 + 3 + 3 + 3 = 13 | Choosing thresholds |
| Held-out (Dec 7) | Chrome (4), Instagram, Google Maps | 6 | Evaluation (thresholds frozen) |

The Chrome workloads were: a Project Gutenberg page left open (idle), tapping *Next* on xkcd (page load), scrolling a long Gutenberg page (scroll), and a video (playback). In Instagram we browsed a feed with video, and in Google Maps we panned the map.

**Key metrics by workload (calibration, median)**

| Metric | Idle | Page load | Scroll | Playback |
|---|---|---|---|---|
| Screen updates /s | 0.0 | 8.0 | 54.2 | 59.9 |
| App CPU (cores) | 0.095 | 0.291 | 0.497 | 1.014 |
| Peak RSS, Chrome main process (MiB) | 355.1 | 453.0 | 464.0 | 423.1 |
| Peak PSS, Chrome main process (MiB) | 290.5 | 325.7 | 346.9 | 340.8 |
| Device charge (mAh/min) | 4.6 | 4.6 | 8.9 | 6.8 |
| Modeled app charge (mAh/run) | 1.9 | 2.3 | 2.7 | 4.4 |
| Display rail (mW) | 391 | 352 | 395 | 213 |

Device charge and the display rail are device-wide; the charge counter moves in steps of about 2.5 mAh on this phone. Modeled app charge is Android's `batterystats` estimate for Chrome.

**Held-out classification**

| App and use | True label | Detected | Correct? |
|---|---|---|---|
| Chrome, static page | Idle | none | ✗ |
| Chrome, scrolling | Scroll | Page load + Scroll | partial |
| Chrome, xkcd "Next" | Page load | Page load | ✓ |
| Chrome, video | Playback | Playback | ✓ |
| Instagram feed | Page load + Scroll + Playback | all three | ✓ |
| Google Maps, panning | Scroll | Page load + Scroll | partial |

**Per detector (held-out)**

| Detector | Found when present | False alarm when absent |
|---|---|---|
| Idle | 0 / 1 | 0 / 5 |
| Page load | 2 / 2 | 2 / 4 |
| Scroll | 3 / 3 | 0 / 3 |
| Playback | 2 / 2 | 0 / 4 |

Three of six runs matched exactly, and scroll and playback were found in every run that had them with no false alarms. The misses:

- **Chrome idle:** device CPU was 1.17 cores, just over the 1.15 threshold.
- **Chrome scroll:** also reported as page load even though Chrome received only 0.04 MB. The gap between page load and scroll in the calibration data is too narrow.
- **Maps panning:** reported as page load + scroll. Maps received 10.3 MB of new tiles while panning, so "page load" is arguably right, and the whole-run label is what's ambiguous.
- **Instagram:** playback was caught only by the audio rail; the video rail (18.3 mW) stayed under 29 mW.

**Known limitations**

- One phone model and a small dataset (13 + 6 runs, each held-out case recorded once), so the thresholds won't transfer unchanged to other phones or apps.
- Playback and scroll rely on Pixel power rails. Frame data needs Android 12+, and per-app network data needs Android 14+.
- Observer effect: the backend's `dumpsys meminfo` every 5 s wakes Chrome threads about 1.3 s later, which may be why idle Chrome went over the CPU threshold.
- Labels cover the whole run, so apps doing several things at once (Maps loading tiles while panning) can't be scored precisely.

## 3. Getting Started

### 3.1 Prerequisites

- **Phone:** Android 11+ with Developer options and **Wireless debugging** enabled (Settings → System → Developer options). Tested on a Pixel 9a with Android 16. Frame data needs Android 12+, per-app network data needs 14+, and the playback and scroll detectors need power rails (Pixel phones).
- **Laptop:** macOS or Linux (tested on macOS, Apple silicon), on the **same Wi-Fi network** as the phone. Guest networks with client isolation block wireless debugging.
- **Android SDK** with platform-tools (`adb`) and the API 34 platform.
- **JDK 17 or 21** for Gradle. Newer JDKs (e.g. Android Studio's bundled JDK 25) are too new.
- **Python 3.11+** (we use 3.13).

### 3.2 Installation

All of this runs on the laptop.

1. **Backend**

   ```bash
   python3 -m venv backend/.venv
   backend/.venv/bin/pip install -r backend/requirements-dev.txt
   backend/.venv/bin/python -m pytest -q backend        # smoke test, no phone needed
   ```

2. **Trace Processor for the phone.** Builds `trace_processor_shell` for ARM64 from the pinned Perfetto revision `936f1383538f2858707a1c35faff6c6809f68503`. The first build downloads the Android toolchains and takes a while.

   ```bash
   cd scripts && ./build_trace_processor.sh && cd ..
   # output: scripts/perfetto-src/out/android/trace_processor_shell
   ```

3. **APK**

   ```bash
   cd app
   JAVA_HOME=<jdk17-or-21> ANDROID_HOME=<sdk> ./gradlew testDebugUnitTest assembleDebug
   cd ..
   # output: app/build/outputs/apk/debug/app-debug.apk
   ```

### 3.3 Usage

1. **Start the backend.** It listens on `127.0.0.1:9095` only; don't expose it on the LAN.

   ```bash
   PROFILER_ADB="$ANDROID_HOME/platform-tools/adb" backend/.venv/bin/python backend/server.py
   ```

2. **Pair and connect over wireless ADB.** On the phone, open Wireless debugging and note the IP address and port on the main screen (`connect_port`). Tap **Pair device with pairing code** and note the pairing port and six-digit code. Then, from another terminal:

   ```bash
   curl -X POST http://127.0.0.1:9095/devices/connect \
     -H 'Content-Type: application/json' \
     -d '{"host": "192.168.1.23", "connect_port": 37099, "pairing_port": 41235, "pairing_code": "123456"}'
   ```

   The response gives the device `serial` and should show `"connected": true, "reverse": true`. The backend pairs, connects, and runs `adb reverse tcp:9095` so the app can reach it at `127.0.0.1:9095`. Pairing is needed only once per laptop; to reconnect later, send just `host` and `connect_port`. You can also use the form at <http://127.0.0.1:9095/docs>.

3. **One-time phone setup** (over the same wireless connection):

   ```bash
   adb -s <serial> push scripts/perfetto-src/out/android/trace_processor_shell /data/local/tmp/pp_week1_trace_processor
   adb -s <serial> shell chmod 755 /data/local/tmp/pp_week1_trace_processor
   adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
   ```

4. **Record a run.** Open **Performance Profiler** on the phone, pick the target app and a workload label, and tap **Start recording**. Switch to the target, do the workload, come back and tap **Stop recording**. The trace is queried on the phone, and the results, charts and inferred workload appear in the app.

5. **History and export.** Every run is saved under **History**, where you can re-open its charts or export runs as JSON or CSV (**Export…**, optionally with raw data).

### 3.4 Reproducing the Experiments

The runs behind §2.2 are in [data/runs/](data/runs/) (APK exports with raw data, format in `schema/run.schema.json`). To re-run the detectors on the calibration set:

```bash
python3 scripts/check_detectors.py data/runs/chrome-calibration-13-runs.json   # prints 13 / 13
```

Only the Python standard library is needed. The script assumes the target is Chrome on our phone (UID `u0a213`), so the held-out results in §2.2 come from the APK itself: run on `heldout-6-runs.json`, the script misses Instagram's playback and scores 2 / 6 instead of 3 / 6. To record new data, follow §3.3 and export from History with raw data included.

### 3.5 Troubleshooting

- **Phone listed twice in `adb devices`** (as `IP:port` and as an `adb-…._adb-tls-connect._tcp` mDNS entry): the app needs exactly one device. `/devices/connect` keeps the mDNS entry automatically; if two remain, run `adb kill-server; ADB_MDNS_AUTO_CONNECT=0 adb start-server` and connect again.
- **`/devices/connect` returns 502 with `"paired": true`:** the pairing worked but connecting failed, and the code is used up. Retry with only `host` and `connect_port`.
- **`"reverse": false`, or the app can't reach the backend:** run `adb -s <serial> reverse tcp:9095 tcp:9095`. Re-run `/devices/connect` whenever the phone drops off Wi-Fi.
- **Connect times out:** the connect port changes each time Wireless debugging is toggled, so re-read it. Check that both devices are on the same network.
- **`adb` not found by the backend:** set `PROFILER_ADB` to its full path (as in §3.3) or edit `backend/config.toml`.
- **Gradle fails on JDK version:** point `JAVA_HOME` at JDK 17 or 21.

## 4. Team & Acknowledgments

**Team:** Hin Yeung Lam, Michael Mansour and Ziang Xue.

This project was built for CS 211 at UCLA in Fall 2026, taught by Professor Songwu Lu. We thank Professor Lu for the course and guidance, and our project mentor Ziyue Dang for their feedback throughout the quarter.

We also thank the developers of the open-source tools this project builds on, including Perfetto and Trace Processor, the Android Debug Bridge and platform tools, FastAPI, and Jetpack Compose. We also thank Anthropic's Claude, which helped with code development and design.

## More Info

- Please see the **Project Final Report** here: [docs/project/report.pdf](docs/project/report.pdf)
- Please see the **Project Final Slides** here: [docs/project/presentation.pdf](docs/project/presentation.pdf)
- Project roadmap and checkpoint reports: [docs/project/](docs/project/)