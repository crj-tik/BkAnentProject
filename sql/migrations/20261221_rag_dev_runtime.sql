-- 仅新建独立开发库。遇到同名用户直接拒绝，避免为已有身份扩权或更改密码。
SET @create_account = CONCAT('CREATE USER ''rag_runtime''@''%'' IDENTIFIED BY ', QUOTE(@rag_dev_password));
PREPARE create_account FROM @create_account;
EXECUTE create_account;
DEALLOCATE PREPARE create_account;
GRANT SELECT, INSERT, UPDATE ON bk_rag.rag_document_state TO 'rag_runtime'@'%';
GRANT SELECT, INSERT, UPDATE ON bk_rag.rag_index_event TO 'rag_runtime'@'%';
