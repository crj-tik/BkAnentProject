USE bk_listing;

-- New submissions freeze the signed company; an old listing/customer id does not prove a company.
SET @listing_application_queue_column = IF((SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema=DATABASE() AND table_name='listing_application' AND column_name='submitted_company_id')=0,
    'ALTER TABLE listing_application ADD COLUMN submitted_company_id BIGINT NULL', 'SELECT 1');
PREPARE listing_application_queue_column_stmt FROM @listing_application_queue_column;
EXECUTE listing_application_queue_column_stmt;
DEALLOCATE PREPARE listing_application_queue_column_stmt;

SET @listing_application_queue_index = IF((SELECT COUNT(*) FROM information_schema.statistics
    WHERE table_schema=DATABASE() AND table_name='listing_application' AND index_name='idx_listing_application_company_queue')=0,
    'ALTER TABLE listing_application ADD INDEX idx_listing_application_company_queue (submitted_company_id,status,submitted_at,application_id)', 'SELECT 1');
PREPARE listing_application_queue_index_stmt FROM @listing_application_queue_index;
EXECUTE listing_application_queue_index_stmt;
DEALLOCATE PREPARE listing_application_queue_index_stmt;
