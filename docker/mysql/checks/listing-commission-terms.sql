SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='listing_commission_terms'
  AND column_name IN ('signing_id','terms_version','facts_revision','listing_id','hold_id','company_id','business_date',
  'buyer_actor','buyer_broker','buyer_store_org','buyer_store_business','seller_actor','seller_broker','seller_store_org',
  'seller_store_business','policy_id','policy_version','buyer_rate_bps','seller_rate_bps','base_amount_yuan',
  'day_store_digest','source_digest','previous_terms_hash','terms_hash','captured_ms'))=25
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='listing_commission_terms'
  AND index_name='uk_commission_terms_facts' AND non_unique=0)=2,1,0);
