SELECT IF(
 (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='listing_sales_company_recovery'
 AND column_name IN ('signing_id','listing_id','state','original_company_id','recovered_company_id','source_kind','source_digest','created_ms','recovered_ms','reason_code','attempts','next_attempt_ms','candidate_source_kind','candidate_company_id','candidate_receipt_digest','candidate_proof_hash'))=16
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='listing_sales_company_recovery'
 AND index_name='idx_listing_company_recovery_pending')=4
 AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='listing_sales_company_recovery'
 AND index_name='PRIMARY' AND column_name='signing_id' AND non_unique=0)=1,1,0);
