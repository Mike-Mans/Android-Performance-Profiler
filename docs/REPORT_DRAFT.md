# What can resource usage alone tell us about an Android app's behavior?

CS 211 Project C: General-Purpose Android Performance Profiler — final report (DRAFT)

Team: TODO names. Device: Google Pixel 9a, Android 16 (SDK 36), arm64.

> Draft status: sections marked **TODO** still need measurements (overhead, Perfetto UI
> cross-check) or team input.

## 1. Question

We built a profiler for unmodified apps on a stock, non-rooted phone and asked how much
of an app's behavior can be inferred from system-level resource measurements alone.
Throughout, we separate **direct observations** (measured by the OS or Perfetto) from
**inferences** (claims about what the user or app was doing), and test every inference
against recordings whose activity is known.

## 2. System

See `docs/arch/ARCHITECTURE.md` for the diagram. In short: the APK is the user interface,
analysis engine and permanent store; a thin laptop bridge uses wireless ADB only to start
Perfetto and to run our SQL with a pinned `trace_processor_shell` **on the phone**. The
trace never leaves the phone; the bridge relays small CSVs unchanged. The APK computes
features, infers the activity, draws charts, keeps the run history (SQLite) and exports
runs as JSON (`schema/run.schema.json`) or CSV.

Every measurement is either a value or null with a recorded reason (e.g. "phone was
charging"); no stand-in zeros.

## 3. What is measured directly

| Signal | Source | Scope | Availability |
|---|---|---|---|
| CPU time, 250 ms and 1 s bins | ftrace scheduling | target processes; system services; device | all phones |
| Process starts (cold start) | ftrace task events | target | all phones |
| RSS | `linux.process_stats` | target main process | all phones |
| PSS | `dumpsys meminfo` every 5 s | target main process | all phones |
| Screen updates, app frames, jank | FrameTimeline | device; target | Android 12+ |
| Battery charge, current, voltage | `android.power` | device | most phones |
| Power rails (CPU clusters, GPU, display, Wi-Fi, UFS, modem) | `android.power` rails | device, per subsystem | **OEM-specific** (Pixel) |
| Per-app energy estimate | `batterystats` power model | target UID | all phones; a model, not a measurement |
| Disk bytes, IO wait, network bytes per UID | `sys_stats`, `sched_blocked_reason`, `network_packets` | device; target | network Android 14+; received bytes per app in section 8 |

**Design rule for features.** We use only (1) device-wide or system-service signals and
(2) OS-measured totals of the target's processes. We discarded (3) app-internal details
such as thread names (Chrome's `NetworkService` thread separated page load well, but
exists only in Chromium-based apps) and thread or layer counts, which depend on how an
app is built. Likewise we count **screen updates** (surfaceflinger) rather than the app's
own frames: Chrome draws two layers, so it reports 120 frames/s while the screen shows 60.

## 4. Behavior inference

### 4.1 Workloads and protocol

Four activities in Chrome, 60 s each, ≥ 3 repetitions, phone unplugged, Wi-Fi, same
trace config (sha256 `234bf9f2ff96…`), recorded 2026-12-04:

| Label | Protocol |
|---|---|
| Idle | static Project Gutenberg page, untouched (4 runs) |
| Page load | xkcd, tap "Next" every 10 s (3 runs) |
| Scroll | long Gutenberg page, one swipe up every 2 s (3 runs) |
| Playback | a video in Chrome, started at ~5 s, playing to the end (3 runs). TODO: name the video/site |

The label is chosen in the APK before recording and is the ground truth. Features use the
middle of each recording (5 s trimmed at each end, where we switch apps).

### 4.2 Features (median, [min–max])

| Feature (scope) | Idle | Page load | Scroll | Playback |
|---|---|---|---|---|
| Screen updates /s (device) | 0.0 [0–0] | 8.0 [6.0–8.2] | 54.2 [47.3–56.0] | 59.9 [59.8–59.9] |
| Media decoder CPU, cores (system) | 0 | 0 | 0 | 0.213 [0.212–0.213] |
| Target CPU, cores (app) | 0.095 [0.090–0.105] | 0.291 [0.235–0.320] | 0.497 [0.486–0.522] | 1.014 [1.013–1.022] |
| Target CPU burstiness, CV (app) | 1.89 [1.74–1.91] | 1.22 [1.09–1.23] | 0.40 [0.40–0.53] | 0.19 [0.18–0.20] |

### 4.3 Classifier and validation

The APK (`Behavior.kt`) runs four independent detectors, one per activity, and reports
every one that fires, so mixed use can be named (rules in `docs/arch/ARCHITECTURE.md`). They combine
screen updates, CPU, memory changes, battery power, Pixel power rails and the batterystats
video estimate.

| Set | Runs | Correct |
|---|---|---|
| Runs used to choose the thresholds | 13 | 13 (not a test) |
| Out-of-protocol idle (animated Wikipedia page), not used | 3 | 0 named; all "none of the four" |
| Held out, recorded 2026-12-07 (section 8) | 6 | 3 exactly |

For comparison, an earlier three-feature rule (screen updates, media decoder CPU, app CPU)
set its thresholds on the first two runs of each activity and got 8/8 training and 5/5
held-out runs (`scripts/derive_rules.py`), but named all 3 animated-page runs Scroll.

The APK shows every run as *observed → inferred → ground truth → validation →
alternative explanations*, and the History screen summarizes agreement per label.

### 4.4 Strongest inference

- **Observed:** the video decoder and audio rails drew power and batterystats charged video
  energy to the app.
- **Inferred:** video playback.
- **Ground truth:** Playback, 3/3 (runs also used to choose the thresholds).
- **Alternative explanations:** rails are device-wide, so another app's video or sound
  counts too; phones without these rails cannot make this inference.

### 4.5 Ambiguous / failed inference

- **Observed:** screen updated ~45 times/s with nobody touching the phone; the page
  (mobile Wikipedia) kept animating.
- **Inferred:** none of the four activities.
- **Ground truth:** Idle (no input).
- **Validation:** 0/3. The earlier rule called these Scroll; the added memory and power
  checks reject Scroll but cannot recover "idle".
- **Lesson:** resource usage shows *that* the screen changes, not *why*.

### 4.6 Signals that did not help

- **Uninterruptible sleep (D state) as IO wait:** device-wide D time was dominated by the
  display controller and GPU driver threads waiting for vsync, i.e. it repeated the frame
  rate. Without `sched_blocked_reason` it cannot be read as IO; we added that event.
- **2 s / 10 s rhythm** of the manual protocol: almost no signal in autocorrelation;
  human timing is too irregular.
- **Thread counts, RSS change:** small differences, noisy with 3–4 runs.

## 5. Energy

| Per minute of recording | Idle | Page load | Scroll | Playback |
|---|---|---|---|---|
| Device charge used, mAh/min (measured) | 4.6 | 4.6 | 8.9 | 6.8 |
| Target app estimate, mAh per run (batterystats model) | 1.9 | 2.3 | 2.7 | 4.4 |
| Display rail, mW (Pixel only) | 391 | 352 | 395 | 213 |

The per-app model ranks the activities by CPU work (playback highest), while the measured
device charge ranks Scroll highest: the video was darker than a white text page, so the
display used about half the power during playback. Device-wide energy mixes in the screen
content and other apps, and the battery charge counter is coarse: on this phone it moves
in steps of 2.5 mAh, so a 60 s run sees only 2–4 steps (5.0–10.0 mAh) and the per-minute
values above carry roughly ±2.5 mAh of quantization. We report the measured device
value and the modelled app value separately and do not treat either as the app's true
energy.

## 6. Overhead (TODO)

Plan: run one fixed task with and without tracing at comparable battery and temperature
(TODO: task, e.g. Geekbench CPU or a timed page load), 3 runs each; queries run only after
each timed workload. Report task time/score, plus analysis time, RAM and CPU of
`trace_processor_shell` on the phone.

## 7. Measurement validity (TODO)

Open one trace in the desktop Perfetto UI and compare target CPU time, process count and
frame counts with the phone-computed values.

## 8. Held-out runs and other apps

Recorded 2026-12-07, after the thresholds were fixed; none was changed afterwards. Labels
can combine activities; "page load" means the user opens or sends something and waits.

| App and use | Label | Detected | App received (MB) |
|---|---|---|---|
| Chrome, static page | Idle | none of the four | 0.04 |
| Chrome, scrolling | Scroll | Page load + Scroll | 0.04 |
| Chrome, xkcd "Next" | Page load | Page load | 1.0 |
| Chrome, video | Playback | Playback | 3.6 |
| Instagram feed | Page load + Scroll + Playback | all three | 17.9 |
| Google Maps, panning | Scroll | Page load + Scroll | 10.3 |

| Activity | Found when present | False alarm when absent |
|---|---|---|
| Scroll | 3 / 3 | 0 / 3 |
| Playback | 2 / 2 | 0 / 4 |
| Page load | 2 / 2 | 2 / 4 |
| Idle | 0 / 1 | 0 / 5 |

- **Page load is the weakest detector.** It relies on memory churn, which scrolling a long
  page or panning a map also causes.
- **Idle missed narrowly:** device CPU was 1.17 cores against a threshold of 1.15; every
  other idle check passed.
- **Instagram playback passed only through the audio rail** (20.8 mW); the video decoder
  rail (18.3 mW) was below its threshold, so a muted feed would probably be missed.
- **The app on screen may not be the process doing the work.** A run targeting the Gemini
  app (`com.google.android.apps.bard`) saw 0.02 cores and no network traffic; the
  conversation ran in `com.google.android.googlequicksearchbox:search`. That run is
  excluded from the tables above.
- One run per condition: these results show failure modes, not rates.

## 9. Limitations

- One phone model; 13 Chrome protocol runs, 3 out-of-protocol runs and 6 held-out runs; thresholds
  were chosen on all 13 and will not transfer unchanged to other phones or apps.
- Frame data needs Android 12+, and the Playback and Scroll detectors need Pixel power rails.
- The protocol is manual (human timing); the target is foregrounded by hand.
- Profiling has an observer effect: the bridge's `dumpsys meminfo` every 5 s shows up as
  CPU spikes in the target.
- Power rails exist only on some phones (Pixel); batterystats is a model.

## 10. Contributions (TODO)

## References

- T. Xin et al., *Inference in the Shadows: Taming Memory Bandwidth Contention in Mobile
  LLM Inference with SERENO*, OSDI 2026 (workload and FrameTimeline methodology).
- Perfetto documentation and Trace Processor, revision `936f1383538f2858707a1c35faff6c6809f68503`.
