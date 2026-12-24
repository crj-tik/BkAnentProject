-- 只增加已接受原调用的非凭据授权停止诊断；旧调用不回填、不修改其业务结果。
USE bk_agent;
SET @bk_ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema='bk_agent' AND table_name='agent_tool_invocation' AND column_name='authorization_stop_json'), 'SELECT 1', 'ALTER TABLE bk_agent.agent_tool_invocation ADD COLUMN authorization_stop_json LONGTEXT');
PREPARE bk_statement FROM @bk_ddl;
EXECUTE bk_statement;
DEALLOCATE PREPARE bk_statement;
