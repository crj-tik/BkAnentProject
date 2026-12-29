#!/usr/bin/env bash
# 4.1同一真实业务库串联签约/过户/佣金/作废/退款，签名环回RPC、经营域、受控MQ传输，仅合成数据。
set -euo pipefail
cd "$(dirname "$0")/../.."
if [ "${SALES41_REPORT_SKIP_BUILD:-0}" != 1 ]; then
    "${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl auth-service,listing-master-service,platform-operations-service -am test \
      '-Dtest=AuthorizationRepositoryTest,ListingSigningRegistrationTest#commissionTermsUseActualSameBrokerDayStoreAndFinalApprovedCorrectionOnly,BusinessAuthorizationTest' -Dsurefire.failIfNoSpecifiedTests=false
fi
work="$(mktemp -d "${TMPDIR:-/tmp}/bk-sales41-report.XXXXXXXX")"
trap 'rm -rf -- "$work"' EXIT
cp_value="$(python3 - <<'PY'
import os
from pathlib import Path
import xml.etree.ElementTree as ET
reports=[
'platform-operations-service/target/surefire-reports/TEST-com.bkanent.business.service.impl.BusinessAuthorizationTest.xml',
'auth-service/target/surefire-reports/TEST-com.bkanent.auth.authorization.AuthorizationRepositoryTest.xml',
'listing-master-service/target/surefire-reports/TEST-com.bkanent.listing.rag.ListingSigningRegistrationTest.xml']
items={}
for report in reports:
    root=ET.parse(report).getroot()
    if any(int(root.attrib.get(x,'0')) for x in ('errors','failures')):
        raise SystemExit('基础回归失败: '+report)
    value=next(x.attrib['value'] for x in root.iter('property') if x.attrib.get('name')=='java.class.path')
    for item in value.split(os.pathsep):
        if item and Path(item).exists():items[item]=True
print(os.pathsep.join(items))
PY
)"
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -encoding UTF-8 -parameters -cp "$cp_value" -d "$work" \
  scripts/verification/fixtures/sales32/*.java scripts/verification/fixtures/sales34/*.java scripts/verification/fixtures/sales35/*.java scripts/verification/fixtures/sales41/*.java
cd auth-service
DUBBO_IP_TO_BIND=::1 DUBBO_IP_TO_REGISTRY=::1 timeout 240s "${JAVA_HOME:+$JAVA_HOME/bin/}java" \
  -XX:ActiveProcessorCount=2 -Xmx1200m -cp "$work:$cp_value" com.bkanent.listing.rag.Sales41ReportingAcceptance | tee "$work/result.log"
grep -qx 'SALES41_REAL_SIGNING_TRANSFER_TWO_CONFIRMATIONS_EVENT_REPORT_VERSIONS_OK' "$work/result.log"
grep -qx 'SALES41_REAL_VOID_REFUND_ORIGINAL_MONTH_NET_HISTORY_REVOKE_EVENT_REPLAY_OK' "$work/result.log"
grep -qx 'SALES41_ACTUAL_TRANSACTION_THREE_DOMAIN_REPORT_CHAIN_OK' "$work/result.log"
