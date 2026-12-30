#!/usr/bin/env bash
set -euo pipefail
umask 077
[[ $# == 2 ]] || { echo 'usage: native-run.sh private/ready.json SAVE|SUBMIT|APPLY' >&2; exit 2; }
ready="$1";mode="$2"
[[ "$mode" =~ ^(SAVE|SUBMIT|APPLY)$ && $(stat -c %a "$(dirname "$ready")") = 700 && ! -e "$ready" && ! -e "$(dirname "$ready")/evidence.json" ]] || { echo 'fresh private directory and valid mode required' >&2;exit 2; }
ready="$(cd "$(dirname "$ready")" && pwd)/$(basename "$ready")"
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(git -C "$here" rev-parse --show-toplevel)"
cpfile="${BK_V3_MARKETING_FROZEN_CP:?point to the existing verified marketing four-domain frozen classpath}"
private="$(mktemp -d "${TMPDIR:-/tmp}/bk-v3-marketing-stages.XXXXXXXX")"
child=""
cleanup(){
  if [[ -n "$child" ]] && kill -0 "$child" 2>/dev/null; then
    # 只停止本次子进程；已 ready 时先走正常关闭和真实库见证。
    rm -f -- "$ready"
    for _ in {1..25}; do kill -0 "$child" 2>/dev/null || break; sleep .2; done
    kill "$child" 2>/dev/null || true
    wait "$child" 2>/dev/null || true
  fi
  rm -f -- "$ready"
  rm -rf -- "$private"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
python3 - "$cpfile" "$private" "$repo" "$ready" "$mode" <<'PY'
from pathlib import Path
import os,sys,shutil
source=Path(sys.argv[1]).resolve();temp=Path(sys.argv[2]);repo=Path(sys.argv[3]);ready=sys.argv[4];mode=sys.argv[5]
entries=[]
for raw in source.read_text().strip().split(os.pathsep):
    if not raw:continue
    p=Path(raw).resolve()
    if p.is_dir():
        if not p.is_relative_to(source.parent):raise SystemExit('use the already frozen candidate, not live Maven targets')
        dest=temp/('classes-'+str(len(entries)));shutil.copytree(p,dest);entries.append(str(dest))
    elif p.is_file() and p.suffix=='.jar' and '/com/bkanent/' not in str(p):entries.append(str(p))
    else:raise SystemExit('missing or stale classpath entry')
for expected in ['com/bkanent/agent/studio/StudioV3IngressFixture.class','com/bkanent/listing/a2a/ListingSnapshotWorkflowHttpTest$PairProbe.class','com/bkanent/marketing/draft/MarketingDraftWorkflowTest$StudioProbe.class']:
    if not any((Path(p)/expected).is_file() for p in entries if Path(p).is_dir()):raise SystemExit('missing verified fixture '+expected)
base=os.pathsep.join(entries);classes=temp/'overlay';classes.mkdir()
quote=lambda x:'"'+str(x).replace('\\','\\\\').replace('"','\\"')+'"'
sourcefile=repo/'agent-service/src/test/java/com/bkanent/agent/studio/StudioMarketingDraftDomainIT.java'
(temp/'javac.args').write_text('\n'.join(map(quote,['-encoding','UTF-8','-proc:none','-parameters','-cp',base,'-d',classes,sourcefile])))
agent=next(p for p in entries if Path(p).name.startswith('byte-buddy-agent-') and p.endswith('.jar'))
(temp/'java.args').write_text('\n'.join(map(quote,['-Xmx768m','-XX:ActiveProcessorCount=2','-javaagent:'+agent,'-Dmaven.multiModuleProjectDirectory='+str(repo),'-cp',str(classes)+os.pathsep+base,'com.bkanent.agent.studio.StudioMarketingDraftDomainIT',ready,mode])))
PY
cd "$repo"
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -J-XX:ActiveProcessorCount=2 "@$private/javac.args"
"${JAVA_HOME:+$JAVA_HOME/bin/}java" "@$private/java.args" &
child=$!
set +e
wait "$child"; status=$?
set -e
child=""
exit "$status"
