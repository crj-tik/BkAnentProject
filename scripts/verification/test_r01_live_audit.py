"""回执完整性和计量口径回归，使用临时文件，禁止触达真实运行环境。"""
import json
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import patch

A = runpy.run_path(str(Path(__file__).with_name("r01_live_audit.py")))


class AuditTest(unittest.TestCase):
    def test_receipt_identity(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            sample = base / "summary"
            sample.write_bytes(b"one")
            files = {"summary":A["h"](b"one")}
            A["check_files"](base, files)
            sample.write_bytes(b"two")
            with self.assertRaisesRegex(ValueError, "CHANGED_RECEIPT"):
                A["check_files"](base, files)

    def test_no_missing_or_duplicate_call(self):
        ok = ["SEND 1 QUERY digest 100 0","REPLY 1 200 20 400 complete"]
        result = A["model_counts"](ok)
        self.assertEqual(400,result["QUERY"]["ns"]["p99"])
        self.assertEqual(100,result["QUERY"]["sent"])
        for rows in (ok[:1],ok[1:],ok+ok,ok+[ok[1]],ok+["SEND 2 QUERY digest 100 0","REPLY 2 200 20 400 complete"]):
            with self.assertRaises(ValueError):
                A["model_counts"](rows)

    def test_nearest_rank(self):
        self.assertEqual(dict(p50=10,p95=19,p99=20,max=20,samples=20), A["percentiles"](list(range(20,0,-1))))
        with self.assertRaisesRegex(ValueError,"NO_SAMPLES"):
            A["percentiles"]([])

    def test_health_cannot_replace_registration(self):
        keys = ["apps","config","matrix","providers","registrations","snapshot","storage"]
        sealed = {key:{} for key in keys}
        changed = json.loads(json.dumps(sealed))
        changed["matrix"] = {"unexpected":["healthy"]}
        with patch.dict(A["C"],verify=lambda **_:changed), self.assertRaisesRegex(ValueError,"RUNTIME_matrix"):
            A["check_runtime"](sealed)


if __name__ == "__main__":
    unittest.main()
