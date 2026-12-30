#!/usr/bin/env bash
# 真实际带看/反馈本人原入口、Auth/Agent/Customer/Listing H2组合联验。
set -euo pipefail
cd "$(dirname "$0")/../.."
if [ "${STUDIO_VIEWING_HUMAN_SKIP_BUILD:-0}" != 1 ]; then
  "${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl auth-service,agent-service,listing-master-service,customer-service -am test \
    '-Dtest=WorkStoreMembershipHistoryTest,OrchestrationStoreTest,StudioViewingAppointmentReadTest,CustomerActualViewingTest,CustomerTemporaryActualViewingTest' -Dsurefire.failIfNoSpecifiedTests=false
fi
work="$(mktemp -d "${TMPDIR:-/tmp}/bk-viewing-human-v3.XXXXXXXX")"
trap 'rm -rf -- "$work"' EXIT
cp_value="$(python3 - <<'PY'
import os
from pathlib import Path
import xml.etree.ElementTree as ET
reports=['auth-service/target/surefire-reports/TEST-com.bkanent.auth.authorization.WorkStoreMembershipHistoryTest.xml',
         'agent-service/target/surefire-reports/TEST-com.bkanent.agent.orchestration.OrchestrationStoreTest.xml',
         'listing-master-service/target/surefire-reports/TEST-com.bkanent.listing.rpc.StudioViewingAppointmentReadTest.xml',
         'customer-service/target/surefire-reports/TEST-com.bkanent.customer.service.CustomerActualViewingTest.xml']
paths={}
for path in reports:
    root=ET.parse(path).getroot()
    if any(int(root.attrib.get(n,'0')) for n in ('errors','failures')):
        raise SystemExit('专项回归未通过: '+path)
    for item in next(x.attrib['value'] for x in root.iter('property') if x.attrib.get('name')=='java.class.path').split(os.pathsep):
        if item and Path(item).exists(): paths[item]=True
print(os.pathsep.join(paths))
PY
)"
if [ -n "${STUDIO_VIEWING_CLASSPATH_PREFIX:-}" ]; then cp_value="$STUDIO_VIEWING_CLASSPATH_PREFIX:$cp_value"; fi
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -encoding UTF-8 -parameters -cp "$cp_value" -d "$work" \
  scripts/verification/fixtures/sales32/SalesReportAuthFixture.java scripts/verification/fixtures/viewing/StudioViewingComposedAcceptance.java \
  scripts/verification/fixtures/viewing/StudioViewingHumanComposedAcceptance.java scripts/verification/fixtures/viewing/StudioViewingBrowserGateway.java
# Mockito 显式预加载可复用实际 Maven 依赖，兼容禁用动态 JVM attach 的隔离环境。
byte_buddy_agent="$(python3 - "$cp_value" <<'PY2'
import os,sys
print(next((p for p in sys.argv[1].split(os.pathsep) if '/byte-buddy-agent/' in p and p.endswith('.jar')), ''))
PY2
)"
java_opts=()
if [ -n "$byte_buddy_agent" ]; then java_opts+=("-javaagent:$byte_buddy_agent"); fi
cd auth-service
if [ -n "${STUDIO_VIEWING_BROWSER_SCRIPT:-}" ]; then
  ready="${STUDIO_VIEWING_READY:-$work/viewing-ready.json}"
  case "$ready" in /*) ;; *) echo "ready 必须是绝对路径" >&2; exit 2;; esac
  if [ -e "$ready" ]; then echo "为本次合成验证使用新 ready 路径" >&2; exit 2; fi
  timeout 560s "${JAVA_HOME:+$JAVA_HOME/bin/}java" "${java_opts[@]}" "-Dviewing.human.ready=$ready" -XX:ActiveProcessorCount=2 -Xmx1100m -cp "$work:$cp_value" com.bkanent.agent.studio.StudioViewingHumanComposedAcceptance > "$work/bridge.log" 2>&1 &
  pid=$!
  trap 'kill "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; rm -rf -- "$work"' EXIT
  for _ in $(seq 1 300); do
    if [ -s "$ready" ]; then break; fi
    if ! kill -0 "$pid" 2>/dev/null; then cat "$work/bridge.log" >&2; exit 1; fi
    sleep 0.2
  done
  if [ ! -s "$ready" ]; then cat "$work/bridge.log" >&2; exit 1; fi
  STUDIO_VIEWING_READY="$ready" node "$STUDIO_VIEWING_BROWSER_SCRIPT" "$ready"
  exit
fi
timeout 120s "${JAVA_HOME:+$JAVA_HOME/bin/}java" "${java_opts[@]}" -XX:ActiveProcessorCount=2 -Xmx1100m -cp "$work:$cp_value" com.bkanent.agent.studio.StudioViewingHumanComposedAcceptance | tee "$work/result.log"
grep -qx 'VIEWING_HUMAN_V3_REAL_HTTP_REGISTRATION_AND_FEEDBACK_BOTH_SOURCES_REAL_LISTING_TIME_AUTH_SAME_KEY_NO_FAKE_COMPLETION_OK' "$work/result.log"
