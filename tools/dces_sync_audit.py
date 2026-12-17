"""DCES: audit multi-device Recorder exports without inventing time synchronization.

Only standard-library dependencies. Sample timestamps are preserved and never
shifted to a common clock without an independently calibrated offset.
"""
import argparse
import csv
import json
import statistics
from dataclasses import dataclass
from pathlib import Path


@dataclass
class StreamAudit:
    name: str
    samples: int
    nominal_rate_hz: float | None
    median_interval_ms: float | None
    bad_intervals: int
    repeated_values_pct: float | None
    host_first_us: int | None
    host_last_us: int | None
    faros_crc_invalid: int | None = None
    faros_lost_packets: int | None = None


def _integer(value):
    if value is None or value == "":
        return None
    try:
        return int(value)
    except ValueError:
        return None


def _exponent(name, metadata):
    for stream in metadata.get("streams", []):
        if name.startswith(stream.get("device", "") + "_") and stream.get("sensor", "") in name:
            return stream.get("device_timestamp_exponent")
    if name.startswith("OpenEarable-") or name.startswith("Faros 360"):
        return -6
    return -3


def audit_csv(path: Path, metadata=None):
    metadata = metadata or {}
    with path.open(newline="", encoding="utf-8-sig") as file:
        reader = csv.DictReader(file)
        rows = list(reader)
        if "timestamp" not in (reader.fieldnames or []):
            return None
    if not rows:
        return StreamAudit(path.name, 0, None, None, 0, None, None, None)
    timestamps = [_integer(row.get("timestamp")) for row in rows]
    valid = [t for t in timestamps if t is not None]
    exponent = _exponent(path.stem, metadata)
    unit_ms = 1000 * (10 ** exponent) if exponent is not None else None
    intervals = [b - a for a, b in zip(valid, valid[1:])]
    positive = [d for d in intervals if d > 0]
    duration_ms = ((valid[-1] - valid[0]) * unit_ms
                   if len(valid) >= 2 and unit_ms else None)
    frequency = ((len(valid) - 1) * 1000 / duration_ms
                 if duration_ms is not None and duration_ms > 0 else None)
    med_ms = (statistics.median(positive) * unit_ms
              if positive and unit_ms else None)
    exclude = {"timestamp", "recorder_received_unix_us",
               "recorder_observed_monotonic_us"}
    signal_columns = [c for c in (rows[0].keys()) if c not in exclude
                      and not c.startswith("host_received")
                      and not c.startswith("session_start")
                      and c not in {"packet_counter", "sample_index_in_packet",
                                    "continuity_segment", "raw_ecg_count",
                                    "nominal_sample_rate_hz", "microvolts_per_count",
                                    "crc_invalid_candidates_total", "estimated_missing_packets_total",
                                    "discontinuities_total"}]
    signals = [tuple(row[c] for c in signal_columns) for row in rows]
    repeat = (100 * sum(a == b for a, b in zip(signals, signals[1:])) /
              (len(signals) - 1)) if len(signals) > 1 and signal_columns else None
    host = [_integer(row.get("recorder_observed_monotonic_us")) for row in rows]
    host = [v for v in host if v is not None]
    last = rows[-1]
    return StreamAudit(
        path.name, len(rows), frequency, med_ms,
        sum(d <= 0 for d in intervals), repeat,
        host[0] if host else None, host[-1] if host else None,
        _integer(last.get("crc_invalid_candidates_total")),
        _integer(last.get("estimated_missing_packets_total")),
    )


def audit_folder(root: Path):
    meta_path = root / "recording_metadata.json"
    metadata = json.loads(meta_path.read_text(encoding="utf-8")) if meta_path.exists() else {}
    audits = [a for p in sorted(root.glob("*.csv"))
              if (a := audit_csv(p, metadata)) is not None]
    active = [a for a in audits if a.samples > 0]
    timed = [a for a in active if a.host_first_us is not None and a.host_last_us is not None]
    overlap = ((min(a.host_last_us for a in timed) -
                max(a.host_first_us for a in timed)) / 1e6
               if len(timed) > 1 else None)
    faros = any(a.name.lower().startswith("faros 360") and
                "ecg" in a.name.lower() and a.samples > 0 for a in audits)
    return metadata, audits, overlap, faros


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path, help="Local Recorder export folder")
    parser.add_argument("--require-faros", action="store_true",
                        help="Fail if no Faros ECG samples are present")
    args = parser.parse_args(argv)
    if not args.folder.is_dir():
        parser.error("Recording folder not found")
    metadata, audits, overlap, faros = audit_folder(args.folder)
    if not audits:
        print("No CSV files in recording folder.")
        return 2
    print("DCES acquisition audit — sample timestamps are NOT assumed synchronized")
    print(f"Files: {len(audits)}; streams with data: {sum(a.samples > 0 for a in audits)}")
    for a in audits:
        if not a.samples:
            print(f"  EMPTY {a.name}")
            continue
        rate = f"{a.nominal_rate_hz:.2f} Hz" if a.nominal_rate_hz is not None else "unknown"
        repeats = f"{a.repeated_values_pct:.1f}%" if a.repeated_values_pct is not None else "n/a"
        med = f"{a.median_interval_ms:.2f} ms" if a.median_interval_ms is not None else "unknown"
        print(f"  {a.name}: n={a.samples}, observed={rate}, median dt={med}, "
              f"repeats={repeats}, invalid dt={a.bad_intervals}")
        if a.faros_lost_packets is not None:
            print(f"    Faros transport: CRC invalid={a.faros_crc_invalid}, "
                  f"estimated missing packets={a.faros_lost_packets}")
        if a.repeated_values_pct is not None and a.repeated_values_pct > 80:
            print("    WARNING: mostly repeated values, not verified independent samples")
    print("Faros ECG reference:", "RECORDED" if faros else "ABSENT")
    if overlap is None:
        print("Common host monotonic timestamps: unavailable (older export or one stream)")
    else:
        print(f"Common PC observation-window overlap: {overlap:.2f} s")
        if overlap < 0:
            print("WARNING: these streams have no overlapping PC-observed window")
    if not metadata:
        print("No provenance manifest: verify clock epoch and units before comparing files")
    print("Timing is only an observation audit. BLE delays, device clock offsets, "
          "physiological ECG→PPG transit and drift are NOT calibrated.")
    return 2 if args.require_faros and not faros else 0


if __name__ == "__main__":
    raise SystemExit(main())
