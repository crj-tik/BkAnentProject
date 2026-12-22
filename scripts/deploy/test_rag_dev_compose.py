"""离线展开 RAG 开发编排，不读取本地密钥，也不创建容器。"""

import json
import os
from pathlib import Path
import subprocess
import unittest


ROOT = Path(__file__).resolve().parents[2]
INFRA = {"mysql", "nacos", "config-init", "elasticsearch", "milvus", "milvus-etcd", "milvus-minio"}


def render(*profiles, compose_file="docker-compose.rag-dev.yml"):
    # 用模板和进程内占位值检查路由，不打印展开后的环境变量。
    env = {k: v for k, v in os.environ.items() if k.upper() in {
        "PATH", "SYSTEMROOT", "USERPROFILE", "HOME", "TEMP", "TMP", "PROGRAMFILES",
    }}
    for name in (
        "MYSQL_ROOT_PASSWORD", "PLATFORM_OPERATIONS_DB_PASSWORD", "PLATFORM_OPERATIONS_SOURCE_DB_PASSWORD",
        "RAG_MYSQL_PASSWORD", "MINIO_ROOT_PASSWORD", "MILVUS_MINIO_ROOT_USER", "MILVUS_MINIO_ROOT_PASSWORD",
        "AUTH_TOKEN_SECRET", "INTERVIEW_TICKET_SECRET", "SILICONFLOW_API_KEY",
        "MINIO_ACCESS_KEY", "MINIO_SECRET_KEY", "MINIO_BUCKET",
        "MINIO_ROOT_USER", "RAG_LOCAL_REDIS_PASSWORD", "R01_REDIS_TRUSTSTORE_PASSWORD",
        "RAG_AUTH_RPC_SECRET", "AGENT_RAG_RPC_SECRET", "LISTING_RAG_RPC_SECRET", "MEMORY_RAG_RPC_SECRET",
        "AUTH_RAG_RPC_RESPONSE_SECRET", "MYSQL_MCP_PASSWORD", "MYSQL_MCP_TOKEN",
    ):
        env[name] = f"test-{name}"
    env.update(HOST_BIND_ADDRESS="0.0.0.0", ELASTICSEARCH_BIND_ADDRESS="0.0.0.0")
    raw = subprocess.check_output([
        "docker", "compose", "--env-file", ".env.example", "-f", compose_file,
        *profiles, "config", "--no-env-resolution", "--format", "json",
    ], cwd=ROOT, env=env)
    return json.loads(raw)


class RagDevComposeTest(unittest.TestCase):
    def test_no_local_model_deployment_in_any_profile(self):
        for filename in ("docker-compose.yml", "docker-compose.rag-dev.yml"):
            with self.subTest(compose=filename):
                config = render("--profile", "*", compose_file=filename)
                clients = []
                for name, service in config["services"].items():
                    self.assertNotRegex(f"{name} {service['image']}".lower(), r"rerank|embedding|ollama")
                    if "SILICONFLOW_API_KEY" in service.get("environment", {}):
                        clients.append(name)
                self.assertEqual(["rag-service"], clients)
                self.assertEqual({"bk"}, set(config["services"]["rag-service"]["networks"]))

    def test_media_uses_the_bucket_identity_not_storage_root(self):
        services = render("--profile", "*", compose_file="docker-compose.yml")["services"]
        root = services["minio"]["environment"]["MINIO_ROOT_PASSWORD"]
        init = services["minio-init"]["environment"]
        media = services["media-worker-service"]["environment"]
        for key in ("MINIO_ACCESS_KEY", "MINIO_SECRET_KEY", "MINIO_BUCKET"):
            self.assertEqual(f"test-{key}", init[key])
            self.assertEqual(init[key], media[key])
        self.assertNotIn(root, media.values())
        clients = {name for name, svc in services.items() if "MINIO_SECRET_KEY" in svc.get("environment", {})}
        self.assertEqual({"minio-init", "media-worker-service"}, clients)

    def test_infrastructure_only(self):
        config = render()
        self.assertEqual("bk-rag-dev", config["name"])
        self.assertEqual(INFRA, set(config["services"]))
        for volume in config["volumes"].values():
            self.assertTrue(volume["name"].startswith("bk-rag-dev_"))

    def test_local_resources_and_rag_dependencies(self):
        services = render("--profile", "*")["services"]
        self.assertEqual(INFRA | {"rag-service"}, set(services))
        for name, service in services.items():
            self.assertEqual("no", service["restart"])
            self.assertGreater(int(service["mem_limit"]), 0)
            for port in service.get("ports", []):
                self.assertEqual("127.0.0.1", port["host_ip"])
        self.assertNotIn("ports", services["milvus-etcd"])
        self.assertEqual("rag-service.yaml", services["config-init"]["environment"]["NACOS_CONFIG_DATA_IDS"])
        rag = services["rag-service"]
        self.assertEqual("rag_runtime", rag["environment"]["MYSQL_USER"])
        self.assertEqual(services["mysql"]["environment"]["RAG_DEV_MYSQL_PASSWORD"],
                         rag["environment"]["MYSQL_PASSWORD"])
        for name in ("mysql", "elasticsearch", "milvus"):
            self.assertEqual("service_healthy", rag["depends_on"][name]["condition"])
        self.assertEqual("service_completed_successfully", rag["depends_on"]["config-init"]["condition"])


class R01ComposeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.model = render(compose_file="docker-compose.r01.yml")
        cls.services = cls.model["services"]

    def test_project_lifecycle(self):
        self.assertEqual("bk-rag-dev-r01", self.model["name"])
        self.assertEqual(INFRA | {"auth-service", "redis", "rag-service", "minio", "mysql-mcp",
                                  "rocketmq-namesrv", "rocketmq-broker", "rocketmq-store-init",
                                  "volume-init", "rag-workbench"}, set(self.services))
        self.assertEqual({"bk"}, set(self.model["networks"]))
        network = self.model["networks"]["bk"]
        self.assertTrue(network["external"])
        self.assertEqual("bk-rag-dev-r01_bk", network["name"])
        jobs = {"volume-init", "config-init", "rocketmq-store-init"}
        for name, svc in self.services.items():
            self.assertEqual("no" if name in jobs else "unless-stopped", svc["restart"], name)
            if name not in jobs:
                self.assertIn("test", svc["healthcheck"], name)
                self.assertEqual({"bk"}, set(svc["networks"]))
            for p in svc.get("ports", []):
                self.assertEqual("127.0.0.1", p["host_ip"])
        for name, dependencies in {
            "config-init": {"nacos"}, "milvus": {"milvus-etcd", "milvus-minio"},
            "auth-service": {"mysql", "redis", "config-init"},
            "rag-service": {"auth-service", "mysql", "config-init", "milvus", "elasticsearch"},
            "mysql-mcp": {"mysql"}, "rocketmq-broker": {"rocketmq-store-init", "rocketmq-namesrv"},
            "rag-workbench": {"volume-init"},
        }.items():
            for dep in dependencies:
                expected = "service_completed_successfully" if dep in jobs else "service_healthy"
                self.assertEqual(expected, self.services[name]["depends_on"][dep]["condition"])
        self.assertIn("--check-only", self.services["config-init"]["entrypoint"])
        self.assertNotIn("NACOS_ADMIN_PASSWORD", self.services["config-init"]["environment"])
        for role in ("namesrv", "broker"):
            hook, = self.services["rocketmq-" + role]["pre_stop"]
            self.assertEqual(["sh", "mqshutdown", role], hook["command"])
        self.assertEqual("auth-service.yaml rag-service.yaml",
                         self.services["config-init"]["environment"]["NACOS_CONFIG_DATA_IDS"])

    def test_exact_volume_ownership_and_bind_paths(self):
        volumes = self.model["volumes"]
        expected = {}
        for owner, names in {
            "bk-rag-dev-r01": "mysql-data nacos-data elasticsearch-data milvus-data milvus-etcd-data milvus-minio-data",
            "bk-rag-auth-r01": "redis-data",
            "bk-rag-infra-r01": "minio-data rocketmq-broker-data",
            "bk-rag-workbench-r01": "maven-cache common-target rag-target",
        }.items():
            expected.update({n: owner + "_" + n for n in names.split()})
        self.assertEqual(expected, {k: v["name"] for k, v in volumes.items() if v["external"]})
        self.assertEqual(set(expected), set(volumes))
        for name, key, target in (
            ("redis", "redis-data", "/data"), ("minio", "minio-data", "/data"),
            ("rocketmq-broker", "rocketmq-broker-data", "/home/rocketmq/store"),
            ("rag-workbench", "maven-cache", "/home/ubuntu/.m2"),
            ("rag-workbench", "common-target", "/workspace/common/target"),
            ("rag-workbench", "rag-target", "/workspace/rag-service/target"),
        ):
            mount, = [v for v in self.services[name]["volumes"] if v["target"] == target]
            self.assertEqual(("volume", key), (mount["type"], mount["source"]))
        self.assertEqual(ROOT / "mysql-mcp", Path(self.services["mysql-mcp"]["build"]["context"]))
        broker, = [m for m in self.services["rocketmq-broker"]["volumes"] if m["type"] == "bind"]
        self.assertEqual(ROOT / "docker/dev-infra/rocketmq-broker.conf", Path(broker["source"]))

    def test_scoped_credentials_and_optional_services(self):
        all_services = render("--profile", "*", compose_file="docker-compose.r01.yml")["services"]
        self.assertEqual({"auth-forward", "rag-forward", "minio-init", "mysql-mcp-init"},
                         all_services.keys() - self.services.keys())
        for name in ("auth-forward", "rag-forward"):
            forward = all_services[name]
            self.assertEqual(["host-dubbo"], forward["profiles"])
            self.assertEqual("127.0.0.1", forward["ports"][0]["host_ip"])
            self.assertIn("test", forward["healthcheck"])
        for name in ("mysql-mcp-init", "minio-init"):
            self.assertEqual(["init"], all_services[name]["profiles"])
            self.assertEqual("no", all_services[name]["restart"])
        script, = all_services["minio-init"]["volumes"]
        self.assertEqual(ROOT / "docker/dev-infra/minio-init.sh", Path(script["source"]))
        for name in ("mysql-mcp-init", "mysql-mcp"):
            self.assertEqual("mysql", all_services[name]["environment"]["MYSQL_HOST"])
        self.assertEqual("mcp_ro", self.services["mysql-mcp"]["environment"]["MYSQL_USER"])
        rag = self.services["rag-service"]["environment"]
        self.assertEqual(("rag_runtime", "mysql", "http://elasticsearch:9200", "milvus"),
                         tuple(rag[k] for k in ("MYSQL_USER", "MYSQL_HOST", "RAG_ELASTICSEARCH_URIS", "RAG_MILVUS_HOST")))
        for name, svc in all_services.items():
            self.assertEqual(name == "rag-service", "SILICONFLOW_API_KEY" in svc.get("environment", {}))
        bench = self.services["rag-workbench"]
        self.assertEqual({"HOME", "MAVEN_CONFIG", "MAVEN_ARGS"}, set(bench["environment"]))
        self.assertFalse(bench.get("env_file") or bench.get("secrets") or bench.get("ports"))
        source = ROOT / "sql/migrations/20261012_rag_control.sql"
        sql, = [v for v in bench["volumes"] if v["target"].startswith("/workspace/sql")]
        self.assertEqual(source, Path(sql["source"]))
        self.assertEqual("/workspace/" + source.relative_to(ROOT).as_posix(), sql["target"])
        self.assertTrue(sql["read_only"])
        self.assertFalse(sql["bind"]["create_host_path"])


if __name__ == "__main__":
    unittest.main()
