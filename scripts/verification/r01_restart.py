"""r01 千问带数据重启。受核定的只读负例快照，禁止建库、装载或补偿。"""
import json
import runpy
import struct
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
C = runpy.run_path(str(HERE / "r01_compose.py"))
D = runpy.run_path(str(HERE / "r01_live_probe.py"))
R, P, L, h, docker, require = (C[k] for k in ("R", "P", "LIVE", "digest", "docker", "require"))
ROOT = C["ROOT"]
WORK = C["ASSETS"].parent.with_name("qwen-restart")
RUN = C["RUN"].with_name("qwen-restart")
LOG = C["LOG"].parent.with_name("qwen-restart") / "qwen"
DEADLINE = int(datetime.fromisoformat("2026-12-30T18:00:00+08:00").timestamp())
SEAL = "30d68720052c783d91b7db6b15ca2521cbde9874c8185adf1a7c897578aa0d0d"
APPS = (*C["APPS"], "gateway")
RAG = "rag-service"


def audit(cid):
    sql = (ROOT / "rag-service/src/main/resources/t05-snapshot.sql").read_bytes()
    expected = (C["LOG"] / "calls.log").read_bytes()
    require(h(expected) == "e75c137b0d6359a07e8fe2d12c897ec5992d87b88562b982795418aef67eccb3", "HISTORY")
    vectors = {v[2]: v[-1] for v in (line.split() for line in expected.decode().splitlines())
               if v[1] == "INDEX" and v[3] == "APPLIED" and v[4] == "1"}
    raw = P["admin"](b"USE bk_rag_t05_qwen;" + sql + b";").decode().splitlines()
    require(len(raw) == 260 and len(vectors) == 120, "SIZE")
    mv = json.loads(L["internal"](cid, "milvus:19530/v2/vectordb/entities/query", dict(
        collectionName=D["TARGET"], filter="", limit=121, consistencyLevel="Strong", outputFields=["metadata", "embedding"])))
    observed = {json.loads(row["metadata"])["documentId"]: h(struct.pack(">2560f", *row["embedding"])) for row in mv["data"]}
    require(len(observed) == len(mv["data"]) == 110 and all(vectors[k] == v for k, v in observed.items()), "VECTORS")
    lag = {r["documentId"]: vectors[r["documentId"]] for r in L["fixtures"](P["BASE"] / "verified")[1]
           if r["state"] in ("STALE", "LAG")}
    seal = h(("".join(raw) + "".join(k + "=" + lag[k] + "\n" for k in sorted(lag))).encode())
    require(seal == SEAL and len(lag) == 10, "SEAL")
    return dict(seal=seal, watermark=D["watermark"](cid), vectors=observed)


def build(review):
    require(review.isalnum() and review.startswith("review"), "NAME")
    src = WORK / review
    rev = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT).decode().strip()
    require(not subprocess.check_output(["git", "status", "--porcelain"], cwd=ROOT), "DIRTY")
    inv = L["TOOLS"]["inventory"](src)
    require(inv == json.loads((src / "inventory.json").read_bytes()) and not inv["authorized"], "INPUT")
    for path, sha in inv["adapters"].items():
        require(h((ROOT / path).read_bytes().replace(b"\r\n", b"\n")) ==
                h((src / path).read_bytes().replace(b"\r\n", b"\n")), "DRIFT_" + path)
    require(not docker("image", "ls", "--quiet", "--filter", "reference=bk-rag-live:" + rev).strip(), "EXISTS")
    gw = (src / "gateway/target" / C["jar"]("gateway")).read_bytes()
    result = C["package"](src, inv, rev)
    result.update(review=review, gateway=h(gw), seal=SEAL)
    R["record"](RUN / (review + ".json"), result)


def inventory(review):
    require(review.isalnum() and review.startswith("review"), "NAME")
    result = json.loads((RUN / (review + ".json")).read_bytes())
    image, = json.loads(docker("image", "inspect", "bk-rag-live:" + result["revision"]))
    require(image["Id"] == result["image"] and image["Config"]["Labels"]["com.bkanent.rag.source"] == result["source"]
            and result["seal"] == SEAL and result["review"] == review, "IMAGE_DRIFT")
    return result


def prepare(review):
    inv = inventory(review)
    src = WORK / review
    cid, values, _ = C["prepare"](qwen=True)
    require(audit(cid)["watermark"] == json.loads((RUN / "pre-restart.json").read_bytes())["watermark"], "WATERMARK")
    code = (src / RAG / "target" / C["jar"](RAG)).read_bytes()
    require(h(code) == inv["jars"][RAG], "JAR")
    addon = P["build_extension"](code, ["R01Live.java", "R01Resume.java", "R01Socket.java"])
    pool = runpy.run_path(str(HERE / "r01_pool.py"))
    _, seen = pool["prior"](reserve=False)
    prior = json.dumps(seen, sort_keys=True).encode()
    files = {p.name: p.read_bytes() for p in C["ASSETS"].glob("*.json")} | {"prior.json": prior, "live.jar": addon}
    assets = WORK / "assets"
    LOG.mkdir(parents=True, exist_ok=True)
    assets.mkdir(exist_ok=True)
    for name, data in files.items():
        if not (assets / name).exists():
            with (assets / name).open("xb") as out:
                out.write(data)
    require({p.name: p.read_bytes() for p in assets.iterdir()} == files, "ASSETS_CHANGED")
    values[RAG].update(RAG_QWEN_LEDGER_MODE="t05-snapshot", T05_LEDGER_SEAL=SEAL,
                       T05_EXTENSION=h(addon), T05_PRIOR=h(prior), T05_DEADLINE=str(DEADLINE),
                       RAG_INDEX_WORKER_ENABLED="false", SPRING_PROFILES_ACTIVE="distributed,t05-live-candidate")
    values["gateway"] = dict(GATEWAY_SHA=inv["gateway"])
    require(h((src / "gateway/target" / C["jar"]("gateway")).read_bytes()) == inv["gateway"], "GATEWAY")
    cfg = dict(revision=inv["revision"], review=src.as_posix())
    config = json.loads(C["compose"](values, ["config", "--format", "json"], snapshot=cfg))
    require(config["name"] == C["PROJECT"], "PROJECT")
    for name in APPS:
        service = config["services"][name]
        require(service["image"] == "bk-rag-live:" + inv["revision"] and not service.get("build")
                and all(service["environment"][k] == v for k, v in values[name].items()), "SERVICE_" + name)
    return cid, values, cfg, config, inv


def verify(review):
    cid, _, _, config, inv = prepare(review)
    rows = json.loads(docker("inspect", *(C["container"](name) for name in APPS)))
    apps = {name: C["runtime"](name, row, config["services"][name]["environment"], inv, revision=inv["revision"],
                              gateway_sha=inv["gateway"]) for name, row in zip(APPS, rows, strict=True)}
    result = C["check_registered"](cid, apps, inv["revision"])
    address = rows[-1]["NetworkSettings"]["Networks"][C["PROJECT"] + "_bk"]["IPAddress"]
    require(P["registration"](cid, "gateway") == [(address, 5010, True)]
            and docker("exec", cid, "getent", "hosts", "gateway").decode().split() == [address, "gateway"], "GW_ROUTE")
    url = P["NACOS"] + "providers:com.bkanent.common.rpc.RagIndexAuthorizationRpcService::"
    provider, = json.loads(L["internal"](cid, url))["hosts"]
    require(provider["ip"] == C["IPS"]["memory-service"] and provider["port"] == 20891 and provider["healthy"]
            and provider["enabled"] and provider["metadata"]["serialization"] == "fastjson2ctor", "INDEX_RPC")
    result.update(indexProvider=provider["ip"], qwen=audit(cid), times=C["starts"]())
    require((" READY " + SEAL) in (LOG / "calls.log").read_text(), "RAG_NOT_READY")
    return result


def deploy(review):
    cid, values, cfg, config, inv = prepare(review)
    prior = json.loads(docker("inspect", *(C["container"](name) for name in APPS)))
    for item, name in zip(prior, APPS, strict=True):
        labels = item["Config"]["Labels"]
        require(labels["com.docker.compose.project"] == C["PROJECT"] and labels["com.docker.compose.service"] == name
                and item["Image"] in (C["load"]("build.json")["image"], inv["image"]), "UNEXPECTED_SERVICE")
    R["record"](RUN / f"deploy-{time.time_ns()}.json", dict(revision=inv["revision"], before=C["starts"](),
                old=[dict(image=v["Image"], id=v["Id"], config=C["hash_object"](v["Config"])) for v in prior],
                config=C["hash_object"](config), seal=SEAL))
    C["compose"](values, ["up", "-d", "--no-deps", "--no-build", "--pull", "never", *APPS], snapshot=cfg)


if __name__ == "__main__":
    action, review = sys.argv[1:]
    if action == "verify":
        R["record"](RUN / f"verified-{time.time_ns()}.json", verify(review))
    else:
        {"build": build, "prepare": prepare, "deploy": deploy}[action](review)
    print(action, "OK LIVE_BLOCKED")
