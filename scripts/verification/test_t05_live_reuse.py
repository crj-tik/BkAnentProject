"""验证已有环境核对的拒绝条件。无需 Docker、账号、历史正文或模型。"""
import copy
import io
import json
from pathlib import Path
import runpy
import unittest
from unittest.mock import patch
import zipfile

LIVE = runpy.run_path(str(Path(__file__).with_name("t05_live_reuse.py")))


class ReuseTest(unittest.TestCase):
    def test_payload_compares_nested_bytes_independent_of_zip_timestamps(self):
        def archive(name, data, day):
            result = io.BytesIO()
            with zipfile.ZipFile(result, "w") as z:
                z.writestr(zipfile.ZipInfo(name, (2026, 12, day, 0, 0, 0)), data)
            return result.getvalue()

        def nested(data, day):
            binary = archive("dto.class", data, day)
            return LIVE["payload"](io.BytesIO(archive("BOOT-INF/lib/common-test.jar", binary, day)))
        self.assertEqual(nested(b"old", 1), nested(b"old", 2))
        self.assertNotEqual(nested(b"old", 1), nested(b"new", 1))

    def test_real_fields_and_physical_revision_must_match_individually(self):
        item = dict(sourceType="LISTING", sourceId="7", content="原始正文", attributes={
            "active": {"type": "BOOLEAN", "scalar": "true"}, "area": {"type": "NUMBER", "scalar": "70"}})
        h = {"listing:7": [dict(revision=1, contentHash="v1", document=item),
                           dict(revision=2, contentHash="v2", document=item)]}
        routes = [dict(documentId="listing:7", physicalId="mv-id", es=2, milvus=1)]
        es_meta = LIVE["metadata"]("listing:7", h["listing:7"][1])
        mv_meta = LIVE["metadata"]("listing:7", h["listing:7"][0])
        es = dict(_id="listing:7", _source=dict(documentId="listing:7", metadata=es_meta, content=item["content"]))
        mv = dict(doc_id="mv-id", metadata=json.dumps(mv_meta), content=item["content"])
        self.assertEqual(1, LIVE["check_store"](h, routes, [es], "es"))
        self.assertEqual(1, LIVE["check_store"](h, routes, [mv], "milvus"))
        for other in [[], [mv, mv], [dict(mv, content="篡改")], [dict(mv, doc_id="wrong")],
                      [dict(mv, metadata=es_meta)], [dict(mv, metadata=dict(mv_meta, active=1))]]:
            with self.assertRaises(ValueError):
                LIVE["check_store"](h, routes, other, "milvus")

    def test_check_rejects_mixed_history_and_guessed_model_binding(self):
        history, routes, fields, rows, events = {}, [], {}, [], []
        for i in range(120):
            doc = "listing:" + str(i)
            latest = 1 if i < 100 else 2
            deleted = int(100 <= i < 110)
            state, k, v = ("APPLIED", latest, latest)
            if 110 <= i < 115:
                state, k, v = "ACCEPTED", 1, 1
            elif i >= 115:
                state, k, v = "RETRY_PENDING", 2, 0
            history[doc] = []
            for rev in range(1, latest + 1):
                key = doc + "-" + str(rev)
                op = "DELETE" if deleted and rev == 2 else "UPSERT"
                history[doc].append(dict(eventId=key, revision=rev, operation=op, contentHash=key))
                events.append(dict(eventId=key, doc=doc, revision=rev, op=op, hash=key))
            fields[i] = dict(area="70", traffic=None)
            rows.append(dict(id=i, doc=doc, hash=key, digest=key, latest=latest, rev=latest, event=key, eventId=key,
                             deleted=deleted, gone=deleted, tombstone=deleted, state=state, keyword=k, vector=v,
                             bound=False, ocr="PENDING", area=70, traffic=None, eligible=i < 80))
            routes.append(dict(listingId=i, documentId=doc, target=latest, state="STALE" if state == "ACCEPTED"
                               else "LAG" if state == "RETRY_PENDING" else "OTHER"))
        fixture = history, routes, fields
        original = rows + events + [dict(documents=120, outbox=0)]
        self.assertEqual(120, LIVE["verify_rows"](fixture, original)["sourceMatched"])
        for i, change in [(0, dict(traffic="")), (100, dict(deleted=0)), (115, dict(vector=1)),
                          (110, dict(state="APPLIED")), (80, dict(bound=True)), (125, dict(hash="wrong")),
                          (0, dict(eligible=False)), (0, dict(event="other")), (-1, dict(outbox=1))]:
            records = copy.deepcopy(original)
            records[i].update(change)
            with self.assertRaises(ValueError):
                LIVE["verify_rows"](fixture, records)

    def test_development_login_is_opt_in_once_and_never_refreshes_or_retries(self):
        account = {"AUTH_ADMIN_USERNAME": "fixture", "AUTH_ADMIN_PASSWORD": "fixture-password"}
        with patch.dict(LIVE["R01"], docker=lambda *a: b'[{"HostIp":"127.0.0.1","HostPort":"9101"}]'), \
                patch("runpy.run_path", return_value={"envfile": lambda file: account}), \
                patch("http.client.HTTPConnection") as client:
            def response(code, data):
                return type("Response", (), {"status": code, "read": lambda *a: json.dumps(data).encode()})()

            denied = response(401, {"success": False, "code": "AUTH_UNAUTHORIZED"})
            granted = response(200, {"success": True, "data": {"accessToken": "fixture-session-token"}})
            me = response(200, {"success": True, "data": {"username": "fixture", "userId": 7}})
            client.return_value.getresponse.side_effect = [denied, granted, me]
            record = LIVE["identity"]({}, True)
            self.assertEqual({"anonymous": 401, "user": "VERIFIED"}, record)
            calls = client.return_value.request.call_args_list
            self.assertEqual([("GET", "/auth/me"), ("POST", "/auth/login"), ("GET", "/auth/me")],
                             [c.args[:2] for c in calls])
            client.reset_mock()
            client.return_value.getresponse.side_effect = [denied, denied]
            with self.assertRaisesRegex(ValueError, "LOGIN_REJECTED"):
                LIVE["identity"]({}, True)
            self.assertEqual(2, client.call_count)

    def test_auth_never_follows_redirects_or_returns_private_facts_in_the_receipt(self):
        identity = LIVE["identity"]
        with patch.dict(LIVE["R01"], docker=lambda *a: b'[{"HostIp":"127.0.0.1","HostPort":"9101"}]'), \
                patch.object(Path, "read_text", return_value="T05_DEV_BEARER=development-test-only\n"), \
                patch("http.client.HTTPConnection") as client:
            response = client.return_value.getresponse.return_value
            response.status = 302
            response.read.return_value = b'{}'
            with self.assertRaises(ValueError):
                identity()
            self.assertEqual(1, client.call_count)
            self.assertEqual({}, client.return_value.request.call_args.kwargs["headers"])
            ack = type("Response", (), {"status": 401, "read": lambda *a: b'{"success":false,"code":"AUTH_UNAUTHORIZED"}'})
            ok = type("Response", (), {"status": 200, "read": lambda *a: b'{"success":true,"data":{"userId":17}}'})
            client.return_value.getresponse.side_effect = [ack(), ok()]
            self.assertEqual({"anonymous": 401, "user": "VERIFIED"}, identity())


if __name__ == "__main__":
    unittest.main()
