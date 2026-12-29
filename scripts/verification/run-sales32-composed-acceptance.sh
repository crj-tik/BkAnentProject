#!/usr/bin/env bash
# 三域真实签名和经营事件复核：原生环回 Dubbo、隔离 H2、生产 MQ 适配器受控 transport。未连接真实 Broker。
set -euo pipefail
cd "$(dirname "$0")/../.."
if [ "${SALES32_SKIP_BUILD:-0}" != 1 ]; then
    "${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl auth-service,listing-master-service,platform-operations-service -am test \
        '-Dtest=AuthorizationRepositoryTest,ListingCommissionHrFlowTest,BusinessAuthorizationTest' -Dsurefire.failIfNoSpecifiedTests=false
fi
work="$(mktemp -d "${TMPDIR:-/tmp}/bk-sales32-composed.XXXXXXXX")"
trap 'rm -rf -- "$work"' EXIT
cp_value="$(python3 - <<'PY'
import os
from pathlib import Path
import xml.etree.ElementTree as ET
reports=[
'platform-operations-service/target/surefire-reports/TEST-com.bkanent.business.service.impl.BusinessAuthorizationTest.xml',
'auth-service/target/surefire-reports/TEST-com.bkanent.auth.authorization.AuthorizationRepositoryTest.xml',
'listing-master-service/target/surefire-reports/TEST-com.bkanent.listing.service.ListingCommissionHrFlowTest.xml']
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
if [ -z "$cp_value" ]; then echo 'Missing classpath from real reactor tests' >&2; exit 1; fi
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -encoding UTF-8 -parameters -cp "$cp_value" -d "$work" scripts/verification/fixtures/sales32/*.java
# Auth's existing repository fixture and Listing's DDL fixture resolve migrations relative to the module working directory.
cd auth-service
DUBBO_IP_TO_BIND=::1 DUBBO_IP_TO_REGISTRY=::1 timeout 150s "${JAVA_HOME:+$JAVA_HOME/bin/}java" \
    -XX:ActiveProcessorCount=2 -Xmx1200m -cp "$work:$cp_value" com.bkanent.business.sales.SalesReportComposedAcceptance \
    | tee "$work/result.log"
if ! grep -qx 'SALES32_EVENT_NATIVE_AUTH_LISTING_PLATFORM_ORIGINAL_MONTH_RECOVERY_SCOPE_OK' "$work/result.log" ||
    ! grep -qx 'SALES32_EVENT_CONTROLLED_TRANSPORT_ACK_REDELIVERY_OUT_OF_ORDER_NO_IDLE_SCAN_OK' "$work/result.log" ||
    ! grep -qx 'SALES32_SOURCE_RECOVERED_REAL_SIGNED_LEGACY_AND_ORIGINAL_MONTH_EVENT_OK' "$work/result.log" ||
    ! grep -qx 'SALES35_REFUND_REAL_HTTP_SIGNED_NATIVE_PROJECTION_OUTBOX_ORIGINAL_MONTH_HISTORY_OK' "$work/result.log"; then
    echo 'Actual composed acceptance did not finish every assertion' >&2; exit 1
fi
