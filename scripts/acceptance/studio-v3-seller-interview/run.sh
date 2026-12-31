#!/usr/bin/env bash
# 本次只跑本地合成数据与原域服务；不向外部投递，也不替任何卖方作答。
set -euo pipefail
umask 077
root="$(git -C "$(dirname "$0")" rev-parse --show-toplevel)"; cd "$root"
"${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl interview-service,listing-master-service,customer-service -am test \
 '-Dtest=StudioOwnerTradeDelegationTest,OwnerTradeInterviewHttpTest,ListingSigningRegistrationTest#ownerTradeInterviewUsesOnlyTheExactRealCompletedAndIndependentlyVoidedSource,CustomerPersonRegistrationTest#signedOwnerTradeProviderUsesRealFormalCurrentOwnerSourceAndRejectsBuyerAndDrift' \
 -Dsurefire.failIfNoSpecifiedTests=false
d="$(mktemp -d)"
trap 'rm -f -- "$d/cp" "$d/agent" "$d/log"; rmdir "$d"' EXIT
python3 - "$d" "$root" <<'PYTHON'
from pathlib import Path
from xml.etree import ElementTree as E
import sys,os
d,r=map(Path,sys.argv[1:]);cp=[]
for mod,n in [('interview-service','com.bkanent.interview.service.StudioOwnerTradeDelegationTest'),('interview-service','com.bkanent.interview.service.OwnerTradeInterviewHttpTest'),('listing-master-service','com.bkanent.listing.rag.ListingSigningRegistrationTest'),('customer-service','com.bkanent.customer.service.CustomerPersonRegistrationTest')]:
 x=E.parse(r/mod/'target/surefire-reports'/('TEST-'+n+'.xml')).getroot()
 if x.get('name')!=n or int(x.get('tests',0))<1 or any(int(x.get(k,0)) for k in ('skipped','failures','errors')):raise SystemExit('本次原域验收未通过')
 for s in x.find('.//property[@name="java.class.path"]').get('value').split(os.pathsep):
  if not s: continue
  p=Path(s).resolve()
  if not p.exists() or p.is_dir() and (not p.is_relative_to(r) or p.parent.name!='target') or p.is_file() and (p.suffix!='.jar' or '/com/bkanent/' in str(p)):raise SystemExit('类路径并非本次候选')
  if str(p) not in cp:cp.append(str(p))
(d/'cp').write_text(os.pathsep.join(cp));(d/'agent').write_text(next(p for p in cp if Path(p).name.startswith('byte-buddy-agent-') and p.endswith('.jar')))
PYTHON
cd "$root/listing-master-service"
timeout 120s "${JAVA_HOME:+$JAVA_HOME/bin/}java" "-javaagent:$(cat "$d/agent")" "-Dmaven.multiModuleProjectDirectory=$root" -cp "$(cat "$d/cp")" com.bkanent.interview.service.StudioOwnerTradeDelegationTest >"$d/log" 2>&1 || { tail -25 "$d/log"; exit 1; }
grep -Fx 'STUDIO_V3_OWNER_TRADE_THREE_REAL_DOMAINS_CURRENT_SOURCE_DRAFT_REPLAY_VOID_NO_INVITATION_OK' "$d/log"
