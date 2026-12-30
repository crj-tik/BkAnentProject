"""私有候选与领域故障证据离线回归，不启动服务或模型。"""
import io
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import patch
import uuid

U = runpy.run_path(str(Path(__file__).with_name("r01_pool.py")))
RB = runpy.run_path(str(Path(__file__).with_name("r01_readback.py")))
Q = U["Q"]


def fixture():
    rows = ["INIT", "READY"]
    n = 0
    def send(kind, trace="null"):
        nonlocal n
        n += 1
        rows.extend([f"SEND {n} {kind} {n:064x} 20 {trace}", f"REPLY {n} 200 50 100 {n:064x}",
                     f"VALUE {n} 0 {n:064x}"])
    for i in (1, 2):
        rows.append(f"APPROVED {uuid.uuid4()} {i:064x}")
        send("DOCUMENT")
    for kind in ("PARTIAL","DOWN","OUTSIDE","EMPTY"):
        for policy in ("STRICT","ALLOW_DEGRADED"):
            step = f"{kind}_{policy}"
            trace = str(uuid.uuid4())
            rows.append(f"BEGIN {step} {trace}")
            send("QUERY", trace)
            rows.append(f"CALLBACK {trace} 2 {int(kind!='EMPTY')}")
            if kind == "PARTIAL":
                send("RANK", trace)
                rows.append(f"STAGE {trace} RERANK 1 1")
            if kind in ("PARTIAL","EMPTY"):
                count = int(kind=="PARTIAL")
                rows.extend([f"STAGE {trace} FUSION 2 1", f"RESULT {step} {trace} {count}",
                             f"CLIENT {step} {trace} RETURN {count}"])
            else:
                rows.extend([f"REJECT {step} {trace} DEPENDENCY_UNAVAILABLE",
                    f"CLIENT {step} {trace} REJECT DEPENDENCY_UNAVAILABLE DOMAIN MEMORY_UNAVAILABLE"])
    return rows + ["VERIFIED", "REVOKED CLEANED", "TEMPORARY_TARGETS_REMOVED"]


class PoolTest(unittest.TestCase):
    def test_expired_window_is_audit_only(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            rows = "".join(f"0 SEND {n} DOCUMENT {n:064x} 1 0\n0 VALUE {n} 0 {n:064x}\n" for n in range(1,167))
            (root / "calls.log").write_text(rows + "0 DONE CLOSE 166\n", encoding="ascii")
            with patch.dict(U["prior"].__globals__, LOG=root, RUN=root), patch("time.time", return_value=U["C"]["DEADLINE"]):
                with self.assertRaisesRegex(ValueError, "NO_BUDGET"):
                    U["prior"]()
                self.assertEqual((168, {}), U["prior"](reserve=False))
                (root / "calls.log").write_text("0 DONE CLOSE 166\n", encoding="ascii")
                with self.assertRaisesRegex(ValueError, "MAIN_CALL_COUNT"):
                    U["prior"](reserve=False)

    def test_scoped_migrations(self):
        a,b = U["plans"]()
        self.assertEqual(a["lock"], b["lock"])
        for item in (a,b):
            self.assertEqual(7,item["sample"][0].count(b"ROW_COUNT()=1"))
        self.assertIn(b"@base<>@run", b["sample"][0])

    def test_complete(self):
        result = U["audit"](fixture())
        self.assertFalse(result["frozen"])
        self.assertEqual(8, len(result["cases"]))
        self.assertEqual(2, result["model"]["RANK"]["count"])

    def test_early_dispatch(self):
        lines = fixture()
        cb = next(i for i,line in enumerate(lines) if line.startswith("CALLBACK "))
        lines[cb], lines[cb+1] = lines[cb+1], lines[cb]
        with self.assertRaisesRegex(ValueError,"RANK_BEFORE_GRANT"):
            U["audit"](lines)
        lines = fixture()
        del lines[2]
        with self.assertRaisesRegex(ValueError,"UNAPPROVED_DOCUMENT"):
            U["audit"](lines)

    def test_faults_cannot_be_empty_success(self):
        for k in ("DOWN","OUTSIDE"):
            lines = fixture()
            index = next(i for i,s in enumerate(lines) if s.startswith("CLIENT " + k + "_ALLOW"))
            lines[index] = lines[index].split(" REJECT")[0] + " RETURN 0"
            with self.assertRaisesRegex(ValueError, "RESULT"):
                U["audit"](lines)

    def test_no_mixed_or_missing_receipt(self):
        for prefix in ("REVOKED", "TEMPORARY", "CLIENT EMPTY_STRICT", "REPLY 1 ", "VALUE 1 "):
            with self.subTest(prefix=prefix), self.assertRaises(ValueError):
                U["audit"]([x for x in fixture() if not x.startswith(prefix)])

    def test_real_client_outcome_required(self):
        with self.assertRaisesRegex(ValueError, "CLIENT_RESULT"):
            U["validate_client"]([f"RPC {uuid.uuid4()} STRICT","DOMAIN MEMORY_UNAVAILABLE"],
                                 "DOWN_STRICT", io.StringIO())

    def test_target_with_other_document_not_cleanable(self):
        docs = [dict(documentId=i,contentHash=i,revision=1) for i in ("a","b")]
        foreign = dict(documentId="c",contentHash="c",projectionVersion=1)
        with patch.dict(Q["inspect_documents"].__globals__, milvus=lambda *_:[dict(metadata=foreign)]):
            with self.assertRaisesRegex(ValueError, "MILVUS_ID"):
                Q["inspect_documents"]("test",dict(es=None,milvus="new"),docs,False)

    def test_domain_all_cases_and_unique_ids_required(self):
        result = ["RESULT REFILL MATCH_5 3 a b", "RESULT SQL_DOWN DEPENDENCY_UNAVAILABLE 2 c",
                  "RESULT REVOKE AUTHENTICATION_FAILED 2 d", "VERIFIED"]
        RB["verify"](result)
        result[0] = "RESULT REFILL MATCH_5 3 a a"
        with self.assertRaisesRegex(ValueError,"DUPLICATE_CALL"):
            RB["verify"](result)
        with self.assertRaisesRegex(ValueError,"INCOMPLETE"):
            RB["verify"](result[1:])


if __name__ == "__main__":
    unittest.main()
