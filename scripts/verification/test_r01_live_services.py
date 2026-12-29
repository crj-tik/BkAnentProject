"""离线回归。不得访问真实登录、数据库、Docker 或模型。"""
import json
from pathlib import Path
import runpy
import unittest
from unittest.mock import Mock, patch
import uuid

PRIVATE = runpy.run_path(str(Path(__file__).with_name("r01_private.py")))
APP = PRIVATE["P"]
SERVICE = APP["configuration"].__globals__
JOB = PRIVATE["exercise"].__globals__


class ServicesTest(unittest.TestCase):
    def test_only_required_clients_and_no_external_model(self):
        with patch.dict(SERVICE, check_accounts=Mock(), account=lambda *_: ("test", "fake"),
                        compose=lambda keys: {k: "fake" for k in keys}):
            for name in APP["PORTS"]:
                env = APP["configuration"]("container", name, "172.24.0.15")
                self.assertEqual("http://127.0.0.1:1/v1", env["SYSTEM_MODEL_BASE_URL"])
                self.assertIn("sslMode=REQUIRED", env["MYSQL_PARAMS"])
                self.assertEqual(name == "memory-service", "RAG_MEMORY_CANDIDATE_KEY_SECRET" in env)
                self.assertEqual(name == "agent-service", "REDIS_PASSWORD" in env)
                props = json.loads(env["SPRING_APPLICATION_JSON"])
                self.assertEqual(0, props["dubbo.consumer.retries"])
                if name == "memory-service":
                    self.assertEqual("fastjson2ctor,fastjson2", props["dubbo.protocol.prefer-serialization"])
                    self.assertEqual("false", env["MEMORY_RAG_DISPATCHER_ENABLED"])
                    self.assertIn("t05-r01-readonly", env["SPRING_PROFILES_ACTIVE"])

    def test_expanded_or_missing_account_fails(self):
        for value in [b"0", b"1\n1", b""]:
            with patch.dict(SERVICE, admin=Mock(return_value=value)), self.assertRaisesRegex(ValueError, "GRANTS"):
                APP["check_accounts"]("172.24.0.15")

    def test_provider_duplicate_or_wrong_negotiation_blocks(self):
        addrs = {n: dict(Name="bk-rag-dev-r01-" + n + "-1", IPv4Address=n + "/24")
                 for n in ("auth-service", "rag-service")}
        ports = dict(AuthPermissionRpcService=20881, RagPrincipalRpcService=20881,
                     ListingMasterRpcService=20884, MemoryRagRpcService=20891,
                     RagCandidateAuthorizationRpcService=20891, RagRetrievalRpcService=20898,
                     MemoryRagRetrievalRpcService=20898, RagIndexRpcService=20898, RagSpaceAdminRpcService=20898)

        def registry(_, url):
            name = url.split(".")[-1].strip(":")
            port = ports[name]
            addr = {20881: "auth-service", 20898: "rag-service"}.get(port, "bench")
            meta = {"prefer.serialization": "fastjson2ctor,fastjson2", "serialization": "fastjson2ctor"}
            meta.update(application="rag-service", methods={"RagIndexRpcService": "submit,getStatus",
                        "RagSpaceAdminRpcService": "inspect,provision,replay"}.get(name, "search"))
            if fault == "missing" and name == "RagSpaceAdminRpcService":
                meta["methods"] = "inspect"
            host = dict(healthy=True, enabled=True, ip=addr, port=port, metadata=meta)
            if name == "MemoryRagRpcService" and fault == "codec":
                meta["prefer.serialization"] = "fastjson2,hessian2"
            return json.dumps({"hosts": [host, host] if fault == "duplicate" else [host]})

        with patch.dict(SERVICE, docker=Mock(return_value=json.dumps([dict(Containers=addrs)]))), \
                patch.dict(APP["LIVE"], internal=registry):
            fault = None
            self.assertEqual(set(ports), set(APP["providers"]("cid", "bench")))
            for fault in ("duplicate", "codec", "missing"):
                with self.assertRaises(ValueError):
                    APP["providers"]("cid", "bench")

    def test_strict_socket_response_and_no_credential_in_report(self):
        a, b = str(uuid.uuid4()), str(uuid.uuid4())
        request = dict(actor=1, token="test-private-token")
        with patch.dict(SERVICE, docker=Mock(return_value=f"OK {a} {b}".encode())):
            outcome = APP["agent_read"]("cid", request)
            self.assertFalse(outcome["privateCallback"])
            self.assertNotIn("test-private-token", json.dumps(outcome))
        for raw in [f"OK {a} {a}", "OK " + "-" * 36 + " " + b, "unexpected test-private-token"]:
            with patch.dict(SERVICE, docker=Mock(return_value=raw.encode())), self.assertRaises(ValueError):
                APP["agent_read"]("cid", request)


class PrivateTest(unittest.TestCase):
    def test_seed_and_cleanup_commands_are_disjoint(self):
        rows = PRIVATE["plan"]()
        for action in ("empty", "seed", "clean"):
            execute = Mock(return_value=b"1\n1")
            with patch.dict(APP, admin=execute):
                PRIVATE["sample"](rows, b"fixture' ; arbitrary", action)
            sql = execute.call_args.args[0]
            self.assertEqual(7 if action == "clean" else 0, sql.count(b"DELETE FROM memory_"))
            self.assertEqual(7 if action == "seed" else 0, sql.count(b"INSERT INTO memory_"))
            self.assertNotIn(b"arbitrary", sql)
            self.assertNotIn(b"INSERT INTO memory_rag_outbox", sql)
            self.assertIn(b"COMMIT;", sql)

    def setUp(self):
        self.target = ("cid", "172.24.0.15")
        self.events = []
        self.pending = Mock()
        self.pending.exists.return_value = False
        self.pending.read_bytes.return_value = b"fixture"
        self.token = {}
        self.present = False
        self.failure = None

    def sample(self, rows, data, action):
        self.events.append(action)
        if action == "empty" and self.present:
            raise ValueError("present")
        if action == "clean" and self.failure == "changed":
            raise ValueError("changed")
        self.present = action == "seed"

    def invoke(self, action):
        self.events.append(action)
        if action == "present":
            if self.failure == "transport":
                raise ValueError("transport")
            if self.failure == "duplicate":
                return {k: "same" for k in PRIVATE["CASE_NAMES"]}
            return {k: str(uuid.uuid4()) for k in PRIVATE["CASE_NAMES"]}
        return {"ABSENT": str(uuid.uuid4())}

    def login(self, verified, login):
        self.assertTrue(login)
        self.assertFalse(self.present)
        self.events.append("login")
        self.token = verified
        verified["token"] = "sensitive"
        return dict(user="VERIFIED")

    def run_probe(self, login):
        def access(rows, ip, enable):
            self.events.append("grant" if enable else "revoke")

        with patch.dict(JOB, RECOVERY=self.pending, sample=self.sample, lock=access), \
                patch.dict(APP["K"], LOCAL={"backup": Mock(), "private": Mock()}), \
                patch.dict(APP["LIVE"], identity=self.login), \
                patch.dict(APP, target=lambda: self.target, check_accounts=Mock(), agent_read=Mock(return_value={})):
            return PRIVATE["exercise"]({}, self.target, b"fixture", self.invoke, login)

    def test_login_once_only_after_recheck(self):
        result = self.run_probe(True)
        self.assertEqual(["empty", "grant", "absent", "seed", "present", "clean", "absent",
                          "login", "revoke", "empty"], self.events)
        self.assertFalse(self.token)
        self.assertFalse(result["automaticCallback"])
        self.pending.unlink.assert_called_once()

    def test_without_login(self):
        self.assertNotIn("rpc", self.run_probe(False))
        self.assertNotIn("login", self.events)

    def test_failure_recovers_and_never_logs_in(self):
        for failure in ("transport", "duplicate", "changed"):
            with self.subTest(failure=failure):
                self.events.clear()
                self.pending.reset_mock()
                self.failure = failure
                with self.assertRaises(ValueError):
                    self.run_probe(True)
                self.assertNotIn("login", self.events)
                self.assertIn("revoke", self.events)
                if failure == "changed":
                    self.pending.unlink.assert_not_called()
                else:
                    self.assertFalse(self.present)
                    self.pending.unlink.assert_called_once()

    def test_existing_recovery_is_never_replaced(self):
        self.pending.exists.return_value = True
        with self.assertRaisesRegex(ValueError, "PENDING"):
            self.run_probe(True)
        self.assertEqual(["empty"], self.events)


if __name__ == "__main__":
    unittest.main()
