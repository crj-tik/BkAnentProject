"""r01 非空候选的有界计量。复用旧制品及数据，只挂载独立的进程诊断包。"""
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import sys
import tempfile
import time
import uuid
import zipfile
from datetime import datetime

HERE = Path(__file__).resolve().parent
N = runpy.run_path(str(HERE / "r01_restart.py"))
C, D, R, P, L, docker, require, h, APPS = (N[k] for k in ("C","D","R","P","L","docker","require","h","APPS"))
SRC = HERE / "live-services/physical"
ROOT = C["ROOT"]
WORK = N["WORK"].with_name("physical")
BASE = N["RUN"].with_name("physical")
DEADLINE = int(datetime.fromisoformat("2026-12-30T22:24:00+08:00").timestamp())
LISTING, RAG = "listing-master-service", "rag-service"
ASM = {"asm": "b62e84b5980729751b0458c534cf1366f727542bb8d158621335682a460f0353",
       "asm-commons": "72eee9fbafb9de8d9463f20dd584a48ceeb7e5152ad4c987bfbe17dd4811c9ae"}
STAGES = (*range(10), 11)


def digest(path):
    return h(path.read_bytes())


def compile_agent(folder, workspace=WORK):
    jars = []
    for key, sha in ASM.items():
        data = (Path.home() / ".m2/repository/org/ow2/asm" / key / "9.5" / (key + "-9.5.jar")).read_bytes()
        require(h(data) == sha, "ASM")
        target = folder / (key + ".jar")
        target.write_bytes(data)
        jars.append(str(target))
    jna = Path.home() / ".m2/repository/net/java/dev/jna/jna/5.13.0/jna-5.13.0.jar"
    require(digest(jna) == "66d4f819a062a51a1d5627bffc23fac55d1677f0e0a1feba144aabdd670a64bb", "JNA")
    (folder/"jna.jar").write_bytes(jna.read_bytes())
    with zipfile.ZipFile(jna) as archive:
        (folder/"libjnidispatch.so").write_bytes(archive.read("com/sun/jna/linux-x86-64/libjnidispatch.so"))
    jars.append(str(jna))
    workspace.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=workspace) as tmp:
        subprocess.run(["javac", "--release", "17", "-proc:none", "-encoding", "UTF-8", "-cp", os.pathsep.join(jars),
                        "-d", tmp, str(SRC/"Probe.java"), str(SRC/"MeterAgent.java"), str(SRC/"TcpMeter.java")], check=True)
        with zipfile.ZipFile(folder / "meter.jar", "x") as package:
            package.writestr(zipfile.ZipInfo("META-INF/MANIFEST.MF"), b"Manifest-Version: 1.0\r\n"
                b"Premain-Class: r01.meter.MeterAgent\r\nClass-Path: asm.jar asm-commons.jar jna.jar\r\n\r\n")
            for path in sorted(Path(tmp).rglob("*.class")):
                package.writestr(zipfile.ZipInfo(path.relative_to(tmp).as_posix()), path.read_bytes())


def files(folder):
    return {p.name: digest(p) for p in sorted(folder.iterdir()) if p.is_file()}


def scope(name):
    require(re.fullmatch("run[0-9]{2}", name), "NAME")
    return BASE / name


def unspent():
    require(digest(BASE/"window.json") == "fadc620c07d85dda5972996b85000d1cfab3cfb0ddd1b84233bad1f8d94e07f7",
            "ORIGINAL_SCOPE")
    pilot = BASE/"run05"
    log = pilot/"qwen/calls.log"
    require(digest(log) == "0867cabf3ab7b7db276d3f9a7a91f2816dc11a4b92758d149c35c2b69bce6856"
            and (pilot/"qwen/STOP").exists() and not list(pilot.glob("trace-*.json")), "PILOT")
    _, known = N["closed"]()
    calls = N["correlate"]([x.split(" ",1)[1] for x in log.read_text().splitlines()], known)
    require(len(calls) == 6 and all(x["kind"].startswith("PROBE_") for x in calls.values()), "PRIOR")
    return known


def build(root):
    require(not (BASE/"continuation.json").exists(), "ALREADY_USED")
    for name in ("events","bin","assets","qwen"):
        (root/name).mkdir(parents=True, exist_ok=False)
    compile_agent(root/"bin")
    inv = N["inventory"]("review3")
    def jar(app):
        body = (N["WORK"] / inv["review"] / app / "target" / C["jar"](app)).read_bytes()
        require(h(body) == inv["jars"][app], "JAR")
        return body
    (root/"bin/reader.jar").write_bytes(P["build_extension"](jar(LISTING), ["physical/R01MeterRead.java","R01Socket.java"]))
    (root/"assets/live.jar").write_bytes(P["build_extension"](jar(RAG), ["physical/R01MeterMain.java","R01Live.java","R01Socket.java"]))
    for name in ("events.json","routes.json","queries.json"):
        (root/"assets"/name).write_bytes((N["WORK"]/"assets"/name).read_bytes())
    count, known = N["closed"]()
    require(count == 28, "HISTORY")
    (root/"assets/prior.json").write_bytes(json.dumps(unspent(), sort_keys=True).encode())
    R["record"](root / "inputs.json", dict(jars=files(root/"bin"), assets=files(root/"assets"), source=files(SRC),
                image=inv["image"], revision=inv["revision"], seal=N["SEAL"], deadline=DEADLINE,
                compose=digest(ROOT/"docker-compose.r01-meter.yml")))


def prepare(root, *, transport_deadline=None):
    fixed = json.loads((root/"inputs.json").read_bytes())
    require(fixed["jars"] == files(root/"bin") and fixed["assets"] == files(root/"assets")
            and fixed["compose"] == digest(ROOT/"docker-compose.r01-meter.yml"), "INPUT_CHANGED")
    cid, values, cfg, old, inv = N["prepare"]("review3")
    require(inv["image"] == fixed["image"] and inv["revision"] == fixed["revision"], "VERSION")
    cfg["meter"] = root.as_posix()
    for app in APPS:
        flag = "-javaagent:/run/r01-probe/meter.jar=" + app
        if transport_deadline is not None:
            require(fixed["deadline"] == transport_deadline, "WINDOW")
            flag += " -Dr01.transport=true -Djna.boot.library.path=/run/r01-probe -Djna.nosys=true -Djna.nounpack=true"
        if app == "gateway":
            values[app]["JDK_JAVA_OPTIONS"] = flag
        else:
            values[app]["JAVA_OPTS"] = old["services"][app]["environment"]["JAVA_OPTS"] + " " + flag
    values[LISTING]["T05_READER"] = fixed["jars"]["reader.jar"]
    values[RAG].update(T05_DEADLINE=str(transport_deadline or DEADLINE), R01_METER_SCOPE=root.name,
                       T05_EXTENSION=fixed["assets"]["live.jar"], T05_PRIOR=fixed["assets"]["prior.json"])
    config = json.loads(C["compose"](values, ["config", "--format", "json"], snapshot=cfg))
    for app in APPS:
        service = config["services"][app]
        mounts = {v["target"]:v for v in service["volumes"]}
        require(service["image"] == old["services"][app]["image"] and not service.get("build")
                and mounts["/run/r01-probe"]["read_only"] and Path(mounts["/run/r01-meter"]["source"]) == root/"events"
                and all(service["environment"][k] == v for k,v in values[app].items()), "CONFIG_" + app)
        if app == RAG:
            require(Path(mounts["/run/t05-log"]["source"]) == root/"qwen"
                    and Path(mounts["/run/t05"]["source"]) == root/"assets", "OLD_RECEIPTS")
    return cid, values, cfg, config, inv


def inventory():
    ids = docker("ps","-aq","--filter","label=com.docker.compose.project="+C["PROJECT"]).decode().split()
    rows = json.loads(docker("inspect", *ids))
    result = {}
    for v in rows:
        name = v["Config"]["Labels"]["com.docker.compose.service"]
        require(name not in result, "DUPLICATE")
        result[name] = dict(id=v["Id"], image=v["Image"], started=v["State"]["StartedAt"],
                            status=v["State"]["Status"], env=C["hash_object"](v["Config"]["Env"]),
                            mounts=C["hash_object"](v["Mounts"]))
    return result


def deploy(root):
    _, values, cfg, config, inv = prepare(root)
    before = inventory()
    require(not (BASE/"continuation.json").exists() and all(before[app]["image"] == inv["image"] for app in APPS), "EPOCH")
    R["record"](root/"before.json", dict(services=before, config=C["hash_object"](config)))
    C["compose"](values, ["up","-d","--no-deps","--no-build","--pull","never",*APPS], snapshot=cfg)


def verify(root, *, transport_deadline=None):
    prepared = prepare(root, transport_deadline=transport_deadline)
    report = N["verify"]("review3", metered=prepared)
    before = json.loads((root/"before.json").read_bytes())["services"]
    now = inventory()
    require(set(now) == set(before) and all(now[k] == before[k] for k in now if k not in APPS), "INFRA")
    expected = files(root/"bin")
    for app in APPS:
        row = report["apps"][app]
        result = docker("exec", row["id"], "sh", "-ec", "cd /run/r01-probe && sha256sum *.jar *.so")
        require({v.split()[1]:v.split()[0] for v in result.decode().splitlines()} == expected, "METER_FILE")
        flags = docker("exec", row["id"], "cat", "/proc/1/cmdline").split(b"\0")
        if app != "gateway":
            require(("-javaagent:/run/r01-probe/meter.jar="+app).encode() in flags, "AGENT_FLAG")
    require(len(report["times"]) == 18, "COUNT")
    R["record"](root/"verified.json",report)


def fence(root, suffix, seconds=25):
    folder = root / "events"
    until = time.monotonic() + seconds
    while time.monotonic() < until:
        require(not list(folder.glob("*.failed")), "OBSERVER")
        if all((folder / (name + "." + suffix)).exists() for name in APPS):
            return
        time.sleep(.05)
    raise ValueError("UNACKNOWLEDGED_" + suffix)


def measured(root, label, action, *, fault=None):
    directory = root/"events"
    ident = str(uuid.uuid4())
    def signal(value, state):
        temp = directory / (ident + ".next")
        temp.write_bytes(value.encode())
        sequence = len(list(directory.glob("signal-*")))
        temp.rename(directory / ("signal-" + str(sequence)))
        fence(root, ident + "." + state)
    if fault is not None:
        require(fault in ("FIRST","ALWAYS","TIMEOUT"), "CASE")
        with (directory/(ident+".case")).open("x", encoding="ascii") as marker:
            marker.write(fault)
    signal(ident, "on")
    start = time.time_ns()
    try:
        value = action() if fault is None else action(ident)
    finally:
        end = time.time_ns()
        signal("-", "off")
        R["record"](root / ("scope-" + label + ".json"), dict(id=ident, start=start, end=end))
    return value


def counters(cid, *, initial=False):
    result = dict(at=time.time_ns())
    stats = json.loads(L["internal"](cid, "elasticsearch:9200/" + D["TARGET"] + "/_stats/search"))["_all"]["total"]["search"]
    result["es"] = {k:stats[k] for k in ("query_total","query_time_in_millis","fetch_total","fetch_time_in_millis")}
    metrics = L["internal"](cid,"milvus:9091/metrics").decode().splitlines()
    def value(name):
        rows = [x for x in metrics if x.startswith(name+"{") and 'query_type="search"' in x
                and 'collection_name="' + D["TARGET"] + '"' in x]
        require(len(rows) == 1 or initial and not rows, "MILVUS_METRIC")
        return int(float(rows[0].split()[-1])) if rows else None
    result["mv"] = {name:value("milvus_proxy_collection_sq_latency_"+name) for name in ("count","sum")}
    result["mv"]["nq"] = value("milvus_proxy_received_nq")
    # 冷启动时 Prometheus 尚无该集合的搜索序列，保留缺测，不把缺失值改作零。
    require((result["mv"]["count"] is None) == (result["mv"]["sum"] is None), "PARTIAL")
    return result


def scenario(root, *, offline=False):
    proof = json.loads((root/"verified.json").read_bytes())
    require(C["starts"]() == proof["times"] and proof["qwen"] == N["audit"](P["target"]()[0]), "EPOCH")
    require(time.time() + 900 < DEADLINE and not (BASE/"continuation.json").exists(), "WINDOW")
    model = root/"qwen"
    directory = root/"events"
    log = model/"calls.log"
    require(len(log.read_text().splitlines()) == 1 and not (model/"opened").exists()
            and not (model/"STOP").exists() and not (directory/"start").exists(), "ALREADY_STARTED")
    cid, _ = P["target"]()
    fixtures = L["fixtures"](P["BASE"] / "verified")
    source = D["EVAL"] / "dev/queries.json"
    require(digest(source) == "312fee720694157b5c63ebe7f9179ad0b691e20a41131fe3172d389e64fc7965", "DATA")
    questions = json.loads(source.read_bytes())
    known = json.loads((root/"assets/prior.json").read_bytes())
    require(known == unspent(), "PRIOR")
    counters(cid, initial=True)
    def control(cmd):
        raw = docker("exec","-i",proof["apps"][RAG]["id"],"java","-cp","/run/t05/live.jar","R01Socket",
                     data=cmd,timeout=70)
        require(raw == b"OK", "CONTROL")
    auth = {}
    issued = False
    try:
        (directory/"start").touch(exist_ok=False)
        fence(root, "armed", 60)
        require(L["identity"](auth,login=True)["user"] == "VERIFIED", "LOGIN")
        token = auth["token"]
        def keyword():
            raw = docker("exec","-i",proof["apps"][LISTING]["id"],"java","-cp","/run/r01-probe/reader.jar","R01Socket",
                         data=token.encode("ascii"),timeout=60)
            if re.fullmatch(rb"FAIL [A-Za-z_ ]{1,85}", raw):
                raise ValueError(raw.decode())
            require(re.fullmatch(rb"OK [a-f0-9-]{36} [1-9][0-9]* [1-9][0-9]*",raw), "KEYWORD")
            return raw.decode().split()
        if not offline:
            R["record"](BASE/"continuation.json",dict(name=root.name, deadline=DEADLINE, cap=60,
                        reserved=6, priorSends=6, processCap=48, started=time.time_ns()))
            issued = True
            measured(root,"probe",lambda: control(b"OPEN"))
            require(len(N["correlate"]([v.split(" ",1)[1] for v in log.read_text().splitlines()],known)) == 4, "PROBE")
        match = measured(root,"keyword",keyword)
        initial = [v.split(" ",1)[1] for v in log.read_text().splitlines()]
        require(all(x["kind"].startswith("PROBE_") for x in N["correlate"](initial, known).values()), "KEYWORD_EGRESS")
        ident = json.loads((root/"scope-keyword.json").read_bytes())["id"]
        for app in (LISTING, RAG, "auth-service"):
            count = directory / (app + "." + ident + ".count")
            require(int(count.read_text()) > 0, "EMPTY_" + app)
        R["record"](root/"keyword.json", dict(id=match[1], candidates=int(match[2]), domain=int(match[3])))
        print("KEYWORD",*match[2:],flush=True)
        if offline:
            return
        original = {}
        for iteration in range(2):
            before = counters(cid, initial=iteration == 0)
            for i in STAGES:
                request = questions[i]["request"]
                label = f"{iteration}-{i:02}"
                prior = log.read_text().splitlines()
                # 单独在 HTTP 发送前扣减实际额度，包含就绪刷新、重试。窗口不足时不再发起下一题。
                require(time.time()+50 < DEADLINE and sum(" SEND " in v for v in prior) < 48
                        and not (model/"STOP").exists(), "CAP")
                trace = measured(root,label,lambda: D["ask"](cid,request,token))
                after = counters(cid)
                rows = [x.split(" ",1)[1] for x in log.read_text().splitlines()[len(prior):]]
                R["record"](root/("trace-"+label+".json"),dict(index=i, iteration=iteration, trace=trace,
                            before=before, after=after, dispatch=rows, seal=N["SEAL"], formal=False))
                calls = N["correlate"](rows,known)
                D["truth"](trace,request,fixtures)
                sequence = (trace["retrieval"]["candidates"], trace["matches"], trace["context"])
                require(original.setdefault(i,sequence) == sequence, "ORDER_DRIFT")
                print("ROW",label,len(trace["matches"]),len(calls),flush=True)
                before = after
            require(proof["qwen"] == N["audit"](cid), "WATERMARK")
    finally:
        auth.clear()
        (model/"STOP").touch(exist_ok=True)
        try:
            if issued:
                control(b"CLOSE")
        finally:
            (directory/"finish").touch(exist_ok=True)
            fence(root, "done", 60)
    require(C["starts"]() == proof["times"], "INSTANCE")


def closed_config(root):
    cid, values, cfg, old, inv = N["prepare"]("review3")
    folder = root / "restored"
    require((folder/"STOP").is_file(), "CLOSED")
    cfg["closed_log"] = folder.as_posix()
    config = json.loads(C["compose"](values, ["config","--format","json"], snapshot=cfg))
    mounts = {x["target"]:x for x in config["services"][RAG]["volumes"]}
    require(Path(mounts["/run/t05-log"]["source"]) == folder and all(config["services"][app]["image"]
            == old["services"][app]["image"] for app in APPS), "OLD_LOG")
    return cid, values, cfg, config, inv


def restore(root):
    # 先保存实际运行身份，移除计量扩展及临时套接字。启动日志不能追加到历史封存目录。
    require((root/"qwen/STOP").exists() and all((root/"events"/(a+".done")).exists() for a in APPS), "ACTIVE")
    before = inventory()
    proof = json.loads((root/"verified.json").read_bytes())
    require(proof["times"] == C["starts"]() and proof["qwen"] == N["audit"](P["target"]()[0]), "DRIFT")
    require(all(before[name]["id"] == proof["apps"][name]["id"] for name in APPS), "INSTANCE")
    folder = root/"restored"
    folder.mkdir()
    (folder/"STOP").touch(exist_ok=False)
    _, values, cfg, config, _ = closed_config(root)
    R["record"](root/"completed.json", dict(before=before, target=C["hash_object"](config), raw=files(root/"events")))
    C["compose"](values, ["up","-d","--no-deps","--no-build","--pull","never",*APPS], snapshot=cfg)


def restored(root):
    report = N["verify"]("review3", metered=closed_config(root))
    before = json.loads((root/"completed.json").read_bytes())["before"]
    now = inventory()
    require(now.keys() == before.keys() and all(before[k] == now[k] for k in before if k not in APPS), "INFRA")
    old = json.loads((root/"verified.json").read_bytes())
    for app in APPS:
        info, = json.loads(docker("inspect", now[app]["id"]))
        require(now[app]["image"] == before[app]["image"] and report["apps"][app]["jar"] == old["apps"][app]["jar"]
                and not any(v["Destination"].startswith("/run/r01-") for v in info["Mounts"])
                and not any("-javaagent:" in v for v in info["Config"]["Env"]), "METER_STILL_ATTACHED")
    require(report["qwen"] == old["qwen"] and report["matrix"] == old["matrix"] and len(report["times"]) == 18
            and len((root/"restored/calls.log").read_text().splitlines()) == 1, "RESTORE")
    R["record"](root/"restored.json",report)


if __name__ == "__main__":
    action, name = sys.argv[1:]
    {"build":build, "deploy":deploy, "verify":verify, "scenario":scenario, "restore":restore, "restored":restored,
     "keyword":lambda root: scenario(root, offline=True)}[action](scope(name))
    print(action, "OK LIVE_BLOCKED")
