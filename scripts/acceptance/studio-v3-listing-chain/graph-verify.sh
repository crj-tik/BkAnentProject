#!/usr/bin/env bash
# 同壳原图与原业务库一起验证；保留本轮脱敏数据库证据，不输出临时凭证。
set -euo pipefail;umask 077
HERE="$(cd "$(dirname "$0")" && pwd)"
mode="${1:-governance-approve}";case "$mode" in direct|governance|governance-approve) ;; *) exit 2;; esac
T="$(mktemp -d "${TMPDIR:-/tmp}/bk-v3-listing-graph.XXXXXXXX")"
export BK_V3_HTTP_FIXTURE_DIR="$T" BK_V3_LISTING_GRAPH_MODE="$mode"
"$HERE/run.sh" >"$T/service.log" 2>&1 & j=$!
cleanup(){ [[ ! -e "$T/ready.json" ]] || unlink "$T/ready.json";wait "$j" || :; }
trap cleanup EXIT
for i in $(seq 150);do
 [[ ! -e "$T/ready.json" ]] || break
 kill -0 "$j" 2>/dev/null || { tail -40 "$T/service.log";exit 1; };sleep 1
done
[[ -e "$T/ready.json" ]]
python3 "$HERE/graph-smoke.py" "$T/ready.json"
unlink "$T/ready.json";wait "$j"
python3 - "$T/evidence.json" "$mode" <<'CHECK'
from pathlib import Path
import json,sys
v=json.loads(Path(sys.argv[1]).read_text());mode=sys.argv[2];g=v['supervisor']
n=0 if mode=='governance' else 1
assert v['listingCount']==1 and v['applicationCount']==n and v['reviewCount']==n and g['submissionGrants']==n
if n:
 row={k.lower():v for k,v in v['reviewed'][0].items()};assert row['actor_user_id']==123 and row['reviewer_user_id']==456 and row['listing_status']=='ON_SALE'
assert len(g['approvalClaims'])==(0 if mode=='direct' else 1)
print('LISTING_GRAPH_'+mode+' EXPLICIT_DOMAIN_WITNESS PASS (原申请/原审核/原授权签发)='+str(n))
CHECK
