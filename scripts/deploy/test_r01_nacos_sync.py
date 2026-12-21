"""r01 离线回归：不访问 Docker、Nacos 或根 .env。"""
import contextlib
import hashlib
import http.client
import importlib.util
import io
import json
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
import unittest
from unittest.mock import Mock, call, patch

spec = importlib.util.spec_from_file_location("sync_r01", Path(__file__).with_name("r01-nacos-sync.py"))
r01 = importlib.util.module_from_spec(spec)
spec.loader.exec_module(r01)
IDS = sorted(r01.pub.ALLOWED)
MEDIA = "media-worker-service.yaml"
PIPE = "npipe:////./pipe/dockerDesktopLinuxEngine"
BEFORE = "cfe4ec41ba933106ca56ab15d6696c6b8b323416"


class GatesTest(unittest.TestCase):
    def test_all_twelve_real_templates_including_rag_anchors(self):
        self.assertEqual(12, len(IDS))
        for name in IDS:
            with self.subTest(name=name):
                r01.inspect_template(r01.pub.template(r01.ROOT / "nacos", name))

    def test_literal_credentials_and_ambiguous_yaml_are_rejected(self):
        cases = ["password: literal", "x: {apiKey: '${KEY:literal}'}", "- token: literal", "secret: |\n  literal",
                 "client-secret: &ref literal\nx: *ref", "a: &ref literal\nx: {secret: *ref}",
                 "secret: ${S}\nsecret: literal", "password: literal\npassword: ${P}", "x: one\nx: two",
                 "a: &map {bearerToken: literal}\nb: {<<: *map, bearerToken: '${TOKEN}'}",
                 "a: &loop {b: *loop}", "x: 'https://user:pass@host'", "x: ${DB_PASSWORD:literal}",
                 "x: '-----BEGIN PRIVATE KEY-----'", "secret: [literal]", "token: {other: literal}"]
        for content in cases:
            with self.subTest(content=content), self.assertRaises(r01.Refused):
                r01.inspect_template(content.encode())
        r01.inspect_template(b"base: &ref {password: '${DB_PASSWORD:}'}\ncopy: {<<: *ref}\n")

    def test_only_reviewed_local_ancestor_commit_is_a_baseline(self):
        for ref in ("HEAD", "HEAD~1", "--help", "main", "../fake", "file:///fake"):
            with self.assertRaises(r01.Refused):
                r01.base_commit(ref)
        with patch.object(r01, "command", side_effect=[BEFORE.encode(), r01.Refused("not ancestor")]):
            with self.assertRaises(r01.Refused):
                r01.base_commit(BEFORE)
        self.assertEqual(BEFORE, r01.base_commit(BEFORE[:8]))
        self.assertIsNotNone(r01.baseline(BEFORE, "gateway.yaml"))
        with patch.object(r01, "command", return_value=b""):
            self.assertIsNone(r01.baseline(BEFORE, IDS[0]))
        with patch.object(r01, "command", return_value=b"120000 blob " + b"a" * 40 + b"\tnacos/gateway.yaml\n"):
            with self.assertRaises(r01.Refused):
                r01.baseline(BEFORE, "gateway.yaml")

    def test_remote_context_or_host_cannot_be_used(self):
        with patch.dict(os.environ, {"DOCKER_HOST": "tcp://localhost:2375"}, clear=True), patch.object(r01, "command") as run:
            with self.assertRaises(r01.Refused):
                r01.docker_pipe()
            run.assert_not_called()
        with patch.dict(os.environ, {}, clear=True), patch.object(r01, "command", return_value=b"ssh://elsewhere"):
            with self.assertRaises(r01.Refused):
                r01.docker_pipe()

    def test_check_identity_labels_published_port_network_id_and_pinned_version(self):
        net_id, cid = "b" * 64, "c" * 64
        net = [net_id, r01.PROJECT, "bk"]
        instance = [cid, "/" + r01.CONTAINER, "running", r01.IMAGE, r01.PROJECT, "nacos",
                    [{"HostIp": "127.0.0.1", "HostPort": "8848"}], {r01.NETWORK: {"NetworkID": net_id}}]
        for which, index, replacement in [(None, 0, None), (0, 1, "another"), (0, 2, "other"),
                                          (1, 1, "/other"), (1, 2, "exited"), (1, 3, "unpinned"),
                                          (1, 4, "foreign"), (1, 5, "other"), (1, 6, [{"HostIp": "0.0.0.0", "HostPort": "8848"}]),
                                          (1, 7, {r01.NETWORK: {"NetworkID": "a" * 64}})]:
            rows = [net.copy(), instance.copy()]
            if which is not None:
                rows[which][index] = replacement
            with self.subTest(which=which, index=index), patch.object(r01, "command", side_effect=[
                    "\n".join(map(json.dumps, row)).encode() for row in rows]) as cmd:
                if which is None:
                    self.assertEqual((cid, net_id), r01.target(PIPE))
                else:
                    with self.assertRaises(r01.Refused):
                        r01.target(PIPE)
                self.assertTrue(all(call.args[0][1:3] == ["--host", PIPE] for call in cmd.call_args_list))

    def test_compose_projection_only_publication_fields_and_exact_selection(self):
        for ids in [IDS, IDS[:-1], IDS + IDS[:1], ["mysql-common.yaml"], []]:
            env = dict.fromkeys(r01.PUBLISH_KEYS, "")
            env.update(COMPOSE_PROJECT_NAME=r01.PROJECT, NACOS_NAMESPACE="BK-AGENT", NACOS_CONFIG_GROUP="DEFAULT_GROUP",
                       NACOS_CONFIG_DATA_IDS=" ".join(ids), NACOS_AUTH_ENABLE="false")
            with self.subTest(ids=ids), patch.object(r01, "command", return_value=json.dumps(
                    {"services": {"publication": {"environment": env}}}).encode()) as cmd:
                if ids == IDS:
                    self.assertEqual(IDS, r01.settings(PIPE)[1])
                else:
                    with self.assertRaises(ValueError):
                        r01.settings(PIPE)
                projection = json.loads(cmd.call_args.kwargs["stdin"])
                self.assertEqual(set(r01.PUBLISH_KEYS), set(projection["services"]["publication"]["environment"]))
                self.assertNotIn("NACOS_PASSWORD", r01.PUBLISH_KEYS)
                self.assertIn("--env-file", cmd.call_args.args[0])
                self.assertNotIn("run", cmd.call_args.args[0])
        with patch.dict(os.environ, {"NACOS_ADMIN_PASSWORD": "shell", "DOCKER_HOST": "foreign",
                                     "COMPOSE_PROJECT_NAME": "foreign"}), patch.object(subprocess, "run",
                    return_value=subprocess.CompletedProcess([], 0, b"", b"")) as run:
            r01.command(["docker", "version"])
            self.assertFalse(set(run.call_args.kwargs["env"]) & {"NACOS_ADMIN_PASSWORD", "DOCKER_HOST", "COMPOSE_PROJECT_NAME"})

    def test_only_rejects_unknown_multiple_or_unbased_selection_before_access(self):
        cases = [(["--only", "../" + MEDIA], SystemExit), (["--only", "*"], SystemExit),
                 (["--only", MEDIA + ",gateway.yaml"], SystemExit),
                 (["--only", MEDIA, "--only", "gateway.yaml"], r01.Refused),
                 (["--only", MEDIA, "--only", MEDIA], r01.Refused), ([], r01.Refused)]
        with patch.object(r01, "command") as run, contextlib.redirect_stderr(io.StringIO()):
            for options, error in cases:
                args = ["check", "--base-ref", BEFORE, *options] if options else ["check", "--only", MEDIA]
                with self.subTest(args=args), self.assertRaises(error):
                    r01.main(args)
            run.assert_not_called()

    def test_absent_namespace_stops_before_any_config_read_even_with_client_auth_off(self):
        api = Mock()
        api.require_namespace.side_effect = ValueError("not present")
        with patch.object(r01, "docker_pipe", return_value=PIPE), patch.object(r01, "target"), \
                patch.object(r01, "settings", return_value=({"NACOS_AUTH_ENABLE": "false", "NACOS_ADMIN_USERNAME": "admin",
                    "NACOS_ADMIN_PASSWORD": "fixture"}, IDS)), patch.object(r01.pub, "Nacos", return_value=api), \
                self.assertRaises(ValueError):
            r01.main(["check"])
        api.require_namespace.assert_called_once_with(api.login.return_value)
        api.read.assert_not_called()
        api.publish.assert_not_called()


class FlowTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.folder = Path(self.tmp.name)
        self.vault = self.folder / "before"
        self.vault.mkdir(mode=0o700)
        self.desired = b"example: ${VALUE:}\r\n"
        for name in IDS:
            (self.folder / name).write_bytes(self.desired)
        self.api = Mock()
        self.remote = {}
        self.api.read.side_effect = self.remote.get
        self.guard = Mock()
        self.validate_acl = patch.object(r01, "private")
        self.validate_acl.start()
        self.addCleanup(self.validate_acl.stop)
        self.old = b"example: old\n"
        self.output = io.StringIO()

        def publish(name, desired, cas):
            current = self.remote.get(name)
            self.assertEqual(r01.ABSENT_CAS if current is None else hashlib.md5(current).hexdigest(), cas)
            self.remote[name] = desired
        self.api.publish.side_effect = publish

    def sync(self, action, ids, old=None, *, only=None):
        with contextlib.redirect_stdout(self.output), patch.object(r01, "baseline", return_value=old):
            return r01.sync(self.api, action, ids, BEFORE if old else None, self.folder, self.vault, self.guard,
                            only=only)

    def test_only_cli_full_preflight_then_one_backup_and_raw_cas(self):
        raw = self.old.replace(b"\n", b"\r\n")
        self.remote.update(dict.fromkeys(IDS, self.desired))
        self.remote.update({MEDIA: raw, "gateway.yaml": self.old})
        env = {"NACOS_AUTH_ENABLE": "true", "NACOS_ADMIN_USERNAME": "admin", "NACOS_ADMIN_PASSWORD": "fixture"}
        options = ["--only", MEDIA, "--base-ref", BEFORE]
        with patch.object(r01, "docker_pipe", return_value=PIPE), patch.object(r01, "target") as target, \
                patch.object(r01, "settings", return_value=(env, IDS)) as settings, \
                patch.object(r01, "base_commit", return_value=BEFORE), patch.object(r01, "baseline", return_value=self.old), \
                patch.object(r01.pub, "Nacos", return_value=self.api), patch.object(r01.pub, "template", return_value=self.desired), \
                contextlib.redirect_stdout(self.output):
            self.assertEqual(2, r01.main(["check", *options]))
            self.assertCountEqual(IDS, [c.args[0] for c in self.api.read.call_args_list])
            self.api.publish.assert_not_called()
            self.assertEqual([], list(self.vault.iterdir()))
            target.reset_mock()
            self.api.reset_mock()
            self.assertEqual(0, r01.main(["apply", *options, "--backup-dir", str(self.vault)]))
            self.assertEqual([call(PIPE)] * 2, settings.call_args_list)
            self.assertEqual([call(PIPE)] * 3, target.call_args_list)
            self.assertEqual([call(self.api.login.return_value)] * 2, self.api.require_namespace.call_args_list)
            self.assertEqual(self.api.login.return_value, self.api.config_token)
            self.assertCountEqual(IDS, [c.args[0] for c in self.api.read.call_args_list[:-1]])
            self.assertEqual(call(MEDIA), self.api.read.call_args_list[-1])
            self.api.publish.assert_called_once_with(MEDIA, self.desired, cas=hashlib.md5(raw).hexdigest())
            self.assertEqual([self.vault / MEDIA], list(self.vault.iterdir()))
            self.assertEqual(raw, (self.vault / MEDIA).read_bytes())
            self.assertEqual(self.old, self.remote["gateway.yaml"])
            self.api.publish.reset_mock()
            self.assertEqual(0, r01.main(["check", *options]))
            self.assertEqual(0, r01.main(["apply", *options, "--backup-dir", str(self.vault)]))
            self.api.publish.assert_not_called()
            self.assertEqual(raw, (self.vault / MEDIA).read_bytes())

    def test_only_rejects_incomplete_preflight_or_unauthorized_target(self):
        for ids, only in [([MEDIA], MEDIA), (IDS + [MEDIA], MEDIA), (IDS, "mysql-common.yaml")]:
            with self.subTest(ids=ids, only=only), self.assertRaises(r01.Refused):
                self.sync("apply", ids, self.old, only=only)
        self.api.read.assert_not_called()
        self.api.publish.assert_not_called()

    def test_only_blocks_drift_missing_or_read_error_anywhere_before_backup_or_write(self):
        for name in (MEDIA, IDS[-1]):
            for invalid in (b"unknown", None, ValueError("sensitive-response")):
                def read(item):
                    if item != name:
                        return self.old
                    if isinstance(invalid, ValueError):
                        raise invalid
                    return invalid

                self.api.read.side_effect = read
                for action in ("check", "apply"):
                    with self.subTest(name=name, invalid=invalid, action=action):
                        self.assertEqual(1, self.sync(action, IDS, self.old, only=MEDIA))
        self.api.publish.assert_not_called()
        self.assertEqual([], list(self.vault.iterdir()))
        self.assertNotIn("sensitive-response", self.output.getvalue())

    def test_only_rejects_item_absent_from_git_baseline_even_if_already_same(self):
        self.remote.update(dict.fromkeys(IDS, self.desired))
        for missing in (MEDIA, IDS[-1]):
            with self.subTest(missing=missing), contextlib.redirect_stdout(self.output), patch.object(
                    r01, "baseline", side_effect=lambda _, name: None if name == missing else self.old):
                self.assertEqual(1, r01.sync(self.api, "apply", IDS, BEFORE, self.folder, self.vault, self.guard,
                                             only=MEDIA))
        self.api.publish.assert_not_called()
        self.assertEqual([], list(self.vault.iterdir()))

    def test_only_never_rebases_on_a_second_read_or_retries_a_conflict(self):
        for latest in (None, self.old.replace(b"\n", b"\r\n"), self.old):
            with self.subTest(latest=latest):
                self.api.reset_mock()
                self.api.read.side_effect = [self.desired] * 11 + [self.old, latest]
                self.api.publish.side_effect = ValueError("CAS rejected")
                self.assertEqual(1, self.sync("apply", IDS, self.old, only=MEDIA))
                self.assertEqual([call(MEDIA)] * 2, self.api.read.call_args_list[-2:])
                self.assertEqual(int(latest == self.old), self.api.publish.call_count)
                self.assertEqual(self.old, (self.vault / MEDIA).read_bytes())

    def test_check_does_not_backup_or_publish_and_drift_does_not_block_independent_apply(self):
        drift, create, update, same = IDS[:4]
        secret = secrets.token_bytes(16).hex().encode()
        raw = self.old.replace(b"\n", b"\r\n")
        self.remote.update({drift: secret, update: raw, same: r01.pub.normalize(self.desired)})
        self.assertEqual(1, self.sync("check", IDS[:4], self.old))
        self.api.publish.assert_not_called()
        self.assertEqual([], list(self.vault.iterdir()))
        (self.vault / update).write_bytes(raw)
        self.assertEqual(1, self.sync("apply", IDS[:4], self.old))
        self.assertEqual([create, update], [c.args[0] for c in self.api.publish.call_args_list])
        self.assertEqual(self.desired, self.remote[create])
        self.assertEqual(secret, self.remote[drift])
        self.assertEqual(secret, (self.vault / drift).read_bytes())
        self.assertEqual(raw, (self.vault / update).read_bytes())
        self.assertNotIn(secret.decode(), self.output.getvalue())
        self.api.publish.reset_mock()
        self.assertEqual(0, self.sync("check", [create, update, same]))
        self.assertEqual(0, self.sync("apply", [create, update, same], self.old))
        self.api.publish.assert_not_called()
        self.assertEqual(raw, (self.vault / update).read_bytes())

    def test_no_baseline_never_trusts_arbitrary_remote_or_backup(self):
        name, create = IDS[:2]
        self.remote[name] = self.old
        (self.vault / name).write_bytes(self.old)
        self.assertEqual(2, self.sync("check", [create]))
        self.assertEqual(1, self.sync("apply", [name, create]))
        self.assertEqual([create], [c.args[0] for c in self.api.publish.call_args_list])

    def test_bad_preimage_never_overwritten(self):
        name = IDS[0]
        self.remote[name] = self.old
        path = self.vault / name
        path.write_bytes(b"other preimage")
        self.assertEqual(1, self.sync("apply", [name], self.old))
        self.assertEqual(b"other preimage", path.read_bytes())
        self.api.publish.assert_not_called()

    def test_changed_before_write_or_cas_conflict_never_retried(self):
        name = IDS[0]
        for at_check in (True, False):
            self.api.reset_mock()
            self.api.read.side_effect = [None, b"concurrent" if at_check else None]
            self.api.publish.side_effect = ValueError("CAS rejected; sensitive response")
            self.assertEqual(1, self.sync("apply", [name]))
            self.assertEqual(0 if at_check else 1, self.api.publish.call_count)
        self.assertNotIn("sensitive response", self.output.getvalue())

    def test_malformed_http_status_never_logs_remote_message_or_blocks_other_item(self):
        self.api.read.side_effect = [http.client.BadStatusLine("sensitive-remote-body"), None]
        self.assertEqual(1, self.sync("check", IDS[:2]))
        self.assertEqual(2, self.api.read.call_count)
        self.assertNotIn("sensitive-remote-body", self.output.getvalue())

    def test_template_refusal_per_item_and_target_failure_global(self):
        bad, good, other = IDS[:3]
        (self.folder / bad).write_bytes(b"password: example-do-not-print")
        self.assertEqual(1, self.sync("apply", [bad, good]))
        self.assertEqual([good], [c.args[0] for c in self.api.publish.call_args_list])
        self.assertNotIn("example-do-not-print", self.output.getvalue())
        self.api.reset_mock()
        self.guard.side_effect = ValueError("target changed")
        self.assertEqual(1, self.sync("apply", [other, good]))
        self.api.read.assert_called_once_with(other)
        self.api.publish.assert_not_called()


if __name__ == "__main__":
    unittest.main()
