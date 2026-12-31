"""复用 r01 构建、部署和核对五个候选应用。运行配置通过标准输入合并，不持久化明文展开文件。"""
import argparse
import json
import os
from pathlib import Path
import re
import secrets
import runpy
import subprocess
import tempfile
import time
from datetime import datetime

R = runpy.run_path(str(Path(__file__).with_name("r01_live_recovery.py")))
P = R["P"]
ROOT, LIVE, docker, require, digest = (P[k] for k in ("ROOT", "LIVE", "docker", "require", "fingerprint"))
APPS = tuple(R["ANCHORS"])
PROJECT = "bk-rag-dev-r01"
REV = "4b6274d5ccee9134ef017365836bc7a43f2bc948"
IMAGE = "bk-rag-live:" + REV
JVM = "-Xms64m -Xmx384m -Xss512k -XX:ActiveProcessorCount=2 -XX:MaxDirectMemorySize=128m"
DOCKER = ROOT / "docker/rag-live"
BASE = ROOT / ".work/2026-12-29/live-compose"
DATA = ROOT / "runtime-logs/diagnostics/2026-12-29/live-compose"
RUN = ROOT / "runtime-logs/diagnostics/2026-12-30/live-compose"
ASSETS = ROOT / ".work/2026-12-30/live-compose/assets"
LOG = ROOT / "runtime-logs/sessions/2026-12-30/live-compose/qwen"
DEADLINE = int(datetime.fromisoformat("2026-12-30T11:32:00+08:00").timestamp())
IPS = {"agent-service": "172.24.0.202", "listing-master-service": "172.24.0.204", "memory-service": "172.24.0.211"}


def load(name):
    return json.loads((DATA / name).read_bytes())


def record(name, result):
    R["record"](DATA / name, result)


def jar(app):
    return app + "-1.0.0-SNAPSHOT.jar"


def build():
    require(not (DATA / "build.json").exists() and not docker(
        "image", "ls", "--quiet", "--filter", "reference=" + IMAGE).strip(), "BUILD_ALREADY_EXISTS")
    tools = LIVE["TOOLS"]
    review = BASE / "review"
    inv = tools["inventory"](review)
    require(inv == json.loads((review / "inventory.json").read_bytes())
            and inv["sourceDigest"] == LIVE["CANDIDATE"] and inv["authorized"] is False, "INPUT_DRIFT")
    record("build.json", package(review, inv, REV))


def package(review, inv, revision):
    tools = LIVE["TOOLS"]
    image_tag = "bk-rag-live:" + revision
    source = (BASE / "listing/source.json").read_bytes()
    require(digest(source) == LIVE["SOURCE"], "FIXTURE")
    with tempfile.TemporaryDirectory(dir=BASE) as tmp:
        root = Path(tmp)
        assets = root / "artifacts"
        assets.mkdir()
        (assets / "source.json").write_bytes(source)
        for app in APPS:
            file = Path(app, "target", jar(app))
            if revision == REV:
                require(LIVE["payload"](review / file) == LIVE["payload"](P["BASE"] / "review" / file), "CONTENT_" + app)
            data = (review / file).read_bytes()
            require(digest(data) == inv["jars"][app], "INPUT_JAR")
            (assets / jar(app)).write_bytes(data)
            if app in ("agent-service", "memory-service"):
                (assets / (jar(app) + ".ext.jar")).write_bytes(P["extension"](app, data))
        checks = {p.name: tools["digest"](p) for p in sorted(assets.iterdir())}
        (assets / "checksums").write_bytes("".join(f"{v}  {k}\n" for k, v in checks.items()).encode())
        for name in ("Dockerfile", "launch.sh"):
            (root / name).write_bytes((DOCKER / name).read_bytes().replace(b"\r\n", b"\n"))
        subprocess.run(["docker", "build", "--pull=false", "--network=none", "--provenance=false",
                        "--build-arg", "REVISION=" + revision, "--build-arg", "SOURCE=" + inv["sourceDigest"],
                        "-t", image_tag, "."], cwd=root, check=True)
        image, = json.loads(docker("image", "inspect", image_tag))
        return dict(revision=revision, source=inv["sourceDigest"], parent=inv["parent"],
                                  jars=inv["jars"], files=checks, image=image["Id"], digests=image["RepoDigests"],
                                  launch=tools["digest"](root / "launch.sh"), dockerfile=tools["digest"](root / "Dockerfile"))


def address_plan():
    manifest = (ROOT / "docker/mysql/init-manifest.tsv").read_text(encoding="utf8")
    row, = [line.split("\t") for line in manifest.splitlines() if "\tr01-t05-addresses\t" in line]
    require(row[:4] == ["2850", "r01-t05-addresses", "r01-t05-addresses-20261230-v1", "bk_memory"]
            and row[5] == "1180f5579192e15944f9ccb02f1d8b126d216c162cbec8c1c114c9c5baef52ec"
            and row[7] == "6a47ab81346ca922e56fd19fb0950d94d6e3cdd413b383a3a54e0c80ccb1834c", "ADDRESS_PLAN")
    sql, check = [(ROOT / row[i]).read_bytes().replace(b"\r", b"") for i in (4, 6)]
    require(digest(sql) == row[5] and digest(check) == row[7], "ADDRESS_HASH")
    return sql, check


def addresses():
    sql, check = address_plan()
    P["target"]()
    if P["admin"](check) == b"1":
        print("ADDRESSES_VERIFIED apply=0")
        return
    # 仅接管原工作台三个账号。来源有歧义、目标 IP 被占用或仍有会话时不更名。
    old = "172.24.0.15"
    P["check_accounts"](old)
    reader = (ROOT / "docker/mysql/checks/r01-t05-reader.sql").read_bytes().replace(b"\r", b"")
    require(digest(reader) == P["K"]["CHECK"] and P["admin"](reader.replace(b"{{HOST}}", old.encode())
            .replace(b"{{LOCKED}}", b"N")) == b"1", "READER")
    network, = json.loads(docker("network", "inspect", P["R01"]["NETWORK"]))
    require(not set(IPS.values()).intersection(r["IPv4Address"].split("/")[0]
            for r in network["Containers"].values()), "IP_OCCUPIED")
    require(P["admin"](b"SELECT COUNT(*) FROM information_schema.processlist WHERE user IN "
            b"('r01_t05_agent','r01_t05_memory','r01_t05_listing_ro')") == b"0", "SESSION")
    R["record"](RUN / "addresses-before.json", dict(old=old, targets=IPS, migration=digest(sql), grants=digest(check)))
    require(P["admin"](sql + b"\n" + check) == b"1", "ADDRESS_GRANTS")
    print("ADDRESSES_VERIFIED apply=1")


def ledger_plan():
    text = (ROOT / "docker/mysql/init-manifest.tsv").read_text(encoding="utf8")
    row, = [line.split("\t") for line in text.splitlines() if "\tr01-t05-qwen\t" in line]
    require(row[:4] == ["2860", "r01-t05-qwen", "r01-t05-qwen-20261230-v1", "bk_rag"]
            and row[5] == "bcd70af8e2bf1a95ee2c80398443ffb1f709c24aa00afc80e40405cba3d86f1f"
            and row[7] == "5314ba64c155a447a9e277acf6cb4ce27d942a07caf83f9bab49d106805027f0", "LEDGER_PLAN")
    sql, check = [(ROOT / row[i]).read_bytes().replace(b"\r", b"") for i in (4, 6)]
    require(digest(sql) == row[5] and digest(check) == row[7], "LEDGER_HASH")
    return sql, check


def ledger():
    sql, check = ledger_plan()
    P["target"]()
    existing = P["admin"](b"SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='bk_rag_t05_qwen';"
                          b"SELECT COUNT(*) FROM mysql.user WHERE user='r01_t05_qwen';")
    local = P["K"]["LOCAL"]
    path = P["SECRETS"] / "qwen"
    local["private"](path.parent, directory=True)
    if existing == b"1\n1":
        local["private"](path)
        require(P["admin"](check.replace(b"{{LOCKED}}", b"N")) == b"1", "EXISTING_GRANTS")
        print("QWEN_LEDGER_VERIFIED apply=0")
        return
    require(existing == b"0\n0" and not path.exists(), "UNEXPECTED_LEDGER")
    net, = json.loads(docker("network", "inspect", P["R01"]["NETWORK"]))
    require(all(not v["IPv4Address"].startswith("172.24.0.218/") for v in net["Containers"].values()), "IP_IN_USE")
    before = LIVE["database"](LIVE["fixtures"](P["BASE"] / "verified"))["snapshot"]
    require(before == load("before.json")["snapshot"], "ORIGINAL_CHANGED")
    R["record"](RUN / "ledger-before.json", dict(legacy=before, present=False, sql=digest(sql), check=digest(check)))
    key = secrets.token_hex(32).encode()
    local["backup"](path.parent, path.name, key, True)
    create, unlock = sql.split(b"-- UNLOCK\n")
    # 新建后先核对权限和零行水位。发生异常时不自动解锁、不清空已有数据。
    counts = b"SELECT COUNT(*) FROM bk_rag_t05_qwen.rag_document_state;SELECT COUNT(*) FROM bk_rag_t05_qwen.rag_index_event;"
    require(P["admin"](create.replace(b"{{PASSWORD}}", key) + check.replace(b"{{LOCKED}}", b"Y") +
                       b"\n" + counts) == b"1\n0\n0", "LOCKED_CHECK")
    require(P["admin"](unlock + check.replace(b"{{LOCKED}}", b"N")) == b"1", "LEDGER_GRANTS")
    print("QWEN_LEDGER_VERIFIED apply=1")


def environments(cid, ip):
    require(P["admin"](address_plan()[1]) == b"1", "ADDRESS_GRANTS")
    values = {}
    for app in P["PORTS"]:
        if app == "listing-master-service":
            path = ROOT / ".secrets/t05-r01-reader-01/reader"
            P["K"]["LOCAL"]["private"](path)
            credentials = ("r01_t05_listing_ro", path.read_text(encoding="ascii"))
        else:
            credentials = P["account"](cid, app)
        env = P["service_environment"](app, IPS[app], credentials)
        env["JAVA_OPTS"] = JVM
        if app == "listing-master-service":
            env["T05_LISTING_SOURCE"] = "/app/source.json"
            # 过滤列表和检索响应都包含不可变记录。提供者必须公布同一个构造器协议。
            props = json.loads(env["SPRING_APPLICATION_JSON"])
            props["dubbo.protocol.prefer-serialization"] = "fastjson2ctor,fastjson2"
            props["dubbo.protocol.serialization"] = "fastjson2ctor"
            env["SPRING_APPLICATION_JSON"] = json.dumps(props)
        if app == "agent-service":
            bridge = ASSETS.parent / "agent-bridge.jar"
            data = (BASE / "review" / app / "target" / jar(app)).read_bytes()
            extension = P["build_extension"](data, ["R01AgentBridge.java"])
            if not bridge.exists():
                with bridge.open("xb") as out:
                    out.write(extension)
            require(bridge.read_bytes() == extension, "BRIDGE")
            env["T05_BRIDGE"] = digest(extension)
            env.update(MEMORY_SERVICE_BASE_URL="http://memory-service:9011",
                       LISTING_MCP_ENDPOINT="http://listing-master-service:9004/mcp")
            env["SPRING_APPLICATION_JSON"] = env["SPRING_APPLICATION_JSON"].replace("file:./ca.crt", "file:/app/ca.crt")
        values[app] = env
    for app in APPS:
        values.setdefault(app, {})["R01_CONFIG_SHA"] = digest(
            (ROOT / "nacos" / (app + ".yaml")).read_bytes().replace(b"\r\n", b"\n"))
    return values


def qwen_values(cid, create):
    require(not create or time.time() < DEADLINE, "END_OF_WINDOW")
    history, routes, _ = LIVE["fixtures"](P["BASE"] / "verified")
    evaluation = P["BASE"] / "verified/evaluation"
    execution = (evaluation / "execution.json").read_bytes()
    query = (evaluation / "dev/queries.json").read_bytes()
    require(digest(execution) == "08a5ca189128421c4149356eaa3c23031910b6bbf0bc395970edc184e78cc90e"
            and digest(query) == "312fee720694157b5c63ebe7f9179ad0b691e20a41131fe3172d389e64fc7965", "DATA")
    target = json.loads(execution)["collection"]
    if create:
        require(not (LOG / "calls.log").exists(), "EXISTING_RUN")
        require(P["admin"](b"SELECT COUNT(*) FROM bk_rag_t05_qwen.rag_document_state;"
                           b"SELECT COUNT(*) FROM bk_rag_t05_qwen.rag_index_event;") == b"0\n0", "NONEMPTY")
        es = json.loads(LIVE["internal"](cid, "elasticsearch:9200/_cat/indices?format=json&h=index"))
        mv = json.loads(LIVE["internal"](cid, "milvus:19530/v2/vectordb/collections/list", {}))
        require(not any(v["index"] == target for v in es) and mv["code"] == 0 and target not in mv["data"], "EXISTING")
    require(P["admin"](ledger_plan()[1].replace(b"{{LOCKED}}", b"N")) == b"1", "LEDGER")
    local = P["K"]["LOCAL"]
    key = P["SECRETS"] / "qwen"
    local["private"](key)
    password = key.read_text(encoding="ascii")
    previous = runpy.run_path(str(Path(__file__).with_name("r01_qwen_callback.py")))
    probe = previous["PROBE"].read_bytes()
    require(digest(probe) == "f1fa45ebf23a113b92583ad75481f90062e0fa66d0871c599fd999e640ad0f82", "REFERENCE")
    pair, = re.findall(previous["PAIR"] + r"\.[a-f0-9]{64}\.[a-f0-9]{64}", probe.decode())
    events = [dict(event, contractVersion=1, spaceId=LIVE["SPACE"], documentId=doc, schemaVersion="1",
                   requestId=event["eventId"]) for doc, revisions in history.items() for event in revisions]
    events.sort(key=lambda e: (e["revision"], e["operation"] != "DELETE"))
    queries = [row["request"]["query"] for row in json.loads(query)]
    assets = {name: json.dumps(value, ensure_ascii=False, separators=(",", ":")).encode()
              for name, value in dict(events=events, routes=routes, queries=queries).items()}
    code = (BASE / "review/rag-service/target" / jar("rag-service")).read_bytes()
    require(digest(code) == load("build.json")["jars"]["rag-service"], "RAG_JAR")
    extension = P["build_extension"](code, ["R01Live.java", "R01Socket.java"])
    files = {name + ".json": data for name, data in assets.items()} | {"live.jar": extension}
    if create:
        ASSETS.mkdir(parents=True, exist_ok=True)
        for name, data in files.items():
            (ASSETS / name).write_bytes(data)
    require({f.name: f.read_bytes() for f in ASSETS.iterdir()} == files, "ASSET_DRIFT")
    settings = dict(MYSQL_DB_RAG="bk_rag_t05_qwen", MYSQL_USER="r01_t05_qwen", RAG_MYSQL_USER="r01_t05_qwen",
                    MYSQL_PASSWORD=password, RAG_MYSQL_PASSWORD=password,
                    MYSQL_PARAMS="sslMode=REQUIRED&serverTimezone=Asia/Shanghai&characterEncoding=UTF-8",
                    RAG_QWEN_VERIFIED_PAIR=pair, RAG_QWEN_LEDGER_MODE="fresh", RAG_MODEL_PROVIDER="qwen",
                    RAG_QWEN_EMBEDDING_PROFILE="base64-2560", T05_TARGET=target, T05_DEADLINE=str(DEADLINE),
                    T05_EXTENSION=digest(extension), **P["compose"](["RAG_QWEN_API_KEY"]))
    settings.update({"T05_" + name.upper(): digest(data) for name, data in assets.items()})
    return settings


def compose(values, args, *, snapshot=None):
    # Compose 会插值字符串。密钥中的美元符号必须原样送入对应容器。
    overlay = {"services": {app: {"environment": {k: v.replace("$", "$$") for k, v in env.items()}}
                            for app, env in values.items()}}
    allowed = ("PATH", "SYSTEMROOT", "USERPROFILE", "TEMP", "TMP", "APPDATA", "LOCALAPPDATA", "PROGRAMDATA",
               "PROGRAMFILES", "PROGRAMW6432", "COMSPEC", "PATHEXT", "WINDIR", "HOME")
    env = {k: v for k, v in os.environ.items() if k.upper() in allowed}
    env["R01_LIVE_IMAGE"] = IMAGE
    cmd = ["docker", "compose", "-p", PROJECT, "--env-file", ".env", "-f", "docker-compose.r01.yml",
           "-f", "docker-compose.r01-live.yml", "-f", "-", *args]
    if values.get("rag-service", {}).get("RAG_MODEL_PROVIDER") == "qwen":
        cmd[-len(args)-2:-len(args)-2] = ["-f", "docker-compose.r01-qwen.yml"]
    if snapshot:
        env["R01_LIVE_IMAGE"] = "bk-rag-live:" + snapshot["revision"]
        env["R01_REVIEW"] = str(snapshot["review"])
        cmd[-len(args)-2:-len(args)-2] = ["-f", "docker-compose.r01-snapshot.yml"]
        if snapshot.get("authorization") == "versioned":
            # 移除旧环境生成器的默认覆盖，让最后一个显式配置文件启用当前授权。
            for app, flag in (("agent-service", "AGENT_AUTHORIZATION_ENABLED"),
                              ("listing-master-service", "LISTING_AUTHORIZATION_ENABLED")):
                overlay["services"][app]["environment"][flag] = "true"
            cmd[-len(args)-2:-len(args)-2] = ["-f", "docker-compose.r01-versioned.yml"]
        if "meter" in snapshot:
            env["R01_METER"] = snapshot["meter"]
            cmd[-len(args)-2:-len(args)-2] = ["-f", "docker-compose.r01-meter.yml"]
        elif "closed_log" in snapshot:
            overlay["services"]["rag-service"]["volumes"] = [
                dict(type="bind", source=snapshot["closed_log"], target="/run/t05-log", bind=dict(create_host_path=False))]
    result = subprocess.run(cmd, cwd=ROOT, capture_output=True, input=json.dumps(overlay).encode(), env=env, timeout=240)
    if result.returncode:
        # 不输出展开配置和凭据。
        lines = result.stderr.decode("utf8", "replace").splitlines()
        for line in lines[-4:]:
            if re.fullmatch(r"[ A-Za-z0-9_./:()-]{1,150}", line):
                print(line)
        raise ValueError("COMPOSE_" + str(result.returncode))
    return result.stdout


def prepare(*, qwen=False, create=False):
    cid, ip = P["target"]()
    inv = load("build.json")
    image, = json.loads(docker("image", "inspect", IMAGE))
    require(image["Id"] == inv["image"] and image["Config"]["Labels"]["org.opencontainers.image.revision"] == REV
            and inv["source"] == LIVE["CANDIDATE"], "IMAGE_CHANGED")
    values = environments(cid, ip)
    if qwen:
        values["rag-service"].update(qwen_values(cid, create))
    live = LIVE["internal"]
    for app in APPS:
        body = live(cid, "nacos:8848/nacos/v1/cs/configs?tenant=BK-AGENT&group=DEFAULT_GROUP&dataId=" + app + ".yaml")
        require(digest(body.replace(b"\r\n", b"\n")) == values[app]["R01_CONFIG_SHA"], "NACOS_" + app)
    config = json.loads(compose(values, ["config", "--format", "json"]))
    require(config["name"] == PROJECT and not config["networks"]["bk"].get("internal", False), "PROJECT")
    for app in APPS:
        service = config["services"][app]
        if app in IPS:
            require(service["networks"]["bk"]["ipv4_address"] == IPS[app], "ADDRESS_" + app)
        require(service["image"] == IMAGE and not service.get("build")
                and not any(v["target"].endswith(".jar") and not (app == "agent-service"
                            and v["target"] == "/app/agent-bridge.jar" and v["read_only"]) for v in service.get("volumes", []))
                and service["environment"]["SERVICE_ARTIFACT"] == jar(app), "UNSAFE_SERVICE_" + app)
        require(all(service["environment"][k] == v for k, v in values.get(app, {}).items()), "ENV_" + app)
    return cid, values, config


def deploy(names):
    require(names and set(names) <= set(APPS), "APP_SCOPE")
    if "rag-service" in names:
        require(not (LOG / "calls.log").exists(), "BOUND_LEDGER_USE_EXPLICIT_RECOVERY")
    cid, values, _ = prepare()
    # 只有先前在用的三个受管进程可以交接端口。先核验 PID、工作目录、JAR 和注册身份。
    for app in names:
        if app in P["PORTS"] and P["registration"](cid, app):
            existing = docker("ps", "-q", "--filter", "label=com.docker.compose.project=" + PROJECT,
                              "--filter", "label=com.docker.compose.service=" + app)
            if not existing.strip():
                P["stop"](cid, app)
    compose(values, ["up", "-d", "--no-deps", "--no-build", "--pull", "never", *names])
    print("DEPLOYED", *names)


def container(app):
    return PROJECT + "-" + app + "-1"


def hash_object(data):
    return digest(json.dumps(data, sort_keys=True).encode())


def runtime(app, info, expected, inv, *, revision=REV, gateway_sha=None):
    gateway_sha = gateway_sha or GATEWAY
    labels = info["Config"]["Labels"]
    require(labels["com.docker.compose.project"] == PROJECT and labels["com.docker.compose.service"] == app
            and Path(labels["com.docker.compose.project.working_dir"]).resolve() == ROOT
            and labels["org.opencontainers.image.revision"] == revision
            and labels["com.bkanent.rag.source"] == inv["source"]
            and info["Image"] == inv["image"], "IMAGE_" + app)
    state = info["State"]
    require(state["Health"]["Status"] == "healthy" and state["Running"] and not state["OOMKilled"]
            and not info["RestartCount"], "HEALTH_" + app)
    env = dict(row.split("=", 1) for row in info["Config"]["Env"])
    require(all(env.get(k) == v for k, v in expected.items()), "CONFIG_" + app)
    # 按实际 PID 1 启动参数和文件内容验包，禁止依赖标签或挂载旧包。
    cid = info["Id"]
    path = "/app/gateway.jar" if app == "gateway" else "/app/" + jar(app)
    cmd = docker("exec", cid, "cat", "/proc/1/cmdline").split(b"\0")
    allowed = {"gateway": path, "agent-service": "/app/agent-bridge.jar"}
    require(path.encode() in cmd and not any(m["Destination"].endswith(".jar") and (
        m["Destination"] != allowed.get(app) or m["RW"]) for m in info["Mounts"]), "PID")
    if app == "gateway":
        require(docker("exec", cid, "sha256sum", path).decode().split()[0] == gateway_sha == env["GATEWAY_SHA"], "GW_JAR")
        return dict(id=cid, image=info["Image"], jar=gateway_sha, env=hash_object(sorted(info["Config"]["Env"])),
                    healthy=True, start=state["StartedAt"], config=GW_CONFIG)
    if "T05_EXTENSION" in expected:
        launcher = b"-Dloader.main=verify.R01Live" if revision == REV else b"-Dloader.main=verify.R01Resume"
        if "R01_METER_SCOPE" in expected:
            launcher = b"-Dloader.main=verify.R01MeterMain"
        require(any(m["Destination"] == "/run/t05" and not m["RW"] for m in info["Mounts"])
                and launcher in cmd, "EXTENSION_MOUNT")
        for name in ("events", "queries", "routes", "extension"):
            resource = "live.jar" if name == "extension" else name + ".json"
            actual = docker("exec", cid, "sha256sum", "/run/t05/" + resource).decode().split()[0]
            require(actual == expected["T05_" + name.upper()], "EXTENSION_HASH")
    if app == "agent-service":
        require(docker("exec", cid, "sha256sum", "/app/agent-bridge.jar").decode().split()[0] == env["T05_BRIDGE"], "BRIDGE_SHA")
    hashes = docker("exec", cid, "sh", "-ec", "cd /app && sha256sum --status -c checksums && sha256sum " +
                    path + " launch.sh checksums").decode().splitlines()
    require(hashes[0].split()[0] == inv["jars"][app] and hashes[1].split()[0] == inv["launch"], "RUNTIME_JAR")
    return dict(id=cid, image=info["Image"], jar=inv["jars"][app], env=hash_object(sorted(info["Config"]["Env"])),
                checksums=hashes[2].split()[0], healthy=True, start=state["StartedAt"], restarts=info["RestartCount"])


GATEWAY = "f7aa1ce4dcae6407e51821228e67938b4d87b21e5056b752cae388ad456e7712"
GW_CONFIG = "934ffdb794063014522475bc518972be432cfa1e503f48d5eb7164c2bcd3a442"


def gateway(cid, config, *, start=False):
    service = config["services"]["gateway"]
    source = BASE / "review/gateway/target" / jar("gateway")
    body = LIVE["internal"](cid, "nacos:8848/nacos/v1/cs/configs?tenant=BK-AGENT&group=DEFAULT_GROUP&dataId=gateway.yaml")
    require(digest(body.replace(b"\r\n", b"\n")) == GW_CONFIG and digest(source.read_bytes()) == GATEWAY
            and service["image"] == IMAGE and service["environment"]["GATEWAY_SHA"] == GATEWAY, "GW_SOURCE")
    if start:
        compose({}, ["up", "-d", "--no-deps", "--no-build", "--pull", "never", "gateway"])
        return
    info, = json.loads(docker("inspect", container("gateway")))
    address = info["NetworkSettings"]["Networks"][PROJECT + "_bk"]["IPAddress"]
    require(P["registration"](cid, "gateway") == [(address, 5010, True)]
            and docker("exec", cid, "getent", "hosts", "gateway").decode().split() == [address, "gateway"], "GW_ROUTE")
    return runtime("gateway", info, service["environment"], load("build.json"))


def verify(qwen=False):
    cid, _, config = prepare(qwen=qwen)
    inv = load("build.json")
    rows = json.loads(docker("inspect", *(container(app) for app in APPS)))
    apps = {app: runtime(app, row, config["services"][app]["environment"], inv)
            for app, row in zip(APPS, rows, strict=True)}
    if qwen:
        apps["gateway"] = gateway(cid, config)
    return check_registered(cid, apps, REV)


def check_registered(cid, apps, revision):
    _, ip = P["target"]()
    registry = LIVE["endpoints"](cid)
    for name, ports in P["PORTS"].items():
        require(registry[name] == list(ports) and P["registration"](cid, name) ==
                [(IPS[name], port, True) for port in ports], "REGISTRATION_" + name)
    configs = LIVE["health"](cid)
    require(all(x["equal"] for x in configs.values()), "NACOS")
    providers = P["providers"](cid, ip, listing_ip=IPS["listing-master-service"], memory_ip=IPS["memory-service"])
    matrix = R["subscriptions"]()
    for name in matrix:
        providers[name]["subscriptionsVerified"] = True
    fixtures = LIVE["fixtures"](P["BASE"] / "verified")
    snapshot = LIVE["database"](fixtures)["snapshot"]
    stores = LIVE["stores"](cid, *fixtures[:2])
    before = load("before.json")
    require(snapshot == before["snapshot"] and stores == before["storage"], "STORAGE_DRIFT")
    baseline = load("containers-before.json")
    protected = {name: row["id"] for name, row in baseline.items() if row["service"] not in APPS}
    current = json.loads(docker("inspect", *protected.values()))
    for row in current:
        old = baseline[row["Name"]]
        require(row["Id"] == old["id"] and row["Image"] == old["image"]
                and row["State"]["Status"] == old["status"]
                and sorted([t.get("Name") or "", t["Destination"], t["RW"]] for t in row["Mounts"])
                == sorted([n or "", p, rw] for n, p, rw in old["mounts"]), "INFRA_DRIFT")
    return dict(status="BLOCKED", apps=apps, protected=len(protected), revision=revision, config=configs,
                providers=providers, matrix=matrix, registrations=registry, storage=stores, snapshot=snapshot)


def starts():
    ids = docker("ps", "-q", "--filter", "label=com.docker.compose.project=" + PROJECT).decode().split()
    rows = json.loads(docker("inspect", *ids))
    result = {v["Config"]["Labels"]["com.docker.compose.service"]: v["State"]["StartedAt"] for v in rows}
    require(len(result) == len(rows) and set(APPS) <= result.keys(), "SERVICE_COUNT")
    return result


def restart_snapshot(times):
    report = verify()
    services = report.pop("apps")
    require(all(times[name] == app["start"] for name, app in services.items()), "EPOCH")
    for item in services.values():
        item["container"] = item.pop("id")
        item["startedAt"] = item.pop("start")
    report["existing"] = services
    return report


def smoke():
    # 令牌只经标准输入送到受限套接字。客户端不访问网络，不自动重登或重发请求。
    verified = {}
    try:
        require(LIVE["identity"](verified, login=True)["user"] == "VERIFIED", "AUTH")
        packet = (str(verified["actor"]) + " " + verified["token"]).encode("ascii")
        raw = docker("exec", "-i", container("agent-service"), "timeout", "55", "java",
                     "-cp", "/app/" + jar("agent-service") + ".ext.jar", "R01Socket", data=packet)
        match = re.fullmatch(rb"OK ([a-f0-9-]{36}) ([a-f0-9-]{36})", raw)
        if not match or match[1] == match[2]:
            raise ValueError(raw.decode() if re.fullmatch(rb"[A-Za-z_]{2,75}", raw) else "READ_FAILED")
        return dict(auth="VERIFIED", listingRead=match[1].decode(), memorySearch=match[2].decode(),
                    listingRows=1, memoryKeywordRows=0, privateCallback=False, domain=False)
    finally:
        verified.clear()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["build", "preflight", "deploy", "verify", "smoke", "restart", "addresses", "ledger", "qwen", "inspect-qwen", "gateway"])
    parser.add_argument("--managed", action="store_true")
    parser.add_argument("names", nargs="*")
    args = parser.parse_args()
    if args.action == "qwen":
        cid, values, config = prepare(qwen=True, create=True)
        LOG.mkdir(parents=True, exist_ok=True)
        (LOG / "calls.log").touch(exist_ok=False)
        compose(values, ["up", "-d", "--no-deps", "--no-build", "--pull", "never", "rag-service"])
        print("QWEN_STAGED MODEL_GATE_CLOSED")
    elif args.action == "gateway":
        cid, _, config = prepare()
        gateway(cid, config, start=True)
        print("GATEWAY_STAGED")
    elif args.action == "inspect-qwen":
        report = verify(qwen=True)
        R["record"](RUN / ("qwen-" + str(time.time_ns()) + ".json"), report)
        print("QWEN_RUNTIME_VERIFIED")
    elif args.action == "ledger":
        require(args.managed, "MANAGED_ONLY")
        ledger()
    elif args.action == "addresses":
        require(args.managed, "MANAGED_ONLY")
        addresses()
    elif args.action == "build":
        build()
    elif args.action == "preflight":
        prepare()
        print("CONFIG_VERIFIED")
    elif args.action == "restart":
        R["restart"](RUN, read_evidence=restart_snapshot, read_times=starts)
    elif args.action in ("verify", "smoke"):
        evidence = verify()
        if args.action == "smoke":
            evidence["rpc"] = smoke()
        R["record"](RUN / (args.action + "-" + str(time.time_ns()) + ".json"), evidence)
        print("VERIFIED", args.action, "LIVE_BLOCKED")
    else:
        deploy(args.names)
