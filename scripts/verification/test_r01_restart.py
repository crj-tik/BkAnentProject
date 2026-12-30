"""用合成回执复核门槛，不连接业务或模型。"""
import json
from pathlib import Path
import runpy
import unittest
import uuid

A = runpy.run_path(str(Path(__file__).with_name("r01_restart_audit.py")))
N, U = A["N"], A["U"]


def private():
    lines = []
    for digest in ("a" * 64, "b" * 64):
        lines.append(f"APPROVED {uuid.uuid4()} {digest}")
        for target in ("KEYWORD", "VECTOR"):
            lines.append(f"ISSUE {uuid.uuid4()} {digest} {target} 20")
        lines.extend(["SEND 3 DOCUMENT", "INDEX " + digest])
    for step, digest in (("PARTIAL", "b" * 64), ("WITHDRAW", "a" * 64)):
        lines.append("WAIT " + step)
        for target in ("KEYWORD", "VECTOR"):
            lines.append(f"DENY {uuid.uuid4()} {digest} {target} 30 FORBIDDEN")
    return lines


def model():
    return ["SEND 1 QUERY " + "a"*64 + " 66 0", "REPLY 1 200 42 300 " + "b"*64, "VALUE 1 0 " + "c"*64]


class RestartTest(unittest.TestCase):
    def test_one_per_backend_per_revision(self):
        result = U["index_audit"](private())
        self.assertEqual([20]*4, result["rpcNs"])
        self.assertEqual([30]*4, result["denialNs"])

    def test_missing_early_and_wrong_target(self):
        rows = private()
        for idx in (1, 2, 4, 12, 14, 15):
            with self.subTest(idx=idx), self.assertRaises(ValueError):
                U["index_audit"](rows[:idx] + rows[idx+1:])
        rows[2], rows[3] = rows[3], rows[2]
        with self.assertRaisesRegex(ValueError, "EARLY_EMBEDDING"):
            U["index_audit"](rows)

    def test_no_reissued_or_reordered_denials(self):
        rows = private()
        rows[-1] = rows[-1].replace("FORBIDDEN", "DEPENDENCY_UNAVAILABLE")
        with self.assertRaisesRegex(ValueError, "DENIAL"):
            U["index_audit"](rows)
        rows = private()
        rows[11], rows[14] = rows[14], rows[11]
        with self.assertRaisesRegex(ValueError, "DENIAL"):
            U["index_audit"](rows)
        rows = private()
        rows[2] = rows[2].replace(rows[2].split()[1], rows[1].split()[1])
        with self.assertRaisesRegex(ValueError, "INDEX_ID"):
            U["index_audit"](rows)

    def test_digest_drift_and_missing_values(self):
        known = {}
        result = N["correlate"](model(), known)
        self.assertEqual(42, result["1"]["received"])
        rows = model()
        rows[-1] = "VALUE 1 0 " + "d"*64
        with self.assertRaisesRegex(ValueError, "DRIFT"):
            N["correlate"](rows, known)
        with self.assertRaisesRegex(ValueError, "INCOMPLETE"):
            N["correlate"](rows[:-1], {})

    def test_no_duplicate_dispatch_reply_or_stop(self):
        rows = model()
        for extra in (rows[0], rows[1], rows[2], "STOP 1", "BLOCKED", "ERROR"):
            with self.subTest(extra=extra), self.assertRaises(ValueError):
                N["correlate"](rows + [extra], {})

    def test_request_meter_rejects_unattributed_or_reset_counts(self):
        calls = N["correlate"](model(), {})
        def counters(n):
            return dict(at=n, es=dict(query_total=n, query_time_in_millis=n, fetch_total=n, fetch_time_in_millis=n),
                        milvusNq=n, milvus_proxy_collection_sq_latency_count=n, milvus_proxy_collection_sq_latency_sum=n,
                        mysqlGlobal=dict(Com_select=n), network=dict(rag=dict(rx=n, tx=n, threads=10)))
        row = dict(before=counters(1), after=counters(3), trace=dict(matches=[], retrieval=dict(requestId="id"),
                   elapsedNs=1000, requestBytes=20, responseBytes=80), status="PILOT", authorized=False,
                   seal=N["SEAL"], model=json.loads(json.dumps(calls)))
        self.assertEqual(2, A["metrics"](row, calls, {"1": 2})["milvusCount"])
        with self.assertRaisesRegex(ValueError, "MODEL_LINK"):
            A["metrics"](row, calls, {"1": 4})
        row["after"]["es"]["query_total"] = 0
        with self.assertRaisesRegex(ValueError, "COUNTER_RESET"):
            A["metrics"](row, calls, {"1": 2})

    def test_percentiles_do_not_interpolate(self):
        self.assertEqual({"50": 3, "95": 5, "99": 5, "100": 5}, A["percentile"]([3, 1, 5, 2, 4]))


if __name__ == "__main__":
    unittest.main()
