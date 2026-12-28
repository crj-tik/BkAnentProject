-- 受管探针：原提报/决定、动作幂等、同一来源唯一冻结及原提交hash可空。
SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='listing_commission_rate_proposal'
 AND column_name IN ('proposal_id','listing_id','source_kind','source_id','source_version','fee_side','requested_version','company_id',
 'handler_actor','handler_broker','store_membership','store_org','store_business','store_mapping','rate_bps','reason','proposal_hash',
 'requested_ms','request_proof_hash','reviewer_user_id','reviewed_ms','review_reason','approved','review_proof_hash','review_scope','supervisor_relation_id','supervisor_relation_version'))=27
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='listing_commission_rate_action'
 AND column_name IN ('operator_user_id','request_id','decision_kind','command_hash','proposal_id','reviewed_version',
 'resulting_version','proposal_hash','result_status','decided_ms'))=10
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='listing_commission_rate_frozen'
 AND column_name IN ('source_kind','source_id','listing_id','source_version','signing_id','company_id','buyer_version','seller_version',
 'buyer_proposal_id','seller_proposal_id','buyer_rate_bps','seller_rate_bps','plan_hash','supplied_plan_hash','frozen_ms'))=15
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='listing_commission_rate_proposal'
 AND index_name='uk_commission_rate_source_version' AND non_unique=0)=4
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='listing_commission_rate_action'
 AND index_name IN ('PRIMARY','uk_commission_rate_action_version') AND non_unique=0)=4
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='listing_commission_rate_frozen'
 AND index_name IN ('PRIMARY','uk_commission_rate_signing') AND non_unique=0)=3,1,0);
