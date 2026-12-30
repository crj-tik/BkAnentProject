#!/usr/bin/env bash
set -euo pipefail;umask 077
HERE="$(cd "$(dirname "$0")" && pwd)";D="$(mktemp -d "${TMPDIR:-/tmp}/bk-v3-customer-closure.XXXXXXXX")";echo "本轮原结束证据目录：$D"
export BK_V3_HTTP_FIXTURE_DIR="$D" BK_V3_CUSTOMER_CLOSURE=1
"$HERE/run-match.sh" "$@" >"$D/service.log" 2>&1 & j=$!
cleanup(){ test ! -e "$D/ready.json" || unlink "$D/ready.json";wait "$j" || :; }
trap cleanup EXIT
for i in $(seq 300);do [[ ! -e "$D/ready.json" ]] || break;kill -0 "$j" 2>/dev/null || { tail -30 "$D/service.log";exit 1; };sleep 1;done
python3 "$HERE/closure-smoke.py" "$D/ready.json"
unlink "$D/ready.json";wait "$j";trap - EXIT
python3 "$HERE/closure-evidence.py" "$D/evidence.json"
