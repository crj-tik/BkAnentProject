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


if __name__ == "__main__":
    unittest.main()
