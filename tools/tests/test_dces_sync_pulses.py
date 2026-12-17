import csv
import tempfile
import unittest
from pathlib import Path
from tools.dces_sync_pulses import compare_folder, find_impulses, main


class TestImpulseQualification(unittest.TestCase):
    def test_three_shared_events_with_30ms_host_delay(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            for name, shift in [
                ("OpenEarable-1381-L-ACCELEROMETER.csv", 0),
                ("Galaxy Watch5 Pro (test)_Accelerometer.csv", 30_000),
            ]:
                path = root / name
                with path.open("w", newline="") as file:
                    w = csv.writer(file)
                    w.writerow(["timestamp", "X", "Y", "Z",
                                "recorder_observed_monotonic_us"])
                    for i in range(1901):
                        shock = 20.0 if i in (200, 900, 1600) else 0.0
                        w.writerow([i * 100, shock, 0, 0, i * 100_000 + shift])
            ref, streams, offsets = compare_folder(root)
            self.assertIn("OpenEarable-1381-L", ref)
            self.assertEqual(len(streams), 2)
            matches = offsets["Galaxy Watch5 Pro (test)_Accelerometer"]
            self.assertEqual(len(matches), 3)
            self.assertEqual([delay for _, delay in matches], [30.0] * 3)
            self.assertEqual(main([str(root)]), 0)

    def test_cannot_infer_sync_from_missing_host_time(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            path = root / "One ring_Accelerometer.csv"
            with path.open("w", newline="") as file:
                file.write("timestamp,X,Y,Z\\n0,0,0,0\\n")
            self.assertEqual(find_impulses(path), [])
            self.assertEqual(main([str(root)]), 2)


if __name__ == "__main__":
    unittest.main()
