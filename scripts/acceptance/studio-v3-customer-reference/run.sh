#!/usr/bin/env bash
set -euo pipefail;umask 077
HERE="$(cd "$(dirname "$0")" && pwd)"
BUILD="$("$HERE/prepare.sh" "$@")"
# 只删除本次 mktemp 创建的私有冻结产物，ready/evidence 所在目录由调用者管理。
cleanup(){ python3 - "$BUILD" <<'PY'
from pathlib import Path
import os,shutil,sys,tempfile
p=Path(sys.argv[1]).absolute();base=Path(os.environ.get("TMPDIR",tempfile.gettempdir())).resolve()
if not p.is_symlink() and p.parent.resolve()==base and p.name.startswith('bk-v3-customer-reference-freeze.') and p.is_dir() and not p.stat().st_mode&0o077:shutil.rmtree(p)
PY
}
trap cleanup EXIT
CP="$(cat "$BUILD/classpath")"
BB="$(python3 - "$BUILD/classpath" <<'PY'
from pathlib import Path
import os,sys
print(next(s for s in Path(sys.argv[1]).read_text().split(os.pathsep) if '/byte-buddy-agent/' in s and s.endswith('.jar')))
PY
)"
OUT="${BK_V3_HTTP_FIXTURE_DIR:-$(mktemp -d "${TMPDIR:-/tmp}/bk-v3-customer-reference-http.XXXXXXXX")}";OUT="$(cd "$OUT" && pwd)"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
printf '本轮 ready 文件：%s/ready.json\n' "$OUT"
cd "$BUILD/worktree/agent-service"
"$JAVA" -Xmx384m -XX:ActiveProcessorCount=2 -javaagent:"$BB" -Dmaven.multiModuleProjectDirectory="$BUILD/worktree" -cp "$BUILD/classes:$CP" com.bkanent.agent.studio.NativeCustomerReferenceMain "$OUT" "$BUILD/worktree"
