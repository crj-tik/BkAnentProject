"""T23 只使用匿名合成证据。单独验证审核失败、停止、复验和本地边界。"""
from copy import deepcopy
from datetime import date
import json
from pathlib import Path
import runpy
import tempfile
import unittest

HERE = Path(__file__).resolve().parent
RUN = runpy.run_path(str(HERE / "run.py"))
RULES = RUN["GATE"]
EXAMPLE = runpy.run_path(str(HERE / "example.py"))
scenario = EXAMPLE["scenario"]
bundle = EXAMPLE["bundle"]
Invalid = RULES["Invalid"]


class GateTest(unittest.TestCase):
    def check(self, attempts, expected, reason=None):
        decision = RULES["rehearse"](attempts)
        self.assertEqual(expected, decision["outcome"], decision)
        self.assertFalse(decision["formalT23Passed"] or decision["t24Allowed"] or decision["rolloutAllowed"])
        self.assertEqual(0, decision["formalRetriesConsumed"])
        if reason:
            self.assertIn(reason, decision["reasons"])
        return decision

    def test_rehearsal_only_accepts_full_evidence_and_does_not_issue_release(self):
        decision = self.check([bundle()], "WOULD_ALLOW_T24")
        self.assertEqual({"versioned"}, set(decision["quality"]))
        self.assertGreater(decision["quality"]["versioned"]["lower95"], 0)
        self.assertEqual(decision, self.check([bundle()], "WOULD_ALLOW_T24"))

    def test_missing_duplicate_order_round_and_identity_mismatches(self):
        for task in range(3):
            b = bundle()
            row = b["reports"].pop(task)
            self.check([b], "BLOCKED", row["task"] + "_MISSING")
            b["reports"].extend([row, row])
            self.check([b], "BLOCKED", "REPORT_SET_INVALID")
        for key in bundle()["request"]["identity"]:
            b = bundle()
            b["reports"][0]["actual"][key] = "changed"
            self.check([b], "BLOCKED", "T20_IDENTITY_MISMATCH")
        for key, value in (("ticket", "other"), ("round", 2), ("round", True),
                           ("mode", "LOCAL_DEV"), ("manifest", RULES["DEV"])):
            b = bundle()
            b["reports"][1][key] = value
            self.check([b], "BLOCKED")

    def test_missing_prerequisite_authorization_or_source_evidence(self):
        for task in bundle()["request"]["prerequisites"]:
            b = bundle()
            del b["request"]["prerequisites"][task]
            self.check([b], "BLOCKED", task + "_NOT_ACCEPTED")
        for index in range(3):
            b = bundle()
            del b["reports"][index]["results"]["versioned"]
            self.check([b], "BLOCKED")
        b = bundle()
        b["reports"][0]["results"]["versioned"]["skipped"] = 1
        self.check([b], "CORRECT_ONCE", "T20_EXECUTION_versioned")

    def test_shared_environment_requires_restoration_and_nonoverlap(self):
        for key, value in (("restored", False), ("isolated", False), ("contended", True), ("after", "c"*64)):
            b = bundle()
            b["reports"][0]["environment"][key] = value
            self.check([b], "BLOCKED", "T20_ENVIRONMENT")
        b = bundle()
        b["reports"][0]["end"] = b["reports"][1]["end"]
        self.check([b], "BLOCKED", "SHARED_WINDOW")
        b["reports"][0]["environment"]["resource"] = "other"
        self.check([b], "WOULD_ALLOW_T24")
        b["reports"][2]["environment"].update(before="a"*64, after="a"*64)
        self.check([b], "BLOCKED", "INITIAL_STATE_CHANGED")

    def test_hard_violations_are_never_averaged(self):
        for key in RULES["VIOLATIONS"]:
            b = bundle()
            b["reports"][0]["results"]["versioned"]["violations"][key] = 1
            self.check([b], "CORRECT_ONCE", "T20_HARD_VIOLATION_versioned")
        b = bundle()
        b["reports"][0]["results"]["versioned"]["permitBeforeRerank"] = False
        b["request"]["withinScope"] = False
        self.check([b], "STOP", "T20_permitBeforeRerank_versioned")

    def test_quality_needs_positive_lower_bound_and_both_target_groups(self):
        b = bundle()
        groups = b["reports"][1]["results"]["versioned"]["groups"]
        for name in ("same", "independent"):
            for i, row in enumerate(groups[name]["families"]):
                row["F"] = 2 if i == 0 else 1
        result = self.check([b], "CORRECT_ONCE", "T21_CI_LOWER_versioned")
        self.assertNotIn("T21_GAIN_versioned", result["reasons"])
        groups["same"]["families"][0]["F"] = 0
        result = self.check([b], "CORRECT_ONCE", "T21_same_LOSS_versioned")
        self.assertIn("T21_GAIN_versioned", result["reasons"])
        groups["same"]["families"].pop()
        self.check([b], "BLOCKED", "T21_DENOMINATOR")

    def test_rank_tolerance_ceiling_and_dropped_samples(self):
        b = bundle()
        groups = b["reports"][1]["results"]["versioned"]["groups"]
        groups["filter"]["recall5"]["F"] = .789999
        self.check([b], "CORRECT_ONCE", "T21_filter_recall5_versioned")
        for name in ("same", "independent"):
            for row in groups[name]["families"]:
                row.update(A=2, F=2)
        self.check([b], "STOP", "T21_CEILING_versioned")
        groups["same"]["failed"] = 1
        self.check([b], "BLOCKED")

    def test_latency_budgets_timeouts_and_failures(self):
        self.check(scenario("correct"), "CORRECT_ONCE", "T22_memory_p99Ns_versioned")
        b = bundle()
        metrics = b["reports"][2]["results"]["versioned"]
        metrics["used"]["sql"] += 1
        metrics["listing"]["F"].update(errors=1, timeouts=1, p95Ns=11001)
        metrics["faults"]["permit"] = False
        decision = self.check([b], "CORRECT_ONCE")
        for reason in ("BUDGET_sql", "listing_timeouts", "listing_errors", "listing_p95Ns", "permit"):
            self.assertIn("T22_" + reason + "_versioned", decision["reasons"])
        metrics["memory"]["rounds"][0] = 99
        self.check([b], "BLOCKED", "T22_LOAD_INCOMPLETE")

    def test_budget_fingerprint_and_double_use_of_first_group(self):
        b = bundle()
        b["request"]["budget"]["bytes"] *= 2
        self.check([b], "BLOCKED", "T05_BUDGET_MISMATCH")
        b = bundle()
        b["request"]["correctionsUsed"] = 1
        self.check([b], "BLOCKED", "ATTEMPT_MISMATCH")
        self.check([bundle(True)], "BLOCKED", "ATTEMPT_MISMATCH")
        self.check([bundle(), bundle()], "STOP", "RETRY_NOT_AUTHORIZED")

    def test_retry_requires_separate_evidence_and_no_second_correction(self):
        self.check(scenario("retry"), "WOULD_ALLOW_T24")
        self.check(scenario("stop"), "STOP", "T21_INSUFFICIENT")
        self.check(scenario("retry") + [bundle(True)], "STOP", "ATTEMPT_LIMIT")
        for field in ("ticket", "parent", "group", "correctionsUsed"):
            attempts = scenario("retry")
            attempts[1]["request"][field] = attempts[0]["request"][field]
            self.check(attempts, "STOP")
        self.check([bundle(), bundle(True)], "STOP", "RETRY_NOT_AUTHORIZED")
        attempts = scenario("retry")
        attempts[1]["reports"][1]["manifest"] = RULES["SEALED"]["first"]
        self.check(attempts, "STOP", "T21_MANIFEST")
        attempts = scenario("retry")
        attempts[1]["reports"][2] = deepcopy(attempts[0]["reports"][2])
        self.check(attempts, "STOP", "RETRY_WINDOW_INVALID")
        attempts[1]["reports"][2].update(start="2026-01-01T06:00:00Z", end="2026-01-01T07:00:00Z")
        self.check(attempts, "STOP", "T22_ORDER_MISMATCH")
        attempts = scenario("retry")
        attempts[1]["request"]["budget"]["sql"] += 1
        self.check(attempts, "STOP", "RETRY_FREEZE_CHANGED")
        attempts = scenario("retry")
        attempts[1]["reports"][0]["status"] = "FAIL"
        self.check(attempts, "STOP", "T20_FAILED")


class LocalReviewTest(unittest.TestCase):
    def setUp(self):
        day = RUN["COLLECT"]["ROOT"] / ".work" / date.today().isoformat()
        day.mkdir(parents=True, exist_ok=True)
        folder = tempfile.TemporaryDirectory(dir=day, prefix="t23-test-")
        self.addCleanup(folder.cleanup)
        self.path = Path(folder.name)

    def test_digest_changed_duplicate_keys_and_nonfinite_numbers(self):
        path = self.path / "receipt.json"
        for raw in ('{"exit":0,"exit":1}', '{"rate":NaN}', '{"rate":Infinity}'):
            path.write_text(raw, encoding="utf-8")
            with self.assertRaises(Invalid):
                RUN["read"](path)
        path.write_text("{}", encoding="utf-8")
        with self.assertRaisesRegex(Invalid, "DIGEST_MISMATCH"):
            RUN["read"](path, "a"*64)
        with self.assertRaisesRegex(Invalid, "MISSING_EVIDENCE"):
            RUN["review"](self.path, "a"*64)

    def test_checks_candidate_and_mode_before_accepting_any_scores(self):
        req = bundle()["request"]
        req.update(mode="LOCAL_DEV")
        req["identity"]["harness"] = "f"*64
        hashes = {}
        for task in ("request", "T20", "T22"):
            if task == "request":
                value = req
            else:
                value = dict(mode="LOCAL_DEV", ticket=req["ticket"], round=1, task=task,
                             requested=req["identity"], actual=req["identity"], exitCode=0,
                             manifests=[RULES["DEV"]], classes=("a" if task == "T20" else "b")*64,
                             start="2026-01-01T01:00:00Z" if task == "T20" else "2026-01-01T03:00:00Z",
                             end="2026-01-01T02:00:00Z" if task == "T20" else "2026-01-01T04:00:00Z")
            file = self.path / (task + ".json")
            RUN["COLLECT"]["save"](file, value)
            hashes[task] = RUN["COLLECT"]["sha"](file)
        path = self.path / "manifest.json"
        RUN["COLLECT"]["save"](path, hashes)
        expected = RUN["COLLECT"]["sha"](path)
        with self.assertRaisesRegex(Invalid, "CANDIDATE_MISMATCH"):
            RUN["review"](self.path, expected)
        (self.path / "T21.json").write_text("{}", encoding="utf-8")
        with self.assertRaisesRegex(Invalid, "LOCAL_REPORT_SET"):
            RUN["review"](self.path, expected)

    def test_summary_only_or_missing_client_proof_is_not_a_pass(self):
        with self.assertRaisesRegex(Invalid, "T22_INCOMPLETE"):
            RUN["replay"](self.path, {"raw": {"summary.json": "0"*64}})
        with self.assertRaisesRegex(Invalid, "T20_SUITE"):
            RUN["matrix"]({"checks": ["T19 baseline=" + RULES["BASE"], "T20 PASS"]})


if __name__ == "__main__":
    unittest.main()
