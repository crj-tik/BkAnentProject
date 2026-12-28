"""只读预检的命令替身，不连接 Docker。"""
import json
from pathlib import Path
import runpy
import unittest


tool = runpy.run_path(str(Path(__file__).with_name("t05_live_preflight.py")))
APPS = tool["APPS"]
INFRA = tool["INFRA"]
JARS = {name: str(i + 1) * 64 for i, name in enumerate(APPS)}


class InventoryTest(unittest.TestCase):
    def setUp(self):
        self.services = list(APPS + INFRA)
        self.revision = tool["BASE"]
        self.jars = dict(JARS)
        self.kernel = 262144
        self.epoch = "today"
        self.commands = []

    def docker(self, *args):
        self.commands.append(args)
        self.assertEqual("docker", args[0])
        if args[1] == "info":
            return "29.8.0 linux 8 8023859200"
        if args[1] == "compose":
            return "v2.36.0"
        if args[1] == "ps":
            return "\n".join(f"{name} {name}" for name in self.services)
        if args[1] == "image":
            return self.revision
        if args[1] == "inspect":
            if args[3] == "{{.State.StartedAt}}":
                return self.epoch
            return "sha256:shared today 0 false healthy"
        if args[1] == "exec":
            if args[3] == "sha256sum":
                return self.jars[args[2]] + " file"
            if args[3] == "cat":
                return str(self.kernel)
            self.assertEqual("sh", args[3])
            self.assertIn("/proc/1/cmdline", args[5])
            return ""
        self.fail("出现非预期调用")

    def check_inventory(self):
        return tool["collect"]("rag-test", JARS, self.docker)

    def test_matching_inventory_is_never_authorization(self):
        report = self.check_inventory()
        self.assertEqual("INVENTORY_MATCHED", report["status"])
        self.assertFalse(report["authorized"])
        self.assertEqual(14, len(report["services"]))
        self.assertNotIn("Config.Env", str(self.commands))

    def test_wrong_version_and_jar_and_incomplete_services_are_all_retained(self):
        self.services.remove("memory-service")
        self.services.append("redis")
        self.revision = "e" * 40
        self.jars["agent-service"] = "f" * 64
        self.kernel = 65530
        self.epoch = "later"
        result = self.check_inventory()
        self.assertEqual("BLOCKED", result["status"])
        for item in ("MISSING:memory-service", "JAR:agent-service", "REVISION:auth-service",
                     "MAX_MAP_COUNT", "AMBIGUOUS:redis", "RESTARTED:rag-service"):
            self.assertIn(item, result["blockers"])

    def test_docker_failure_is_redacted_and_project_is_mandatory(self):
        def fail(*args):
            raise RuntimeError("sensitive stderr")
        report = tool["collect"]("rag-test", JARS, fail)
        self.assertIn("ENGINE_UNVERIFIED", report["blockers"])
        self.assertNotIn("sensitive", json.dumps(report))
        with self.assertRaises(ValueError):
            tool["collect"]("", JARS, fail)


if __name__ == "__main__":
    unittest.main()
