"""仅由 r01-t05-permission 清单阶段运行。临时加锁、定向样本及回收均不改动常驻进程。"""
import datetime
import json
import os
from pathlib import Path
import re
import runpy
import uuid

P = runpy.run_path(str(Path(__file__).with_name("r01_live_services.py")))
ROOT, LIVE, require = P["ROOT"], P["LIVE"], P["require"]
RECOVERY = P["SECRETS"] / "pending.json"
CASE_NAMES = {"CURRENT", "OTHER_OWNER", "BAD_VERSION", "BAD_HASH", "EXPIRED_SCOPE", "EXPIRED_CALLER"}
STAGE = r"""
set -eu
umask 077
test "$(pwd -P)" = /tmp/t05-live-services/memory-service
echo "$2  service.jar" | sha256sum -c - >/dev/null
stage=$(mktemp -d /tmp/perm.XXXXXXXX)
trap 'rm -rf -- "$stage"' EXIT
head -c "$1" > "$stage/tool.jar"
echo "$3  $stage/tool.jar" | sha256sum -c - >/dev/null
timeout 45 java -Xmx224m -XX:ActiveProcessorCount=2 -Duser.home="$stage" -Djava.io.tmpdir="$stage" \
  -Dloader.path="$stage/tool.jar" -Dloader.main=com.bkanent.memory.service.R01Private \
  -cp service.jar org.springframework.boot.loader.launch.PropertiesLauncher
"""


def client(cid, jar_sha):
    jar = (P["BASE"] / "review/memory-service/target/memory-service-1.0.0-SNAPSHOT.jar").read_bytes()
    require(P["fingerprint"](jar) == jar_sha, "MEMORY_JAR")
    addon = P["build_extension"](jar, ["R01Private.java"])
    settings = dict(run=str(uuid.uuid4()), time=datetime.datetime.now(datetime.UTC).isoformat(),
                    password=P["account"](cid, "memory-service")[1])
    settings.update(P["compose"](["MEMORY_RAG_RPC_SECRET", "RAG_MEMORY_CANDIDATE_KEY_ID",
                                  "RAG_MEMORY_CANDIDATE_KEY_SECRET"]))

    def invoke(action):
        raw = P["docker"]("exec", "-i", "-w", P["STAGE"] + "/memory-service", cid,
                          "bash", "-c", STAGE, "verify", str(len(addon)), jar_sha, P["fingerprint"](addon),
                          data=addon + json.dumps(dict(settings, action=action)).encode())
        if re.fullmatch(rb"ERROR_[A-Za-z0-9_]{1,100}", raw):
            raise ValueError(raw.decode())
        result = json.loads(raw)
        if action in ("fixture", "marketing"):
            require(result["run"] == settings["run"], "RUN")
        else:
            require(set(result) == (CASE_NAMES if action == "present" else {"ABSENT"})
                    and all(str(uuid.UUID(v)) == v for v in result.values()), "RPC_RESULTS")
        return result
    return invoke, P["fingerprint"](addon)


def plan():
    # 执行前再校验文件字节，防止清单校验和实际使用之间发生变化。
    rows = {}
    for line in (ROOT / "docker/mysql/init-manifest.tsv").read_text(encoding="utf8").splitlines():
        if "\tr01-t05-permission\t" not in line:
            continue
        _, _, version, db, path, sha, check, check_sha = line.split("\t")
        if version == "r01-t05-region-20261230-v1":
            continue  # 仅双记录流程读取第二个维度。
        name = version.split("-")[2]
        versions = {"lock": "r01-t05-lock-20261229-v1", "sample": "r01-t05-sample-20261229-v2"}
        require(name in versions and name not in rows and db == "bk_memory"
                and version == versions[name] and path == f"sql/migrations/20261229_r01_t05_{name}.sql"
                and check == f"docker/mysql/checks/r01-t05-{name}.sql", "PLAN")
        sql, verify = [(ROOT / f).read_bytes().replace(b"\r", b"") for f in (path, check)]
        require((P["fingerprint"](sql), P["fingerprint"](verify)) == (sha, check_sha), "DIGEST")
        rows[name] = sql, verify
    require(list(rows) == ["lock", "sample"], "PHASES")
    return rows


def lock(rows, ip, enable, *, verify_accounts=None):
    sql, verify = rows["lock"]
    grant, revoke = [s for s in sql.splitlines() if not s.startswith(b"--") and s.strip()]
    host = ip.encode("ascii")
    check = verify.replace(b"{{HOST}}", host)
    if enable or P["admin"](check.replace(b"{{EXPECTED}}", b"0")) != b"1":
        P["admin"]((grant if enable else revoke).replace(b"{{HOST}}", host))
    require(P["admin"](check.replace(b"{{EXPECTED}}", b"1" if enable else b"0")) == b"1", "LOCK_PERMISSION")
    if not enable:
        (verify_accounts or P["check_accounts"])(ip)


def sample(rows, data, action):
    sql, verify = rows["sample"]
    head, actions = sql.split(b"-- SEED\n")
    seed, clean = actions.split(b"-- CLEAN\n")
    require(action in ("seed", "clean", "empty"), "SAMPLE_ACTION")
    body = {"seed": seed, "clean": clean, "empty": b""}[action]
    prefix = b"SET NAMES utf8mb4 COLLATE utf8mb4_unicode_ci; SET @expected=" + (b"1" if action == "seed" else b"0")
    packet = prefix + b", @f=CONVERT(0x" + data.hex().encode() + b" USING utf8mb4);\n" + head + body + verify
    require(P["admin"](packet).splitlines() == [b"1", b"1"], "SAMPLE_CHECK")


def recover(rows, target, data):
    # 权限撤销独立于样本回收。服务异常或原数据变化都不能让临时授权继续有效。
    require(P["target"]() == target, "TARGET_CHANGED")
    lock(rows, target[1], False)
    try:
        sample(rows, data, "empty")
    except ValueError:
        sample(rows, data, "clean")
        sample(rows, data, "empty")
    require(RECOVERY.read_bytes() == data, "RECOVERY_CHANGED")
    RECOVERY.unlink()


def exercise(rows, target, data, invoke, login):
    cid, ip = target
    local = P["K"]["LOCAL"]
    sample(rows, data, "empty")
    require(not RECOVERY.exists() and P["target"]() == target, "PENDING")
    P["check_accounts"](ip)
    local["private"](RECOVERY.parent, directory=True)
    local["backup"](RECOVERY.parent, RECOVERY.name, data, True)
    try:
        lock(rows, ip, True)
        before = invoke("absent")
        sample(rows, data, "seed")
        cases = invoke("present")
        sample(rows, data, "clean")
        after = invoke("absent")
        request_ids = [before["ABSENT"], *cases.values(), after["ABSENT"]]
        require(set(cases) == CASE_NAMES and len(set(request_ids)) == 8, "INCOMPLETE_CALLBACK")
        results = dict(callback={"before": before, "present": cases, "after": after},
                       automaticCallback=False, cleaned=True, lockRevoked=True)
        if login:
            # 先证明真实许可和回收都成功，才使用一次短期登录。无重试，不保存令牌。
            verified = {}
            try:
                require(LIVE["identity"](verified, login=True)["user"] == "VERIFIED", "AUTH")
                results["rpc"] = P["agent_read"](cid, verified)
            finally:
                verified.clear()
        return results
    finally:
        recover(rows, target, data)


def main():
    import sys
    action = os.environ.get("R01_T05_ACTION")
    require(sys.argv == [sys.argv[0], "--managed"] and action in ("private", "private-and-login", "recover", "qwen-callback"), "OPT_IN")
    rows = plan()
    target = P["target"]()
    if action == "recover":
        P["K"]["LOCAL"]["private"](RECOVERY)
        recover(rows, target, RECOVERY.read_bytes())
        print("TEMPORARY_ACCESS_REVOKED SAMPLE_ABSENT")
        return
    require(not RECOVERY.exists(), "RECOVER_FIRST")
    if action == "qwen-callback":
        probe = runpy.run_path(str(Path(__file__).with_name("r01_qwen_callback.py")))
        probe["execute"](rows, target)
        return
    out = Path(os.environ["R01_T05_REPORT"]).resolve()
    require(out.is_relative_to(ROOT / "runtime-logs") and out.parent.is_dir() and not out.exists()
            and out.suffix == ".json", "NEW_OUTPUT")
    cid, report = P["snapshot"]()
    require(cid == target[0], "WORKBENCH")
    invoke, digest = client(cid, report["services"]["memory-service"]["jar"])
    fixture = invoke("fixture")
    data = json.dumps(fixture, sort_keys=True, separators=(",", ":")).encode()
    result = exercise(rows, target, data, invoke, action == "private-and-login")
    require(P["snapshot"]() == (cid, report), "STATE_DRIFT")
    report.update(result, probe=digest, syntheticSha256=P["fingerprint"](data),
                  projectionHash=fixture["projection"]["contentHash"],
                  observedAt=datetime.datetime.now(datetime.UTC).isoformat())
    with out.open("x", encoding="utf8") as f:
        json.dump(report, f, sort_keys=True, indent=2)
    print("PRIVATE_VERIFIED CLEANED ACCESS_RESTORED", "RPC_VERIFIED" if "rpc" in result else "NO_LOGIN", "LIVE_BLOCKED")


if __name__ == "__main__":
    main()
    raise SystemExit(2)
