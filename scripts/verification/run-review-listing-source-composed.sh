#!/usr/bin/env bash
# 真实当前 Auth、签名HTTP、Listing原账/只读快照和生产构造器序列化；隔离合成H2，不执行外部支付或目标部署。
set -euo pipefail
cd "$(dirname "$0")/../.."
if [ "${REVIEW_SOURCE_SKIP_BUILD:-0}" != 1 ]; then
    "${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl auth-service,listing-master-service,platform-operations-service -am test \
      '-Dtest=AuthorizationRepositoryTest,ListingCommissionHrFlowTest,BusinessAuthorizationTest,SalesReportCalculatorTest,ReviewApplicationServiceTest' -Dsurefire.failIfNoSpecifiedTests=false
fi
work="$(mktemp -d "${TMPDIR:-/tmp}/bk-review-listing-source.XXXXXXXX")"
trap 'rm -rf -- "$work"' EXIT
cp_value="$(python3 - <<'PY'
import os
from pathlib import Path
import xml.etree.ElementTree as ET
paths={}
for name in ('auth-service/target/surefire-reports/TEST-com.bkanent.auth.authorization.AuthorizationRepositoryTest.xml',
             'listing-master-service/target/surefire-reports/TEST-com.bkanent.listing.service.ListingCommissionHrFlowTest.xml',
             'platform-operations-service/target/surefire-reports/TEST-com.bkanent.business.service.impl.BusinessAuthorizationTest.xml'):
    root=ET.parse(name).getroot()
    if any(int(root.attrib.get(n,0)) for n in ('errors','failures')):raise SystemExit('前置回归未通过 '+name)
    for item in next(x.attrib['value'] for x in root.iter('property') if x.attrib.get('name')=='java.class.path').split(os.pathsep):
        if item and Path(item).exists():paths[item]=True
print(os.pathsep.join(paths))
PY
)"
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -encoding UTF-8 -parameters -cp "$cp_value" -d "$work" scripts/verification/fixtures/sales32/*.java scripts/verification/fixtures/reviewlistingsource/*.java
cd auth-service
timeout 120s "${JAVA_HOME:+$JAVA_HOME/bin/}java" -XX:ActiveProcessorCount=2 -Xmx1500m "-Dreview.source.output=${REVIEW_SOURCE_OUTPUT:-target/review-listing-source-composed}" -cp "$work:$cp_value" \
    com.bkanent.business.sales.ReviewListingSourceComposedAcceptance | tee "$work/result.log"
grep -qx 'REVIEW_LISTING31_ORIGINAL_CURRENT_REPORT_REVIEW_UNCHANGED_ALL_SOURCE_CHECKS_ISOLATED_NO_WRITES_OK' "$work/result.log"
