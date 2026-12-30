"""把已核对的五条有序提示送到候选 Listing 门面，故障仅作用于测试 JVM 的只读连接和新会话。"""
import json
from pathlib import Path
import re
import runpy
import time

D = runpy.run_path(str(Path(__file__).with_name("r01_live_probe.py")))
U = runpy.run_path(str(Path(__file__).with_name("r01_pool.py")))
C, P, L, R, RUN, LOG, docker, require, h = (D[k] for k in ("C","P","L","R","RUN","LOG","docker","require","digest"))
SERVICE = "listing-master-service"
LAUNCH = r"""
set -eu
umask 077
cd /app/runtime
test "$(pwd -P)" = /app/runtime
test "$(id -u)" = 10001
echo "$2  /app/listing-master-service-1.0.0-SNAPSHOT.jar" | sha256sum -c - >/dev/null
stage=$(mktemp -d ./domain.XXXXXXXX)
trap 'rm -f -- "$stage/tool.jar"; rmdir "$stage" 2>/dev/null || true' EXIT
head -c "$1" > "$stage/tool.jar"
echo "$3  $stage/tool.jar" | sha256sum -c - >/dev/null
timeout 65 java -Xms24m -Xmx96m -Xss512k -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2 \
  -XX:MaxDirectMemorySize=32m -Duser.home="$PWD/$stage" -Djava.io.tmpdir="$PWD/$stage" \
  -Dloader.path="$PWD/$stage/tool.jar" -Dloader.main=com.bkanent.listing.rag.R01Readback \
  -cp /app/listing-master-service-1.0.0-SNAPSHOT.jar org.springframework.boot.loader.launch.PropertiesLauncher
"""


def verify(lines):
    require(lines and lines[-1] == "VERIFIED", "CANDIDATE_FAILED")
    observations = [line.split() for line in lines if line.startswith("RESULT ")]
    require([row[1:4] for row in observations] == [
        ["REFILL", "MATCH_5", "3"], ["SQL_DOWN", "DEPENDENCY_UNAVAILABLE", "2"],
        ["REVOKE", "AUTHENTICATION_FAILED", "2"]], "INCOMPLETE")
    require([len(x) for x in observations] == [6,5,5]
            and len({item for row in observations for item in row[4:]}) == 4, "DUPLICATE_CALL")


def run():
    cid, _ = P["target"]()
    observed = C["load"]("build.json")
    host, = json.loads(docker("inspect", C["container"](SERVICE)))
    require(host["Image"] == observed["image"] and host["State"]["Health"]["Status"] == "healthy"
            and host["NetworkSettings"]["Networks"][C["PROJECT"]+"_bk"]["IPAddress"] == C["IPS"][SERVICE], "HOST")
    require(P["admin"](C["address_plan"]()[1]) == b"1", "GRANTS")
    fixtures = L["fixtures"](P["BASE"] / "verified")
    questions = json.loads((D["EVAL"] / "dev/queries.json").read_bytes())
    prior = D["summary"]()
    raw, = [p.read_bytes() for p in RUN.glob("domain-0-*.json") if json.loads(p.read_bytes())["trace"]["success"]]
    row = json.loads(raw)
    request = questions[0]["request"]
    D["truth"](row["trace"], request, fixtures)
    before = D["watermark"](cid)
    require(row["ledger"] == before["ledger"] and h(raw) in prior["raw"].values(), "STATE")
    code = U["jar"](SERVICE)
    addon = P["build_extension"](code, ["R01Readback.java"])
    auth = {}
    try:
        require(L["identity"](auth, login=True)["user"] == "VERIFIED", "LOGIN")
        packet = dict(auth, query=request["query"], retrieval=row["trace"]["retrieval"])
        reply = docker("exec", "-i", host["Id"], "bash", "-c", LAUNCH, "r01", str(len(addon)), h(code), h(addon),
                       data=addon+json.dumps(packet, ensure_ascii=False).encode(), timeout=70)
    finally:
        auth.clear()
    lines = reply.decode().splitlines()
    require(all(re.fullmatch(r"(RESULT|REJECT|ERROR|VERIFIED)[a-zA-Z0-9 _-]{0,160}", line) for line in lines), "LOG")
    require(prior["calls"] == h((LOG/"calls.log").read_bytes()) and D["watermark"](cid) == before, "STORAGE")
    R["record"](RUN / f"readback-{time.time_ns()}.json", dict(authorized=False, source=h(raw), artifact=h(code),
                addon=h(addon), ledger=before["ledger"], modelCalls=0, retrieval="RECORDED_HINTS", results=lines))
    print("\n".join(lines))
    verify(lines)


if __name__ == "__main__":
    run()
