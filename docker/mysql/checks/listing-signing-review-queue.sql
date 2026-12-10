SELECT IF(
    EXISTS (SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='listing_signing_registration'
          AND column_name='registered_company_id' AND data_type='bigint' AND is_nullable='YES')
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='listing_signing_registration'
          AND index_name='idx_listing_signing_company_queue')='registered_company_id,status,registered_ms,signing_id',
    1, 0);
