"""仅运行固定营销私有偏好样本。常驻 RAG 的配置、原索引和持久账本不参与切换。"""
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import time
import yaml

HERE = Path(__file__).resolve().parent
T = runpy.run_path(str(HERE / "r01_private.py"))
P = T["P"]
ROOT, require, LIVE, docker = P["ROOT"], P["require"], P["LIVE"], P["docker"]
SPACE = "memory.v2.preference-history.marketing.marketing-agent"
DEST = "rag_qwen37_b64_2560_v1_" + P["fingerprint"](SPACE.encode())
PROBE = ROOT / "runtime-logs/diagnostics/2026-12-27/qwen-t05-03/probe.log"
PAIR = runpy.run_path(str(HERE / "t05_live_plan.py"))["PAIR"]
STAGE = "/tmp/t05-qwen-callback"
RUN = r"""
set -eu
umask 077
mkdir "$1"
cd "$1"
test "$(pwd -P)" = /tmp/t05-qwen-callback
test "$(stat -c '%a:%u' .)" = "700:1000"
shift
for asset in service.jar h2.jar dev.jar live.yml schema.sql event.json; do
  head -c "$1" > "$asset"
  echo "$2  $asset" | sha256sum -c - >/dev/null
  shift 2
done
while IFS= read -r -d '' entry; do export "$entry"; done
timeout 150 java -Xms64m -Xmx448m -XX:ActiveProcessorCount=2 -XX:MaxDirectMemorySize=160m \
  -Duser.home="$PWD" -Djava.io.tmpdir="$PWD" -Dspring.main.banner-mode=off \
  -Dcom.bkanent.common.rpc.RagCandidateAuthorizationRpcService='dubbo://127.0.0.1:20891?serialization=fastjson2ctor&prefer.serialization=fastjson2ctor' \
  -Dloader.path=dev.jar,h2.jar -Dloader.main=verify.R01Candidate -cp service.jar org.springframework.boot.loader.launch.PropertiesLauncher
"""


def schema():
    # 复用当前受管建表定义，账本只在此 JVM 的内存数据源中存在。
    manifest = (ROOT / "docker/mysql/init-manifest.tsv").read_text(encoding="utf8")
    sql = (ROOT / "sql/migrations/20261012_rag_control.sql").read_bytes().replace(b"\r", b"")
    require("20261012_rag_control.sql\t" + P["fingerprint"](sql) in manifest, "DDL")
    parts = []
    for table in ("rag_document_state", "rag_index_event"):
        start = sql.index(b"CREATE TABLE IF NOT EXISTS " + table.encode())
        parts.append(sql[start:sql.index(b" ENGINE=InnoDB", start)] + b";")
    parts[0] = parts[0].replace(b"    PRIMARY KEY", b"    listing_binding_sha256 CHAR(64), listing_vector_sha256 CHAR(64), PRIMARY KEY")
    return b"\n".join(parts)


def configuration():
    template = yaml.safe_load((ROOT / "nacos/rag-service.yaml").read_text(encoding="utf8"))
    spring, rag = template["spring"], template["rag"]
    spring["application"] = {"name": "rag-service"}
    spring["cloud"] = {"nacos": {"config": {"enabled": False, "import-check": {"enabled": False}},
                                 "discovery": {"enabled": False}}}
    spring["datasource"] = {"driver-class-name": "org.h2.Driver", "username": "sa", "password": "",
                            "url": "jdbc:h2:mem:callback;MODE=MySQL;DB_CLOSE_DELAY=-1;INIT=RUNSCRIPT FROM 'schema.sql'"}
    # 私有进程无注册、无监听、无定时写任务，唯一远程引用直达本机 Memory。
    template["dubbo"] = {"application": {"name": "rag-service", "qos-enable": False},
                         "registry": {"address": "N/A", "check": False},
                         "consumer": {"check": False, "init": False, "retries": 0, "timeout": 5000, "protocol": "dubbo"},
                         "provider": {"export": False}, "protocol": {"name": "dubbo", "port": -1,
                         "prefer-serialization": "fastjson2ctor,fastjson2", "parameters": {"serialization": "fastjson2ctor"}}}
    rag["http"]["allowed-hosts"] = ["elasticsearch", "cn-beijing.maas.qianwenaiapi.com"]
    rag["http"]["internal-networks"].pop("[host.docker.internal]", None)
    require(not rag["index"]["worker"]["enabled"] and len(rag["spaces"]) == 33, "SPACES")
    template["logging"] = {"level": {"root": "WARN"}}
    return yaml.safe_dump(template, allow_unicode=True).encode()


def packet(cid, data, live, *, pool=None):
    if pool is None:
        jar = (P["BASE"] / "review/rag-service/target/rag-service-1.0.0-SNAPSHOT.jar").read_bytes()
        require(P["fingerprint"](jar) == P["artifacts"]()["jars"]["rag-service"], "JAR")
    else:
        jar = pool["jar"]
    h2 = (Path.home() / ".m2/repository/com/h2database/h2/2.3.232/h2-2.3.232.jar").read_bytes()
    require(P["fingerprint"](h2) == "8dae62d22db8982c3dcb3826edb9c727c5d302063a67eef7d63d82de401f07d3", "H2")
    files = ["R01Candidate.java"] + (["R01Pool.java", "R01Live.java"] if pool else [])
    addon = P["build_extension"](jar, files)
    props = configuration()
    contents = [jar, h2, addon, props, schema(), json.dumps(data["projection"], ensure_ascii=False).encode()]
    hashes = [P["fingerprint"](v) for v in contents]
    require(P["fingerprint"](PROBE.read_bytes()) == "f1fa45ebf23a113b92583ad75481f90062e0fa66d0871c599fd999e640ad0f82", "PROOF")
    proof, = re.findall(PAIR + r"\.[a-f0-9]{64}\.[a-f0-9]{64}", PROBE.read_text(encoding="utf8"))
    env = P["compose"](["MEMORY_RAG_RPC_SECRET", "RAG_MEMORY_CANDIDATE_KEY_ID", "RAG_MEMORY_CANDIDATE_KEY_SECRET",
                        "RAG_AUTH_RPC_SECRET", "AUTH_RAG_RPC_RESPONSE_SECRET", "AUTH_RAG_RPC_RESPONSE_KEY_ID",
                        "AGENT_RAG_RPC_SECRET", "LISTING_RAG_RPC_SECRET"])
    env.update(EXPECTED_TARGET=DEST, RAG_MODEL_PROVIDER="qwen", RAG_QWEN_EMBEDDING_PROFILE="base64-2560",
               RAG_QWEN_VERIFIED_PAIR=proof, RAG_QWEN_LEDGER_MODE="fresh", LIVE_CALLBACK="1" if live else "0",
               RAG_QWEN_API_KEY=P["compose"](["RAG_QWEN_API_KEY"])["RAG_QWEN_API_KEY"] if live else "offline-placeholder")
    launch = RUN
    if pool:
        env.update(T05_DEADLINE=str(pool["deadline"]), T05_PRIOR=json.dumps(pool["prior"]))
        launch = (RUN.replace("127.0.0.1:20891", "memory-service:20891")
                  .replace("-Dloader.path=dev.jar,h2.jar", "-Dcom.bkanent.common.rpc.RagIndexAuthorizationRpcService="
                           "'dubbo://memory-service:20891?serialization=fastjson2ctor&prefer.serialization=fastjson2ctor' "
                           "-Dloader.path=dev.jar,h2.jar")
                  .replace("verify.R01Candidate", "verify.R01Pool").replace("timeout 150", "timeout 340"))
    require(all("\0" not in value for value in env.values()), "INVALID_SETTING")
    raw = b"".join(contents) + b"".join((k + "=" + v).encode() + b"\0" for k, v in env.items())
    args = ["docker", "exec", "-i", cid, "bash", "-c", launch, "r01", STAGE]
    for asset, digest in zip(contents, hashes, strict=True):
        args.extend([str(len(asset)), digest])
    return args, raw, dict(zip(("jar", "h2", "addon", "config", "schema", "event"), hashes, strict=True))


def remove_stage(cid, digest):
    docker("exec", cid, "sh", "-ec", """
cd /tmp/t05-qwen-callback
test "$(pwd -P)" = /tmp/t05-qwen-callback
test "$(stat -c '%a:%u' .)" = "700:1000"
echo "$1  event.json" | sha256sum -c - >/dev/null
cd /tmp
rm -rf -- /tmp/t05-qwen-callback
""", "verify", digest)


def fixture(cid):
    invoke, _ = T["client"](cid, P["artifacts"]()["jars"]["memory-service"])
    data = invoke("marketing")
    require(data["projection"]["spaceId"] == SPACE and data["projection"]["eventId"] == data["run"], "SCOPE")
    return data


def dry_run():
    cid, _ = P["target"]()
    data = fixture(cid)
    T["sample"](T["plan"](), json.dumps(data).encode(), "empty")
    args, raw, hashes = packet(cid, data, False)
    result = subprocess.run(args, input=raw, capture_output=True, timeout=190)
    output = [s for s in result.stdout.decode("utf8", "ignore").splitlines() if s.startswith("R01 ")]
    print(output)
    remove_stage(cid, hashes["event"])
    require(result.returncode == 0 and output == ["R01 READY"], "DRY_BOOT")
    print("CANDIDATE_BOOT_VERIFIED NO_MODEL NO_WRITE")


if __name__ == "__main__":
    dry_run()


def stores(cid):
    records = json.loads(LIVE["internal"](cid, "elasticsearch:9200/_cat/indices?format=json&h=index,uuid"))
    es = [r["uuid"] for r in records if r["index"] == DEST]
    collections = json.loads(LIVE["internal"](cid, "milvus:19530/v2/vectordb/collections/list", {}))
    require(len(es) <= 1 and collections["code"] == 0, "TARGETS")
    collection = None
    if DEST in collections["data"]:
        row = milvus(cid, "collections/describe", {})
        require(row["collectionName"] == DEST and not row["aliases"], "COLLECTION_ID")
        collection = str(row["collectionID"])
    return {"es": es[0] if es else None, "milvus": collection}


def milvus(cid, operation, params):
    result = json.loads(LIVE["internal"](cid, "milvus:19530/v2/vectordb/" + operation,
                                         dict(params, collectionName=DEST)))
    require(result["code"] == 0, "MILVUS_RESPONSE")
    return result.get("data")


def verify_metadata(metadata, event):
    if isinstance(metadata, str):
        metadata = json.loads(metadata)
    require(metadata["documentId"] == event["documentId"] and metadata["contentHash"] == event["contentHash"]
            and int(metadata["projectionVersion"]) == event["revision"], "FOREIGN_DOCUMENT")


def inspect_documents(cid, targets, event, complete):
    # 清理前必须检查两个实际存储中的身份和基数，拒绝删除来源不明的任何数据。
    events = event if isinstance(event, list) else [event]
    expected = {e["documentId"]: e for e in events}
    require(1 <= len(expected) == len(events) <= 2, "TARGET_SIZE")
    counts = {}
    if targets["es"]:
        result = json.loads(LIVE["internal"](cid, "elasticsearch:9200/" + DEST + "/_search?size=2&track_total_hits=true"))
        hits = result["hits"]["hits"]
        require(not result["timed_out"] and not result["_shards"]["failed"]
                and result["hits"]["total"] == {"relation": "eq", "value": len(hits)}
                and len(hits) <= len(expected), "ES_SCOPE")
        require(len({hit["_id"] for hit in hits}) == len(hits), "ES_ID")
        for hit in hits:
            require(hit["_id"] in expected, "ES_ID")
            verify_metadata(hit["_source"]["metadata"], expected[hit["_id"]])
        counts["es"] = len(hits)
    if targets["milvus"]:
        hits = milvus(cid, "entities/query", dict(filter="", limit=len(expected)+1, consistencyLevel="Strong",
                                                   outputFields=["doc_id", "metadata"]))
        require(isinstance(hits, list) and len(hits) <= len(expected), "MILVUS_SCOPE")
        seen = set()
        for hit in hits:
            meta = hit["metadata"]
            key = (json.loads(meta) if isinstance(meta, str) else meta)["documentId"]
            require(key in expected and key not in seen, "MILVUS_ID")
            seen.add(key)
            verify_metadata(meta, expected[key])
        counts["milvus"] = len(hits)
    if complete:
        require(counts == {"es": len(expected), "milvus": len(expected)}, "PHYSICAL_ROWS")
    return counts


def clear_targets(cid, targets, event):
    require(stores(cid) == targets, "TARGET_CHANGED")
    inspect_documents(cid, targets, event, False)
    if targets["milvus"]:
        milvus(cid, "collections/drop", {})
    if targets["es"]:
        require(stores(cid) == dict(targets, milvus=None), "INDEX_CHANGED")
        result = docker("exec", cid, "curl", "-q", "--noproxy", "*", "-fsS", "--max-time", "12",
                        "-X", "DELETE", "http://elasticsearch:9200/" + DEST)
        require(json.loads(result)["acknowledged"] is True, "INDEX_CLEANUP")
    require(not any(stores(cid).values()), "TARGET_CLEANUP")


def run_java(args, raw, journal, on_clean):
    # 原始进程输出不得落盘。只保存受限状态、摘要、计数和请求标识。
    lines = []
    with subprocess.Popen(args, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL) as proc:
        proc.stdin.write(raw)
        proc.stdin.close()
        for chunk in proc.stdout:
            if not re.fullmatch(rb"R01 [A-Za-z0-9_ .-]{1,220}\r?\n", chunk):
                continue
            line = chunk.decode().strip()[4:]
            if line.split()[0] not in ("READY", "SEND", "REPLY", "INDEX", "VECTOR", "CALLBACK", "RESULT",
                                       "WAIT_CLEAN", "VERIFIED", "ERROR", "FAILED", "CAUSE"):
                continue
            lines.append(line)
            journal.write(line + "\n")
            journal.flush()
            if line == "WAIT_CLEAN":
                on_clean()
        require(proc.wait(timeout=10) == 0, "CANDIDATE_FAILED")
    return lines


def validate(lines, event):
    require(lines and lines[-1] == "VERIFIED" and sum(x == "WAIT_CLEAN" for x in lines) == 1, "INCOMPLETE")
    rows = [x.split() for x in lines]
    for kind in ("SEND", "REPLY"):
        require([r[1] for r in rows if r[0] == kind] == ["PROBE_VECTOR", "PROBE_RANK", "DOCUMENT"], "MODEL_COUNT")
    require(all(r[2] == "200" for r in rows if r[0] == "REPLY"), "MODEL_STATUS")
    results = [r for r in rows if r[0] == "RESULT"]
    require([(r[1], r[3:]) for r in results] == [("CURRENT", ["1", "1", "1"]), ("OTHER", ["0", "-1", "0"]),
            ("WITHDRAWN", ["1", "0", "0"])] and len({r[2] for r in results}) == 3, "OUTCOME")
    require([r[1:] for r in rows if r[0] == "CALLBACK"] == [
            [results[0][2], "1", event["contentHash"]], [results[2][2], "0", event["contentHash"]]], "CALLBACK_ID")
    # 初次召回、跨主体、撤回后复核须按真实时间顺序串联，不能拼接多轮记录。
    require([r[0] for r in rows] == ["READY", "SEND", "REPLY", "SEND", "REPLY", "SEND", "REPLY",
            "INDEX", "VECTOR", "CALLBACK", "RESULT", "RESULT", "WAIT_CLEAN", "CALLBACK", "RESULT", "VERIFIED"],
            "SEQUENCE")
    require(lines[7] == "INDEX APPLIED null null" and re.fullmatch(r"VECTOR [a-f0-9]{64}", lines[8]), "DUAL_APPLY")
    require(all(re.fullmatch(r"[a-f0-9]{64}", r[-1]) for r in rows if r[0] in ("SEND", "REPLY")), "MODEL_TRACE")


def execute(rows, target):
    out = Path(os.environ["R01_T05_REPORT"]).resolve()
    require(out.is_relative_to(ROOT / "runtime-logs") and out.parent.is_dir() and out.suffix == ".json"
            and not out.exists(), "OUTPUT")
    cid, ip = target
    before = P["snapshot"]()
    require(before[0] == cid and not any(stores(cid).values()), "OCCUPIED")
    data = fixture(cid)
    event = data["projection"]
    packet_data = json.dumps(data, sort_keys=True).encode()
    args, raw, hashes = packet(cid, data, True)
    restricted = P["K"]["LOCAL"]
    restricted["private"](T["RECOVERY"].parent, directory=True)
    T["sample"](rows, packet_data, "empty")
    require(P["target"]() == target and not T["RECOVERY"].exists() and not any(stores(cid).values()), "COLLISION")
    docker("exec", cid, "test", "!", "-e", STAGE)
    targets, counts = {}, {}
    started = time.monotonic()

    def remove_memory():
        targets.update(stores(cid))
        counts.update(inspect_documents(cid, targets, event, True))
        T["sample"](rows, packet_data, "clean")
        T["sample"](rows, packet_data, "empty")
        docker("exec", "-i", cid, "sh", "-ec", "cd /tmp/t05-qwen-callback; set -C; cat > cleaned",
               data=data["run"].encode())

    with out.with_suffix(".attempt").open("x", encoding="ascii") as journal:
        restricted["backup"](T["RECOVERY"].parent, T["RECOVERY"].name, packet_data, True)
        launched = False
        try:
            T["lock"](rows, ip, True)
            T["sample"](rows, packet_data, "seed")
            launched = True
            lines = run_java(args, raw, journal, remove_memory)
            validate(lines, event)
        finally:
            try:
                T["recover"](rows, target, packet_data)
            finally:
                if launched and P["target"]() == target:
                    try:
                        # 仅清理此前不存在且本次进程明确进入创建步骤的目标。
                        observed = stores(cid)
                        if any(observed.values()):
                            require("READY" in out.with_suffix(".attempt").read_text(encoding="ascii").splitlines(),
                                    "CREATION_NOT_CONFIRMED")
                            if not targets:
                                # 突然中断时没有登记过物理身份，两个目标均须能回读本轮唯一文档才可移除。
                                inspect_documents(cid, observed, event, True)
                            clear_targets(cid, targets or observed, event)
                    finally:
                        remove_stage(cid, hashes["event"])
    require(before == P["snapshot"](), "PROTECTED_DRIFT")
    with out.open("x", encoding="utf8") as report:
        json.dump(dict(status="BLOCKED", authorized=False, automaticCallback=True, candidate=before[1]["candidate"],
                       evidence=lines, target=DEST, observed=counts, digests=hashes, hash=event["contentHash"],
                       elapsedSeconds=round(time.monotonic() - started, 2), temporaryLedger="H2", cleanup=True,
                       existingUnchanged=True), report, sort_keys=True, indent=2)
    print("AUTOMATIC_CALLBACK_VERIFIED CLEANED LIVE_BLOCKED")
