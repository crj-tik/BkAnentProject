-- 仅 r01 现有卷：入口只对全新账号执行本文件；同名既有账号只核验，不补权、不改密。
-- 密码标记本身不是有效 SQL，入口只接受受限文件中的随机十六进制值。宿主 JDBC 经实测从网桥网关进入。
CREATE USER 'agent_host_jvm'@'172.24.0.1' IDENTIFIED WITH caching_sha2_password BY <staged-agent-password> REQUIRE SSL;

-- MyBatis 的 delete/deleteById 对 BaseEntity.deleted 只发 UPDATE，不授物理删除。
GRANT SELECT, INSERT, UPDATE ON bk_agent.agent_async_task TO 'agent_host_jvm'@'172.24.0.1';
GRANT SELECT, INSERT, UPDATE ON bk_agent.agent_async_workflow TO 'agent_host_jvm'@'172.24.0.1';
GRANT SELECT, INSERT, UPDATE ON bk_agent.agent_event_audit TO 'agent_host_jvm'@'172.24.0.1';
GRANT SELECT, INSERT, UPDATE ON bk_agent.agent_governance_override TO 'agent_host_jvm'@'172.24.0.1';
GRANT SELECT, INSERT ON bk_agent.agent_task_artifact TO 'agent_host_jvm'@'172.24.0.1';
GRANT SELECT, INSERT, UPDATE ON bk_agent.agent_workflow_approval_claim TO 'agent_host_jvm'@'172.24.0.1';
GRANT SELECT, INSERT, UPDATE ON bk_agent.agent_workflow_checkpoint TO 'agent_host_jvm'@'172.24.0.1';

-- 编排、记忆投递和监督工作流按实际 JDBC 语句分表授权，历史来源记录不允许更改。
GRANT SELECT, INSERT, UPDATE ON bk_agent.agent_orchestration_run TO 'agent_host_jvm'@'172.24.0.1';
GRANT SELECT, INSERT, UPDATE ON bk_agent.agent_tool_invocation TO 'agent_host_jvm'@'172.24.0.1';
GRANT INSERT ON bk_agent.agent_skill_snapshot TO 'agent_host_jvm'@'172.24.0.1';
GRANT SELECT, INSERT, UPDATE ON bk_agent.agent_memory_cursor TO 'agent_host_jvm'@'172.24.0.1';
GRANT SELECT, INSERT, UPDATE ON bk_agent.agent_memory_delivery TO 'agent_host_jvm'@'172.24.0.1';
GRANT SELECT, INSERT, UPDATE ON bk_agent.agent_supervised_draft_workflow TO 'agent_host_jvm'@'172.24.0.1';
GRANT SELECT, INSERT, UPDATE ON bk_agent.agent_supervised_draft_command TO 'agent_host_jvm'@'172.24.0.1';
GRANT SELECT, INSERT ON bk_agent.agent_supervised_draft_command_origin TO 'agent_host_jvm'@'172.24.0.1';
GRANT SELECT, INSERT ON bk_agent.agent_supervised_draft_exchange TO 'agent_host_jvm'@'172.24.0.1';
GRANT SELECT, INSERT, UPDATE ON bk_agent.agent_supervised_publication_workflow TO 'agent_host_jvm'@'172.24.0.1';
GRANT SELECT, INSERT, UPDATE ON bk_agent.agent_supervised_publication_command TO 'agent_host_jvm'@'172.24.0.1';
GRANT SELECT, INSERT ON bk_agent.agent_supervised_publication_click_origin TO 'agent_host_jvm'@'172.24.0.1';
GRANT INSERT ON bk_agent.agent_supervised_publication_login_origin TO 'agent_host_jvm'@'172.24.0.1';

-- Studio 命令和版本只新增，现态和索引允许更新。
GRANT SELECT, INSERT, UPDATE ON bk_agent.studio_work TO 'agent_host_jvm'@'172.24.0.1';
GRANT SELECT, INSERT, UPDATE ON bk_agent.studio_message TO 'agent_host_jvm'@'172.24.0.1';
GRANT SELECT, INSERT, UPDATE ON bk_agent.studio_run TO 'agent_host_jvm'@'172.24.0.1';
GRANT SELECT, INSERT ON bk_agent.studio_command TO 'agent_host_jvm'@'172.24.0.1';
GRANT SELECT, INSERT, UPDATE ON bk_agent.studio_artifact_series TO 'agent_host_jvm'@'172.24.0.1';
GRANT SELECT, INSERT ON bk_agent.studio_artifact_revision TO 'agent_host_jvm'@'172.24.0.1';
