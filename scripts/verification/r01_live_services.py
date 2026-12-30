"""在现有 r01 工作台运行完整候选服务。仅接管本工具核对过的进程，不改常驻应用或共享配置。"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import time
import tempfile
import zipfile
import io
import datetime
import uuid

HERE = Path(__file__).resolve().parent
K = runpy.run_path(str(HERE / "t05_live_keyword.py"))
LIVE, R01, ROOT = K["LIVE"], K["R01"], K["ROOT"]
require = LIVE["require"]
PORTS = {"listing-master-service": (9004, 20884), "memory-service": (9011, 20891), "agent-service": (9002, 20882)}
STAGE = "/tmp/t05-live-services"
BASE = ROOT / ".work/2026-12-28/live-reuse"
ARCHIVE = ROOT / "runtime-logs/diagnostics/2026-12-29/live-reuse/business.json"
SECRETS = ROOT / ".secrets/r01-t05-services"
NACOS = "nacos:8848/nacos/v1/ns/instance/list?namespaceId=BK-AGENT&groupName=DEFAULT_GROUP&serviceName="


def fingerprint(data):
    return hashlib.sha256(data).hexdigest()


def docker(*args, data=None, timeout=90):
    p = subprocess.run(["docker", *args], cwd=ROOT, capture_output=True, input=data, timeout=timeout)
    require(p.returncode == 0, "CONTAINER_ACTION_" + str(p.returncode))
    return p.stdout


def compose(keys):
    # 只展开所选服务必需的键，拒绝宿主同名变量覆盖已确认的开发配置。
    mapping = {key: "${" + key + ":?}" for key in keys}
    config = {"services": {"selected": {"image": "scratch", "environment": mapping}}}
    p = subprocess.run(["docker", "compose", "--env-file", ".env", "-f", "-", "config", "--format", "json"],
                       cwd=ROOT, input=json.dumps(config).encode(), capture_output=True, timeout=15,
                       env={k: v for k, v in os.environ.items() if k.upper() not in keys})
    require(p.returncode == 0, "MISSING_CONFIG")
    return json.loads(p.stdout)["services"]["selected"]["environment"]


def target():
    K["LOCAL"]["docker_pipe"]()
    cid = R01["workbench"]()
    ip = json.loads(docker("network", "inspect", R01["NETWORK"]))[0]["Containers"][cid]["IPv4Address"].split("/")[0]
    require(re.fullmatch(r"172\.24\.0\.[0-9]{1,3}", ip), "NETWORK")
    return cid, ip


def artifacts():
    old = LIVE["pinned"](ARCHIVE, K["ACK"])
    inv = LIVE["TOOLS"]["inventory"](BASE / "review")
    require(inv["jars"] == old["candidate"]["jars"] and not inv["authorized"]
            and inv["sourceDigest"] == LIVE["CANDIDATE"], "CANDIDATE_CHANGED")
    return inv


def registration(cid, name):
    hosts = json.loads(LIVE["internal"](cid, NACOS + name))["hosts"]
    return sorted((host["ip"], host["port"], host["healthy"] is True and host["enabled"] is True) for host in hosts)


def providers(cid, ip, *, listing_ip=None, memory_ip=None):
    addresses = json.loads(docker("network", "inspect", R01["NETWORK"]))[0]["Containers"]
    hosts = {v["Name"]: v["IPv4Address"].split("/")[0] for v in addresses.values()}
    auth = hosts[LIVE["PROJECT"] + "-auth-service-1"]
    rag = hosts[LIVE["PROJECT"] + "-rag-service-1"]
    expected = {"AuthPermissionRpcService": (auth, 20881, False), "RagPrincipalRpcService": (auth, 20881, True),
                "ListingMasterRpcService": (listing_ip or ip, 20884, False), "MemoryRagRpcService": (memory_ip or ip, 20891, True),
                "RagCandidateAuthorizationRpcService": (memory_ip or ip, 20891, True)}
    exported = {"RagRetrievalRpcService": ["search"], "MemoryRagRetrievalRpcService": ["search"],
                "RagIndexRpcService": ["getStatus", "submit"],
                "RagSpaceAdminRpcService": ["inspect", "provision", "replay"]}
    expected.update({name: (rag, 20898, True) for name in exported})
    result = {}
    for name, (address, port, ctor) in expected.items():
        url = NACOS + "providers:com.bkanent.common.rpc." + name + "::"
        services = json.loads(LIVE["internal"](cid, url))["hosts"]
        require(len(services) == 1, "PROVIDER_COUNT_" + name)
        service = services[0]
        require(service["ip"] == address and service["port"] == port and service["healthy"] is True
                and service["enabled"] is True, "PROVIDER_" + name)
        meta = service["metadata"]
        # 同时检查协议与协商首选项。只看注册健康会漏掉带列表的记录解码失败。
        first = meta["prefer.serialization"].split(",")[0]
        if ctor:
            require(first == meta.get("serialization") == "fastjson2ctor", "CODEC_" + name)
        result[name] = {"port": port, "first": first}
        if name in exported:
            require(meta["application"] == "rag-service" and sorted(meta["methods"].split(",")) == exported[name],
                    "EXPORT_" + name)
            result[name].update(methods=exported[name], subscriptionsVerified=False)
    return result


def account(cid, name):
    if name == "listing-master-service":
        return "r01_t05_listing_ro", K["reader"](cid)["reader"]
    role = name.split("-")[0]
    path = SECRETS / role
    K["LOCAL"]["private"](path)
    key = path.read_text(encoding="ascii")
    require(re.fullmatch("[a-f0-9]{64}", key), "DB_SECRET")
    return "r01_t05_" + role, key


def admin(sql):
    return docker("exec", "-i", "bk-rag-dev-r01-mysql-1", "sh", "-c",
                  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --no-defaults -uroot --protocol=socket '
                  '--batch --raw --skip-column-names --default-character-set=utf8mb4', data=sql).strip()


def check_accounts(ip):
    data = (ROOT / "docker/mysql/checks/r01-t05-services.sql").read_bytes().replace(b"\r", b"")
    require(fingerprint(data) == "159a7d12a8ee735b1848a065d8e710d753d82e394f8f2f93414aa7c8de2fe35d",
            "SERVICE_CHECK")
    sql = data.replace(b"{{HOST}}", ip.encode()).replace(b"{{LOCKED}}", b"N")
    require(admin(sql) == b"1", "SERVICE_GRANTS")


def configuration(cid, name, ip):
    if name != "listing-master-service":
        check_accounts(ip)
    return service_environment(name, ip, account(cid, name))


def service_environment(name, ip, identity):
    dbuser, password = identity
    http, dubbo = PORTS[name]
    env = dict(SPRING_PROFILES_ACTIVE="distributed,t05-live-candidate", MYSQL_HOST="mysql", MYSQL_PORT="3306",
               MYSQL_USER=dbuser, MYSQL_PASSWORD=password, MYSQL_PARAMS="sslMode=REQUIRED&serverTimezone=Asia/Shanghai&characterEncoding=UTF-8",
               SYSTEM_MODEL_API_KEY="disabled", SYSTEM_MODEL_BASE_URL="http://127.0.0.1:1/v1",
               A2A_PUBLIC_BASE_URL=f"http://{ip}:{http}", NACOS_SERVER="nacos:8848", NACOS_NAMESPACE="BK-AGENT",
               DUBBO_REGISTRY_ADDRESS="nacos://nacos:8848?namespace=BK-AGENT&group=DEFAULT_GROUP",
               DUBBO_IP_TO_REGISTRY=ip, SERVICE_READINESS_MODE="distributed", AGENT_SKILLS_WATCH_ENABLED="false")
    properties = {"dubbo.protocol.port": dubbo, "dubbo.application.qos-enable": False,
                  "dubbo.consumer.check": False, "dubbo.consumer.retries": 0, "dubbo.consumer.timeout": 5000,
                  "spring.datasource.hikari.maximum-pool-size": 2, "spring.datasource.hikari.minimum-idle": 0,
                  "spring.cloud.nacos.discovery.ip": ip, "spring.ai.alibaba.a2a.nacos.registry.enabled": False,
                  "spring.ai.alibaba.a2a.nacos.discovery.enabled": False, "logging.level.root": "WARN",
                  "logging.level.com.bkanent": "INFO", "server.tomcat.threads.max": 16}
    keys = ["AGENT_RAG_RPC_SECRET"]
    if name != "agent-service":
        keys += ["AUTH_RAG_RPC_RESPONSE_SECRET", "AUTH_RAG_RPC_RESPONSE_KEY_ID"]
    if name == "listing-master-service":
        keys.append("LISTING_RAG_RPC_SECRET")
        env.update(T05_LISTING_SOURCE="source.json", LISTING_COMPARISON_STORAGE_DIR="./reports",
                   LISTING_RAG_DISPATCHER_ENABLED="false", LISTING_AUTHORIZATION_ENABLED="false")
        properties.update({"listing.appointment-cancellation-inbox.enabled": False})
    elif name == "memory-service":
        env["SPRING_PROFILES_ACTIVE"] += ",t05-r01-readonly"
        keys += ["MEMORY_RAG_RPC_SECRET", "RAG_MEMORY_CANDIDATE_KEY_ID", "RAG_MEMORY_CANDIDATE_KEY_SECRET"]
        env.update(MEMORY_RAG_DISPATCHER_ENABLED="false", MEMORY_RAG_DOMAIN_PROJECTION_ENABLED="false",
                   MEMORY_RAG_DOMAIN_SEARCH_ENABLED="false", MEMORY_CONSTRAINT_BOOTSTRAP_ENABLED="false",
                   MEMORY_V2_PREFERENCE_PROCESSING_ENABLED="false", MEMORY_V2_EXPERIENCE_PROCESSING_ENABLED="false")
        # 协议层决定提供者公布的优先序。只在 application 填写会退回内建 FieldBased 解析。
        properties.update({"memory.system-constraint-bootstrap.enabled": False,
                           "dubbo.protocol.prefer-serialization": "fastjson2ctor,fastjson2"})
    else:
        env["SPRING_PROFILES_ACTIVE"] += ",t05-r01-readonly"
        keys += ["AGENT_REDIS_USERNAME", "AGENT_REDIS_PASSWORD"]
        env.update(REDIS_HOST="redis", REDIS_PORT="6380", REDIS_TLS="true",
                   MEMORY_SERVICE_BASE_URL=f"http://{ip}:9011", ROCKETMQ_NAME_SERVER="rocketmq-namesrv:9876",
                   AGENT_EVENT_AUDIT_ARCHIVE_ENABLED="false", AGENT_ASYNC_RUNTIME_ENABLED="false",
                   AGENT_DISCOVERY_ENABLED="false", AGENT_AUTHORIZATION_ENABLED="false")
        properties.update({"agent.distributed.stream.provider": "memory",
                           "spring.data.redis.ssl.bundle": "r01", "spring.ssl.bundle.pem.r01.truststore.certificate": "file:./ca.crt",
                           "spring.ai.mcp.client.initialized": False})
        env["LISTING_MCP_ENDPOINT"] = f"http://{ip}:9004/mcp"
        for other in ("NOTIFICATION", "MARKETING", "INTERVIEW", "MEDIA"):
            env[other + "_MCP_ENDPOINT"] = "http://127.0.0.1:1/mcp"
    env.update(compose(keys))
    if name == "agent-service":
        env.update(REDIS_USERNAME=env.pop("AGENT_REDIS_USERNAME"), REDIS_PASSWORD=env.pop("AGENT_REDIS_PASSWORD"))
    env["SPRING_APPLICATION_JSON"] = json.dumps(properties)
    return env


def build_extension(jar, files):
    parent = ROOT / ".work" / datetime.date.today().isoformat() / "live-services"
    parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=parent) as temp:
        directory = Path(temp)
        with zipfile.ZipFile(io.BytesIO(jar)) as package:
            for path in package.namelist():
                if path.startswith(("BOOT-INF/lib/", "BOOT-INF/classes/")):
                    package.extract(path, directory)
        cp = os.pathsep.join(["BOOT-INF/classes", "BOOT-INF/lib/*"])
        subprocess.run(["javac", "--release", "17", "-proc:none", "-encoding", "UTF-8", "-cp", cp, "-d", "classes",
                        *(str(HERE / "live-services" / f) for f in files)], check=True, cwd=directory)
        classes = directory / "classes"
        output = io.BytesIO()
        with zipfile.ZipFile(output, "w") as archive:
            for path in sorted(classes.rglob("*")):
                key = path.relative_to(classes).as_posix()
                info = zipfile.ZipInfo(key + ("/" if path.is_dir() else ""))
                archive.writestr(info, b"" if path.is_dir() else path.read_bytes())
        return output.getvalue()


def extension(name, jar):
    if name == "listing-master-service":
        return b""
    source = ["R01AgentRead.java", "R01Socket.java"] if name == "agent-service" else ["R01ReadOnlyScheduling.java"]
    return build_extension(jar, source)


# 只在工作台已有 tmpfs 内解包，密钥经标准输入导入进程，路径、日志和 PID 文件均为私有。
START = r"""
set -eu
umask 077
root="$1"; name="$2"
if ! test -e "$root"; then mkdir "$root"; fi
test -d "$root" && test ! -L "$root" && test "$(stat -c '%a:%u' "$root")" = "700:1000"
cd "$root"
mkdir "$name"
cd "$name"
head -c "$3" > service.jar
echo "$4  service.jar" | sha256sum -c - >/dev/null
if [ "$5" -gt 0 ]; then head -c "$5" > "$6"; fi
launch=(-jar service.jar)
if [ "$7" -gt 0 ]; then
  head -c "$7" > dev.jar
  echo "$8  dev.jar" | sha256sum -c - >/dev/null
  launch=(-Dloader.path=dev.jar -cp service.jar org.springframework.boot.loader.launch.PropertiesLauncher)
fi
while IFS= read -r -d '' entry; do export "$entry"; done
nohup java -Xms64m -Xmx384m -Xss512k -XX:ActiveProcessorCount=2 -XX:MaxDirectMemorySize=128m \
  -Duser.home="$PWD" -Djava.io.tmpdir="$PWD" -Ddubbo.application.qos-enable=false \
  -Dspring.main.banner-mode=off "${launch[@]}" </dev/null > app.log 2>&1 &
echo "$!" > pid
awk '{print $22}' "/proc/$!/stat" > start
echo "$!"
"""


def start(cid, name, ip):
    inv = artifacts()
    require(not registration(cid, name), "ALREADY_REGISTERED")
    require(all(v["equal"] for v in LIVE["health"](cid).values()), "NACOS_DRIFT")
    jar = (BASE / "review" / name / "target" / (name + "-1.0.0-SNAPSHOT.jar")).read_bytes()
    require(fingerprint(jar) == inv["jars"][name], "JAR")
    extra, filename = b"", "none"
    if name == "listing-master-service":
        extra, filename = (BASE / "verified/listing/source.json").read_bytes(), "source.json"
        require(fingerprint(extra) == LIVE["SOURCE"], "SOURCE")
    if name == "agent-service":
        extra, filename = (ROOT / ".secrets/rag-auth-r01/tls/ca.crt").read_bytes(), "ca.crt"
        require(b"PRIVATE KEY" not in extra and b"BEGIN CERTIFICATE" in extra, "CA")
    env = configuration(cid, name, ip)
    addon = extension(name, jar)
    require(all(re.fullmatch("[A-Z0-9_]+", k) and "\0" not in v for k, v in env.items()), "ENV")
    payload = b"".join((key + "=" + value).encode() + b"\0" for key, value in env.items())
    require(target() == (cid, ip), "CHANGED")
    pid = docker("exec", "-i", cid, "bash", "-c", START, "t05", STAGE, name, str(len(jar)),
                 inv["jars"][name], str(len(extra)), filename, str(len(addon)), fingerprint(addon),
                 data=jar + extra + addon + payload)
    return {"name": name, "pid": int(pid), "jar": inv["jars"][name],
            "developmentExtension": fingerprint(addon) if addon else None}


STOP = r"""
set -eu
root="$1"; name="$2"
cd "$root/$name"
test "$(pwd -P)" = "$root/$name"
test "$(stat -c '%a:%u' .)" = "700:1000"
echo "$3  service.jar" | sha256sum -c - >/dev/null
pid=$(cat pid); [[ "$pid" =~ ^[1-9][0-9]+$ ]]
if test -d "/proc/$pid"; then
  test "$(readlink "/proc/$pid/cwd")" = "$root/$name"
  test "$(awk '{print $22}' "/proc/$pid/stat")" = "$(cat start)"
  grep -zFxq service.jar "/proc/$pid/cmdline"
  kill -TERM "$pid"
  for i in {1..45}; do test -d "/proc/$pid" || break; sleep 1; done
  ! test -d "/proc/$pid" || exit 68
fi
cd "$root"
case "$name" in agent-service|memory-service|listing-master-service) rm -rf -- "$root/$name";; *) exit 64;; esac
"""


def stop(cid, name):
    require(name in PORTS, "UNKNOWN_SERVICE")
    docker("exec", cid, "bash", "-c", STOP, "t05", STAGE, name, artifacts()["jars"][name])
    for _ in range(30):
        if not registration(cid, name):
            return
        time.sleep(1)
    raise ValueError("DEREGISTRATION_PENDING")


def snapshot(*, starts=None):
    cid, ip = target()
    check_accounts(ip)
    K["reader"](cid)
    inv = artifacts()
    old = LIVE["pinned"](ARCHIVE, K["ACK"])
    onsite = LIVE["TOOLS"]["CHECK"]["collect"](LIVE["PROJECT"], old["original"]["jars"])
    expected = old["original"]["services"]
    epoch = ROOT / "runtime-logs/diagnostics/2026-12-29/live-recovery/recovery.json"
    if starts is None and epoch.exists():
        # 仅信任已经校验完数据、订阅及受保护进程的复启回执，不自动接受任意新启动时间。
        receipt = LIVE["pinned"](epoch, "98aef433af275d392a507374be5ebbcdb6cb67d2d98965cb0aa7ea89e455bd4c")
        starts = {k: v["startedAt"] for k, v in receipt["snapshot"]["existing"].items()}
    if starts is not None:
        # 引擎恢复后仍逐项核定原容器、镜像、制品和状态。启动时刻必须与本轮独立快照一致。
        require(set(starts) == set(expected), "BOOT_SCOPE")
        for name, when in starts.items():
            expected[name]["startedAt"] = when
    require(onsite["services"] == expected, "EXISTING_SERVICES_CHANGED")
    require(all(v["equal"] for v in LIVE["health"](cid).values()), "CONFIG_DRIFT")
    expected = LIVE["fixtures"](BASE / "verified")
    require(LIVE["database"](expected) == old["db"], "SNAPSHOT_DRIFT")
    endpoints = LIVE["endpoints"](cid)
    require(endpoints["auth-service"] == [9101, 20881] and endpoints["rag-service"] == [9018, 20898], "ENDPOINTS")
    status = {}
    for name, (http, rpc) in PORTS.items():
        require(registration(cid, name) == [(ip, http, True), (ip, rpc, True)], "REGISTRATION_" + name)
        health = LIVE["internal"](cid, f"127.0.0.1:{http}/actuator/health/readiness")
        require(json.loads(health)["status"] == "UP", "READINESS_" + name)
        # 同一容器中每个 JVM 均独立核对进程、工作目录、制品及本轮测试扩展。
        output = docker("exec", cid, "sh", "-ec", r"""
cd "$1/$2"
pid=$(cat pid)
test "$(readlink "/proc/$pid/cwd")" = "$1/$2"
test "$(awk '{print $22}' /proc/$pid/stat)" = "$(cat start)"
echo "$pid"
sha256sum service.jar
if [ -f dev.jar ]; then sha256sum dev.jar; fi
""", "t05", STAGE, name).decode().splitlines()
        require(output[1].split()[0] == inv["jars"][name], "APP_JAR")
        addon = output[2].split()[0] if len(output) > 2 else None
        if name != "listing-master-service":
            jar = BASE / "review" / name / "target" / (name + "-1.0.0-SNAPSHOT.jar")
            require(addon == fingerprint(extension(name, jar.read_bytes())), "EXTENSION_DRIFT")
        else:
            require(addon is None, "UNEXPECTED_EXTENSION")
        status[name] = dict(pid=int(output[0]), jar=inv["jars"][name], developmentExtension=addon,
                            http=http, dubbo=rpc, readiness="UP")
    return cid, dict(services=status, providers=providers(cid, ip), existing=onsite["services"], snapshot=old["db"]["snapshot"],
                     parent=inv["parent"], candidate=inv["sourceDigest"], status="BLOCKED", authorized=False)


def agent_read(cid, verified):
    packet = (str(verified["actor"]) + " " + verified["token"]).encode("ascii")
    raw = docker("exec", "-i", "-w", STAGE + "/agent-service", cid, "timeout", "55", "java",
                 "-cp", "dev.jar", "R01Socket", data=packet)
    result = re.fullmatch(rb"OK ([a-f0-9-]{36}) ([a-f0-9-]{36})", raw)
    if not result:
        raise ValueError(raw.decode() if re.fullmatch(rb"[A-Za-z_]{2,75}", raw) else "READ_FAILED")
    ids = [value.decode() for value in result.groups()]
    require(len(set(ids)) == 2 and all(str(uuid.UUID(v)) == v for v in ids), "RPC_IDENTIFIERS")
    return dict(listingRead=ids[0], memoryKeyword=ids[1], mode="KEYWORD",
                listingRows=1, memoryRows=0, privateCallback=False)


def verify(out):
    require(not out.exists() and out.parent.is_dir(), "NEW_OUTPUT_REQUIRED")
    _, report = snapshot()
    report["observedAt"] = datetime.datetime.now(datetime.UTC).isoformat()
    with out.open("x", encoding="utf8") as f:
        json.dump(report, f, sort_keys=True, indent=2)
    print("R01_SERVICES_VERIFIED NO_LOGIN LIVE_BLOCKED")


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("action", choices=["start", "status", "stop", "verify"])
    ap.add_argument("name", choices=list(PORTS), nargs="?")
    ap.add_argument("--out", type=Path)
    args = ap.parse_args()
    if args.action == "verify":
        require(args.name is None and args.out is not None, "VERIFY_ARGUMENTS")
        verify(args.out)
        raise SystemExit(2)
    require(args.name and not args.out, "SERVICE_ARGUMENTS")
    cid, ip = target()
    if args.action == "start":
        print(start(cid, args.name, ip))
    elif args.action == "stop":
        stop(cid, args.name)
    else:
        print(registration(cid, args.name))
