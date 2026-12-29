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
case_mq=()
if [[ -n "${PUBLICATION_CASE_MQ_TEST_TOPIC:-}" ]]; then
    namesrv="${PUBLICATION_CASE_MQ_TEST_NAMESRV:-127.0.0.1:19876}"
    [[ "$namesrv" =~ ^127\.0\.0\.1:[0-9]{4,5}$ && "$PUBLICATION_CASE_MQ_TEST_TOPIC" =~ ^bk-marketing-publication-it-[A-Za-z0-9_-]{1,65}$ ]] || exit 64
    case_mq=(-DtradeCaseMqRehearsal=true "-DpublicationMqTestNamesrv=$namesrv" "-DpublicationMqTestTopic=$PUBLICATION_CASE_MQ_TEST_TOPIC")
fi

"${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl gateway,listing-master-service,marketing-content-service -am test \
    '-Dtest=com.bkanent.gateway.filter.LocalTradeGatewayClasspathTest,com.bkanent.listing.a2a.LocalDraftProviderClasspathTest,com.bkanent.marketing.campaign.TradeMarketingDraftHttpTest#actualListingApprovalAndTransferDriveTheSameMarketingDraftAcrossProcesses' \
    -Dsurefire.failIfNoSpecifiedTests=false "-DlocalDraftRehearsalId=$id" -DtradeMarketingRehearsal=true -DtradeGatewayRehearsal=true \
    "${case_mq[@]}" | tee "$work/maven.log"
if [ ! -s "$classpath" ] || [ ! -s "$gateway_classpath" ] || ! grep -qx 'TRADE_GATEWAY_REHEARSAL_OK' "$work/maven.log" || ! grep -qx 'TRADE_MARKETING_REHEARSAL_OK' "$work/maven.log" || ! grep -qx 'TRADE_REAL_INDEPENDENT_VOID_CURRENT_CASE_CLOSED_OK' "$work/maven.log"; then
    echo 'Trade Marketing rehearsal did not execute or did not reach its assertions' >&2
    exit 1
fi

if [[ ${#case_mq[@]} -gt 0 ]] && ! grep -qx 'COMPLETED_CASE_ROCKETMQ_ACK_READBACK_OK' "$work/maven.log"; then
    echo 'Trade case MQ did not reach the isolated broker read-back assertions' >&2
    exit 1
fi
