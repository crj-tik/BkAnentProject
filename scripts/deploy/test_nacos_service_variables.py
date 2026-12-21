"""离线校验服务模板的客户端接线；只需 PyYAML，不加载 .env、不连接服务。"""

from pathlib import Path
import unittest

import yaml


NACOS = Path(__file__).resolve().parents[2] / "nacos"
DATABASES = {
    "agent-service": "agent", "auth-service": "auth", "customer-service": "customer",
    "interview-service": "interview", "listing-master-service": "listing",
    "marketing-content-service": "marketing", "memory-service": "memory",
    "notification-service": "notification", "platform-operations-service": "platform_operations",
    "rag-service": "rag",
}
SERVICES = set(DATABASES) | {"gateway", "media-worker-service"}
NAMESERVER = "${ROCKETMQ_NAME_SERVER:rocketmq-namesrv:9876}"


class NacosServiceVariablesTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.templates = {p.stem: yaml.safe_load(p.read_text(encoding="utf-8")) for p in NACOS.glob("*.yaml")}

    def test_all_active_endpoints_and_reference_template(self):
        self.assertEqual(SERVICES | {"mysql-common"}, set(self.templates))
        for name in self.templates:
            with self.subTest(service=name):
                self.assertNotIn("10.117.102.54", (NACOS / f"{name}.yaml").read_text(encoding="utf-8"))
                if name == "mysql-common":
                    self.assertEqual("${MYSQL_HOST:mysql}", self.templates[name]["mysql"]["host"])
                    continue
                template = self.templates[name]
                expected = "${NACOS_SERVER:nacos:8848}"
                self.assertEqual(expected, template["service"]["readiness"]["endpoints"]["nacos"])
                a2a = template["spring"].get("ai", {}).get("alibaba", {}).get("a2a", {})
                if "nacos" in a2a:
                    self.assertEqual(expected, a2a["nacos"]["server-addr"])

    def test_datasource_urls_accounts_and_readiness(self):
        for name, db in DATABASES.items():
            with self.subTest(service=name):
                template = self.templates[name]
                address = "${MYSQL_HOST:mysql}:${MYSQL_PORT:3306}"
                charset = "utf8" if name == "memory-service" else "UTF-8"
                url = (f"jdbc:mysql://{address}/${{MYSQL_DB_{db.upper()}:bk_{db}}}"
                       f"?${{MYSQL_PARAMS:useUnicode=true&characterEncoding={charset}&serverTimezone=Asia/Shanghai}}")
                source = template["spring"]["datasource"]
                self.assertEqual(url, source["url"])
                self.assertEqual(address, template["service"]["readiness"]["endpoints"]["database"])
                if name == "platform-operations-service":
                    knowledge = template["knowledge"]["datasource"]
                    for key, ds in (("DB", source), ("DB", knowledge["primary"]), ("SOURCE_DB", knowledge["source"])):
                        self.assertEqual(url, ds["url"])
                        self.assertEqual(f"${{PLATFORM_OPERATIONS_{key}_USER}}", ds["username"])
                        self.assertEqual(f"${{PLATFORM_OPERATIONS_{key}_PASSWORD}}", ds["password"])
                else:
                    user, password = ("${RAG_MYSQL_USER:}", "${RAG_MYSQL_PASSWORD:}") if name == "rag-service" else (
                        "${MYSQL_USER}", "${MYSQL_PASSWORD}")
                    self.assertEqual((user, password), (source["username"], source["password"]))

    def test_business_redis_and_protected_acl_connections_remain_separate(self):
        for name in ("auth-service", "agent-service", "platform-operations-service"):
            with self.subTest(service=name):
                template = self.templates[name]
                redis = template["spring"]["data"]["redis"]
                self.assertEqual(("${REDIS_HOST:redis}", "${REDIS_PORT:6379}", "${REDIS_USERNAME:}", "${REDIS_PASSWORD:}"),
                                 tuple(redis[k] for k in ("host", "port", "username", "password")))
                # 只有启动环境同时提供私有 CA 和非空 bundle 名时才选择该 bundle。
                self.assertEqual({"enabled": "${REDIS_TLS:false}"}, redis["ssl"])
                self.assertEqual("${spring.data.redis.host}:${spring.data.redis.port}",
                                 template["service"]["readiness"]["endpoints"]["redis"])
                if name != "platform-operations-service":
                    role, user = ("WRITER", "authz-writer") if name == "auth-service" else ("READER", "agent-authz-reader")
                    protected = template[name.removesuffix("-service")]["authorization"]["redis"]
                    self.assertEqual(("${AUTHZ_REDIS_HOST:${REDIS_HOST:redis}}", "${AUTHZ_REDIS_PORT:6380}", user,
                                      f"${{AUTHZ_REDIS_{role}_PASSWORD:}}", "${AUTHZ_REDIS_TLS:true}"),
                                     tuple(protected[k] for k in ("host", "port", "username", "password", "tls")))

    def test_messaging_search_and_object_storage_endpoints(self):
        for name in ("agent-service", "notification-service", "media-worker-service"):
            with self.subTest(service=name):
                service = self.templates[name]
                self.assertEqual(NAMESERVER, service["rocketmq"]["name-server"])
                self.assertEqual(NAMESERVER, service["service"]["readiness"]["endpoints"]["rocketmq"])
        marketing = self.templates["marketing-content-service"]
        self.assertEqual(NAMESERVER, marketing["marketing"]["campaign"]["publication-mq"]["namesrv-address"])
        for name, prefix in (("rag-service", "RAG"), ("marketing-content-service", "MARKETING")):
            self.assertEqual(f"${{{prefix}_ELASTICSEARCH_URIS:http://elasticsearch:9200}}",
                             self.templates[name]["spring"]["elasticsearch"]["uris"])
        self.assertEqual(marketing["spring"]["elasticsearch"]["uris"], marketing["service"]["readiness"]["endpoints"]["elasticsearch"])
        media = self.templates["media-worker-service"]
        storage = media["media"]["minio"]
        self.assertEqual("${MINIO_ENDPOINT:http://minio:9000}", storage["endpoint"])
        self.assertEqual(storage["endpoint"], media["service"]["readiness"]["endpoints"]["minio"])
        self.assertEqual(("${MINIO_ACCESS_KEY}", "${MINIO_SECRET_KEY}"), (storage["access-key"], storage["secret-key"]))
        milvus = self.templates["rag-service"]["rag"]["milvus"]
        self.assertEqual(("${RAG_MILVUS_HOST:milvus}", "${RAG_MILVUS_PORT:19530}", "${RAG_MILVUS_TOKEN:}", "${RAG_MILVUS_SECURE:false}"),
                         tuple(milvus[k] for k in ("host", "port", "token", "secure")))

    def test_missing_optional_keys_do_not_grant_capabilities(self):
        self.assertEqual("${CUSTOMER_IDENTITY_LOOKUP_KEY_BASE64:}",
                         self.templates["customer-service"]["customer"]["identity"]["lookup-key-base64"])
        self.assertEqual("${LISTING_SOURCE_MARKETING_CURSOR_KEY:}",
                         self.templates["listing-master-service"]["listing"]["source"]["marketing-cursor-key"])
        media = self.templates["media-worker-service"]["media"]["authorization"]
        self.assertEqual("${MEDIA_AUTHORIZATION_SIGNING_SECRET:}", media["signing-secret"])
        self.assertIs(media["enabled"], False)
        agent = self.templates["agent-service"]["agent"]
        self.assertEqual("${MEMORY_SERVICE_BASE_URL:http://memory-service:9011}", agent["memory"]["base-url"])
        self.assertEqual({}, agent["authorization"]["mcp-target-audiences"])
        self.assertEqual([], agent["authorization"]["public-mcp-capabilities"])


if __name__ == "__main__":
    unittest.main()
