"""离线检查真实 Compose 合并结果；只用公开模板和合成凭据，不连接基础设施。"""

import json
import os
from pathlib import Path
import re
import subprocess
import unittest


ROOT = Path(__file__).resolve().parents[2]
MAIN = "docker-compose.yml"
R01 = "docker/dev-infra/service-env.r01.yml"
GENERIC_DB = {"agent-service", "auth-service", "customer-service", "interview-service", "listing-master-service",
              "marketing-content-service", "memory-service", "notification-service"}
REDIS = {"auth-service", "agent-service", "platform-operations-service"}
SQL = GENERIC_DB | {"platform-operations-service", "rag-service"}


def render(*files, **settings):
    env = {k: v for k, v in os.environ.items() if k.upper() in {
        "PATH", "SYSTEMROOT", "USERPROFILE", "HOME", "TEMP", "TMP", "PROGRAMFILES"}}
    for key in ("MYSQL_ROOT_PASSWORD", "MINIO_ROOT_PASSWORD", "MILVUS_MINIO_ROOT_USER", "MILVUS_MINIO_ROOT_PASSWORD",
                "AUTH_TOKEN_SECRET", "INTERVIEW_TICKET_SECRET", "RAG_MYSQL_PASSWORD", "PLATFORM_OPERATIONS_DB_PASSWORD",
                "PLATFORM_OPERATIONS_SOURCE_DB_PASSWORD", "RAG_LOCAL_REDIS_PASSWORD", "SYSTEM_MODEL_API_KEY",
                "SYSTEM_IMAGE_API_KEY", "SILICONFLOW_API_KEY", "MINIO_SECRET_KEY"):
        env[key] = "fixture-" + key
    env.update(settings)
    cmd = ["docker", "compose", "--env-file", ".env.example"]
    for filename in files or (MAIN,):
        cmd.extend(["-f", filename])
    return json.loads(subprocess.check_output(cmd + ["--profile", "*", "config", "--no-env-resolution", "--format", "json"],
                                              env=env, cwd=ROOT))


def apps(config):
    return {name: svc["environment"] for name, svc in config["services"].items()
            if "SERVICE_ARTIFACT" in svc.get("environment", {})}


class ServiceEnvWiringTest(unittest.TestCase):
    def test_kolors_uses_explicit_image_key_and_independent_defaults(self):
        for overrides in ({}, {"SYSTEM_IMAGE_BASE_URL": "", "SYSTEM_IMAGE_MODEL": ""}):
            media = apps(render(SYSTEM_IMAGE_API_KEY="", **overrides))["media-worker-service"]
            self.assertEqual("https://api.siliconflow.cn/v1", media["SYSTEM_IMAGE_BASE_URL"])
            self.assertEqual("Kwai-Kolors/Kolors", media["SYSTEM_IMAGE_MODEL"])
            self.assertEqual("", media["SYSTEM_IMAGE_API_KEY"])
            self.assertNotIn("SILICONFLOW_API_KEY", media)
        template = (ROOT / "nacos/media-worker-service.yaml").read_text(encoding="utf-8")
        self.assertIn("image-gateway-base-url: ${SYSTEM_IMAGE_BASE_URL:https://api.siliconflow.cn/v1}", template)
        self.assertIn("image-model: ${SYSTEM_IMAGE_MODEL:Kwai-Kolors/Kolors}", template)
        self.assertIn("image-size: 1024x1024", template)

    def test_host_values_do_not_replace_container_endpoints(self):
        ports = dict(MYSQL_HOST="127.0.0.1", MYSQL_PORT="33306", NACOS_SERVER="127.0.0.1:8848",
                     REDIS_HOST="localhost", REDIS_PORT="6380", REDIS_TLS="true", AUTHZ_REDIS_HOST="localhost",
                     RAG_ELASTICSEARCH_URIS="http://localhost:9200", RAG_MILVUS_HOST="localhost", RAG_MILVUS_PORT="29530",
                     MARKETING_ELASTICSEARCH_URIS="http://localhost:9200", ROCKETMQ_NAME_SERVER="localhost:9876",
                     MINIO_ENDPOINT="http://localhost:19000", MINIO_PUBLIC_BASE_URL="http://localhost:19000")
        services = apps(render(**ports))
        self.assertTrue(all(e["NACOS_SERVER"] == "nacos:8848" for e in services.values()))
        for name in SQL:
            self.assertEqual(("mysql", "3306"), (services[name]["MYSQL_HOST"], services[name]["MYSQL_PORT"]))
        for name in REDIS:
            self.assertEqual(("redis", "6379", "false"), tuple(services[name][k] for k in ("REDIS_HOST", "REDIS_PORT", "REDIS_TLS")))
            self.assertNotIn("SPRING_DATA_REDIS_SSL_BUNDLE", services[name])
        for name in ("auth-service", "agent-service"):
            self.assertEqual("redis", services[name]["AUTHZ_REDIS_HOST"])
        self.assertEqual("http://elasticsearch:9200", services["marketing-content-service"]["MARKETING_ELASTICSEARCH_URIS"])
        self.assertEqual("http://elasticsearch:9200", services["rag-service"]["RAG_ELASTICSEARCH_URIS"])
        self.assertEqual(("milvus", "19530"), tuple(services["rag-service"][k] for k in ("RAG_MILVUS_HOST", "RAG_MILVUS_PORT")))
        for name in ("agent-service", "marketing-content-service", "notification-service", "media-worker-service"):
            self.assertEqual("rocketmq-namesrv:9876", services[name]["ROCKETMQ_NAME_SERVER"])
        media = services["media-worker-service"]
        self.assertEqual(("http://minio:9000", ports["MINIO_PUBLIC_BASE_URL"]), (media["MINIO_ENDPOINT"], media["MINIO_PUBLIC_BASE_URL"]))

    def test_container_inputs_and_jdbc_identities(self):
        config = render(CONTAINER_MYSQL_HOST="db", CONTAINER_MYSQL_PORT="3333", MYSQL_USER="app", MYSQL_PASSWORD="fixture-app",
                        CONTAINER_NACOS_SERVER="n:18848", MYSQL_PARAMS="custom=true", MARKETING_SEARCH_INDEX="marketing_dev",
                        CONTAINER_RAG_MILVUS_HOST="v", CONTAINER_RAG_MILVUS_PORT="19999", CONTAINER_REDIS_HOST="cache",
                        CONTAINER_MARKETING_ELASTICSEARCH_URIS="http://marketing-es:9200", CONTAINER_RAG_ELASTICSEARCH_URIS="http://rag-es:9200",
                        CONTAINER_ROCKETMQ_NAME_SERVER="mq:9876", CONTAINER_MINIO_ENDPOINT="http://objects:9000", RAG_MYSQL_USER="rag_app")
        svc = apps(config)
        for name in SQL:
            self.assertEqual(("db", "3333", "custom=true"), tuple(svc[name][k] for k in ("MYSQL_HOST", "MYSQL_PORT", "MYSQL_PARAMS")))
        self.assertEqual({"n:18848"}, {e["NACOS_SERVER"] for e in svc.values()})
        self.assertIn("nacos://n:18848?", svc["rag-service"]["RAG_DUBBO_REGISTRY_ADDRESS"])
        self.assertEqual("n:18848", svc["rag-service"]["NACOS_SERVER_ADDR"])
        self.assertEqual("http://marketing-es:9200", svc["marketing-content-service"]["MARKETING_ELASTICSEARCH_URIS"])
        self.assertEqual("http://rag-es:9200", svc["rag-service"]["RAG_ELASTICSEARCH_URIS"])
        self.assertEqual(("v", "19999"), tuple(svc["rag-service"][k] for k in ("RAG_MILVUS_HOST", "RAG_MILVUS_PORT")))
        self.assertEqual("mq:9876", svc["agent-service"]["ROCKETMQ_NAME_SERVER"])
        self.assertEqual("http://objects:9000", svc["media-worker-service"]["MINIO_ENDPOINT"])
        self.assertEqual("cache", svc["platform-operations-service"]["REDIS_HOST"])
        for name in GENERIC_DB:
            self.assertEqual(("app", "fixture-app"), (svc[name]["MYSQL_USER"], svc[name]["MYSQL_PASSWORD"]))
        self.assertEqual("rag_app", svc["rag-service"]["RAG_MYSQL_USER"])
        for key in ("USER", "PASSWORD"):
            self.assertEqual(svc["rag-service"]["RAG_MYSQL_" + key], svc["rag-service"]["MYSQL_" + key])
            self.assertEqual(svc["platform-operations-service"]["PLATFORM_OPERATIONS_DB_" + key], svc["platform-operations-service"]["MYSQL_" + key])
        self.assertEqual("marketing_dev", svc["marketing-content-service"]["MARKETING_SEARCH_INDEX"])
        self.assertEqual("marketing_dev", config["services"]["elasticsearch-init"]["environment"]["MARKETING_SEARCH_INDEX"])
        defaults = apps(render(MYSQL_PARAMS="", MYSQL_USER="nonroot", MYSQL_PASSWORD=""))
        self.assertEqual("", defaults["auth-service"]["MYSQL_PASSWORD"])
        for name in SQL:
            self.assertIn("characterEncoding=" + ("utf8" if name == "memory-service" else "UTF-8"), defaults[name]["MYSQL_PARAMS"])
        lite = apps(render("docker-compose.rag-dev.yml", MYSQL_USER="root", RAG_MYSQL_USER="other", MYSQL_DB_RAG="other"))["rag-service"]
        self.assertEqual(("rag_runtime", "rag_runtime", "bk_rag"), tuple(lite[k] for k in ("MYSQL_USER", "RAG_MYSQL_USER", "MYSQL_DB_RAG")))
        self.assertEqual("fixture-RAG_MYSQL_PASSWORD", lite["RAG_MYSQL_PASSWORD"])
        self.assertEqual(lite["MYSQL_PASSWORD"], lite["RAG_MYSQL_PASSWORD"])

    def test_secrets_only_reach_consumers_including_hmac_signers_and_verifiers(self):
        model = {"agent-service", "interview-service", "listing-master-service", "marketing-content-service",
                 "media-worker-service", "notification-service", "platform-operations-service"}
        recipients = {
            "AUTH_TOKEN_SECRET": {"auth-service"}, "SYSTEM_MODEL_API_KEY": model,
            "SILICONFLOW_API_KEY": {"rag-service"}, "SYSTEM_IMAGE_API_KEY": {"media-worker-service"},
            "MINIO_SECRET_KEY": {"media-worker-service"}, "MYSQL_ROOT_PASSWORD": set(),
            "LISTING_SOURCE_MARKETING_CURSOR_KEY": {"listing-master-service"},
            "CUSTOMER_IDENTITY_LOOKUP_KEY_BASE64": {"customer-service"}, "MEDIA_AUTHORIZATION_SIGNING_SECRET": {"media-worker-service"},
        }
        # 应用资源与已发布模板取并集（如 Listing 的客户验签签发配置只在本地资源中），双向核对。
        rpc = re.compile(r'\$\{([A-Z_]+(?:_SECRET|_SIGNING_SECRET)):')
        for path in (ROOT / "nacos").glob("*.yaml"):
            name = path.stem
            if not (ROOT / name / "src/main/resources").is_dir():
                continue
            files = [path, *(ROOT / name / "src/main/resources").glob("application*.yml")]
            for key in set(rpc.findall("\n".join(f.read_text(encoding="utf-8") for f in files))):
                recipients.setdefault(key, set()).add(name)
        values = {key: "fixture-" + key for key in recipients}
        svc = apps(render(**values, MEMORY_PREFERENCE_MODEL_API_KEY="fixture-memory-preference"))
        for key, expected in recipients.items():
            with self.subTest(key=key):
                self.assertEqual(expected, {name for name, e in svc.items() if values[key] in e.values()})
        self.assertEqual("fixture-memory-preference", svc["memory-service"]["SYSTEM_MODEL_API_KEY"])
        self.assertEqual(SQL, {name for name, e in svc.items() if "MYSQL_USER" in e})
        self.assertEqual(REDIS, {name for name, e in svc.items() if "REDIS_PASSWORD" in e})
        self.assertEqual({"auth-service"}, {name for name, e in svc.items() if "AUTHZ_REDIS_WRITER_PASSWORD" in e})
        self.assertEqual({"agent-service"}, {name for name, e in svc.items() if "AUTHZ_REDIS_READER_PASSWORD" in e})

    def test_r01_tls_credentials_and_ca_are_scoped(self):
        config = render(MAIN, R01, MYSQL_USER="root", MYSQL_PASSWORD="fixture-admin", DEV_APP_MYSQL_USER="", DEV_APP_MYSQL_PASSWORD="",
                        REDIS_USERNAME="rag-test", REDIS_PASSWORD="rag-only", SPRING_DATA_REDIS_SSL_BUNDLE="hostbundle",
                        AGENT_REDIS_USERNAME="agent-app", AGENT_REDIS_PASSWORD="agent-only",
                        PLATFORM_OPERATIONS_REDIS_USERNAME="platform-app", PLATFORM_OPERATIONS_REDIS_PASSWORD="platform-only")
        svc = apps(config)
        self.assertTrue(config["networks"]["bk"]["external"])
        for name in GENERIC_DB:
            self.assertEqual(("", ""), (svc[name]["MYSQL_USER"], svc[name]["MYSQL_PASSWORD"]))
        for name, env in svc.items():
            self.assertTrue({"rag-test", "rag-only", "fixture-admin", "hostbundle"}.isdisjoint(env.values()))
            for key, owner in (("fixture-RAG_LOCAL_REDIS_PASSWORD", "auth-service"), ("agent-only", "agent-service"), ("platform-only", "platform-operations-service")):
                self.assertEqual(owner == name, key in env.values())
        for name, user in (("auth-service", "auth-revocation"), ("agent-service", "agent-app"), ("platform-operations-service", "platform-app")):
            env = svc[name]
            for var, expected in (("PORT", "6380"), ("USERNAME", user), ("PASSWORD", env["REDIS_PASSWORD"])):
                self.assertEqual(expected, env["REDIS_" + var])
                self.assertEqual(expected, env["SPRING_DATA_REDIS_" + var])
            self.assertEqual(("true", "true"), (env["REDIS_TLS"], env["SPRING_DATA_REDIS_SSL_ENABLED"]))
            bundle = env["SPRING_DATA_REDIS_SSL_BUNDLE"].upper()
            path = env["SPRING_SSL_BUNDLE_PEM_" + bundle + "_TRUSTSTORE_CERTIFICATE"].removeprefix("file:")
            mounts = {v["target"]: v for v in config["services"][name]["volumes"]}
            self.assertTrue(mounts[path]["source"].replace("\\", "/").endswith("/.secrets/rag-auth-r01/tls/ca.crt"))
            self.assertTrue(mounts[path]["read_only"])
            self.assertFalse(mounts[path].get("bind", {}).get("create_host_path", False))

    def test_r01_agent_db_pair_is_not_a_general_business_identity(self):
        config = render(MAIN, R01, MYSQL_USER="root", MYSQL_PASSWORD="fixture-admin",
                        DEV_APP_MYSQL_USER="fixture-agent", DEV_APP_MYSQL_PASSWORD="fixture-agent-pw",
                        RAG_MYSQL_USER="fixture-rag", PLATFORM_OPERATIONS_DB_USER="fixture-platform")
        svc = apps(config)
        for value in ("fixture-agent", "fixture-agent-pw"):
            self.assertEqual({"agent-service"}, {n for n, s in config["services"].items()
                                                if value in s.get("environment", {}).values()})
        for name in GENERIC_DB - {"agent-service"}:
            self.assertEqual(("", ""), (svc[name]["MYSQL_USER"], svc[name]["MYSQL_PASSWORD"]))
        for name, user, password in (("agent-service", "fixture-agent", "fixture-agent-pw"),
                                     ("platform-operations-service", "fixture-platform", "fixture-PLATFORM_OPERATIONS_DB_PASSWORD"),
                                     ("rag-service", "fixture-rag", "fixture-RAG_MYSQL_PASSWORD")):
            self.assertEqual((user, password), (svc[name]["MYSQL_USER"], svc[name]["MYSQL_PASSWORD"]))
        self.assertTrue(all("fixture-admin" not in e.values() for e in svc.values()))


if __name__ == "__main__":
    unittest.main()
