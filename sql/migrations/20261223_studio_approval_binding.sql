USE bk_agent;

-- 既有历史行保留 NULL；只在后续真实本人决策通过当前审批检查时写入，旧制品仍能读写原列。
SET @studio41_subject_ddl = IF(
  EXISTS(SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_workflow_approval_claim' AND COLUMN_NAME='approval_subject_hash'),
  'SELECT 1',
  'ALTER TABLE agent_workflow_approval_claim ADD COLUMN approval_subject_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL');
PREPARE studio41_stmt FROM @studio41_subject_ddl;
EXECUTE studio41_stmt;
DEALLOCATE PREPARE studio41_stmt;

SET @studio41_decision_ddl = IF(
  EXISTS(SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_workflow_approval_claim' AND COLUMN_NAME='approval_decision_hash'),
  'SELECT 1',
  'ALTER TABLE agent_workflow_approval_claim ADD COLUMN approval_decision_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL');
PREPARE studio41_stmt FROM @studio41_decision_ddl;
EXECUTE studio41_stmt;
DEALLOCATE PREPARE studio41_stmt;
