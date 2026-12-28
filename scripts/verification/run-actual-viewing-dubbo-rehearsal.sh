#!/usr/bin/env bash
# Run the synthetic native Dubbo Customer-to-Listing rehearsal. No external service is used.
set -euo pipefail
cd "$(dirname "$0")/../.."
work="$(mktemp -d "${TMPDIR:-/tmp}/bk-viewing-dubbo.XXXXXXXX")"
id="actual-dubbo-${work##*.}"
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

"${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl listing-master-service,customer-service -am test \
    '-Dtest=com.bkanent.listing.a2a.LocalDraftProviderClasspathTest,com.bkanent.customer.service.CustomerActualViewingTest#signedCustomerWritesTravelAcrossNativeDubboAndObserveSigningAndTransfer,com.bkanent.customer.service.CustomerTemporaryActualViewingTest#temporaryBuyerUsesNativeListingSourceWithoutFormalProfileOrInquiry+nativeBeijingBoundaryRequiresReasonAndDoesNotCountAnomaly,com.bkanent.customer.service.CustomerTemporaryBuyerLinkTest,com.bkanent.customer.service.ViewingHistoryReviewSignedHttpTest' \
    -Dsurefire.failIfNoSpecifiedTests=false "-DlocalDraftRehearsalId=$id" -DactualViewingDubboRehearsal=true -DsalesRelistMonthNativeRehearsal=true \
    | tee "$work/maven.log"
if [ ! -s "$classpath" ] || ! grep -qx 'ACTUAL_VIEWING_DUBBO_REHEARSAL_OK' "$work/maven.log" \
    || ! grep -qx 'TEMPORARY_ACTUAL_VIEWING_DUBBO_REHEARSAL_OK' "$work/maven.log" \
    || ! grep -qx 'RELISTED_GAP_REAL_NATIVE_PRIOR_MONTH_REPORT_ONLY_ONCE_OK' "$work/maven.log" \
    || ! grep -qx 'BEIJING_ACTUAL_VIEWING_DUBBO_REHEARSAL_OK' "$work/maven.log" \
    || ! grep -qx 'TEMPORARY_VIEWING_FEEDBACK_DUBBO_REHEARSAL_OK' "$work/maven.log" \
    || ! grep -qx 'ARCHIVED_APPOINTMENT_HISTORY_DUBBO_REHEARSAL_OK' "$work/maven.log" \
    || ! grep -qx 'ARCHIVED_COMBINED_TIMELINE_DUBBO_REHEARSAL_OK' "$work/maven.log"; then
    echo 'Customer-to-Listing Dubbo rehearsal did not finish all required scenarios' >&2
    exit 1
fi
