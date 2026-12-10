SELECT IF(
    EXISTS (SELECT 1 FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='listing_application'
          AND column_name='submitted_company_id' AND data_type='bigint' AND is_nullable='YES')
    AND (SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM information_schema.statistics
        WHERE table_schema=DATABASE() AND table_name='listing_application'
          AND index_name='idx_listing_application_company_queue')='submitted_company_id,status,submitted_at,application_id',
    1, 0);
