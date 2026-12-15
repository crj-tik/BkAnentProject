#!/usr/bin/env bash
# 从固定旧源码衍生独立只读兼容包，不写分支、不改原发布、不读取部署配置。
set -euo pipefail
base=decd95759fc440807716d710626f7c105e17155a
root="$(git rev-parse --show-toplevel)"
requested="${1:?用法：$0 <独立空输出目录> [Maven 参数...]}"
shift
mkdir -p "$requested"
out="$(realpath "$requested")"
[[ -z "$(ls -A -- "$out")" ]] || { echo '兼容包必须输出到独立空目录' >&2; exit 64; }
w="$(mktemp -d)"
trap 'rm -rf -- "$w"' EXIT
git -C "$root" archive "$base" | tar -x -C "$w"
python3 - "$w" <<'PY'
from pathlib import Path
import sys
root = Path(sys.argv[1]) / "agent-service/src/main/java/com/bkanent/agent/service"
for filename, method in (("SupervisorAsyncTaskService", "reconcilePendingLocalTasks"),
                         ("SupervisorAsyncWorkflowService", "reconcilePendingWorkflows")):
    path = root / (filename + ".java")
    s = path.read_text()
    marker = f"    public void {method}() {{\n        long now = System.currentTimeMillis();"
    guard = f"""    public void {method}() {{
        // 复用旧调度开关：明确关闭异步时，只读回退不做启动复位写入。
        if (!distributedAgentProperties.getAsyncRuntime().isEnabled()) {{
            return;
        }}
        long now = System.currentTimeMillis();"""
    if s.count(marker) != 1:
        raise SystemExit(f"固定旧源码不匹配: {filename}")
    path.write_text(s.replace(marker, guard))
PY
mvn="${MAVEN_BIN:-mvn}"
(cd "$w"; "$mvn" -B -ntp "$@" -pl agent-service -am -DskipTests package)
file="decd957-readonly-compat-agent.jar"
cp -- "$w/agent-service/target/agent-service-1.0.0-SNAPSHOT.jar" "$out/$file"
(
    cd "$out"
    sha256sum "$file" > sha256.txt
    printf 'source=%s\nkind=isolated-readonly-compat-not-original\nstartup-guards=SupervisorAsyncTaskService,SupervisorAsyncWorkflowService\nrequired-async-runtime=false\n' "$base" > provenance.txt
)
printf 'PACKAGED_HISTORICAL_AGENT_COMPAT_BUILT %s\n' "$base"
