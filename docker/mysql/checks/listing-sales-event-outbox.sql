SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='listing_sales_event_outbox'
  AND column_name IN ('event_id','event_kind','fact_ref','payload','state','attempts','next_attempt_ms','created_ms','sent_ms','lease_token','lease_until_ms','error_code'))=12
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='listing_sales_event_outbox'
  AND index_name='uq_listing_sales_event_fact' AND non_unique=0)=2
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='listing_sales_event_outbox'
  AND index_name='idx_listing_sales_event_pending')=3,1,0);
