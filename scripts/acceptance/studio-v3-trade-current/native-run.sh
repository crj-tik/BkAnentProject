#!/usr/bin/env bash
set -euo pipefail
umask 077
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="${BK_V3_REPO:-$(git -C "$here" rev-parse --show-toplevel)}"
out="${BK_V3_HTTP_FIXTURE_DIR:?Provide a fresh private 0700 fixture directory}"
repo="$(cd "$repo" && pwd)";out="$(cd "$out" && pwd)"
frozen="$(mktemp -d "${TMPDIR:-/tmp}/bk-v3-trade-native.XXXXXXXX")"
trap 'rm -rf -- "$frozen"' EXIT
python3 - "$repo" "$frozen" <<'PY'
from pathlib import Path
from xml.etree import ElementTree as ET
import os,sys,shutil,hashlib
r=Path(sys.argv[1]).resolve();w=Path(sys.argv[2]);dirs={};jars={}
digest=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()
for module,name in [('agent-service','com.bkanent.agent.studio.StudioTradeCurrentGoalSourceTest'),('listing-master-service','com.bkanent.listing.rag.StudioTradeCurrentReadTest')]:
    t=ET.parse(r/module/'target/surefire-reports'/('TEST-'+name+'.xml')).getroot()
    if t.get('name')!=name or int(t.get('tests','0'))<=int(t.get('skipped','0')) or t.get('failures')!='0' or t.get('errors')!='0':raise SystemExit('required candidate report not passed '+name)
    for name in t.find('.//property[@name="java.class.path"]').get('value').split(os.pathsep):
        if not name:continue
        p=Path(name).resolve()
        if p.is_dir():
            if not p.is_relative_to(r) or p.name not in {'classes','test-classes'} or p.parent.name!='target':raise SystemExit('foreign candidate classes')
            if p not in dirs:
                dest=w/'freeze'/p.relative_to(r);shutil.copytree(p,dest);dirs[p]=dest
        elif p.is_file():
            if p.suffix!='.jar' or '/com/bkanent/' in str(p):raise SystemExit('foreign/stale product jar')
            old=jars.setdefault(p.name,p)
            if old!=p and digest(old)!=digest(p):raise SystemExit('dependency collision')
        else:raise SystemExit('classpath disappeared')
(w/'classpath').write_text(os.pathsep.join(map(str,[*dirs.values(),*jars.values()])))
new=w/'worktree';shutil.copytree(r/'sql',new/'sql');(new/'listing-master-service').mkdir()
PY
cp="$(cat "$frozen/classpath")"
mkdir "$frozen/classes"
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -J-XX:ActiveProcessorCount=2 -encoding UTF-8 -proc:none -parameters -cp "$cp" -d "$frozen/classes" "$here/NativeTradeCurrentMain.java"
agentjar="$(python3 -c 'import sys,os,pathlib;print(next(p for p in pathlib.Path(sys.argv[1]).read_text().split(os.pathsep) if pathlib.Path(p).name.startswith("byte-buddy-agent-") and p.endswith(".jar")))' "$frozen/classpath")"
cd "$frozen/worktree/listing-master-service"
"${JAVA_HOME:+$JAVA_HOME/bin/}java" -Xmx512m -XX:ActiveProcessorCount=2 "-javaagent:$agentjar" -cp "$frozen/classes:$cp" com.bkanent.agent.studio.NativeTradeCurrentMain "$out" "$frozen/worktree"
