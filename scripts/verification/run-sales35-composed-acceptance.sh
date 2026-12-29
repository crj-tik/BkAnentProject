#!/usr/bin/env bash
# 真实环回 Auth Dubbo、Listing签名HTTP/短票/过户/退款与事务H2。复用3.4合成夹具；不接真实MySQL/Broker、支付或财务服务。
set -euo pipefail
cd "$(dirname "$0")/../.."
if [ "${SALES35_SKIP_BUILD:-0}" != 1 ]; then
    "${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl auth-service,listing-master-service -am test \
      '-Dtest=AuthorizationRepositoryTest,ListingSigningRegistrationTest#commissionTermsUseActualSameBrokerDayStoreAndFinalApprovedCorrectionOnly' -Dsurefire.failIfNoSpecifiedTests=false
fi
work="$(mktemp -d "${TMPDIR:-/tmp}/bk-sales35-composed.XXXXXXXX")"
trap 'rm -rf -- "$work"' EXIT
cp_value="$(python3 - <<'PY'
import os
from pathlib import Path
import xml.etree.ElementTree as ET
reports=['auth-service/target/surefire-reports/TEST-com.bkanent.auth.authorization.AuthorizationRepositoryTest.xml',
'listing-master-service/target/surefire-reports/TEST-com.bkanent.listing.rag.ListingSigningRegistrationTest.xml']
items={}
for report in reports:
    root=ET.parse(report).getroot()
    if any(int(root.attrib.get(x,'0')) for x in ('errors','failures')):
        raise SystemExit('基础回归失败: '+report)
    value=next(x.attrib['value'] for x in root.iter('property') if x.attrib.get('name')=='java.class.path')
    for item in value.split(os.pathsep):
        if item and Path(item).exists(): items[item]=True
print(os.pathsep.join(items))
PY
)"
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -encoding UTF-8 -parameters -cp "$cp_value" -d "$work" scripts/verification/fixtures/sales34/*.java scripts/verification/fixtures/sales35/*.java
cd auth-service
DUBBO_IP_TO_BIND=::1 DUBBO_IP_TO_REGISTRY=::1 timeout 240s "${JAVA_HOME:+$JAVA_HOME/bin/}java" \
  -XX:ActiveProcessorCount=2 -Xmx1200m -cp "$work:$cp_value" com.bkanent.listing.rag.SalesRefundComposedAcceptance | tee "$work/result.log"
grep -qx 'SALES35_NATIVE_AUTH_REFUND_COMPLETE_ORIGINAL_MONTH_EVENTS_OK' "$work/result.log"
