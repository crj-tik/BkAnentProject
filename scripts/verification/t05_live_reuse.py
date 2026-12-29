"""只读复核已有 r01 的真实源行、账本、两路旧投影及候选版，不创建环境或调用模型。"""
import argparse
import datetime as dt
import hashlib
import http.client
import io
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import zipfile

HERE = Path(__file__).resolve().parent
TOOLS = runpy.run_path(str(HERE / "t05_live_candidate.py"))
R01 = runpy.run_path(str(HERE / "r01-workbench.py"))
PROJECT, ROOT = R01["PROJECT"], TOOLS["ROOT"]
APPS = TOOLS["APPS"]
HISTORY = "99a7ffdb81bf9058a9af347bee7ca1b01a97abbd5b5c23ac88a0187b6b1e2c86"
ROUTES = "00b19365952baa5f03a17b277d24a161368927c8fcfe575864284032012716fc"
SOURCE = "c22fe38f0fcd7a75428cf33854e504fb45d226f454294ec8f9f0561c24677ebc"
SPACE = "listing.knowledge"
INDEX = "rag_listing_knowledge_v1"
COLLECTION = "rag_listing_knowledge_sf_bge_m3_v1"
CANDIDATE = "8b33df642717ed262875615c191de2a4d93e6160926fca7283e2a50f2cb467a2"


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def pinned(path, expected):
    data = path.read_bytes()
    require(digest(data) == expected, "INPUT_MISMATCH")
    return json.loads(data)


def fixtures(data):
    homes = pinned(data / "evaluation/dev/listings.json", HISTORY)
    routes = pinned(data / "evaluation/expected-routes.json", ROUTES)
    fields = pinned(data / "listing/source.json", SOURCE)
    rows = {r["id"]: r["fields"] for r in fields if r["operation"] == "UPSERT"}
    return {h["documentId"]: h["history"] for h in homes}, routes, rows


def metadata(doc, event):
    item = event["document"]
    result = dict(documentId=doc, projectionVersion=event["revision"], schemaVersion="1",
                  contentHash=event["contentHash"], source_type=item["sourceType"],
                  source_id=item["sourceId"], tombstone=False)
    for key, v in item["attributes"].items():
        value = v["scalar"]
        if v["type"] == "NUMBER":
            value = float(value)
        elif v["type"] == "BOOLEAN":
            value = value == "true"
        else:
            require(v["type"] == "STRING", "UNEXPECTED_TYPE")
        result[key] = value
    return result


def check_store(history, routes, records, route):
    expected = {}
    for row in routes:
        rev = row[route]
        if rev is None:
            continue
        doc = row["documentId"]
        key = doc if route == "es" else row["physicalId"]
        event = history[doc][rev - 1]
        expected[key] = (event["document"]["content"], metadata(doc, event))
    require(len(expected) == len(records), route + "_COUNT")
    for record in records:
        if route == "es":
            key, data = record["_id"], record["_source"]
            require(data["documentId"] == key, "ES_KEY")
        else:
            key, data = record["doc_id"], record
        require(key in expected, route + "_KEY")
        content, fields = expected.pop(key)
        raw = data["metadata"]
        actual = json.loads(raw) if isinstance(raw, str) else raw
        require(data["content"] == content and actual == fields
                and all(type(actual[k]) is type(v) for k, v in fields.items()), route + "_PROJECTION")
    require(not expected, route + "_MISSING")
    return len(records)


def internal(cid, url, body=None):
    args = ["curl", "-q", "--noproxy", "*", "-fsS", "--max-time", "12"]
    if body is not None:
        args.extend(["-H", "Content-Type: application/json", "--data", json.dumps(body)])
    return R01["docker"]("exec", cid, *args, "http://" + url)


def stores(cid, history, routes):
    es = json.loads(internal(cid, "elasticsearch:9200/" + INDEX + "/_search?size=121&track_total_hits=true"))
    require(es["hits"]["total"] == {"relation": "eq", "value": 110}
            and not es["timed_out"] and es["_shards"]["failed"] == 0, "ES_PARTIAL")
    mv = json.loads(internal(cid, "milvus:19530/v2/vectordb/entities/query", {
        "collectionName": COLLECTION, "filter": "", "limit": 121, "consistencyLevel": "Strong",
        "outputFields": ["doc_id", "content", "metadata"]}))
    require(mv["code"] == 0, "MILVUS_INCOMPLETE")
    return dict(index=INDEX, collection=COLLECTION, modelBinding="LEGACY_ONLY",
                es=check_store(history, routes, es["hits"]["hits"], "es"),
                milvus=check_store(history, routes, mv["data"], "milvus"))


# 固定只读查询，只导出合成源范围及非敏感状态。跨表同一快照，严禁从检索结果反推测试答案。
READ = """
SET SESSION TRANSACTION READ ONLY;
START TRANSACTION WITH CONSISTENT SNAPSHOT;
SELECT JSON_OBJECT('id',l.id,'deleted',l.deleted,'status',l.status,'title',l.title,'address',l.address,
 'layout',l.layout,'area',l.area,'totalPrice',l.total_price,'floorLevel',l.floor_level,'decoration',l.decoration,
 'schoolZone',l.school_zone,'traffic',l.traffic,'description',l.description,'verificationStatus',l.verification_status,
 'ocr',l.ocr_status,'rev',v.revision,'hash',v.content_hash,'event',v.latest_event_id,'gone',v.tombstone,
 'doc',r.document_id,'latest',r.latest_revision,'digest',r.latest_hash,'eventId',r.latest_event_id,
 'state',r.state,'tombstone',r.tombstone,'keyword',r.keyword_applied_revision,'vector',r.vector_applied_revision,
 'bound',r.listing_binding_sha256 IS NOT NULL OR r.listing_vector_sha256 IS NOT NULL,
 'eligible',l.deleted=0 AND l.status='ON_SALE' AND NOT EXISTS (
  SELECT 1 FROM bk_listing.listing_signing_primary_hold h
  JOIN bk_listing.listing_signing_registration s ON s.signing_id=h.signing_id AND s.initial_hold_id=h.hold_id
  JOIN bk_listing.listing_signing_draft d ON d.draft_id=s.draft_id AND d.listing_id=h.listing_id
  WHERE h.listing_id=l.id AND s.status='APPROVED'))
FROM bk_listing.listing_info l JOIN bk_listing.listing_rag_revision v ON v.listing_id=l.id
JOIN bk_rag.rag_document_state r ON r.space_id='listing.knowledge' AND r.document_id=CONCAT('listing:',l.id)
WHERE l.id BETWEEN 539010000 AND 539010195 ORDER BY l.id;
SELECT JSON_OBJECT('eventId',event_id,'doc',document_id,'revision',revision,'op',operation,'hash',content_hash)
FROM bk_rag.rag_index_event WHERE space_id='listing.knowledge' ORDER BY document_id,revision;
SELECT JSON_OBJECT('memoryRevisions',(SELECT COUNT(*) FROM bk_memory.memory_preference_revision),
 'documents',(SELECT COUNT(*) FROM bk_rag.rag_document_state WHERE space_id='listing.knowledge'),
 'outbox',(SELECT COUNT(*) FROM bk_listing.listing_rag_outbox WHERE listing_id BETWEEN 539010000 AND 539010195));
ROLLBACK;
"""


def database(fixtures, snapshot=None):
    mysql = "bk-rag-dev-r01-mysql-1"
    owner = R01["docker"]("inspect", "--format",
        '{{index .Config.Labels "com.docker.compose.project"}}:{{index .Config.Labels "com.docker.compose.service"}}',
        mysql).strip()
    require(owner == b"bk-rag-dev-r01:mysql", "OWNER")
    raw = R01["docker"]("exec", "-i", mysql, "sh", "-c",
          'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --no-defaults -uroot --protocol=socket '
          '--batch --raw --skip-column-names --default-character-set=utf8mb4', data=READ.encode())
    records = [json.loads(line) for line in raw.splitlines()]
    result = verify_rows(fixtures, records)
    if snapshot is not None:
        snapshot.extend(records[:120])
    return result


def verify_rows(fixtures, records):
    history, routes, fields = fixtures
    require(len(records) == 261 and records[-1]["documents"] == 120, "DB_COUNT")
    events = {(h["eventId"], doc, h["revision"], h["operation"], h["contentHash"])
              for doc, revisions in history.items() for h in revisions}
    require(len(events) == 140 and events == {(e["eventId"], e["doc"], e["revision"], e["op"], e["hash"])
            for e in records[120:-1]}, "EVENT_HISTORY")
    rows = {r["id"]: r for r in records[:120]}
    eligible = []
    for t in routes:
        row = rows.pop(t["listingId"])
        for k, value in fields[row["id"]].items():
            expected = float(value) if k in ("area", "totalPrice") else value
            require(row[k] == expected, "SOURCE_FIELD")
        require(row["ocr"] == "PENDING" and row["doc"] == t["documentId"], "DB_ID")
        last = history[row["doc"]][-1]
        require(row["digest"] == row["hash"] == last["contentHash"]
                and row["latest"] == row["rev"] == last["revision"]
                and row["gone"] == row["deleted"] == row["tombstone"] == int(last["operation"] == "DELETE")
                and row["event"] == row["eventId"] == last["eventId"], "REVISION")
        # 单路滞后时物理旧版仍在，但账本未确认新版，不能把物理修订填入确认位。
        state = {"STALE": ("ACCEPTED", 1, 1), "LAG": ("RETRY_PENDING", 2, 0)}.get(
            t["state"], ("APPLIED", t["target"], t["target"]))
        require((row["state"], row["keyword"], row["vector"]) == state and not row["bound"], "LEDGER")
        if row["eligible"] and row["state"] == "APPLIED":
            eligible.append(row["id"])
    require(not rows and len(eligible) == 80 and records[-1]["outbox"] == 0, "READBACK")
    return dict(records[-1], events=140, sourceMatched=120, eligibleApplied=len(eligible),
                legacyBindingsAbsent=120, snapshot=digest(json.dumps(records, sort_keys=True).encode()))


def payload(path):
    # 对比上轮候选的实际包内容。对仓库内构建的嵌套 JAR 同样逐项比较，原始包 SHA 单独保留。
    entries = {}
    with zipfile.ZipFile(path) as archive:
        for item in archive.infolist():
            if item.is_dir():
                continue
            name = item.filename
            require(name not in entries, "DUPLICATE_ENTRY")
            content = archive.read(item)
            if name.startswith(("BOOT-INF/lib/common-", "BOOT-INF/lib/a2a-java-sdk-client-")) and name.endswith(".jar"):
                entries[name] = payload(io.BytesIO(content))
            else:
                entries[name] = digest(content)
    return digest(json.dumps(entries, sort_keys=True).encode())


def recheck(previous, candidate, review):
    prior = pinned(previous / "inventory.json", "9551fe15482bad738b27dc028a7bd7069da23776c652bc13e5ab592da940419d")
    current = TOOLS["inventory"](candidate)
    require(current == json.loads((candidate / "inventory.json").read_bytes())
            and current["sourceDigest"] == prior["sourceDigest"] == CANDIDATE
            and current["parent"] == TOOLS["BASE"] and current["authorized"] is False, "BUILD_MISMATCH")
    require(review["gate"] == "T05-LIVE-CANDIDATE" and review["status"] == "REVIEW_REQUIRED"
            and review["sourceDigest"] == CANDIDATE and review["parent"] == current["parent"]
            and review["jars"] == current["jars"] and review["authorized"] is False and review["dispatched"] == 0
            and review["signedInProcess"] == 100 and review["filteredSignedInProcess"] == 20
            and review["candidateRepresentable"] == 120, "ENTRY_MISMATCH")
    verified = {}
    for app in APPS:
        file = Path(app, "target", app + "-1.0.0-SNAPSHOT.jar")
        require(TOOLS["digest"](previous / file) == prior["jars"][app], "PRIOR_JAR_MISMATCH")
        verified[app] = payload(candidate / file)
        require(verified[app] == payload(previous / file), "PAYLOAD_MISMATCH:" + app)
    return dict(status="CONTENT_MATCHED", parent=current["parent"], sourceDigest=CANDIDATE,
                jars=current["jars"], entryDigests=verified, baselineReplaced=False, authorized=False)


def health(cid):
    matched = {}
    for app in APPS:
        actual = internal(cid, "nacos:8848/nacos/v1/cs/configs?tenant=BK-AGENT&group=DEFAULT_GROUP&dataId="
                          + app + ".yaml").replace(b"\r\n", b"\n")
        local = (ROOT / "nacos" / (app + ".yaml")).read_bytes().replace(b"\r\n", b"\n")
        matched[app] = dict(online=digest(actual), local=digest(local), equal=actual == local)
    for endpoint in ("auth-service:9101", "rag-service:9018"):
        require(json.loads(internal(cid, endpoint + "/actuator/health/readiness"))["status"] == "UP", "NOT_READY")
    return matched


def identity(verified=None, login=False):
    # 只向本机已核对的 r01 Auth 发送短期令牌。无代理、不跟随重定向。
    port = R01["docker"]("inspect", "--format", '{{json (index .NetworkSettings.Ports "9101/tcp")}}',
                         "bk-rag-dev-r01-auth-service-1")
    require(json.loads(port) == [{"HostIp": "127.0.0.1", "HostPort": "9101"}], "AUTH_ENDPOINT")

    def me(header):
        client = http.client.HTTPConnection("127.0.0.1", 9101, timeout=5)
        try:
            client.request("GET", "/auth/me", headers=header)
            response = client.getresponse()
            return response.status, json.loads(response.read(65536))
        finally:
            client.close()

    status, reply = me({})
    require(status == 401 and reply.get("success") is False and reply.get("code") == "AUTH_UNAUTHORIZED",
            "AUTH_NEGATIVE")
    if login:
        # 仅显式选择本机开发账号时正常登录一次。禁止自动重试、改密、刷新或持久化令牌。
        loader = runpy.run_path(str(HERE / "host-redis/r01_acl.py"))
        account = loader["envfile"](ROOT / ".secrets/rag-auth-r01/account.env")
        conn = http.client.HTTPConnection("127.0.0.1", 9101, timeout=8)
        try:
            conn.request("POST", "/auth/login", json.dumps({
                "username": account["AUTH_ADMIN_USERNAME"], "password": account["AUTH_ADMIN_PASSWORD"]}),
                {"Content-Type": "application/json"})
            response = conn.getresponse()
            auth = json.loads(response.read(65536))
            require(response.status == 200 and auth.get("success") is True, "LOGIN_REJECTED")
            token = auth["data"]["accessToken"]
        finally:
            conn.close()
    else:
        values = re.findall(r"(?m)^T05_DEV_BEARER=(.*)$", (ROOT / ".env").read_text(encoding="utf-8-sig"))
        if not values or not values[0].strip():
            return {"anonymous": status, "user": "MISSING"}
        require(len(values) == 1, "AUTH_INPUT")
        token = values[0].strip().strip("\"'")
        token = re.sub("^Bearer +", "", token, flags=re.I)
    require(re.fullmatch(r"[A-Za-z0-9._~+/=-]{16,16384}", token), "AUTH_INPUT")
    code, result = me({"Authorization": "Bearer " + token})
    ok = code == 200 and result.get("success") is True and type(result["data"]["userId"]) is int
    if login:
        require(ok and result["data"]["username"] == account["AUTH_ADMIN_USERNAME"], "UNEXPECTED_ACCOUNT")
    if ok and verified is not None:
        verified.update(token=token, actor=result["data"]["userId"])
    return {"anonymous": status, "user": "VERIFIED" if ok else "REJECTED"}


def endpoints(cid):
    net, = json.loads(R01["docker"]("network", "inspect", R01["NETWORK"]))
    require(cid in net["Containers"], "NETWORK")
    services = ("auth-service", "rag-service")
    fields = '[{{json .Config.Labels}},{{json .NetworkSettings.Networks}},{{json .Name}}]'
    members = [json.loads(v) for v in R01["docker"]("inspect", "--type", "container", "--format",
                                                      fields, *net["Containers"]).splitlines()]
    result = {}
    for name in services:
        matches = [(labels, container) for labels, networks, container in members
                   if name in (networks[R01["NETWORK"]]["Aliases"] or [])]
        require(len(matches) == 1, "SERVICE_ALIAS")
        (labels, container), = matches
        require(labels["com.docker.compose.project"] == PROJECT and labels["com.docker.compose.service"] == name
                and Path(labels["com.docker.compose.project.working_dir"]).resolve() == ROOT
                and container == "/" + PROJECT + "-" + name + "-1", "SERVICE_OWNER")
    for name in APPS:
        url = "nacos:8848/nacos/v1/ns/instance/list?namespaceId=BK-AGENT&groupName=DEFAULT_GROUP&serviceName="
        hosts = json.loads(internal(cid, url + name))["hosts"]
        result[name] = sorted(item["port"] for item in hosts if item["healthy"] and item["enabled"])
    require(result["auth-service"] == [9101, 20881] and result["rag-service"] == [9018, 20898], "REGISTRATION")
    return result


def business_classes(candidate, jars):
    # 只加载同一核定批次下的业务类，不启动后台作业或发布服务。
    stream = io.BytesIO()
    with zipfile.ZipFile(stream, "w", compression=zipfile.ZIP_DEFLATED) as bundle:
        for module in ("agent", "memory"):
            name = module + "-service"
            file = candidate / name / "target" / (name + "-1.0.0-SNAPSHOT.jar")
            require(TOOLS["digest"](file) == jars[name], "BUSINESS_JAR")
            with zipfile.ZipFile(file) as app:
                for path in app.namelist():
                    if path.startswith("BOOT-INF/classes/com/bkanent/" + module + "/") and path.endswith(".class"):
                        bundle.writestr(path.removeprefix("BOOT-INF/classes/"), app.read(path))
    return stream.getvalue()


def signing_settings(data, verified):
    # 按各自身份给已核定的本机业务类传签名配置。凭据不落盘、不进命令行。
    keys = {"signing": "LISTING_RAG_RPC_SECRET", "response": "AUTH_RAG_RPC_RESPONSE_SECRET",
            "responseKeyId": "AUTH_RAG_RPC_RESPONSE_KEY_ID"}
    if verified:
        keys.update(agent="AGENT_RAG_RPC_SECRET", memory="MEMORY_RAG_RPC_SECRET")
    environment = {k: "${" + name + ":?}" for k, name in keys.items()}
    environment["responseKeyId"] = "${AUTH_RAG_RPC_RESPONSE_KEY_ID:-auth-current}"
    config = {"services": {"listing": {"image": "scratch", "environment": environment}}}
    plan = subprocess.run(["docker", "compose", "--env-file", ".env", "-f", "-", "config", "--format", "json"],
                          cwd=ROOT, input=json.dumps(config).encode(), capture_output=True, timeout=20,
                          env={k: v for k, v in os.environ.items() if k.upper() not in keys.values()})
    require(plan.returncode == 0, "LISTING_CONFIG")
    settings = json.loads(plan.stdout)["services"]["listing"]["environment"]
    require(set(settings) == set(keys) and len(settings["signing"]) >= 32, "LISTING_CREDENTIALS")
    if verified:
        settings["requests"] = pinned(data / "entry/requests.json",
            "6feaf2820775e9451c2badc33226e04ecb45d34a9d90f56f2eb0394bdc56049c")
    return settings


def run_probe(cid, candidate, data, jars, settings, role="status"):
    require(role in ("status", "db", "agent"), "UNKNOWN_ROLE")
    name = "R01ListingStatus" if role == "status" else "R01KeywordRead"
    jar = (candidate / "listing-master-service/target/listing-master-service-1.0.0-SNAPSHOT.jar").read_bytes()
    require(digest(jar) == jars["listing-master-service"], "LISTING_JAR")
    extra = business_classes(candidate, jars)
    source = (data / "listing/source.json").read_bytes()
    probe = (HERE / (name + ".java")).read_bytes()
    require(digest(source) == SOURCE, "SOURCE")
    # 探针与制品在现有工作台内临时解包。用户及服务凭据仅经最后一段标准输入传递。
    command = r"""
set -eu
umask 077
stage=$(mktemp -d /tmp/r01-t05.XXXXXXXX)
case "$stage" in /tmp/r01-t05.????????) ;; *) exit 64 ;; esac
trap 'rm -rf -- "$stage"' EXIT
cd "$stage"
head -c "$1" > listing.jar
head -c "$2" > source.json
head -c "$3" > "$5.java"
head -c "$4" > business.jar
jar xf listing.jar BOOT-INF/classes BOOT-INF/lib </dev/null
cp='business.jar:BOOT-INF/classes:BOOT-INF/lib/*'
javac -proc:none -encoding UTF-8 -cp "$cp" -d . "$5.java" </dev/null
timeout 70 java -Xmx384m -XX:ActiveProcessorCount=2 -Duser.home="$stage" -Djava.io.tmpdir="$stage" -cp ".:$cp" "com.bkanent.listing.rag.$5" "$6"
"""
    body = json.dumps(settings).encode()
    return subprocess.run(["docker", "exec", "-i", cid, "sh", "-c", command, "r01",
                           str(len(jar)), str(len(source)), str(len(probe)), str(len(extra)), name, role],
                          input=jar + source + probe + extra + body, capture_output=True, timeout=90)


def status_rpc(cid, candidate, data, rows, verified, jars):
    settings = dict(signing_settings(data, verified), **verified, rows=rows)
    process = run_probe(cid, candidate, data, jars, settings)
    match = re.search(rb"(?m)^R01_STATUS (OK 120 110 (READER|AGENT_DENIED|MEMORY_DENIED|MISSING)|FAILED [A-Z_]+ [0-9]+ [A-Za-z0-9]+)$",
                      process.stdout)
    require(match is not None, "RPC_EXECUTION")
    require(process.returncode == 0, match[1].decode().replace(" ", "_"))
    require((match[2] != b"MISSING") == bool(verified), "PRINCIPAL")
    return dict(statusCalls=120, liveProjectionHashes=110, tombstones=10, reader=match[2].decode(),
                agentListingSigned=20 if match[2] in (b"READER", b"MEMORY_DENIED") else 0,
                memoryCallerVerified=match[2] == b"READER", privateMemoryCallbacks=0, modelCalls=0)


def inspect(data, previous, candidate, entry, original, rpc=False, login_r01=False):
    require(not login_r01 or rpc, "LOGIN_REQUIRES_RPC")
    frozen = TOOLS["CHECK"]
    result = frozen["collect"](PROJECT, frozen["local_jars"](original))
    # 候选证据不能替换 A 原始清点，也不能签发 READY。
    record = dict(gate="T05-LIVE-R01-PREPARATION", status="BLOCKED", authorized=False,
                  observedAt=dt.datetime.now(dt.UTC).isoformat(), original=result,
                  missing=["R04_READY", "BUSINESS_BASELINE_REVIEW", "RECOVERY_DRILL",
                           "REAL_DOMAIN_CALLBACKS", "PRIVATE_MEMORY_PERMISSION", "PHYSICAL_BUDGET",
                           "MODEL_EXECUTION_APPROVAL", "QWEN_REINDEX"])
    f = fixtures(data)
    record["candidate"] = recheck(previous, candidate, json.loads(entry.read_bytes()))
    cid = R01["workbench"]()
    record["configs"] = health(cid)
    record["registrations"] = endpoints(cid)
    snapshot = []
    record["db"] = database(f, snapshot)
    record["physical"] = stores(cid, *f[:2])
    require(record["db"] == database(f), "DATABASE_CHANGED")
    require(R01["workbench"]() == cid, "WORKBENCH_CHANGED")
    verified = {}
    record["auth"] = identity(verified, login_r01)
    if rpc:
        record["listing"] = status_rpc(cid, candidate, data, snapshot, verified,
                                       record["candidate"]["jars"])
        if record["listing"]["reader"] != "READER":
            record["missing"].append("BUSINESS_PERMISSION")
        require(record["db"] == database(f) and endpoints(cid) == record["registrations"], "RPC_DRIFT")
    if record["auth"]["user"] != "VERIFIED":
        record["missing"].append("DEV_IDENTITY")
    record["configDrift"] = [name for name, p in record["configs"].items() if not p["equal"]]
    return record


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--rpc", action="store_true")
    parser.add_argument("--login-r01", action="store_true")
    for arg in ("data", "previous", "candidate", "entry", "original", "out"):
        parser.add_argument("--" + arg, type=Path, required=True)
    options = vars(parser.parse_args())
    output = options.pop("out")
    if output.exists() or not output.parent.is_dir():
        raise SystemExit("NEW_OUTPUT_REQUIRED")
    try:
        evidence = inspect(**options)
    except (Exception, SystemExit) as error:
        # 执行故障只报告固定错误标识，避免泄露请求或响应正文。
        label = str(error)
        raise SystemExit(label if re.fullmatch("[a-zA-Z0-9_:-]{1,70}", label) else "CHECK_FAILED") from None
    with output.open("x", encoding="utf-8") as stream:
        json.dump(evidence, stream, indent=2, sort_keys=True)
    print("R01 DATA_MATCHED CANDIDATE_CONTENT_MATCHED LIVE_BLOCKED", evidence["auth"]["user"])
    raise SystemExit(2)
