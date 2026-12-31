"""验证准备流程的拒绝条件，所有 Compose 展开仅用空白占位环境。"""
import copy
import datetime
import json
from pathlib import Path
import runpy
import tempfile
import unittest

import yaml

PLAN = runpy.run_path(str(Path(__file__).with_name("t05_live_plan.py")))
ROOT = PLAN["SOURCE"]["ROOT"]
PROJECT, NET, IMAGE = "bk-rag-live-check", "172.30.76.0/24", "live-" + "a" * 64


def config(ledger="fresh", project=PROJECT, subnet=NET, policy="STRICT"):
    return PLAN["definition"](ROOT, project, subnet, ledger, IMAGE, policy)


class LivePlanTest(unittest.TestCase):
    def test_reject_invalid_conditions(self):
        for bad in (dict(ledger="recover"), dict(policy="unknown"),
                    dict(project="bk-rag-dev-r01"), dict(project="../bk-rag-live-other"),
                    dict(subnet="127.0.0.0/24"), dict(subnet="172.18.0.0/16")):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                config(**bad)

    def test_unapproved_source_is_rejected(self):
        with self.assertRaises(ValueError):
            PLAN["checked_source"](Path(__file__))

    def test_network_and_project_collisions(self):
        def engine(*args):
            if args[1] == "network":
                return "other" if args[2] == "ls" else json.dumps([{"Subnet": "172.30.0.0/16"}])
            return ""

        for run in (engine, lambda *a: "running", lambda *a: PROJECT + "_mysql" if a[1] == "volume" else "",
                    lambda *a: PROJECT + "_bk" if a[1] == "network" else ""):
            with self.assertRaises(ValueError):
                PLAN["check_engine"](PROJECT, NET, run)
        PLAN["check_engine"](PROJECT, "10.66.77.0/24", engine)

    def test_only_five_configs_and_private_es_network(self):
        selected = PLAN["templates"](ROOT, NET)
        self.assertEqual(set(selected), {name + ".yaml" for name in PLAN["APPS"]})
        http = yaml.safe_load(selected["rag-service.yaml"])["rag"]["http"]
        self.assertEqual(http["allowed-hosts"], ["elasticsearch", PLAN["HOST"]])
        self.assertEqual(http["internal-networks"], {"elasticsearch": [NET]})
        PLAN["SOURCE"]["verify_manifest"](ROOT)

    def test_real_compose_render_for_single_authorization_and_ledger_modes(self):
        scratch = ROOT / ".work" / str(datetime.date.today())
        scratch.mkdir(exist_ok=True, parents=True)
        with tempfile.TemporaryDirectory(prefix="t05-plan-", dir=scratch) as temp:
            for ledger in ("fresh", "resume"):
                policy = "STRICT" if ledger == "fresh" else "ALLOW_DEGRADED"
                model = config(ledger, policy=policy)
                resolved = PLAN["render"](Path(temp), model)
                PLAN["validate"](model, resolved)
                services = resolved["services"]
                self.assertEqual(15, len(services))
                for name in ("agent-service", "listing-master-service", "memory-service", "rag-service"):
                    environment = services[name]["environment"]
                    self.assertFalse(any("VERSIONED_AUTHORIZATION_REQUIRED" in key
                                         or key == "RAG_VERSIONED_AUTHORIZATION_ENABLED" for key in environment))
                rag = services["rag-service"]["environment"]
                self.assertEqual(rag["RAG_QWEN_EMBEDDING_PROFILE"], "base64-2560")
                self.assertEqual(rag["RAG_QWEN_LEDGER_MODE"], ledger)
                self.assertEqual(rag["RAG_QWEN_API_KEY"], "placeholder")
                self.assertEqual(rag["RAG_QWEN_VERIFIED_PAIR"], "placeholder")
                self.assertEqual(rag["SILICONFLOW_API_KEY"], "")
                memory = services["memory-service"]["environment"]
                self.assertEqual(memory["T05_PRIVATE_PREFERENCE_POLICY"], policy)
                self.assertEqual(services["listing-master-service"]["environment"]["T05_LISTING_SOURCE"], PLAN["TARGET"])
                for name in ("listing-master-service", "memory-service", "agent-service"):
                    self.assertEqual(services[name]["environment"]["SPRING_PROFILES_ACTIVE"], "distributed,t05-live-candidate")
                self.assertFalse(any("FAILUREPOLICY" in key for key in memory))
                self.assertEqual(memory["MEMORY_RAG_SEMANTIC_SCORING_VERSIONS"], PLAN["SCORE"])
                self.assertEqual(services["config-init"]["environment"]["NACOS_CONFIG_DATA_IDS"], PLAN["IDS"])
            for mutate in (lambda s: s["mysql"].update(ports=[3306]),
                           lambda s: s["agent-service"]["environment"].update(T05_LISTING_SOURCE=PLAN["TARGET"]),
                           lambda s: s["agent-service"]["environment"].update(T05_PRIVATE_PREFERENCE_POLICY="STRICT"),
                           lambda s: next(v for v in s["listing-master-service"]["volumes"]
                                          if v["target"] == PLAN["TARGET"]).update(read_only=False),
                           lambda s: s["agent-service"]["environment"].update(RAG_QWEN_API_KEY="wrong"),
                           lambda s: s["rag-service"]["environment"].update(RAG_MODEL_PROVIDER="siliconflow"),
                           lambda s: s["memory-service"]["networks"].update(egress={})):
                bad = copy.deepcopy(resolved)
                mutate(bad["services"])
                with self.assertRaises(ValueError):
                    PLAN["validate"](model, bad)


if __name__ == "__main__":
    unittest.main()
