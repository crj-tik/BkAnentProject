#!/usr/bin/env bash
# Run the synthetic two-JVM signing -> transfer -> Marketing test. No external service is used.
set -euo pipefail
cd "$(dirname "$0")/../.."
work="$(mktemp -d "${TMPDIR:-/tmp}/bk-trade-rehearsal.XXXXXXXX")"
id="trade-market-${work##*.}"
classpath="listing-master-service/target/local-draft-${id}.classpath"
if [ -e "$classpath" ]; then
    rmdir "$work"
    echo 'Unexpected existing Listing fixture ID' >&2
    exit 1
fi
cleanup() {
    rm -f -- "$classpath" "$work/maven.log"
    rmdir -- "$work"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

"${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl listing-master-service,marketing-content-service -am test \
    '-Dtest=com.bkanent.listing.a2a.LocalDraftProviderClasspathTest,com.bkanent.marketing.campaign.TradeMarketingDraftHttpTest#actualListingApprovalAndTransferDriveTheSameMarketingDraftAcrossProcesses' \
    -Dsurefire.failIfNoSpecifiedTests=false "-DlocalDraftRehearsalId=$id" -DtradeMarketingRehearsal=true \
    | tee "$work/maven.log"
if [ ! -s "$classpath" ] || ! grep -qx 'TRADE_MARKETING_REHEARSAL_OK' "$work/maven.log"; then
    echo 'Trade Marketing rehearsal did not execute or did not reach its assertions' >&2
    exit 1
fi
