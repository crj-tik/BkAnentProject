#!/usr/bin/env bash
# 独立合成验收：真实签入、Auth角色/单操作签名、原Work持久层和平台原复盘HTTP/领域。无目标部署、无真实外部Listing或客户数据。
set -euo pipefail
cd "$(dirname "$0")/../.."
if [ "${REVIEW_SCOPED_SKIP_BUILD:-0}" != 1 ]; then
  "${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl auth-service,agent-service,platform-operations-service -am test \
    '-Dtest=WorkStoreMembershipHistoryTest,OrchestrationStoreTest,ReviewApplicationServiceTest,StudioExceptionHandlerTest,AgentExecutionBindingMvcTest,StudioRepositoryProxyHttpTest,BusinessAuthorizationTest' -Dsurefire.failIfNoSpecifiedTests=false
fi
work="$(mktemp -d "${TMPDIR:-/tmp}/bk-review-scoped.XXXXXXXX")"
trap 'rm -rf -- "$work"' EXIT
cp_value="$(python3 - <<'PY'
import os
from pathlib import Path
import xml.etree.ElementTree as ET
reports=['auth-service/target/surefire-reports/TEST-com.bkanent.auth.authorization.WorkStoreMembershipHistoryTest.xml',
         'agent-service/target/surefire-reports/TEST-com.bkanent.agent.orchestration.OrchestrationStoreTest.xml',
         'platform-operations-service/target/surefire-reports/TEST-com.bkanent.businessreview.service.ReviewApplicationServiceTest.xml']
paths={}
for path in reports:
    root=ET.parse(path).getroot()
    if any(int(root.attrib.get(n,'0')) for n in ('errors','failures')):
        raise SystemExit('基础回归未通过: '+path)
    val=next(x.attrib['value'] for x in root.iter('property') if x.attrib.get('name')=='java.class.path')
    for item in val.split(os.pathsep):
        if item and Path(item).exists(): paths[item]=True
print(os.pathsep.join(paths))
PY
)"
if [ -n "${REVIEW_SCOPED_CLASSPATH_PREFIX:-}" ]; then cp_value="$REVIEW_SCOPED_CLASSPATH_PREFIX:$cp_value"; fi
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -encoding UTF-8 -parameters -cp "$cp_value" -d "$work" \
  scripts/verification/fixtures/sales32/SalesReportAuthFixture.java scripts/verification/fixtures/reviewdelegation/ReviewScopedComposedAcceptance.java scripts/verification/fixtures/reviewdelegation/ReviewScopedLoopbackGateway.java
cd auth-service
if [ -n "${REVIEW_SCOPED_BROWSER_SCRIPT:-}" ]; then
  # 同一 shell / 回环 namespace 内启动真实桥与浏览器；从原子 ready 获取合成令牌，不回显凭据。
  ready="${REVIEW_SCOPED_READY:-$work/review-ready.json}"
  case "$ready" in /*) ;; *) echo "ready 必须是绝对路径" >&2; exit 2;; esac
  if [ -e "$ready" ]; then echo "为本次合成验证使用新 ready 路径" >&2; exit 2; fi
  timeout 560s "${JAVA_HOME:+$JAVA_HOME/bin/}java" -Dreview.scoped.v3=true "-Dreview.scoped.ready=$ready" -XX:ActiveProcessorCount=2 -Xmx1100m "-Dreview.scoped.output=${REVIEW_SCOPED_OUTPUT:-target/review-scoped-loopback}" -cp "$work:$cp_value" com.bkanent.agent.studio.ReviewScopedComposedAcceptance > "$work/bridge.log" 2>&1 &
  bridge_pid=$!
  trap 'kill "$bridge_pid" 2>/dev/null || true; wait "$bridge_pid" 2>/dev/null || true; rm -rf -- "$work"' EXIT
  for _ in $(seq 1 150); do
    if [ -s "$ready" ]; then break; fi
    if ! kill -0 "$bridge_pid" 2>/dev/null; then cat "$work/bridge.log" >&2; exit 1; fi
    sleep 0.2
  done
  if [ ! -s "$ready" ]; then cat "$work/bridge.log" >&2; exit 1; fi
  REVIEW_SCOPED_READY="$ready" node "$REVIEW_SCOPED_BROWSER_SCRIPT" "$ready"
  exit
elif [ -n "${REVIEW_SCOPED_READY:-}" ]; then
  timeout 560s "${JAVA_HOME:+$JAVA_HOME/bin/}java" -Dreview.scoped.v3=true "-Dreview.scoped.ready=$REVIEW_SCOPED_READY" -XX:ActiveProcessorCount=2 -Xmx1100m "-Dreview.scoped.output=${REVIEW_SCOPED_OUTPUT:-target/review-scoped-loopback}" -cp "$work:$cp_value" com.bkanent.agent.studio.ReviewScopedComposedAcceptance
  exit
fi
timeout 100s "${JAVA_HOME:+$JAVA_HOME/bin/}java" "-Dreview.scoped.v3=${REVIEW_SCOPED_V3:-false}" -XX:ActiveProcessorCount=2 -Xmx1400m "-Dreview.scoped.output=${REVIEW_SCOPED_OUTPUT:-target/review-scoped-composed}" -cp "$work:$cp_value" \
  com.bkanent.agent.studio.ReviewScopedComposedAcceptance | tee "$work/result.log"
grep -qx 'REVIEW_SCOPE31_ISOLATED_SHARED_WORKBENCH_DIALOGUE_DOMAIN_REAL_AUTH_AND_STUDIO_OK' "$work/result.log"
if [ "${REVIEW_SCOPED_V3:-false}" = true ]; then
  grep -qx 'REVIEW_V3_ACTUAL_CONVERSATION_INGRESS_BOUND_RUN_PRIVATE_SELECTION_OK' "$work/result.log"
  grep -qx 'REVIEW_V3_SELECTED_REAL_CONFIRMATION_NO_PREPARE_SUCCESS_OR_CROSS_ACTOR_LEAK_OK' "$work/result.log"
fi
