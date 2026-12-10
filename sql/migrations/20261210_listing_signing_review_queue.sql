USE bk_listing;

-- 仅新登记记录签名公司，不推断历史经办人的归属。
SET @signing_queue_column = IF((SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema=DATABASE() AND table_name='listing_signing_registration' AND column_name='registered_company_id')=0,
    'ALTER TABLE listing_signing_registration ADD COLUMN registered_company_id BIGINT NULL', 'SELECT 1');
PREPARE signing_queue_column_stmt FROM @signing_queue_column;
EXECUTE signing_queue_column_stmt;
DEALLOCATE PREPARE signing_queue_column_stmt;

SET @signing_queue_index = IF((SELECT COUNT(*) FROM information_schema.statistics
    WHERE table_schema=DATABASE() AND table_name='listing_signing_registration' AND index_name='idx_listing_signing_company_queue')=0,
    'ALTER TABLE listing_signing_registration ADD INDEX idx_listing_signing_company_queue (registered_company_id,status,registered_ms,signing_id)', 'SELECT 1');
PREPARE signing_queue_index_stmt FROM @signing_queue_index;
EXECUTE signing_queue_index_stmt;
DEALLOCATE PREPARE signing_queue_index_stmt;
