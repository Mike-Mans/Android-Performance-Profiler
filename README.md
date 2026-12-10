# General-Purpose Android Performance Profiler

<!-- TODO: one-line tagline, a screenshot or GIF of the app, and links to the Report, Slides, Demo video and Quick start (§3). -->

## 1. Overview

### 1.1 Introduction

<!-- TODO (Michael): the problem, what the profiler measures, what it produces, supported devices, 4–5 feature bullets. -->

### 1.2 Repo Layout

```
.
├── app/            Android app (the profiler you tap on the phone)
├── backend/        Small Python server on the laptop that sends ADB commands for the app
├── on_device/      Perfetto trace config and the SQL queries that run on the phone
├── schema/         JSON Schema for an exported run (the shared data format)
├── scripts/        One-off tools: build Trace Processor, check the rules, USB demo
├── docs/           Architecture, classifier design, report draft, diagrams
└── .github/        CI that builds the APK on every push to main
```

- **`app/`** is where most of the logic lives. You pick a target app and a workload, start and stop a recording, and see the results. The app also turns the raw numbers into features (`Behavior.kt`, `Memory.kt`, `Energy.kt`, `IoNetwork.kt`), guesses what the target app was doing, and keeps every run in a local history you can chart and export (`Db.kt`, `HistoryScreen.kt`, `Export.kt`).
- **`backend/`** exists only because a normal app isn't allowed to run Perfetto or `dumpsys`. It's a FastAPI server (`server.py`) that starts and stops recordings (`session_service.py`) and runs a fixed, validated set of ADB commands (`adb.py`). It doesn't analyze anything.
- **`on_device/`** has `cpu_mem.pbtxt`, which tells Perfetto what to record, plus one `.sql` file per metric (CPU, frames, memory, battery and power rails, disk IO, network). The queries run on the phone, so the trace never leaves it.
- **`schema/run.schema.json`** describes what a saved run looks like, including why any value is missing. The app's database, JSON export and CSV export all follow it.
- **`scripts/`** has `build_trace_processor.sh`, which cross-compiles Perfetto's query engine for the phone; `check_detectors.py` and `derive_rules.py`, which re-run the classifier on an exported dataset; and `run_usb_demo.py`, an end-to-end smoke test over USB.
- **`docs/`** has [ARCHITECTURE.md](docs/ARCHITECTURE.md) (setup and full data flow), [WORKLOAD_CLASSIFER_DESIGN.md](docs/WORKLOAD_CLASSIFER_DESIGN.md) (the detector decision trees), and the report draft.

### 1.3 Profiler Architecture

![Profiler architecture](docs/architecture.svg)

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

<!-- TODO: confirm numbers against the final report; values below are from docs/REPORT_DRAFT.md. -->

**Setup:** Pixel 9a, Android 16, wireless ADB, phone unplugged. Each run lasts about 60 s, and 5 s is trimmed from each end.

**Datasets**

| Set | Apps | Runs | Used for |
|---|---|---|---|
| Calibration | Chrome (4 workloads) | 13 | Choosing thresholds |
| Out-of-protocol idle | Chrome (animated page) | 3 | Stress test |
| Held-out | Chrome, Instagram, Google Maps | 6 | Evaluation (thresholds frozen) |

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

**Key metrics by workload (calibration, median)**

| Metric | Idle | Page load | Scroll | Playback |
|---|---|---|---|---|
| Screen updates /s | | | | |
| App CPU (cores) | | | | |
| Device charge (mAh/min) | | | | |
| Display rail (mW) | | | | |

<!-- TODO: one chart (e.g. per-workload CPU or power), and overhead results once measured. -->

**Known limitations**

- One phone model and a small dataset, so the thresholds won't transfer unchanged to other phones or apps.
- Playback and scroll rely on Pixel power rails. Frame data needs Android 12+, and per-app network data needs Android 14+.
- Observer effect: the backend's `dumpsys meminfo` every 5 s shows up as CPU spikes in the target app.

## 3. Getting Started

### 3.1 Prerequisites

Hardware (Pixel 9a or the emulator), Android SDK and ADB, JDK 21, and the Python version.

### 3.2 Installation

Build and install the APK, then set up the backend.

### 3.3 Usage

Connect over USB, wireless ADB or the emulator, run a profiling session, then view or export run history.

### 3.4 Reproducing the Experiments

The exact commands or scripts that regenerate the dataset and results, and where the output goes. *Purpose: replication, kept separate from everyday use.*

### 3.5 Troubleshooting

Known quirks such as the duplicate mDNS entries in wireless ADB and the JDK version. Keep it as a short list.

## 4. Team & Acknowledgments

**Team:** Hin Yeung Lam, Michael Mansour and Ziang Xue.

This project was built for CS 211 at UCLA in Fall 2026, taught by Professor Songwu Lu. We thank Professor Lu for the course and guidance, and our project mentor Ziyue Dang for their feedback throughout the quarter.

We also thank the developers of the open-source tools this project builds on, including Perfetto and Trace Processor, the Android Debug Bridge and platform tools, FastAPI, and Jetpack Compose. We also thank Anthropic's Claude, which helped with code development and design.

## More Info

- Please see the **Project Final Report** here: TODO
- Please see the **Project Final Slides** here: TODO