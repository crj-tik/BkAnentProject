SELECT
 (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='interview_owner_invitation')=22
 AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='interview_owner_respond_lease')=8
 AND (SELECT GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='interview_owner_invitation' AND INDEX_NAME='uq_owner_invite_revision')='session_id,relation_revision'
 AND (SELECT GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='interview_owner_invitation' AND INDEX_NAME='uq_owner_invite_request')='session_id,request_id'
 AND (SELECT COUNT(*) FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA=DATABASE() AND CONSTRAINT_NAME='fk_owner_invite_binding' AND REFERENCED_TABLE_NAME='interview_owner_trade_binding')=1
 AND (SELECT COUNT(*) FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA=DATABASE() AND CONSTRAINT_NAME='fk_owner_lease_invite' AND REFERENCED_TABLE_NAME='interview_owner_invitation')=1
 AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME IN ('interview_owner_invitation','interview_owner_respond_lease') AND COLUMN_NAME IN ('secret_hash','credential_hash','request_hash') AND COLLATION_NAME='ascii_bin')=3;
