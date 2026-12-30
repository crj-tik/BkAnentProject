#!/usr/bin/env bash
set -euo pipefail; umask 077
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="${1:-${BK_V3_REPO:-}}";if [[ -z "$ROOT" ]];then ROOT="$(git -C "$HERE" rev-parse --show-toplevel)";fi
ROOT="$(cd "$ROOT" && pwd)"
BUILD="$(mktemp -d "${TMPDIR:-/tmp}/bk-v3-customer-reference-freeze.XXXXXXXX")"
if ! python3 "$HERE/freeze.py" "$ROOT" "$BUILD" "${@:2}";then exit 1;fi
CP="$(cat "$BUILD/classpath")";mkdir "$BUILD/classes"
JAVAC="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
"$JAVAC" -J-XX:ActiveProcessorCount=2 -encoding UTF-8 -proc:none -parameters -cp "$CP" -d "$BUILD/classes" "$HERE"/testsrc/*.java
printf '%s\n' "$BUILD"
