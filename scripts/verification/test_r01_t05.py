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
qwen = runpy.run_path(str(Path(__file__).with_name("r01-t05-qwen.py")))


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

    def test_2560_condition_is_exclusive_and_charges_the_parameter_experiment(self):
        record = self.record | dict(project="bk-rag-dev-r01-t05-qwen03", provider="qwen",
                                    verifiedPair=qwen["BINARY_PAIR"] + ("." + "e"*64)*2,
                                    execution=qwen["BINARY_EXECUTION"], previousAttempts=64, maxAttempts=1236)
        self.assertEqual(qwen["BINARY_EXECUTION"], audit["BINARY_EXECUTION"])
        self.assertEqual(qwen["BINARY_TARGET"], audit["BINARY_TARGET"])
        self.assertEqual("1236", qwen["permit"](record, record["project"], self.sha, 100, True)[3])
        with self.assertRaises(SystemExit):
            qwen["permit"](record, record["project"], self.sha, 100)
        for change in (dict(previousAttempts=4), dict(maxAttempts=1237), dict(execution=qwen["EXECUTION"]),
                       dict(verifiedPair=qwen["PAIR"] + ("." + "e"*64)*2)):
            with self.subTest(change=change), self.assertRaises(SystemExit):
                qwen["permit"](record | change, record["project"], self.sha, 100, True)

    def test_qwen_requires_approved_pair_project_and_remaining_budget(self):
        record = self.record | dict(project="bk-rag-dev-r01-t05-qwen01", provider="qwen",
                                    verifiedPair=qwen["PAIR"] + ("." + "a"*64)*2,
                                    execution=qwen["EXECUTION"], previousAttempts=4, maxAttempts=1296)
        check = lambda row: qwen["permit"](row, record["project"], self.sha, 100)
        self.assertEqual("1296", check(record)[3])
        for change in (dict(project="bk-rag-dev-r01"), dict(verifiedPair=qwen["PAIR"]), dict(maxAttempts=1297),
                       dict(previousAttempts=0), dict(provider="other"), dict(execution="x"), dict(freeQuota=1)):
            with self.subTest(change=change), self.assertRaises(SystemExit):
                check(record | change)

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
        hits = [dict(documentId=doc, revision=1, contentHash=doc, retained=["x", "y"]) for doc in ("a", "b")]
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

    def test_java_drift_categories_cover_off_page_evidence_and_repeated_documents(self):
        diff = audit["hit_drift"]
        pool = [dict(documentId=str(i), revision=1, contentHash="a", retained=["x", "y"]) for i in range(6)]
        changed = pool[:5] + [pool[5] | dict(revision=2, contentHash="b", retained=["x"])]
        self.assertEqual({"REVISION", "CONTENT_HASH", "EVIDENCE"}, diff(pool, changed))
        self.assertEqual({"RANK_ORDER", "REVISION", "CONTENT_HASH", "EVIDENCE"}, diff(pool, changed[::-1]))
        self.assertEqual({"CANDIDATES", "REVISION", "CONTENT_HASH", "EVIDENCE"}, diff(pool, changed[1:]))
        self.assertEqual(set(), diff(pool, [row | dict(retained=["y", "x"]) for row in pool]))
        # 同一文档的两个修订按出现顺序逐个配对，不能覆盖前一个。
        twice = [pool[0], pool[0] | dict(revision=2)]
        self.assertEqual({"REVISION"}, diff(twice, twice[::-1]))

    def test_return_change_separates_score_crossings_ties_and_changed_pools(self):
        explain = audit["return_change"]
        pool = [dict(id=str(i), revision=1, rawRerank=(9-i)/10) for i in range(6)]
        other = deepcopy(pool)
        other[5]["rawRerank"] = .55
        other[4], other[5] = other[5], other[4]
        self.assertEqual("membershipCrossing", explain(pool, other, set()))
        self.assertEqual("poolChanged", explain(pool, other, {"REVISION"}))
        self.assertEqual("poolChanged", explain(pool, other, {"EVIDENCE"}))
        pool[5]["rawRerank"] = .5
        self.assertEqual("membershipTie", explain(pool, other, set()))
        self.assertEqual("orderCrossing", explain(pool[:5], [pool[1] | dict(rawRerank=.95), pool[0]] + pool[2:5], set()))
        self.assertEqual("orderTie", explain(pool[1:], other[1:], set()))
        self.assertEqual("membershipMixed", explain(
            pool + [dict(id="6", revision=1, rawRerank=.3)],
            pool[:3] + [other[4] | dict(rawRerank=.8), dict(id="6", revision=1, rawRerank=.7)] + pool[3:5],
            set()))

    def test_evidence_only_drift_blocks_cli_even_with_identical_ranks(self):
        root = Path("reports")
        loaded = dict(documents=120, keywords=110, vectors=110, applied=100, tombstones=10, lag=5, stale=5)
        settings = dict(base=audit["BASE"], watermark=sha256(json.dumps(loaded).encode()).hexdigest())
        data = {root / "conditions.json": settings, root / "loaded.json": loaded}
        conditions = sha256(json.dumps(settings).encode()).hexdigest() + "-legacy"
        for i in (1, 2):
            folder = root / f"legacy-{i}"
            data[folder / "watermarks.json"] = [loaded, loaded]
            traces = [deepcopy(self.trace) | dict(requestId=str(j), rpcRequestId=f"{i}-{j}",
                      elapsedNanos=10, stages=[]) for j in range(120)]
            data[folder / "traces.json"] = traces
            for t in traces:
                t["observed"]["visibilityNanos"] = 1
            if i == 2:
                for key in ("input", "output"):
                    for row in traces[0]["observed"][key]:
                        row.update(retained=["x"], contentHash="changed")
                    for row in traces[1]["observed"][key]:
                        row["retained"].reverse()
            for stage in audit["STAGES"]:
                field = "input" if stage == "RECALL" else "output"
                outcomes = [dict(requestId=t["requestId"], hits=t["observed"][field], error=None,
                                 claimedComplete=None) for t in traces]
                data[folder / f"{stage}.json"] = dict(runId=str(i), sourceSha=audit["BASE"], stage=stage,
                    strategy="A", dataset=audit["DEV"], k=5, conditions=conditions, outcomes=outcomes)
                data[root / f"legacy-{stage}-repeat.json"] = dict(count=120, firstFailures=0, secondFailures=0,
                    firstViolations=0, secondViolations=0, differences={"0": ["EVIDENCE", "CONTENT_HASH"]})
        with patch.object(Path, "read_bytes", lambda path: json.dumps(data[path]).encode()):
            report = audit["audit"](root, "legacy")
            self.assertEqual(120, report["drift"]["RETURN"]["same"])
            self.assertEqual(119, report["sameRerankInput"]["questions"])
            self.assertEqual(dict(questions=1, reasons={"CONTENT_HASH": 1, "EVIDENCE": 1}),
                             report["repeatDifferences"]["RETURN"])
            self.assertEqual({}, report["returnChanges"])
            self.assertEqual(2, audit["exit_code"](report))
            for bad in ({}, {"0": ["EVIDENCE"]}, {"0": ["EVIDENCE", "CONTENT_HASH", "EVIDENCE"]}):
                data[root / "legacy-RETURN-repeat.json"]["differences"] = bad
                with self.subTest(bad=bad), self.assertRaisesRegex(ValueError, "REPEAT_MISMATCH"):
                    audit["audit"](root, "legacy")
            for stage in audit["STAGES"]:
                data[root / f"legacy-{stage}-repeat.json"]["differences"] = {}
            for field in ("input", "output"):
                for row in traces[0]["observed"][field]:
                    row.update(retained=["y", "x"], contentHash=row["documentId"])
            self.assertEqual(0, audit["exit_code"](audit["audit"](root, "legacy")))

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

    def parse_calls(self, events, qwen_mode=False):
        lines = "".join(json.dumps(e) + "\n" for e in events)
        with patch.object(Path, "read_text", return_value="t EMBED_QUERY 100\nt RERANK_QUERY 300\n"), \
                patch.object(Path, "open", return_value=io.StringIO(lines)):
            return audit["call_log"](Path("."), 1300, qwen_mode)

    def test_qwen_raw_numbers_must_be_linked_to_the_same_request_and_observed_float_vector(self):
        check = audit["vector_check"]
        first = {}
        req = dict(purpose="EMBED_QUERY", requestSha256="a"*64)
        evidence = dict(decimalSha256="b"*64, referenceSha256="c"*64, directFloatSha256="c"*64,
                        firstCallId=1, changedComponents=0, maxAbsDelta=0)
        out = dict(callId=1, vectorSha256="c"*64, vectorCheck=evidence)
        self.assertFalse(check(req, out, first))
        self.assertFalse(check(req, out | dict(callId=2), first))
        changed = dict(decimalSha256="e"*64, referenceSha256="f"*64, changedComponents=1, maxAbsDelta=1e-8)
        self.assertTrue(check(req, dict(callId=3, vectorSha256="f"*64, vectorCheck=evidence | changed), first))
        for invalid in (dict(referenceSha256="9"*64), dict(decimalSha256="bad"), dict(firstCallId=2),
                        dict(changedComponents=1), dict(maxAbsDelta=0.1), dict(maxAbsDelta=float("nan"))):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                check(req, out | dict(callId=4, vectorCheck=evidence | invalid), first)

    def test_stopped_embedding_must_be_the_first_change_and_last_record_before_milvus(self):
        settings = dict(base=audit["BASE"], execution=audit["QWEN_EXECUTION"],
                        modelEvidence=audit["QWEN_EVIDENCE"], budget=2)
        calls = {}
        for index in (1, 2):
            call = {e["phase"]: e for e in self.calls()[:5 if index == 1 else 3]}
            for event in call.values():
                event.update(callId=index, rpcRequestId=str(index))
            call["REQUEST"].update(clientRequestId=str(index), model="qwen3.7-text-embedding")
            digest = ("b" if index == 1 else "c") * 64
            call["OUTPUT"].update(clientRequestId=str(index), responseSha256="e"*64,
                responseIdSha256=str(index)*64, vectorSha256=digest, vectorCheck=dict(
                    referenceSha256=digest, directFloatSha256=digest, decimalSha256=digest,
                    firstCallId=1, changedComponents=index-1, maxAbsDelta=(index-1)*1e-9))
            if index == 1:
                call["MILVUS_REQUEST"].update(collection=audit["QWEN_TARGET"])
            calls[index] = call
        stop = audit["stopped_embedding"]
        last = dict(requestId="dev", error="ENDPOINT_POLICY_DENIED", rpcRequestId="2", ranks=[])
        with patch.dict(stop.__globals__, read=lambda _: settings,
                        read_calls=lambda *_: (["t EMBED_QUERY 100"]*2, calls)), \
                patch.object(Path, "is_file", return_value=True), \
                patch.object(Path, "read_text", return_value=json.dumps(last)):
            result = stop(Path("."), "versioned")
            self.assertEqual(("STOPPED", 1, 2, True), (result["status"], result["firstCall"],
                                                       result["stoppedCall"], result["decimalChanged"]))
            with self.assertRaisesRegex(ValueError, "INCOMPLETE_CALL"):
                audit["validate_call"](calls[2], "t EMBED_QUERY 100", True)
            calls[2]["MILVUS_REQUEST"] = calls[1]["MILVUS_REQUEST"]
            with self.assertRaisesRegex(ValueError, "EXPECTED_PRE_MILVUS_STOP"):
                stop(Path("."), "versioned")
            del calls[2]["MILVUS_REQUEST"]
            calls[2]["OUTPUT"].update(vectorSha256="b"*64, vectorCheck=calls[1]["OUTPUT"]["vectorCheck"])
            with self.assertRaisesRegex(ValueError, "UNEXPECTED_DRIFT_POSITION"):
                stop(Path("."), "versioned")

    def test_binary_evidence_refuses_old_collection_dimension_and_nonmatching_raw_bytes(self):
        call = {e["phase"]: e for e in self.calls()[:5]}
        req, out, sdk = call["REQUEST"], call["OUTPUT"], call["MILVUS_REQUEST"]
        req.update(clientRequestId="client", model="qwen3.7-text-embedding")
        out.update(clientRequestId="client", size=2560, responseSha256="d"*64, responseIdSha256="f"*64,
                   vectorCheck=dict(rawSha256="e"*64, referenceSha256=out["vectorSha256"],
                                    firstCallId=1, changedComponents=0, maxAbsDelta=0))
        sdk.update(collection=audit["BINARY_TARGET"])
        line = "t EMBED_QUERY 100"
        audit["validate_call"](call, line, True, True)
        first = {}
        self.assertFalse(audit["vector_check"](req, out, first, True))
        with self.assertRaisesRegex(ValueError, "BINARY_VECTOR_MISMATCH"):
            audit["vector_check"](req, out | dict(vectorCheck=out["vectorCheck"] | dict(rawSha256="a"*64)), first, True)
        with self.assertRaisesRegex(ValueError, "CALL_OUTPUT"):
            audit["validate_call"](call, line, True)
        sdk.update(collection=audit["QWEN_TARGET"])
        with self.assertRaisesRegex(ValueError, "MILVUS_SETTINGS"):
            audit["validate_call"](call, line, True, True)
        out.update(size=1024)
        with self.assertRaisesRegex(ValueError, "CALL_OUTPUT"):
            audit["validate_call"](call, line, True, True)

    def test_qwen_numeric_drift_stops_even_when_every_candidate_matches(self):
        report = dict(repeatDifferences={s: dict(questions=0) for s in audit["STAGES"]},
                      modelEvidence=dict(numericDrift={}))
        self.assertEqual(0, audit["exit_code"](report))
        for purpose in ("EMBED_QUERY", "RERANK_QUERY", "EMBED_PROBE", "RERANK_PROBE", "EMBED_DOCUMENT"):
            report["modelEvidence"]["numericDrift"] = {purpose: 1}
            self.assertEqual(2, audit["exit_code"](report))

    def test_qwen_checks_target_and_request_response_link_without_accepting_old_calls(self):
        self.assertEqual(qwen["TARGET"], audit["QWEN_TARGET"])
        self.assertEqual(qwen["EXECUTION"], audit["QWEN_EXECUTION"])
        events = self.calls()
        with self.assertRaisesRegex(ValueError, "CALL_MODEL"):
            self.parse_calls(events, True)
        for row in events:
            if row["phase"] == "REQUEST":
                row.update(model=qwen["MAPPING"][row["model"]], clientRequestId=str(row["callId"]))
            if row["phase"] == "OUTPUT":
                row.update(clientRequestId=str(row["callId"]), responseSha256="a"*64,
                           responseIdSha256=str(row["callId"])*64)
            if row["phase"] == "MILVUS_REQUEST":
                row.update(collection=qwen["TARGET"])
        self.parse_calls(events, True)
        with self.assertRaisesRegex(ValueError, "CALL_MODEL"):
            self.parse_calls(events)
        for index, change in ((2, dict(clientRequestId="other")), (3, dict(collection="old")),
                              (-1, dict(responseSha256="")), (-1, dict(responseIdSha256="1"*64))):
            modified = deepcopy(events)
            modified[index].update(change)
            with self.subTest(change=change), self.assertRaises(ValueError):
                self.parse_calls(modified, True)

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
