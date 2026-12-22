"""T05 的参数和轨迹检查不访问 Docker 或解析运行凭据。"""
from copy import deepcopy
from hashlib import sha256
import io
import json
import struct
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

    def with_models(self):
        trace = deepcopy(self.trace)
        trace["observed"].update(
            modelAttempts=dict(embeddings=2, reranks=2),
            modelEvidence=dict(embeddingRequests=["a" * 64], queryVectors=["b" * 64],
                               rerankRequests=["c" * 64]))
        return trace

    def calls(self):
        events = []

        def add(key, phase, **fields):
            events.append(dict(callId=key, phase=phase, rpcRequestId="rpc", **fields))

        add(1, "REQUEST", purpose="EMBED_QUERY", model="BAAI/bge-m3", requestBytes=100, requestSha256="a"*64)
        add(1, "HTTP", httpStatus=200, nanos=2)
        add(1, "OUTPUT", size=1024, vectorSha256="b"*64, nanos=3)
        add(1, "MILVUS_REQUEST", vectorSha256="b"*64, database="default", field="embedding", topK=100,
            collection="rag_listing_knowledge_sf_bge_m3_v1", metric="COSINE", consistency="STRONG",
            paramsSha256=None, filterSha256="e"*64)
        add(1, "MILVUS_RESULT", success=True, sdkStatus=0, serverCode=0, errorCode=0, hits=3, numQueries=1,
            idsSha256="f"*64, scoresSha256="d"*64, nanos=2)
        add(2, "REQUEST", purpose="RERANK_QUERY", model="BAAI/bge-reranker-v2-m3", requestBytes=300,
            requestSha256="c"*64)
        add(2, "HTTP", httpStatus=200, nanos=3)
        add(2, "OUTPUT", size=2, scoresSha256=sha256(struct.pack(">dd", .6, .8)).hexdigest(), nanos=7)
        return events

    def parse_calls(self, events):
        lines = "".join(json.dumps(e) + "\n" for e in events)
        with patch.object(Path, "read_text", return_value="t EMBED_QUERY 100\nt RERANK_QUERY 300\n"), \
                patch.object(Path, "open", return_value=io.StringIO(lines)):
            return audit["call_log"](Path("."), 1300)

    def test_call_chain_is_bound_to_original_model_output_and_sdk_parameters(self):
        calls, summary = self.parse_calls(self.calls())
        self.assertEqual(1, summary["EMBED_QUERY"]["attempts"])
        t = self.with_models()
        t["observed"]["modelAttempts"] = dict(embeddings=1, reranks=1)
        entry = audit["bind_calls"](t, calls["rpc"])
        right, stats = deepcopy(entry), {}
        right["MILVUS_RESULT"]["idsSha256"] = "9"*64
        right["MILVUS_REQUEST"]["at"] = "other"
        audit["compare_milvus"](stats, entry, right)
        self.assertEqual(1, stats["sameSettingsSameVector"]["orderedIdsChanged"])
        right["MILVUS_REQUEST"]["vectorSha256"] = "1"*64
        audit["compare_milvus"](stats, entry, right)
        self.assertEqual(1, stats["sameSettingsChangedVector"]["questions"])
        right["MILVUS_REQUEST"]["filterSha256"] = "2"*64
        audit["compare_milvus"](stats, entry, right)
        self.assertEqual(1, stats["settingsChanged"]["questions"])
        t["observed"]["reranked"][0]["rawRerank"] = .81
        with self.assertRaisesRegex(ValueError, "RERANK_BINDING"):
            audit["bind_calls"](t, calls["rpc"])
        t["observed"]["modelEvidence"]["queryVectors"] = ["a"*64]
        with self.assertRaisesRegex(ValueError, "EMBED_BINDING"):
            audit["bind_calls"](t, calls["rpc"])

    def test_same_request_is_compared_across_rpc_ids_and_probes_are_separate(self):
        events = self.calls()
        other = [row | dict(callId=row["callId"] + 2, rpcRequestId="second") for row in events]
        other[2]["vectorSha256"] = other[3]["vectorSha256"] = "9"*64
        other[-1]["scoresSha256"] = "1"*64
        probe = [row | dict(callId=5, rpcRequestId=None) for row in events[:3]]
        probe[0]["purpose"] = "EMBED_PROBE"
        lines = "".join(json.dumps(e) + "\n" for e in events + other + probe)
        ledger = "t EMBED_QUERY 100\nt RERANK_QUERY 300\n" * 2 + "t EMBED_PROBE 100\n"
        with patch.object(Path, "read_text", return_value=ledger), \
                patch.object(Path, "open", return_value=io.StringIO(lines)):
            by_rpc, summary = audit["call_log"](Path("."), 5)
        self.assertEqual({"rpc", "second"}, set(by_rpc))
        for purpose in ("EMBED_QUERY", "RERANK_QUERY"):
            self.assertEqual(dict(attempts=2, repeatedInputs=1, changedOutputs=1), summary[purpose])
        self.assertEqual(dict(attempts=1, repeatedInputs=0, changedOutputs=0), summary["EMBED_PROBE"])

    def test_rejects_incomplete_duplicate_cross_rpc_and_invalid_results(self):
        for change, code in (
            (lambda e: e.pop(), "INCOMPLETE_CALL"),
            (lambda e: e.append(e[-1]), "CALL_PHASE"),
            (lambda e: e[2].update(rpcRequestId="other"), "CALL_RPC"),
            (lambda e: e[0].update(requestBytes=50), "CALL_BUDGET"),
            (lambda e: e[3].update(vectorSha256="a"*64), "MILVUS_VECTOR"),
            (lambda e: e[4].update(serverCode=5), "MILVUS_STATUS"),
            (lambda e: e[4].update(success=False), "MILVUS_STATUS"),
            (lambda e: e[6].update(httpStatus=429), "HTTP_FAILURE"),
        ):
            events = self.calls()
            change(events)
            with self.subTest(code=code), self.assertRaisesRegex(ValueError, code):
                self.parse_calls(events)

    def test_separates_vector_drift_from_route_drift_and_rerank_input_changes(self):
        stats = dict(embedding={}, rerank={})
        x, y = self.with_models(), self.with_models()
        changes = dict(VECTOR=("order", .01), RERANK=("same", .02), RETURN=("same", .02))

        def observe():
            audit["compare_models"](stats, audit["MODEL_EVIDENCE"], x, y, changes)

        observe()
        self.assertEqual(dict(questions=1, routeScoreChanged=1, routeOrderOrMembersChanged=1),
                         stats["embedding"]["sameRequestSameVector"])
        self.assertEqual(dict(questions=1, rawScoreChanged=1, orderOrMembersChanged=0, returnChanged=0),
                         stats["rerank"]["sameRequestSameEvidence"])
        evidence = y["observed"]["modelEvidence"]
        evidence["queryVectors"] = ["d" * 64]
        evidence["rerankRequests"] = ["e" * 64]
        observe()
        self.assertEqual(1, stats["embedding"]["sameRequestChangedVector"]["questions"])
        self.assertEqual(1, stats["rerank"]["requestChanged"]["questions"])
        evidence["embeddingRequests"] = ["f" * 64]
        evidence["rerankRequests"] = ["c" * 64]
        y["observed"]["input"].reverse()
        observe()
        self.assertEqual(1, stats["embedding"]["requestChanged"]["questions"])
        self.assertEqual(1, stats["rerank"]["sameRequestDifferentEvidence"]["questions"])
        self.assertEqual(1, stats["rerank"]["sameRequestSameEvidence"]["questions"])

    def test_evidence_has_explicit_version_and_one_digest_per_actual_query_call(self):
        parse = audit["model_evidence"]
        schema = audit["MODEL_EVIDENCE"]
        self.assertIsNone(parse(self.trace["observed"], None))
        obs = self.with_models()["observed"]
        for version, data in ((schema, self.trace["observed"]), (None, obs), ("unknown", obs),
                              (schema, obs | dict(modelAttempts=dict(embeddings=0, reranks=1)))):
            with self.subTest(version=version), self.assertRaises(ValueError):
                parse(data, version)
        for change in [dict(queryVectors=[]), dict(queryVectors=["x" * 64]), dict(embeddingRequests=[None]),
                       dict(embeddingRequests=["a" * 64] * 2), dict(rerankRequests=[]), dict(text="extra")]:
            with self.subTest(change=change), self.assertRaises(ValueError):
                parse(obs | dict(modelEvidence=obs["modelEvidence"] | change), schema)
        obs["input"] = []
        with self.assertRaisesRegex(ValueError, "MODEL_DIGEST"):
            parse(obs, schema)
        obs["modelEvidence"]["rerankRequests"] = []
        stats = dict(embedding={}, rerank={})
        audit["compare_models"](stats, schema, dict(observed=obs), dict(observed=obs), dict(VECTOR=("same", 0)))
        self.assertEqual({}, stats["rerank"])


if __name__ == "__main__":
    unittest.main()
