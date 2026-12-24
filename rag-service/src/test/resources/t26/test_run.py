"""仅用合成会话和指标验证本地控制流程。不得用这些回执代替独立验收。"""
from datetime import date
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import patch

RUN = runpy.run_path(str(Path(__file__).with_name("run.py")))
MON = RUN["MONITOR"]
Invalid = MON["RULES"]["Invalid"]
AUTH = MON["AUTH"]
HASH = "a" * 64
REF = {auth: dict(orderedCandidates=HASH) for auth in AUTH}


def signed(percent):
    rows = [dict(auth=auth, slot=i, attempt=attempt, group="same" if i % 2 == 0 else "independent",
                 strategy="listing-gap-v1" if i < percent else "rrf-v1", orderedCandidates=HASH, elapsedNs=100)
            for auth in AUTH for i in range(100) for attempt in (1, 2)]
    memory = {mode: [dict(memoryNs=200, listingNs=300, permit=1, rerank=1, sql=2) for _ in range(100)]
              for mode in AUTH}
    return {"percent": percent, "observations": rows, "protected": memory, "fault": {}}


def assess(percent, scenario="complete", change=None):
    data = {auth: MON["fixture"](percent, auth, scenario if auth == "versioned" else "complete") for auth in AUTH}
    if change:
        change(data["versioned"])
    return MON["assess"](percent, data, {"injectedFault": {}})


class PilotTest(unittest.TestCase):
    def test_only_completed_windows_advance_in_order_and_finally_close(self):
        records = []
        reports, restored = MON["drive"](assess, lambda: records.append("closed") or True)
        self.assertEqual([5, 25, 100], [r["percent"] for r in reports])
        self.assertEqual(["ADVANCE", "ADVANCE", "CLOSE_REHEARSAL"], [r["action"] for r in reports])
        self.assertEqual([100, 500, 2000], [r["simulated"]["legacy"]["enhanced"] for r in reports])
        self.assertEqual(["closed"], records)
        self.assertTrue(restored)

    def test_one_failing_auth_or_protected_group_triggers_rollback_and_no_later_tier(self):
        for case, reason in (("short", "INSUFFICIENT_SAMPLE"), ("memory-tail", "memory_p99Ns"),
                             ("quality", "T21_independent_recall5"), ("budget", "T22_BUDGET_sql"),
                             ("authorization", "T22_HARD_VIOLATION")):
            actions = []
            def step(percent):
                actions.append(percent)
                return assess(percent, case if percent == 25 else "complete")
            with self.subTest(case=case):
                history, _ = MON["drive"](step, lambda: actions.append("restore"))
                self.assertEqual([5, 25, "restore"], actions)
                self.assertEqual("ROLLBACK", history[-1]["action"])
                self.assertIn("versioned/" + reason, history[-1]["reasons"])

    def test_early_window_cannot_advance_and_hard_violation_stops_immediately(self):
        change = lambda data: data.update(end=MON["DAY"] - 1)
        self.assertEqual("WAIT", assess(5, change=change)["action"])
        self.assertEqual("ROLLBACK", assess(5, "authorization", change)["action"])
        with self.assertRaisesRegex(Invalid, "WINDOW_TIME"):
            assess(5, change=lambda data: data.update(end=MON["DAY"] + 1))
        with self.assertRaisesRegex(Invalid, "WINDOW_TIME"):
            assess(25, change=lambda data: data.update(start=0))

    def test_rolls_back_on_exception_missing_proof_or_attempt_to_skip(self):
        for fault in (lambda _: 1 / 0, lambda _: dict(percent=25, action="ADVANCE"),
                      lambda _: dict(percent=5, action="CLOSE_REHEARSAL"), lambda _: dict(percent=5, action="WAIT")):
            actions = []
            with self.assertRaises((Invalid, ZeroDivisionError)):
                MON["drive"](fault, lambda: actions.append("restore"))
            self.assertEqual(["restore"], actions)

    def test_no_automatic_pass_when_recovery_itself_fails(self):
        with self.assertRaisesRegex(RuntimeError, "回切失败"):
            MON["drive"](lambda n: assess(n, "short"), lambda: RUN["check"](False, "回切失败"))
        with self.assertRaisesRegex(RuntimeError, "INCOMPLETE_RECOVERY"):
            RUN["validate_recovery"]({"closed": {}}, {}, {})

    def test_latency_edges_use_raw_nanoseconds_and_include_failures(self):
        for lane, limit in (("pilot", 110000), ("memory", 105000), ("bypass", 105000)):
            def adjust(data):
                for i, row in enumerate(data["observations"]):
                    target = "memory" if i >= 2000 else "pilot" if row[2] else "bypass"
                    if target == lane:
                        row[4] = limit
            self.assertEqual("ADVANCE", assess(5, change=adjust)["action"])
            limit += 1
            result = assess(5, change=adjust)
            self.assertIn("versioned/" + lane + "_p95Ns", result["reasons"])
            self.assertIn("versioned/" + lane + "_p99Ns", result["reasons"])
        for status, reason in (("timeout", "timeouts"), ("rejected", "rejected"), ("error", "errors")):
            report = assess(5, change=lambda d: d["observations"][0].__setitem__(6, status))
            self.assertIn("versioned/pilot_" + reason, report["reasons"])
            self.assertEqual(100, report["simulated"]["versioned"]["metrics"]["pilot"]["F"]["requests"])

    def test_missing_sample_repeated_session_and_scope_leak_cannot_pass(self):
        data = MON["fixture"](5, "legacy", "complete")
        data["observations"].append(data["observations"][0])
        with self.assertRaisesRegex(Invalid, "DUPLICATE"):
            MON["window"](data, 5, "legacy")
        data["observations"].pop()
        data["observations"][-1][2] = True
        with self.assertRaisesRegex(Invalid, "TRIAL_SCOPE"):
            MON["window"](data, 5, "legacy")
        self.assertEqual("ROLLBACK", assess(25, change=lambda d: d["observations"].pop(0))["action"])
        self.assertEqual("ROLLBACK", assess(5, change=lambda d: d["observations"].pop())["action"])

    def test_signed_routing_is_stable_and_counts_zero_quality_samples(self):
        for percent in MON["TIERS"]:
            result = MON["signed"](signed(percent), percent, REF)
            self.assertEqual(400, result["signedCalls"])
            self.assertEqual(0, result["independentQualitySamples"])
            self.assertEqual(2 * percent, result["localTimings"]["legacy/listing-gap-v1"]["requests"])
        for field, value in (("slot", 0), ("attempt", 1), ("strategy", "rrf-v1"),
                             ("orderedCandidates", "b" * 64), ("elapsedNs", True)):
            data = signed(5)
            data["observations"][3][field] = value
            with self.subTest(field=field), self.assertRaises(Invalid):
                MON["signed"](data, 5, REF)

    def test_memory_permit_and_ledger_cannot_be_omitted(self):
        for key in ("permit", "rerank", "sql"):
            data = signed(25)
            data["protected"]["legacy"][0][key] = 0
            with self.assertRaisesRegex(Invalid, "MEMORY_ISOLATION"):
                MON["signed"](data, 25, REF)

    def test_timeout_counts_in_denominator_and_must_drain(self):
        data = signed(100)
        data["fault"] = dict(error="TIMEOUT", elapsedNs=5000000000, cancelled=True, queued=0,
                             terminated=True, lateReranks=0, returnedSlots=7)
        result = MON["signed"](data, 100, REF)
        self.assertEqual(401, result["signedCalls"])
        self.assertEqual(1 / 201, result["localTimings"]["versioned/listing-gap-v1"]["timeoutRate"])
        for name, bad in (("cancelled", 1), ("returnedSlots", 6), ("lateReranks", 1), ("queued", 1)):
            with patch.dict(data["fault"], {name: bad}), self.assertRaises(Invalid):
                MON["signed"](data, 100, REF)

    def test_t25_must_be_verified_and_local_result_never_authorizes_release(self):
        old = {"evidence": {}, "reasons": []}
        with patch.dict(RUN["T25"], preflight=lambda *_: old, verify=lambda *_: {}):
            with patch.dict(RUN["preflight"].__globals__, read=lambda *_: {"t26Allowed": True}):
                with self.assertRaisesRegex(RuntimeError, "T25_LOCAL_REQUIRED"):
                    RUN["preflight"](None, None, Path("."), None, None, HASH)
        for evidence in (None, {"recovered": True}):
            decision = RUN["decision"](evidence, ["T21_SEALED_MISSING"])
            self.assertEqual("BLOCKED", decision["outcome"])
            self.assertIn("T21_SEALED_MISSING", decision["reasons"])
            self.assertEqual(0, decision["formalRetriesConsumed"])
            for key in ("t24Allowed", "t25Allowed", "t26Allowed", "formalT26Passed",
                        "mergeAllowed", "rolloutAllowed", "deployed"):
                self.assertIs(decision[key], False)

    def test_cannot_mix_tickets_or_replace_raw_observations(self):
        day = RUN["ROOT"] / ".work" / date.today().isoformat()
        day.mkdir(parents=True, exist_ok=True)
        self.assertEqual(day, day.resolve())
        with tempfile.TemporaryDirectory(prefix="t26-unit-", dir=day) as tmp:
            folder = Path(tmp)
            first = folder / "5.json"
            RUN["save"](first, dict(previous="b" * 64))
            ticket = dict(source="c" * 40, t25=HASH, tools=RUN["tools_digest"](), mode="LOCAL_ONLY",
                          scenario="short", at=5)
            manifest = folder / "manifest.json"
            RUN["save"](manifest, dict(ticket=ticket, hashes={"5": RUN["sha"](first)}))
            expected = RUN["sha"](manifest)
            with self.assertRaisesRegex(RuntimeError, "TICKET_DRIFT"):
                RUN["audit"](folder, expected, {}, "d" * 64)
            with self.assertRaisesRegex(RuntimeError, "STAGE_SPLICE"):
                RUN["audit"](folder, expected, {}, HASH)
            first.write_text("{}", encoding="utf-8")
            with self.assertRaisesRegex(RUN["GATE"]["Invalid"], "DIGEST_MISMATCH"):
                RUN["audit"](folder, expected, {}, HASH)

    def test_deadline_breach_cannot_be_hidden_by_passing_latency(self):
        result = assess(5, change=lambda data: data["control"].update(deadlinesMet=False))
        self.assertEqual("ROLLBACK", result["action"])
        self.assertIn("versioned/T22_DEADLINE", result["reasons"])


if __name__ == "__main__":
    unittest.main()
