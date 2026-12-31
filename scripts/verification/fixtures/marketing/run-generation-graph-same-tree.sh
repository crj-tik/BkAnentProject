#!/usr/bin/env bash
set -euo pipefail
umask 077
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="${BK_V3_REPO:-$(git -C "$here" rev-parse --show-toplevel)}";repo="$(cd "$repo" && pwd)"
private="$(mktemp -d "${TMPDIR:-/tmp}/bk-v3-generation-graph.XXXXXXXX")"
trap 'rm -rf -- "$private"' EXIT
# 调用前先完成同一候选的多模块构建；此脚本不改写 Maven 依赖缓存。
# 用四份已通过的指定 Surefire 报告精确还原类路径，不随意选取报告。
python3 - "$repo" "$private" "$here" <<'PY'
from pathlib import Path
from xml.etree import ElementTree as ET
import os,sys,shutil,hashlib
r=Path(sys.argv[1]).resolve();out=Path(sys.argv[2]);here=Path(sys.argv[3]);dirs={};jars={}
names=[('agent-service','com.bkanent.agent.studio.StudioConversationIngressHttpTest'),('listing-master-service','com.bkanent.listing.rpc.StudioManagedListingReadTest'),('marketing-content-service','com.bkanent.marketing.draft.MarketingDraftWorkflowTest'),('auth-service','com.bkanent.auth.authorization.StudioV3AuthorizationMigrationCompatibilityTest')]
for module,name in names:
    t=ET.parse(r/module/'target/surefire-reports'/('TEST-'+name+'.xml')).getroot()
    if t.get('name')!=name or int(t.get('tests','0'))<=int(t.get('skipped','0')) or t.get('failures')!='0' or t.get('errors')!='0':raise SystemExit('required candidate report not passed '+name)
    for raw in t.find('.//property[@name="java.class.path"]').get('value').split(os.pathsep):
        if not raw:continue
        p=Path(raw).resolve()
        if p.is_dir():
            if not p.is_relative_to(r) or p.name not in {'classes','test-classes'} or p.parent.name!='target':raise SystemExit('foreign/stale candidate classes')
            if p not in dirs:
                dest=out/'freeze'/p.relative_to(r);shutil.copytree(p,dest);dirs[p]=dest
        elif p.is_file() and p.suffix=='.jar' and '/com/bkanent/' not in str(p):
            old=jars.setdefault(p.name,p)
            if old!=p and hashlib.sha256(old.read_bytes()).digest()!=hashlib.sha256(p.read_bytes()).digest():raise SystemExit('dependency name collision '+p.name)
        else:raise SystemExit('foreign/stale binary or disappeared classpath entry')
for expected in ['com/bkanent/agent/studio/StudioV3IngressFixture.class','com/bkanent/agent/studio/StudioMarketingGenerationReadGuard.class','com/bkanent/listing/a2a/ListingSnapshotWorkflowHttpTest$PairProbe.class','com/bkanent/marketing/draft/MarketingDraftWorkflowTest$StudioProbe.class','com/bkanent/auth/rpc/AuthAuthorizationRpcServiceImpl.class']:
    if not any((p/expected).is_file() for p in dirs.values()):raise SystemExit('required same source product/test class missing '+expected)
base=os.pathsep.join(map(str,[*dirs.values(),*jars.values()]));overlay=out/'test-overlay';overlay.mkdir()
# 从本仓库读取四份原 Memory 源码及测试辅助类。
# 图验收夹具可先由隔离分支交付，不覆盖任何产品实现。
mem=r/'memory-service/src/main/java/com/bkanent/memory';marketing=r/'scripts/verification/fixtures/marketing';auth=r/'scripts/verification/fixtures/sales32/SalesReportAuthFixture.java'
sources=[mem/'config/MemoryMetaObjectHandler.java',mem/'entity/TaskArtifactMemoryEntity.java',mem/'mapper/TaskArtifactMemoryMapper.java',mem/'service/TaskArtifactMemoryService.java',auth,marketing/'StudioMarketingMemoryArtifactFixture.java',marketing/'StudioMarketingGenerationStreamProbe.java',marketing/'StudioMarketingGenerationActual.java',here/'StudioMarketingGenerationGraphActual.java']
quote=lambda x:'"'+str(x).replace('\\','\\\\').replace('"','\\"')+'"'
(out/'javac.args').write_text('\n'.join(map(quote,['-encoding','UTF-8','-parameters','-proc:none','-cp',base,'-d',overlay,*sources])))
agent=next(p for name,p in jars.items() if name.startswith('byte-buddy-agent-'))
work=out/'worktree';shutil.copytree(r/'sql',work/'sql');(work/'agent-service'/'target').mkdir(parents=True)
(out/'java.args').write_text('\n'.join(map(quote,['-Xmx1100m','-XX:ActiveProcessorCount=3','-javaagent:'+str(agent),'-Dmaven.multiModuleProjectDirectory='+str(work),'-Dbk.v3.explicitSafety='+os.environ.get('BK_V3_EXPLICIT_SAFETY','false'),'-cp',str(overlay)+os.pathsep+base,'com.bkanent.agent.studio.StudioMarketingGenerationGraphActual'])))
PY
printf 'same-tree graph candidate: %s\n' "$(git -C "$repo" rev-parse HEAD)"
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -J-XX:ActiveProcessorCount=2 "@$private/javac.args"
cd "$private/worktree/agent-service"
"${JAVA_HOME:+$JAVA_HOME/bin/}java" "@$private/java.args"
