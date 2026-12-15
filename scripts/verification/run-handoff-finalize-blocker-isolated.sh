#!/usr/bin/env bash
# 两个独立 JVM 分持临时私钥，私有目录只交换公钥与签名信封；不注册业务进程。
set -euo pipefail
cd "$(dirname "$0")/../.."
umask 077
work="$(mktemp -d)"
agent_pid=
marketing_pid=
cleanup() {
    if [[ -n "$agent_pid" ]]; then kill "$agent_pid" 2>/dev/null || true; fi
    if [[ -n "$marketing_pid" ]]; then kill "$marketing_pid" 2>/dev/null || true; fi
    rm -rf -- "$work"
}
trap cleanup EXIT
mkdir "$work/bridge" "$work/agent"
# 分开构建目录，避免测试与 SDK 的生成文件相互覆盖。
tar --exclude='./.git' --exclude='./.work' --exclude='./runtime-logs' --exclude='*/target' -cf - . \
    | tar -xf - -C "$work/agent"
export BK_FINALIZE_BLOCKER_TEST_BRIDGE="$work/bridge"
maven="${MAVEN_BIN:-mvn}"
"$maven" -B -ntp "$@" -f "$work/agent/pom.xml" -pl agent-service -am \
    -Dsurefire.failIfNoSpecifiedTests=false \
    -Dtest='SupervisedDraftRecoveryHandoffEvidenceTest#isolatedAgentVerifiesFinalizeBlockerAcrossProcesses' \
    test >"$work/agent.log" 2>&1 &
agent_pid=$!
"$maven" -B -ntp "$@" -pl marketing-content-service -am \
    -Dsurefire.failIfNoSpecifiedTests=false \
    -Dtest='MarketingHandoffMaterialCutTest#isolatedMarketingVerifiesFinalizeBlockerAcrossProcesses' \
    test >"$work/marketing.log" 2>&1 &
marketing_pid=$!
status=0
wait "$marketing_pid" || status=$?
marketing_pid=
if (( status != 0 )); then kill "$agent_pid" 2>/dev/null || true; fi
wait "$agent_pid" || status=1
agent_pid=
if (( status != 0 )); then
    cat "$work/agent.log" "$work/marketing.log"
    exit "$status"
fi
grep -F HANDOFF_FINALIZE_AGENT_CROSS_PROCESS_SOURCE_OK "$work/agent.log"
grep -F HANDOFF_FINALIZE_MARKETING_CROSS_PROCESS_INCOMPLETE_OK "$work/marketing.log"
