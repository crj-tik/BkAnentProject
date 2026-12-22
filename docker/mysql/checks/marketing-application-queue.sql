SELECT IF(
    (SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()
      AND TABLE_NAME IN ('marketing_v2_publication_queue_attempt','marketing_v2_publication_queue_grant') AND ENGINE='InnoDB')=2
    AND (SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()
      AND TABLE_NAME='marketing_v2_publication_queued_grant_loss' AND TABLE_TYPE='VIEW')=1
    AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
      AND TABLE_NAME='marketing_v2_publication_queue_attempt')=25
    AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
      AND TABLE_NAME='marketing_v2_publication_queue_grant')=5
    AND (SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
      AND TABLE_NAME='marketing_v2_publication_queue_attempt' AND NON_UNIQUE=0
      AND COLUMN_NAME IN ('application_id','message_key','receipt_id','logical_key','sequence_no','predecessor_key'))=6,
    1,0);
