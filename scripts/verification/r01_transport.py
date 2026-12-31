"""r01 有界传输与重试诊断。只允许已核验开发题、独立关键词探针和两请求短测。"""
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime
import json
from pathlib import Path
import re
import runpy
import sys
import threading
import time

A = runpy.run_path(str(Path(__file__).with_name("r01_meter_audit.py")))
F, N, C, D, P, L, APPS, require, h = (A[k] for k in ("F","N","C","D","P","L","APPS","require","h"))
docker, digest, files, inventory = (F[k] for k in ("docker","digest","files","inventory"))
record = F["R"]["record"]
BASE = F["BASE"].parents[1]/"2026-12-31/transport"
WORK = F["WORK"].parents[1]/"2026-12-31/transport"
OLD = F["BASE"]/"run06"
DEADLINE = int(datetime.fromisoformat("2026-12-31T11:34:00+08:00").timestamp())
CAP = 48
RAG, LISTING = F["RAG"], F["LISTING"]


def read(path):
    return json.loads(path.read_bytes())


def folder(name):
    require(re.fullmatch(r"run[0-9]{2}", name), "NAME")
    return BASE/name


def history():
    # 原样重算已关闭的记录，避免重新探测时把上轮不同的向量或评分当成首次结果。
    result = A["evidence"](OLD)
    require(A["public_report"](OLD, result) == read(A["REFERENCE"])
            and A["request_table"](result["requests"]) == A["TABLE"].read_text(encoding="utf-8"), "PREVIOUS")
    known = F["unspent"]()
    calls = N["correlate"]([s.split(" ",1)[1] for s in (OLD/"qwen/calls.log").read_text().splitlines()],known)
    require(len(calls) == 46 and (OLD/"qwen/STOP").is_file(), "HISTORY")
    return known


def check_window():
    require(time.time()+900 < DEADLINE and not (BASE/"opened.json").exists(), "CLOSED")


def build(root):
    check_window()
    prior = history()
    for name in ("events","bin","assets","qwen"):
        (root/name).mkdir(parents=True, exist_ok=False)
    F["compile_agent"](root/"bin",WORK)
    inv = N["inventory"]("review3")
    for app, output, types in ((LISTING,"bin/reader.jar",["physical/R01MeterRead.java","R01Socket.java"]),
                               (RAG,"assets/live.jar",["physical/R01MeterMain.java","R01Live.java","R01Socket.java"])):
        jar = N["WORK"]/inv["review"]/app/"target"/C["jar"](app)
        require(digest(jar) == inv["jars"][app], "JAR")
        (root/output).write_bytes(P["build_extension"](jar.read_bytes(), types))
    for name in ("events.json","routes.json","queries.json"):
        (root/"assets"/name).write_bytes((OLD/"assets"/name).read_bytes())
    (root/"assets/prior.json").write_bytes(json.dumps(prior,sort_keys=True).encode())
    record(root/"inputs.json", dict(jars=files(root/"bin"), assets=files(root/"assets"), source=files(F["SRC"]),
           image=inv["image"],revision=inv["revision"],seal=N["SEAL"],deadline=DEADLINE,
           compose=digest(F["ROOT"]/"docker-compose.r01-meter.yml")))


def deploy(root):
    check_window()
    _,values,cfg,config,inv = F["prepare"](root,transport_deadline=DEADLINE)
    before = inventory()
    require(all(before[k]["image"] == inv["image"] for k in APPS), "IMAGE")
    require(not (root/"before.json").exists() and not (root/"qwen/opened").exists(), "DEPLOYED")
    record(root/"before.json",dict(services=before,config=C["hash_object"](config)))
    C["compose"](values,["up","-d","--no-deps","--no-build","--pull","never",*APPS],snapshot=cfg)


def verify(root):
    check_window()
    F["verify"](root,transport_deadline=DEADLINE)
    proof = read(root/"verified.json")
    old = read(OLD/"restored.json")
    require(proof["matrix"] == old["matrix"] and proof["qwen"] == old["qwen"]
            and proof["config"] == old["config"] and all(proof["apps"][k]["jar"] == old["apps"][k]["jar"]
            for k in APPS), "CANDIDATE")


def arm(root):
    check_window()
    proof = read(root/"verified.json")
    require(C["starts"]() == proof["times"] and read(OLD/"restored.json")["qwen"] == proof["qwen"], "EPOCH")
    directory = root/"events"
    (directory/"start").touch(exist_ok=False)
    F["fence"](root,"armed",60)
    # 就绪阶段须先在全部 JVM 测试内核计量，任何失败均不能开启模型。
    F["measured"](root,"idle",lambda: time.sleep(.12))
    ident = read(root/"scope-idle.json")["id"]
    for app in APPS:
        for side in ("before","after"):
            require((directory/f"{app}.{ident}.{side}").is_file(), "NO_TCP")
    require(len((root/"qwen/calls.log").read_text().splitlines()) == 1, "STARTUP_SEND")


GROUPS = (("cold",(0,)), *((f"s{i:02}",(i,)) for i in F["STAGES"]),
          ("pair1",(0,1)), ("pair2",(2,3)), ("recovery",(0,)))
CASES = ("baseline","FIRST","ALWAYS","TIMEOUT","healthy")


def scenario(root):
    check_window()
    proof = read(root/"verified.json")
    cid = P["target"]()[0]
    require(proof["times"] == C["starts"]() and N["audit"](cid) == proof["qwen"] == read(OLD/"restored.json")["qwen"],
            "IDENTITY")
    log, directory = root/"qwen/calls.log",root/"events"
    known = history()
    require(read(root/"assets/prior.json") == known and len(log.read_text().splitlines()) == 1
            and (root/"scope-idle.json").exists() and not list(directory.glob("*.failed"))
            and not (root/"qwen/opened").exists() and not (root/"qwen/STOP").exists(), "SEALED")
    source = D["EVAL"]/"dev/queries.json"
    require(digest(source) == "312fee720694157b5c63ebe7f9179ad0b691e20a41131fe3172d389e64fc7965", "QUESTIONS")
    questions = read(source)
    truth = L["fixtures"](P["BASE"]/"verified")

    def send(action):
        raw = docker("exec","-i",proof["apps"][RAG]["id"],"java","-cp","/run/t05/live.jar","R01Socket",
                     data=action,timeout=80)
        require(raw == b"OK","CONTROL")

    def measure(label, action, fault=None):
        prior = log.read_text().splitlines()
        require(time.time()+60 < DEADLINE and sum(" SEND " in v for v in prior) <= CAP-4
                and not list(directory.glob("*.failed")), "BOUND")
        before = F["counters"](cid,initial=label not in {k for k,_ in GROUPS[1:]})
        value = F["measured"](root,label,action,fault=fault)
        after = F["counters"](cid,initial=label not in {k for k,_ in GROUPS})
        lines = [v.split(" ",1)[1] for v in log.read_text().splitlines()[len(prior):]]
        record(root/f"trace-{label}.json",dict(formal=False,value=value,before=before,after=after,dispatch=lines))
        calls = N["correlate"](lines,known)
        print("WINDOW",label,"HTTP",len(calls),"ES",after["es"]["query_total"]-before["es"]["query_total"],
              "MV",A["delta"](before["mv"]["count"],after["mv"]["count"]),flush=True)
        if label == "probe" or label in CASES:
            require(all(c["kind"].startswith("PROBE_") for c in calls.values()),"KEYWORD_EGRESS")
        return value

    auth = {}
    claimed = False
    try:
        require(L["identity"](auth,login=True)["user"] == "VERIFIED","LOGIN")
        def keyword(ident=None):
            packet = auth["token"] + ("\n"+ident if ident else "")
            value = docker("exec","-i",proof["apps"][LISTING]["id"],"java","-cp","/run/r01-probe/reader.jar",
                           "R01Socket",data=packet.encode("ascii"),timeout=60)
            require(re.fullmatch(rb"(OK [0-9a-f-]{36} [1-9][0-9]* [1-9][0-9]*|FAIL [A-Za-z_ ]{1,90})",value),"SOCKET")
            return value.decode("ascii")
        # 启用标记先于首笔派发。窗口中断也不得重置或再次开启。
        record(BASE/"opened.json",dict(run=root.name,opened=time.time_ns(),deadline=DEADLINE,cap=CAP,parallel=2))
        claimed = True
        measure("probe",lambda: send(b"OPEN"))
        require(sum(" SEND " in v for v in log.read_text().splitlines()) == 4,"PROBE")
        for mode in CASES:
            result = measure(mode,keyword,mode if mode in ("FIRST","ALWAYS","TIMEOUT") else None)
            print(mode,result.split()[0],result.split()[1:] if result.startswith("FAIL") else result.split()[2:],flush=True)
            if mode in ("ALWAYS","TIMEOUT"):
                require(result.startswith("FAIL "), "FAULT_NOT_CLOSED")
            else:
                require(result.startswith("OK ") and result.endswith(" 80 80"), "DOMAIN")

        for label,indices in GROUPS:
            def run(indices=indices):
                gate = threading.Barrier(len(indices),timeout=5)
                def ask(i):
                    gate.wait()
                    return D["ask"](cid,questions[i]["request"],auth["token"])
                with ThreadPoolExecutor(max_workers=len(indices)) as pool:
                    return list(pool.map(ask,indices))
            traces = measure(label,run)
            for i,trace in zip(indices,traces,strict=True):
                D["truth"](trace,questions[i]["request"],truth)
                previous = read(OLD/f"trace-0-{i:02}.json")["trace"]
                require(trace["retrieval"]["candidates"] == previous["retrieval"]["candidates"]
                        and trace["matches"] == previous["matches"] and trace["context"] == previous["context"], "DRIFT")
            if label in ("s11","pair2","recovery"):
                require(N["audit"](cid) == proof["qwen"],"WATERMARK")
    finally:
        auth.clear()
        (root/"qwen/STOP").touch(exist_ok=True)
        try:
            if claimed:
                send(b"CLOSE")
        finally:
            (directory/"finish").touch(exist_ok=True)
            F["fence"](root,"done",90)
    require(C["starts"]() == proof["times"], "EPOCH")


def main():
    action, name = sys.argv[1:]
    {"build":build, "deploy":deploy, "verify":verify, "arm":arm, "scenario":scenario,
     "restore":F["restore"], "restored":F["restored"]}[action](folder(name))
    print(action,"OK LIVE_BLOCKED")


if __name__ == "__main__":
    main()
