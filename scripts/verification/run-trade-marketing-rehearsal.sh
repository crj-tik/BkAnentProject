#!/usr/bin/env bash
# 在隔离进程联验买卖交易、营销续作与网关签名；不调用外部环境。
set -euo pipefail
cd "$(dirname "$0")/../.."
work="$(mktemp -d "${TMPDIR:-/tmp}/bk-trade-rehearsal.XXXXXXXX")"
id="trade-market-${work##*.}"
classpath="listing-master-service/target/local-draft-${id}.classpath"
gateway_classpath="gateway/target/local-draft-${id}.classpath"
if [ -e "$classpath" ] || [ -e "$gateway_classpath" ]; then
    rmdir "$work"
    echo 'Unexpected existing Listing fixture ID' >&2
    exit 1
fi
cleanup() {
    rm -f -- "$classpath" "$gateway_classpath" "$work/maven.log"
    rmdir -- "$work"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

"${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl gateway,listing-master-service,marketing-content-service -am test \
    '-Dtest=com.bkanent.gateway.filter.LocalTradeGatewayClasspathTest,com.bkanent.listing.a2a.LocalDraftProviderClasspathTest,com.bkanent.marketing.campaign.TradeMarketingDraftHttpTest#actualListingApprovalAndTransferDriveTheSameMarketingDraftAcrossProcesses' \
    -Dsurefire.failIfNoSpecifiedTests=false "-DlocalDraftRehearsalId=$id" -DtradeMarketingRehearsal=true -DtradeGatewayRehearsal=true \
    | tee "$work/maven.log"
if [ ! -s "$classpath" ] || [ ! -s "$gateway_classpath" ] || ! grep -qx 'TRADE_GATEWAY_REHEARSAL_OK' "$work/maven.log" || ! grep -qx 'TRADE_MARKETING_REHEARSAL_OK' "$work/maven.log"; then
    echo 'Trade Marketing rehearsal did not execute or did not reach its assertions' >&2
    exit 1
fi
