"""T24 只用临时合成记录验证拒绝条件，不生成任何正式回执。"""
from datetime import date
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import patch
import zipfile

RUN = runpy.run_path(str(Path(__file__).with_name("run.py")))
GATE, ART = RUN["GATE"], RUN["ART"]
SHA = "a" * 64
ROW = dict(strategy="rrf-v1", pointReads=10, hits=10, keywordCalls=1, vectorCalls=1, reranks=1,
           orderedCandidates=SHA)


def evidence():
    return dict(before=SHA, after=SHA, dev=GATE["DEV"], spaces=33, es="rag_listing_knowledge_v1",
                collection="rag_listing_knowledge_sf_bge_m3_v1", scoring="siliconflow-bge-reranker-v2-m3-relevance-v1",
                auth={key: ROW.copy() for key in GATE["AUTH"]})


class PreflightTest(unittest.TestCase):
    def setUp(self):
        day = RUN["ROOT"] / ".work" / date.today().isoformat()
        day.mkdir(parents=True, exist_ok=True)
        self.assertEqual(day, day.resolve())
        temp = tempfile.TemporaryDirectory(prefix="t24-unit-", dir=day)
        self.addCleanup(temp.cleanup)
        self.folder = Path(temp.name)

    def test_never_issues_release_or_consumes_retry(self):
        for details in (None, {"local": True}):
            result = RUN["decision"](details, [])
            self.assertEqual("BLOCKED", result["outcome"])
            self.assertEqual(0, result["formalRetriesConsumed"])
            for key in ("deployed", "formalT23Passed", "formalT24Passed", "t24Allowed", "t25Allowed", "rolloutAllowed"):
                self.assertIs(result[key], False)
            self.assertTrue(set(RUN["PENDING"]).issubset(result["reasons"]))

    def test_rejects_simulation_failed_prior_and_edited_decision(self):
        save = RUN["save"]
        save(self.folder / "request.json", {"identity": {}})
        save(self.folder / "manifest.json", {"request": RUN["sha"](self.folder / "request.json")})
        digest = RUN["sha"](self.folder / "manifest.json")
        result = dict(**GATE["decision"]("BLOCKED", []), mode="LOCAL_DEV",
                      localChecks={"T20": True, "T21": None, "T22": True})
        for changes in (dict(mode="REHEARSAL"), dict(outcome="WOULD_ALLOW_T24"), dict(outcome="LOCAL_FAILED"),
                        dict(t24Allowed=True), dict(localChecks={"T20": True, "T21": None, "T22": False})):
            with patch.dict(RUN["T23"], review=lambda *_: dict(result, **changes)):
                with self.assertRaisesRegex(RuntimeError, "T23_LOCAL_NOT_VERIFIED"):
                    RUN["upstream"](self.folder, digest)
        save(self.folder / "decision.json", dict(result, t24Allowed=True))
        with patch.dict(RUN["T23"], review=lambda *_: result):
            with self.assertRaisesRegex(RuntimeError, "T23_DECISION_DRIFT"):
                RUN["upstream"](self.folder, digest)

    def test_no_fallback_on_missing_or_altered_backup(self):
        names = ("A.jar", "candidate.jar", "A.json", "candidate.json", "rag-service.yaml",
                 "inputs.json", "A-watermarks.json", "candidate-watermarks.json")
        for name in names:
            (self.folder / name).write_bytes(b"original")
        manifest = self.folder / "manifest.json"
        RUN["save"](manifest, {name: RUN["sha"](self.folder / name) for name in names})
        digest = RUN["sha"](manifest)
        for name in names:
            item = self.folder / name
            item.unlink()
            with self.assertRaisesRegex(RuntimeError, "EVIDENCE_DRIFT"):
                RUN["verify"](self.folder, digest, {}, {})
            item.write_bytes(b"changed")
            with self.assertRaisesRegex(RuntimeError, "EVIDENCE_DRIFT"):
                RUN["verify"](self.folder, digest, {}, {})
            item.write_bytes(b"original")
        with self.assertRaisesRegex(GATE["Invalid"], "DIGEST_MISMATCH"):
            RUN["verify"](self.folder, SHA, {}, {})

    def test_rejects_changed_space_watermarks_and_missing_auth(self):
        RUN["validate_probe"](evidence())
        for key, value in (("after", "b" * 64), ("spaces", 32), ("scoring", "other"), ("es", "other"),
                           ("collection", "other"), ("dev", SHA), ("auth", {"legacy": ROW})):
            with self.subTest(key=key), self.assertRaises(RuntimeError):
                RUN["validate_probe"](dict(evidence(), **{key: value}))

    def test_rejects_batch_dispatch_and_partial_route(self):
        for auth in GATE["AUTH"]:
            for key, value in (("pointReads", 1), ("hits", 9), ("strategy", "listing-gap-v1"),
                               ("keywordCalls", 2), ("vectorCalls", 0), ("reranks", True), ("reranks", 0)):
                probe = evidence()
                probe["auth"][auth][key] = value
                with self.subTest(key=key, auth=auth), self.assertRaises(RuntimeError):
                    RUN["validate_probe"](probe)

    def test_rejects_missing_duplicate_and_enhanced_client_records(self):
        frozen = {name: SHA for name in RUN["CLIENTS"]["MODULES"]}
        records = [f"T19 jar={name} sha256={SHA}" for name in RUN["TOOLS"]["SUITES"]]
        records.extend(f"T19 versioned={flag} strategy=rrf-v1 listingCalls=2 privateRanks=1 admin=inspect,provision,replay PASS"
                       for flag in ("false", "true"))
        validate = RUN["CLIENTS"]["validate"]
        validate(frozen, records)
        for changed in (records[:-1], records + [records[-1]], records + ["T20 PASS"], records[1:]):
            with self.assertRaisesRegex(RuntimeError, "LEGACY_RPC_INCOMPLETE"):
                validate(frozen, changed)

    def test_no_production_fallback_from_surefire(self):
        for name in ("common-1.0.0-SNAPSHOT.jar", "rag-service-1.0.0-SNAPSHOT.jar",
                     "spring-core-6.2.7.jar", "spring-test-extra-1.0.jar", ""):
            self.assertIsNone(ART["TEST_LIB"].fullmatch(name))
        self.assertIsNotNone(ART["TEST_LIB"].fullmatch("spring-test-6.2.7.jar"))

    def test_jar_must_match_compiled_directory_exactly(self):
        classes = self.folder / "classes"
        classes.mkdir()
        file = classes / "Example.class"
        file.write_bytes(b"candidate")
        path = self.folder / "test.jar"
        with zipfile.ZipFile(path, "w") as jar:
            jar.write(file, "BOOT-INF/classes/Example.class")
        with zipfile.ZipFile(path) as jar:
            with self.assertRaises(KeyError):
                ART["inspect"](jar)
            ART["match_files"](jar, "BOOT-INF/classes/", classes)
            file.write_bytes(b"other")
            with self.assertRaisesRegex(RuntimeError, "CLASS_BYTES_DRIFT"):
                ART["match_files"](jar, "BOOT-INF/classes/", classes)
            file.unlink()
            with self.assertRaisesRegex(RuntimeError, "CLASS_SET_DRIFT"):
                ART["match_files"](jar, "BOOT-INF/classes/", classes)


if __name__ == "__main__":
    unittest.main()
