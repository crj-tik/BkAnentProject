#!/usr/bin/env bash
# 销售2.4真实签名HTTP及三域隔离JVM/Dubbo验收，仅合成数据、无需实际模型。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
work="$(mktemp -d "${TMPDIR:-/tmp}/bk-owner-trade.XXXXXXXX")"
cleanup() { rm -f -- "$work/classpath" "$work/rehearsal.log"; rmdir -- "$work"; }
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

"${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl listing-master-service,customer-service,interview-service -am test \
 '-Dtest=ListingSigningRegistrationTest#ownerTradeInterviewUsesOnlyTheExactRealCompletedAndIndependentlyVoidedSource,CustomerPersonRegistrationTest#signedOwnerTradeProviderUsesRealFormalCurrentOwnerSourceAndRejectsBuyerAndDrift,OwnerTradeInterviewWireTest,OwnerTradeInterviewHttpTest' \
 -Dsurefire.failIfNoSpecifiedTests=false

# 使用同一轮 Surefire 的实际编译/依赖类路径，不任意载入外部程序。
python3 - "$work/classpath" <<'PYTHON'
from pathlib import Path
import xml.etree.ElementTree as ET
import os,sys
reports=[
 "interview-service/target/surefire-reports/TEST-com.bkanent.interview.service.OwnerTradeInterviewHttpTest.xml",
 "listing-master-service/target/surefire-reports/TEST-com.bkanent.listing.rag.ListingSigningRegistrationTest.xml",
 "customer-service/target/surefire-reports/TEST-com.bkanent.customer.service.CustomerPersonRegistrationTest.xml"]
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
