#!/usr/bin/env bash
# 运行前完成同一源码候选的指定 Maven JUnit 测试；不会修改其他工作树或部署。
set -euo pipefail
umask 077
repo="$(git -C "$(dirname "$0")" rev-parse --show-toplevel)"
d="$(mktemp -d "${TMPDIR:-/tmp}/bk-v3-scoped.XXXXXXXX")"
trap 'rm -rf -- "$d"' EXIT
python3 - "$repo" "$d" <<'PYTHON'
from pathlib import Path
from xml.etree import ElementTree as E
import os,sys
root=Path(sys.argv[1]).resolve();tmp=Path(sys.argv[2]).resolve();cp=[]
names=[('agent-service','com.bkanent.agent.studio.StudioConversationIngressHttpTest'),
('auth-service','com.bkanent.auth.authorization.StudioScopedActionBindingTest'),
('listing-master-service','com.bkanent.listing.rpc.StudioManagedListingReadTest'),
('customer-service','com.bkanent.customer.service.CustomerPersonRegistrationTest'),
('marketing-content-service','com.bkanent.marketing.draft.StudioIndependentTextProviderTest'),
('interview-service','com.bkanent.interview.service.StudioOwnerTradeDelegationTest')]
for mod,name in names:
    t=E.parse(root/mod/'target/surefire-reports'/('TEST-'+name+'.xml')).getroot()
    if t.get('name')!=name or int(t.get('tests','0'))<=int(t.get('skipped','0')) or t.get('failures')!='0' or t.get('errors')!='0':
        raise SystemExit('required original report not passed: '+name)
    for raw in t.find('.//property[@name="java.class.path"]').get('value').split(os.pathsep):
        if not raw: continue
        p=Path(raw).resolve()
        if not p.exists() or p.is_dir() and (not p.is_relative_to(root) or p.parent.name!='target') or p.is_file() and (p.suffix!='.jar' or '/com/bkanent/' in str(p)):raise SystemExit('foreign or stale classpath')
        if str(p) not in cp:cp.append(str(p))
base=os.pathsep.join(cp);(tmp/'cp').write_text(base);(tmp/'agent').write_text(next(p for p in cp if Path(p).name.startswith('byte-buddy-agent-') and p.endswith('.jar')))
f=root/'scripts/verification/fixtures'
src=[root/'auth-service/src/test/java/com/bkanent/auth/authorization/StudioListingAuthFixture.java',f/'viewing/StudioBookingOriginalChain.java',f/'viewing/StudioBookingAgentFixture.java',f/'viewing/StudioBookingWorkbenchFixture.java',f/'signing/StudioSigningOriginalChain.java',f/'signing/StudioSigningAgentFixture.java',f/'scoped/StudioScopedGraphActual.java']
out=tmp/'out';out.mkdir()
def quote(s):return '"'+str(s).replace('\\','\\\\').replace('"','\\"')+'"'
(tmp/'javac.args').write_text('\n'.join(map(quote,['-encoding','UTF-8','-parameters','-proc:none','-cp',base,'-d',out,*src])))
PYTHON
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -J-XX:ActiveProcessorCount=2 "@$d/javac.args"
cd "$repo/listing-master-service"
for lane in "${@:-viewing signing marketing seller}"; do
  # 每项均验证无默认确认与保留现行显式安全确认，卖方额外验证撤权后不写入。
  for item in $lane; do
    timeout 120s "${JAVA_HOME:+$JAVA_HOME/bin/}java" -Xmx1000m -XX:ActiveProcessorCount=3 "-javaagent:$(cat "$d/agent")" "-Dmaven.multiModuleProjectDirectory=$repo" -cp "$d/out:$(cat "$d/cp")" com.bkanent.agent.studio.StudioScopedGraphActual "$item" | tee "$d/$item.log"
    grep -E '^SCOPED_GRAPH_.*DIRECT PASS$' "$d/$item.log"
    timeout 120s "${JAVA_HOME:+$JAVA_HOME/bin/}java" -Xmx1000m -XX:ActiveProcessorCount=3 "-javaagent:$(cat "$d/agent")" "-Dmaven.multiModuleProjectDirectory=$repo" -Dbk.v3.explicitSafety=true -cp "$d/out:$(cat "$d/cp")" com.bkanent.agent.studio.StudioScopedGraphActual "$item" | tee "$d/$item-safety.log"
    grep -E '^SCOPED_GRAPH_.*EXPLICIT_APPROVAL PASS$' "$d/$item-safety.log"
    if [[ "$item" == seller ]]; then
      timeout 120s "${JAVA_HOME:+$JAVA_HOME/bin/}java" -Xmx1000m -XX:ActiveProcessorCount=3 "-javaagent:$(cat "$d/agent")" "-Dmaven.multiModuleProjectDirectory=$repo" -Dbk.v3.explicitSafety=true -Dbk.v3.revokeSafety=true -cp "$d/out:$(cat "$d/cp")" com.bkanent.agent.studio.StudioScopedGraphActual seller | tee "$d/seller-revoked.log"
      grep -E '^SCOPED_GRAPH_SELLER_INTERVIEW_START_EXPLICIT_APPROVAL_REVOKED_NO_WRITE PASS$' "$d/seller-revoked.log"
    fi
  done
done
