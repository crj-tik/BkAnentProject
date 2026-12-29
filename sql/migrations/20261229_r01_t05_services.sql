-- 仅限当前工作台地址。先锁定建号，再按业务读路径分别授权，不借用管理或其他服务账号。
CREATE USER 'r01_t05_agent'@'{{HOST}}' IDENTIFIED BY '{{AGENT}}' REQUIRE SSL WITH MAX_USER_CONNECTIONS 2 ACCOUNT LOCK;
CREATE USER 'r01_t05_memory'@'{{HOST}}' IDENTIFIED BY '{{MEMORY}}' REQUIRE SSL WITH MAX_USER_CONNECTIONS 2 ACCOUNT LOCK;
GRANT SELECT ON bk_agent.agent_governance_override TO 'r01_t05_agent'@'{{HOST}}';
GRANT SELECT ON bk_memory.memory_rag_lock TO 'r01_t05_memory'@'{{HOST}}';
GRANT SELECT ON bk_memory.memory_rag_projection TO 'r01_t05_memory'@'{{HOST}}';
GRANT SELECT ON bk_memory.memory_preference_block TO 'r01_t05_memory'@'{{HOST}}';
GRANT SELECT ON bk_memory.memory_preference_revision TO 'r01_t05_memory'@'{{HOST}}';
GRANT SELECT ON bk_memory.memory_preference_transition TO 'r01_t05_memory'@'{{HOST}}';
GRANT SELECT ON bk_memory.memory_message TO 'r01_t05_memory'@'{{HOST}}';
GRANT SELECT ON bk_memory.memory_source_dependency TO 'r01_t05_memory'@'{{HOST}}';
GRANT SELECT ON bk_memory.memory_conversation TO 'r01_t05_memory'@'{{HOST}}';
GRANT SELECT ON bk_memory.memory_processing_job TO 'r01_t05_memory'@'{{HOST}}';
GRANT SELECT ON bk_memory.memory_privacy_deletion TO 'r01_t05_memory'@'{{HOST}}';
