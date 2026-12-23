SELECT
  (SELECT COUNT(*) FROM information_schema.COLUMNS
   WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='owner_entrust_record' AND COLUMN_NAME='listing_id'
     AND DATA_TYPE='bigint' AND IS_NULLABLE='YES')=1
  AND (SELECT COUNT(*) FROM information_schema.STATISTICS
   WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='owner_entrust_record'
     AND INDEX_NAME='idx_owner_entrust_record_listing_id' AND COLUMN_NAME='listing_id')=1;
