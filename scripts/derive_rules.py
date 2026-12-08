#!/usr/bin/env python3
"""Derive the behavior-rule thresholds from training runs and test them on held-out runs.

Usage: python3 scripts/derive_rules.py EXPORT.json [EXTRA.json ...]

EXPORT.json is an APK export with raw data. For each (package, workload), the first
TRAIN_PER_WORKLOAD runs by start time are training runs, the rest are held out. Each
threshold is the midpoint between the neighbouring workloads' training ranges. EXTRA
files are scored with the same thresholds but never used for training (e.g. runs that
broke the protocol). This is the earlier baseline; the APK now uses the detectors in check_detectors.py.
Standard library only.
"""
import csv
import io
import json
import statistics
import sys

BIN_NS = 250_000_000
TRIM_NS = 5_000_000_000
TRAIN_PER_WORKLOAD = 2
MIN_FRAME_SDK = 31


def table(results, name):
    text = (results or {}).get(name)
    return list(csv.DictReader(io.StringIO(text))) if text else []


def number(value):
    try:
        return float(value)
    except (TypeError, ValueError):
        return 0.0


def features(run):
    results = run["raw"]["results"]
    span = run["measurements"]["trace_span_ns"]
    activity = table(results, "activity_bins")
    frames = {row["start_ns"]: row for row in table(results, "frames")}
    window = [row for row in activity if TRIM_NS <= number(row["start_ns"]) < span - TRIM_NS]
    if not window:
        return None
    target = [number(row["target_cpu_ns"]) / BIN_NS for row in window]
    screen = [number(frames.get(row["start_ns"], {}).get("display_frames")) for row in window]
    mean_cpu = statistics.mean(target)
    return {
        "target_cpu_cores": mean_cpu,
        "cpu_burstiness": statistics.pstdev(target) / mean_cpu if mean_cpu > 0 else 0.0,
        "media_cores": statistics.mean(number(row["media_cpu_ns"]) / BIN_NS for row in window),
        "display_cores": statistics.mean(number(row["display_cpu_ns"]) / BIN_NS for row in window),
        "screen_fps": statistics.mean(screen) / (BIN_NS / 1e9),
        "frame_active": statistics.mean(1.0 if f > 0 else 0.0 for f in screen),
        "has_frames": (run["device"].get("sdk") or 0) >= MIN_FRAME_SDK,
    }


def classify(f, t):
    if f["media_cores"] >= t["media"]:
        return "playback"
    if not f["has_frames"]:
        return "uncertain"
    if f["screen_fps"] >= t["scroll_fps"]:
        return "scroll"
    if f["screen_fps"] >= t["load_fps"]:
        return "page_load"
    if f["target_cpu_cores"] >= t["idle_cpu"]:
        return "uncertain"
    return "idle"


def load(path):
    runs = [r for r in json.load(open(path))["runs"]
            if r["status"] == "done" and r.get("raw") and r["labels"]["workload"] != "active" and "+" not in r["labels"]["workload"]]
    scored = []
    for run in sorted(runs, key=lambda r: r["created_at"]):
        f = features(run)
        if f is not None:
            scored.append((run, f))
    return scored


def midpoint(low, high, key):
    lo, hi = max(f[key] for f in low), min(f[key] for f in high)
    if lo >= hi:
        sys.exit(f"{key}: training ranges overlap ({lo:.3f} >= {hi:.3f}); no single threshold")
    return (lo + hi) / 2


def main():
    if len(sys.argv) < 2:
        sys.exit(__doc__)
    scored = load(sys.argv[1])
    seen, train, test = {}, [], []
    for run, f in scored:
        key = (run["target"]["package"], run["labels"]["workload"])
        seen[key] = seen.get(key, 0) + 1
        (train if seen[key] <= TRAIN_PER_WORKLOAD else test).append((run, f))

    by = {}
    for run, f in train:
        by.setdefault(run["labels"]["workload"], []).append(f)
    thresholds = {
        "media": midpoint(by["idle"] + by["page_load"] + by["scroll"], by["playback"], "media_cores"),
        "scroll_fps": midpoint(by["page_load"], by["scroll"], "screen_fps"),
        "load_fps": midpoint(by["idle"], by["page_load"], "screen_fps"),
        "idle_cpu": midpoint(by["idle"], by["page_load"], "target_cpu_cores"),
    }
    print("Thresholds from", len(train), "training runs:")
    for key, value in thresholds.items():
        print(f"  {key:11s} {value:.4f}")

    def report(title, rows):
        if not rows:
            return
        correct = 0
        print(f"\n{title}")
        print(f"  {'start (UTC)':17s} {'label':10s} {'inferred':10s} fps   media  cpu   burst")
        for run, f in rows:
            label, inferred = run["labels"]["workload"], classify(f, thresholds)
            correct += label == inferred
            print(f"  {run['created_at'][:16]:17s} {label:10s} {inferred:10s} "
                  f"{f['screen_fps']:5.1f} {f['media_cores']:.3f} {f['target_cpu_cores']:.3f} "
                  f"{f['cpu_burstiness']:.2f}{'' if label == inferred else '  <-- wrong'}")
        print(f"  {correct} / {len(rows)} match the label")

    report("Training runs (used to set the thresholds):", train)
    report("Held-out runs:", test)
    # Exports are cumulative, so extra files repeat runs already scored above.
    known = {run["run_id"] for run, _ in scored}
    extra = {}
    for path in sys.argv[2:]:
        for run, f in load(path):
            if run["run_id"] not in known:
                extra[run["run_id"]] = (run, f)
    report("Extra runs (not used for training):", sorted(extra.values(), key=lambda x: x[0]["created_at"]))


if __name__ == "__main__":
    main()
