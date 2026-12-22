"""T05 的参数和轨迹检查不访问 Docker 或解析运行凭据。"""
from copy import deepcopy
from unittest.mock import patch
from pathlib import Path
import runpy
import unittest


tool = runpy.run_path(str(Path(__file__).with_name("r01-t05.py")))
audit = runpy.run_path(str(Path(__file__).with_name("r01-t05-audit.py")))


class T05PermitTest(unittest.TestCase):
    def setUp(self):
        self.sha = "a" * 40
        self.record = dict(task="RAG-T05-001", base=tool["BASE"], tools=self.sha, window="test-1",
                           r01Exclusive=True, restoreVerified=True, index=True, lag=True, stale=True,
                           devExport=True, embedding=True, rerank=True, freeQuota=True, twoModes=True,
                           maxAttempts=1300, expiresEpoch=7300)

    def test_each_approval_required(self):
        self.assertEqual(tool["permit"](self.record, self.sha, 100)[1:5], ["test-1", self.sha, "1300", "7300"])
        for key in self.record:
            with self.subTest(key=key), self.assertRaises(SystemExit):
                tool["permit"]({k: v for k, v in self.record.items() if k != key}, self.sha, 100)

    def test_no_truthy_strings_traversal_or_revision_and_budget_drift(self):
        for change in (dict(lag="true"), dict(embedding=1), dict(maxAttempts=True), dict(maxAttempts=1301),
                       dict(maxAttempts=0), dict(expiresEpoch=100), dict(expiresEpoch=7301),
                       dict(window="../other"), dict(tools="b" * 40), dict(base=self.sha)):
            with self.subTest(change=change), self.assertRaises(SystemExit):
                tool["permit"](self.record | change, self.sha, 100)

    def test_verify_loaded_never_reads_model_key_or_accepts_approval(self):
        execute = tool["execute"]
        probe = b"rag_document_state rows=120\nrag_index_event rows=140\n"
        with patch.dict(execute.__globals__, bench={"workbench": lambda: "cid", "password": lambda: b"test\n"},
                        docker=lambda *a, **kw: probe, model_key=lambda: self.fail("unexpected key")), \
                patch("subprocess.run") as run:
            run.return_value.stdout = b""
            run.return_value.returncode = 0
            execute("cid", "module", "cp", None, None, True)
            self.assertEqual("VERIFY_LOADED", run.call_args.args[0][-1])
            self.assertEqual(b"test\n", run.call_args.kwargs["input"])
            with self.assertRaises(SystemExit):
                execute("cid", "module", "cp", self.record, self.sha, True)
            with self.assertRaises(SystemExit):
                execute("cid", "module", "cp", None, None, False)
            run.assert_called_once()


class T05AuditTest(unittest.TestCase):
    def setUp(self):
        a, b = dict(id="a", revision=1), dict(id="b", revision=1)
        # 两路前两名相反，RRF 同分按 ID 排序；过期命中不占有效排名。
        score = 1 / 61 + 1 / 62
        hits = [dict(documentId=doc, revision=1, contentHash=doc) for doc in ("a", "b")]
        ranked = [b | dict(rawRerank=.8, relevance=.8), a | dict(rawRerank=.6, relevance=.6)]
        self.trace = dict(requested="HYBRID_RERANK", effective="HYBRID_RERANK", strategy="rrf-v1", error=None,
                          ranks=deepcopy(ranked), observed=dict(
                              attempts=[dict(route="KEYWORD", ranks=[a | dict(keyword=2), b | dict(keyword=1)]),
                                        dict(route="VECTOR", ranks=[dict(id="x", revision=1, vector=.95),
                                                                  b | dict(vector=.9), a | dict(vector=.7)])],
                              visibilityChecks=5, input=hits, output=deepcopy(hits[::-1]), reranked=ranked,
                              fused=[a | dict(keyword=2, vector=.7, fusion=score),
                                     b | dict(keyword=1, vector=.9, fusion=score)]))

    def test_verifies_fusion_rerank_and_exact_prefix(self):
        audit["verify_trace"](self.trace)
        for code, change in (
            ("FUSION_SCORE", lambda t: t["observed"]["fused"][0].update(fusion=.9)),
            ("RERANK_ORDER", lambda t: t["observed"]["reranked"][1].update(rawRerank=.95, relevance=.95)),
            ("RETURN_PREFIX", lambda t: t["ranks"].reverse()),
            ("RERANK_EVIDENCE", lambda t: t["observed"]["output"][0].update(contentHash="other")),
            ("LEDGER", lambda t: t["observed"].update(visibilityChecks=4)),
            ("ROUTES", lambda t: t["observed"]["attempts"].pop()),
        ):
            trace = deepcopy(self.trace)
            change(trace)
            with self.subTest(code=code), self.assertRaisesRegex(ValueError, code):
                audit["verify_trace"](trace)

    def test_score_drift_is_by_candidate_not_position(self):
        a, b = self.trace["ranks"]
        compare = audit["compare"]
        self.assertEqual(("order", 0), compare([a, b], [b, a], "rawRerank"))
        self.assertEqual(("membership", 0), compare([a, b], [a], "rawRerank"))
        self.assertEqual(("same", .8), compare([a], [a | dict(rawRerank=0)], "rawRerank"))
        with self.assertRaisesRegex(ValueError, "DUPLICATE"):
            compare([a, a], [a, b], "rawRerank")


if __name__ == "__main__":
    unittest.main()
