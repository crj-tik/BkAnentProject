-- 专用千问账本只复制现有两张受管控制表的结构。已有同名对象时不接管。
CREATE DATABASE bk_rag_t05_qwen CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
CREATE TABLE bk_rag_t05_qwen.rag_document_state LIKE bk_rag.rag_document_state;
CREATE TABLE bk_rag_t05_qwen.rag_index_event LIKE bk_rag.rag_index_event;
CREATE USER 'r01_t05_qwen'@'172.24.0.218' IDENTIFIED BY '{{PASSWORD}}'
    REQUIRE SSL WITH MAX_USER_CONNECTIONS 8 ACCOUNT LOCK;
GRANT SELECT, INSERT, UPDATE ON bk_rag_t05_qwen.rag_document_state TO 'r01_t05_qwen'@'172.24.0.218';
GRANT SELECT, INSERT, UPDATE ON bk_rag_t05_qwen.rag_index_event TO 'r01_t05_qwen'@'172.24.0.218';
-- UNLOCK
ALTER USER 'r01_t05_qwen'@'172.24.0.218' ACCOUNT UNLOCK;
