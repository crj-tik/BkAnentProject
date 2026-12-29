#!/usr/bin/env bash
# LR-452 当前真实签名业务HTTP JSON及报告Schema核对，仅合成数据；无需真实目标Broker/MySQL。
set -euo pipefail
umask 077
cd "$(dirname "$0")/../.."
if [ "${SALES43_LR452_SKIP_BUILD:-0}" != 1 ]; then
    "${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl auth-service,listing-master-service,platform-operations-service -am test \
      '-Dtest=AuthorizationRepositoryTest,ListingSigningRegistrationTest#commissionTermsUseActualSameBrokerDayStoreAndFinalApprovedCorrectionOnly,BusinessAuthorizationTest' -Dsurefire.failIfNoSpecifiedTests=false
fi
work="$(mktemp -d "${TMPDIR:-/tmp}/bk-sales43-lr452.XXXXXXXX")"
trap 'rm -rf -- "$work"' EXIT
source_root="${SALES43_LR452_TEST_ROOT:-$PWD}"
if [ "$source_root" != "$PWD" ]; then
  # 两独立浅克隆可无共同历史对象，按已提交路径/模式/blob清单逐字节比对；不联网补历史。
  source_paths=(auth-service/src/main listing-master-service/src/main platform-operations-service/src/main common/src/main common-memory/src/main common-a2a/src/main common-skill/src/main a2a-sdk-transport-patch/src/main)
  git ls-tree -r HEAD -- "${source_paths[@]}" > "$work/current-production"
  git -C "$source_root" ls-tree -r HEAD -- "${source_paths[@]}" > "$work/built-production"
  test -s "$work/current-production"
  cmp "$work/current-production" "$work/built-production"
  git diff --quiet HEAD -- "${source_paths[@]}"
  git -C "$source_root" diff --quiet HEAD -- "${source_paths[@]}"
  for f in auth-service/src/test/java/com/bkanent/auth/authorization/AuthorizationRepositoryTest.java \
      listing-master-service/src/test/java/com/bkanent/listing/rag/ListingSigningRegistrationTest.java \
      listing-master-service/src/test/java/com/bkanent/listing/rag/ListingDelistH2Fixture.java \
      listing-master-service/src/test/java/com/bkanent/listing/service/ListingMybatisH2Fixture.java; do cmp -- "$f" "$source_root/$f"; done
fi
cp_value="$(cd "$source_root" && python3 - <<'PY'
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
  scripts/verification/fixtures/sales32/*.java scripts/verification/fixtures/sales34/*.java scripts/verification/fixtures/sales35/*.java scripts/verification/fixtures/sales41/*.java scripts/verification/fixtures/sales43/*.java
(
cd auth-service
DUBBO_IP_TO_BIND=::1 DUBBO_IP_TO_REGISTRY=::1 timeout 180s "${JAVA_HOME:+$JAVA_HOME/bin/}java" \
 -XX:ActiveProcessorCount=2 -Xmx1200m -cp "$work:$cp_value" com.bkanent.listing.rag.Sales43CommissionWireProbe "$work/actual-wire.json" | tee "$work/result.log"
)
grep -qx 'SALES43_LR452_ACTUAL_HTTP_WIRE_CAPTURED_NO_OLD_BODY_OK' "$work/result.log"
python3 scripts/verification/fixtures/sales43/validate-lr452-contract.py "$work/actual-wire.json"
