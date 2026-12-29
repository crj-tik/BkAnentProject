#!/usr/bin/env bash
# 4.2两个独立真实JVM重开同一隔离文件H2，原业务和消息收件恢复；不接真实MySQL/Broker。
set -euo pipefail
umask 077
cd "$(dirname "$0")/../.."
if [ "${SALES42_RESTART_SKIP_BUILD:-0}" != 1 ]; then
    "${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl auth-service,listing-master-service,platform-operations-service -am test \
      '-Dtest=AuthorizationRepositoryTest,ListingSigningRegistrationTest#commissionTermsUseActualSameBrokerDayStoreAndFinalApprovedCorrectionOnly,BusinessAuthorizationTest' -Dsurefire.failIfNoSpecifiedTests=false
fi
work="$(mktemp -d "${TMPDIR:-/tmp}/bk-sales42-restart.XXXXXXXX")"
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
  scripts/verification/fixtures/sales32/*.java scripts/verification/fixtures/sales34/*.java scripts/verification/fixtures/sales35/*.java scripts/verification/fixtures/sales41/*.java scripts/verification/fixtures/sales42/*.java
mkdir "$work/state"
cd auth-service
for stage in prepare recover; do
  DUBBO_IP_TO_BIND=::1 DUBBO_IP_TO_REGISTRY=::1 timeout 240s "${JAVA_HOME:+$JAVA_HOME/bin/}java" \
    -XX:ActiveProcessorCount=2 -Xmx1200m -cp "$work:$cp_value" com.bkanent.listing.rag.Sales42ColdRestartAcceptance "$stage" "$work/state" \
    | tee "$work/$stage.log"
  if [ "$stage" = prepare ]; then
    grep -qx 'SALES42_COLD_PREPARE_COMMITTED_ACTUAL_REFUND_ACK_LOST_PLATFORM_PENDING_OK' "$work/prepare.log"
    grep -qx 'SALES42_COLD_FIRST_PROCESS_EXIT_READY' "$work/prepare.log"
    for db in auth-db listing-db platform-db; do test -s "$work/state/$db.mv.db"; done
  else
    grep -qx 'SALES42_COLD_REOPEN_REAL_DB_HISTORY_AUTH_REVOKED_RECEIPT_NO_REPEAT_OK' "$work/recover.log"
    grep -qx 'SALES42_COLD_PENDING_WORKER_OUTBOX_RETRY_EXACT_BYTES_ORIGINAL_MONTH_NO_DUPLICATE_OK' "$work/recover.log"
    grep -qx 'SALES42_COLD_SECOND_PROCESS_RECOVERY_OK' "$work/recover.log"
  fi
done
