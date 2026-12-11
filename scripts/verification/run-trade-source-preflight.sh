#!/usr/bin/env bash
# 仅以合成数据验来源复核、本人待审点查和原审核另存样板，并从原工作显式送审纯文案和图文；不批准或外发。
set -euo pipefail
cd "$(dirname "$0")/../.."
work="$(mktemp -d "${TMPDIR:-/tmp}/bk-source-preflight.XXXXXXXX")"
id="trade-source-${work##*.}"
listing="listing-master-service/target/local-draft-$id.classpath"
marketing="marketing-content-service/target/local-draft-$id.classpath"
cleanup() {
    rm -f -- "$listing" "$marketing"
    rmdir -- "$work"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
"${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl listing-master-service,marketing-content-service -am test \
    '-Dtest=LocalDraftProviderClasspathTest' -Dsurefire.failIfNoSpecifiedTests=false "-DlocalDraftRehearsalId=$id"
test -s "$listing"
test -s "$marketing"
"${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl agent-service -am test \
    '-Dtest=SupervisedTradeSourceLocalRehearsalTest' -Dsurefire.failIfNoSpecifiedTests=false "-DlocalTradePreflightId=$id"
