#!/usr/bin/env bash
# 原 Customer/Listing 组合验收。临时库仅含合成双方；不触碰运行服务、原数据或发布分支。
set -euo pipefail
cd "$(dirname "$0")/../.."
root="$PWD"
out="$(mktemp -d "${TMPDIR:-/tmp}/studio-signing-acceptance.XXXXXXXX")"
trap 'rm -rf -- "$out"' EXIT
if [[ -n "${STUDIO_SIGNING_CLASSPATH_FILE:-}" ]]; then
    cp="$(cat "$STUDIO_SIGNING_CLASSPATH_FILE")"
else
    "${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl agent-service,customer-service,listing-master-service -am test \
      -Dtest=OrchestrationStoreTest,StudioCustomerReferenceRpcTest,ListingSigningRegistrationTest -Dsurefire.failIfNoSpecifiedTests=false
    cp="$(python3 - <<'PY'
import os
from pathlib import Path
import xml.etree.ElementTree as ET
cp={}
for name in ('OrchestrationStoreTest','StudioCustomerReferenceRpcTest','ListingSigningRegistrationTest'):
    paths=list(Path('.').glob('*/target/surefire-reports/TEST-*.'+name+'.xml'))
    if len(paths)!=1:raise SystemExit('找不到唯一专项测试报告：'+name)
    row=ET.parse(paths[0]).getroot()
    if int(row.get('tests','0'))<=int(row.get('skipped','0')) or any(int(row.get(k,'0')) for k in ('errors','failures')):raise SystemExit('专项回归未通过：'+name)
    for item in next(p.get('value') for p in row.iter('property') if p.get('name')=='java.class.path').split(os.pathsep):
        if item and Path(item).exists():cp[str(Path(item).resolve())]=True
print(os.pathsep.join(cp))
PY
)"
fi
agent="$(printf '%s\n' "$cp" | tr ':' '\n' | grep '/byte-buddy-agent/[0-9].*\.jar$' | head -1)"
[[ -f "$agent" ]] || { echo '未找到项目的测试 instrumentation 依赖' >&2; exit 1; }
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -parameters -encoding UTF-8 -cp "$cp" -d "$out" scripts/verification/fixtures/signing/StudioSigningOriginalChain.java scripts/verification/fixtures/signing/StudioSigningAgentFixture.java
"${JAVA_HOME:+$JAVA_HOME/bin/}java" "-javaagent:$agent" -XX:ActiveProcessorCount=2 -Xmx640m -cp "$out:$cp" com.bkanent.listing.rag.StudioSigningOriginalChain "$root" | tee "$out/result.log"
grep -qx 'STUDIO_V3_SIGNING_TWO_REAL_DOMAINS_PRECHECK_DRAFT_REPLAY_ORIGINAL_HTTP_BEIJING_DAY_NO_HOLD_OK' "$out/result.log"
