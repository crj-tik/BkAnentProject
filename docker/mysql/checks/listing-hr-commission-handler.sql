-- 交接侧只能引用唯一真实佣金；同一责任链不允许分叉。
SELECT IF((SELECT COUNT(*) FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA=DATABASE()
 AND TABLE_NAME='listing_hr_commission_handler' AND COLUMN_NAME='commission_id'
 AND REFERENCED_TABLE_NAME='listing_commission_side' AND REFERENCED_COLUMN_NAME='commission_id')=1
 AND (SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
 AND TABLE_NAME='listing_hr_commission_handler' AND INDEX_NAME='uq_commission_hr_predecessor' AND NON_UNIQUE=0)=2
 AND (SELECT COUNT(*) FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA=DATABASE()
 AND TABLE_NAME='listing_hr_commission_page_member' AND REFERENCED_TABLE_NAME='hr_local_partial_member')=3
 AND (SELECT COUNT(*) FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA=DATABASE()
 AND TABLE_NAME='listing_hr_commission_page_member' AND REFERENCED_TABLE_NAME='listing_hr_commission_handler')=3
 AND (SELECT COUNT(*) FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA=DATABASE()
 AND TABLE_NAME='listing_hr_commission_origin_handler' AND REFERENCED_TABLE_NAME='listing_commission_side')=1,1,0);
