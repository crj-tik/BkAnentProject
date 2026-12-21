-- 必须恰好是两个控制表的六项权限，不允许转授或整库读写。
SET @runtime_grantee = '''rag_runtime''@''%''';
SELECT COUNT(*) = 6
   AND SUM(TABLE_SCHEMA = 'bk_rag' AND TABLE_NAME IN ('rag_document_state', 'rag_index_event')
           AND PRIVILEGE_TYPE IN ('SELECT', 'INSERT', 'UPDATE') AND IS_GRANTABLE = 'NO') = 6
   AND NOT EXISTS (SELECT 1 FROM information_schema.SCHEMA_PRIVILEGES WHERE GRANTEE = @runtime_grantee)
   AND NOT EXISTS (SELECT 1 FROM information_schema.USER_PRIVILEGES
                   WHERE GRANTEE = @runtime_grantee AND PRIVILEGE_TYPE <> 'USAGE')
FROM information_schema.TABLE_PRIVILEGES WHERE GRANTEE = @runtime_grantee;
