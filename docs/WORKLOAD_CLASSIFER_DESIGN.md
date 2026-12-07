# Workload detectors (whole run)

Output bits: `[idle, page_load, scroll, playback]`. Bin tables (activity_bins, frames, network_bins, rss) use the run minus TRIM_NS = 5 s at each end; battery summary rows, batterystats and PssSeries cover the whole run. Values marked ≈ are midpoints from the 2026-12-04 Chrome runs; recompute with scripts/derive_rules.py.

## Playback

```mermaid
flowchart TD
    P1["High level: High level: Did Android's per-app battery estimate assign any video power to target app?<br/>Low level: parseAppEstimate(battery.snapshots.batterystats.stdout, uid).components[video] in mAh; check above 0 (0 in every non-playback run, 0.42–0.46 in playback)"]
    P2["High level: Was the hardware video decoder drawing power?<br/>Low level: battery row power.rails.multimedia: multimediaMw = delta / 1000 / ((last_offset_ns − first_offset_ns) / 1e9); check ≥ MULTIMEDIA_MW_PLAYBACK (≈29: scroll max 22, playback min 36)"]
    P3["High level: Was the audio DSP drawing power (sound with the video)?<br/>Low level: battery row power.rails.aoc.logic: aocMw = delta / 1000 / ((last_offset_ns − first_offset_ns) / 1e9); check ≥ AOC_MW_PLAYBACK (≈16.5: others max 8.1, playback min 24.8)"]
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

```mermaid
flowchart TD
    S1["High level: Is frame data available?<br/>Low level: device sdk ≥ MIN_FRAME_SDK (31) and the frames table has no error"]
    S2["High level: Was the screen redrawing continuously?<br/>Low level: screenFps = sum of frames.display_frames / trimmed seconds; check ≥ SCREEN_FPS_SCROLL (27.7)"]
    S3["High level: No-frames fallback: was the compositor busy?<br/>Low level: displayCores = mean of activity_bins.display_cpu_ns / BIN_NS; check ≥ DISPLAY_CORES_SCROLL (≈0.18: page_load max 0.075, scroll min 0.29)"]
    S4["High level: Was the GPU drawing, not just a video overlay? (playback alone keeps 60 fps with a cold GPU)<br/>Low level: battery row power.rails.gpu: gpuMw = delta / 1000 / ((last_offset_ns − first_offset_ns) / 1e9); check ≥ GPU_MW_SCROLL (≈15: playback max 7.2, scroll min 23.2)"]
    S5["High level: Did the app's memory grow as new content came into view?<br/>Low level: totalRss(t) = sum of rss.rss_bytes over target processes at each offset_ns, MiB; rssGrowth = totalRss(last) − totalRss(first); check ≥ RSS_GROWTH_CONTENT (≈25 MiB: idle and playback max 1.4, scroll min 116)"]
    S0(["scroll = 0"])
    S1Y(["scroll = 1"])
    S1 -->|yes| S2
    S1 -->|no| S3
    S2 -->|no| S0
    S3 -->|no| S0
    S2 -->|yes| S4
    S3 -->|yes| S4
    S4 -->|no| S0
    S4 -->|yes| S5
    S5 -->|no| S0
    S5 -->|yes| S1Y
```

## Page load

```mermaid
flowchart TD
    L1["High level: Is network data available?<br/>Low level: device sdk ≥ 34 (android.network_packets) and the network_bins table has no error"]
    L2["High level: Did the app fetch data repeatedly, one burst per page?<br/>Low level: rxBursts = number of separate runs of consecutive network_bins rows with target_rx_bytes ≥ RX_BURST_BYTES (TBD); check rxBursts ≥ MIN_PAGE_LOADS (TBD, about trimmed seconds / 3.5 / 2)"]
    L3["High level: Did memory churn with each load (allocate new page, free old)?<br/>Low level: rssStepSd = population stdev of consecutive differences of totalRss(t) (≈1 s apart), MiB; check ≥ RSS_STEP_SD_LOAD (≈17: playback max 11.1, page_load min 23.4)"]
    L4["High level: No-network fallback: did anything redraw?<br/>Low level: screenFps = sum of frames.display_frames / trimmed seconds; check ≥ SCREEN_FPS_PAGE_LOAD (3.0)"]
    L5["High level: No-network fallback: was memory churn higher than scrolling alone causes?<br/>Low level: rssStepSd as above; check ≥ RSS_STEP_SD_LOAD_NO_NET (≈22.7: scroll max 21.9, page_load min 23.4)"]
    L0(["page_load = 0"])
    L1Y(["page_load = 1"])
    L1 -->|yes| L2
    L1 -->|no| L4
    L2 -->|no| L0
    L2 -->|yes| L3
    L3 -->|no| L0
    L3 -->|yes| L1Y
    L4 -->|no| L0
    L4 -->|yes| L5
    L5 -->|no| L0
    L5 -->|yes| L1Y
```

## Idle

```mermaid
flowchart TD
    I1["High level: Did no other activity fire?<br/>Low level: page_load = 0 and scroll = 0 and playback = 0"]
    I2["High level: Was the target nearly quiet?<br/>Low level: targetCpuCores = mean of activity_bins.target_cpu_ns / BIN_NS; check below TARGET_CORES_IDLE (0.170)"]
    I3["High level: Was the whole phone nearly quiet?<br/>Low level: deviceCores = mean of activity_bins.device_cpu_ns / BIN_NS; check below DEVICE_CORES_IDLE (≈1.15: idle max 1.04, page_load min 1.27)"]
    I4["High level: Was the screen static?<br/>Low level: screenFps = sum of frames.display_frames / trimmed seconds; check below SCREEN_FPS_PAGE_LOAD (3.0); without frame data, displayCores below DISPLAY_CORES_IDLE (≈0.04: idle max 0.021, page_load min 0.062)"]
    I5["High level: Was the phone drawing baseline battery power?<br/>Low level: battery row batt.power_mw, mean_value; check below POWER_MW_IDLE (≈1560: idle max 1480, page_load min 1640)"]
    I6["High level: Was the app's memory flat?<br/>Low level: totalPss(sample) = sum of ProcessPss.pssKib / 1024 over PssSeries samples in the run, MiB; pssRange = max − min; check below PSS_RANGE_IDLE (≈134: idle max 124, others min 145)"]
    I0(["idle = 0"])
    IU(["idle = 0 (output 0000: activity none of the four covers)"])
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
