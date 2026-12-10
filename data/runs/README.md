# Recorded runs behind the classification results

APK exports with raw data, format in `schema/run.schema.json`. Pixel 9a, Android 16.

| File | Runs | Used for |
|---|---|---|
| `chrome-calibration-13-runs.json` | 13 Chrome runs, 2026-12-04 | choosing the detector thresholds |
| `heldout-6-runs.json` | Chrome (4), Instagram, Google Maps, 2026-12-07 | held-out evaluation |

A seventh run of 2026-12-07 is left out: it targeted the Gemini app, but the work ran in
another process.

Sanitized for publication: the database list in `dumpsys meminfo` (it contains account
e-mail addresses) is removed, `batterystats` is cut to its "Estimated power use" section,
and the phone's serial number is replaced. The values the detectors read are unchanged.

```bash
python3 scripts/check_detectors.py data/runs/chrome-calibration-13-runs.json
```
