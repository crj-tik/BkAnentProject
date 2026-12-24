"""T22 本地阈值与记忆路径检查。"""
from pathlib import Path
import runpy
import struct
import unittest

RUN = runpy.run_path(str(Path(__file__).with_name("run.py")))
CPU = runpy.run_path(str(Path(__file__).with_name("cpu_scope.py")))


def core(index, level, flags=0, group=0):
    return struct.pack("<IIIHB3xBB12x", 32, 0, index + 100, group, index, level, flags)


class CpuScopeTest(unittest.TestCase):
    def test_topology_respects_group_parent_and_other_processes(self):
        data = core(0, 0) + core(1, 3, 2) + core(2, 2, 1) + core(3, 3) + core(4, 2, 6)
        plan = CPU["select_processors"](data, 0b10111)
        self.assertEqual(2, plan["selected"])
        self.assertEqual(0b10100, plan["mask"])
        self.assertEqual(2, plan["processors"])
        for malformed in (data[:5], data[:-1], bytes(32), core(1, 0, group=1), core(2, 2, 2)):
            with self.subTest(data=malformed), self.assertRaises(RuntimeError):
                CPU["select_processors"](malformed, 0xff)

    def test_cpu_scope_restores_on_failure_and_rejects_changed_mask(self):
        class FakeCpu:
            current = 3

            def mask(self):
                return self.current

            def apply(self, mask):
                self.current = mask

            def topology(self):
                return core(0, 0) + core(1, 1)

        cpu = FakeCpu()
        with CPU["cpu_scope"](False, cpu):
            self.assertEqual(3, cpu.current)
        with self.assertRaises(ValueError):
            with CPU["cpu_scope"](True, cpu):
                self.assertEqual(2, cpu.current)
                raise ValueError("模拟回放中止")
        self.assertEqual(3, cpu.current)
        with self.assertRaises(RuntimeError):
            with CPU["cpu_scope"](True, cpu):
                cpu.current = 1
        self.assertEqual(3, cpu.current)


class LoadReportTest(unittest.TestCase):
    def test_windows_keep_slow_and_failed_samples_in_their_own_space(self):
        rows = [{"space": "memory", "concurrency": 1, "outcome": "OK", "metrics": {"totalNs": 1_000_000}},
                {"space": "memory", "concurrency": 4, "outcome": "TIMEOUT",
                 "metrics": {"totalNs": 9_000_000, "queueNs": 3_000_000}},
                {"space": "listing", "concurrency": 2, "outcome": "OK", "metrics": {"totalNs": 2_000_000}}]
        stats = RUN["cycle_stats"](rows)
        self.assertEqual(2, stats["memory"]["n"])
        self.assertEqual([1, 9, 9], stats["memory"]["ms"])
        self.assertEqual([1, 1, 1], stats["memory"]["singleMs"])
        self.assertEqual([3, 3, 3], stats["memory"]["stages"]["queueNs"])
        self.assertEqual([2, 2, 2], stats["listing"]["ms"])
        self.assertIsNone(stats["listing"]["singleMs"])

    def test_missing_timing_or_changed_processor_count_fails(self):
        sample = dict(processors=8, wallNs=123, beforeNs=12, afterNs=15)
        last = dict(sample, beforeNs=15)
        RUN["verify_windows"]([sample, last], 2, 8)
        for group in ([sample], [sample, sample], [sample, dict(last, processors=4)],
                      [sample, dict(last, wallNs=0)], [sample, dict(last, afterNs=0)]):
            with self.subTest(group=group), self.assertRaises(RuntimeError):
                RUN["verify_windows"](group, 2, 8)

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
