#!/usr/bin/env bash
set -euo pipefail
mode="${1:---source-only}"
ucid45_probe="${BK_UCID45_CUTOVER_NATIVE:-0}"
[[ $# -le 1 && ( "$mode" == --source-only || "$mode" == --case-rights || "$mode" == --case-mq || "$mode" == --actual-sale-mq || "$mode" == --actual-sale-mq-mysql-marketing || "$mode" == --actual-sale-mq-mysql-listing-marketing || "$mode" == --actual-sale-mq-mysql-business || "$mode" == --actual-sale-mq-mysql-auth || "$mode" == --actual-sale-mq-mysql-full || "$mode" == --actual-sale-mq-mysql-cold-api || "$mode" == --actual-sale-mq-mysql-rollback ) ]] || exit 64
cd "$(dirname "$0")/../.."
umask 077
store_save_probe="${BK_STORE_SAVE_BASELINE_PROBE:-0}"
application_v2_probe="${BK_PUBLICATION_APPLICATION_V2_NATIVE:-0}"
[[ "$application_v2_probe" == 0 || ( "$application_v2_probe" == 1 && "$mode" == --source-only && "$store_save_probe" == 1 ) ]] || exit 64
application_v2_queue_probe="${BK_PUBLICATION_APPLICATION_V2_QUEUE_NATIVE:-0}"
[[ "$application_v2_queue_probe" == 0 || ( "$application_v2_queue_probe" == 1 && "$application_v2_probe" == 1 ) ]] || exit 64
application_v2_loss_probe="${BK_PUBLICATION_APPLICATION_V2_LOSS_NATIVE:-0}"
[[ "$application_v2_loss_probe" == 0 || ( "$application_v2_loss_probe" == 1 && "$application_v2_queue_probe" == 1 ) ]] || exit 64
application_v2_restore_probe="${BK_PUBLICATION_APPLICATION_V2_SITE_RESTORE_NATIVE:-0}"
[[ "$application_v2_restore_probe" == 0 || ( "$application_v2_restore_probe" == 1 && "$application_v2_loss_probe" == 1 ) ]] || exit 64
store_save_witness_probe="${BK_HANDOFF_STORE_SAVE_WITNESS_PROBE:-0}"
[[ "$store_save_witness_probe" == 0 || ( "$store_save_witness_probe" == 1 && "$store_save_probe" == 1 ) ]] || exit 64
[[ "$store_save_probe" == 0 || ( "$store_save_probe" == 1 && "$mode" == --source-only ) ]] || exit 64
registration_day_probe="${BK_LISTING_REGISTRATION_DAY_STORE_PROBE:-0}"
viewing_month_probe="${BK_VIEWING_MONTH_PROBE:-0}"
[[ "$viewing_month_probe" == 0 || ( "$viewing_month_probe" == 1 && "$registration_day_probe" == 1 && "$mode" == --source-only ) ]] || exit 64
viewing_month_guard_probe="${BK_VIEWING_MONTH_GUARD_PROBE:-0}"
[[ "$viewing_month_guard_probe" == 0 || ( "$viewing_month_guard_probe" == 1 && "$viewing_month_probe" == 1 && -r "${BK_VIEWING_MONTH_BASELINE_CUSTOMER_JAR:-}" ) ]] || exit 64
own_viewing_month_probe="${BK_OWN_VIEWING_MONTH_PROBE:-0}"
[[ "$own_viewing_month_probe" == 0 || ( "$own_viewing_month_probe" == 1 && "$viewing_month_probe" == 1
    && "$viewing_month_guard_probe" == 0 ) ]] || exit 64
relist_owner_probe="${BK_RELIST_OWNER_REVISION_PROBE:-0}"
[[ "$relist_owner_probe" == 0 || ( "$relist_owner_probe" == 1 && "$registration_day_probe" == 1 && "$mode" == --source-only ) ]] || exit 64
inquiry_day_probe="${BK_CUSTOMER_INQUIRY_DAY_STORE_PROBE:-0}"
inquiry_status_origin_probe="${BK_INQUIRY_STATUS_ORIGIN_PROBE:-0}"
[[ "$inquiry_status_origin_probe" == 0 || ( "$inquiry_status_origin_probe" == 1 && "$inquiry_day_probe" == 1 && "$registration_day_probe" == 1 && "$mode" == --source-only ) ]] || exit 64
formal_appointment_day_probe="${BK_FORMAL_APPOINTMENT_DAY_STORE_PROBE:-0}"
[[ "$formal_appointment_day_probe" == 0 || ( "$formal_appointment_day_probe" == 1 && "$registration_day_probe" == 1
     && "$inquiry_day_probe" == 0 && "$mode" == --source-only ) ]] || exit 64
[[ "$inquiry_day_probe" == 0 || ( "$inquiry_day_probe" == 1 && "$registration_day_probe" == 1 && "$mode" == --source-only ) ]] || exit 64
signing_draft_day_probe="${BK_SIGNING_DRAFT_DAY_STORE_PROBE:-0}"
transfer_first_day_probe="${BK_TRANSFER_FIRST_DAY_STORE_PROBE:-0}"
transfer_correction_day_probe="${BK_TRANSFER_CORRECTION_DAY_STORE_PROBE:-0}"
single_signing_submit_day_probe="${BK_SINGLE_SIGNING_SUBMIT_DAY_STORE_PROBE:-0}"
dual_registration_day_probe="${BK_DUAL_REGISTRATION_DAY_STORE_PROBE:-0}"
single_resubmit_day_probe="${BK_SINGLE_RESUBMIT_DAY_STORE_PROBE:-0}"
dual_resubmit_day_probe="${BK_DUAL_RESUBMIT_DAY_STORE_PROBE:-0}"
[[ "$dual_resubmit_day_probe" == 0 || ( "$dual_resubmit_day_probe" == 1 && "$dual_registration_day_probe" == 1 ) ]] || exit 64
[[ "$single_resubmit_day_probe" == 0 || ( "$single_resubmit_day_probe" == 1 && "$registration_day_probe" == 1 && "$signing_draft_day_probe" == 0 && "$transfer_first_day_probe" == 0 && "$transfer_correction_day_probe" == 0 && "$single_signing_submit_day_probe" == 0 && "$dual_registration_day_probe" == 0 ) ]] || exit 64
[[ "$dual_registration_day_probe" == 0 || ( "$dual_registration_day_probe" == 1 && "$registration_day_probe" == 1 && "$signing_draft_day_probe" == 0 && "$transfer_first_day_probe" == 0 && "$transfer_correction_day_probe" == 0 && "$single_signing_submit_day_probe" == 0 ) ]] || exit 64
[[ "$single_signing_submit_day_probe" == 0 || ( "$single_signing_submit_day_probe" == 1 && "$registration_day_probe" == 1 && "$signing_draft_day_probe" == 0 && "$transfer_first_day_probe" == 0 && "$transfer_correction_day_probe" == 0 ) ]] || exit 64
[[ "$transfer_correction_day_probe" == 0 || ( "$transfer_correction_day_probe" == 1 && "$registration_day_probe" == 1 && "$signing_draft_day_probe" == 0 && "$transfer_first_day_probe" == 0 ) ]] || exit 64
[[ "$transfer_first_day_probe" == 0 || ( "$transfer_first_day_probe" == 1 && "$registration_day_probe" == 1 && "$signing_draft_day_probe" == 0 ) ]] || exit 64
[[ "$signing_draft_day_probe" == 0 || ( "$signing_draft_day_probe" == 1 && "$registration_day_probe" == 1 ) ]] || exit 64
[[ "$registration_day_probe" == 0 || ( "$registration_day_probe" == 1 && "$mode" == --source-only ) ]] || exit 64
root="$PWD"
p="$root/scripts/verification"
promotion76_native="${BK_MARKETING_PROMOTION_AUTH_NATIVE:-0}"
promotion76_text_only="${BK_MARKETING_PROMOTION_TEXT_NATIVE:-0}"
[[ "$promotion76_native" == 0 || ( "$promotion76_native" == 1 && "$application_v2_queue_probe" == 1 && "$application_v2_loss_probe" == 0 ) ]] || exit 64
[[ "$promotion76_text_only" == 0 || ( "$promotion76_text_only" == 1 && "$promotion76_native" == 1 ) ]] || exit 64
studio44_direct_write="${BK_STUDIO44_DIRECT_WRITE_NATIVE:-0}"
[[ "$studio44_direct_write" == 0 || ( "$studio44_direct_write" == 1 && "$promotion76_native" == 1 && "$mode" == --source-only ) ]] || exit 64
studio54_pagination="${BK_STUDIO54_PAGINATION_NATIVE:-0}"
studio41_approval_binding="${BK_STUDIO41_APPROVAL_BINDING_NATIVE:-0}"
[[ "$studio54_pagination" == 0 || ( "$studio54_pagination" == 1 && "$studio44_direct_write" == 0 &&
    "$studio41_approval_binding" == 0 && "$promotion76_native" == 1 && "$mode" == --source-only ) ]] || exit 64
[[ "$studio41_approval_binding" == 0 || ( "$studio41_approval_binding" == 1 && "$promotion76_native" == 1 &&
    "$promotion76_text_only" == 1 && "$studio44_direct_write" == 0 && "$mode" == --source-only ) ]] || exit 64
if [[ "$studio41_approval_binding" == 1 ]]; then
    studio41_old_jar="$(realpath "${BK_STUDIO41_OLD_AGENT_JAR:?提供 5d8f265 原封签 Agent 制品}")"
    [[ -f "$studio41_old_jar" && "${BK_STUDIO41_OLD_AGENT_SHA:-}" =~ ^[0-9a-f]{64}$ ]] || exit 66
    [[ "$(sha256sum "$studio41_old_jar" | cut -d' ' -f1)" == "$BK_STUDIO41_OLD_AGENT_SHA" &&
       "$studio41_old_jar" != "$(realpath agent-service/target/agent-service-1.0.0-SNAPSHOT.jar)" ]] || exit 66
fi
if [[ "$promotion76_native" == 1 ]]; then source "$p/packaged-promotion76-native.sh"; fi
native_marketing=false
native_listing=false
native_customer=false
native_auth=false
native_internal=false
case_findings="${BK_CASE_FINDINGS_PROBE:-0}"
case_double_image="${BK_CASE_DOUBLE_IMAGE_PROBE:-0}"
case_group_replacement="${BK_CASE_GROUP_REPLACEMENT_PROBE:-0}"
case_group_pending="${BK_CASE_SUPERVISOR_GROUP_PENDING_PROBE:-0}"
case_group_submit="${BK_CASE_SUPERVISOR_GROUP_SUBMIT_PROBE:-0}"
case_group_decide="${BK_CASE_SUPERVISOR_GROUP_DECIDE_PROBE:-0}"
case_private_import="${BK_PRIVATE_IMAGE_IMPORT_PROBE:-0}"
if [[ "$case_private_import" == 1 && "$mode" != --actual-sale-mq-mysql-full ]]; then exit 64; fi
case_group_queue_loss="${BK_CASE_GROUP_QUEUE_LOSS_PROBE:-0}"
appointment_inbox="${BK_LISTING_APPOINTMENT_INBOX_PROBE:-0}"
[[ "$appointment_inbox" == 0 || ( "$appointment_inbox" == 1 && "$mode" == --actual-sale-mq-mysql-auth ) ]] || exit 64
viewing_inbox_chain="${BK_VIEWING_INBOX_CHAIN_PROBE:-0}"
[[ "$viewing_inbox_chain" == 0 || ( "$viewing_inbox_chain" == 1 && "$mode" == --source-only
    && "$appointment_inbox" == 0 && "$registration_day_probe" == 0 ) ]] || exit 64
exact_viewing_anomaly="${BK_VIEWING_EXACT_ANOMALY_NATIVE:-0}"
[[ "$exact_viewing_anomaly" == 0 || ( "$exact_viewing_anomaly" == 1 && "$viewing_inbox_chain" == 1 ) ]] || exit 64
[[ "${BK_VIEWING_MONTH_FULL_CHAIN:-0}" == 0 || ( "${BK_VIEWING_MONTH_FULL_CHAIN:-0}" == 1 && "$exact_viewing_anomaly" == 1 && "${BK_VIEWING_EXACT_ANOMALY_ONLY:-0}" == 1 ) ]] || exit 64
independent_text_probe="${BK_INDEPENDENT_TEXT_DRAFT_PROBE:-0}"
handoff_participant_probe="${BK_HANDOFF_PARTICIPANT_GATEWAY_PROBE:-0}"
handoff_admin_probe="${BK_HANDOFF_ADMIN_GATEWAY_PROBE:-0}"
hr_ingress_probe="${BK_HANDOFF_HR_GATEWAY_PROBE:-0}"
hr_managed_default_off_probe="${BK_HANDOFF_HR_RUNTIME_DEFAULT_OFF:-0}"
hr_complete_probe="${BK_HANDOFF_HR_COMPLETE_NATIVE:-0}"
hr_nonempty_probe="${BK_HANDOFF_HR_NONEMPTY_NATIVE:-0}"
hr_linked_probe="${BK_HANDOFF_HR_LINKED_SAVE_NATIVE:-0}"
hr_combined_probe="${BK_HANDOFF_HR_COMBINED_NATIVE:-0}"
hr_repeat_probe="${BK_HANDOFF_HR_SUCCESSOR_REUSE_NATIVE:-0}"
hr_role111_capacity="${BK_CUSTOMER_ROLE111_CAPACITY_NATIVE:-0}"
hr_role111_coexist="${BK_CUSTOMER_ROLE111_ROLE_MODE_NATIVE:-0}"
customer_role11_probe="${BK_CUSTOMER_ROLE11_NATIVE:-0}"
customer_match12_probe="${BK_CUSTOMER_MATCH12_NATIVE:-0}"
customer_identity13_probe="${BK_CUSTOMER_IDENTITY13_NATIVE:-0}"
customer_mobile14_probe="${BK_CUSTOMER_MOBILE14_NATIVE:-0}"
customer_person15_probe="${BK_CUSTOMER_PERSON15_NATIVE:-0}"
customer_role16_probe="${BK_CUSTOMER_ROLE16_NATIVE:-0}"
customer_role17_probe="${BK_CUSTOMER_ROLE17_NATIVE:-0}"
customer_role18_probe="${BK_CUSTOMER_ROLE18_NATIVE:-0}"
customer_role19_probe="${BK_CUSTOMER_ROLE19_NATIVE:-0}"
customer_role110_probe="${BK_CUSTOMER_ROLE110_NATIVE:-0}"
[[ "$customer_role110_probe" == 0 || ( "$customer_role110_probe" == 1 && "$customer_role19_probe" == 0 ) ]] || exit 64
if [[ "$customer_role110_probe" == 1 ]]; then customer_role19_probe=1; fi
[[ "$customer_role19_probe" == 0 || ( "$customer_role19_probe" == 1 && "$customer_role18_probe" == 0 ) ]] || exit 64
if [[ "$customer_role19_probe" == 1 ]]; then customer_role18_probe=1; fi
[[ "$customer_role18_probe" == 0 || ( "$customer_role18_probe" == 1 && "$customer_role17_probe" == 0 ) ]] || exit 64
if [[ "$customer_role18_probe" == 1 ]]; then customer_role17_probe=1; fi
[[ "$customer_role17_probe" == 0 || ( "$customer_role17_probe" == 1 && "$customer_role16_probe" == 0
    && "$customer_person15_probe" == 0 && "$customer_mobile14_probe" == 0 && "$customer_identity13_probe" == 0 && "$customer_match12_probe" == 0 ) ]] || exit 64
if [[ "$customer_role17_probe" == 1 ]]; then customer_role16_probe=1; fi
[[ "$customer_role16_probe" == 0 || ( "$customer_role16_probe" == 1 && "$customer_person15_probe" == 0
   && "$customer_mobile14_probe" == 0 && "$customer_identity13_probe" == 0 && "$customer_match12_probe" == 0 ) ]] || exit 64
if [[ "$customer_role16_probe" == 1 ]]; then customer_person15_probe=1; fi
[[ "$customer_person15_probe" == 0 || ( "$customer_person15_probe" == 1 && "$customer_mobile14_probe" == 0
   && "$customer_identity13_probe" == 0 && "$customer_match12_probe" == 0 ) ]] || exit 64
# 新统一登记和已验1.3的旧路径按顺序在同一独占四应用验收。
if [[ "$customer_person15_probe" == 1 ]]; then customer_identity13_probe=1; fi
[[ "$customer_mobile14_probe" == 0 || ( "$customer_mobile14_probe" == 1 && "$customer_identity13_probe" == 0 && "$customer_match12_probe" == 0 ) ]] || exit 64
# 只复用已验证的四应用独占运行身份/startup，不运行 1.2 匹配或 1.3 归档。
if [[ "$customer_mobile14_probe" == 1 ]]; then customer_match12_probe=1; fi
[[ "$customer_identity13_probe" == 0 || ( "$customer_identity13_probe" == 1 && "$customer_match12_probe" == 0 ) ]] || exit 64
# 复用已验证的四应用独占 MySQL/Redis、真实 Auth 自身身份与原生启动配置，不重复 1.2 业务。
if [[ "$customer_identity13_probe" == 1 ]]; then customer_match12_probe=1; fi
[[ "$customer_match12_probe" == 0 || ( "$customer_match12_probe" == 1 && "$mode" == --source-only
    && "$hr_repeat_probe" == 0 && "$hr_complete_probe" == 0 && "$store_save_probe" == 0
    && "$ucid45_probe" == 0 && "$registration_day_probe" == 0 ) ]] || exit 64
customer_role17_hr_probe="${BK_CUSTOMER_ROLE17_HR_NATIVE:-0}"
customer_role110_hr_probe="${BK_CUSTOMER_ROLE110_HR_NATIVE:-0}"
[[ "$hr_role111_capacity" == 0 || ( "$hr_role111_capacity" == 1 && "$mode" == --source-only && "$hr_combined_probe" == 1 && ( "${BK_CUSTOMER_ROLE111_NATIVE:-0}" == 1 || "$customer_role110_hr_probe" == 1 ) ) ]] || exit 64
[[ "$hr_role111_coexist" == 0 || ( "$hr_role111_coexist" == 1 && "$mode" == --source-only && ( "${BK_CUSTOMER_ROLE111_NATIVE:-0}" == 1 || ( "$customer_role110_hr_probe" == 1 && "${BK_SALES22_WAITLIST_NATIVE:-0}" == 1 ) ) ) ]] || exit 64
[[ "$customer_role110_hr_probe" == 0 || ( "$customer_role110_hr_probe" == 1 && "${BK_CUSTOMER_ROLE18_HR_NATIVE:-0}" == 1 ) ]] || exit 64
customer_role18_hr_probe="${BK_CUSTOMER_ROLE18_HR_NATIVE:-0}"
[[ "$customer_role18_hr_probe" == 0 || ( "$customer_role18_hr_probe" == 1 && "$customer_role17_hr_probe" == 0 ) ]] || exit 64
if [[ "$customer_role18_hr_probe" == 1 ]]; then customer_role17_hr_probe=1; fi
[[ "$customer_role17_hr_probe" == 0 || ("$customer_role17_hr_probe" == 1 && "$customer_role11_probe" == 1
    && "$hr_repeat_probe" == 1 && "$hr_combined_probe" == 1 && "$mode" == --source-only) ]] || exit 64
customer_role11_migration_only="${BK_CUSTOMER_ROLE11_MIGRATION_ONLY:-0}"
[[ "$customer_role11_probe" == 0 || ( "$customer_role11_probe" == 1 && "$hr_repeat_probe" == 1
    && "$mode" == --source-only && "$hr_complete_probe" == 1 ) ]] || exit 64
[[ "$customer_role11_migration_only" == 0 || ( "$customer_role11_migration_only" == 1
    && "$customer_role11_probe" == 1 ) ]] || exit 64
hr_v2_publication_probe="${BK_HANDOFF_HR_PUBLICATION_V2_NATIVE:-0}"
sales22_waitlist_probe="${BK_SALES22_WAITLIST_NATIVE:-0}"
[[ "$sales22_waitlist_probe" == 0 || ( "$sales22_waitlist_probe" == 1 && "$hr_repeat_probe" == 1 && "$mode" == --source-only ) ]] || exit 64
hr_repeat_visibility_only="${BK_HANDOFF_HR_REPEAT_VISIBILITY_ONLY:-0}"
[[ "$hr_repeat_visibility_only" == 0 || ( "$hr_repeat_visibility_only" == 1 && "$hr_repeat_probe" == 1 ) ]] || exit 64
hr_station_rights_probe="${BK_HANDOFF_HR_STATION_SIGNING_RIGHTS_NATIVE:-0}"
hr_shared_root_probe="${BK_HANDOFF_HR_SHARED_ROOT_NATIVE:-0}"
hr_legacy_work_grant_probe="${BK_WORK_GRANT_LEGACY_NATIVE:-0}"
hr_multimember_probe="${BK_HANDOFF_HR_MULTIMEMBER_NATIVE:-0}"
hr_multi_listings_probe="${BK_HANDOFF_HR_MULTI_LISTINGS_NATIVE:-0}"
hr_store_continuation_probe="${BK_HANDOFF_HR_STORE_CONTINUATION_NATIVE:-0}"
hr_store_original_review_probe="${BK_HANDOFF_HR_ORIGINAL_STORE_REVIEW_NATIVE:-0}"
hr_store_first_image_probe="${BK_HANDOFF_HR_STORE_FIRST_IMAGE_REVIEW_NATIVE:-0}"
[[ "$hr_store_first_image_probe" == 0 || ( "$hr_store_first_image_probe" == 1 && "$hr_store_original_review_probe" == 1
    && "$hr_complete_probe" == 1 && "$mode" == --source-only && "$application_v2_probe" == 0 ) ]] || exit 64
hr_completed_trade_probe="${BK_HANDOFF_HR_COMPLETED_TRADE_NATIVE:-0}"
hr_internal_case_mq_probe="${BK_HANDOFF_HR_INTERNAL_CASE_MQ_NATIVE:-0}"
hr_internal_case_group_mq_probe="${BK_HANDOFF_HR_INTERNAL_CASE_GROUP_MQ_NATIVE:-0}"
hr_site_display_probe="${BK_HANDOFF_HR_SITE_DISPLAY_NATIVE:-0}"
hr_trade_void_probe="${BK_COMPLETED_TRADE_VOID_NATIVE:-0}"
[[ "$hr_trade_void_probe" == 0 || ( "$hr_trade_void_probe" == 1 && "$hr_internal_case_group_mq_probe" == 1
    && "$hr_site_display_probe" == 0 && "$application_v2_probe" == 0 && "$mode" == --source-only ) ]] || exit 64
[[ "$hr_site_display_probe" == 0 || ( "$hr_site_display_probe" == 1 && "$hr_store_original_review_probe" == 1 &&
    "$hr_complete_probe" == 1 && "$hr_internal_case_mq_probe" == 0 && "$hr_completed_trade_probe" == 0 &&
    "$hr_legacy_work_grant_probe" == 0 && "$application_v2_probe" == 0 && "$mode" == --source-only ) ]] || exit 64
[[ "$hr_internal_case_group_mq_probe" == 0 || ( "$hr_internal_case_group_mq_probe" == 1 && "$hr_internal_case_mq_probe" == 1 ) ]] || exit 64
[[ "$hr_internal_case_mq_probe" == 0 || ( "$hr_internal_case_mq_probe" == 1 && "$hr_completed_trade_probe" == 1 &&
    "$hr_complete_probe" == 1 && "$mode" == --source-only && -n "${ROCKETMQ_HOME:-}" ) ]] || exit 64
[[ "$hr_completed_trade_probe" == 0 || ( "$hr_completed_trade_probe" == 1 && "$hr_store_original_review_probe" == 1 ) ]] || exit 64
[[ "$hr_store_original_review_probe" == 0 || ( "$hr_store_original_review_probe" == 1 && "$hr_store_continuation_probe" == 1 ) ]] || exit 64
[[ "$hr_store_continuation_probe" == 0 || ( "$hr_store_continuation_probe" == 1 && "$hr_multi_listings_probe" == 1 ) ]] || exit 64
[[ "$hr_multi_listings_probe" == 0 || ( "$hr_multi_listings_probe" == 1 && "$hr_multimember_probe" == 1 ) ]] || exit 64
[[ "$hr_multimember_probe" == 0 || ( "$hr_multimember_probe" == 1 && "$hr_shared_root_probe" == 1 && "$mode" == --source-only ) ]] || exit 64
[[ "$hr_shared_root_probe" == 0 || ( "$hr_shared_root_probe" == 1 && "$hr_combined_probe" == 1 && "$hr_station_rights_probe" == 0 && "$mode" == --source-only ) ]] || exit 64
[[ "$hr_legacy_work_grant_probe" == 0 || ( "$hr_legacy_work_grant_probe" == 1 && "$hr_shared_root_probe" == 1
    && "$hr_multimember_probe" == 0 && "$hr_internal_case_mq_probe" == 0 && "$mode" == --source-only ) ]] || exit 64
hr_dual_pending_probe="${BK_HANDOFF_HR_ORIGINAL_DUAL_PENDING_NATIVE:-0}"
[[ "$hr_dual_pending_probe" == 0 || ( "$hr_dual_pending_probe" == 1 && "$hr_station_rights_probe" == 1 && "$mode" == --source-only ) ]] || exit 64
hr_station_precommit_probe="${BK_HANDOFF_HR_STATION_PRECOMMIT_NEGATIVE_NATIVE:-0}"
hr_derivative_manager_probe="${BK_HANDOFF_HR_DERIVATIVE_MANAGER_NATIVE:-0}"
hr_studio_domain_probe="${BK_HANDOFF_HR_STUDIO_DOMAIN_NATIVE:-0}"
[[ "$hr_studio_domain_probe" == 0 || ( "$hr_studio_domain_probe" == 1 && "$hr_derivative_manager_probe" == 1 &&
    "$application_v2_probe" == 0 && "$mode" == --source-only ) ]] || exit 64
[[ "$hr_derivative_manager_probe" == 0 || ( "$hr_derivative_manager_probe" == 1 && "$hr_station_rights_probe" == 1 &&
    "$hr_station_precommit_probe" == 0 && "$hr_dual_pending_probe" == 0 && "$mode" == --source-only ) ]] || exit 64
if [[ "$hr_station_precommit_probe" != 0 && "$hr_station_precommit_probe" != 1 ]] ||
   [[ "$hr_station_precommit_probe" == 1 && "$hr_station_rights_probe" != 1 ]]; then
    printf '%s\n' '站内作废前置负例必须使用同一隔离营销交接候选' >&2; exit 2
fi
[[ "$hr_repeat_probe" == 0 || ( "$hr_repeat_probe" == 1 && "$hr_combined_probe" == 1
    && "$hr_station_rights_probe" == 0 && "$hr_shared_root_probe" == 0 && "$hr_multimember_probe" == 0
    && "$hr_completed_trade_probe" == 0 && "$hr_site_display_probe" == 0 && "$mode" == --source-only ) ]] || exit 64
[[ "$hr_v2_publication_probe" == 0 || ( "$hr_v2_publication_probe" == 1 && "$hr_repeat_probe" == 1
    && "$hr_repeat_visibility_only" == 0 && "$sales22_waitlist_probe" == 0 && "$application_v2_probe" == 0
    && -n "${ROCKETMQ_HOME:-}" && "$mode" == --source-only ) ]] || exit 64
[[ "$hr_station_rights_probe" == 0 || ( "$hr_station_rights_probe" == 1 && "$hr_combined_probe" == 1 && "$mode" == --source-only ) ]] || exit 64
[[ "$hr_combined_probe" == 0 || ( "$hr_combined_probe" == 1 && "$hr_linked_probe" == 1 && "$mode" == --source-only ) ]] || exit 64
[[ "$hr_linked_probe" == 0 || ( "$hr_linked_probe" == 1 && "$hr_complete_probe" == 1 && "$hr_nonempty_probe" == 0 && "$mode" == --source-only ) ]] || exit 64
[[ "$hr_nonempty_probe" == 0 || ( "$hr_nonempty_probe" == 1 && "$hr_complete_probe" == 1 ) ]] || exit 64
[[ "$hr_complete_probe" == 0 || ( "$hr_complete_probe" == 1 && "$hr_ingress_probe" == 1 && "$mode" == --source-only ) ]] || exit 64
[[ "$hr_managed_default_off_probe" == 0 || ( "$hr_managed_default_off_probe" == 1 && "$store_save_probe" == 1
    && "$store_save_witness_probe" == 0 && "$hr_ingress_probe" == 0 && "$hr_complete_probe" == 0 && "$mode" == --source-only
    && "${BK_STORE_SAVE_TEST_STAGE:-prepare}" == prepare
    && "${BK_ONSALE_MQ_PROBE:-0}" == 0 && "${BK_SAME_HOUSE_MQ_PROBE:-0}" == 0 && -z "${BK_ONSALE_FRONTEND_DIR:-}"
    && "$(awk -F: 'NR>2 {gsub(/ /,"",$1);print $1}' /proc/net/dev)" == lo
    && -z "$(awk 'NR>1 && $1 != "lo" {print $1}' /proc/net/route)"
    && -z "$(awk 'NF && $NF != "lo" {print $NF}' /proc/net/ipv6_route)" ) ]] || exit 64
if [[ "$hr_complete_probe" == 1 ]]; then
    # 不进入 Broker、页面、外部账号或任何旧专项探针。现有 HR guard 再验证仅有 lo。
    [[ "${BK_ONSALE_MQ_PROBE:-0}" == 0 && "${BK_SAME_HOUSE_MQ_PROBE:-0}" == 0 &&
       "${BK_INDEPENDENT_TEXT_DEPARTMENT_PROBE:-0}" == 0 && "${BK_INDEPENDENT_TEXT_DEPARTMENT_QUEUE_PROBE:-0}" == 0 &&
       "$(awk 'NR>1 && $1 != "lo" {print $1}' /proc/net/route)" == "" &&
       "$(awk 'NF && $NF != "lo" {print $NF}' /proc/net/ipv6_route)" == "" ]] || exit 64
fi
if [[ "$hr_ingress_probe" != 0 ]]; then
    [[ "$hr_ingress_probe" == 1 && "$mode" == --source-only && "$independent_text_probe" == 0 && "$handoff_admin_probe" == 0
       && "$handoff_participant_probe" == 0 && "$registration_day_probe" == 0 && "$inquiry_day_probe" == 0 && "$store_save_probe" == 0
       && "$viewing_inbox_chain" == 0 && "$appointment_inbox" == 0 && "${BK_DERIVATIVE_INBOX_PROBE:-0}" == 0
       && "${BK_EXTERNAL_LOSS_INBOX_PROBE:-0}" == 0 && -z "${BK_ONSALE_FRONTEND_DIR:-}"
       && "$(awk -F: 'NR>2 {gsub(/ /,"",$1);print $1}' /proc/net/dev)" == lo ]] || exit 64
    # 复用现有本地原生五进程模式；分流到 HR 专用探针，不会跑纯文业务或 Broker。
    independent_text_probe=1
fi
if [[ "$handoff_admin_probe" == 1 ]]; then
    [[ "$handoff_participant_probe" == 0 && "$mode" == --source-only && "$registration_day_probe" == 0
        && "$inquiry_day_probe" == 0 && "$viewing_inbox_chain" == 0 && "${BK_DERIVATIVE_INBOX_PROBE:-0}" == 0 && "${BK_EXTERNAL_LOSS_INBOX_PROBE:-0}" == 0 && "$appointment_inbox" == 0 ]] || exit 64
    handoff_participant_probe=1
else
    [[ "$handoff_admin_probe" == 0 ]] || exit 64
fi
if [[ "$handoff_participant_probe" == 1 ]]; then
    # 复用无 Broker 的原生模式，不运行独立纯文业务。
    [[ "$mode" == --source-only && "$independent_text_probe" == 0 && -z "${BK_ONSALE_FRONTEND_DIR:-}" ]] || exit 64
    independent_text_probe=1
else
    [[ "$handoff_participant_probe" == 0 ]] || exit 64
fi
derivative_inbox="${BK_DERIVATIVE_INBOX_PROBE:-0}"
external_loss_inbox="${BK_EXTERNAL_LOSS_INBOX_PROBE:-0}"
if [[ "$external_loss_inbox" == 1 ]]; then
    [[ "$derivative_inbox" == 0 ]] || exit 64
    derivative_inbox=1
else
    [[ "$external_loss_inbox" == 0 ]] || exit 64
fi
[[ "$derivative_inbox" == 0 || ( "$derivative_inbox" == 1 && "$mode" == --source-only
    && "$viewing_inbox_chain" == 0 && "$appointment_inbox" == 0 && "$registration_day_probe" == 0 ) ]] || exit 64
derivative_site_probe="${BK_DERIVATIVE_SITE_G1_G2_NATIVE:-0}"
[[ "$derivative_site_probe" == 0 || ( "$derivative_site_probe" == 1 && "$derivative_inbox" == 1
    && "$external_loss_inbox" == 0 && "$application_v2_probe" == 1 && "$application_v2_queue_probe" == 0 ) ]] || exit 64
[[ "$independent_text_probe" == 0 || ( "$independent_text_probe" == 1 && "$mode" == --source-only
    && "$registration_day_probe" == 0 && "$viewing_inbox_chain" == 0 && "$derivative_inbox" == 0 && "$appointment_inbox" == 0 ) ]] || exit 64
[[ ( ( "$registration_day_probe" == 1 || "$viewing_inbox_chain" == 1 || "$derivative_inbox" == 1 || "$independent_text_probe" == 1 || "$store_save_probe" == 1 ) && "${BK_LISTING_ORIGIN_LOCAL_TCP:-0}" == 1 )
    || "$(awk -F: 'NR>2 {gsub(/ /,"",$1);print $1}' /proc/net/dev)" == lo ]]
# 本单隔离登记复用真实目录、建档及咨询归属；跳过原登记日专项入口。
if [[ "$handoff_admin_probe" == 1 ]]; then registration_day_probe=1; inquiry_day_probe=1; fi
# 月内联验不启动营销、Broker 或第三方通道；只复用站内通知应用。
if [[ "$viewing_inbox_chain" == 1 || "$derivative_inbox" == 1 || "$hr_trade_void_probe" == 1 || "$sales22_waitlist_probe" == 1 ]]; then appointment_inbox=1; fi
appointment_probe="${BK_CASE_APPOINTMENT_PROBE:-0}"
case_alternatives="${BK_CASE_ALTERNATIVES_PROBE:-0}"
case_selection="${BK_CASE_SELECTION_PROBE:-0}"
shared_draft="${BK_SHARED_DRAFT_UPGRADE_PROBE:-0}"
if [[ "$shared_draft" == 1 && "$mode" != --source-only ]]; then exit 64; fi
if [[ "$case_selection" == 1 ]]; then case_alternatives=1; fi
if [[ "$case_alternatives" == 1 && ( "$mode" != --actual-sale-mq-mysql-full || "$appointment_probe" == 1 ) ]]; then exit 64; fi
if [[ "$appointment_probe" == 1 && "$mode" != --actual-sale-mq-mysql-full ]]; then exit 64; fi
if [[ "$case_findings" == 1 && "$mode" != --actual-sale-mq-mysql-full ]]; then exit 64; fi
if [[ "$case_double_image" == 1 && "$mode" != --actual-sale-mq-mysql-full ]]; then
    [[ "$mode" == --actual-sale-mq-mysql-rollback && "$case_group_queue_loss" == 1 && "$case_group_pending" == 0 ]] || exit 64
fi
if [[ "$case_double_image" == 1 && "$case_findings" == 1 ]]; then exit 64; fi
if [[ "$case_group_replacement" != 0 ]]; then
    [[ "$case_double_image" == 1 && ( "$case_group_replacement" == 1 || "$case_group_replacement" == 2 ) ]] || exit 64
fi
if [[ "$case_group_pending" == 1 && "$case_double_image" != 1 ]]; then exit 64; fi
if [[ "$case_group_submit" == 1 && "$case_group_pending" != 1 ]]; then exit 64; fi
if [[ "$case_group_decide" == 1 && "$case_group_submit" != 1 ]]; then exit 64; fi
if [[ "$case_group_queue_loss" == 1 && ( "$case_double_image" != 1 || "$case_group_replacement" != 0 ) ]]; then exit 64; fi
onsale_mq_probe="${BK_ONSALE_MQ_PROBE:-0}"
# 在售支路只用独立空主题，不与过户、成交或其他专题共享发布事实。
if [[ "$onsale_mq_probe" != 0 ]]; then
    [[ "$onsale_mq_probe" == 1 && "$mode" == --actual-sale-mq-mysql-full && "$case_double_image" == 0
        && "$appointment_probe" == 0 && "$case_findings" == 0 && "$case_alternatives" == 0 && "$case_private_import" == 0 ]] || exit 64
fi
same_house_mq_probe="${BK_SAME_HOUSE_MQ_PROBE:-0}"
# 同房专项使用两条真实发布，不与其他专题的合成记录混跑。
if [[ "$same_house_mq_probe" != 0 ]]; then
    [[ "$same_house_mq_probe" == 1 && "$mode" == --actual-sale-mq-mysql-full
        && "$onsale_mq_probe" == 0 && "$case_double_image" == 0 && "$appointment_probe" == 0
        && "$case_findings" == 0 && "$case_alternatives" == 0 && "$case_private_import" == 0
        && "${BK_DRAFT_APPROVAL_RECOVERY_PROBE:-0}" == 0 && "${BK_DRAFT_RETURN_RESUBMIT_PROBE:-0}" == 0 ]] || exit 64
fi
onsale_revoke_probe="${BK_ONSALE_REVOKE_BEFORE_CONFIRM:-0}"
if [[ "$onsale_revoke_probe" != 0 ]]; then
    [[ "$onsale_revoke_probe" == 1 && "$onsale_mq_probe" == 1 ]] || exit 64
fi
if [[ -n "${BK_ONSALE_FRONTEND_DIR:-}" ]]; then
    [[ "$onsale_mq_probe" == 1 && "$onsale_revoke_probe" == 0 && -f "$BK_ONSALE_FRONTEND_DIR/src/api/marketingPublication.ts" ]] || exit 64
fi
approval_recovery_probe="${BK_DRAFT_APPROVAL_RECOVERY_PROBE:-0}"
draft_resubmit_probe="${BK_DRAFT_RETURN_RESUBMIT_PROBE:-0}"
expiry_probe="${BK_DRAFT_APPROVAL_EXPIRY_PROBE:-0}"
if [[ "$expiry_probe" != 0 ]]; then
    [[ "$expiry_probe" == 1 && "$mode" == --actual-sale-mq-mysql-full && "$onsale_mq_probe" == 0 && "$same_house_mq_probe" == 0
        && "$case_double_image" == 0 && "$appointment_probe" == 0 && "$case_findings" == 0
        && "$case_alternatives" == 0 && "$case_private_import" == 0 && "$approval_recovery_probe" == 0 && "$draft_resubmit_probe" == 0 ]] || exit 64
fi
image_resubmit_probe="${BK_DRAFT_IMAGE_RESUBMIT_PROBE:-0}"
if [[ "$image_resubmit_probe" != 0 ]]; then
    [[ "$image_resubmit_probe" == 1 && "$draft_resubmit_probe" == 1 ]] || exit 64
fi
if [[ "$draft_resubmit_probe" != 0 ]]; then
    [[ "$draft_resubmit_probe" == 1 && "$approval_recovery_probe" == 0 ]] || exit 64
fi
if [[ "$approval_recovery_probe" != 0 || "$draft_resubmit_probe" == 1 ]]; then
    # 仅在完整合成库跑本人的审批权限变化，不叠加发布或其他业务夹具。
    [[ ( "$approval_recovery_probe" == 1 || "$draft_resubmit_probe" == 1 ) && "$mode" == --actual-sale-mq-mysql-full && "$onsale_mq_probe" == 0
        && "$case_double_image" == 0 && "$appointment_probe" == 0 && "$case_findings" == 0
        && "$case_alternatives" == 0 && "$case_private_import" == 0 ]] || exit 64
fi
cold_api=false
rollback_api=false
restore_write_probe="${BK_SALE_ROLLBACK_RESTORE_WRITE_PROBE:-0}"
# 恢复写入只用于单图隔离回切；双图历史回验继续全程只读。
if [[ "$restore_write_probe" != 0 ]]; then
    [[ "$restore_write_probe" == 1 && "$mode" == --actual-sale-mq-mysql-rollback && "$case_double_image" == 0 ]] || exit 64
fi
restore_mq_probe="${BK_SALE_ROLLBACK_RESTORE_MQ_PROBE:-0}"
if [[ "$restore_mq_probe" != 0 ]]; then
    # 恢复生产者仅适用于单图专用隔离演习，不能叠加只恢复写入的探针。
    [[ "$restore_mq_probe" == 1 && "$mode" == --actual-sale-mq-mysql-rollback && "$case_double_image" == 0
        && "$restore_write_probe" == 0 ]] || exit 64
fi
if [[ "$mode" == --actual-sale-mq-mysql-rollback ]]; then
    rollback_api=true
    source "$p/packaged-sale-readonly-rollback.sh"
    verify_sale_rollback_artifacts
fi
if [[ "$mode" == --actual-sale-mq-mysql-cold-api || "$same_house_mq_probe" == 1 ]]; then cold_api=true; fi
if [[ -n "${BK_SAME_HOUSE_BROWSER_PROBE:-}" ]]; then
    [[ "$same_house_mq_probe" == 1 ]] || exit 64
fi
if [[ "$mode" == --actual-sale-mq-mysql-full ]] || "$cold_api" || "$rollback_api"; then native_internal=true; fi
if [[ "$mode" == --actual-sale-mq-mysql-auth ]] || "$native_internal"; then native_auth=true; fi
if [[ "$mode" == --actual-sale-mq-mysql-business ]] || "$native_auth"; then native_customer=true; fi
if [[ "$mode" == --actual-sale-mq-mysql-listing-marketing ]] || "$native_customer"; then native_listing=true; fi
if [[ "$mode" == --actual-sale-mq-mysql-marketing ]] || "$native_listing"; then
    native_marketing=true
    mode=--actual-sale-mq
    source "$p/packaged-sale-native-mysql.sh"
fi
if [[ "$registration_day_probe" == 1 || "$viewing_inbox_chain" == 1 || "$derivative_inbox" == 1 || "$independent_text_probe" == 1 ]]; then
    native_auth=true; native_customer=true; native_listing=true; native_marketing=true
    source "$p/packaged-sale-native-mysql.sh"
fi
if [[ "$ucid45_probe" != 0 ]]; then
    [[ "$ucid45_probe" == 1 && "$mode" == --source-only && "$hr_ingress_probe" == 0 && "$store_save_probe" == 0 &&
       "$independent_text_probe" == 0 && "$appointment_inbox" == 0 && "$registration_day_probe" == 0 &&
       "$application_v2_probe" == 0 && "$derivative_inbox" == 0 && -z "${BK_ONSALE_FRONTEND_DIR:-}" &&
       "$(awk -F: 'NR>2 {gsub(/ /,"",$1);print $1}' /proc/net/dev)" == lo &&
       -z "$(awk 'NR>1 && $1!="lo"{print $1}' /proc/net/route)" &&
       -z "$(awk 'NF && $NF!="lo"{print $NF}' /proc/net/ipv6_route)" ]] || exit 64
    source "$p/packaged-ucid45-cutover.sh"
fi
if [[ "$store_save_probe" == 1 || "$hr_complete_probe" == 1 || "$ucid45_probe" == 1 || "$customer_match12_probe" == 1 ]]; then
    native_auth=true; native_customer=true; native_listing=true; native_marketing=true; native_internal=true
    source "$p/packaged-sale-native-mysql.sh"
fi
live_sale=false
if [[ "$mode" == --actual-sale-mq || "$store_save_probe" == 1 || "$hr_complete_probe" == 1 || "$ucid45_probe" == 1 || "$customer_match12_probe" == 1 ]]; then
    live_sale=true
    source "$p/packaged-sale-runtime.sh"
fi
w="$(mktemp -d /tmp/bk-listing-source.XXXXXXXX)"
if [[ "$case_alternatives" == 1 ]]; then
    printf 'isolated\n' > "$w/case-alternatives-enabled"
fi
if [[ "$case_selection" == 1 ]]; then
    printf 'isolated\n' > "$w/case-selection-enabled"
fi
logs="${BK_LISTING_SOURCE_LOGDIR:-$(mktemp -d /tmp/bk-listing-logs.XXXXXXXX)}"
mkdir -p "$logs" "$w/lib"
pids=()
app_names=()
declare -A app_pids=()
app_stage=
launch_packaged_app() {
    local name="$1"
    shift
    local -n stored="packaged_${name}_argv"
    local probe_args=()
    if [[ "$name" == customer && "${hr_repeat_probe:-0}" == 1 ]]; then
        # 只限合成双案；各进程阶段用自己的日志目录，不写认证头、请求体或查询参数。
        probe_args=(--handoff.hr-rehearsal.customer-cold-visibility-diagnostic=true
            --server.tomcat.accesslog.enabled=true "--server.tomcat.accesslog.directory=$logs"
            --server.tomcat.accesslog.prefix=customer-hr-cold-business-access --server.tomcat.accesslog.file-date-format=
            "--server.tomcat.accesslog.pattern=%m %U %s" --server.tomcat.accesslog.buffered=false)
    fi
    if [[ "$name" == gateway && "$hr_role111_coexist" == 1 ]]; then
        probe_args+=(--gateway.authorization.hr-role-policy-audiences=customer-service,listing-master-service,marketing-content-service,agent-service)
    fi
    "${stored[@]}" "${probe_args[@]}" "$@" > "$logs/$name$app_stage.log" 2>&1 & app_pids["$name"]=$!
}
wait_frontend_mq_app_rpc() {
    local name="$1" port
    case "$name" in
        auth) port="$authrpc" ;;
        customer) port="$customerrpc" ;;
        listing) port="$listingrpc" ;;
        notification) port="$notificationrpc" ;;
        gateway) [[ "$appointment_inbox" == 1 || "$application_v2_probe" == 1 || "$hr_v2_publication_probe" == 1 || "$ucid45_probe" == 1 || "$customer_match12_probe" == 1 ]] || return 0; port="$gwport" ;;
        marketing) port="$marketingrpc" ;;
        memory) port="$memoryrpc" ;;
        agent) port="$agentrpc" ;;
        *) return 0 ;;
    esac
    # 前端入队演习分段等端口，不改变生产 RPC 超时；业务前仍需 HTTP 与签名只读探活。
    python3 - "$name" "$port" "${app_pids[$name]}" <<'PYWAIT'
import os, socket, sys, time
name, port, pid = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
deadline = time.monotonic() + 180
while time.monotonic() < deadline:
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        sys.exit(f"隔离服务启动提前退出：{name}")
    try:
        with socket.create_connection(("127.0.0.1" if name == "gateway" else "::1", port), 1):
            print(f"FRONTEND_ONSALE_LOCAL_RPC_READY {name}", flush=True)
            break
    except OSError:
        time.sleep(1)
else:
    sys.exit(f"隔离服务分段启动未就绪：{name}")
PYWAIT
    if [[ "$name" == listing && "$hr_role111_capacity" == 1 ]]; then
        # 端口开启之外，必须本次同一个注入的档案RPC本地真实回声已就绪，不能用业务写预热。
        local deadline=$((SECONDS+45))
        while ! grep -Fq 'HR_ISOLATED_LISTING_CUSTOMER_TRANSPORT_READY elapsed_ms=' "$logs/$name$app_stage.log"; do
            kill -0 "${app_pids[$name]}" 2>/dev/null || return 1
            (( SECONDS<deadline )) || return 1
            sleep .25
        done
        echo HR_ROLE111_NATIVE_LISTING_ORIGINAL_CUSTOMER_RPC_READY
    fi
}
register_packaged_app() {
    local name="$1"; shift
    [[ "$name" =~ ^[a-z]+$ ]]
    declare -ga "packaged_${name}_argv"
    local -n stored="packaged_${name}_argv"
    stored=("$@")
    app_names+=("$name")
    launch_packaged_app "$name"
    if [[ -n "${BK_ONSALE_FRONTEND_DIR:-}" || "$appointment_inbox" == 1 || "$registration_day_probe" == 1 || "$store_save_probe" == 1 || "$hr_complete_probe" == 1 || "$ucid45_probe" == 1 || "$customer_match12_probe" == 1 ]]; then wait_frontend_mq_app_rpc "$name"; fi
}
stop_packaged_apps() {
    local name
    local selected=("$@")
    if [[ ${#selected[@]} -eq 0 ]]; then selected=("${!app_pids[@]}"); fi
    for name in "${selected[@]}"; do kill "${app_pids[$name]}" 2>/dev/null || true; done
    for name in "${selected[@]}"; do
        wait "${app_pids[$name]}" || true
        unset 'app_pids[$name]'
    done
}
stop_site_native(){
    local original="$1" pid tracked active phase deadline pending=0 forced=0
    local -A owned=()
    trap - EXIT
    # 只清理本轮登记且仍在本 Bash 作业表里的直接子进程，不等待 tee 等未登记的进程替换。
    for pid in "${app_pids[@]}" "${pids[@]}" ${redis_pid:-} ${broker:-} ${ns:-} ${sale_mysql_pid:-}; do
        [[ "$pid" =~ ^[1-9][0-9]*$ ]] && owned["$pid"]=1
    done
    for phase in TERM KILL; do
        active=$(jobs -pr; jobs -ps)
        for pid in $active; do
            tracked=${owned[$pid]:-0}
            [[ "$tracked" == 1 ]] || continue
            if kill -s "$phase" -- "$pid" 2>/dev/null && [[ "$phase" == KILL ]]; then forced=1; fi
        done
        # 隔离应用的 Web 监听器关闭之后，仍留有 Spring 和数据库客户端清理时间。
        if [[ "$phase" == TERM ]]; then deadline=$((SECONDS+90)); else deadline=$((SECONDS+4)); fi
        while :; do
            active=$(jobs -pr; jobs -ps)
            pending=0
            for pid in $active; do
                if [[ "${owned[$pid]:-0}" == 1 ]]; then pending=1; break; fi
            done
            if (( pending == 0 || SECONDS >= deadline )); then break; fi
            sleep .2
        done
        if (( pending == 0 )); then break; fi
    done
    if (( pending == 0 )); then
        for pid in "${!owned[@]}"; do wait "$pid" 2>/dev/null || true; done
        rm -rf -- "$w" || forced=1
    fi
    if (( pending || forced )); then
        printf 'HR_V2_SITE_NATIVE_CLEANUP bounded pending=%s forced=%s business_exit=%s\n' "$pending" "$forced" "$original" >&2
        if (( original == 0 )); then exit 70; fi
    fi
    exit "$original"
}
stop() {
    local original=$? pid
    if [[ "${hr_site_display_probe:-0}" == 1 || "${application_v2_loss_probe:-0}" == 1 || "${derivative_site_probe:-0}" == 1 ||
          "${hr_derivative_manager_probe:-0}" == 1 || "${hr_store_first_image_probe:-0}" == 1 ||
          "${hr_trade_void_probe:-0}" == 1 || "${hr_repeat_probe:-0}" == 1 || "${BK_CUSTOMER_ROLE111_NATIVE:-0}" == 1 ||
          "$ucid45_probe" == 1 || "$promotion76_native" == 1 ]]; then stop_site_native "$original"; fi
    for pid in "${app_pids[@]}" "${pids[@]}" ${redis_pid:-} ${broker:-} ${ns:-} ${sale_mysql_pid:-}; do kill "$pid" 2>/dev/null || true; done
    wait 2>/dev/null || true
    rm -rf -- "$w"
}
trap stop EXIT
java_bin="${JAVA_HOME:+$JAVA_HOME/bin/}java"
jar_bin="${JAVA_HOME:+$JAVA_HOME/bin/}jar"
java_env=(env -i PATH="$PATH" HOME="$w" LANG=C.UTF-8 DUBBO_IP_TO_BIND=::1 DUBBO_IP_TO_REGISTRY=::1)
java_local=("${java_env[@]}" "$java_bin")
if [[ -n "${BK_ONSALE_FRONTEND_DIR:-}" || "$appointment_inbox" == 1 || "$registration_day_probe" == 1 || "$store_save_probe" == 1 || "$hr_complete_probe" == 1 ]]; then
    # 仅限制并行隔离制品的资源占用，保留各层的正式超时与鉴权。
    java_local+=(-Xmx512m -XX:ActiveProcessorCount=3 -XX:+UseSerialGC)
fi
authjar="$root/auth-service/target/auth-service-1.0.0-SNAPSHOT.jar"
ucid45_pure_role="${BK_UCID45_PURE_ROLE_NATIVE:-0}"
if [[ "$ucid45_pure_role" == 1 ]]; then
    [[ "$ucid45_probe" == 1 && "$mode" == --source-only && -f "$authjar" ]] || exit 64
    ucid45_auth_candidate="$authjar"
    ucid45_auth_original="$(realpath "${BK_UCID45_AUTH_ORIGINAL_JAR:?请提供已封签的旧 Auth 制品}")"
    ucid45_auth_original_sha="${BK_UCID45_AUTH_ORIGINAL_SHA256:?请提供旧 Auth SHA256}"
    [[ "$ucid45_auth_original" != "$ucid45_auth_candidate" && "$ucid45_auth_original_sha" =~ ^[a-f0-9]{64}$ ]]
    printf '%s  %s\n' "$ucid45_auth_original_sha" "$ucid45_auth_original" | sha256sum --check --status
    ! cmp -s "$ucid45_auth_candidate" "$ucid45_auth_original"
    authjar="$ucid45_auth_original"
    printf 'UCID45_COMPATIBLE_AUTH_BEFORE_AND_ROLLBACK_PINNED %s\n' "$ucid45_auth_original_sha"
fi
(cd "$w/lib"; "$jar_bin" xf "$authjar" BOOT-INF/lib)
if [[ "$registration_day_probe" == 1 ]]; then (cd "$w/lib"; "$jar_bin" xf "$authjar" BOOT-INF/classes); fi
cp="$w/lib/BOOT-INF/lib/*"
h2=( "$w"/lib/BOOT-INF/lib/h2-*.jar )
openssl rand -hex 25 > "$w/pass"
openssl rand -hex 32 > "$w/customer-shared"
openssl rand -hex 32 > "$w/marketing-shared"
key_types=(auth gateway listing customer)
if [[ "$hr_ingress_probe" == 1 || "$hr_managed_default_off_probe" == 1 ]]; then key_types+=(hr-fixture hr-untrusted); fi
if [[ "$hr_complete_probe" == 1 ]]; then key_types+=(hr-case-marketing source-customer source-listing source-marketing source-agent); fi
if [[ "$hr_nonempty_probe" == 1 ]]; then key_types+=(listing-day-store customer-inquiry-day formal-appointment-day); fi
if [[ "$hr_linked_probe" == 1 && "$hr_combined_probe" == 0 ]]; then key_types+=(listing-day-store); fi
if [[ "$hr_combined_probe" == 1 ]]; then
    key_types+=(listing-day-store customer-inquiry-day formal-appointment-day listing-draft-day-store listing-single-sign-submit listing-transfer-first-store listing-transfer-correction-store)
fi
if [[ "$exact_viewing_anomaly" == 1 ]]; then key_types+=(viewing-history-customer); fi
if [[ "$handoff_participant_probe" == 1 ]]; then key_types+=(handoff-participant); fi
if [[ "$handoff_admin_probe" == 1 ]]; then key_types+=(handoff-admin); fi
if [[ "$registration_day_probe" == 1 ]]; then key_types+=(listing-day-store); fi
if [[ "$inquiry_day_probe" == 1 ]]; then key_types+=(customer-inquiry-day); fi
if [[ "$formal_appointment_day_probe" == 1 ]]; then key_types+=(formal-appointment-day); fi
if [[ "$signing_draft_day_probe" == 1 || "$single_signing_submit_day_probe" == 1 ]]; then key_types+=(listing-draft-day-store); fi
if [[ "$single_signing_submit_day_probe" == 1 || "$dual_registration_day_probe" == 1 || "$single_resubmit_day_probe" == 1 ]]; then key_types+=(listing-single-sign-submit); fi
if [[ "$single_resubmit_day_probe" == 1 ]]; then key_types+=(listing-single-sign-resubmit); fi
if [[ "$dual_registration_day_probe" == 1 || "$hr_dual_pending_probe" == 1 ]]; then key_types+=(listing-dual-registration); fi
if [[ "$dual_resubmit_day_probe" == 1 ]]; then key_types+=(listing-dual-resubmit); fi
if [[ "$transfer_first_day_probe" == 1 || "$transfer_correction_day_probe" == 1 ]]; then key_types+=(listing-transfer-first-store); fi
if [[ "$transfer_correction_day_probe" == 1 ]]; then key_types+=(listing-transfer-correction-store); fi
if [[ "$appointment_inbox" == 1 ]]; then key_types+=(notification listing-notice); fi
if [[ "$derivative_inbox" == 1 ]]; then key_types+=(marketing-derivative); fi
if [[ "$hr_trade_void_probe" == 1 ]]; then key_types+=(marketing-trade-void); fi
if "$live_sale"; then key_types+=(agent marketing); fi
if [[ "$hr_shared_root_probe" == 1 || ( "$hr_role111_capacity" == 1 && "${BK_CUSTOMER_ROLE111_NATIVE:-0}" == 1 ) ]]; then key_types+=(hr-shared-root-media); fi
if [[ "$application_v2_probe" == 1 ]]; then key_types+=(application-v2-media); fi
if [[ "$customer_role110_probe" == 1 || "$customer_role110_hr_probe" == 1 ]]; then key_types+=(customer-buyer-project-transfer); fi
for type in "${key_types[@]}"; do
    openssl genpkey -algorithm ED25519 -out "$w/$type.pem"
    openssl pkey -in "$w/$type.pem" -pubout -outform DER | base64 -w0 > "$w/$type.pub"
done
db="jdbc:h2:file:$w/auth;MODE=MySQL;DATABASE_TO_UPPER=false"
listingdb="jdbc:h2:file:$w/listing;MODE=MySQL;DATABASE_TO_UPPER=false"
customerdb="jdbc:h2:file:$w/customer;MODE=MySQL;DATABASE_TO_UPPER=false"
auth_fixture=listing-source
[[ "$mode" == --source-only && "$transfer_first_day_probe" == 0 && "$transfer_correction_day_probe" == 0 && "$dual_registration_day_probe" == 0 && "$single_resubmit_day_probe" == 0 ]] || auth_fixture=listing-source-case
auth_args=()
if "$native_customer"; then auth_args=(customer-identity-updates); fi
if "$live_sale"; then prepare_live_sale_schema; fi
# 受管 DDL 仅投影 H2 集成验收所需的表；不会执行 MySQL 触发器或改线上库。
cp "$p/packaged-listing-fixtures/listing-h2.sql" "$w/listing.sql"
sed -E 's/ CHARACTER SET ascii COLLATE ascii_bin//g; s/\) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;/);/'   sql/migrations/20261210_listing_signing_collaboration.sql >> "$w/listing.sql"
cat >> "$w/listing.sql" <<'SQLDDL'
ALTER TABLE listing_info ALTER COLUMN total_price DECIMAL(16,6) NOT NULL;
CREATE TABLE listing_correction_record (
 id CHAR(36) PRIMARY KEY, listing_id BIGINT NOT NULL, operator_user_id BIGINT NOT NULL,
 previous_version BIGINT NOT NULL, resulting_version BIGINT NOT NULL,
 changed_fields JSON NOT NULL, occurred_at TIMESTAMP(6) NOT NULL, index_event_id VARCHAR(64) NOT NULL,
 UNIQUE(listing_id,resulting_version), FOREIGN KEY (listing_id) REFERENCES listing_info(id)
);
SQLDDL
cp "$p/packaged-listing-fixtures/customer-h2.sql" "$w/customer.sql"
cat "$p/packaged-listing-fixtures/customer-profiles.sql" >> "$w/customer.sql"
printf '%s\n' 'ALTER TABLE customer_profile ADD COLUMN identity_revision BIGINT NOT NULL DEFAULT 0;' >> "$w/customer.sql"
for migration in 20261209_customer_identity_attestation 20261209_customer_identity_revision; do
   sed -n '/^CREATE TABLE IF NOT EXISTS /,/^) ENGINE=/p' "sql/migrations/$migration.sql" | \
      sed -E 's/ CHARACTER SET ascii COLLATE ascii_bin//g; s/\) ENGINE=InnoDB;/);/' >> "$w/customer.sql"
done
printf '%s\n' 'INSERT INTO customer_identity_key_guard(guard_id,key_fingerprint) VALUES (1,NULL);' >> "$w/customer.sql"
for m in buyer_confirmation seller_confirmation collaboration_registration; do
   sed -E 's/ CHARACTER SET ascii COLLATE ascii_bin//g; s/\) ENGINE=InnoDB( DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci| DEFAULT CHARSET=utf8mb4)?;/);/' \
       "sql/migrations/20261210_listing_signing_$m.sql" >> "$w/listing.sql"
done
printf '%s\n' 'ALTER TABLE listing_signing_registration ADD COLUMN registered_company_id BIGINT;' >> "$w/listing.sql"
for m in 20261209_listing_signing_revision 20261209_listing_signing_cancellation 20261210_listing_transfer_return 20261210_listing_transfer_termination; do
   sed -n '/^CREATE TABLE IF NOT EXISTS /,/^) ENGINE=/p' "sql/migrations/$m.sql" | \
      sed -E 's/ CHARACTER SET ascii COLLATE ascii_bin//g; s/\) ENGINE=InnoDB( DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci| DEFAULT CHARSET=utf8mb4)?;/);/' >> "$w/listing.sql"
done
openssl rand -base64 32 > "$w/identity-hmac"
openssl rand -hex 32 > "$w/inquiry-shared"
marketingdb="jdbc:h2:file:$w/marketing;MODE=MySQL"
: > "$w/marketing-db.yaml"
if "$native_marketing"; then
    start_sale_mysql
    if [[ "$customer_role11_migration_only" == 1 ]]; then
        # 旧空身份不许猜、不删除；本轮仅受管迁移，隔离实例清理后另开 fresh 正式业务实例。
        echo CUSTOMER_ROLE11_NATIVE_MIGRATION_ONLY_COMPLETE_NO_APPLICATIONS_STARTED
        exit 0
    fi
    if [[ "$registration_day_probe" == 0 && "$viewing_inbox_chain" == 0 && "$derivative_inbox" == 0 && "$independent_text_probe" == 0 && "$store_save_probe" == 0 ]]; then
        BK_CASE_FINDINGS_PROBE="$case_findings" BK_CASE_DOUBLE_IMAGE_PROBE="$case_double_image" \
            BK_CASE_GROUP_REPLACEMENT_PROBE="$case_group_replacement" python3 "$p/packaged-converted-case-fixture.py" seed "$w" | sale_mysql_root bk_marketing
    fi
else
for migration in 20261203_marketing_workflow_drafts 20261209_marketing_trade_draft \
    20261209_marketing_trade_draft_sale_origin 20261204_marketing_draft_image_candidates \
    20261204_marketing_draft_image_selection 20261204_marketing_draft_image_library \
    20261209_marketing_trade_image_candidate 20261209_marketing_trade_image_review_packet \
    20261212_marketing_trade_image_group_evidence 20261212_marketing_trade_image_group_submission \
    20261212_marketing_trade_image_group_confirmation \
    20261212_marketing_trade_image_group_decision \
    20261212_marketing_trade_image_group_right \
    20261212_marketing_trade_image_group_source_proof \
    20261212_marketing_trade_image_group_preview_handoff \
    20261212_marketing_trade_image_group_final_approval \
    20261209_marketing_trade_image_finding 20261209_marketing_trade_draft_correction \
    20261209_marketing_trade_draft_review 20261209_marketing_trade_draft_decision 20261210_marketing_trade_draft_return_reason \
    20261213_marketing_trade_draft_original_scope; do
    sed -E 's/ CHARACTER SET ascii COLLATE ascii_bin//g; s/\) ENGINE=InnoDB[^;]*;/);/' "sql/migrations/$migration.sql" >> "$w/marketing.sql"
done
if [[ "$shared_draft" == 1 ]]; then
    for migration in 20261205_marketing_publication_image_update 20261207_marketing_publication_library_share_withdrawal; do
        sed -E 's/ CHARACTER SET ascii COLLATE ascii_bin//g; s/\) ENGINE=InnoDB[^;]*;/);/' "sql/migrations/$migration.sql" >> "$w/marketing.sql"
    done
    cat "$p/packaged-listing-fixtures/shared-draft-upgrade.sql" >> "$w/marketing.sql"
fi
if ! "$live_sale"; then
# 旧稿仅作为可复现历史输入；不把这条夹具称为真实在售保存接口。
cat >> "$w/marketing.sql" <<'SQL'
INSERT INTO marketing_workflow_draft(content_id,owner_user_id,current_revision)
VALUES ('mwd-11111111-0000-4000-a000-000000000001',103,1);
INSERT INTO marketing_workflow_draft_revision(content_id,revision_no,content_hash,draft_json,listing_snapshot_json,created_at)
VALUES ('mwd-11111111-0000-4000-a000-000000000001',1,REPEAT('a',64),
'{"body":"合成旧在售私稿","listingSnapshot":{"status":"ON_SALE","listingRef":{"sourceSystem":"legacy-local","sourceId":"1"}}}',
'{"listingId":"1","listingStatus":"ON_SALE","askingPriceYuan":"9600000.01"}',CURRENT_TIMESTAMP);
SQL
fi
if [[ "$mode" != --source-only ]]; then
    for migration in 20261210_marketing_trade_image_internal_confirmation 20261026_marketing_campaign_lifecycle \
        20261204_campaign_department_authority 20261208_marketing_publication_pre_review_right \
        20261211_marketing_case_final_approval 20261204_marketing_publication_delivery 20261211_marketing_publication_mq; do
        sed -E 's/ CHARACTER SET ascii COLLATE ascii_bin//g; s/\) ENGINE=InnoDB[^;]*;/);/' "sql/migrations/$migration.sql" >> "$w/marketing.sql"
    done
    python3 "$p/packaged-converted-case-fixture.py" seed "$w" >> "$w/marketing.sql"
fi
fi
seed_java=("${java_local[@]}")
if "$native_auth"; then seed_java=("${java_env[@]}" BK_SALE_AUTH_APP_PW="$auth_app_pw" "$java_bin"); fi
"${seed_java[@]}" -cp "$cp" "$p/GatewayAuthProbe.java" seed "$db" "$root/auth-service/src/main/resources/db/schema-h2.sql" "$w/pass" "$auth_fixture" "${auth_args[@]}" > "$logs/seed.log" 2>&1
if [[ "$ucid45_probe" == 1 ]]; then ucid45_seed_authority; fi
if [[ "$onsale_mq_probe" == 1 || "$same_house_mq_probe" == 1 ]]; then
    # 用已有权限点给本轮合成经纪角色开计划与读回；不改变业务默认授权或账号绑定。
    sale_mysql_root bk_auth <<'SQL'
INSERT INTO auth_role_permission(role_id,permission_code) VALUES
    (13,'marketing.campaign.prepare'),(13,'marketing.campaign.read');
SQL
fi
if [[ "$case_alternatives" == 1 ]]; then
    sale_mysql_root bk_customer <<'SQL'
INSERT INTO customer_profile(id,profile_type,name,mobile,broker_id,owner_user_id,deleted)
VALUES (70004,'OWNER','隔离另一经纪人的合成业主','00000000004',403,105,0);
SQL
fi
if [[ "$appointment_probe" == 1 || "$case_selection" == 1 || "$appointment_inbox" == 1 ]]; then
    # 只为隔离的经纪角色赋予已登记的预约、来源核验和咨询权限，不授全量读。
    sale_mysql_root bk_auth <<'SQL'
INSERT INTO auth_role_permission(role_id,permission_code)
SELECT 13,permission_code FROM auth_permission WHERE permission_code IN
 ('listing.viewing.appointment.write.own','customer.viewing.appointment.source.own',
  'customer.temporary-buyer.appointment.source.own','customer.temporary-buyer.verify.own',
  'customer.inquiry.write.own');
SQL
    if [[ "$case_selection" == 1 ]]; then
        sale_mysql_root bk_auth <<'SQL'
INSERT INTO auth_role_permission(role_id,permission_code)
SELECT 13,permission_code FROM auth_permission WHERE permission_code='customer.inquiry.read.own';
SQL
    fi
    if [[ "$sales22_waitlist_probe" == 0 ]]; then
        sale_mysql_root bk_customer <<'SQL'
INSERT INTO customer_profile(id,profile_type,name,mobile,broker_id,owner_user_id,deleted)
VALUES (70003,'CUSTOMER','隔离预约正式买方','00000000003',401,103,0);
SQL
    fi
    # 2.2 合案预约档案由真实签名建档产生，不混入旧通知专项的无来源固定档案。
fi

schemas=()
if ! "$native_customer"; then schemas+=(customer); fi
if ! "$native_listing"; then schemas+=(listing); fi
if ! "$native_marketing"; then schemas+=(marketing); fi
if "$live_sale" && ! "$native_internal"; then
    prepare_live_sale_databases
    schemas+=(agent memory)
fi
for service in "${schemas[@]}"; do
    target="${service}db"
    "${java_local[@]}" -cp "$cp" org.h2.tools.RunScript -url "${!target}" -user sa -script "$w/$service.sql" >> "$logs/seed.log" 2>&1
done
read -r authport authrpc gwport gwrpc listingport listingrpc customerport customerrpc marketingport marketingrpc agentport agentrpc memoryport memoryrpc redisport spare < <(python3 - "$live_sale" <<'PY'
import socket, sys
ss=[socket.socket(socket.AF_INET6 if i%2 else socket.AF_INET) for i in range(16 if sys.argv[1] == "true" else 10)]
for sock in ss:sock.bind(('::1' if sock.family==socket.AF_INET6 else '127.0.0.1',0))
print(*(s.getsockname()[1] for s in ss))
PY
)
for fragment in auth-redis auth-agent-trust auth-a2a listing-a2a marketing-a2a; do : > "$w/$fragment.yaml"; done
if [[ "$customer_match12_probe" == 1 ]]; then
    source "$p/packaged-customer-match12-native.sh"
    customer_match12_prepare
    customer_match12_redis
    if [[ "$customer_mobile14_probe" == 1 ]]; then
        source "$p/packaged-customer-mobile14-native.sh"
        customer_mobile14_prepare
    fi
    if [[ "$customer_identity13_probe" == 1 ]]; then
        source "$p/packaged-customer-identity13-native.sh"
        customer_identity13_prepare
        if [[ "$customer_person15_probe" == 1 ]]; then
            source "$p/packaged-customer-person15-native.sh"
            customer_person15_prepare
        fi
    fi
elif "$live_sale"; then start_live_sale_dependencies; prepare_live_sale_yaml; fi
if [[ "$promotion76_native" == 1 ]]; then
    if [[ "$studio41_approval_binding" == 1 ]]; then studio41_migration_rehearsal | tee -a "$logs/result.log"; fi
    promotion76_start_model
    promotion76_prepare_pure_role
fi
hr_auth_props=(); hr_customer_props=(); hr_listing_props=(); hr_agent_props=(); hr_marketing_props=()
hr_customer_rpc=(); hr_listing_rpc=(); hr_agent_rpc=(); hr_marketing_rpc=()
if [[ "$hr_complete_probe" == 1 ]]; then
    source "$p/packaged-formal-hr-runtime.sh"
    hr_full_scope_args
    hr_full_prepare_native
fi
agent_audience=
if "$live_sale"; then agent_audience=", agent-service"; fi
notification_audience=
notification_gateway_audience=
notification_gateway_route=
inbox_listing_yaml=
notice_rpc_args=(); trade_void_notice_rpc=()
if [[ "$appointment_inbox" == 1 ]]; then
    source "$p/packaged-appointment-inbox-runtime.sh"
    prepare_appointment_inbox
    if [[ "$hr_trade_void_probe" == 1 ]]; then trade_void_notice_rpc=("${notice_rpc_args[@]}"); fi
fi
derivative_marketing_yaml=
derivative_marketing_rpcs=()
if [[ "$derivative_inbox" == 1 ]]; then
    if [[ "$external_loss_inbox" == 1 ]]; then
        source "$p/packaged-external-loss-inbox-runtime.sh"
        prepare_external_loss_inbox
    else
        source "$p/packaged-derivative-inbox-runtime.sh"
        prepare_derivative_inbox
    fi
fi
daily_auth_yaml=
daily_listing_yaml=
daily_directory_yaml=
# 重新上架复用四服务启动器，不开启无关的登记归属门店试验。
if [[ "$registration_day_probe" == 1 && "$relist_owner_probe" == 0 && "$viewing_month_probe" == 0 ]]; then
    daily_auth_yaml="      listing-day-registration-rehearsal:
        service: listing-master-service
        public-key: $(cat "$w/listing-day-store.pub")
        operations: [CHECK_LISTING_REGISTRATION_DAY_STORE]
        audiences: [listing-master-service]"
    daily_directory_yaml="    work-store-history-enabled: true
    listing-registration-day-store-enabled: true"
    daily_listing_yaml="  registration-day-store:
    enabled: true
    auth-key-id: listing-day-registration-rehearsal
    auth-private-key-file: $w/listing-day-store.pem"
fi
buyer_project_transfer_auth_yaml=
buyer_project_transfer_customer_yaml=
if [[ "$customer_role110_probe" == 1 || "$customer_role110_hr_probe" == 1 ]]; then
    buyer_project_transfer_auth_yaml="      customer-buyer-project-transfer-rehearsal:
        service: customer-service
        public-key: $(cat "$w/customer-buyer-project-transfer.pub")
        operations: [CHECK_CUSTOMER_BUYER_PROJECT_TRANSFER]
        audiences: [customer-service]"
    buyer_project_transfer_customer_yaml="  buyer-project-transfer:
    enabled: true
    auth-key-id: customer-buyer-project-transfer-rehearsal
    auth-private-key-file: $w/customer-buyer-project-transfer.pem"
fi
inquiry_day_auth_yaml=
inquiry_day_customer_yaml=
if [[ "$inquiry_day_probe" == 1 ]]; then
    daily_listing_yaml=
    daily_directory_yaml="$daily_directory_yaml
    customer-inquiry-day-store-enabled: true"
    inquiry_day_auth_yaml="      customer-inquiry-day-rehearsal:
        service: customer-service
        public-key: $(cat "$w/customer-inquiry-day.pub")
        operations: [CHECK_CUSTOMER_INQUIRY_DAY_STORE]
        audiences: [customer-service]"
    inquiry_day_customer_yaml="  inquiry-day-store:
    enabled: false
    auth-key-id: customer-inquiry-day-rehearsal
    auth-private-key-file: $w/customer-inquiry-day.pem"
fi
formal_appointment_day_auth_yaml=
formal_appointment_day_listing_yaml=
if [[ "$formal_appointment_day_probe" == 1 ]]; then
    daily_listing_yaml=
    daily_directory_yaml="$daily_directory_yaml
    listing-viewing-appointment-day-store-enabled: true"
    formal_appointment_day_auth_yaml="      formal-appointment-day-rehearsal:
        service: listing-master-service
        public-key: $(cat "$w/formal-appointment-day.pub")
        operations: [CHECK_LISTING_VIEWING_APPOINTMENT_DAY_STORE]
        audiences: [listing-master-service]"
    formal_appointment_day_listing_yaml="  viewing-appointment-day-store:
    enabled: false
    auth-key-id: formal-appointment-day-rehearsal
    auth-private-key-file: $w/formal-appointment-day.pem"
fi
if [[ "$hr_nonempty_probe" == 1 || "$hr_combined_probe" == 1 ]]; then
    daily_directory_yaml="    work-store-history-enabled: true
    listing-registration-day-store-enabled: true
    customer-inquiry-day-store-enabled: true
    listing-viewing-appointment-day-store-enabled: true"
    daily_auth_yaml="      listing-day-registration-rehearsal:
        service: listing-master-service
        public-key: $(cat "$w/listing-day-store.pub")
        operations: [CHECK_LISTING_REGISTRATION_DAY_STORE]
        audiences: [listing-master-service]"
    inquiry_day_auth_yaml="      customer-inquiry-day-rehearsal:
        service: customer-service
        public-key: $(cat "$w/customer-inquiry-day.pub")
        operations: [CHECK_CUSTOMER_INQUIRY_DAY_STORE]
        audiences: [customer-service]"
    formal_appointment_day_auth_yaml="      formal-appointment-day-rehearsal:
        service: listing-master-service
        public-key: $(cat "$w/formal-appointment-day.pub")
        operations: [CHECK_LISTING_VIEWING_APPOINTMENT_DAY_STORE]
        audiences: [listing-master-service]"
    daily_listing_yaml="  registration-day-store:
    enabled: true
    auth-key-id: listing-day-registration-rehearsal
    auth-private-key-file: $w/listing-day-store.pem"
    inquiry_day_customer_yaml="  inquiry-day-store:
    enabled: true
    auth-key-id: customer-inquiry-day-rehearsal
    auth-private-key-file: $w/customer-inquiry-day.pem"
    formal_appointment_day_listing_yaml="  viewing-appointment-day-store:
    enabled: true
    auth-key-id: formal-appointment-day-rehearsal
    auth-private-key-file: $w/formal-appointment-day.pem"
fi
if [[ "$hr_linked_probe" == 1 && "$hr_combined_probe" == 0 ]]; then
    daily_directory_yaml="    work-store-history-enabled: true
    listing-registration-day-store-enabled: true"
    daily_auth_yaml="      listing-day-registration-rehearsal:
        service: listing-master-service
        public-key: $(cat "$w/listing-day-store.pub")
        operations: [CHECK_LISTING_REGISTRATION_DAY_STORE]
        audiences: [listing-master-service]"
    daily_listing_yaml="  registration-day-store:
    enabled: true
    auth-key-id: listing-day-registration-rehearsal
    auth-private-key-file: $w/listing-day-store.pem"
fi
draft_day_auth_yaml=
draft_day_listing_yaml=
draft_day_control_yaml=
if [[ "$signing_draft_day_probe" == 1 || "$single_signing_submit_day_probe" == 1 ]]; then
    # 先走兼容真草稿并证无来源；随后单独开启草稿新功能，挂牌仍不启来源。
    daily_listing_yaml=
    draft_day_control_yaml="    listing-signing-draft-day-store-enabled: true"
    draft_day_auth_yaml="      listing-draft-day-rehearsal:
        service: listing-master-service
        public-key: $(cat "$w/listing-draft-day-store.pub")
        operations: [CHECK_LISTING_SIGNING_DRAFT_DAY_STORE]
        audiences: [listing-master-service]"
    draft_day_listing_yaml="  signing-draft-day-store:
    enabled: false
    auth-key-id: listing-draft-day-rehearsal
    auth-private-key-file: $w/listing-draft-day-store.pem"
fi
transfer_day_auth_yaml=
transfer_day_listing_yaml=
transfer_day_control_yaml=
if [[ "$transfer_first_day_probe" == 1 || "$transfer_correction_day_probe" == 1 ]]; then
    # 只为合成四服务开启首次材料来源；旧挂牌与草稿日票都不是本用途。
    daily_listing_yaml=
    transfer_day_control_yaml="    listing-transfer-first-day-store-enabled: true"
    transfer_day_auth_yaml="      listing-transfer-first-rehearsal:
        service: listing-master-service
        public-key: $(cat "$w/listing-transfer-first-store.pub")
        operations: [CHECK_LISTING_TRANSFER_FIRST_DAY_STORE]
        audiences: [listing-master-service]"
    transfer_day_listing_yaml="  transfer-first-day-store:
    enabled: false
    auth-key-id: listing-transfer-first-rehearsal
    auth-private-key-file: $w/listing-transfer-first-store.pem"
fi
correction_day_auth_yaml=
correction_day_listing_yaml=
correction_day_control_yaml=
if [[ "$transfer_correction_day_probe" == 1 ]]; then
    # 先开首材留痕对照，补正来源从兼容旧件的关闭态到独立开关，不共享签名用途。
    transfer_day_listing_yaml="${transfer_day_listing_yaml/false/true}"
    correction_day_control_yaml="    listing-transfer-correction-day-store-enabled: true"
    correction_day_auth_yaml="      listing-transfer-correction-rehearsal:
        service: listing-master-service
        public-key: $(cat "$w/listing-transfer-correction-store.pub")
        operations: [CHECK_LISTING_TRANSFER_CORRECTION_DAY_STORE]
        audiences: [listing-master-service]"
    correction_day_listing_yaml="  transfer-correction-day-store:
    enabled: false
    auth-key-id: listing-transfer-correction-rehearsal
    auth-private-key-file: $w/listing-transfer-correction-store.pem"
fi
single_submit_auth_yaml=
single_submit_listing_yaml=
single_submit_control_yaml=
if [[ "$single_signing_submit_day_probe" == 1 || "$single_resubmit_day_probe" == 1 ]]; then
    # 真草稿以独立密钥先留证；正式提交另设作用与开关，不继承草稿。
    draft_day_listing_yaml="${draft_day_listing_yaml/false/true}"
    single_submit_control_yaml="    listing-single-signing-submission-day-store-enabled: true"
    single_submit_auth_yaml="      listing-single-sign-submit-rehearsal:
        service: listing-master-service
        public-key: $(cat "$w/listing-single-sign-submit.pub")
        operations: [CHECK_LISTING_SINGLE_SIGNING_SUBMISSION_DAY_STORE]
        audiences: [listing-master-service]"
    single_submit_listing_yaml="  single-signing-submission-day-store:
    enabled: false
    auth-key-id: listing-single-sign-submit-rehearsal
    auth-private-key-file: $w/listing-single-sign-submit.pem"
fi
dual_day_auth_yaml=
dual_day_listing_yaml=
dual_day_control_yaml=
if [[ "$dual_registration_day_probe" == 1 ]]; then
    daily_listing_yaml=
    # 旧单经纪专用钥确实在独立信任表，但不能消费双经纪用途；不启单经纪写路由的附加来源。
    single_submit_auth_yaml="      listing-single-sign-submit-rehearsal:
        service: listing-master-service
        public-key: $(cat "$w/listing-single-sign-submit.pub")
        operations: [CHECK_LISTING_SINGLE_SIGNING_SUBMISSION_DAY_STORE]
        audiences: [listing-master-service]"
    dual_day_control_yaml="    listing-collaboration-registration-day-store-enabled: true"
    dual_day_auth_yaml="      listing-dual-registration-rehearsal:
        service: listing-master-service
        public-key: $(cat "$w/listing-dual-registration.pub")
        operations: [CHECK_LISTING_COLLABORATION_REGISTRATION_DAY_STORE]
        audiences: [listing-master-service]"
    dual_day_listing_yaml="  collaboration-registration-day-store:
    enabled: false
    auth-key-id: listing-dual-registration-rehearsal
    auth-private-key-file: $w/listing-dual-registration.pem"
fi
if [[ "$hr_dual_pending_probe" == 1 ]]; then
    # 合案仍需单经纪退回过户的原来源；双经纪使用独立原用途与短票，两条流程都不借签名。
    dual_day_control_yaml="    listing-collaboration-registration-day-store-enabled: true"
    dual_day_auth_yaml="      listing-dual-registration-rehearsal:
        service: listing-master-service
        public-key: $(cat "$w/listing-dual-registration.pub")
        operations: [CHECK_LISTING_COLLABORATION_REGISTRATION_DAY_STORE]
        audiences: [listing-master-service]"
    dual_day_listing_yaml="  collaboration-registration-day-store:
    enabled: true
    auth-key-id: listing-dual-registration-rehearsal
    auth-private-key-file: $w/listing-dual-registration.pem"
fi
single_resubmit_auth_yaml=
single_resubmit_listing_yaml=
single_resubmit_control_yaml=
if [[ "$single_resubmit_day_probe" == 1 ]]; then
    # 首次登记来源在隔离对照中启用；重提另从关闭态启用，不借首签用途。
    daily_listing_yaml=
    single_submit_listing_yaml="${single_submit_listing_yaml/false/true}"
    single_resubmit_control_yaml="    listing-single-signing-resubmission-day-store-enabled: true"
    single_resubmit_auth_yaml="      listing-single-sign-resubmit-rehearsal:
        service: listing-master-service
        public-key: $(cat "$w/listing-single-sign-resubmit.pub")
        operations: [CHECK_LISTING_SINGLE_SIGNING_RESUBMISSION_DAY_STORE]
        audiences: [listing-master-service]"
    single_resubmit_listing_yaml="  single-signing-resubmission-day-store:
    enabled: false
    auth-key-id: listing-single-sign-resubmit-rehearsal
    auth-private-key-file: $w/listing-single-sign-resubmit.pem"
fi
dual_resubmit_auth_yaml=
dual_resubmit_listing_yaml=
dual_resubmit_control_yaml=
if [[ "$dual_resubmit_day_probe" == 1 ]]; then
    dual_resubmit_control_yaml="    listing-collaboration-resubmission-day-store-enabled: true"
    dual_resubmit_auth_yaml="      listing-dual-resubmit-rehearsal:
        service: listing-master-service
        public-key: $(cat "$w/listing-dual-resubmit.pub")
        operations: [CHECK_LISTING_COLLABORATION_RESUBMISSION_DAY_STORE]
        audiences: [listing-master-service]"
    dual_resubmit_listing_yaml="  collaboration-resubmission-day-store:
    enabled: false
    auth-key-id: listing-dual-resubmit-rehearsal
    auth-private-key-file: $w/listing-dual-resubmit.pem"
fi
if [[ "$hr_combined_probe" == 1 ]]; then
    # 四份现有本人原件用途使用各自夹具密钥；不借相邻服务作用或外部接口。
    draft_day_control_yaml="    listing-signing-draft-day-store-enabled: true"
    draft_day_auth_yaml="      listing-draft-day-rehearsal:
        service: listing-master-service
        public-key: $(cat "$w/listing-draft-day-store.pub")
        operations: [CHECK_LISTING_SIGNING_DRAFT_DAY_STORE]
        audiences: [listing-master-service]"
    draft_day_listing_yaml="  signing-draft-day-store:
    enabled: true
    auth-key-id: listing-draft-day-rehearsal
    auth-private-key-file: $w/listing-draft-day-store.pem"
    single_submit_control_yaml="    listing-single-signing-submission-day-store-enabled: true"
    single_submit_auth_yaml="      listing-single-sign-submit-rehearsal:
        service: listing-master-service
        public-key: $(cat "$w/listing-single-sign-submit.pub")
        operations: [CHECK_LISTING_SINGLE_SIGNING_SUBMISSION_DAY_STORE]
        audiences: [listing-master-service]"
    single_submit_listing_yaml="  single-signing-submission-day-store:
    enabled: true
    auth-key-id: listing-single-sign-submit-rehearsal
    auth-private-key-file: $w/listing-single-sign-submit.pem"
    transfer_day_control_yaml="    listing-transfer-first-day-store-enabled: true"
    transfer_day_auth_yaml="      listing-transfer-first-rehearsal:
        service: listing-master-service
        public-key: $(cat "$w/listing-transfer-first-store.pub")
        operations: [CHECK_LISTING_TRANSFER_FIRST_DAY_STORE]
        audiences: [listing-master-service]"
    transfer_day_listing_yaml="  transfer-first-day-store:
    enabled: true
    auth-key-id: listing-transfer-first-rehearsal
    auth-private-key-file: $w/listing-transfer-first-store.pem"
    correction_day_control_yaml="    listing-transfer-correction-day-store-enabled: true"
    correction_day_auth_yaml="      listing-transfer-correction-rehearsal:
        service: listing-master-service
        public-key: $(cat "$w/listing-transfer-correction-store.pub")
        operations: [CHECK_LISTING_TRANSFER_CORRECTION_DAY_STORE]
        audiences: [listing-master-service]"
    correction_day_listing_yaml="  transfer-correction-day-store:
    enabled: true
    auth-key-id: listing-transfer-correction-rehearsal
    auth-private-key-file: $w/listing-transfer-correction-store.pem"
fi
correction_pair_operation=
if [[ "$dual_resubmit_day_probe" == 1 ]]; then correction_pair_operation=", CHECK_SIGNING_CORRECTION_PAIR"; fi
participant_auth_yaml=
if [[ "$handoff_participant_probe" == 1 ]]; then
    participant_auth_yaml="      handoff-participant-rehearsal:
        service: marketing-content-service
        public-key: $(cat "$w/handoff-participant.pub")
        operations: [CHECK_MARKETING_HANDOFF_PARTICIPANT_READ]
        audiences: [marketing-content-service]"
fi
isolated_admin_yaml=
admin_auth_yaml=
auth_profiles=local
if [[ "$handoff_admin_probe" == 1 ]]; then
    auth_profiles=local,handoff-rehearsal
    admin_auth_yaml="      handoff-admin-rehearsal:
        service: marketing-content-service
        public-key: $(cat "$w/handoff-admin.pub")
        operations: [CHECK_MARKETING_HANDOFF_IDENTITY]
        audiences: [marketing-content-service]
        permission-codes: [marketing.handoff.assignment.record, marketing.handoff.duty.verify]"
    isolated_admin_yaml="handoff:
  rehearsal:
    administrator-enabled: true
    activation: $(date -u +%Y-%m-%dT%H:%M:%SZ)
    auth-key-id: auth-rehearsal
    auth-public-key: $(cat "$w/auth.pub")
    marketing-key-id: handoff-admin-rehearsal
    marketing-public-key: $(cat "$w/handoff-admin.pub")
    customer-key-id: customer-rehearsal
    customer-public-key: $(cat "$w/customer.pub")"
fi
if [[ "$store_save_witness_probe" == 1 ]]; then
    [[ "$handoff_admin_probe" == 0 ]]
    [[ -z "$daily_directory_yaml" ]]
    daily_directory_yaml='    work-store-history-enabled: true'
    auth_profiles=local,handoff-rehearsal
    isolated_admin_yaml="handoff:
  rehearsal:
    store-save-witness-enabled: true
    store-save-agent-key-id: agent-rehearsal
    store-save-agent-public-key: $(cat "$w/agent.pub")"
fi
viewing_history_auth_yaml=
viewing_history_trust_yaml=
if [[ "$exact_viewing_anomaly" == 1 ]]; then
    auth_profiles=local,viewing-history-rehearsal
    daily_directory_yaml='    work-store-history-enabled: true'
    viewing_history_auth_yaml="customer:
  viewing-history:
    rehearsal:
      enabled: true
      anomaly-read-enabled: true
      reviewer-user-id: 109
      reviewer-store-org-id: 881
      anomaly-manager-user-id: 110
      anomaly-manager-store-org-id: 881
      caller-key-id: viewing-history-customer"
    viewing_history_trust_yaml="      viewing-history-customer:
        service: customer-service
        public-key: $(cat "$w/viewing-history-customer.pub")
        operations: [CHECK_CUSTOMER_VIEWING_HISTORY, CHECK_CUSTOMER_VIEWING_ANOMALY]
        audiences: [customer-service]
        permission-codes: [customer.viewing.write.own, customer.viewing.history.review, customer.viewing.anomaly.read.exact]"
fi
cat > "$w/auth.yml" <<YML
$viewing_history_auth_yaml
$isolated_admin_yaml
auth:
  authorization:
    enabled: true
    library-org-identities-enabled: true
$daily_directory_yaml
$draft_day_control_yaml
$transfer_day_control_yaml
$correction_day_control_yaml
$single_submit_control_yaml
$dual_day_control_yaml
$single_resubmit_control_yaml
$dual_resubmit_control_yaml
    response-key-id: auth-rehearsal
    private-key-file: $w/auth.pem
    response-public-key: $(cat "$w/auth.pub")
$(cat "$w/auth-redis.yaml")
    trusted-callers:
$(cat "$w/auth-agent-trust.yaml")
      gateway-rehearsal:
        service: gateway
        public-key: $(cat "$w/gateway.pub")
        operations: [RESOLVE_REQUEST_AUTHORIZATION]
        audiences: [listing-master-service, marketing-content-service, customer-service, auth-service$agent_audience$notification_audience]
$participant_auth_yaml
$admin_auth_yaml
$viewing_history_trust_yaml
$daily_auth_yaml
$inquiry_day_auth_yaml
$buyer_project_transfer_auth_yaml
$formal_appointment_day_auth_yaml
$draft_day_auth_yaml
$transfer_day_auth_yaml
$correction_day_auth_yaml
$single_submit_auth_yaml
$dual_day_auth_yaml
$single_resubmit_auth_yaml
$dual_resubmit_auth_yaml
      listing-signing-rehearsal:
        service: listing-master-service
        public-key: $(cat "$w/listing.pub")
        operations: [CHECK_SIGNING_BROKER_PAIR, CHECK_SIGNING_REGISTRATION_PAIR${correction_pair_operation}$([[ "$sales22_waitlist_probe" == 0 ]] || printf ', CHECK_SIGNING_WAITLIST_BROKER')]
        audiences: [listing-master-service]
$(cat "$w/auth-a2a.yaml")
YML
auth_configs="file:$w/auth.yml"
if "$native_auth"; then auth_configs+=",file:$w/auth-db.yaml"; fi
if [[ "$ucid45_pure_role" == 1 ]]; then
    [[ -s "$w/auth-ucid-role-token.yaml" ]]
    auth_configs+=",file:$w/auth-ucid-role-token.yaml"
fi
case_mq=false
namesrv=
topic=
studio41_auth_protocol=()
if [[ "$studio41_approval_binding" == 1 || "$studio54_pagination" == 1 ]]; then
    # Studio 本人认证复用已有 principal RPC；隔离 Auth 与已验证的 Studio 1.3 编解码一致。
    studio41_auth_protocol=(--dubbo.protocol.serialization=fastjson2ctor --dubbo.protocol.prefer-serialization=fastjson2ctor)
fi
register_packaged_app auth "${java_local[@]}" -jar "$authjar" --spring.profiles.active="$auth_profiles" --server.address=127.0.0.1 --server.port="$authport" \
  --dubbo.protocol.port="$authrpc" --spring.datasource.url="$db" --spring.sql.init.mode=never \
  --spring.config.additional-location="$auth_configs" "${hr_auth_props[@]}" "${studio41_auth_protocol[@]}"
base=(--server.address=127.0.0.1 --spring.sql.init.mode=never
    --spring.cloud.nacos.config.enabled=false --spring.cloud.nacos.discovery.enabled=false
    --spring.cloud.nacos.config.import-check.enabled=false --spring.cloud.service-registry.auto-registration.enabled=false
    --spring.autoconfigure.exclude=com.alibaba.cloud.ai.a2a.autoconfigure.nacos.NacosA2aRegistryAutoConfiguration,com.alibaba.cloud.ai.a2a.autoconfigure.nacos.NacosA2aDiscoveryAutoConfiguration
    --dubbo.registry.address=N/A --dubbo.consumer.check=false --dubbo.consumer.lazy=true --dubbo.application.qos-enable=false
    --spring.ai.deepseek.api-key=synthetic-loopback
    --management.health.elasticsearch.enabled=false)
boot(){
    local mod="$1" config="$2" envdb="$3" http="$4" rpc="$5"; shift 5
    local args=()
    local loader="${h2[0]}"
    if [[ "$config" == agent && "$expiry_probe" == 1 ]]; then
        local initializer="com.bkanent.agent.workflow.PackagedDraftExpiryClock"
        local compiled="$w/expiry-class"
        mkdir -p "$compiled" "$w/expiry-agent-lib"
        (cd "$w/expiry-agent-lib"; "$jar_bin" xf "$root/agent-service/target/agent-service-1.0.0-SNAPSHOT.jar" BOOT-INF/lib BOOT-INF/classes)
        "${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$w/expiry-agent-lib/BOOT-INF/classes:$w/expiry-agent-lib/BOOT-INF/lib/*" \
            -d "$compiled" "$p/fixtures/PackagedDraftExpiryClock.java"
        "$jar_bin" cf "$w/isolated-expiry-clock.jar" -C "$compiled" .
        printf 'SYSTEM\n' > "$w/draft-approval-clock"
        loader+=",$w/isolated-expiry-clock.jar"
        args+=("-Dbk.rehearsal.draft.clock.file=$w/draft-approval-clock" "-Dloader.main=$initializer")
    fi
    if [[ "$config" == agent && "$hr_linked_probe" == 1 ]]; then
        local initializer="com.bkanent.agent.client.PackagedStoreSaveLostResponse"
        local compiled="$w/link-drop-class"
        mkdir -p "$compiled" "$w/link-drop-agent-lib"
        (cd "$w/link-drop-agent-lib"; "$jar_bin" xf "$root/agent-service/target/agent-service-1.0.0-SNAPSHOT.jar" BOOT-INF/lib BOOT-INF/classes)
        "${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$w/link-drop-agent-lib/BOOT-INF/classes:$w/link-drop-agent-lib/BOOT-INF/lib/*" \
            -d "$compiled" "$p/fixtures/PackagedStoreSaveLostResponse.java"
        "$jar_bin" cf "$w/isolated-link-save-drop.jar" -C "$compiled" .
        loader+=",$w/isolated-link-save-drop.jar"
        args+=("-Dbk.rehearsal.linked.save.drop=1" "-Dbk.rehearsal.linked.save.multi=${hr_multimember_probe:-0}" "-Dloader.main=$initializer")
    fi
    local defaults=(--spring.datasource.username=sa --spring.datasource.password=)
    # MySQL 配置只由本次临时实例生成，不允许沿用 H2 凭据或现有部署配置。
    if [[ -s "$w/$config-db.yaml" ]]; then defaults=(--spring.config.additional-location="file:$w/$config-db.yaml"); fi
    while [[ "${1:-}" == -D* ]]; do args+=("$1"); shift; done
    local promotion76_provider_args=()
    if [[ "$promotion76_native" == 1 && "$config" == marketing ]]; then
        # 真 Dubbo 反例须先完成解码；保留默认编解码顺序，仅在隔离栈公布探针已有的精确格式。
        promotion76_provider_args=(--dubbo.protocol.prefer-serialization=fastjson2,hessian2,fastjson2ctor)
    fi
    local model_url=http://127.0.0.1:1
    if [[ "$config" == agent && "$promotion76_native" == 1 ]]; then
        # Spring CLI 会把同名长选项串成列表；每个进程仅允许一个回环模型 URI。
        [[ "$promotion76_model_port" =~ ^[1-9][0-9]{3,4}$ ]] &&
          (( promotion76_model_port >= 1024 && promotion76_model_port <= 65535 )) || return 64
        model_url="http://127.0.0.1:$promotion76_model_port"
    fi
    register_packaged_app "$config" "${java_local[@]}" "${args[@]}" "-Dloader.path=$loader" \
      -cp "$root/$mod/target/$mod-1.0.0-SNAPSHOT.jar" org.springframework.boot.loader.launch.PropertiesLauncher \
      "${base[@]}" "--spring.ai.deepseek.base-url=$model_url" "${defaults[@]}" --spring.config.location="file:$w/$config.yml" --spring.application.name="$mod" \
      --server.port="$http" --dubbo.application.name="$mod" --dubbo.protocol.port="$rpc" --spring.datasource.url="$envdb" \
      "${promotion76_provider_args[@]}" "$@"
}
viewing_month_customer_yaml=
if [[ "$viewing_month_probe" == 1 || "$viewing_inbox_chain" == 1 || "$customer_match12_probe" == 1 ]]; then
    # 本轮隔离真实 Customer 既有直接 Listing 阅读；不启动语义检索或外部模型。
    viewing_month_customer_yaml="  listing-read:
    key-id: inquiry-rehearsal
    signing-secret: $(cat "$w/inquiry-shared")"
fi
isolated_customer_yaml=
if [[ "$handoff_admin_probe" == 1 ]]; then
    isolated_customer_yaml="$isolated_admin_yaml
    customer-private-key-file: $w/customer.pem"
    inquiry_day_customer_yaml="${inquiry_day_customer_yaml/enabled: false/enabled: true}"
fi
viewing_history_customer_yaml=
if [[ "$exact_viewing_anomaly" == 1 ]]; then
    viewing_history_customer_yaml="  viewing-history:
    rehearsal:
      enabled: true
      anomaly-read-enabled: true
      auth-url: dubbo://[::1]:$authrpc
      caller-key-id: viewing-history-customer
      caller-private-key-file: $w/viewing-history-customer.pem"
fi
cat > "$w/customer.yml" <<YML
$isolated_customer_yaml
customer:
$inquiry_day_customer_yaml
$buyer_project_transfer_customer_yaml
$viewing_month_customer_yaml
$viewing_history_customer_yaml
  listing-inquiry-verify:
    key-id: inquiry-rehearsal
    signing-secret: $(cat "$w/inquiry-shared")
  identity:
    lookup-key-base64: $(cat "$w/identity-hmac")
  profile-verify:
    trusted-callers:
      listing-rehearsal:
        caller-service: listing-master-service
        secret: $(cat "$w/customer-shared")
  authorization:
    enabled: true
    authority-public-keys:
      auth-rehearsal: $(cat "$w/auth.pub")
service:
  identity:
    key-id: customer-rehearsal
    private-key-file: $w/customer.pem
a2a:
  auth:
    response-key-id: auth-rehearsal
    response-public-key: $(cat "$w/auth.pub")
  memory:
    key-id: customer-rehearsal
    private-key-file: $w/customer.pem
YML
cat > "$w/listing.yml" <<YML
$(cat "$w/listing-a2a.yaml")
listing:
$daily_listing_yaml
$formal_appointment_day_listing_yaml
$draft_day_listing_yaml
$transfer_day_listing_yaml
$correction_day_listing_yaml
$single_submit_listing_yaml
$dual_day_listing_yaml
$single_resubmit_listing_yaml
$dual_resubmit_listing_yaml
$inbox_listing_yaml
  signing-review:
    approval-enabled: true
    queue-company-ids: [50]
  transfer-review:
    completion-enabled: true
    return-enabled: true
    queue-company-ids: [50]
  signing-collaboration:
    enabled: true
    auth-key-id: listing-signing-rehearsal
    auth-private-key-file: $w/listing.pem
  authorization:
    enabled: true
    authority-public-keys:
      auth-rehearsal: $(cat "$w/auth.pub")
  source:
    provider: legacy-local
    dataset-id: legacy-local
  customer-verify:
    key-id: listing-rehearsal
    signing-secret: $(cat "$w/customer-shared")
  application-review:
    queue-company-ids: [50]
  rag:
    dispatcher-enabled: false
    trusted-callers:
      inquiry-rehearsal:
        caller-service: customer-service
        secret: $(cat "$w/inquiry-shared")
      marketing-rehearsal:
        caller-service: marketing-content-service
        secret: $(cat "$w/marketing-shared")
  comparison:
    report:
      storage-dir: $w/reports
a2a:
  auth:
    response-key-id: auth-rehearsal
    response-public-key: $(cat "$w/auth.pub")
  memory:
    key-id: listing-rehearsal
    private-key-file: $w/listing.pem
service:
  identity:
    key-id: listing-rehearsal
    private-key-file: $w/listing.pem
YML
names(){
    local name
    for name in "$@"; do
        [[ "$name" == com.bkanent.* ]] || name="com.bkanent.common.rpc.$name"
        printf '%s\n' "-D$name=dubbo://[::1]:1/$name?check=false&lazy=true"
    done
}
if [[ "$customer_match12_probe" == 1 ]]; then
    mapfile -t unused < <(names A2aBeaconRpcService AuthPermissionRpcService NotificationRpcService ListingActualViewingRpcService ListingAppointmentHistoryRpcService ListingComparisonReportVerifyRpcService ListingDirectActualViewingRpcService)
    endpoint=com.bkanent.common.rpc.ListingMasterRpcService
    unused+=("-D$endpoint=dubbo://[::1]:$listingrpc/$endpoint?serialization=fastjson2ctor")
    endpoint=com.bkanent.common.authz.AuthAuthorizationRpcService
    unused+=("-D$endpoint=dubbo://[::1]:$authrpc/$endpoint?serialization=fastjson2ctor")
else
    mapfile -t unused < <(names A2aBeaconRpcService AuthPermissionRpcService NotificationRpcService ListingMasterRpcService ListingActualViewingRpcService ListingAppointmentHistoryRpcService ListingComparisonReportVerifyRpcService ListingDirectActualViewingRpcService)
fi
case_appointment_rpcs=()
inquiry_rpc=com.bkanent.common.rpc.ListingInquiryVerifyRpcService
if [[ "$appointment_probe" == 1 || "$case_selection" == 1 || "$appointment_inbox" == 1 ]]; then
    unused+=("-D$inquiry_rpc=dubbo://[::1]:$listingrpc/$inquiry_rpc?serialization=fastjson2ctor")
    if [[ "$hr_trade_void_probe" == 1 || "$sales22_waitlist_probe" == 1 ]]; then
        # 隔离收件箱分支也必须保留合案 Customer 的既有签名 Auth 直连。
        auth_rpc=com.bkanent.common.authz.AuthAuthorizationRpcService
        unused+=("-D$auth_rpc=dubbo://[::1]:$authrpc/$auth_rpc?serialization=fastjson2ctor")
    fi
    for service in ListingViewingAppointmentRpcService ListingTemporaryAppointmentRpcService; do
        endpoint="com.bkanent.common.rpc.$service"
        case_appointment_rpcs+=("-D$endpoint=dubbo://[::1]:$customerrpc/$endpoint?serialization=fastjson2ctor")
    done
    if [[ "$appointment_probe" == 1 ]]; then
        printf 'isolated\n' > "$w/appointment-enabled"
    fi
else
    if [[ "$inquiry_day_probe" == 1 || "$hr_nonempty_probe" == 1 || "$hr_combined_probe" == 1 || "$ucid45_probe" == 1 ]]; then
        auth_rpc=com.bkanent.common.authz.AuthAuthorizationRpcService
        unused+=("-D$inquiry_rpc=dubbo://[::1]:$listingrpc/$inquiry_rpc?serialization=fastjson2ctor"
                 "-D$auth_rpc=dubbo://[::1]:$authrpc/$auth_rpc?serialization=fastjson2ctor")
    elif [[ "$formal_appointment_day_probe" == 1 ]]; then
        unused+=("-D$inquiry_rpc=dubbo://[::1]:$listingrpc/$inquiry_rpc?serialization=fastjson2ctor")
    else
        unused+=("$(names ListingInquiryVerifyRpcService)")
    fi
fi
if [[ "$viewing_month_probe" == 1 || "$viewing_inbox_chain" == 1 ]]; then
    endpoint=com.bkanent.common.rpc.ListingActualViewingRpcService
    unused+=("-D$endpoint=dubbo://[::1]:$listingrpc/$endpoint?serialization=fastjson2ctor")
    if [[ "$viewing_month_guard_probe" == 1 || "$own_viewing_month_probe" == 1 || "$exact_viewing_anomaly" == 1 ]]; then
        endpoint=com.bkanent.common.rpc.ListingDirectActualViewingRpcService
        unused+=("-D$endpoint=dubbo://[::1]:$listingrpc/$endpoint?serialization=fastjson2ctor")
    fi
fi
if [[ "${BK_INQUIRY_OWNER_APPOINTMENT_PROBE:-0}" == 1 ]]; then
    [[ "${BK_INQUIRY_OWNER_VERIFICATION_PROBE:-0}" == 1 && "$inquiry_status_origin_probe" == 1 ]] || exit 64
fi
inquiry_owner_verification_args=()
if [[ "${BK_INQUIRY_OWNER_VERIFICATION_PROBE:-0}" == 1 ]]; then
    [[ "$inquiry_status_origin_probe" == 1 && "${BK_INQUIRY_VERIFICATION_ORIGIN_PROBE:-0}" == 1 ]] || exit 64
    inquiry_owner_verification_args+=(--customer.inquiry-verification-v1.enabled=true)
fi
isolated_customer_rpcs=()
isolated_customer_args=()
if [[ "$handoff_admin_probe" == 1 ]]; then
    endpoint=com.bkanent.common.authz.HandoffIsolatedFirstViewMarketingRpc
    isolated_customer_rpcs=("-D$endpoint=dubbo://[::1]:$marketingrpc/$endpoint?serialization=fastjson2ctor&group=handoff-isolated-admin-v1&version=1.0")
    isolated_customer_args=(--spring.profiles.active=handoff-rehearsal)
fi
if [[ "$exact_viewing_anomaly" == 1 ]]; then
    # 合成管理员的完整签名权限快照大于默认传输值，只在本次隔离实例允许读取后按业务权限拒绝。
    isolated_customer_args+=(--spring.profiles.active=local,viewing-history-rehearsal --server.max-http-request-header-size=32KB)
fi
if [[ "$customer_identity13_probe" == 1 ]]; then
    # 只接本轮当前真实预约、实看和归档入口实际使用的原领域服务。
    for service in ListingDirectActualViewingRpcService ListingActualViewingRpcService ListingAppointmentHistoryRpcService ListingInquiryVerifyRpcService; do
        endpoint="com.bkanent.common.rpc.$service"
        for i in "${!unused[@]}"; do
            if [[ "${unused[$i]}" == "-D$endpoint="* ]]; then unset 'unused[i]'; fi
        done
        unused+=("-D$endpoint=dubbo://[::1]:$listingrpc/$endpoint?serialization=fastjson2ctor")
    done
fi
boot customer-service customer "$customerdb" "$customerport" "$customerrpc" "${unused[@]}" "${isolated_customer_rpcs[@]}" \
  "${hr_customer_rpc[@]}" "${inquiry_owner_verification_args[@]}" "${isolated_customer_args[@]}" "${hr_customer_props[@]}"
beacon_override=()
beacon_port=1
if "$live_sale"; then beacon_port="$authrpc"; fi
beacon_override=("-Dcom.bkanent.common.rpc.A2aBeaconRpcService=dubbo://[::1]:$beacon_port/com.bkanent.common.rpc.A2aBeaconRpcService?serialization=fastjson2ctor")
mapfile -t unused < <(names RagPrincipalRpcService RagIndexRpcService RagRetrievalRpcService)
if [[ "$appointment_probe" == 1 || "$case_selection" == 1 || "$appointment_inbox" == 1 ]]; then
    unused+=("${case_appointment_rpcs[@]}")
elif [[ "$formal_appointment_day_probe" == 1 || "$hr_nonempty_probe" == 1 || "$hr_combined_probe" == 1 || "${BK_INQUIRY_OWNER_APPOINTMENT_PROBE:-0}" == 1 ]]; then
    endpoint=com.bkanent.common.rpc.ListingViewingAppointmentRpcService
    unused+=("-D$endpoint=dubbo://[::1]:$customerrpc/$endpoint?serialization=fastjson2ctor"
             "$(names ListingTemporaryAppointmentRpcService)")
else
    mapfile -O "${#unused[@]}" -t unused < <(names ListingTemporaryAppointmentRpcService ListingViewingAppointmentRpcService)
fi
if [[ "$customer_identity13_probe" == 1 ]]; then
    endpoint=com.bkanent.common.rpc.ListingTemporaryAppointmentRpcService
    for i in "${!unused[@]}"; do
        if [[ "${unused[$i]}" == "-D$endpoint="* ]]; then unset 'unused[i]'; fi
    done
    unused+=("-D$endpoint=dubbo://[::1]:$customerrpc/$endpoint?serialization=fastjson2ctor")
fi
if [[ "$appointment_inbox" == 1 ]]; then boot_appointment_inbox; fi
name=com.bkanent.common.rpc.CustomerProfileVerifyRpcService
ucid45_listing_protocol=()
if [[ "$ucid45_probe" == 1 || "$promotion76_native" == 1 || "$customer_match12_probe" == 1 ]]; then
    # 仅此回环联验固定两端构造器编解码；ListingMaster 提供方也必须公布同一白名单。
    ucid45_listing_protocol=(--dubbo.protocol.serialization=fastjson2ctor --dubbo.protocol.prefer-serialization=fastjson2ctor)
fi
boot listing-master-service listing "$listingdb" "$listingport" "$listingrpc" "${unused[@]}" "${beacon_override[@]}" "${notice_rpc_args[@]}" "${hr_listing_rpc[@]}" \
  "-D$name=dubbo://[::1]:$customerrpc/$name?serialization=fastjson2ctor" \
  "-Dcom.bkanent.common.rpc.ListingSigningIdentityRpcService=dubbo://[::1]:$customerrpc/com.bkanent.common.rpc.ListingSigningIdentityRpcService?serialization=fastjson2ctor" \
  "-Dcom.bkanent.common.authz.AuthAuthorizationRpcService=dubbo://[::1]:$authrpc/com.bkanent.common.authz.AuthAuthorizationRpcService?serialization=fastjson2ctor" "${hr_listing_props[@]}" "${ucid45_listing_protocol[@]}"
boot_packaged_gateway() {
promotion76_audience=
promotion76_route=
if [[ "$promotion76_native" == 1 ]]; then
    promotion76_audience='      marketing-promotion-compat: marketing-content-service'
    promotion76_route="            - id: marketing-promotion-compat
              uri: http://127.0.0.1:$marketingport
              predicates: [Path=/promotions/**]"
fi
agent_audience_yaml=
agent_route_yaml=
if "$live_sale"; then
    agent_audience_yaml='      agent-service: agent-service'
    agent_route_yaml="            - id: agent-service
              uri: http://127.0.0.1:$agentport
              predicates: [Path=/agent/**]"
fi
gateway_auth_port="$authport"
if "$native_auth" && [[ "${BK_SALE_MEASURE_AUTH_HEADERS:-0}" == 1 ]]; then
    python3 "$p/packaged-auth-header-meter.py" "$authport" "$w/auth-meter-port" > "$logs/auth-header-size.log" 2>&1 & pids+=($!)
    for attempt in $(seq 1 40); do [[ ! -s "$w/auth-meter-port" ]] || break; sleep .1; done
    gateway_auth_port="$(cat "$w/auth-meter-port")"
    [[ "$gateway_auth_port" =~ ^[0-9]{1,5}$ ]]
fi
hr_gateway_yaml=
hr_gateway_args=()
if [[ "$hr_ingress_probe" == 1 ]]; then
    hr_gateway_yaml="handoff:
  hr-rehearsal:
    enabled: $([[ "$hr_complete_probe" == 1 ]] && echo true || echo false)
    key-id: hr-fixture-key
    public-key: $(cat "$w/hr-fixture.pub")"
    hr_gateway_args=(--spring.profiles.active=handoff-hr-rehearsal)
fi
cat > "$w/gw.yml" <<YML
$hr_gateway_yaml
gateway:
  authorization:
    enabled: true
    key-id: gateway-rehearsal
    private-key-path: $w/gateway.pem
    authority-public-keys:
      auth-rehearsal: $(cat "$w/auth.pub")
    route-audiences:
      listing-master-service: listing-master-service
      customer-service: customer-service
      marketing-content-service: marketing-content-service
$promotion76_audience
$agent_audience_yaml
$notification_gateway_audience
      auth-service: auth-service
  rate-limit:
    enabled: false
spring:
  cloud:
    gateway:
      server:
        webflux:
          routes:
            - id: listing-master-service
              uri: http://127.0.0.1:$listingport
              predicates: [Path=/listings/**]
            - id: marketing-content-service
              uri: http://127.0.0.1:$marketingport
              predicates: [Path=/marketing/**]
$promotion76_route
            - id: customer-service
              uri: http://127.0.0.1:$customerport
              predicates: [Path=/customers/**]
$agent_route_yaml
$notification_gateway_route
            - id: auth-service
              uri: http://127.0.0.1:$gateway_auth_port
              predicates: [Path=/auth/**]
dubbo:
  reference:
    com.bkanent.common.rpc.AuthPermissionRpcService:
      url: "dubbo://[::1]:$authrpc/com.bkanent.common.rpc.AuthPermissionRpcService"
    com.bkanent.common.authz.AuthAuthorizationRpcService:
      url: "dubbo://[::1]:$authrpc/com.bkanent.common.authz.AuthAuthorizationRpcService?serialization=fastjson2ctor"
YML
register_packaged_app gateway "${java_local[@]}" "-Dcom.bkanent.common.authz.AuthAuthorizationRpcService=dubbo://[::1]:$authrpc/com.bkanent.common.authz.AuthAuthorizationRpcService?serialization=fastjson2ctor" \
  -jar "$root/gateway/target/gateway-1.0.0-SNAPSHOT.jar" --server.address=127.0.0.1 --server.port="$gwport" --spring.config.location="file:$w/gw.yml" "${hr_gateway_args[@]}" \
  --spring.cloud.nacos.config.enabled=false --spring.cloud.nacos.discovery.enabled=false --dubbo.application.name=gateway \
  --dubbo.registry.address=N/A --dubbo.application.qos-enable=false --dubbo.protocol.port="$gwrpc"
}
if [[ "$registration_day_probe" == 1 && "$handoff_admin_probe" == 0 ]]; then
    boot_packaged_gateway
    if [[ "$inquiry_status_origin_probe" == 1 ]]; then
        source "$p/packaged-inquiry-status-origin-runtime.sh"
        verify_inquiry_status_origin
    elif [[ "$viewing_month_probe" == 1 ]]; then
        source "$p/packaged-viewing-month-runtime.sh"
        verify_viewing_month
    elif [[ "$relist_owner_probe" == 1 ]]; then
        source "$p/packaged-relist-owner-revision-runtime.sh"
        verify_relist_owner_revision
    elif [[ "$formal_appointment_day_probe" == 1 ]]; then
        source "$p/packaged-formal-appointment-day-store-runtime.sh"
        verify_formal_appointment_day_store
    elif [[ "$inquiry_day_probe" == 1 ]]; then
        source "$p/packaged-customer-inquiry-day-store-runtime.sh"
        verify_customer_inquiry_day_store
    elif [[ "$single_resubmit_day_probe" == 1 ]]; then
        source "$p/packaged-single-signing-resubmission-day-store-runtime.sh"
        verify_single_signing_resubmission_day_store
    elif [[ "$dual_resubmit_day_probe" == 1 ]]; then
        source "$p/packaged-collaboration-resubmission-day-store-runtime.sh"
        verify_collaboration_resubmission_day_store
    elif [[ "$dual_registration_day_probe" == 1 ]]; then
        source "$p/packaged-collaboration-registration-day-store-runtime.sh"
        verify_collaboration_registration_day_store
    elif [[ "$single_signing_submit_day_probe" == 1 ]]; then
        source "$p/packaged-single-signing-submission-day-store-runtime.sh"
        verify_single_signing_submission_day_store
    elif [[ "$transfer_correction_day_probe" == 1 ]]; then
        source "$p/packaged-transfer-correction-day-store-runtime.sh"
        verify_transfer_correction_day_store
    elif [[ "$transfer_first_day_probe" == 1 ]]; then
        source "$p/packaged-transfer-first-day-store-runtime.sh"
        verify_transfer_first_day_store
    elif [[ "$signing_draft_day_probe" == 1 ]]; then
        source "$p/packaged-signing-draft-day-store-runtime.sh"
        verify_signing_draft_day_store
    else
        source "$p/packaged-registration-day-store-runtime.sh"
        verify_registration_day_store
    fi
    exit 0
fi
if [[ "$customer_match12_probe" == 1 ]]; then
    boot_packaged_gateway
    if [[ "$customer_mobile14_probe" == 1 ]]; then
        customer_mobile14_verify
    elif [[ "$customer_identity13_probe" == 1 ]]; then
        customer_identity13_verify
        if [[ "$customer_person15_probe" == 1 ]]; then
            source "$p/packaged-customer-person15-native.sh"
            customer_person15_verify
            if [[ "$customer_role16_probe" == 1 ]]; then
                source "$p/packaged-customer-role16-native.sh"
                customer_role16_verify
                if [[ "$customer_role17_probe" == 1 ]]; then
                    source "$p/packaged-customer-role17-native.sh"
                    if [[ "$customer_role19_probe" == 1 ]]; then touch "$w/customer-role19-contact-fixture"; fi
                    customer_role17_verify
                    if [[ "$customer_role18_probe" == 1 ]]; then
                        source "$p/packaged-customer-role18-native.sh"
                        customer_role18_verify
                        if [[ "$customer_role19_probe" == 1 ]]; then
                            source "$p/packaged-customer-role19-native.sh"
                            customer_role19_verify
                            if [[ "$customer_role110_probe" == 1 ]]; then
                                source "$p/packaged-customer-role110-native.sh"
                                customer_role110_verify
                            fi
                        fi
                    fi
                fi
            fi
        fi
    else
        customer_match12_verify
    fi
    exit 0
fi
if [[ "$appointment_inbox" == 1 && "$derivative_inbox" == 0 && "$hr_trade_void_probe" == 0 && "$sales22_waitlist_probe" == 0 ]]; then
    boot_packaged_gateway
    if [[ "$exact_viewing_anomaly" == 1 ]]; then
        source "$p/packaged-viewing-anomaly-native.sh"
        prepare_exact_viewing_anomaly
    fi
    if [[ "${BK_VIEWING_EXACT_ANOMALY_ONLY:-0}" == 1 ]]; then
        [[ "$exact_viewing_anomaly" == 1 ]] || exit 64
    else
        verify_appointment_inbox
    fi
    if [[ "${BK_VIEWING_MONTH_FULL_CHAIN:-0}" == 1 ]]; then
        [[ "$exact_viewing_anomaly" == 1 && "${BK_VIEWING_EXACT_ANOMALY_ONLY:-0}" == 1 ]] || exit 64
        source "$p/packaged-viewing-month-live.sh"
        verify_month_live
    elif [[ "$exact_viewing_anomaly" == 1 ]]; then verify_exact_viewing_anomaly; fi
    exit 0
fi
if [[ -n "${BK_ONSALE_FRONTEND_DIR:-}" ]]; then
    # 先在四服务链完成唯一合成房源登记，再启动营销、记忆、Agent 和独占 Broker。
    boot_packaged_gateway
    [[ "$(sale_mysql_root -e 'SELECT COUNT(*) FROM bk_listing.listing_info')" == 0 ]]
    python3 "$p/packaged_frontend_listing_registration.py" "$gwport" "$listingport" "$w/pass" "$w/frontend-registered.json" \
        | tee "$logs/frontend-registration.log"
    [[ "$(sale_mysql_root -e 'SELECT COUNT(*) FROM bk_listing.listing_info')" == 1 ]]
fi

image_props=()
image_java=()
if [[ "$mode" != --source-only || "$hr_internal_case_mq_probe" == 1 || "$application_v2_probe" == 1 || "$hr_site_display_probe" == 1 || "$hr_store_first_image_probe" == 1 ]]; then
    font_default=/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc
    if [[ "$application_v2_probe" == 1 || "$hr_site_display_probe" == 1 || "$hr_store_first_image_probe" == 1 ]]; then font_default="$root/marketing-content-service/src/test/resources/imagelabel/MarketingLabelFixture.ttf"; fi
    font="$(realpath "${BK_REHEARSAL_CJK_FONT:-$font_default}")"
    [[ -r "$font" && "$font" =~ ^/[A-Za-z0-9/_.-]+$ ]]
    openssl req -x509 -newkey rsa:2048 -nodes -keyout "$w/image.key" -out "$w/image.pem" -days 1 \
      -subj /CN=127.0.0.1 -addext subjectAltName=IP:127.0.0.1 > "$logs/image-cert.log" 2>&1
    keytool_bin="${JAVA_HOME:+$JAVA_HOME/bin/}keytool"
    "$keytool_bin" -importcert -storetype PKCS12 -keystore "$w/fixture-trust.p12" -storepass changeit \
      -alias fixture-loopback -noprompt -file "$w/image.pem" >> "$logs/image-cert.log" 2>&1
    local_image_mode=serve
    [[ "$hr_internal_case_mq_probe" == 0 ]] || local_image_mode=serve-hr-case-mq
    python3 "$p/packaged-converted-case-fixture.py" "$local_image_mode" "$w" > "$logs/image-http.log" 2>&1 & pids+=($!)
    for attempt in $(seq 1 40); do [[ ! -s "$w/image-port" ]] || break; sleep .1; done
    image_port="$(cat "$w/image-port")"
    image_java=("-Djavax.net.ssl.trustStore=$w/fixture-trust.p12" "-Djavax.net.ssl.trustStorePassword=changeit" "-Djava.awt.headless=true")
    image_props=( "--marketing.reviewed-images.endpoint=https://127.0.0.1:$image_port"
                  --marketing.reviewed-images.bucket=case-fixtures
                  "--marketing.reviewed-images.access-key=$(openssl rand -hex 12)"
                  "--marketing.reviewed-images.secret-key=$(openssl rand -hex 32)"
                  "--marketing.reviewed-images.font-file=$font" )
fi
if ! "$case_mq" && [[ "$mode" == --case-mq || "$mode" == --actual-sale-mq || "$hr_internal_case_mq_probe" == 1 || "$application_v2_queue_probe" == 1 || "$hr_v2_publication_probe" == 1 ]]; then
    # 仅显式模式连接本轮新建的回环 Broker；默认用权模式无队列写入。
    source "$p/marketing-case-loopback-broker.sh"
    start_case_loopback_broker
    case_mq=true
    if [[ "$same_house_mq_probe" == 1 ]]; then
        # 只把本轮的回环 Broker 只读探针交给业务链，用于对账后才进入下一次确认。
        { printf 'exec '; printf '%q ' "${mq_java[@]}" "$p/MarketingMqRecoveryProbe.java" "$namesrv" "$topic"; printf '"$@"\n'; } \
            > "$w/same-house-broker-check"
    fi
fi
department_queue_yaml=""
if [[ "${BK_INDEPENDENT_TEXT_DEPARTMENT_ENQUEUE_PROBE:-0}" == 1 ]]; then
    [[ "$independent_text_probe" == 1 && "${BK_INDEPENDENT_TEXT_DEPARTMENT_PROBE:-0}" == 1
        && "$case_mq" == false && -z "$namesrv" && -z "$topic" ]] || exit 64
    source "$p/independent-text-loopback-broker.sh"
    start_independent_text_test_broker
    department_queue_yaml="$(cat <<ENQUEUE
  independent-text-department-enqueue-v1:
    enabled: false
    namesrv: "$department_namesrv"
    topic: "$department_topic"
    broker-address: "$department_broker_addr"
    broker-name: isolated-text
ENQUEUE
)"
fi
participant_marketing_yaml=
participant_market_rpcs=()
if [[ "$handoff_participant_probe" == 1 ]]; then
    participant_marketing_yaml="  handoff:
    participants:
      enabled: false
      seal-not-before: $(date -u +%Y-%m-%dT%H:%M:%SZ)
      caller-key-id: handoff-participant-rehearsal
      caller-private-key-file: $w/handoff-participant.pem
      auth-key-id: auth-rehearsal"
    participant_market_rpcs=("-Dcom.bkanent.common.authz.AuthAuthorizationRpcService=dubbo://[::1]:$authrpc/com.bkanent.common.authz.AuthAuthorizationRpcService?serialization=fastjson2ctor")
fi
isolated_marketing_yaml=
isolated_marketing_rpcs=()
isolated_marketing_args=()
if [[ "$handoff_admin_probe" == 1 ]]; then
    isolated_marketing_yaml="${isolated_admin_yaml/administrator-enabled: true/administrator-enabled: false}
    private-images-enabled: false
    marketing-private-key-file: $w/handoff-admin.pem"
    for service in HandoffIsolatedAdminAuthRpc HandoffIsolatedFirstViewCustomerRpc; do
        endpoint="com.bkanent.common.authz.$service"
        port="$authrpc"; [[ "$service" != HandoffIsolatedFirstViewCustomerRpc ]] || port="$customerrpc"
        isolated_marketing_rpcs+=("-D$endpoint=dubbo://[::1]:$port/$endpoint?serialization=fastjson2ctor&group=handoff-isolated-admin-v1&version=1.0")
    done
    isolated_marketing_args=(--spring.profiles.active=handoff-rehearsal)
fi
hr_marketing_yaml=
if [[ "$hr_ingress_probe" == 1 ]]; then
    hr_marketing_yaml="handoff:
  hr-rehearsal:
    enabled: false
    company-id: 50
    key-id: hr-fixture-key
    public-key: $(cat "$w/hr-fixture.pub")"
    isolated_marketing_args=(--spring.profiles.active=handoff-hr-rehearsal)
fi
cat > "$w/marketing.yml" <<YML
$hr_marketing_yaml
$(cat "$w/marketing-a2a.yaml")
$isolated_marketing_yaml
marketing:
$participant_marketing_yaml
  independent-text-draft-v1:
    enabled: false
  independent-text-review-v1:
    enabled: false
  independent-text-department-application-v1:
    enabled: false
$department_queue_yaml
$derivative_marketing_yaml
  listing-read:
    key-id: marketing-rehearsal
    signing-secret: $(cat "$w/marketing-shared")
  authorization:
    enabled: true
    audience: marketing-content-service
    authority-public-keys:
      auth-rehearsal: $(cat "$w/auth.pub")
  campaign:
    mode: $([[ "$ucid45_probe" == 1 || "$promotion76_native" == 1 ]] && echo SIMULATED || echo REAL)
    dispatch-enabled: false
    publication-mq:
      enabled: $case_mq
      namesrv-address: "$namesrv"
      topic: "$topic"
      producer-group: "$topic"
    xiaohongshu:
      login:
        enabled: false
      delivery:
        enabled: false
  publication-loss:
    worker-enabled: $([[ "$external_loss_inbox" == 1 ]] && echo true || echo false)
    notices-enabled: $([[ "$external_loss_inbox" == 1 ]] && echo true || echo false)
    external-notice-completion-enabled: $([[ "$external_loss_inbox" == 1 ]] && echo true || echo false)
    scan-delay-ms: $([[ "$external_loss_inbox" == 1 ]] && echo 1000 || echo 30000)
    notice-key-id: marketing-derivative-rehearsal
    notice-private-key-file: $w/marketing-derivative.pem
a2a:
  memory:
    key-id: marketing-rehearsal
    private-key-file: $w/gateway.pem
YML
promotion76_marketing_args=()
if [[ "$promotion76_native" == 1 ]]; then
    promotion76_marketing_args=(--spring.ai.mcp.server.enabled=true --spring.ai.mcp.server.protocol=STREAMABLE
      --spring.ai.mcp.server.name=marketing-mcp-server --spring.ai.mcp.server.streamable-http.mcp-endpoint=/mcp
      --mcp.authorization.server.enabled=true --mcp.authorization.server.caller-service=agent-service
      "--mcp.authorization.server.authority-public-keys.auth-rehearsal=$(cat "$w/auth.pub")"
      "--mcp.authorization.server.caller-public-keys.agent-rehearsal=$(cat "$w/agent.pub")"
      '--mcp.authorization.server.tool-operations[createMarketingContentDraft]=marketing.content.create.own'
      '--mcp.authorization.server.tool-operations[getMarketingCampaignReceipt]=marketing.campaign.read'
      '--mcp.authorization.server.tool-operations[prepareMarketingCampaign]=marketing.campaign.prepare'
      '--mcp.authorization.server.tool-operations[confirmMarketingCampaign]=marketing.campaign.publish'
      '--mcp.authorization.server.tool-operations[reconcileMarketingCampaignAttempt]=marketing.campaign.effects.read')
fi
if [[ "$ucid45_probe" == 1 || "$promotion76_native" == 1 ]]; then
    mapfile -t unused < <(names AuthPermissionRpcService MediaWorkerRpcService MemoryRpcService MemoryV2RpcService NotificationRpcService)
    name=com.bkanent.common.rpc.ListingMasterRpcService
    unused+=("-D$name=dubbo://[::1]:$listingrpc/$name?serialization=fastjson2ctor")
else
    mapfile -t unused < <(names ListingMasterRpcService AuthPermissionRpcService MediaWorkerRpcService MemoryRpcService MemoryV2RpcService NotificationRpcService)
fi
name=com.bkanent.common.rpc.ListingBusinessSourceRpcService
boot marketing-content-service marketing "$marketingdb" "$marketingport" "$marketingrpc" "${unused[@]}" "${beacon_override[@]}" "${derivative_marketing_rpcs[@]}" "${participant_market_rpcs[@]}" "${isolated_marketing_rpcs[@]}" \
  "${hr_marketing_rpc[@]}" "${trade_void_notice_rpc[@]}" "${image_java[@]}" "-D$name=dubbo://[::1]:$listingrpc/$name?serialization=fastjson2ctor" "${image_props[@]}" "${isolated_marketing_args[@]}" "${hr_marketing_props[@]}" "${promotion76_marketing_args[@]}"
if [[ "$hr_complete_probe" == 1 ]]; then
    boot_live_sale_agent_and_memory "${hr_agent_rpc[@]}" "${hr_agent_props[@]}"
    boot_packaged_gateway
    if [[ "$hr_trade_void_probe" == 1 ]]; then
        source "$p/packaged-completed-trade-void-runtime.sh"
        verify_packaged_completed_trade_void > >(tee -a "$logs/result.log")
        exit 0
    fi
    if [[ "$hr_linked_probe" == 1 ]]; then verify_packaged_formal_linked_hr > >(tee -a "$logs/result.log"); else verify_packaged_formal_hr > >(tee -a "$logs/result.log"); fi
    exit 0
fi
if [[ "$independent_text_probe" == 1 ]]; then
    boot_packaged_gateway
    if [[ "$hr_ingress_probe" == 1 ]]; then
        source "$p/packaged-hr-handoff-gateway-runtime.sh"
        verify_packaged_hr_handoff
        exit 0
    fi
    if [[ "$handoff_admin_probe" == 1 ]]; then
        source "$p/packaged-handoff-admin-gateway-runtime.sh"
        verify_handoff_admin_gateway
        exit 0
    fi
    if [[ "$handoff_participant_probe" == 1 ]]; then
        source "$p/packaged-handoff-participant-gateway-runtime.sh"
        verify_handoff_participant_gateway
        exit 0
    fi
    source "$p/packaged-independent-text-draft-runtime.sh"
    if [[ "${BK_INDEPENDENT_TEXT_DEPARTMENT_PROBE:-0}" == 1 ]]; then
        source "$p/packaged-independent-text-department-runtime.sh"
        verify_independent_text_department
    elif [[ "${BK_INDEPENDENT_TEXT_REVIEW_PROBE:-0}" == 1 ]]; then
        source "$p/packaged-independent-text-review-runtime.sh"
        verify_independent_text_review
    else
        verify_independent_text_draft
    fi
    exit 0
fi
if "$live_sale"; then boot_live_sale_agent_and_memory; fi
if [[ "$derivative_inbox" == 1 && "$derivative_site_probe" == 0 ]]; then
    boot_packaged_gateway
    if [[ "$external_loss_inbox" == 1 ]]; then verify_external_loss_inbox
    else verify_derivative_inbox; fi
    exit 0
fi
if [[ -z "${BK_ONSALE_FRONTEND_DIR:-}" ]]; then boot_packaged_gateway; fi
if [[ "$ucid45_probe" == 1 ]]; then
    verify_ucid45_cutover > >(tee -a "$logs/result.log")
    exit 0
fi

if [[ "$application_v2_probe" == 1 ]]; then
    # 单栈：先使用默认制品，再用同一隔离库按开关串行重启，无外部渠道。
    [[ "$live_sale" == true && "$(sale_mysql_root -e 'SELECT @@bind_address')" == 127.0.0.1 ]]
    v2_queue_props=()
    if [[ "$application_v2_queue_probe" == 1 ]]; then
        [[ "$case_mq" == true && "$namesrv" =~ ^127[.]0[.]0[.]1:[0-9]+$ ]]
        : > "$w/application-v2-queue-probe"
        v2_queue_props=(--marketing.publication.application-v2-queue.enabled=true)
    fi
    if [[ "$application_v2_loss_probe" == 1 ]]; then
        : > "$w/application-v2-loss-probe"
        if [[ "$application_v2_restore_probe" == 1 ]]; then : > "$w/application-v2-site-restore-probe"; fi
        v2_queue_props+=(--marketing.publication.application-v2-site.enabled=true
                         --marketing.publication.application-v2-loss-read.enabled=true)
    fi
    v2_apps=(auth customer listing marketing memory agent gateway)
    if [[ "$derivative_site_probe" == 1 ]]; then
        : > "$w/application-v2-derivative-site-probe"
        v2_apps=(auth notification customer listing marketing memory agent gateway)
        v2_queue_props+=(--marketing.publication.application-v2-site.enabled=true
            --marketing.publication.application-v2-loss-read.enabled=true --marketing.publication.derivative-site.enabled=true)
    fi
    for service in "${v2_apps[@]}"; do wait_frontend_mq_app_rpc "$service"; done
    target=$(python3 -c 'import uuid;print(uuid.uuid4())')
    mkdir -m 700 "$w/application-v2-media-classes"
    "${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$cp" -d "$w/application-v2-media-classes" "$p/fixtures/PackagedV2ApplicationMedia.java"
    printf '%s\n' "$java_bin" "$w/application-v2-media-classes:$cp" > "$w/application-v2-media-argv"
    printf '%s\n' "$target" > "$w/application-v2-target"
    sale_mysql_root bk_auth <<'SQL'
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id) VALUES (892,'APP_V2_TEST','合成申请目标部门','DEPARTMENT',50);
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id)
 VALUES (881,'APP_V2_STORE_TEST','合成申请原店','STORE',50,1881);
INSERT INTO auth_role_permission(role_id,permission_code)
 SELECT 13,permission_code FROM auth_permission WHERE permission_code='marketing.draft.review.own' AND active=1
 ON DUPLICATE KEY UPDATE permission_code=VALUES(permission_code);
INSERT INTO auth_role(id,role_code,role_name) VALUES (228,'APP_V2_OPERATOR_TEST','合成目标确认人');
INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin)
 SELECT 228,'pilot-application-v2-operator',password_hash,'合成目标确认人','APP_V2_OPERATOR_TEST',tenant_code,0 FROM user_account WHERE id=103;
INSERT INTO auth_user_authorization_state(user_id,status) VALUES (228,'ACTIVE');
INSERT INTO auth_user_role(user_id,role_id) VALUES (228,228);
INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES (228,892,1);
INSERT INTO auth_role_permission(role_id,permission_code)
 SELECT 228,permission_code FROM auth_permission WHERE active=1 AND permission_code='marketing.campaign.publish';
SQL
    [[ "$(sale_mysql_root bk_auth -e 'SELECT COUNT(*) FROM auth_role_permission WHERE role_id=228')" == 1 ]]
    epoch="$(sale_mysql_root bk_auth -e 'SELECT credential_epoch FROM auth_user_authorization_state WHERE user_id=228')"
    [[ "$epoch" =~ ^[1-9][0-9]*$ ]]
    sale_mysql_root bk_marketing -e "INSERT INTO marketing_independent_text_department_target VALUES ('$target',50,892,1,1); INSERT INTO marketing_independent_text_department_grant VALUES ('$target',228,1,1,$epoch,1)"
    if [[ "$application_v2_loss_probe" == 1 || "$derivative_site_probe" == 1 ]]; then
        local_loss_control_target=$(python3 -c 'import uuid;print(uuid.uuid4())')
        printf '%s\n' "$local_loss_control_target" > "$w/application-v2-loss-control-target"
        # 每公司每部门只能有一个站内目标；对照目标使用另一真实部门和具名操作者。
        sale_mysql_root bk_auth <<'SQL'
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id)
 VALUES (893,'APP_V2_LOSS_CONTROL','合成失权对照目标部门','DEPARTMENT',50);
INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin)
 SELECT 229,'pilot-application-v2-loss-control',password_hash,'合成对照目标确认人','APP_V2_OPERATOR_TEST',tenant_code,0
 FROM user_account WHERE id=103;
INSERT INTO auth_user_authorization_state(user_id,status) VALUES (229,'ACTIVE');
INSERT INTO auth_user_role(user_id,role_id) VALUES (229,228);
INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES (229,893,1);
SQL
        local_loss_control_epoch="$(sale_mysql_root bk_auth -e 'SELECT credential_epoch FROM auth_user_authorization_state WHERE user_id=229')"
        [[ "$local_loss_control_epoch" =~ ^[1-9][0-9]*$ ]]
        sale_mysql_root bk_marketing -e "INSERT INTO marketing_independent_text_department_target VALUES ('$local_loss_control_target',50,893,1,1); INSERT INTO marketing_independent_text_department_grant VALUES ('$local_loss_control_target',229,1,1,$local_loss_control_epoch,1)"
    fi
    if [[ "$promotion76_native" == 1 ]]; then promotion76_seed; fi
    python3 "$p/packaged-publication-application-v2-probe.py" "$gwport" "$w" disabled | tee -a "$logs/result.log"
    if [[ "$application_v2_queue_probe" == 1 ]]; then
        [[ "$(sale_mysql_root bk_marketing -e 'SELECT CONCAT((SELECT COUNT(*) FROM marketing_v2_publication_queue_attempt),":",(SELECT COUNT(*) FROM marketing_v2_publication_queue_grant))')" == 0:0 ]]
        "${mq_java[@]}" "$p/MarketingMqRecoveryProbe.java" "$namesrv" "$topic" --empty | tee -a "$logs/result.log"
    fi
    [[ "$(sale_mysql_root bk_marketing -e "SELECT CONCAT((SELECT COUNT(*) FROM marketing_application_body_work),':',(SELECT COUNT(*) FROM marketing_application_target_binding),':',(SELECT COUNT(*) FROM marketing_v2_publication_application),':',(SELECT COUNT(*) FROM marketing_application_body_fingerprint))")" == 0:0:0:0 ]]
    stop_packaged_apps
    app_stage=-application-v2-warm
    for service in "${v2_apps[@]}"; do
        case "$service" in
            marketing) launch_packaged_app "$service" --marketing.publication.application-v2.enabled=true --marketing.publication.work-grant.enabled=true "${v2_queue_props[@]}" \
                --marketing.image-evidence.key-id=application-v2-media "--marketing.image-evidence.public-key=$(cat "$w/application-v2-media.pub")" ;;
            agent) launch_packaged_app "$service" --marketing.publication.application-v2.enabled=true ;;
            *) launch_packaged_app "$service" ;;
        esac
        wait_frontend_mq_app_rpc "$service"
        if [[ "$promotion76_native" == 1 && "$service" == marketing ]]; then promotion76_wait_marketing_http; fi
    done
    python3 "$p/packaged-publication-application-v2-probe.py" "$gwport" "$w" warm | tee -a "$logs/result.log"
    if [[ "$promotion76_native" == 1 ]]; then
        python3 "$p/packaged-promotion76-native.py" "$gwport" "$w" warm "$marketingport" | tee -a "$logs/result.log"
        "${java_local[@]}" -cp "$cp" "$p/fixtures/PackagedPromotion76Rpc.java" "$marketingrpc" |
            tee -a "$logs/result.log"
        promotion76_physical warm | tee -a "$logs/result.log"
        if [[ "$studio41_approval_binding" == 1 ]]; then
            studio41_physical warm | tee -a "$logs/result.log"
            studio41_snapshot > "$w/studio41-claims.before"
        fi
        promotion76_snapshot > "$w/promotion76.before"
    fi
    application_snapshot() {
        sale_mysql_root bk_marketing -e '
         SELECT application_id,state,checked_at_ms,SHA2(outcome_json,256) FROM marketing_v2_publication_application ORDER BY application_id;
         SELECT draft_id,draft_revision,owner_user_id,evidence_kind,body_work_id,body_sha256,recorded_ms
           FROM marketing_application_body_link ORDER BY draft_id,draft_revision;
         SELECT company_id,body_sha256 FROM marketing_application_body_fingerprint ORDER BY company_id,body_sha256;
         SELECT content_id,revision_no,approval_id FROM marketing_workflow_draft_approval ORDER BY content_id,revision_no;
         SELECT COUNT(*) FROM marketing_publication_workflow; SELECT COUNT(*) FROM marketing_publication_delivery_attempt;'
    }
    v2_application_queue_snapshot() {
        sale_mysql_root bk_marketing -e '
            SELECT a.application_id,a.message_key,a.receipt_id,a.state,a.operator_user_id,a.applicant_user_id,
                   a.target_id,a.sequence_no,a.acceptance_sha256,a.claimed_ms,a.expires_ms,a.finished_ms,a.broker_topic,
                   a.broker_name,a.broker_message_id,a.broker_queue_id,a.broker_offset
              FROM marketing_v2_publication_queue_attempt a ORDER BY a.application_id;
            SELECT message_key,material_uuid,material_version,grant_id,expires_ms
              FROM marketing_v2_publication_queue_grant ORDER BY message_key,material_uuid;
            SELECT application_id,message_key,receipt_id,material_uuid,material_version,grant_id,event_kind,event_ms,acknowledged_ms
              FROM marketing_v2_publication_queued_grant_loss ORDER BY message_key,event_kind,grant_id;'
    }
    if [[ "$application_v2_queue_probe" == 1 ]]; then
        [[ "$(sale_mysql_root bk_marketing -e "
          SELECT CONCAT(SUM(state='ACCEPTED'),':',SUM(state='RETURNED_TO_DRAFT'),':',SUM(state='PENDING'))
            FROM marketing_v2_publication_application")" == "$((4+2*application_v2_restore_probe)):1:0" ]]
        IFS= read -r not_sent_app < "$w/application-v2-queue-not-sent"
        [[ "$not_sent_app" =~ ^[0-9a-f-]{36}$ ]]
        # 受控领取期限在首个事务完成之前已过，确认在运输前明确 NOT_SENT，绝不人为伪造回执。
        sale_mysql_root bk_marketing -e "CREATE TRIGGER fixture_v2_before_send_expiry BEFORE INSERT ON marketing_v2_publication_queue_attempt
            FOR EACH ROW SET NEW.expires_ms=IF(NEW.application_id='$not_sent_app',NEW.claimed_ms+1+SLEEP(0.05),NEW.expires_ms)"
        python3 "$p/packaged-publication-application-v2-probe.py" "$gwport" "$w" queue-not-sent | tee -a "$logs/result.log"
        sale_mysql_root bk_marketing -e 'DROP TRIGGER fixture_v2_before_send_expiry'
        python3 "$p/packaged-publication-application-v2-probe.py" "$gwport" "$w" queue-fresh-retry | tee -a "$logs/result.log"
        IFS= read -r unknown_app < "$w/application-v2-queue-unknown"
        [[ "$unknown_app" =~ ^[0-9a-f-]{36}$ ]]
        # 隔离故障只丢本案 ACK 落库。Broker 按真实网络原键接收；异常不得假装未知未发。
        sale_mysql_root bk_marketing -e "CREATE TRIGGER fixture_drop_v2_original_ack BEFORE UPDATE ON marketing_v2_publication_queue_attempt
            FOR EACH ROW SET NEW.state=IF(NEW.application_id='$unknown_app' AND NEW.state='ENQUEUED',NULL,NEW.state)"
        python3 "$p/packaged-publication-application-v2-probe.py" "$gwport" "$w" queue-unknown | tee -a "$logs/result.log"
        sale_mysql_root bk_marketing -e 'DROP TRIGGER fixture_drop_v2_original_ack'
        [[ "$(sale_mysql_root bk_marketing -e "
          SELECT CONCAT(SUM(a.state='ENQUEUED' AND a.broker_topic IS NOT NULL AND a.broker_offset IN (0,1)),':',
                        SUM(a.state='CLAIMED' AND a.application_id='$unknown_app' AND a.broker_offset IS NULL AND a.finished_ms IS NULL),':',
                        SUM(a.state='NOT_SENT' AND a.application_id='$not_sent_app' AND a.broker_offset IS NULL AND a.finished_ms IS NOT NULL),':',
                        SUM(a.operator_user_id=228 AND a.applicant_user_id=103),':',
                        SUM(BINARY a.acceptance_sha256=BINARY SHA2(b.outcome_json,256)),':',COUNT(DISTINCT a.message_key),':',
                        SUM(a.sequence_no=2 AND a.broker_offset=1 AND previous.application_id='$not_sent_app'
                            AND previous.sequence_no=1 AND a.logical_key=previous.logical_key))
            FROM marketing_v2_publication_queue_attempt a JOIN marketing_v2_publication_application b
              ON b.application_id=a.application_id AND b.state='ACCEPTED'
              LEFT JOIN marketing_v2_publication_queue_attempt previous ON previous.message_key=a.predecessor_key")" == 2:1:1:4:4:4:1 ]]
        [[ "$(sale_mysql_root bk_marketing -e "
          SELECT CONCAT(SUM(v.event_kind='REVOKED'),':',SUM(v.event_kind='EXPIRED'),':',
                        SUM(v.event_ms<=v.acknowledged_ms),':',COUNT(DISTINCT v.message_key),':',COUNT(DISTINCT v.grant_id))
            FROM marketing_v2_publication_queued_grant_loss v")" == 1:1:2:1:2 ]]
        [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_v2_publication_queue_grant')" == 2 ]]
        "${mq_java[@]}" "$p/MarketingMqRecoveryProbe.java" "$namesrv" "$topic" --application-v2-queue \
            "$w/application-v2-queue-requests.json" | tee "$w/application-v2-queue.broker-before" | tee -a "$logs/result.log"
        v2_application_queue_snapshot > "$w/application-v2-queue.before"
        if [[ "$application_v2_loss_probe" == 1 ]]; then
            v2_application_loss_snapshot() {
                sale_mysql_root bk_marketing -e '
                    SELECT application_id,accepted_sha256,application_task_id FROM marketing_v2_publication_site_origin ORDER BY application_id;
                    SELECT display_id,application_id,approval_id,publisher_id,shown_at_ms FROM marketing_v2_publication_site_display ORDER BY display_id;
                    SELECT display_id,position_no,work_uuid,work_version,source_sha256,rendered_sha256,original_grant_id
                      FROM marketing_v2_publication_site_material ORDER BY display_id,position_no;
                    SELECT display_id,position_no,loss_grant_id,loss_ms,cutoff_ms,withdrawn_ms
                      FROM marketing_v2_publication_site_loss ORDER BY display_id,position_no;'
            }
            [[ "$(sale_mysql_root bk_marketing -e "SELECT CONCAT((SELECT COUNT(*) FROM marketing_v2_publication_site_display),':',
                (SELECT COUNT(*) FROM marketing_v2_publication_site_material),':',
                (SELECT COUNT(*) FROM marketing_v2_publication_site_loss WHERE withdrawn_ms>=loss_ms AND cutoff_ms=loss_ms))")" == "$((1+application_v2_restore_probe)):$((3+3*application_v2_restore_probe)):2" ]]
            if [[ "$application_v2_restore_probe" == 1 ]]; then
                # 三个真实受理号都来自暖机 HTTP；旧确认件只留受理，新展示只用本人新确认。
                IFS=$'\t' read -r old_app stale_app fresh_app < "$w/application-v2-site-restore-ids"
                for exact in "$old_app" "$stale_app" "$fresh_app"; do
                    [[ "$exact" =~ ^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$ ]]
                done
                [[ "$old_app" != "$stale_app" && "$old_app" != "$fresh_app" && "$stale_app" != "$fresh_app" ]]
                v2_application_restore_evidence() {
                    sale_mysql_root bk_marketing -e "SELECT old.display_id,old.approval_id,fresh.display_id,fresh.approval_id,
                       h.display_id,l.position_no,l.loss_grant_id,l.loss_ms,l.cutoff_ms,l.withdrawn_ms
                    FROM marketing_v2_publication_site_display old
                    JOIN marketing_v2_publication_site_display fresh ON fresh.logical_key=old.logical_key
                        AND fresh.application_id='$fresh_app'
                    JOIN marketing_v2_publication_site_head h ON h.logical_key=fresh.logical_key AND h.display_id=fresh.display_id
                    JOIN marketing_workflow_draft_approval a ON a.approval_id=fresh.approval_id AND a.owner_user_id=103
                    JOIN marketing_v2_publication_site_loss l ON l.display_id=old.display_id
                    WHERE old.application_id='$old_app' AND old.publisher_id=228 AND fresh.publisher_id=228
                       AND old.approval_id<>fresh.approval_id AND old.shown_at_ms<l.loss_ms
                       AND fresh.shown_at_ms>=FLOOR(UNIX_TIMESTAMP(a.approved_at)*1000)
                       AND FLOOR(UNIX_TIMESTAMP(a.approved_at)*1000)>l.loss_ms
                       AND l.cutoff_ms=l.loss_ms AND l.withdrawn_ms>=l.loss_ms
                       AND EXISTS(SELECT 1 FROM marketing_v2_publication_application sa
                                   WHERE sa.application_id='$stale_app' AND sa.state='ACCEPTED' AND sa.applicant_user_id=103)
                       AND NOT EXISTS(SELECT 1 FROM marketing_v2_publication_site_display s WHERE s.application_id='$stale_app')
                       AND NOT EXISTS(SELECT 1 FROM marketing_v2_publication_queue_attempt q
                                          WHERE q.application_id IN ('$stale_app','$fresh_app'))
                    ORDER BY l.position_no"
                }
                v2_application_restore_evidence > "$w/application-v2-site-restore-evidence.before"
                [[ "$(wc -l < "$w/application-v2-site-restore-evidence.before" | tr -d '[:space:]')" == 2 ]]
                echo PUBLICATION_V2_SITE_RESTORE_NATIVE_PHYSICAL_NEW_APPROVAL_OLD_LOSS_AND_ZERO_NEW_MQ_OK | tee -a "$logs/result.log"
            fi
            v2_application_loss_snapshot > "$w/application-v2-loss.before"
        fi
        echo PUBLICATION_V2_QUEUE_NATIVE_PHYSICAL_LATE_ACK_AND_TRUE_ORIGINAL_LOSS_CORRELATION_OK | tee -a "$logs/result.log"
    elif [[ "$derivative_site_probe" == 1 ]]; then
        # 不沿用纯申请的示例计数。确切核对两笔实际展示、一次独立权失效和两个站内原收件。
        [[ "$(sale_mysql_root bk_marketing -e "SELECT CONCAT((SELECT COUNT(*) FROM marketing_v2_publication_site_display),':',
            (SELECT COUNT(*) FROM marketing_v2_publication_site_material),':',
            (SELECT COUNT(*) FROM marketing_v2_publication_site_loss WHERE withdrawn_ms>=loss_ms AND cutoff_ms=loss_ms),':',
            (SELECT COUNT(*) FROM marketing_v2_publication_queue_attempt))")" == 2:4:1:0 ]]
        for _ in $(seq 1 40); do
            derivative_inbox_join > "$w/derivative-notice.before"
            [[ "$(wc -l < "$w/derivative-notice.before" | tr -d '[:space:]')" == 2 ]] && break
            sleep .25
        done
        [[ "$(wc -l < "$w/derivative-notice.before" | tr -d '[:space:]')" == 2 ]]
        [[ "$(sale_mysql_root -e 'SELECT COUNT(*) FROM bk_notification.notification_record')" == 2 ]]
        derivative_site_snapshot() {
            sale_mysql_root bk_marketing -e "
              SELECT image_uuid,creator_id,source_uuid,source_revision,source_hash,direct_grant_id,content_hash
                FROM marketing_root_derivative_draft ORDER BY image_uuid;
              SELECT publication_id,image_uuid,content_hash,SHA2(png_bytes,256),published_at
                FROM marketing_root_derivative_publication ORDER BY image_uuid;
              SELECT draft_content_id,draft_revision_no,image_uuid,selected_image_revision,selected_image_hash,selected_by
                FROM marketing_draft_derivative_selection ORDER BY draft_content_id,draft_revision_no,image_uuid;
              SELECT display_id,application_id,approval_id,publisher_id,shown_at_ms
                FROM marketing_v2_publication_site_display ORDER BY display_id;
              SELECT display_id,position_no,loss_grant_id,loss_ms,cutoff_ms,withdrawn_ms
                FROM marketing_v2_publication_site_loss ORDER BY display_id,position_no;
              SELECT COUNT(*) FROM marketing_v2_publication_queue_attempt;"
        }
        derivative_site_snapshot > "$w/derivative-site.before"
        echo DERIVATIVE_G1_NATIVE_PHYSICAL_TWO_SITE_TARGETS_AND_TWO_STATION_NOTICES_OK | tee -a "$logs/result.log"
    else
        [[ "$(sale_mysql_root bk_marketing -e "SELECT CONCAT(SUM(state='ACCEPTED'),':',SUM(state='RETURNED_TO_DRAFT'),':',SUM(state='PENDING')) FROM marketing_v2_publication_application")" == 6:6:0 ]]
    fi
    [[ "$(sale_mysql_root bk_marketing -e 'SELECT CONCAT((SELECT COUNT(*) FROM marketing_publication_workflow),":",(SELECT COUNT(*) FROM marketing_publication_delivery_attempt))')" == 0:0 ]]
    application_snapshot > "$w/application-v2.before"
    stop_packaged_apps
    kill "$redis_pid"; wait "$redis_pid" || true; redis_pid=
    restart_sale_mysql
    start_sale_redis cold
    app_stage=-application-v2-cold
    for service in "${v2_apps[@]}"; do
        case "$service" in
            marketing) launch_packaged_app "$service" --marketing.publication.application-v2.enabled=true --marketing.publication.work-grant.enabled=true "${v2_queue_props[@]}" \
                --marketing.image-evidence.key-id=application-v2-media "--marketing.image-evidence.public-key=$(cat "$w/application-v2-media.pub")" ;;
            agent) launch_packaged_app "$service" --marketing.publication.application-v2.enabled=true ;;
            *) launch_packaged_app "$service" ;;
        esac
        wait_frontend_mq_app_rpc "$service"
        if [[ "$promotion76_native" == 1 && "$service" == marketing ]]; then promotion76_wait_marketing_http; fi
    done
    python3 "$p/packaged-publication-application-v2-probe.py" "$gwport" "$w" cold | tee -a "$logs/result.log"
    if [[ "$promotion76_native" == 1 ]]; then
        python3 "$p/packaged-promotion76-native.py" "$gwport" "$w" cold "$marketingport" | tee -a "$logs/result.log"
        promotion76_physical cold | tee -a "$logs/result.log"
        diff -q "$w/promotion76.before" <(promotion76_snapshot)
        if [[ "$studio41_approval_binding" == 1 ]]; then
            studio41_physical cold | tee -a "$logs/result.log"
            diff -q "$w/studio41-claims.before" <(studio41_snapshot)
            studio41_old_read >> "$logs/result.log"
        fi
    fi
    diff -q "$w/application-v2.before" <(application_snapshot)
    if [[ "$application_v2_queue_probe" == 1 ]]; then
        diff -q "$w/application-v2-queue.before" <(v2_application_queue_snapshot)
        if [[ "$application_v2_loss_probe" == 1 ]]; then
            diff -q "$w/application-v2-loss.before" <(v2_application_loss_snapshot)
            if [[ "$application_v2_restore_probe" == 1 ]]; then
                diff -q "$w/application-v2-site-restore-evidence.before" <(v2_application_restore_evidence)
                echo PUBLICATION_V2_SITE_RESTORE_NATIVE_COLD_MYSQL_ORIGINAL_DEADLINES_AND_RECEIPT_OK | tee -a "$logs/result.log"
            fi
            echo PUBLICATION_V2_LOSS_NATIVE_COLD_MYSQL_EXACT_REAL_SITE_AND_ORIGINAL_ACK_OK | tee -a "$logs/result.log"
        fi
        "${mq_java[@]}" "$p/MarketingMqRecoveryProbe.java" "$namesrv" "$topic" --application-v2-queue \
            "$w/application-v2-queue-requests.json" | tee "$w/application-v2-queue.broker-after" | tee -a "$logs/result.log"
        # Broker 客户端诊断时间不属于验收证据；三条物理记录仍须逐字比较所有原字段。
        for v2_broker_phase in before after; do
            [[ "$(grep -c '^MQ_COLD_SNAPSHOT ' "$w/application-v2-queue.broker-$v2_broker_phase")" == 3 ]]
        done
        diff -q <(grep '^MQ_COLD_SNAPSHOT ' "$w/application-v2-queue.broker-before") \
            <(grep '^MQ_COLD_SNAPSHOT ' "$w/application-v2-queue.broker-after")
        echo PUBLICATION_V2_QUEUE_NATIVE_COLD_MYSQL_EXACT_AND_BROKER_NO_DUPLICATE_OK | tee -a "$logs/result.log"
    elif [[ "$derivative_site_probe" == 1 ]]; then
        diff -q "$w/derivative-notice.before" <(derivative_inbox_join)
        diff -q "$w/derivative-site.before" <(derivative_site_snapshot)
        [[ "$(sale_mysql_root -e 'SELECT COUNT(*) FROM bk_notification.notification_record')" == 2 ]]
        echo DERIVATIVE_G1_NATIVE_COLD_ACTUAL_SITE_AND_ORIGINAL_STATION_RECEIPTS_OK | tee -a "$logs/result.log"
    else
        echo PUBLICATION_APPLICATION_V2_NATIVE_COLD_EXACT_RECEIPTS_AND_ZERO_DELIVERY_OK | tee -a "$logs/result.log"
    fi
    exit 0
fi

if [[ "$store_save_probe" == 1 ]]; then
    # 只准备合成门店目录；用真实 Gateway 创建在岗成员，不预插稿、回执或原属。
    sale_mysql_root bk_auth <<'SQL'
DELETE FROM auth_org_membership WHERE user_id=103;
INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id)
VALUES (881,'SAVE_STORE_A','合成旧店','STORE',50,1881),(882,'SAVE_STORE_B','合成新店','STORE',50,1882);
SQL
    if [[ "${BK_HANDOFF_STORE_SAVE_WITNESS_PROBE:-0}" == 1 ]]; then
        sale_mysql_root bk_auth < "$p/fixtures/auth-handoff-store-save-witness.sql"
        [[ "$(sale_mysql_root bk_auth < "$p/fixtures/auth-handoff-store-save-witness-check.sql")" == 1 ]]
    fi
    python3 "$p/packaged-handoff-store-save-base.py" "$gwport" "$w/pass" "$w/save-result.json" "$listingport" "$marketingport" "$agentport" | tee "$logs/result.log"
    [[ "$(sale_mysql_root <<'SQL'
SELECT COUNT(*) FROM bk_agent.agent_supervised_draft_workflow w
JOIN bk_agent.agent_supervised_draft_command c ON c.run_id=w.run_id AND c.request_id='actual-first-save'
JOIN bk_agent.agent_supervised_draft_exchange e ON e.run_id=c.run_id AND e.request_id=c.request_id
JOIN bk_marketing.marketing_workflow_draft_task t ON t.task_id=JSON_UNQUOTE(JSON_EXTRACT(e.request_json,'$.payload.agentTaskId'))
JOIN bk_marketing.marketing_workflow_draft_receipt m ON m.task_id=t.task_id AND m.request_message_id=e.message_id
JOIN bk_marketing.marketing_workflow_draft_revision v ON v.content_id=JSON_UNQUOTE(JSON_EXTRACT(e.result_json,'$.payload.ref.contentId'))
  AND v.revision_no=JSON_EXTRACT(e.result_json,'$.payload.ref.revision')
JOIN bk_marketing.marketing_workflow_draft d ON d.content_id=v.content_id AND d.current_revision=v.revision_no AND d.owner_user_id=103
WHERE w.run_id='packaged-original-sale' AND w.actor_id='103' AND t.owner_user_id=103 AND t.run_id=w.run_id
 AND t.action_name='marketing.draft.save' AND JSON_UNQUOTE(JSON_EXTRACT(c.result_json,'$.status'))='SAVED'
 AND JSON_UNQUOTE(JSON_EXTRACT(e.result_json,'$.status'))='SUCCEEDED' AND e.observed_ms>0
 AND JSON_UNQUOTE(JSON_EXTRACT(m.result_json,'$.messageId'))=JSON_UNQUOTE(JSON_EXTRACT(e.result_json,'$.messageId'))
 AND JSON_EXTRACT(c.result_json,'$.draft.ref')=JSON_EXTRACT(e.result_json,'$.payload.ref')
 AND JSON_EXTRACT(m.result_json,'$.payload.ref')=JSON_EXTRACT(e.result_json,'$.payload.ref')
 AND v.content_hash=JSON_UNQUOTE(JSON_EXTRACT(e.result_json,'$.payload.ref.contentHash'))
 AND NOT EXISTS (SELECT 1 FROM bk_agent.agent_supervised_draft_command_origin o WHERE o.run_id=w.run_id AND o.request_id=c.request_id)
 AND NOT EXISTS (SELECT 1 FROM bk_marketing.marketing_workflow_draft_save_lineage x WHERE x.task_id=t.task_id);
SQL
)" == 1 ]]
    echo HANDOFF_STORE_ACTOR_REAL_GATEWAY_SAVE_EXACT_DURABLE_EXCHANGE_NO_DEPARTMENT_LINEAGE_OK | tee -a "$logs/result.log"
    if [[ "$hr_managed_default_off_probe" == 1 ]]; then
        # 不重启为 HR 模式。普通建档、挂牌、Agent 编排 SAVE、营销落稿已经真实执行；
        # 仍处于默认配置，用合法合成 HR 签名直达现有 Gate 和 Marketing，只应 404。
        disabled_fixture="$w/hr-managed-default-off"
        mkdir -m 700 "$disabled_fixture"
        "${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$cp" -d "$disabled_fixture" "$p/fixtures/PackagedHrIngressRebuildProbe.java"
        "${java_local[@]}" -cp "$disabled_fixture:$cp" PackagedHrIngressRebuildProbe "$gwport" "$marketingport" disabled \
            "$w/hr-fixture.pem" "$w/hr-untrusted.pem" "$w/hr-default-no-case" | tee -a "$logs/result.log"
        for d in customer listing agent marketing; do
            check_sql=''
            inputs=("$root/sql/migrations/20261222_${d}_hr_case_storage.sql")
            if [[ "$d" == marketing ]]; then inputs+=("$root/sql/migrations/20261222_marketing_hr_station_mq_origin.sql"); fi
            mapfile -t tables < <(sed -nE 's/^CREATE TABLE IF NOT EXISTS ((customer|listing|agent|marketing)_hr_[a-z0-9_]+)[[:space:]]*\(.*/\1/p' "${inputs[@]}")
            case "$d" in customer) total=9;; listing) total=25;; agent) total=7;; marketing) total=23;; esac
            [[ "${#tables[@]}" == "$total" ]]
            for t in "${tables[@]}"; do
                [[ "$t" =~ ^${d}_hr_[a-z0-9_]+$ ]]
                check_sql+="${check_sql:+ AND }NOT EXISTS(SELECT 1 FROM $t LIMIT 1)"
            done
            [[ "$(sale_mysql_root "bk_$d" -e "SELECT $check_sql")" == 1 ]]
        done
        echo HR_MANAGED_DEFAULT_OFF_REAL_NORMAL_WRITES_AND_SIGNED_HR_DENIED_FOUR_DB_ZERO_ROWS_OK | tee -a "$logs/result.log"
        exit 0
    fi
    if [[ "$store_save_witness_probe" == 1 ]]; then
        for i in $(seq 1 20); do
            [[ "$(sale_mysql_root bk_auth -e 'SELECT COUNT(*) FROM auth_handoff_store_save_witness')" == 1 ]] && break
            sleep .3
        done
        witness_exact_rows() {
            sale_mysql_root <<'SQL'
SELECT w.receipt_hash,w.draft_hash,w.actor_user_id,w.company_id,w.store_org_id,w.membership_id,w.store_revision,
       w.permission_revision,w.credential_epoch,w.authority_key_id,w.proof_signature
FROM bk_auth.auth_handoff_store_save_witness w ORDER BY w.draft_hash;
SQL
        }
        [[ "$(sale_mysql_root bk_auth -e 'SELECT COUNT(*) FROM auth_handoff_store_save_witness WHERE actor_user_id=103 AND company_id=50 AND store_org_id=881')" == 1 ]]
        witness_exact_rows > "$w/store-save-witness-v1.tsv"
        BK_STORE_SAVE_TEST_STAGE=edit python3 "$p/packaged-handoff-store-save-base.py" "$gwport" "$w/pass" "$w/save-result.json" "$listingport" "$marketingport" "$agentport" | tee -a "$logs/result.log"
        for i in $(seq 1 20); do
            [[ "$(sale_mysql_root bk_auth -e 'SELECT COUNT(*) FROM auth_handoff_store_save_witness')" == 2 ]] && break
            sleep .3
        done
        [[ "$(sale_mysql_root bk_auth -e 'SELECT COUNT(DISTINCT draft_hash) FROM auth_handoff_store_save_witness WHERE actor_user_id=103 AND store_org_id=881')" == 2 ]]
        [[ "$(sale_mysql_root <<'SQL'
SELECT COUNT(*) FROM bk_agent.agent_supervised_draft_exchange e
JOIN bk_auth.auth_handoff_store_save_witness w
 ON w.draft_hash=SHA2(CONCAT_WS(X'0A',
   CAST('store-save-exact-draft-v1' AS BINARY),
   CAST(JSON_UNQUOTE(JSON_EXTRACT(e.result_json,'$.payload.ref.contentId')) AS BINARY),
   CAST(JSON_UNQUOTE(JSON_EXTRACT(e.result_json,'$.payload.ref.revision')) AS BINARY),
   CAST(JSON_UNQUOTE(JSON_EXTRACT(e.result_json,'$.payload.ref.contentHash')) AS BINARY)),256)
 AND w.receipt_hash=SHA2(CONCAT_WS(X'0A',
   CAST('store-save-exact-receipt-v1' AS BINARY),CAST('103' AS BINARY),
   CAST(e.run_id AS BINARY),CAST(e.request_id AS BINARY),
   CAST(JSON_UNQUOTE(JSON_EXTRACT(e.request_json,'$.payload.agentTaskId')) AS BINARY),
   CAST(e.message_id AS BINARY),
   CAST(JSON_UNQUOTE(JSON_EXTRACT(e.result_json,'$.messageId')) AS BINARY),CAST(w.draft_hash AS BINARY)),256)
WHERE e.run_id='packaged-original-sale' AND e.request_id IN ('actual-first-save','actual-store-edit')
 AND JSON_UNQUOTE(JSON_EXTRACT(e.request_json,'$.kind'))='RESUME_DOMAIN'
 AND JSON_UNQUOTE(JSON_EXTRACT(e.result_json,'$.status'))='SUCCEEDED'
 AND w.actor_user_id=103 AND w.company_id=50 AND w.store_org_id=881;
SQL
)" == 2 ]]
        witness_exact_rows > "$w/store-save-witness-before-move.tsv"
        grep -Fx -f "$w/store-save-witness-v1.tsv" "$w/store-save-witness-before-move.tsv" >/dev/null
        BK_STORE_SAVE_TEST_STAGE=move-replay python3 "$p/packaged-handoff-store-save-base.py" "$gwport" "$w/pass" "$w/save-result.json" "$listingport" "$marketingport" "$agentport" | tee -a "$logs/result.log"
        [[ "$(witness_exact_rows)" == "$(cat "$w/store-save-witness-before-move.tsv")" ]]
        [[ "$(sale_mysql_root bk_auth -e "SELECT COUNT(*) FROM auth_handoff_store_save_witness w
            JOIN auth_work_store_membership_event old ON old.membership_id=w.membership_id AND old.event_slot='CLOSE' AND old.action_code='MOVE_OUT'
            JOIN auth_work_store_membership_event new ON new.auth_event_id=old.auth_event_id AND new.action_code='MOVE_IN'
            WHERE old.user_id=103 AND old.store_org_id=881 AND new.store_org_id=882 AND new.membership_id<>w.membership_id")" == 2 ]]
        [[ "$(sale_mysql_root bk_marketing -e 'SELECT COUNT(*) FROM marketing_handoff_participant_cut')" == 0 ]]
        stop_packaged_apps
        restart_sale_mysql >> "$logs/result.log"
        [[ "$(witness_exact_rows)" == "$(cat "$w/store-save-witness-before-move.tsv")" ]]
        echo HANDOFF_STORE_SAVE_WITNESS_MYSQL_8_4_11_COLD_UNCHANGED_OK | tee -a "$logs/result.log"
        echo HANDOFF_STORE_SAVE_WITNESS_REAL_MOVE_EXACT_MEMBERSHIP_NO_BACKFILL_NO_PARTICIPANT_WRITE_OK | tee -a "$logs/result.log"
    fi
    exit 0
fi
case_args=()
[[ "$mode" == --source-only ]] || case_args=("$w/image-ref" "$w/case-result.json" "$mode")
if "$live_sale"; then case_args+=("$agentport" "$w/save-result.json"); fi
if "$native_customer"; then case_args+=("$w/customer-result.json"); fi
if "$native_auth"; then case_args+=("$w/auth-result.json" "$authport"); fi
python3 "$p/packaged-listing-source-rehearsal.py" "$gwport" "$listingport" "$customerrpc" "$w/pass" "$marketingport" "${case_args[@]}" | tee "$logs/result.log"

if [[ "$expiry_probe" == 1 ]]; then
    grep -Fx 'PACKAGED_DRAFT_EXPIRY_COORDINATOR_CLOCK_ACTIVE' "$logs/agent.log"
    grep -Fx 'PACKAGED_DRAFT_EXACT_EXPIRY_GATEWAY_CONTROL_UNCHANGED_OK' "$logs/result.log"
    stop_packaged_apps
    restart_sale_mysql >> "$logs/result.log"
    # 只读核实两条原待办及准确期限都保留，旧操作没有落任何新的审核决定。
    expiry_ledger="$(sale_mysql_root <<'SQL'
START TRANSACTION READ ONLY;
SELECT COUNT(*) FROM bk_agent.agent_supervised_draft_workflow
  WHERE run_id IN ('packaged-original-sale','packaged-approval-expiry-control') AND approval_id IS NOT NULL AND approval_expires_ms IS NOT NULL;
SELECT COUNT(*) FROM bk_agent.agent_supervised_draft_command WHERE request_id='expired-decision';
SELECT COUNT(*) FROM bk_marketing.marketing_workflow_draft_audit WHERE event_kind='HUMAN_DECISION';
SELECT COUNT(*) FROM bk_marketing.marketing_workflow_draft_approval;
SELECT COUNT(*) FROM bk_marketing.marketing_publication_delivery_attempt;
COMMIT;
SQL
)"
    [[ "$expiry_ledger" == $'2\n0\n0\n0\n0' ]]
    "${mq_java[@]}" "$p/MarketingMqRecoveryProbe.java" "$namesrv" "$topic" --empty > "$logs/expiry-cold-empty.log" 2>&1
    grep -Fx 'PACKAGED_CASE_MQ_EMPTY_OK' "$logs/expiry-cold-empty.log"
    printf 'PACKAGED_DRAFT_EXACT_EXPIRY_TWO_ORIGINAL_ITEMS_ZERO_DECISIONS_COLD_OK\n' | tee -a "$logs/result.log"
    exit 0
fi
if [[ "$draft_resubmit_probe" == 1 ]]; then
    grep -Fx 'PACKAGED_MANUAL_DRAFT_RETURN_RESUBMIT_CURRENT_ONLY_OK' "$logs/result.log"
    "${mq_java[@]}" "$p/MarketingMqRecoveryProbe.java" "$namesrv" "$topic" --empty > "$logs/draft-resubmit-empty.log" 2>&1
    grep -Fx 'PACKAGED_CASE_MQ_EMPTY_OK' "$logs/draft-resubmit-empty.log"
    stop_packaged_apps
    restart_sale_mysql >> "$logs/result.log"
    if [[ "$image_resubmit_probe" == 1 ]]; then
        grep -Fx 'PACKAGED_MANUAL_IMAGE_DRAFT_RETURN_AND_REPLACE_API_OK' "$logs/result.log"
        "${java_env[@]}" BK_SALE_AGENT_MYSQL_READ_PW="$agent_read_pw" BK_SALE_MYSQL_READ_PW="$marketing_read_pw" \
            "$java_bin" -cp "$cp" "$p/PackagedImageResubmitLedger.java" "$w/image-resubmit-proof.json" "$agentdb" "$marketingdb" \
            | tee -a "$logs/result.log"
        "${mq_java[@]}" "$p/MarketingMqRecoveryProbe.java" "$namesrv" "$topic" --empty > "$logs/image-resubmit-cold-empty.log" 2>&1
        grep -Fx 'PACKAGED_CASE_MQ_EMPTY_OK' "$logs/image-resubmit-cold-empty.log"
        exit 0
    fi
    # 两域账本同时确认旧决定与新批准分属两次送审，历史请求不写第三份决定。
    resubmit_ledger="$(sale_mysql_root <<'SQL'
START TRANSACTION READ ONLY;
SELECT COUNT(*) FROM bk_agent.agent_supervised_draft_command
  WHERE run_id='packaged-original-sale' AND request_id='resubmit-original-return'
    AND JSON_UNQUOTE(JSON_EXTRACT(result_json,'$.failure.code'))='DRAFT_RETURNED'
    AND JSON_UNQUOTE(JSON_EXTRACT(result_json,'$.draft.ref.revision'))='1';
SELECT COUNT(*) FROM bk_agent.agent_supervised_draft_command
  WHERE run_id='packaged-original-sale' AND request_id='resubmit-current-approve'
    AND JSON_UNQUOTE(JSON_EXTRACT(result_json,'$.status'))='APPROVED'
    AND JSON_UNQUOTE(JSON_EXTRACT(result_json,'$.draft.ref.revision'))='2';
SELECT COUNT(*) FROM bk_marketing.marketing_workflow_draft_audit a
  JOIN bk_marketing.marketing_workflow_draft_task t ON t.task_id=a.task_id
  WHERE t.run_id='packaged-original-sale' AND a.event_kind='HUMAN_DECISION';
SELECT COUNT(*) FROM bk_marketing.marketing_workflow_draft_approval p
  JOIN bk_marketing.marketing_workflow_draft_task t ON t.task_id=p.task_id
  WHERE t.run_id='packaged-original-sale' AND p.revision_no=2 AND p.owner_user_id=103;
SELECT COUNT(*) FROM bk_marketing.marketing_workflow_draft_approval;
SELECT COUNT(*) FROM bk_marketing.marketing_workflow_draft_revision;
SELECT COUNT(*) FROM bk_marketing.marketing_publication_delivery_attempt;
COMMIT;
SQL
)"
    [[ "$resubmit_ledger" == $'1\n1\n2\n1\n1\n2\n0' ]]
    printf 'PACKAGED_MANUAL_DRAFT_TWO_REVISIONS_TWO_DECISIONS_MYSQL_COLD_OK\n' | tee -a "$logs/result.log"
    exit 0
fi
if [[ "$approval_recovery_probe" == 1 ]]; then
    grep -Fx 'PACKAGED_DRAFT_APPROVAL_RECOVERED_AND_REVOKED_AT_GATEWAY_OK' "$logs/result.log"
    "${mq_java[@]}" "$p/MarketingMqRecoveryProbe.java" "$namesrv" "$topic" --empty > "$logs/approval-recovery-empty.log" 2>&1
    grep -Fx 'PACKAGED_CASE_MQ_EMPTY_OK' "$logs/approval-recovery-empty.log"
    stop_packaged_apps
    restart_sale_mysql >> "$logs/result.log"
    approval_ledger="$(sale_mysql_root <<'SQL'
START TRANSACTION READ ONLY;
SELECT COUNT(*) FROM bk_agent.agent_supervised_draft_command
  WHERE run_id='packaged-original-sale' AND request_id='pilot-approval-decision'
    AND required_operation='marketing.draft.review.own' AND JSON_UNQUOTE(JSON_EXTRACT(result_json,'$.status'))='APPROVED';
SELECT COUNT(*) FROM bk_agent.agent_supervised_draft_command
  WHERE run_id='packaged-approval-revoke-control' AND required_operation='marketing.draft.review.own';
SELECT COUNT(*) FROM bk_agent.agent_supervised_draft_workflow
  WHERE run_id='packaged-approval-revoke-control' AND approval_id IS NOT NULL;
SELECT COUNT(*) FROM bk_marketing.marketing_workflow_draft_approval WHERE owner_user_id=103;
SELECT COUNT(*) FROM bk_marketing.marketing_publication_delivery_attempt;
COMMIT;
SQL
)"
    [[ "$approval_ledger" == $'1\n0\n1\n1\n0' ]]
    printf 'PACKAGED_DRAFT_APPROVAL_ONE_DECISION_AND_PENDING_MYSQL_COLD_OK\n' | tee -a "$logs/result.log"
    exit 0
fi
if [[ "$onsale_mq_probe" == 1 ]]; then
    # PREPARE 后必须还是空 Broker；缺这次检查就不送 PUBLISH。
    "${mq_java[@]}" "$p/MarketingMqRecoveryProbe.java" "$namesrv" "$topic" --empty > "$logs/onsale-before.log" 2>&1
    grep -Fx 'PACKAGED_CASE_MQ_EMPTY_OK' "$logs/onsale-before.log"
    python3 "$p/packaged-listing-source-rehearsal.py" "$gwport" "$listingport" "$customerrpc" "$w/pass" "$marketingport" \
        "${case_args[@]}" --confirm-onsale | tee -a "$logs/result.log"
    if [[ "$onsale_revoke_probe" == 1 ]]; then
        "${mq_java[@]}" "$p/MarketingMqRecoveryProbe.java" "$namesrv" "$topic" --empty > "$logs/onsale-after-revoke.log" 2>&1
        grep -Fx 'PACKAGED_CASE_MQ_EMPTY_OK' "$logs/onsale-after-revoke.log"
        # 失败命令有工作流回执，但从未进入投递台账。只读独立核对本次固定合成范围。
        revoke_check="$(sale_mysql_root bk_marketing <<'SQL'
START TRANSACTION READ ONLY;
SELECT COUNT(*) FROM marketing_publication_delivery_attempt;
SELECT COUNT(*) FROM marketing_publication_right WHERE evidence_ref='isolated-onsale-image-right'
  AND purpose='SALES_PROMOTION' AND approved_by=108 AND revoked_by=108 AND revoked_at IS NOT NULL;
SELECT COUNT(*) FROM marketing_publication_workflow w
  JOIN marketing_publication_workflow_receipt r ON w.task_id=r.task_id
  WHERE w.run_id='packaged-direct-onsale' AND w.stage='DONE'
    AND JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.status'))='FAILED'
    AND JSON_UNQUOTE(JSON_EXTRACT(r.result_json,'$.payload.code'))='PERMISSION_DENIED';
COMMIT;
SQL
)"
        [[ "$revoke_check" == $'0\n1\n1' ]]
        printf 'PACKAGED_ONSALE_REVOKED_RIGHT_NO_DELIVERY_ATTEMPT_OK\n'
        exit 0
    fi
    "${mq_java[@]}" "$p/MarketingMqRecoveryProbe.java" "$namesrv" "$topic" --onsale "$w/onsale-receipt.json" > "$logs/onsale-readback.log" 2>&1
    grep -Fx 'PACKAGED_ONSALE_MQ_ONLY_ONE_MATCHED_MESSAGE_OK' "$logs/onsale-readback.log"
    exit 0
fi

if [[ "$shared_draft" == 1 ]]; then
    python3 "$p/packaged-shared-draft-upgrade.py" "$gwport" "$w/pass" "$w/shared-draft.json" | tee -a "$logs/result.log"
fi

if "$rollback_api"; then
    run_sale_readonly_rollback > >(tee -a "$logs/result.log")
fi

if [[ "$same_house_mq_probe" == 1 ]]; then
    # 冷启前先独立保存两条真实消息，准备复核冷启前后两条完整字节。
    "${mq_java[@]}" "$p/MarketingMqRecoveryProbe.java" "$namesrv" "$topic" --same-house \
        "$w/onsale-receipt.json" "$w/case-result.json" > "$logs/mq-before-cold.log" 2>&1
    grep -Fx 'PACKAGED_SAME_HOUSE_TWO_EXACT_MESSAGES_OK' "$logs/mq-before-cold.log"
fi

# 停止实际应用后独立重开临时库，读取原房源和同一笔签约、过户凭据。
stop_packaged_apps
ledger_java=("${java_local[@]}")
if "$native_marketing"; then
    restart_sale_mysql >> "$logs/result.log"
    ledger_java=( "${java_env[@]}" BK_SALE_MYSQL_READ_PW="$marketing_read_pw"
        BK_SALE_LISTING_MYSQL_READ_PW="${listing_read_pw:-}" BK_SALE_CUSTOMER_MYSQL_READ_PW="${customer_read_pw:-}"
        BK_SALE_AUTH_MYSQL_READ_PW="${auth_read_pw:-}"
        BK_SALE_AGENT_MYSQL_READ_PW="${agent_read_pw:-}" BK_SALE_MEMORY_MYSQL_READ_PW="${memory_read_pw:-}" "$java_bin" )
fi
if "$cold_api"; then
    # 不保留任何业务 JVM 或 Redis 缓存；Broker 和回环传输夹具保持原实例，仅查原回执。
    kill "$redis_pid"
    wait "$redis_pid" || true
    redis_pid=
    [[ ! -e "$w/dump.rdb" && ! -e "$w/appendonlydir" ]]
    start_sale_redis cold
    app_stage=-cold
    for name in "${app_names[@]}"; do launch_packaged_app "$name"; done
    printf 'PACKAGED_COLD_RESTARTED_APPS %s\n' "${#app_names[@]}" | tee -a "$logs/result.log"
    python3 "$p/packaged-listing-source-rehearsal.py" "$gwport" "$listingport" "$customerrpc" "$w/pass" "$marketingport" \
        "${case_args[@]}" "$memoryport" "$redisport" --replay-cold | tee -a "$logs/result.log"
    if [[ "$same_house_mq_probe" == 1 && -n "${BK_SAME_HOUSE_BROWSER_PROBE:-}" ]]; then
        # 两条真实物理消息先对账，浏览器才只读在售原回执；最终仍独立再读 Broker。
        "${mq_java[@]}" "$p/MarketingMqRecoveryProbe.java" "$namesrv" "$topic" --same-house \
            "$w/onsale-receipt.json" "$w/case-result.json" > "$logs/mq-before-browser.log" 2>&1
        grep -Fx 'PACKAGED_SAME_HOUSE_TWO_EXACT_MESSAGES_OK' "$logs/mq-before-browser.log"
        "${NODE_BIN:-node}" "$BK_SAME_HOUSE_BROWSER_PROBE" "$gwport" "$w/pass" "$w/onsale-receipt.json" \
            "$logs/mq-before-browser.log" "$w/case-result.json" | tee -a "$logs/result.log"
    fi
    stop_packaged_apps
fi
if "$live_sale"; then
    sale_ledger_args=()
    if [[ "$same_house_mq_probe" == 1 ]]; then sale_ledger_args=("$w/onsale-receipt.json"); fi
    "${ledger_java[@]}" -cp "$cp" "$p/PackagedSavedSaleLedger.java" "$w/save-result.json" "$marketingdb" "$agentdb" "$memorydb" \
        "${sale_ledger_args[@]}" | tee -a "$logs/result.log"
fi
if "$native_auth"; then
    "${ledger_java[@]}" -cp "$cp" "$p/PackagedNativeAuthLedger.java" "$db" "$w/auth-result.json" | tee -a "$logs/result.log"
fi
if "$native_customer"; then
    "${ledger_java[@]}" -cp "$cp" "$p/PackagedCustomerIdentityLedger.java" "$customerdb" "$listingdb" "$w/customer-result.json" | tee -a "$logs/result.log"
fi
restore_write_evidence=()
if [[ "$restore_write_probe" == 1 ]]; then restore_write_evidence=("$w/restore-write.json"); fi
"${ledger_java[@]}" -cp "$cp" "$p/PackagedListingSourceLedger.java" "$listingdb" "$logs/result.log" "$marketingdb" \
    "${restore_write_evidence[@]}" | tee -a "$logs/result.log"
if [[ "$shared_draft" == 1 ]]; then
    "${ledger_java[@]}" -cp "$cp" "$p/PackagedSharedDraftUpgradeLedger.java" "$marketingdb" "$w/shared-draft.json" | tee -a "$logs/result.log"
fi
if [[ "$appointment_probe" == 1 ]]; then
    "${ledger_java[@]}" -cp "$cp" "$p/PackagedCaseAppointmentLedger.java" "$listingdb" "$customerdb" "$w/appointment-result.json" | tee -a "$logs/result.log"
fi
if [[ "$case_selection" == 1 ]]; then
    "${ledger_java[@]}" -cp "$cp" "$p/PackagedCaseAppointmentLedger.java" "$listingdb" "$customerdb" "$w/selection-result.json" | tee -a "$logs/result.log"
fi
case_read_evidence="$w/case-result.json"
if [[ "$restore_mq_probe" == 1 ]]; then case_read_evidence="$w/restored-mq.json"; fi
if [[ "$mode" != --source-only ]]; then
    "${ledger_java[@]}" -cp "$cp" "$p/PackagedConvertedCaseRightsLedger.java" "$marketingdb" "$case_read_evidence" \
        "${restore_write_evidence[@]}" | tee -a "$logs/result.log"
fi
if [[ "$mode" == --case-mq || "$mode" == --actual-sale-mq ]]; then
    mq_read_args=("$case_read_evidence")
    if [[ "$same_house_mq_probe" == 1 ]]; then
        mq_read_args=(--same-house "$w/onsale-receipt.json" "$case_read_evidence")
    fi
    "${mq_java[@]}" "$p/MarketingMqRecoveryProbe.java" "$namesrv" "$topic" "${mq_read_args[@]}" > "$logs/mq-readback.log" 2>&1
    if [[ "$same_house_mq_probe" == 1 ]]; then
        grep -Fx 'PACKAGED_SAME_HOUSE_TWO_EXACT_MESSAGES_OK' "$logs/mq-readback.log"
        # max 从 1 变 2 属正常；第一条的原键、位点、回执和实际字节仍须逐项相等。
        diff -u <(sed -n '/^MQ_COLD_SNAPSHOT /s/ max=1 / max=2 /p' "$w/onsale-before-case.log") \
            <(grep '^MQ_COLD_SNAPSHOT .* offset=0 ' "$logs/mq-readback.log")
        printf 'PACKAGED_SAME_HOUSE_ORIGINAL_SALE_BYTES_UNCHANGED_OK\n'
        diff -u <(grep '^MQ_COLD_SNAPSHOT ' "$logs/mq-before-cold.log") <(grep '^MQ_COLD_SNAPSHOT ' "$logs/mq-readback.log")
        printf 'PACKAGED_SAME_HOUSE_BOTH_BROKER_SNAPSHOTS_UNCHANGED_OK\n'
    fi
    grep -Fx 'PACKAGED_CASE_MQ_RECEIPT_READBACK_OK' "$logs/mq-readback.log"
    if [[ "$case_double_image" == 1 ]]; then
        grep -Fx 'PACKAGED_CASE_GROUP_MQ_RECEIPT_READBACK_OK' "$logs/mq-readback.log"
    fi
    if [[ "$case_group_pending" == 1 ]]; then
        grep -Fx 'PACKAGED_SUPERVISOR_GROUP_PENDING_EXPLICIT_SUBMIT_AND_CLOSE_OK' "$logs/result.log"
        grep -Fx 'PACKAGED_SUPERVISOR_GROUP_PENDING_HISTORICAL_SUPPRESSED_OK' "$logs/result.log"
    fi
    if [[ "$case_group_submit" == 1 ]]; then
        grep -Fx 'PACKAGED_SUPERVISOR_EXPLICIT_GROUP_SUBMIT_SAME_LEDGER_OK' "$logs/result.log"
        grep -Fx 'PACKAGED_SUPERVISOR_EXPLICIT_GROUP_SUBMIT_HISTORY_ONLY_OK' "$logs/result.log"
    fi
    if [[ "$case_group_decide" == 1 ]]; then
        grep -Fx 'PACKAGED_SUPERVISOR_GROUP_CONFIRMATION_SAME_LEDGER_OK' "$logs/result.log"
        grep -Fx 'PACKAGED_SUPERVISOR_GROUP_RETURN_SAME_LEDGER_OK' "$logs/result.log"
        grep -Fx 'PACKAGED_SUPERVISOR_GROUP_DECISION_HISTORY_ONLY_OK' "$logs/result.log"
    fi
    if [[ "$case_group_queue_loss" == 1 ]]; then
        grep -Fx 'PACKAGED_CASE_GROUP_QUEUE_EXACT_IMAGE_LOSS_ONLY_OK' "$logs/result.log"
        grep -Fx 'PACKAGED_CASE_GROUP_QUEUE_LOSS_PRESERVES_ORIGINAL_RECEIPT_OK' "$logs/result.log"
        grep -Fx 'PACKAGED_CASE_GROUP_QUEUE_LOSS_NATIVE_LEDGER_OK' "$logs/result.log"
        grep -Fx 'PACKAGED_CASE_GROUP_QUEUE_LOSS_TWO_DRAFTS_PAGED_OK' "$logs/result.log"
        grep -Fx 'PACKAGED_CASE_GROUP_QUEUE_LOSS_TWO_DRAFTS_NATIVE_OK' "$logs/result.log"
        grep -Fx 'PACKAGED_CASE_GROUP_LOSS_SECOND_MQ_READBACK_OK' "$logs/mq-readback.log"
    fi
    if [[ "$case_private_import" == 1 ]]; then
        grep -Fx 'PACKAGED_PRIVATE_IMAGE_IMPORT_AUTH_SCOPE_NO_PROVENANCE_OK' "$logs/result.log"
        grep -Fx 'PACKAGED_PRIVATE_IMAGE_IMPORT_NATIVE_LEDGER_OK' "$logs/result.log"
    fi
    case "$case_group_replacement" in
        1) grep -Fxq 'PACKAGED_CASE_GROUP_REPLACED_BEFORE_FIRST_SEND_ACK' "$logs/result.log" ;;
        2) grep -Fxq 'PACKAGED_CASE_GROUP_REPLACED_AFTER_FIRST_SEND_BLOCKED' "$logs/result.log" ;;
    esac
    if [[ "$case_group_replacement" != 0 ]]; then
        grep -Fxq 'PACKAGED_CASE_GROUP_REPLACEMENT_NATIVE_LEDGER_OK' "$logs/result.log"
    fi
fi
