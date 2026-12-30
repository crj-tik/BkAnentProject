#!/usr/bin/env bash
set -euo pipefail;umask 077
HERE="$(cd "$(dirname "$0")" && pwd)";T="$(mktemp -d "${TMPDIR:-/tmp}/bk-v3-customer-reference-smoke.XXXXXXXX")";echo "本轮证据目录：$T"
export BK_V3_HTTP_FIXTURE_DIR="$T"
"$HERE/run.sh" "$@" >"$T/service.log" 2>&1 & j=$!
trap 'test ! -e "$T/ready.json" || unlink "$T/ready.json";wait "$j" || :' EXIT
for i in $(seq 300);do [[ ! -e "$T/ready.json" ]] || break;kill -0 "$j" 2>/dev/null || { tail -40 "$T/service.log";exit 1; };sleep 1;done
python3 "$HERE/smoke.py" "$T/ready.json"
