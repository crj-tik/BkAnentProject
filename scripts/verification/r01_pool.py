"""r01 限定的双候选私有许可联调。凭证和合成记录仅经管道传递，临时权限独立撤销。"""
from datetime import datetime, UTC
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import sys
import time
import uuid

HERE = Path(__file__).resolve().parent
C = runpy.run_path(str(HERE / "r01_compose.py"))
Q = runpy.run_path(str(HERE / "r01_qwen_callback.py"))
T, P, ROOT, docker, require = (Q[k] for k in ("T", "P", "ROOT", "docker", "require"))
h = P["fingerprint"]
MEM = "memory-service"
IP = C["IPS"][MEM]
LOCAL = P["K"]["LOCAL"]
PENDING = T["RECOVERY"].with_name("pool.json")
RUN = C["RUN"]
LOG = C["LOG"]
SERVER = C["container"](MEM)
RESUME = None
LAUNCH = r"""
set -eu
umask 077
cd /app/runtime
test "$(pwd -P)" = /app/runtime
test "$(id -u)" = 10001
echo "$2  /app/memory-service-1.0.0-SNAPSHOT.jar" | sha256sum -c - >/dev/null
stage=$(mktemp -d ./perm.XXXXXXXX)
trap 'rm -f -- "$stage/tool.jar"; rmdir "$stage" 2>/dev/null || true' EXIT
head -c "$1" > "$stage/tool.jar"
echo "$3  $stage/tool.jar" | sha256sum -c - >/dev/null
export T05_PRIVATE_PREFERENCE_POLICY="$5"
timeout 43 java -Xms24m -Xmx128m -Xss512k -XX:ActiveProcessorCount=2 -XX:MaxDirectMemorySize=64m \
  -Duser.home="$PWD/$stage" -Djava.io.tmpdir="$PWD/$stage" -Dloader.path="$PWD/$stage/tool.jar" \
  -Dloader.main="com.bkanent.memory.service.$4" -cp /app/memory-service-1.0.0-SNAPSHOT.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher "$6"
"""


def plans():
    base = T["plan"]()
    manifest = (ROOT / "docker/mysql/init-manifest.tsv").read_text(encoding="utf8")
    row, = [line.split("\t") for line in manifest.splitlines() if "\tr01-t05-region-" in line]
    sql = (ROOT / row[4]).read_bytes().replace(b"\r", b"")
    require(row[:4] == ["2870", "r01-t05-permission", "r01-t05-region-20261230-v1", "bk_memory"]
            and row[4] == "sql/migrations/20261230_r01_t05_region.sql"
            and row[5] == h(sql) == "dad509bcc7f6a0e1b4e384d2f7d3367a00e2fa52b45d591e31e7dd3c0cddce35"
            and row[6] == "docker/mysql/checks/r01-t05-sample.sql" and h(base["sample"][1]) == row[7], "REGION_PLAN")
    return [base, dict(base, sample=(sql, base["sample"][1]))]


def jar(name):
    if RESUME:
        env, inv = RESUME
        content = (env["WORK"] / inv["review"] / name / "target" / C["jar"](name)).read_bytes()
        require(h(content) == inv["jars"][name], "RESUME_JAR")
        return content
    content = (C["BASE"] / "review" / name / "target" / C["jar"](name)).read_bytes()
    require(h(content) == C["load"]("build.json")["jars"][name], "COMPOSE_JAR")
    return content


def client(cid):
    code = jar(MEM)
    addon = P["build_extension"](code, ["R01Private.java", "R01MemoryClient.java"])
    base = str(uuid.uuid4())
    def call(action):
        fixture = action in ("marketing", "region")
        data = b""
        if fixture:
            data = json.dumps(dict(run=base if action == "marketing" else str(uuid.uuid4()), base=base,
                                   time=datetime.now(UTC).isoformat(), action=action,
                                   password=P["account"](cid, MEM)[1])).encode()
        else:
            require(action in ("STRICT", "ALLOW_DEGRADED"), "POLICY")
        result = docker("exec", "-i", SERVER, "bash", "-c", LAUNCH, "r01", str(len(addon)), h(code), h(addon),
                        "R01Private" if fixture else "R01MemoryClient", "STRICT" if fixture else action, base,
                        data=addon+data, timeout=50)
        if fixture:
            if re.fullmatch(rb"ERROR_[A-Za-z0-9_]{1,90}", result):
                raise ValueError(result.decode())
            obj = json.loads(result)
            if action == "region":
                obj["base"] = base
            require(obj["message"]["contextKey"]["ownerId"] == "t05-" + base
                    and obj["projection"]["spaceId"] == Q["SPACE"]
                    and obj["projection"]["eventId"] == obj["run"]
                    and obj["block"]["key"]["dimensionId"] == ("budget" if action == "marketing" else "region"), "INPUT")
            return obj
        lines = result.decode().strip().splitlines()
        require(all(re.fullmatch(r"(RPC|REJECT|DOMAIN|RETURN) [a-zA-Z_0-9 -]{1,90}", x) for x in lines), "CLIENT_LOG")
        return lines
    return call, h(addon)


def prior(*, reserve=True):
    main = (LOG / "calls.log").read_text().splitlines()
    require(main[-1].endswith(" DONE CLOSE 166") and not (LOG / "STOP").exists(), "EXCLUSIVE")
    require([int(row.split()[2]) for row in main if " SEND " in row] == list(range(1,167)), "MAIN_CALL_COUNT")
    # 初次通道初始化中断时仅到建目标阶段。保守预扣两次固定探针，不认作具备关联回执。
    known, count = {}, 2
    for rows in [[line.split(" ",1)[1] for line in main],
                 *(p.read_text().splitlines() for p in sorted(RUN.glob("pool-*.attempt")))]:
        pending = {}
        for row in rows:
            op, *parts = row.split()
            require(op not in ("STOP", "BLOCKED"), "MODEL_STOP")
            if op == "SEND":
                require(int(parts[0]) == len(pending) + 1, "PHYSICAL_SEQUENCE")
                count += 1
                pending[parts[0]] = (parts[2], {}, parts[1])
            elif op == "VALUE":
                pending[parts[0]][1][int(parts[1])] = parts[2]
        for sha, values, typ in pending.values():
            require(values, "INCOMPLETE_CALL")
            if typ in ("PROBE_VECTOR", "PROBE_RANK", "QUERY", "RANK"):
                text = "{" + ", ".join(f"{k}={v}" for k,v in sorted(values.items())) + "}"
                require(known.setdefault(sha, text) == text, "DRIFT")
    if reserve:
        require(count + 32 <= 1300 and time.time() + 350 < C["DEADLINE"], "NO_BUDGET")
    return count, known


def normal(_ip):
    require(_ip == IP and P["admin"](C["address_plan"]()[1]) == b"1", "VERIFY_REVOKE")


def serialize(obj):
    return json.dumps(obj, sort_keys=True, separators=(",", ":")).encode()


def cleanup(target, rows, data):
    require(P["target"]() == target, "CHANGED")
    T["lock"](rows[0], IP, False, verify_accounts=normal)
    for plan, obj in reversed(list(zip(rows, data, strict=True))):
        raw = serialize(obj)
        try:
            T["sample"](plan, raw, "empty")
        except ValueError:
            T["sample"](plan, raw, "clean")
            T["sample"](plan, raw, "empty")
    require(PENDING.read_bytes() == serialize(data), "CHANGED_RECOVERY")
    PENDING.unlink()


def validate_client(lines, step, journal):
    mode, policy = step.split("_", 1)
    require(lines and re.fullmatch(r"RPC [0-9a-f-]{36} " + policy, lines[0]), "NO_REQUEST")
    trace = lines[0].split()[1]
    expected = ["RETURN " + ("0" if mode == "EMPTY" else "1")]
    if mode in ("OUTSIDE", "DOWN"):
        expected = ["REJECT DEPENDENCY_UNAVAILABLE", "DOMAIN MEMORY_UNAVAILABLE"]
    require(lines[1:] == expected, "CLIENT_RESULT")
    journal.write("CLIENT " + step + " " + trace + " " + " ".join(expected) + "\n")


def server(cid, args, raw, journal, call, rows, data, targets):
    run = data[0]["run"]
    events = [v["projection"] for v in data]
    expected = iter(["JOURNAL", "BOUND", "PARTIAL", *(mode+"_"+policy for mode in ("PARTIAL", "DOWN", "OUTSIDE")
                     for policy in ("STRICT", "ALLOW_DEGRADED")), "WITHDRAW", "EMPTY_STRICT", "EMPTY_ALLOW_DEGRADED"])
    error = None
    last = ""
    with subprocess.Popen(args, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL) as proc:
        proc.stdin.write(raw)
        proc.stdin.close()
        for chunk in proc.stdout:
            if not re.fullmatch(rb"R01 [A-Za-z0-9_ .+-]{1,250}\r?\n", chunk):
                continue
            last = chunk.decode().strip()[4:]
            journal.write(last + "\n")
            journal.flush()
            if not last.startswith("WAIT ") or error:
                continue
            step = last.split()[1]
            try:
                require(step == next(expected), "ORDER")
                if step == "JOURNAL":
                    require(journal.tell() > 0 and not any(Q["stores"](cid).values()), "JOURNAL")
                elif step == "BOUND":
                    targets.update(Q["stores"](cid))
                    require(all(targets.values()), "MISSING_TARGET")
                elif step in ("PARTIAL","WITHDRAW"):
                    require(Q["stores"](cid) == targets, "TARGET_CHANGE")
                    Q["inspect_documents"](cid, targets, events, True)
                    i = 1 if step == "PARTIAL" else 0
                    T["sample"](rows[i], serialize(data[i]), "clean")
                    T["sample"](rows[i], serialize(data[i]), "empty")
                else:
                    reply = call(step.split("_",1)[1])
                    journal.write("OBS " + " ".join(reply) + "\n")
                    validate_client(reply, step, journal)
                journal.flush()
                docker("exec", "-i", cid, "sh", "-ec", 'cd /tmp/t05-qwen-callback; set -C; cat > "$1"',
                       "step", step, data=run.encode())
            except Exception as failure:
                error = failure
                # 跳过等待，服务端检查一次性票据和返回状态后退出。
                docker("exec", cid, "sh", "-ec", 'cd /tmp/t05-qwen-callback; set -C; echo ABORT > "$1"', "step", step)
        if error:
            raise error
        require(proc.wait(timeout=8) == 0 and last == "VERIFIED" and next(expected, None) is None, "SERVER_FAILED")


def audit(lines):
    # 两个 JVM 的回执会交错，按签名请求号关联。只以服务端实际事件顺序判定许可先于外发。
    require(lines[:2] == ["INIT", "READY"] and lines[-3:] ==
            ["VERIFIED", "REVOKED CLEANED", "TEMPORARY_TARGETS_REMOVED"], "INCOMPLETE_RUN")
    clients, cases, calls, refs, indexed = {}, {}, {}, set(), set()
    approved = None
    for line in lines:
        op, *p = line.split()
        require(op not in ("ERROR","STOP","CAUSE"), "FAILED_RUN")
        if op == "APPROVED":
            approved = p[1]
        elif op == "BEGIN":
            mode, trace = p
            require(trace not in cases and str(uuid.UUID(trace)) == trace, "TRACE")
            cases[trace] = dict(mode=mode, stages={}, sends=[], callback=None)
        elif op == "CLIENT":
            mode, trace, *outcome = p
            require(trace not in clients, "REPEATED_CLIENT")
            clients[trace] = (mode, " ".join(outcome))
        elif op == "SEND":
            n, kind, sha, size, trace = p
            require(int(n) == len(calls)+1 and re.fullmatch("[a-f0-9]{64}", sha), "SEND")
            if kind == "DOCUMENT":
                require(approved and approved not in indexed and not cases, "UNAPPROVED_DOCUMENT")
                indexed.add(approved)
                approved = None
            elif kind in ("QUERY", "RANK"):
                row = cases[trace]
                if kind == "RANK":
                    require(row["mode"].startswith("PARTIAL_") and row["callback"] == [2,1], "RANK_BEFORE_GRANT")
                row["sends"].append(kind)
            else:
                require(kind in ("PROBE_VECTOR","PROBE_RANK") and not cases, "UNKNOWN_CALL")
            calls[n] = dict(kind=kind, sent=int(size), values={})
        elif op == "REPLY":
            n, code, size, elapsed, ref = p
            require(code == "200" and ref not in refs and re.fullmatch("[a-f0-9]{64}", ref)
                    and "ns" not in calls[n], "REPLY")
            refs.add(ref)
            calls[n].update(received=int(size), ns=int(elapsed))
        elif op == "VALUE":
            n, pos, value = p
            require("ns" in calls[n] and int(pos) not in calls[n]["values"], "DUPLICATE_VALUE")
            calls[n]["values"][int(pos)] = value
        elif op == "CALLBACK":
            trace, total, accepted = p
            row = cases[trace]
            require(row["sends"] == ["QUERY"] and not row["callback"], "REPEATED_GRANT")
            row["callback"] = [int(total), int(accepted)]
        elif op == "STAGE":
            trace, stage, count, elapsed = p
            require(stage not in cases[trace]["stages"], "REPEATED_STAGE")
            cases[trace]["stages"][stage] = [int(count), int(elapsed)]
        elif op in ("REJECT", "RESULT"):
            mode, trace, result = p
            row = cases[trace]
            require(row["mode"] == mode and "result" not in row and row["callback"], "UNBOUND_RESULT")
            row["result"] = [op, result]
    modes = {kind + "_" + policy for kind in ("PARTIAL","DOWN","OUTSIDE","EMPTY")
             for policy in ("STRICT","ALLOW_DEGRADED")}
    require(len(cases) == 8 and cases.keys() == clients.keys() and {r["mode"] for r in cases.values()} == modes,
            "MATRIX")
    for trace, row in cases.items():
        mode = row["mode"]
        one = mode.startswith("PARTIAL_")
        denied = mode.startswith(("DOWN_","OUTSIDE_"))
        require(row["callback"] == [2, int(not mode.startswith("EMPTY_"))]
                and row["sends"] == (["QUERY","RANK"] if one else ["QUERY"]), "PERMISSION")
        expected = "REJECT DEPENDENCY_UNAVAILABLE DOMAIN MEMORY_UNAVAILABLE" if denied else "RETURN " + str(int(one))
        require(clients[trace] == (mode, expected) and row["result"] == (
            ["REJECT","DEPENDENCY_UNAVAILABLE"] if denied else ["RESULT",str(int(one))]), "RESULT")
        if not denied:
            require(row["stages"]["FUSION"][0] == 2 and row["stages"].get("RERANK",[0])[0] == int(one), "STAGES")
    require(len(refs) == len(calls) <= 32 and len(indexed) == 2, "COVERAGE")
    totals = {}
    for call in calls.values():
        k = call["kind"]
        require(set(call["values"]) == set(range({"PROBE_VECTOR":3,"PROBE_RANK":2}.get(k,1))), "VALUES")
        entry = totals.setdefault(k, dict(count=0, sent=0, received=0, ns=0))
        entry["count"] += 1
        for field in ("sent","received","ns"):
            entry[field] += call[field]
    return dict(cases=cases, model=totals, frozen=False)


def index_audit(lines):
    requests, proofs, revoked, order = set(), {}, set(), []
    current, withdrawn = None, None
    denies, applied = [], set()
    for line in lines:
        op, *fields = line.split()
        if op == "WAIT" and fields[0] in ("PARTIAL", "WITHDRAW"):
            require(len(applied) == len(order) == 2, "INDEX_FIRST")
            withdrawn = order[1] if fields[0] == "PARTIAL" else order[0]
        elif op in ("ISSUE", "DENY"):
            req, content, target, elapsed, *code = fields
            require(str(uuid.UUID(req)) == req and req not in requests and int(elapsed) > 0
                    and re.fullmatch("[a-f0-9]{64}", content) and target in ("KEYWORD", "VECTOR"), "INDEX_ID")
            requests.add(req)
            key = content, target
            if op == "ISSUE":
                require(content == current and key not in proofs and not withdrawn and not code, "REUSED")
                proofs[key] = int(elapsed)
            else:
                require(content == withdrawn and key in proofs and key not in revoked and code == ["FORBIDDEN"], "DENIAL")
                denies.append(int(elapsed))
                revoked.add(key)
        elif op == "APPROVED":
            current = fields[1]
        elif op == "SEND" and fields[1] == "DOCUMENT":
            require((current, "VECTOR") in proofs and current not in order and not withdrawn, "EARLY_EMBEDDING")
            order.append(current)
        elif op == "INDEX":
            require(order and order[-1] == fields[0] and fields[0] not in applied
                    and (fields[0], "KEYWORD") in proofs, "MISSING_ES")
            applied.add(fields[0])
    require(len(order) == len(applied) == 2 and len(proofs) == 4 and set(proofs) == revoked, "INCOMPLETE_INDEX")
    return dict(issued=4, denied=4, rpcNs=list(proofs.values()), documents=order, denialNs=denies)


def window(review):
    global RESUME
    env = runpy.run_path(str(HERE / "r01_restart.py"))
    inv = env["inventory"](review)
    recorded = json.loads((env["RUN"] / "restart.json").read_bytes())
    require(recorded["revision"] == inv["revision"] and recorded["times"] == C["starts"](), "EPOCH")
    # 共用本轮计数。仅在房源窗口已经关闭并核清全部响应后启动，避免并行或重置预算。
    count, known = env["closed"]()
    require(count + 32 <= 60 and time.time() + 360 < env["DEADLINE"], "NO_BUDGET")
    RESUME = env, inv
    return count, known, env["RUN"], inv["revision"], env["DEADLINE"]


def run():
    rows = plans()
    target = P["target"]()
    cid, addr = target
    LOCAL["private"](PENDING.parent, directory=True)
    if os.environ.get("R01_T05_ACTION") == "recover-pool":
        LOCAL["private"](PENDING)
        cleanup(target, rows, json.loads(PENDING.read_bytes()))
        return
    require(os.environ.get("R01_T05_ACTION") == "pool" and not PENDING.exists() and not T["RECOVERY"].exists()
            and not any(Q["stores"](cid).values()), "COLLISION")
    normal(IP)
    revision = os.environ.get("R01_T05_REVIEW")
    if revision:
        count, seen, directory, candidate, deadline = window(revision)
    else:
        count, seen = prior()
        directory, candidate, deadline = RUN, C["REV"], C["DEADLINE"]
    require(docker("exec", SERVER, "getent", "hosts", "rag-workbench").decode().split() == [addr,"rag-workbench"]
            and docker("exec", cid, "getent", "hosts", MEM).decode().split() == [IP, MEM], "ROUTE")
    docker("exec", cid, "test", "!", "-e", Q["STAGE"])
    require(C["starts"]().keys() >= set(C["APPS"]), "APPS")
    call, client_sha = client(cid)
    data = [call("marketing"), call("region")]
    for plan, obj in zip(rows, data, strict=True):
        T["sample"](plan, serialize(obj), "empty")
    events = [v["projection"] for v in data]
    args, raw, hashes = Q["packet"](cid, {"projection":events}, True, pool=dict(
        jar=jar("rag-service"), deadline=deadline, prior=seen))
    require(target == P["target"]() and not any(Q["stores"](cid).values()), "TARGET")
    targets = {}
    out = directory / ("pool-" + str(time.time_ns()) + ".attempt")
    launched = False
    with out.open("x", encoding="ascii") as journal:
        LOCAL["backup"](PENDING.parent, PENDING.name, serialize(data), True)
        try:
            T["lock"](rows[0], IP, True)
            for plan,obj in zip(rows,data,strict=True):
                T["sample"](plan, serialize(obj), "seed")
            launched = True
            server(cid, args, raw, journal, call, rows, data, targets)
        finally:
            try:
                cleanup(target, rows, data)
                if not launched:
                    journal.write("NOT_LAUNCHED\n")
                journal.write("REVOKED CLEANED\n")
            finally:
                if launched and target == P["target"]():
                    try:
                        current = Q["stores"](cid)
                        if any(current.values()):
                            require(targets and current == targets, "UNVERIFIED_TARGET")
                            Q["clear_targets"](cid, targets, events)
                            journal.write("TEMPORARY_TARGETS_REMOVED\n")
                    finally:
                        Q["remove_stage"](cid, hashes["event"])
    lines = out.read_text().splitlines()
    result = audit(lines)
    if revision:
        result["index"] = index_audit(lines)
    C["R"]["record"](out.with_suffix(".json"), dict(status="BLOCKED", candidate=candidate, authorized=False,
                     client=client_sha, hashes=hashes, initialCalls=count, targets=targets, ledger="H2",
                     modelCalls=sum(x.startswith("SEND ") for x in lines), evidence=h(out.read_bytes()), audit=result))
    print("SIGNED_POOL_VERIFIED CLEANED REVOKED LIVE_BLOCKED")


if __name__ == "__main__":
    require(sys.argv[1:] == ["--managed"], "MANAGED_ONLY")
    run()
