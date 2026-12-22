"""从统一工作台只读检查 r01。仅把 rag_runtime 口令从标准输入传给一次性 JDBC 进程。"""
import json
import os
from pathlib import Path
import re
import subprocess


ROOT = Path(__file__).resolve().parents[2]
PROJECT = "bk-rag-dev-r01"
NETWORK = PROJECT + "_bk"
TEMPLATE = ROOT / "nacos/rag-service.yaml"


def require(ok, message):
    if not ok:
        raise SystemExit(message)


def docker(*args, data=None):
    result = subprocess.run(["docker", *args], cwd=ROOT, input=data, capture_output=True, timeout=40)
    require(result.returncode == 0, f"Failed: docker {args[0]} {args[1]} (output withheld)")
    return result.stdout


def workbench():
    net, = json.loads(docker("network", "inspect", NETWORK))
    require(net["Labels"]["com.docker.compose.project"] == PROJECT
            and net["Labels"]["com.docker.compose.network"] == "bk", "Unexpected network owner")
    cid = docker("compose", "ps", "-q", "rag-workbench").decode().strip()
    require(cid in net["Containers"], "Expected one r01 workbench")
    # 服务别名可能被同网旧容器占用。发送凭据前核对归属、唯一性和原卷。
    # 只取身份及挂载信息，不读取其它服务的环境变量或健康检查日志。
    fields = '[{{json .Id}},{{json .Config.Labels}},{{json .Mounts}},{{json .NetworkSettings.Networks}}]'
    members = [json.loads(line) for line in docker("inspect", "--type", "container", "--format", fields,
                                                  *net["Containers"]).splitlines()]
    for service, target, volume in (
        ("mysql", "/var/lib/mysql", "bk-rag-dev-r01_mysql-data"),
        ("elasticsearch", "/usr/share/elasticsearch/data", "bk-rag-dev-r01_elasticsearch-data"),
        ("milvus", "/var/lib/milvus", "bk-rag-dev-r01_milvus-data"),
        ("rag-workbench", "/home/ubuntu/.m2", "bk-rag-workbench-r01_maven-cache"),
    ):
        matches = [(key, labels, mounts) for key, labels, mounts, networks in members
                   if service in (networks[NETWORK]["Aliases"] or [])]
        require(len(matches) == 1, "Missing or ambiguous alias: " + service)
        (key, labels, mounts), = matches
        require(labels["com.docker.compose.project"] == PROJECT and labels["com.docker.compose.service"] == service
                and Path(labels["com.docker.compose.project.working_dir"]).resolve() == ROOT
                and docker("inspect", "--format", "{{.State.Health.Status}}", key).strip() == b"healthy"
                and any(m["Destination"] == target and m.get("Name") == volume for m in mounts)
                and (service != "rag-workbench" or key == cid), "Unexpected identity: " + service)
    return cid


def password():
    # 只由 Compose 按 .env 的引用规则解析本次需要的键，不导出环境或渲染整栈。
    projection = {"services": {"probe": {"image": "scratch", "environment": {
        "user": "${RAG_MYSQL_USER:?}", "password": "${RAG_MYSQL_PASSWORD:?}", "db": "${MYSQL_DB_RAG:?}"}}}}
    result = subprocess.run(["docker", "compose", "--env-file", ".env", "-f", "-", "config", "--format", "json"],
                            cwd=ROOT, input=json.dumps(projection).encode(), capture_output=True, timeout=20,
                            env={k: v for k, v in os.environ.items() if k.upper() not in
                                 {"RAG_MYSQL_USER", "RAG_MYSQL_PASSWORD", "MYSQL_DB_RAG"}})
    require(result.returncode == 0, "Cannot resolve scoped credentials")
    env = json.loads(result.stdout)["services"]["probe"]["environment"]
    require(env["user"] == "rag_runtime" and env["db"] == "bk_rag" and len(env["password"].splitlines()) == 1,
            "Expected r01 runtime account")
    return (env["password"] + "\n").encode()


def main():
    cid = workbench()

    def http(url, body=None, status=200):
        args = ["curl", "-q", "-sS", "--noproxy", "*", "--max-time", "15", "-w", "%{http_code}"]
        if body is not None:
            args.extend(["-H", "Content-Type: application/json", "--data", json.dumps(body)])
        reply = docker("exec", cid, *args, "http://" + url)
        require(reply[-3:] == str(status).encode(), "Unexpected HTTP status from " + url.split("/")[0])
        return reply[:-3]

    require(json.loads(http("nacos:8080/v3/console/health/readiness"))["data"] == "ok", "Nacos not ready")
    template = TEMPLATE.read_text(encoding="utf-8")
    online = http("nacos:8848/nacos/v1/cs/configs?tenant=BK-AGENT&group=DEFAULT_GROUP&dataId=rag-service.yaml")
    require(online.decode().replace("\r\n", "\n") == template, "Nacos RAG template differs")
    print("Nacos BK-AGENT/DEFAULT_GROUP/rag-service.yaml matches")
    indices = json.loads(http("elasticsearch:9200/_cat/indices/rag_*?format=json&h=index,uuid"))
    collections = json.loads(http("milvus:19530/v2/vectordb/collections/list", {"dbName": "default"}))
    require(len(indices) == 33 and len({r["uuid"] for r in indices}) == 33
            and {r["index"] for r in indices} == set(re.findall(r"elasticsearch-index: (\w+)", template)),
            "Unexpected RAG indices")
    require(collections["code"] == 0 and len(collections["data"]) == 33
            and set(collections["data"]) == set(re.findall(r"collection: (\w+)", template)),
            "Unexpected Milvus collections")
    require(http("milvus:9091/healthz").strip() == b"OK"
            and json.loads(http("milvus-etcd:2379/health"))["health"] == "true", "Milvus dependencies unhealthy")
    for name in ("minio", "milvus-minio"):
        http(name + ":9000/minio/health/ready")
    for service in ("auth-service:9101", "rag-service:9018"):
        require(json.loads(http(service + "/actuator/health/readiness"))["status"] == "UP", service + " not ready")
    http("mysql-mcp:8000/healthz", status=401)
    print("ES indices=33 Milvus collections=33 etcd=healthy MinIO=2 Auth/RAG=UP MCP anonymous=401")
    # 不使用宿主端口或 root，JDBC 驱动来自工作台 Maven 缓存。
    probe = "scripts/verification/R01ControlProbe.java"
    driver = "/home/ubuntu/.m2/repository/com/mysql/mysql-connector-j/8.4.0/*"
    print(docker("exec", "-i", cid, "java", "-cp", driver, probe, data=password()).decode().strip())


if __name__ == "__main__":
    main()
