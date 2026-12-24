-- 留存本次撤票的实际认证主体及权限事实；旧票没有可核操作者时保持NULL。
USE bk_interview;
SET @ticket_revoker=(
  SELECT IF(COUNT(*)=0,'ALTER TABLE interview_participant_ticket ADD COLUMN revoked_by_user_id BIGINT NULL','SELECT 1')
  FROM information_schema.columns WHERE table_schema=DATABASE()
     AND table_name='interview_participant_ticket' AND column_name='revoked_by_user_id'
);
PREPARE ticket_revoker FROM @ticket_revoker;
EXECUTE ticket_revoker;
DEALLOCATE PREPARE ticket_revoker;
SET @ticket_revoker_revision=(
  SELECT IF(COUNT(*)=0,'ALTER TABLE interview_participant_ticket ADD COLUMN revoked_by_permission_revision BIGINT NULL','SELECT 1')
  FROM information_schema.columns WHERE table_schema=DATABASE()
     AND table_name='interview_participant_ticket' AND column_name='revoked_by_permission_revision'
);
PREPARE ticket_revoker_revision FROM @ticket_revoker_revision;
EXECUTE ticket_revoker_revision;
DEALLOCATE PREPARE ticket_revoker_revision;
SET @ticket_revoked_operation=(
  SELECT IF(COUNT(*)=0,'ALTER TABLE interview_participant_ticket ADD COLUMN revoked_operation VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL','SELECT 1')
  FROM information_schema.columns WHERE table_schema=DATABASE()
     AND table_name='interview_participant_ticket' AND column_name='revoked_operation'
);
PREPARE ticket_revoked_operation FROM @ticket_revoked_operation;
EXECUTE ticket_revoked_operation;
DEALLOCATE PREPARE ticket_revoked_operation;
