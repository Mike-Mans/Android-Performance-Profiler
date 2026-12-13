# CS 211 Fall 2026 — Project C Roadmap: Android Performance Profiler

> **Source outline:** CS 211 Course Projects, Fall 2026 — Project C. This page is an implementation plan expanding that outline. Technical guidance and fallback decisions below are based on Android/Perfetto documentation, not a claim that every device has been tested.

## 1. Project objective and boundaries

**Build an Android app that can control and display performance experiments on other, unmodified Android apps.** The laptop uses user-authorized wireless ADB to start Perfetto recording on the phone. Trace processing should run **on the phone** whenever possible; the Android app receives the resulting measurements, performs behavioral analysis locally, and displays them. The laptop should be a command/transport bridge, not the primary analysis engine.

The research question is: **How much can we learn about an Android application's behavior from resource-usage measurements alone?** Students must separate **direct observations** (e.g. measured CPU runtime or sampled RSS) from **inferences** (e.g. "the app is loading content"). Inferences must be tested against known activities; inconclusive or failed inferences are acceptable findings.

**Hard constraints:** stock Android 11+; no root, Shizuku, privileged APK, custom ROM, or modification/rebuild of the profiled app; normal Android app + laptop backend connected over the same local network; student-owned phones for development and reference phones when available. Agents are optional evaluation subjects, not the project's focus.

**Required by the end:** working APK and ADB bridge; start/view experiment with app selection and session status; **on-device trace analysis** for CPU/process and available memory metrics; local graphs, run history and behavior inference in the Android APK; baseline/repeated workloads; battery/energy *proxies* with limitations; structured export; an evidence-tested behavioral inference; final demo and report.

> ⚠️ **Feasibility rule:** Do not spend weeks trying to unlock inaccessible sensors or reverse-engineer commercial apps. Implement the smallest cross-device measurement path first, report unsupported metrics honestly, and fall back to one reference phone or archived sample traces if a particular device fails.

## 2. Recommended architecture (keep it simple)

```
Android APK (Java/Kotlin + Jetpack Compose)
   ├─ frontend: select target / start / status / stop / graphs / export
   └─ on-device analysis: parse summaries, compute features,
      compare runs, infer behavior and store run history
                 ↕ local Wi-Fi API (commands + small results only)
Laptop (Python + FastAPI + adb subprocess)
   └─ authorized ADB command bridge: start tracing, query on-phone
      Trace Processor, read output; does NOT compute primary metrics
                 ↕ wireless ADB
Android shell (on SAME phone)
   ├─ /system/bin/perfetto → collects trace with OS services
   ├─ Android-built trace_processor_shell → PerfettoSQL on the phone
   └─ dumpsys meminfo / batterystats → available counters
```

**Feasibility-grounded baseline:** Cross-compile the official Perfetto `trace_processor_shell` for Android and invoke it via the phone's authorized ADB shell. Its SQL runs **on the phone**, even though the laptop sends the command. The bridge relays resulting CSV/JSON-style summaries to the APK without performing their analysis. The APK performs further aggregation, comparisons, feature extraction, behavior inference and visualization. This does **not** require the APK itself to hold shell privileges.

**Deeper integration:** Embed Perfetto's C++ Trace Processor library through Android NDK/JNI so the normal APK can import and analyze a trace directly. This is supported conceptually by Perfetto's C++ embedding API but requires extra integration, app-accessible trace transfer and device-memory testing. Treat this as a stretch goal, **not the sole feasible plan**. If the shell binary cannot run on the reference phone, demonstrate that early and use a documented laptop-side query fallback only for that device.

**Recommended stack:** Kotlin/Jetpack Compose + Retrofit/OkHttp; on-phone Kotlin analysis, charts and local run storage (JSON or Room), optional NDK/JNI; Python 3.11+ FastAPI/Uvicorn and `subprocess` on the laptop strictly for ADB orchestration/transport; Android-built Perfetto Trace Processor shell + PerfettoSQL for on-phone trace queries. Python TraceProcessor on the laptop may be used as a debugging reference, but is not the intended runtime analysis pipeline. Simple polling REST is sufficient. No cloud server or real-time full-trace streaming is needed.

**Device/frontend detail:** The frontend may be backgrounded while the target app runs. The laptop controls the authorized ADB session, but collection and PerfettoSQL analysis happen on the phone. The APK reconnects, receives query results, computes comparisons/inferences and shows history. Avoid instrumenting or automating the target. Initially treat one trace as one workload; optional phase markers need validated clock alignment.

**Target selection:** For the first version, let the backend obtain installed package names via `adb shell pm list packages -3` and let the user choose a package from a searchable list. Keep a manual package-name field for system/preinstalled apps. This avoids relying on unrestricted Android package visibility from the student APK. Detect restarted or multiple target processes and record whether a CPU/memory metric covers one process or all identified processes.

**Connectivity/security:** Set the laptop API to listen on its LAN IP (not the laptop's `127.0.0.1`), restrict access to a trusted lab network, and use a per-session API token; never accept arbitrary shell commands or package names as shell syntax. The backend maps validated requests to fixed ADB commands. Android 9+ blocks cleartext HTTP by default unless explicitly opted in; prefer HTTPS, or enable narrowly scoped HTTP for a debug-only lab build. Newer Android target SDKs may require local-network permission handling. Never expose the backend on the public Internet.

## 3. Feasibility-first starter path (first two days)

Use the official Android wireless debugging instructions, the Perfetto Android system tracing guide, and the Perfetto CLI reference. Begin with **one stock Android 11+ phone and one laptop**.

**Step A — Pair, connect, and record the environment.** Install current Android SDK Platform Tools. On the phone, enable Developer options → Wireless debugging, choose pairing with code, and note the separate pairing port and debug connection port. Both devices should be on a reachable Wi-Fi network.

```bash
adb pair PHONE_IP:PAIR_PORT
# Enter the pairing code shown on the phone.
adb connect PHONE_IP:DEBUG_PORT
adb devices -l
adb shell getprop ro.build.version.release
adb shell getprop ro.product.model
adb shell pm list packages -3
```

**Step B — Create one non-root system trace.** Run a simple fixed 15-second trace while manually opening and using an ordinary app such as Calculator or the browser:

```bash
adb shell perfetto -o /data/misc/perfetto-traces/smoke.pftrace -t 15s sched freq
adb pull /data/misc/perfetto-traces/smoke.pftrace ./smoke.pftrace
```

Open the trace in Perfetto UI and check that scheduling activity is visible. If a particular simple-mode category is unsupported, use the official tracing guide's helper or switch to a custom configuration rather than escalating privileges.

**Step C — Prove on-device trace analysis.** The official Perfetto source can build `trace_processor_shell` for Android. Build a **release** ARM64 version on the laptop (use `arm` or `x64` for the phone's ABI) using the Perfetto build instructions. Building the executable uses laptop computation, but **running the executable and SQL on a trace happens on Android**.

```bash
# On the laptop: use a known version/commit of Perfetto.
git clone https://github.com/google/perfetto
cd perfetto
tools/install-build-deps --android
tools/gn args out/android
# Set target_os = "android", target_cpu = "arm64", is_debug = false
tools/ninja -C out/android trace_processor_shell

adb shell getprop ro.product.cpu.abi
adb push out/android/trace_processor_shell /data/local/tmp/trace_processor_shell
adb shell chmod 755 /data/local/tmp/trace_processor_shell
```

Save this query as `on_device/queries/cpu.sql`. `sched.dur` is measured in nanoseconds.

```sql
SELECT p.name AS process_name,
       SUM(s.dur) / 1e9 AS cpu_seconds
FROM sched AS s
JOIN thread AS t ON s.utid = t.utid
JOIN process AS p ON t.upid = p.upid
WHERE p.name IS NOT NULL
GROUP BY p.name
ORDER BY cpu_seconds DESC
LIMIT 20;
```

```bash
# SQL file and trace are already on the phone.
adb push on_device/queries/cpu.sql /data/local/tmp/cpu.sql
adb shell '/data/local/tmp/trace_processor_shell query -f /data/local/tmp/cpu.sql /data/misc/perfetto-traces/smoke.pftrace > /data/local/tmp/cpu.csv'
adb shell cat /data/local/tmp/cpu.csv
```

**The last command prints a CSV computed on Android.** The laptop merely displays/relays those bytes. Check the output against Perfetto UI on a separately retrieved copy of the same trace. Version-pin the Perfetto binary/query syntax and measure memory/time used by on-device queries. If the binary cannot run or parse a trace, identify the error and decide a fallback in the Week 1 checkpoint.

**Step D — Test memory diagnostics and record what is actually available.**

```bash
adb shell dumpsys meminfo PACKAGE_NAME
adb shell dumpsys batterystats --charged PACKAGE_NAME
```

These are **snapshots or accumulated statistics**, not guaranteed continuous per-task or exact-energy readings. Keep example outputs with the device model/Android version. If one command is unsupported or provides no useful app-specific result, record that fact and continue with the mandatory CPU path.

**Next trace config (Week 2–3):** Build a versioned `pbtxt` configuration with `linux.ftrace` (`sched/sched_switch`) and `linux.process_stats` for process memory sampling when supported. On stock Android 11, pipe a text config through standard input; directly loading a config from `/data/local/tmp` may be blocked by SELinux. Example: `cat configs/cpu_mem.pbtxt | adb shell perfetto --txt -c - -o /data/misc/perfetto-traces/run.pftrace`. See Perfetto Android guide, CPU scheduling and memory counters. Use only tested data sources.

**Feasibility is established once:** a non-root phone yields process-attributed CPU events; the **Android-built Trace Processor runs on that phone** and outputs a correct CPU summary; the bridge can relay the result to the APK (at minimum as text); and `dumpsys meminfo` yields a result or a documented limitation.

## 4. Six-week schedule

### Week 1 — Prove tracing and analysis run on the phone

**Build:** perform the trace smoke test; note Android version and CPU ABI. Cross-compile the official Android `trace_processor_shell` (release mode), push it with authorized ADB, and run the CPU SQL query against a trace stored on the phone. Save the trace, SQL, query output, commands, screenshot and one `dumpsys meminfo` sample. Use one reference phone as a fallback and scaffold an Android Compose project. Laptop Trace Processor is allowed for **checking correctness**, not as the intended runtime.

**Acceptance:** CPU time can be computed **on Android** for an unmodified app. Compare its output with a desktop Perfetto UI query and note query runtime, memory constraints and unsupported counters.

**Checkpoint 1 — end of Week 1: 1–2-page written feasibility report.** Present working trace and on-phone SQL evidence, the phone/ABI, commands and available metrics. If Android `trace_processor_shell` cannot run, include actual build/errors and a concrete reference-device or approved host-fallback plan.

### Week 2 — Wire up the APK and a command-only laptop bridge

**Build:** implement Kotlin Compose with target picker, Start/Stop, status, basic results; FastAPI routes `/health`, `/devices`, `/packages`, `/sessions` and `/sessions/{id}/results`. The laptop service uses wireless ADB for trace initiation, on-phone Trace Processor SQL execution, diagnostic requests and output relay. **It must not run the project’s primary trace analysis in Python.** The Android app parses returned small CSV tables, stores runs, calculates initial comparisons and shows a result. The backend owns trace execution while the frontend is backgrounded.

**Acceptance:** a user starts a run in the APK, switches to a target app, and returns to CPU results produced by Android. Start with fixed-duration runs; add early Stop after reliability is established. Preserve error/status information.

### Week 3 — Complete on-device performance measurements

**Build:** test `cpu_mem.pbtxt`; run on-device PerfettoSQL for CPU-seconds, per-process/per-thread counts, time-binned activity and RSS where supported. Request `dumpsys meminfo` snapshots through the ADB bridge for PSS if available, and label snapshots separately from time-series. Add Kotlin charts and local comparisons. Handle multi-process apps, PID changes, null/missing metrics, nanosecond units and query failures; cross-check at least one value with desktop Perfetto UI. **Optional on Android 12+:** turn on Perfetto FrameTimeline and test whether on-device SQL can identify janky frames for an unmodified application. Jank analysis must not block the primary CPU/memory demo.

**Checkpoint 2 — end of Week 3: 15-minute live demo/meeting.** Show APK Start → on-device Perfetto → **on-device Trace Processor SQL** → output relay → **local Android charts/analysis**. Demonstrate idle versus active runs on one app and a second app. Bring a one-page status note including the on-device analysis path, overhead and known limitations. Students should not proceed to optional advanced features before this works.

### Week 4 — Repeatable experiments and honest energy proxies

**Build:** run history and JSON/CSV export from the APK; fixed-duration experiments, baseline trials and labels for workload, cold/warm launch, screen state, charging, network, trace configuration and device model. Store compact summaries locally; raw traces can remain under shell-controlled device storage unless explicitly exported for debugging.

**Energy:** retrieve available `batterystats`/battery-counter results **generated on the phone**, then distinguish estimated cumulative UID statistics from device-wide counters. Analyze/plot only defensible comparisons locally in the APK; exact per-app joules are not required. Include a clear "unsupported / coarse estimate" state.

**Acceptance:** at least three repeated runs for two workloads; exportable histories and explicit missing-metric indicators. Where compatible, include one standardized benchmark: Geekbench 7 CPU on Android 12+, or an appropriate 3DMark graphics workload. Save the benchmark version, score, and device conditions. The benchmark score is **not** ground truth for Perfetto's CPU/GPU counters.

### Week 5 — Infer behavior locally from resource patterns

**Build:** choose two or three known activities such as idle, page load, scrolling or playback. Borrow the paper's contrasting activity types (short CPU bursts, interactive scrolling, sustained media and graphics) and choose 2–3 representative activities. Collect 3–5 repetitions per activity with fixed operations and comparable device conditions. In Kotlin, compute features from phone-generated CPU/memory summaries—intensity, activity bursts, process/thread counts or memory change—and implement a basic rule-based classifier/similarity method. Keep some trials held out when developing rules. ML inference is optional; a thoughtful simple model is sufficient.

**Research requirement:** label every result as **Observed signal → Inferred behavior → Ground truth → Validation → Alternative explanations**. Include at least one ambiguous/failed inference. Never claim that a CPU spike uniquely proves a user action.

**Checkpoint 3 — end of Week 5: up to 2-page written report** (or a short meeting if arranged). Show plots from the APK, the workload, one defensible inference and one ambiguous case, and a quantitative or example-based ground-truth comparison.

### Week 6 — Validation and final handoff

**Build:** harden Android UI, backend command relay, API errors, on-device query scripts, chart/inference tests, local export, setup documentation and sanitized examples. Pin Trace Processor version and provide a reproducible Android build/deployment script. Distinguish **Perfetto on-device collection**, **Android shell SQL analysis**, **APK feature/inference analysis**, and **laptop ADB transport** in the system diagram.

**Evaluation:** compare at least two app categories and preferably two phone models, emphasizing within-device differences. Measure tracing overhead and additional on-device analysis time/RAM/CPU; process recorded traces **after** the benchmark where feasible so the analysis itself does not distort the workload. Validate phone-computed results with desktop Perfetto UI and available independent diagnostics. Use Geekbench 7 CPU and/or compatible 3DMark tests as optional external performance benchmarks; compare unprofiled and profiled runs, but never treat score changes as direct validation of Perfetto's per-process CPU/GPU counters. A target-alone versus target-plus-controlled-background-load experiment is a useful optional interference test.

**Final submission:** Android APK, thin laptop command bridge, build instructions and pinned Android Trace Processor, Perfetto configs and SQL, reproducible trace/metric fixtures, exported experiments, 3–5-page report, and 5-minute demonstration. Include both the strongest behavioral inference and an important ambiguous result.

### Evaluation playbook adapted from SERENO (OSDI 2026)

**Paper:** Tong Xin et al., *Inference in the Shadows: Taming Memory Bandwidth Contention in Mobile LLM Inference with SERENO*, OSDI 2026, especially §3.1–3.2 and §7.1–7.5. Paper PDF.

**Directly borrowed methodology:** Perfetto FrameTimeline jank and slow-rendering metrics; Geekbench 6 and 3DMark scores as external measures of peak system performance; standardized, repeated activities across Tools/Social/Media/Gaming; baseline-normalized results; and explicit overhead evaluation. The authors test 30 app workloads individually with background inference, and summarize 15 runs after excluding two extreme values at each end. **Project C adapts this protocol; it does not reproduce SERENO's NPU/LLM framework or large-scale evaluation.**

**Suggested compact workload suite:**

- **Interactive/bursty:** browser launch, webpage loading and a fixed scroll sequence.
- **Sustained media:** play a fixed video or repeat a short browsing/media sequence.
- **CPU computation:** Geekbench **7** CPU on a compatible Android 12+ phone; the paper uses **Geekbench 6**. Record version and do not compare scores across major versions.
- **GPU graphics:** a compatible 3DMark workload (e.g. Wild Life); sustained stress mode only if time and thermal stability permit.

**Evaluation questions:** (1) **Measurement validity:** does the on-phone SQL analysis match desktop Perfetto on the same trace, and what independent measurements help corroborate it? (2) **Behavioral inference:** do CPU/memory/rendering patterns distinguish known activities on held-out runs? (3) **Perturbation:** how much do collection and processing change workload time, benchmark scores, CPU/RAM use and jank? Report direct measurements separately from interpretation.

**Two separate controlled comparisons:**

- **Profiler overhead:** run one standardized task without a Perfetto trace and with tracing enabled, at comparable temperatures/battery/screen conditions. Use benchmark score or elapsed time as an outside outcome; **defer Trace Processor queries until after each timed workload** so that query overhead is measured separately.
- **Optional contention study:** compare target-app behavior alone with the same target plus a controlled background workload, while tracing both. This borrows SERENO's foreground/background structure but does not require an LLM. Avoid claiming a specific bandwidth bottleneck from CPU activity alone.

**FrameTimeline extension, Android 12+ only:** Add the following source to an already tested Perfetto configuration and query `actual_frame_timeline_slice` using Trace Processor **on the phone**. The process, layer, present type and jank type permit analysis of observed rendering stutters without modifying the app. Validate counts by layer/process in Perfetto UI before computing jank percentages: a process may have multiple surfaces; don't conflate display frames and application frames or count repeated layer entries twice. Android 11 does not support FrameTimeline, and some SurfaceView rendering paths have incomplete coverage. Official FrameTimeline guide.

```protobuf
data_sources {
  config {
    name: "android.surfaceflinger.frametimeline"
  }
}
```

**Course-scale protocol:** approximately 3–5 paired runs per condition; same phone, version, fixed action sequence, thermal/charging/network conditions, and task outcome; report median/range and useful normalized ratios (e.g. benchmark score with tracing ÷ score without tracing). This is less rigorous than the paper's 15-run protocol but achievable in six weeks.

**Do not require the paper's hardware attribution tools:** SERENO uses `simpleperf` and Qualcomm Snapdragon Profiler to investigate cache stalls and memory bandwidth. Access to those hardware counters for arbitrary commercial apps varies by SoC and privileges. The students should **not** be required to expose exact DRAM bandwidth, NPU utilization, or proprietary per-app GPU counters on stock phones. The paper's memory-contention diagnosis is not evidence that simple CPU utilization alone reveals memory bandwidth.

---

## 5. Data contract and acceptance tests

A run stores on-device measurements and a reproducible summary, with clear provenance for each metric. A laptop copy of a raw trace is optional for debugging, not necessary for the normal analysis path. Proposed minimal schema:

```json
{
  "run_id": "uuid",
  "device": {"model": "...", "android_version": "..."},
  "target_package": "com.example.app",
  "task_label": "load-page",
  "trace_config_version": "v1",
  "status": "ready",
  "analysis_location": "android_shell_trace_processor_and_apk",
  "trace_processor_version": "pinned-commit",
  "duration_s": 30.0,
  "measurements": {
    "cpu_seconds": 2.3,
    "rss_peak_kb": null,
    "pss_before_kb": null,
    "pss_after_kb": null,
    "battery_metric": null
  },
  "available_metrics": ["cpu_seconds"],
  "unsupported_or_missing": ["rss_peak_kb", "battery_metric"],
  "ground_truth_activity": "opened page and scrolled",
  "inference": {"label": "active/loading", "evidence": "CPU activity increased", "confidence_note": "tentative"},
  "artifacts": ["on-device trace.pftrace", "on-device cpu.csv", "local APK export.json"]
}
```

**Minimum acceptance tests:**

- **T1:** no root, privileged APK or target modification; ADB-authorized Perfetto trace collection works.
- **T2:** Android-built `trace_processor_shell` parses a .pftrace **on the phone**, with CPU results validated against desktop Perfetto UI.
- **T3:** Python bridge issues ADB commands/relays results but does **not** run primary trace SQL; APK processes summaries locally.
- **T4:** APK starts a session, is backgrounded while target runs, and displays results when restored.
- **T5:** missing battery/memory counters display "unsupported" with provenance, never fabricated zeros.
- **T6:** three repeated trials include baseline/active comparisons, tracing overhead and on-device analysis overhead.
- **T7:** app-local behavior inference is checked against held-out known activities with an ambiguous/failed case.

## 6. Known risks and practical fallbacks

- **Android Trace Processor binary fails:** verify ABI with `adb shell getprop ro.product.cpu.abi`, use the documented Perfetto Android build in release mode, run the executable's help command first, then test a tiny trace. Try a reference phone. If still blocked, document the exact error and consult the mentor before using laptop-side analysis as an explicit fallback.
- **On-phone analysis is too expensive:** restrict trace length to 15–30 seconds while establishing a baseline, collect only the necessary data sources and query fewer columns/time bins. Process traces after the target workload, not concurrently, where feasible. Measure elapsed time and memory.
- **JNI/native embedding is difficult:** the proven baseline is still on-device SQL using a shell-run binary. Embedding C++ Trace Processor directly in the APK is an optional advanced path, not required for success.
- **Transport path misunderstood:** the laptop handles ADB authority, commands and data relay. Some results pass through it, but it must not be the primary computation engine. Ensure raw traces are not uploaded to cloud services.
- **Wi-Fi pairing/API unreachable:** verify ADB first; verify phone and laptop can reach the laptop's LAN IP (guest Wi-Fi/client isolation can block this). During development, use a phone hotspot or trusted network. Keep backend CLI working independently of the APK. For Android 17/target SDK 37+, check current local-network permission guidance.
- **Perfetto data source unavailable:** keep the minimal scheduler trace; disable unsupported optional events and record availability by phone. Maintain a known-good reference trace for backend/SQL development; don't claim that it validates collection on every BYOD phone.
- **Target has many processes:** measure each, show aggregation definition, and include child/secondary processes only when correctly associated; distinguish target UID processes from unrelated system work.
- **Trace Stop/finalization races:** start with fixed-length sessions; for interactive Stop use Perfetto's background tracing guidance and wait until file writing finishes before pulling it.
- **Memory disagreement:** RSS and PSS are different definitions and often sampled at different times. Do not compare them as though they are the same measurement. Perfetto memory and Android meminfo.
- **Battery readings are noisy:** label whole-device vs approximate UID data; prefer unplugged repeated tests and do not claim app-level energy accuracy without suitable instrumentation. Missing battery counters do not block completion.
- **Profiler changes app behavior:** avoid constant dashboard polling during workloads; quantify trace-on/off overhead and use stable screen/network conditions.
- **Inference overfitting:** keep training and held-out repetitions distinct; do not state that a measured CPU spike proves a specific app action.
- **Privacy:** do not collect personal content, passwords, message bodies, or raw data from unrelated apps for submission. Treat full system traces as potentially sensitive; store locally and share only minimal sanitized fixtures. Ask permission before profiling shared devices.

## 7. Coding agents: recommended workflow

Use coding agents for Android native build scripts, validated PerfettoSQL, Kotlin parsing/plots/inference, FastAPI ADB orchestration and tests. **Every generated query and device command must be tested on an actual stock Android phone.** Desktop Python can serve as a correctness oracle, but is not the intended runtime analysis layer.

Recommended sequence: (1) collect smoke trace; (2) build and run Trace Processor on Android; (3) complete command relay and APK UI; (4) compute on-phone SQL, then parse and analyze summaries in Kotlin; (5) repeated experiments and battery proxies; (6) held-out behavioral validation. Keep a working end-to-end demonstration each week.

## 8. Reference links (source-derived vs. implementation guidance)

**Source scope:** Google Doc — Project C; includes general profiling, Android frontend/laptop backend, behavioral exploration, reference phones, and optional Geekbench 6/3DMark entries.

**Official technical references:** Wireless ADB · Perfetto Android tracing · Perfetto CLI · CPU scheduling · Process memory · Build Trace Processor for Android · C++ Trace Processor · Trace Processor CLI · PerfettoSQL · Android dumpsys · Battery counters · Background trace completion · Network security configuration · Local-network access.

**Implementation choices introduced by this roadmap:** Android-shell PerfettoSQL analysis, Kotlin feature/inference processing, thin Python ADB bridge, endpoint names, milestones and fallbacks.