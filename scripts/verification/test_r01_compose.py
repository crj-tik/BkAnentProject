"""离线守卫。只读仓库受管清单，不读取本机凭据或访问容器。"""
from pathlib import Path
import runpy
import unittest
from unittest.mock import patch
import uuid

D = runpy.run_path(str(Path(__file__).with_name("r01_live_probe.py")))
C = D["C"]


class ComposeTest(unittest.TestCase):
    def test_manifest(self):
        self.assertIn(b"RENAME USER", C["address_plan"]()[0])
        ddl, check = C["ledger_plan"]()
        self.assertIn(b"REQUIRE SSL", ddl)
        self.assertNotRegex(ddl.upper(), rb"\b(DROP|TRUNCATE|DELETE)\b")
        self.assertIn(b"{{LOCKED}}", check)
        self.assertEqual(3, len(set(C["IPS"].values())))

    def test_deploy_only_application_scope(self):
        for names in ([], ["redis"], ["rag-service", "mysql"]):
            with self.assertRaisesRegex(ValueError, "APP_SCOPE"):
                C["deploy"](names)

    def test_reject_generic_redeployment_and_rebuild(self):
        with patch.object(Path, "exists", return_value=True):
            with self.assertRaisesRegex(ValueError, "BOUND_LEDGER"):
                C["deploy"](["rag-service"])
            with self.assertRaisesRegex(ValueError, "BUILD_ALREADY_EXISTS"):
                C["build"]()

    def test_no_new_run_outside_window(self):
        with patch("time.time", return_value=C["DEADLINE"]):
            with self.assertRaisesRegex(ValueError, "END_OF_WINDOW"):
                C["qwen_values"]("fake", True)

    def test_no_injected_filter(self):
        req = dict(query="片区", candidateLimit=3, recall=dict(keywordCandidates=10, vectorCandidates=10),
                   filters=[])
        name, payload = D["original"](req)
        self.assertEqual("query", name)
        self.assertNotIn("listingId", payload)
        eq = dict(field="listingId", op="EQ", value=dict(scalar="42"))
        req.update(filters=[eq])
        self.assertEqual(("query-filtered", req), D["original"](req))
        req["filters"].append(eq)
        with self.assertRaisesRegex(ValueError, "FILTER"):
            D["original"](req)

    def test_truth(self):
        row = dict(title="测试", address="甲", layout="一居", area=45, totalPrice=99, status="ON_SALE",
                   floorLevel=None, decoration="简", schoolZone="", traffic="", verificationStatus="通过",
                   description="仅出站索引")
        text = D["domain_content"](row)
        self.assertNotIn(row["description"], text)
        src = dict(listingId=42, documentId="doc", state="VISIBLE", status="ON_SALE", target=2)
        candidate = dict(sourceId="42", projectionVersion=2, documentId="doc", metadata={}, content=text)
        request = dict(requestId="q", candidateLimit=1,
                       filters=[dict(field="listingId", op="EQ", value=dict(scalar="42"))])
        report = dict(spaceId=D["SPACE"], failedStages=[], degraded=False, requestId=str(uuid.uuid4()), candidates=[candidate])
        trace = dict(question="q", http=200, success=True, code="ok", endpoint="query-filtered", retrieval=report,
                     matches=[dict(row, listingId=42, content=text)], context=D["digest"](text.encode()))
        def check():
            D["truth"](trace, request, (None, [src], {42: row}))
        check()
        for target, attr, value in ((src, "state", "STALE"), (src, "state", "LAG"), (src, "state", "DELETED"),
                                    (src, "status", "OFFLINE"), (candidate, "projectionVersion", 1),
                                    (candidate, "metadata", {"owner": "x"}), (candidate, "content", "投影文本"),
                                    (report, "degraded", True), (trace, "context", ""), (trace, "question", "x"),
                                    (request["filters"][0]["value"], "scalar", "43")):
            with self.subTest(attr=attr, value=value), patch.dict(target, {attr: value}), self.assertRaises(ValueError):
                check()


if __name__ == "__main__":
    unittest.main()
