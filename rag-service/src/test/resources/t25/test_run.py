"""仅在内存或临时目录构造合成回执，验证 T25 的停止边界。"""
from datetime import date
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import patch

RUN = runpy.run_path(str(Path(__file__).with_name("run.py")))
GATE, CLIENTS = RUN["GATE"], RUN["CLIENTS"]
DIGEST = "a" * 64


def auth(enabled=False):
    return {mode: dict(strategy="listing-gap-v1" if enabled else "rrf-v1", branchesPerRoute=5 if enabled else 1,
                       orderedCandidates="b" * 64 if enabled else DIGEST, rejectedBeforeAndAfter=True)
            for mode in ("legacy", "versioned")}


def index(n, applied):
    return dict(accepted=n, keyword=applied, vector=applied, events=[f"t25-event-{i}" for i in range(1, n + 1)],
                tombstone=n == 3, state="APPLIED" if n == applied else "ACCEPTED", watermarks=DIGEST)


class RollbackTest(unittest.TestCase):
    def setUp(self):
        self.clients = {module: DIGEST for module in CLIENTS["MODULES"]}
        self.details = dict(manifest=DIGEST, t23Manifest="c" * 64, candidate="d" * 64,
                            backup="e" * 64, watermarks=DIGEST, auth=auth())
        jars = [f"T19 jar={m} sha256={DIGEST}" for m in RUN["TOOLS"]["SUITES"]]
        records = [f"T19 versioned={flag} strategy=rrf-v1 listingCalls=2 privateRanks=1 admin=inspect,provision,replay PASS"
                   for flag in ("false", "true")]

        def stage(name, **data):
            return dict(stage=name, jar=self.details["backup" if name == "rollback" else "candidate"],
                        clients=self.clients.copy(), watermarks=DIGEST, dev=GATE["DEV"],
                        rpc=jars + records if name == "switch" else records.copy(), **data)

        drain = dict(error="TIMEOUT", cancelObserved=True, pendingAtStop=True, terminated=True,
                     lateReranks=0, queued=0, returnedSlots=7)
        self.stages = dict(
            switch=stage("switch", initial=auth(), enabled=auth(True), disabled=auth(), insert=index(1, 1),
                         pendingUpdate=index(2, 1), beforeRollback=index(2, 1), drain=drain),
            rollback=stage("rollback", closed=auth(), received=index(2, 1), applied=index(2, 2), pendingDelete=index(3, 2)),
            restore=stage("restore", closed=auth(), received=index(3, 2), applied=index(3, 3)))

    def audit(self):
        RUN["audit"](self.stages, self.details, self.clients)

    def test_success_still_blocks_formal_deployment_and_rollout(self):
        self.audit()
        for evidence in (None, self.details):
            result = RUN["decision"](evidence, ["T21_SEALED_MISSING"])
            self.assertEqual("BLOCKED", result["outcome"])
            self.assertIn("T21_SEALED_MISSING", result["reasons"])
            for key in ("t24Allowed", "t25Allowed", "t26Allowed", "formalT25Passed", "rolloutAllowed", "deployed"):
                self.assertIs(result[key], False)
            self.assertEqual(0, result["formalRetriesConsumed"])

    def test_upstream_requires_original_decision(self):
        result = RUN["T24"]["decision"](self.details, [])
        with patch.dict(RUN["T24"], upstream=lambda *_: ({"reasons": []}, {}), verify=lambda *_: self.details):
            with patch.dict(RUN["preflight"].__globals__, read=lambda *_: dict(result, t25Allowed=True)):
                with self.assertRaisesRegex(RuntimeError, "T24_LOCAL_REQUIRED"):
                    RUN["preflight"](None, DIGEST, Path("."), DIGEST)

    def test_requires_all_three_stages_in_order(self):
        for name in self.stages:
            changed = self.stages.copy()
            changed.pop(name)
            with self.assertRaisesRegex(RuntimeError, "STAGE_ORDER"):
                RUN["audit"](changed, self.details, self.clients)
        with self.assertRaisesRegex(RuntimeError, "STAGE_ORDER"):
            RUN["audit"](dict(reversed(list(self.stages.items()))), self.details, self.clients)

    def test_rejects_changed_artifacts_clients_and_missing_rpc(self):
        for stage in self.stages.values():
            for key, value in (("jar", "0" * 64), ("clients", {}), ("rpc", stage["rpc"][:-1]), ("dev", DIGEST)):
                with self.subTest(stage=stage["stage"], key=key), patch.dict(stage, {key: value}):
                    with self.assertRaises(RuntimeError):
                        self.audit()

    def test_switch_must_be_effective_and_reversible(self):
        switch = self.stages["switch"]
        for key, value in (("initial", auth(True)), ("enabled", auth()), ("disabled", auth(True))):
            with patch.dict(switch, {key: value}), self.assertRaisesRegex(RuntimeError, "SWITCH_INEFFECTIVE"):
                self.audit()
        for stage in ("rollback", "restore"):
            for row in self.stages[stage]["closed"].values():
                with patch.dict(row, orderedCandidates="0" * 64), self.assertRaisesRegex(RuntimeError, "CLOSED_RESULT_DRIFT"):
                    self.audit()

    def test_two_auth_modes_and_rejection_required(self):
        enabled = self.stages["switch"]["enabled"]
        for mode in enabled:
            with patch.dict(enabled[mode], rejectedBeforeAndAfter=False), self.assertRaisesRegex(RuntimeError, "AUTH_NOT"):
                self.audit()
        enabled.pop("versioned")
        with self.assertRaisesRegex(RuntimeError, "AUTH_COVERAGE"):
            self.audit()

    def test_cancel_does_not_count_as_termination(self):
        drain = self.stages["switch"]["drain"]
        for key, value in (("cancelObserved", False), ("pendingAtStop", False), ("terminated", False),
                           ("lateReranks", 1), ("queued", 1), ("returnedSlots", 6), ("terminated", 1)):
            with self.subTest(key=key), patch.dict(drain, {key: value}), self.assertRaisesRegex(RuntimeError, "DRAIN"):
                self.audit()

    def test_cannot_reseed_or_hide_lag_and_lost_delete(self):
        for name, key, value in (("rollback", "received", index(1, 1)), ("restore", "received", index(3, 3)),
                                 ("restore", "applied", dict(index(3, 3), vector=2)),
                                 ("restore", "applied", dict(index(3, 3), tombstone=False)),
                                 ("rollback", "applied", dict(index(2, 2), events=["t25-event-2"])),
                                 ("switch", "beforeRollback", dict(index(2, 1), watermarks="0" * 64))):
            with patch.dict(self.stages[name], {key: value}), self.assertRaisesRegex(RuntimeError, "INDEX_CONTINUITY"):
                self.audit()

    def test_rejects_spliced_stages_and_tampered_files(self):
        day = RUN["ROOT"] / ".work" / date.today().isoformat()
        day.mkdir(parents=True, exist_ok=True)
        self.assertEqual(day, day.resolve())
        with tempfile.TemporaryDirectory(prefix="t25-unit-", dir=day) as tmp:
            folder = Path(tmp)
            hashes = {}
            previous = self.details["manifest"]
            for name, row in self.stages.items():
                path = folder / (name + ".json")
                RUN["save"](path, dict(row, previous=DIGEST if name == "restore" else previous))
                hashes[name] = previous = RUN["sha"](path)
            manifest = folder / "manifest.json"
            RUN["save"](manifest, dict(stages=hashes, clients=self.clients, tools=RUN["tree"](RUN["HERE"]),
                                       t24=DIGEST, t23="c" * 64, source="a" * 40))
            with self.assertRaisesRegex(RuntimeError, "BROKEN_SEQUENCE"):
                RUN["verify"](folder, RUN["sha"](manifest), self.details)
            path.write_text("{}", encoding="utf-8")
            with self.assertRaisesRegex(GATE["Invalid"], "DIGEST_MISMATCH"):
                RUN["verify"](folder, RUN["sha"](manifest), self.details)


if __name__ == "__main__":
    unittest.main()
