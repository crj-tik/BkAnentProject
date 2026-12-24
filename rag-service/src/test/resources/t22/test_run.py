"""T22 本地阈值与记忆路径检查。"""
from pathlib import Path
import runpy
import unittest

RUN = runpy.run_path(str(Path(__file__).with_name("run.py")))


class LoadReportTest(unittest.TestCase):
    def test_windows_keep_slow_and_failed_samples_in_their_own_space(self):
        rows = [{"space": "memory", "outcome": "OK", "metrics": {"totalNs": 1_000_000}},
                {"space": "memory", "outcome": "TIMEOUT", "metrics": {"totalNs": 9_000_000}},
                {"space": "listing", "outcome": "OK", "metrics": {"totalNs": 2_000_000}}]
        stats = RUN["cycle_stats"](rows)
        self.assertEqual({"n": 2, "ms": [1, 9, 9]}, stats["memory"])
        self.assertEqual({"n": 1, "ms": [2, 2, 2]}, stats["listing"])

    def test_exact_threshold_is_inclusive_but_one_extra_ns_fails(self):
        for percent in (105, 110):
            with self.subTest(limit=percent):
                base = [1_000_000] * 100
                values = [percent * 10_000] * 100
                ref = RUN["reference"](base, values, percent)
                self.assertEqual("WITHIN_LOCAL_REFERENCE", ref["status"])
                values[-2:] = [values[-1] + 1] * 2
                ref = RUN["reference"](base, values, percent)
                self.assertEqual(percent / 100, ref["p95"])
                self.assertGreater(ref["p99"], ref["p95"])
                self.assertEqual("REVIEW", ref["status"])

    def test_p95_alone_and_incomplete_samples_fail(self):
        ref = RUN["reference"]([100] * 95 + [200] * 5, [106] * 95 + [200] * 5, 105)
        self.assertEqual("REVIEW", ref["status"])
        self.assertEqual(1, ref["p99"])
        for base, sample in (([], []), ([1], [1, 2]), ([0], [1])):
            with self.assertRaises(RuntimeError):
                RUN["reference"](base, sample, 105)

    def test_fast_private_request_must_retain_all_checks(self):
        metrics = {"sql": 2, "permit": 1, "rerank": 1}
        row = {"outcome": "OK", "metrics": metrics}
        RUN["verify_memory"]([row])
        for key in metrics:
            with self.subTest(stage=key), self.assertRaises(RuntimeError):
                RUN["verify_memory"]([dict(row, metrics={**metrics, key: metrics[key] - 1})])


if __name__ == "__main__":
    unittest.main()
