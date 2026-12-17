import csv
import tempfile
import unittest
from pathlib import Path

from tools.dces_sync_audit import audit_folder, audit_csv, main


class TestSyncAudit(unittest.TestCase):
    def test_missing_and_repeated_values(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            path = root / "Galaxy Watch5 Pro (test)_PPG.csv"
            with path.open("w", newline="") as file:
                w = csv.writer(file)
                w.writerow(["timestamp", "Green", "Red", "Infrared",
                            "recorder_observed_monotonic_us"])
                w.writerow([1000, 3, 5, 6, 300000])
                w.writerow([1040, 3, 5, 6, 340000])
                w.writerow([1080, 3, 5, 6, 380000])
            out = audit_csv(path)
            self.assertEqual(out.samples, 3)
            self.assertAlmostEqual(out.nominal_rate_hz, 25.0)
            self.assertEqual(out.repeated_values_pct, 100.0)
            self.assertEqual(out.host_first_us, 300000)
            self.assertEqual(out.bad_intervals, 0)
            self.assertEqual(main([str(root), "--require-faros"]), 2)

    def test_watch_32bit_epoch_is_only_a_candidate(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            path = root / "Galaxy Watch5 Pro (test)_PPG.csv"
            epoch = 1797505978070
            with path.open("w", newline="") as file:
                w = csv.writer(file)
                w.writerow(["timestamp", "Green", "Red", "Infrared",
                            "recorder_received_unix_us"])
                for i in range(10):
                    true_unix_ms = epoch + i * 40
                    w.writerow([true_unix_ms % (2**32), i, i+1, i+2,
                                (true_unix_ms + 180) * 1000])
            result = audit_csv(path)
            self.assertEqual(result.watch_candidate_era, 418)
            self.assertEqual(result.watch_candidate_host_delay_ms, 180)

    def test_faros_metadata_and_host_overlap(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            for name in ["Faros 360 (COM7)_ECG.csv", "One ring_PPG.csv"]:
                with (root / name).open("w", newline="") as file:
                    w = csv.writer(file)
                    w.writerow(["timestamp", "ECG_uV", "recorder_observed_monotonic_us",
                                "estimated_missing_packets_total", "crc_invalid_candidates_total"])
                    w.writerow([0, 1, 1000, 0, 0])
                    w.writerow([4000, 2, 5000, 0, 0])
            _, audits, overlap, faros = audit_folder(root)
            self.assertTrue(faros)
            self.assertAlmostEqual(overlap, 0.004)
            self.assertEqual(main([str(root), "--require-faros"]), 0)


if __name__ == "__main__":
    unittest.main()
