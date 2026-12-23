-- 仅核本次受管目录、唯一持位、精确主合同外键和本案经办表；不把缺表判空。
SELECT IF(
  (SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_TYPE='BASE TABLE'
     AND TABLE_NAME IN ('listing_signing_waitlist_cycle','listing_signing_waitlist_entry',
       'listing_signing_waitlist_action','listing_signing_waitlist_notice','listing_hr_waitlist_handler'))=5
  AND (SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='listing_signing_waitlist_entry' AND NON_UNIQUE=0 AND SEQ_IN_INDEX=1
    AND INDEX_NAME IN ('uq_waitlist_buyer_open','uq_waitlist_position','uq_waitlist_listing_promotion',
       'uq_waitlist_promotion_id','uq_waitlist_real_signing'))=5
  AND (SELECT COUNT(*) FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='listing_signing_waitlist_entry' AND COLUMN_NAME='signing_id'
    AND REFERENCED_TABLE_NAME='listing_signing_registration' AND REFERENCED_COLUMN_NAME='signing_id')=1
  AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='listing_signing_primary_hold'
    AND COLUMN_NAME='signing_id' AND IS_NULLABLE='NO')=1
  AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='listing_signing_waitlist_entry'
    AND COLUMN_NAME IN ('held_listing','waiting_buyer') AND EXTRA LIKE '%STORED GENERATED%')=2
  AND (SELECT COUNT(*) FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA=DATABASE()
    AND TABLE_NAME='listing_hr_waitlist_handler' AND COLUMN_NAME='waitlist_id'
    AND REFERENCED_TABLE_NAME='listing_signing_waitlist_entry' AND REFERENCED_COLUMN_NAME='waitlist_id')=1,
  1,0);
