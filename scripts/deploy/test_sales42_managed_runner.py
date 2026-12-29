#!/usr/bin/env python3
"""受管迁移控制流隔离探针：Docker/MySQL 响应为合成替身，不连接实际数据库。"""

import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile


ROOT = Path(__file__).resolve().parents[2]
MANIFEST = ROOT / "docker/mysql/init-manifest.tsv"
ROW = next(line for line in MANIFEST.read_text().splitlines() if line.startswith("3760\t"))
_, _, _, _, sql, sql_sha, check, check_sha = ROW.split("\t")

# 只在此子进程的 PATH 注入假命令，共享合成台账模拟跨进程断点；
# SQL 本身及校验文件仍使用同一真实受管清单条目。
FAKE_DOCKER = """#!/usr/bin/env python3
import os
import sys
import json
from pathlib import Path

if sys.argv[1] == "inspect":
    print("bk-anent-dev:mysql")
    sys.exit(0)
p = Path(os.environ["PROBE_STATE"])
s = json.loads(p.read_text())
q = sys.stdin.read()
if "table_name='retired_schema_migration'" in q:
    print(0)
elif "table_name='bk_schema_migration'" in q:
    print(int(bool(s["receipt"])))
elif "SELECT CONCAT(file_sha256" in q:
    print(s["receipt"])
elif "CREATE TABLE IF NOT EXISTS bk_auth.bk_schema_migration" in q:
    s["receipt"] = os.environ["PROBE_HASH"]
    s["record"] += 1
elif "START TRANSACTION" in q and "20261228_sales_report_authorization" in q:
    s["apply"] += 1
elif "SELECT IF(" in q and "20261228_sales_report_authorization" in q:
    s["check"] += 1
    print(s["checkResult"])
else:
    raise SystemExit("Unexpected synthetic SQL")
p.write_text(json.dumps(s))
"""

with tempfile.TemporaryDirectory(prefix="sales42-managed-runner-") as tmp:
    fixture = Path(tmp)
    for relative in (sql, check):
        (fixture / relative).parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(ROOT / relative, fixture / relative)
    (fixture / "docker/mysql/init-manifest.tsv").write_text(ROW + "\n")
    (fixture / "bin").mkdir()
    fake = fixture / "bin/docker"
    fake.write_text(FAKE_DOCKER)
    fake.chmod(0o755)
    state = fixture / "state.json"
    state.write_text(json.dumps(dict(receipt="", apply=0, check=0, record=0, checkResult=0)))
    env = dict(os.environ,
               BK_INIT_ROOT=str(fixture),
               PATH=str(fixture / "bin") + os.pathsep + os.environ["PATH"],
               PROBE_STATE=str(state),
               PROBE_HASH=sql_sha + ":" + check_sha)

    def run():
        result = subprocess.run(
            ["bash", str(ROOT / "scripts/deploy/run-init-manifest.sh"), "--mode", "upgrade",
             "--container", "fixture"],
            env=env, text=True, capture_output=True, check=False,
        )
        return result, json.loads(state.read_text())

    # 检查失败，不能提前记录已完成迁移。
    result, ledger = run()
    assert (result.returncode == 65 and ledger["apply"] == 1 and ledger["record"] == 0
            and "Schema verification failed" in result.stderr), (result, ledger)

    # 同一条重新执行直到检查成功；进程重启后应只读核验原台账。
    ledger["checkResult"] = 1
    state.write_text(json.dumps(ledger))
    result, ledger = run()
    assert result.returncode == 0 and ledger["apply"] == 2 and ledger["record"] == 1, (result, ledger)
    result, after = run()
    assert result.returncode == 0 and ledger == after and "Verified previously applied" in result.stdout, (result, after)

    # 台账摘要变化必须停止，不能覆盖或再次应用。
    ledger["receipt"] = "0" * 64 + ":" + check_sha
    state.write_text(json.dumps(ledger))
    result, after = run()
    assert (result.returncode == 65 and ledger == after
            and "Applied migration checksum changed" in result.stderr), (result, after)

print("SALES42_MANAGED_RUNNER_FAILED_CHECK_NO_RECEIPT_RETRY_SKIP_CHANGED_HASH_FAIL_CLOSED_OK")
