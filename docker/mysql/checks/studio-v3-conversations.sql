SELECT
 (SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME IN ('studio_v3_conversation','studio_v3_work_link','studio_v3_message'))=3
 AND (SELECT GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='studio_v3_conversation' AND INDEX_NAME='uq_sv3_create')='owner_id,creation_request_id'
 AND (SELECT GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='studio_v3_message' AND INDEX_NAME='uq_sv3_message_request')='owner_id,conversation_id,request_id,role'
 AND NOT EXISTS (SELECT 1 FROM studio_v3_work_link l LEFT JOIN studio_work w ON w.work_id=l.work_id AND w.owner_id=l.owner_id WHERE w.work_id IS NULL)
 AND NOT EXISTS (SELECT 1 FROM studio_work w LEFT JOIN studio_v3_work_link l ON l.work_id=w.work_id AND l.owner_id=w.owner_id WHERE l.work_id IS NULL);
