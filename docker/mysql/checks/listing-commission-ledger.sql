-- 受管结构探针：真实单个标量，核对两侧事实、唯一生成和动作版本/幂等约束。
SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='listing_commission_generation'
   AND column_name IN ('completion_id','signing_id','listing_id','outcome','generated_ms'))=5
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='listing_commission_side'
   AND column_name IN ('commission_id','completion_id','signing_id','listing_id','fee_side','company_id','actor_user_id','broker_id',
      'store_org_id','store_business_id','terms_version','facts_revision','policy_id','policy_version','rate_bps','base_amount_yuan',
      'amount_yuan','terms_hash','data_hash','completed_ms','performance_month','generated_ms','version_no','status'))=24
 AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='listing_commission_action'
   AND column_name IN ('decision_id','commission_id','actor_user_id','company_id','request_id','request_hash','kind','reviewed_version',
      'resulting_version','data_hash','resulting_status','reason','decided_ms'))=13
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='listing_commission_side'
   AND index_name IN ('uq_commission_completion_side','uq_commission_signing_side') AND non_unique=0)=4
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='listing_commission_action'
   AND index_name IN ('uq_commission_action_request','uq_commission_action_version') AND non_unique=0)=4,1,0);
