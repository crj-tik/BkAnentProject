#!/usr/bin/env bash
# 真原预约读/取消、Auth/Agent/原域 H2 组合联验；不创建业务预约，不调用外部服务。
set -euo pipefail
cd "$(dirname "$0")/../.."
if [ "${STUDIO_VIEWING_SKIP_BUILD:-0}" != 1 ]; then
  "${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl auth-service,agent-service,listing-master-service -am test \
    '-Dtest=WorkStoreMembershipHistoryTest,OrchestrationStoreTest,StudioViewingAppointmentReadTest,ListingHrAppointmentResponsibilityTest,AgentExecutionBindingMvcTest' -Dsurefire.failIfNoSpecifiedTests=false
fi
work="$(mktemp -d "${TMPDIR:-/tmp}/bk-viewing-v3.XXXXXXXX")"
trap 'rm -rf -- "$work"' EXIT
cp_value="$(python3 - <<'PY'
import os
from pathlib import Path
import xml.etree.ElementTree as ET
reports=['auth-service/target/surefire-reports/TEST-com.bkanent.auth.authorization.WorkStoreMembershipHistoryTest.xml',
         'agent-service/target/surefire-reports/TEST-com.bkanent.agent.orchestration.OrchestrationStoreTest.xml',
         'listing-master-service/target/surefire-reports/TEST-com.bkanent.listing.rpc.StudioViewingAppointmentReadTest.xml']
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
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -encoding UTF-8 -parameters -cp "$cp_value" -d "$work" \
  scripts/verification/fixtures/sales32/SalesReportAuthFixture.java scripts/verification/fixtures/viewing/StudioViewingComposedAcceptance.java
cd auth-service
timeout 120s "${JAVA_HOME:+$JAVA_HOME/bin/}java" -XX:ActiveProcessorCount=2 -Xmx1100m -cp "$work:$cp_value" com.bkanent.agent.studio.StudioViewingComposedAcceptance | tee "$work/result.log"
grep -qx 'VIEWING_V3_REAL_HTTP_READ_BOOKED_VERSION_ORIGINAL_WORK_CANCEL_RECEIPT_OTHER_KEY_REVOKE_OK' "$work/result.log"
