#!/usr/bin/env bash
set -euo pipefail;umask 077
HERE="$(cd "$(dirname "$0")" && pwd)";T="$(mktemp -d "${TMPDIR:-/tmp}/bk-v3-scope.XXXXXXXX")";echo "本轮冻范围原图证据目录：$T"
export BK_V3_HTTP_FIXTURE_DIR="$T" BK_V3_LISTING_GRAPH_MODE=scope
"$HERE/run.sh" "$@" >"$T/service.log" 2>&1 & j=$!
cleanup(){ test ! -e "$T/ready.json" || unlink "$T/ready.json";wait "$j" || :; }
trap cleanup EXIT
for i in $(seq 300);do test ! -e "$T/ready.json" || break;kill -0 "$j" 2>/dev/null || { tail -40 "$T/service.log";exit 1; };sleep 1;done
python3 "$HERE/scope-smoke.py" "$T/ready.json"
unlink "$T/ready.json";wait "$j";trap - EXIT
python3 "$HERE/scope-evidence.py" "$T/evidence.json"
