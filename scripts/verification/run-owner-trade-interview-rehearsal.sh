#!/usr/bin/env bash
# 销售2.4/3.6与4.1授权下游：真实签名HTTP、三域隔离JVM/Dubbo、真实受限场次运行，仅合成数据及可控模型。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
work="$(mktemp -d "${TMPDIR:-/tmp}/bk-owner-trade.XXXXXXXX")"
cleanup() { rm -f -- "$work/classpath" "$work/rehearsal.log" "$work/test-start"; rmdir -- "$work"; }
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
touch "$work/test-start"

"${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl listing-master-service,customer-service,interview-service -am test \
 '-Dtest=ListingSigningRegistrationTest#ownerTradeInterviewUsesOnlyTheExactRealCompletedAndIndependentlyVoidedSource,CustomerPersonRegistrationTest#signedOwnerTradeProviderUsesRealFormalCurrentOwnerSourceAndRejectsBuyerAndDrift,OwnerTradeInterviewWireTest,OwnerTradeInterviewHttpTest,OwnerTradeInvitationHttpTest,OwnerTradeRespondRuntimeTest,InterviewOwnerGuestAuthorizationFilterTest' \
 -Dsurefire.failIfNoSpecifiedTests=false

# 使用同一轮 Surefire 的实际编译/依赖类路径，不任意载入外部程序。
python3 - "$work/classpath" "$work/test-start" <<'PYTHON'
from pathlib import Path
import xml.etree.ElementTree as ET
import os,sys
reports=[
 "interview-service/target/surefire-reports/TEST-com.bkanent.interview.service.OwnerTradeInterviewHttpTest.xml",
 "listing-master-service/target/surefire-reports/TEST-com.bkanent.listing.rag.ListingSigningRegistrationTest.xml",
 "customer-service/target/surefire-reports/TEST-com.bkanent.customer.service.CustomerPersonRegistrationTest.xml"]
# 实际当前轮必须执行新受访、外部运行和直接入口权限正反例，而非沿用以前的报告文件。
expected={
 "interview-service/target/surefire-reports/TEST-com.bkanent.interview.service.OwnerTradeInvitationHttpTest.xml":2,
 "interview-service/target/surefire-reports/TEST-com.bkanent.interview.runtime.OwnerTradeRespondRuntimeTest.xml":2,
 "interview-service/target/surefire-reports/TEST-com.bkanent.interview.security.InterviewOwnerGuestAuthorizationFilterTest.xml":3}
for file,minimum in expected.items():
 path=Path(file)
 assert path.stat().st_mtime>=Path(sys.argv[2]).stat().st_mtime,file
 root=ET.parse(path).getroot()
 assert int(root.attrib['tests'])>=minimum and all(int(root.attrib.get(k,'0'))==0 for k in ('failures','errors','skipped')),file
entries=[]
for file in reports:
 root=ET.parse(file).getroot()
 assert int(root.attrib.get("failures","0"))==0 and int(root.attrib.get("errors","0"))==0
 cp=next(p.attrib["value"] for p in root.find("properties") if p.attrib.get("name")=="java.class.path")
 entries.extend(x for x in cp.split(os.pathsep) if x not in entries)
Path(sys.argv[1]).write_text(os.pathsep.join(entries))
PYTHON
classpath="$(cat "$work/classpath")"
# 此 Dubbo 版本保留 IPv6 回环；若平台阻止本地网络，脚本应失败，不关闭验签或改用外部地址。
java_bin="${JAVA_HOME:+$JAVA_HOME/bin/}java"
# Listing 既有真实事务夹具以本模块相对路径载入受管SQL；两域其他测试依赖均使用绝对类路径。
(cd "$root/listing-master-service" && DUBBO_IP_TO_BIND=::1 DUBBO_IP_TO_REGISTRY=::1 timeout 120s "$java_bin" "-Dmaven.multiModuleProjectDirectory=$root" \
 -Ddubbo.service.shutdown.wait=500 -cp "$classpath" com.bkanent.interview.service.OwnerTradeInterviewHttpTest) | tee "$work/rehearsal.log"
grep -qx OWNER_TRADE_REAL_SIGNED_HTTP_NATIVE_DUBBO_THREE_DOMAINS_OK "$work/rehearsal.log"
grep -qx SALES36_REAL_FORMAL_OWNER_TRADE_INVITATION_NATIVE_DUBBO_EXCHANGE_VOID_REVOKE_EXPIRY_OK "$work/rehearsal.log"
