"""只读链路的离线拒绝测试。无登录、真实数据库连接或模型请求。"""
import copy
import json
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import Mock, patch

KEYWORD = runpy.run_path(str(Path(__file__).with_name("t05_live_keyword.py")))
LIVE = KEYWORD["LIVE"]


class KeywordReadTest(unittest.TestCase):
    def setUp(self):
        self.rows = [dict(id=i, rev=2, tombstone=False, state="APPLIED", eligible=i != 2) for i in (1, 2, 3)]
        hits = [dict(id=r["id"], rev=r["rev"]) for r in self.rows]
        self.item = dict(pid=110, memoryPid=111, listingPid=112, memoryIdentity=True, filteredVerified=20,
                         tls=True, revisions=3, eligible=[3, 1], returned=hits, readback=hits[::2],
                         requestId="9c2bc155-5948-4b7a-a660-1331e5caec5a", requestHash="1" * 64,
                         stats=[dict(stage=stage, elapsedMillis=1, candidateCount=3) for stage in ("KEYWORD", "FUSION")])

    def test_sql_scope_and_business_order_are_independent(self):
        self.assertEqual(2, KEYWORD["db_result"](self.item, self.rows)["eligibleApplied"])
        result = KEYWORD["keyword_result"](dict(self.item, token="cannot-copy"), self.rows)
        self.assertEqual([1, 3], [hit["id"] for hit in result["readback"]])
        self.assertFalse(result["formalReplay"])
        self.assertNotIn("cannot-copy", json.dumps(result))
        for change in (dict(tls=False), dict(eligible=[1, 1]), dict(eligible=[1, 2]), dict(revisions=2)):
            with self.assertRaises(ValueError):
                KEYWORD["db_result"](dict(self.item, **change), self.rows)

    def test_wrong_identity_route_version_or_disclosure_fails_closed(self):
        original = self.item
        for change in (dict(pid=111), dict(filteredVerified=19), dict(memoryIdentity=False),
                       dict(requestHash=""), dict(readback=original["returned"]),
                       dict(readback=original["readback"][::-1]), dict(readback=[]),
                       dict(returned=[dict(id=1, rev=2)] * 3),
                       dict(returned=[dict(id=1, rev=3)] + original["returned"][1:]),
                       dict(readback=[dict(id=1, rev=2, content="body")]),
                       dict(stats=[dict(original["stats"][0], stage="VECTOR"), original["stats"][1]]),
                       dict(stats=original["stats"] + [dict(stage="RERANK")])):
            with self.subTest(change=change), self.assertRaises(ValueError):
                KEYWORD["keyword_result"](dict(original, **change), self.rows)

    def test_never_counts_pending_tombstone_or_older_revision(self):
        for change in (dict(state="RETRY_PENDING"), dict(state="ACCEPTED"), dict(tombstone=True), dict(rev=3)):
            rows = copy.deepcopy(self.rows)
            rows[0].update(change)
            with self.assertRaisesRegex(ValueError, "STALE"):
                KEYWORD["keyword_result"](self.item, rows)

    def test_reader_fails_on_address_or_grant_change_before_loading_credentials(self):
        for ip, ok in (("172.24.0.1/16", b"1"), ("192.168.1.20/24", b"1"), ("172.24.0.15/16", b"0")):
            network = json.dumps([dict(Containers={"test": dict(IPv4Address=ip)})]).encode()
            commands = Mock(side_effect=[network, ok])
            with patch.dict(KEYWORD["R01"], docker=commands), patch.object(Path, "read_text") as private:
                with self.assertRaises(ValueError):
                    KEYWORD["reader"]("test")
                private.assert_not_called()

    def test_diagnostics_never_relay_arbitrary_server_output(self):
        for value in (b"db error with secret", b'R01_READ {"error":"private service message"}'):
            with patch.dict(LIVE, run_probe=lambda *args: Mock(stdout=value, returncode=1)):
                with self.assertRaisesRegex(ValueError, "^PROBE_(OUTPUT|FAILURE)$"):
                    KEYWORD["execute"](None, None, None, None, None, "db")

    def test_database_preflight_does_not_log_in_or_issue_a_replay(self):
        root = LIVE["ROOT"] / ".work" / KEYWORD["dt"].date.today().isoformat()
        root.mkdir(exist_ok=True, parents=True)
        previous = dict(candidate=dict(jars={}), db=dict(snapshot="digest"))
        inv = dict(jars={}, sourceDigest=LIVE["CANDIDATE"], authorized=False, parent="A")
        identity = Mock(side_effect=AssertionError("禁止登录"))
        def environment(previous, fixtures, rows=None):
            if rows is not None:
                rows.extend(self.rows)
            return "test", {}
        with tempfile.TemporaryDirectory(dir=root) as temp, patch.dict(LIVE["TOOLS"], inventory=lambda c: inv), \
                patch.dict(LIVE, pinned=lambda *args: previous, fixtures=lambda path: None, identity=identity), \
                patch.dict(KEYWORD["inspect"].__globals__, environment=environment, reader=lambda cid: {},
                           execute=lambda *args: self.item):
            output = Path(temp) / "result.json"
            result = KEYWORD["inspect"](None, None, None, output)
            self.assertEqual("BLOCKED", result["status"])
            self.assertNotIn("business", result)
            self.assertFalse(result["authorized"])
            identity.assert_not_called()
            with self.assertRaisesRegex(ValueError, "NEW_OUTPUT_REQUIRED"):
                KEYWORD["inspect"](None, None, None, output, login=True)
            identity.assert_not_called()


if __name__ == "__main__":
    unittest.main()
