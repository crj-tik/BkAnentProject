-- 受管结构探针核原单、实退与单次动作审计，不依赖空库或自动补造数据。
SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='listing_commission_refund_request'
  AND column_name IN ('refund_request_id','commission_id','commission_version','commission_data_hash','deal_id','listing_id','company_id','fee_side',
   'requested_amount_yuan','reason','requested_by','requested_broker','requested_ms','request_data_hash','version_no','status',
   'approval_id','approved_by','approved_ms','decision_reason','decision_scope','approval_proof_hash'))=22
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='listing_commission_refund_actual'
  AND column_name IN ('refund_id','refund_request_id','commission_id','approval_id','amount_yuan','refunded_ms','registered_ms','registered_by',
   'registered_broker','evidence_ref','refund_data_hash','performance_month','confirmation_id','confirmed_ms',
   'verification_id','verification_source_kind','verification_source','verification_request_hash','verification_receipt_hash',
   'verification_verified_ms','verification_valid_until_ms','verification_audit_hash'))=22
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='listing_commission_refund_action'
  AND column_name IN ('decision_id','operator_user_id','request_id','command_hash','kind','refund_request_id','refund_id','reviewed_version',
   'resulting_version','fact_hash','result_status','decided_ms'))=12
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='listing_commission_refund_actual'
  AND index_name IN ('uk_commission_refund_actual_request','uk_commission_refund_confirmation','uk_commission_refund_evidence','uk_commission_refund_verification') AND non_unique=0)=6
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='listing_commission_refund_action'
  AND index_name IN ('uk_commission_refund_action_request','uk_commission_refund_action_version') AND non_unique=0)=4,1,0);
