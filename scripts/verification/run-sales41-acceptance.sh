#!/usr/bin/env bash
# 销售4.1开发分层联验：现行真实业务/授权入口，独立合成数据；不连接真实目标或外部系统。
set -euo pipefail
cd "$(dirname "$0")/../.."
export DUBBO_IP_TO_BIND=::1 DUBBO_IP_TO_REGISTRY=::1
# 若调用者已有真实/其他任务Broker参数，本脚本不能复用；经营事件只使用受控运输。
unset PUBLICATION_CASE_MQ_TEST_TOPIC PUBLICATION_CASE_MQ_TEST_NAMESRV
python3 scripts/deploy/test_init_manifest.py
python3 scripts/deploy/test_listing_commission_rate_config.py
python3 scripts/deploy/test_listing_commission_refund_config.py
python3 scripts/deploy/test_owner_guest_config.py
python3 scripts/deploy/test_platform_operations_authorization.py
# 当前静态目标模板必须与实际Java纯角色/A2A明确登记契约一致。
"${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl auth-service,agent-service -am \
  '-Dtest=PlatformOperationsCallerConfigurationTest,OfficialA2aAgentClientTest' -Dsurefire.failIfNoSpecifiedTests=false test
bash scripts/verification/run-actual-viewing-dubbo-rehearsal.sh "$@"
bash scripts/verification/run-sales41-transaction-report-acceptance.sh "$@"
bash scripts/verification/run-trade-marketing-rehearsal.sh "$@"
# 同笔Gateway营销作废与另一次真实复挂牌各有明确边界，不用普通ON_SALE字段伪造恢复。
"${MAVEN_BIN:-mvn}" -B -ntp "$@" -pl listing-master-service -am \
  '-Dtest=ListingSigningRegistrationTest#privateTransferOriginalsAndIndependentVoidAreActualSignedVersionedWorkflow+onlyAnApprovedRelistAfterExactTerminationReopensBothAppointmentKinds,ListingCompletedTransferVoidLedgerTest#actualCandidateAndScopedTradeBasisExcludeOnlyConfirmedVoid' \
  -Dsurefire.failIfNoSpecifiedTests=false test
bash scripts/verification/run-owner-trade-interview-rehearsal.sh "$@"
printf '%s\n' 'SALES41_ACTUAL_LINKED_ISOLATED_ACCEPTANCE_OK'
