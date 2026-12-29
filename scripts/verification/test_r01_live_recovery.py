"""复核候选与重启的离线反例，不访问 r01、真实凭据或模型。"""
import copy
from pathlib import Path
import runpy
import unittest
from unittest.mock import patch

R = runpy.run_path(str(Path(__file__).with_name("r01_live_recovery.py")))
Q = runpy.run_path(str(Path(__file__).with_name("r01_qwen_callback.py")))


class RecoveryTest(unittest.TestCase):
    def clients(self):
        rows = {}
        for app, anchor in R["ANCHORS"].items():
            provides = {anchor}
            if app == "rag-service":
                provides.update((k, 20898) for k in R["MATRIX"])
            rows[app] = (provides, {n for n, apps in R["MATRIX"].items() if app in apps})
        return rows

    def test_provider_self_subscription_is_not_a_consumer(self):
        clients = self.clients()
        clients["rag-service"][1].update(R["MATRIX"])
        self.assertEqual(R["MATRIX"], R["matrix"](clients.values()))
        clients["memory-service"][1].remove("MemoryRagRetrievalRpcService")
        with self.assertRaisesRegex(ValueError, "SUBSCRIPTION_DRIFT"):
            R["matrix"](clients.values())

    def test_same_address_must_not_merge_clients(self):
        clients = self.clients()
        clients["agent-service"][0].update(clients["listing-master-service"][0])
        with self.assertRaisesRegex(ValueError, "AMBIGUOUS_CLIENT"):
            R["matrix"](clients.values())

    def test_wrong_port_and_missing_export_block(self):
        clients = self.clients()
        clients["rag-service"][0].remove(("RagIndexRpcService", 20898))
        clients["rag-service"][0].add(("RagIndexRpcService", 20899))
        with self.assertRaisesRegex(ValueError, "MISSING_EXPORT"):
            R["matrix"](clients.values())

    def test_only_rag_start_can_change(self):
        before = dict(existing={"rag-service": dict(startedAt="a", image="1", oom="false"),
                                "auth-service": dict(startedAt="a")}, snapshot="a", matrix=R["MATRIX"])
        after = copy.deepcopy(before)
        after["existing"]["rag-service"]["startedAt"] = "b"
        R["stable"](before, after)
        for service, attr in [("auth-service", "startedAt"), ("rag-service", "image"), ("rag-service", "oom")]:
            bad = copy.deepcopy(after)
            bad["existing"][service][attr] = "changed"
            with self.assertRaises(ValueError):
                R["stable"](before, bad)
        for bad in [before, dict(after, matrix={}), dict(after, snapshot="b")]:
            with self.assertRaises(ValueError):
                R["stable"](before, bad)


class CallbackTest(unittest.TestCase):
    def test_cross_run_or_promoted_receipts_are_rejected(self):
        jars = {name: name for name in R["ANCHORS"]}
        content = dict(parent="A", candidate=R["LIVE"]["CANDIDATE"], originalCandidate=jars,
                       authorized=False, baselineReplaced=False, status="REVIEW_REQUIRED")
        snapshot = dict(parent="A", candidate=content["candidate"], authorized=False, status="BLOCKED",
                        existing={"rag-service": dict(startedAt="a")}, matrix=R["MATRIX"],
                        services={name: dict(jar=name) for name in R["P"]["PORTS"]})
        before = dict(authorized=False, before=copy.deepcopy(snapshot))
        snapshot["existing"]["rag-service"]["startedAt"] = "b"
        recovery = dict(authorized=False, status="BLOCKED", snapshot=snapshot, requestedRestarts=1,
                        samples=[dict(health="healthy")], final=dict(oomKills=0), recoverySeconds=1, verifiedSeconds=2)
        callback = dict(authorized=False, status="BLOCKED", candidate=content["candidate"], automaticCallback=True,
                        cleanup=True, existingUnchanged=True, temporaryLedger="H2", target=Q["DEST"],
                        observed=dict(es=1, milvus=1), digests=dict(jar="rag-service"), evidence=["partial"], hash="h")
        for change, cause in [({"candidate": "other"}, "CANDIDATE_DRIFT"), ({"authorized": True}, "GATE_DRIFT"),
                              ({"digests": {"jar": "other"}}, "RUNTIME_JAR_DRIFT"),
                              ({"cleanup": False}, "CALLBACK_INCOMPLETE"), ({"evidence": []}, "CALLBACK_INCOMPLETE"),
                              ({}, "INCOMPLETE")]:
            with self.subTest(change=change), self.assertRaisesRegex(ValueError, cause):
                R["correlate"](content, before, recovery, dict(callback, **change), ["partial"])

    def test_memory_only_ledger_and_disabled_writers(self):
        config = Q["yaml"].safe_load(Q["configuration"]())
        self.assertTrue(config["spring"]["datasource"]["url"].startswith("jdbc:h2:mem:"))
        self.assertFalse(config["rag"]["index"]["worker"]["enabled"])
        self.assertFalse(config["dubbo"]["provider"]["export"])
        self.assertEqual(2, Q["schema"]().count(b"CREATE TABLE"))
        self.assertIn(b"listing_vector_sha256", Q["schema"]())

    def test_cannot_delete_foreign_projection(self):
        event = dict(documentId="a", revision=1, contentHash="hash")
        row = dict(documentId="a", projectionVersion=1, contentHash="hash")
        Q["verify_metadata"](row, event)
        for k in row:
            with self.assertRaises(ValueError):
                Q["verify_metadata"](dict(row, **{k: "b"}), event)
        with patch.dict(Q["clear_targets"].__globals__, stores=lambda _: {"es": "other"}):
            with self.assertRaisesRegex(ValueError, "TARGET_CHANGED"):
                Q["clear_targets"]("cid", {"es": "ours"}, event)

    def test_no_false_positives_from_empty_or_unrelated_callbacks(self):
        log = ["READY"]
        for op in ("PROBE_VECTOR", "PROBE_RANK", "DOCUMENT"):
            log.extend(["SEND " + op + " " + "a" * 64, "REPLY " + op + " 200 " + "b" * 64])
        log.extend(["INDEX APPLIED null null", "VECTOR " + "b" * 64])
        log.extend(["CALLBACK one 1 hash", "RESULT CURRENT one 1 1 1", "RESULT OTHER two 0 -1 0",
                    "WAIT_CLEAN", "CALLBACK three 0 hash", "RESULT WITHDRAWN three 1 0 0", "VERIFIED"])
        event = {"contentHash": "hash"}
        Q["validate"](log, event)
        for index, value in [(2, "REPLY PROBE_VECTOR 403 upstream"), (9, "CALLBACK two 1 hash"),
                             (14, "RESULT WITHDRAWN three 0 -1 0"), (13, "CALLBACK three 0 other"),
                             (7, "INDEX RETRY_PENDING null null"), (8, "VECTOR absent")]:
            bad = log.copy()
            bad[index] = value
            with self.assertRaises(ValueError):
                Q["validate"](bad, event)
        with self.assertRaises(ValueError):
            Q["validate"](["SEND DOCUMENT hash"] + log, event)


if __name__ == "__main__":
    unittest.main()
