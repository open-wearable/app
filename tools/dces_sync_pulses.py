"""Compare physically shared accelerometer impulses using PC observation times.

This estimates the offsets of *arrival at the PC*, not hardware clock sync.
Requires recorder_observed_monotonic_us added by the DCES Recorder patch.
"""
import argparse
import csv
import math
import statistics
from pathlib import Path


def find_impulses(path: Path, maximum=3, exclusion_s=10.0):
    """Return up to three strong, separated changes in acceleration magnitude."""
    rows = []
    with path.open(newline="", encoding="utf-8-sig") as file:
        reader = csv.DictReader(file)
        if not {"X", "Y", "Z", "recorder_observed_monotonic_us"}.issubset(
            set(reader.fieldnames or [])
        ):
            return []
        for record in reader:
            try:
                t = int(record["recorder_observed_monotonic_us"])
                x, y, z = (float(record[a]) for a in ("X", "Y", "Z"))
            except (TypeError, ValueError):
                continue
            if math.isfinite(x) and math.isfinite(y) and math.isfinite(z):
                rows.append((t, (x, y, z)))
    if len(rows) < 20:
        return []
    jerk = []
    for (before_time, before), (time, after) in zip(rows, rows[1:]):
        if time <= before_time:
            continue
        score = math.sqrt(sum((a - b) ** 2 for a, b in zip(after, before)))
        jerk.append((time, score))
    if len(jerk) < 10:
        return []
    scores = [score for _, score in jerk]
    baseline = statistics.median(scores)
    mad = statistics.median(abs(score - baseline) for score in scores)
    peak = max(scores)
    # Reject noise; amplitude is only relative to the same device's scale.
    threshold = baseline + max(8 * mad, 3 * baseline, 0.1 * peak)
    selected = []
    for time, score in sorted(jerk, key=lambda x: x[1], reverse=True):
        if score <= threshold:
            break
        if all(abs(time - other) >= exclusion_s * 1_000_000 for other in selected):
            selected.append(time)
            if len(selected) == maximum:
                break
    return sorted(selected)


def compare_folder(root: Path):
    streams = {}
    for path in sorted(root.glob("*.csv")):
        name = path.stem
        if not name.lower().endswith(("_accelerometer", "-accelerometer")):
            continue
        impulses = find_impulses(path)
        if impulses:
            streams[name] = impulses
    preferred = [name for name in streams if "-L-" in name or name.endswith("-L-ACCELEROMETER")]
    reference = preferred[0] if preferred else (next(iter(streams), None))
    offsets = {}
    if reference is None:
        return reference, streams, offsets
    source = streams[reference]
    for name, candidates in streams.items():
        if name == reference:
            continue
        matches = []
        unused = set(candidates)
        for t in source:
            valid = [other for other in unused if abs(other - t) <= 3_000_000]
            if valid:
                near = min(valid, key=lambda other: abs(other - t))
                unused.remove(near)
                matches.append((t, (near - t) / 1000))
        offsets[name] = matches
    return reference, streams, offsets


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    args = parser.parse_args(argv)
    if not args.folder.is_dir():
        parser.error("Recording folder not found")
    ref, streams, offsets = compare_folder(args.folder)
    print("DCES impulse test: PC Recorder arrival-time alignment, NOT hardware sync.")
    if not streams:
        print("No qualifying accelerometer impulses. Check ACC recording and CSV host columns.")
        return 2
    for name, events in streams.items():
        print(f"  {name}: {len(events)} candidate impulses")
    if ref is None or len(streams) < 2:
        print("Need at least two active accelerometers with shared impulses.")
        return 2
    print(f"Reference: {ref}")
    qualified = False
    for name, matches in offsets.items():
        if not matches:
            print(f"  {name}: no matched impulses within +/-3 seconds")
            continue
        diff = [offset for _, offset in matches]
        print(f"  {name}: {len(matches)} matched events; median host arrival "
              f"offset={statistics.median(diff):+.1f} ms; "
              f"range=[{min(diff):+.1f},{max(diff):+.1f}] ms")
        if len(matches) >= 3 and matches[-1][0] > matches[0][0]:
            minutes = (matches[-1][0] - matches[0][0]) / 60_000_000
            drift = (diff[-1] - diff[0]) / minutes
            print(f"    change of observed delay: {drift:+.1f} ms/min")
            qualified = True
        else:
            print("    Fewer than three events: no drift estimate")
    print("All offsets include BLE batching, OS scheduling and callback jitter.")
    print("Device-time offsets and physiological ECG/PPG pulse transit are NOT identified.")
    return 0 if qualified else 2


if __name__ == "__main__":
    raise SystemExit(main())
