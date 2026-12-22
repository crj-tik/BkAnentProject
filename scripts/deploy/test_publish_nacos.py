import contextlib
import io
import importlib.util
import json
import os
import secrets
import tempfile
import unittest
import urllib.parse
import urllib.request
from pathlib import Path
from unittest.mock import patch

spec = importlib.util.spec_from_file_location(
    "publish_nacos", Path(__file__).with_name("publish-nacos.py"))
publish_nacos = importlib.util.module_from_spec(spec)
spec.loader.exec_module(publish_nacos)


class FakeResponse:
    def __init__(self, body):
        self.body = body

    def read(self, size=-1):
        return self.body if size < 0 else self.body[:size]

    def __enter__(self):
        return self

    def __exit__(self, *_):
        return False


# Test fixture token is generated per run; it never authenticates a real system.
FIXTURE_ACCESS_TOKEN = secrets.token_urlsafe(18)


class FakeOpener:
    def __init__(self, content):
        self.content = content.encode()
        self.calls = []

    def open(self, request, timeout):
        url = urllib.parse.urlsplit(request.full_url)
        values = urllib.parse.parse_qs((request.data or url.query.encode()).decode())
        self.calls.append((url.path, request.method, values, timeout))
        self.headers = request.headers
        if url.path.endswith("/nacos/v3/auth/user/login"):
            return FakeResponse(json.dumps({"data": {"accessToken": FIXTURE_ACCESS_TOKEN}}).encode())
        if request.method == "POST":
            self.content = values["content"][0].encode()
            return FakeResponse(b"true")
        return FakeResponse(self.content)


class PublishNacosTest(unittest.TestCase):
    def run_publish(self, auth_enabled, opener, include_credentials=False, data_id="memory-service.yaml",
                    check_only=False):
        with tempfile.TemporaryDirectory() as temp_dir:
            service_name = data_id.removesuffix(".yaml")
            content = f"spring:\n  application:\n    name: {service_name}\n"
            Path(temp_dir, data_id).write_text(content, encoding="utf-8")
            environment = {
                "NACOS_NAMESPACE": "BK-AGENT",
                "NACOS_CONFIG_GROUP": "DEFAULT_GROUP",
                "NACOS_CONFIG_DATA_IDS": data_id,
                "NACOS_AUTH_ENABLE": auth_enabled,
                "NACOS_TEMPLATE_DIR": temp_dir,
            }
            if include_credentials:
                environment.update({"NACOS_ADMIN_USERNAME": "fixture-admin", "NACOS_ADMIN_PASSWORD": "fixture-password"})
            output = io.StringIO()
            with patch.dict(os.environ, environment, clear=True), \
                    patch.object(publish_nacos.urllib.request, "build_opener", return_value=opener), \
                    contextlib.redirect_stdout(output):
                publish_nacos.main(check_only=check_only)
            return output.getvalue()

    def test_check_existing_never_publishes_even_on_drift(self):
        for body in ("spring:\n  application:\n    name: memory-service\n", "unreviewed"):
            opener = FakeOpener(body)
            if body == "unreviewed":
                with self.assertRaises(ValueError):
                    self.run_publish("false", opener, check_only=True)
            else:
                self.assertIn("Verified existing", self.run_publish("false", opener, check_only=True))
            self.assertEqual(["GET"], [call[1] for call in opener.calls])

    def test_auth_disabled_publishes_only_allowlisted_config_without_login(self):
        content = "spring:\n  application:\n    name: memory-service\n"
        opener = FakeOpener(content)

        output = self.run_publish("false", opener)

        self.assertFalse(any(path.endswith("/auth/user/login") for path, *_ in opener.calls))
        self.assertEqual(2, len(opener.calls))
        self.assertTrue(all(path == "/nacos/v1/cs/configs" for path, *_ in opener.calls))
        self.assertTrue(all("accessToken" not in values for _, _, values, _ in opener.calls))
        self.assertNotIn(FIXTURE_ACCESS_TOKEN, output)

    def test_runtime_entry_configs_are_explicitly_allowlisted(self):
        for data_id in ("interview-service.yaml", "gateway.yaml"):
            with self.subTest(data_id=data_id):
                content = f"spring:\n  application:\n    name: {data_id.removesuffix('.yaml')}\n"
                opener = FakeOpener(content)

                output = self.run_publish("false", opener, data_id=data_id)

                config_calls = [call for call in opener.calls if call[0] == "/nacos/v1/cs/configs"]
                self.assertEqual(2, len(config_calls))
                self.assertTrue(all(values.get("dataId") == [data_id] for _, _, values, _ in config_calls))
                self.assertNotIn(FIXTURE_ACCESS_TOKEN, output)

    def test_auth_enabled_uses_admin_and_sends_token_without_printing_it(self):
        content = "spring:\n  application:\n    name: memory-service\n"
        opener = FakeOpener(content)

        output = self.run_publish("true", opener, include_credentials=True)

        self.assertEqual(1, sum(path.endswith("/auth/user/login") for path, *_ in opener.calls))
        login_call = next(call for call in opener.calls if call[0].endswith("/auth/user/login"))
        self.assertEqual(["fixture-admin"], login_call[2]["username"])
        config_calls = [call for call in opener.calls if call[0] == "/nacos/v1/cs/configs"]
        self.assertEqual(2, len(config_calls))
        self.assertEqual("Bearer " + FIXTURE_ACCESS_TOKEN, opener.headers["Authorization"])
        self.assertTrue(all("accessToken" not in values for _, _, values, _ in config_calls))
        self.assertNotIn(FIXTURE_ACCESS_TOKEN, output)
        self.assertNotIn("fixture-password", output)

    def test_request_keeps_template_octets_and_cas_in_header_only(self):
        api = publish_nacos.Nacos(publish_nacos.LOCAL)
        raw = b"password: ${DB_PASSWORD:}\r\n"
        with patch.object(api.opener, "open", side_effect=[FakeResponse(b"true"), FakeResponse(raw)]) as send:
            api.publish("gateway.yaml", raw, cas="a" * 32)
        request = send.call_args_list[0].args[0]
        self.assertEqual(raw.decode(), urllib.parse.parse_qs(request.data.decode())["content"][0])
        self.assertEqual("a" * 32, request.get_header("Casmd5"))
        self.assertNotIn(b"casMd5", request.data)

    def test_requires_namespace_id_not_display_name_or_tenant_config(self):
        api = publish_nacos.Nacos(publish_nacos.LOCAL)
        for rows, exists in [([{"namespaceShowName": "BK-AGENT"}], False), ([{"namespace": "BK-AGENT"}], True)]:
            with self.subTest(exists=exists), patch.object(api.opener, "open", return_value=FakeResponse(
                    json.dumps({"code": 0, "data": rows}).encode())) as send:
                if exists:
                    api.require_namespace(FIXTURE_ACCESS_TOKEN)
                else:
                    with self.assertRaises(ValueError):
                        api.require_namespace(FIXTURE_ACCESS_TOKEN)
                req = send.call_args.args[0]
                self.assertEqual("Bearer " + FIXTURE_ACCESS_TOKEN, req.get_header("Authorization"))
                self.assertNotIn(FIXTURE_ACCESS_TOKEN, req.full_url)

    def test_only_explicit_missing_is_creatable(self):
        api = publish_nacos.Nacos(publish_nacos.LOCAL)
        for status, body, missing in [(404, b"config data not exist\n", True), (404, b"other", False),
                                      (403, b"config data not exist", False)]:
            err = urllib.error.HTTPError("test", status, "error", {}, io.BytesIO(body))
            with self.subTest(status=status, body=body), patch.object(api.opener, "open", side_effect=err):
                if missing:
                    self.assertIsNone(api.read("gateway.yaml"))
                else:
                    with self.assertRaises(urllib.error.HTTPError):
                        api.read("gateway.yaml")

    def test_remote_hosts_proxy_and_redirects_are_not_allowed(self):
        for base in ("http://localhost:8848", "https://example.test", "http://127.0.0.1:8848@other"):
            with self.assertRaises(ValueError):
                publish_nacos.Nacos(base)
        with patch.dict(os.environ, {"http_proxy": "http://proxy.invalid"}), \
                patch.object(urllib.request, "build_opener") as opener:
            publish_nacos.Nacos(publish_nacos.LOCAL)
        proxy, redirects = opener.call_args.args
        self.assertEqual({}, proxy.proxies)
        with self.assertRaises(ValueError):
            redirects.redirect_request(None, None, 302, None, {}, "https://other.invalid")

    def test_auth_mode_must_be_explicit(self):
        with self.assertRaisesRegex(ValueError, "Explicit Nacos authentication mode"):
            self.run_publish("", FakeOpener(""))

    def test_auth_enabled_requires_admin_credentials(self):
        with self.assertRaisesRegex(ValueError, "Explicit Nacos Admin publication credentials"):
            self.run_publish("true", FakeOpener(""))


if __name__ == "__main__":
    unittest.main()
