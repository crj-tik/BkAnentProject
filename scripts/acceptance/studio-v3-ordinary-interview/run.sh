#!/usr/bin/env bash
set -euo pipefail
umask 077
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="${BK_V3_REPO:-$(git -C "$here" rev-parse --show-toplevel)}"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
python3 - "$repo" "$work" <<'PY'
from pathlib import Path
from xml.etree import ElementTree as ET
import os,sys
r=Path(sys.argv[1]).resolve();w=Path(sys.argv[2]);paths=[]
for module,name in [('agent-service','com.bkanent.agent.studio.StudioInterviewExecutionTest'),('interview-service','com.bkanent.interview.service.StudioInterviewDomainContractTest')]:
    t=ET.parse(r/module/'target/surefire-reports'/('TEST-'+name+'.xml')).getroot()
    if t.get('name')!=name or int(t.get('tests','0'))<=int(t.get('skipped','0')) or t.get('failures')!='0' or t.get('errors')!='0':raise SystemExit('required same-tree report not passed '+name)
    for name in t.find('.//property[@name="java.class.path"]').get('value').split(os.pathsep):
        if not name:continue
        p=Path(name).resolve()
        if p.is_dir() and (not p.is_relative_to(r) or p.name not in {'classes','test-classes'} or p.parent.name!='target'):raise SystemExit('foreign candidate classes')
        if p.is_file() and (p.suffix!='.jar' or '/com/bkanent/' in str(p)):raise SystemExit('foreign/local stale product jar')
        if not p.exists():raise SystemExit('classpath disappeared')
        if str(p) not in paths: paths.append(str(p))
(w/'classpath').write_text(os.pathsep.join(paths))
PY
cp="$(cat "$work/classpath")"
mkdir "$work/classes"
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -encoding UTF-8 -cp "$cp" -d "$work/classes" "$here/StudioInterviewChainCheck.java"
agentjar="$(python3 -c 'import sys,os,pathlib;print(next(p for p in pathlib.Path(sys.argv[1]).read_text().split(os.pathsep) if pathlib.Path(p).name.startswith("byte-buddy-agent-") and p.endswith(".jar")))' "$work/classpath")"
"${JAVA_HOME:+$JAVA_HOME/bin/}java" "-javaagent:$agentjar" -cp "$work/classes:$cp" com.bkanent.agent.studio.StudioInterviewChainCheck "$repo" "$work"
