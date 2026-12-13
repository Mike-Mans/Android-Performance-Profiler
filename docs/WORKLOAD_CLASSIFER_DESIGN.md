# Workload detectors (whole run)

Implemented in `app/src/main/java/com/example/profiler/Behavior.kt` (`computeFeatures`, `classify`) and mirrored in `scripts/check_detectors.py`; keep the three in step.

Output bits: `[idle, page_load, scroll, playback]`. The detectors are independent, so more than one can fire (n-hot). The bin tables (`activity_bins`, `frames`, `rss`) use the run minus `TRIM_NS` = 5 s at each end. The battery summary rows, batterystats and the meminfo PSS samples cover the whole run. The thresholds are the constants at the top of `Behavior.kt`, set at the midpoints between classes in the 13 Chrome runs of 2026-12-04 (Pixel 9a). The ranges in brackets are the gap each one splits.

**Missing data.** Every check returns yes, no or *unavailable*, and nothing missing is treated as 0. Checks combine with three-valued logic: a decisive answer wins over missing data. In an AND, any *no* gives 0, otherwise any *unavailable* gives *unknown*. In an OR, any *yes* gives 1, otherwise any *unavailable* gives *unknown*. A detector that ends *unknown* is shown as undecided ("+ ?" or "Uncertain" in the app), never as 0. For readability, the trees below show only the yes/no paths.

**Shared preconditions.**
- **Power rails, battery power and the batterystats estimate** are unavailable if the phone was charging (or its charging state is unknown) per `dumpsys battery` before and after, or if the counter was not recorded. Rails exist only on some phones (Pixel).
- **Frame data** needs SDK ≥ 31 (`MIN_FRAME_SDK`) and a `frames` table without an error. With no frames on Android 12+, the screen rate is a real 0.
- **No 250 ms CPU data**, or nothing left after trimming, means no inference at all.

## Playback

`playback = video AND (videoDecoder OR audioDsp)`

```mermaid
flowchart TD
    P1["High level: Did Android's per-app battery estimate assign any video power to the target app?<br/>Low level: parseAppEstimate(batterystats stdout, uid).components[video] in mAh, 0 if the UID is listed without a video component; check above 0 (0 in every non-playback run, 0.42–0.46 in playback)"]
    P2["High level: Was the hardware video decoder drawing power?<br/>Low level: power.rails.multimedia: multimediaMw = delta (mJ) / ((last_offset_ns − first_offset_ns) / 1e9); check ≥ MULTIMEDIA_MW_PLAYBACK (29: scroll max 22, playback min 36)"]
    P3["High level: Was the audio DSP drawing power (sound with the video)?<br/>Low level: power.rails.aoc.logic: aocMw computed as above; check ≥ AOC_MW_PLAYBACK (16.5: others max 8.1, playback min 24.8)"]
    P0(["playback = 0"])
    P1Y(["playback = 1"])
    P1 -->|no| P0
    P1 -->|yes| P2
    P2 -->|yes| P1Y
    P2 -->|no| P3
    P3 -->|yes| P1Y
    P3 -->|no| P0
```

## Scroll

`scroll = screen AND gpu AND memoryGrowth`

```mermaid
flowchart TD
    S1["High level: Was the screen redrawing continuously?<br/>Low level: screenFps = sum of frames.display_frames over trimmed bins / trimmed seconds; check ≥ SCREEN_FPS_SCROLL (27.7)"]
    S2["High level: Was the GPU drawing, not just a video overlay? (playback alone keeps 60 fps with a cold GPU)<br/>Low level: power.rails.gpu: gpuMw computed as in Playback; check ≥ GPU_MW_SCROLL (15: playback max 7.2, scroll min 23.2)"]
    S3["High level: Did the app's memory grow as new content came into view?<br/>Low level: totalRss(t) = sum of rss.rss_bytes over target processes at each trimmed offset_ns, MiB; rssGrowth = totalRss(last) − totalRss(first), needs ≥ 2 samples; check ≥ RSS_GROWTH_SCROLL_MIB (25: idle and playback max 1.4, scroll min 116)"]
    S0(["scroll = 0"])
    S1Y(["scroll = 1"])
    S1 -->|no| S0
    S1 -->|yes| S2
    S2 -->|no| S0
    S2 -->|yes| S3
    S3 -->|no| S0
    S3 -->|yes| S1Y
```

## Page load

`page_load = screen AND memoryChurn`

```mermaid
flowchart TD
    L1["High level: Did anything redraw?<br/>Low level: screenFps as in Scroll; check ≥ SCREEN_FPS_PAGE_LOAD (3.0)"]
    L2["High level: Did memory churn with each load (allocate the new page, free the old one), more than scrolling alone causes?<br/>Low level: rssStepSd = population stdev of consecutive differences of totalRss(t) (≈1 s apart), MiB; check ≥ RSS_STEP_SD_LOAD_MIB (22.7: scroll max 21.9, page_load min 23.4)"]
    L0(["page_load = 0"])
    L1Y(["page_load = 1"])
    L1 -->|no| L0
    L1 -->|yes| L2
    L2 -->|no| L0
    L2 -->|yes| L1Y
```

## Idle

`idle = NOT(page_load OR scroll OR playback) AND appCpu AND deviceCpu AND screen AND power AND memoryFlat`

```mermaid
flowchart TD
    I1["High level: Did no other activity fire?<br/>Low level: page_load, scroll and playback are all 0 (unknown if none fired but one is unknown)"]
    I2["High level: Was the target nearly quiet?<br/>Low level: targetCpuCores = mean of activity_bins.target_cpu_ns over trimmed bins / BIN_NS; check below TARGET_CORES_IDLE (0.170)"]
    I3["High level: Was the whole phone nearly quiet?<br/>Low level: deviceCpuCores = mean of activity_bins.device_cpu_ns over trimmed bins / BIN_NS; check below DEVICE_CORES_IDLE (1.15: idle max 1.04, page_load min 1.27)"]
    I4["High level: Was the screen static?<br/>Low level: screenFps as in Scroll; check below SCREEN_FPS_PAGE_LOAD (3.0)"]
    I5["High level: Was the phone drawing only baseline battery power?<br/>Low level: battery row batt.power_mw, mean_value; check below POWER_MW_IDLE (1560: idle max 1480, page_load min 1640)"]
    I6["High level: Was the app's memory flat?<br/>Low level: totalPss(sample) = sum of per-process PSS from each dumpsys meminfo sample / 1024, MiB; pssRange = max − min, needs ≥ 2 samples; check below PSS_RANGE_IDLE_MIB (134: idle max 124, others min 145)"]
    I0(["idle = 0"])
    IU(["idle = 0 (output 0000: an activity none of the four covers)"])
    I1Y(["idle = 1"])
    I1 -->|no| I0
    I1 -->|yes| I2
    I2 -->|no| IU
    I2 -->|yes| I3
    I3 -->|no| IU
    I3 -->|yes| I4
    I4 -->|no| IU
    I4 -->|yes| I5
    I5 -->|no| IU
    I5 -->|yes| I6
    I6 -->|no| IU
    I6 -->|yes| I1Y
```

## Considered, not implemented

- **Page load from network bursts** (count separate bursts of target receive bytes in `network_bins`, Android 14+). This was dropped because the burst thresholds were never fixed, and scrolling a cached page receives almost nothing anyway. `network_bins` is still recorded and charted.
- **No-frames fallback through compositor CPU** (`activity_bins.display_cpu_ns`) for Scroll and Idle on Android < 12. Without frame data, those checks are *unavailable* instead.
