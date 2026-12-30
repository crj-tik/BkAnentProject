-- 密钥不参加回读。限定单个来源、TLS、两表六权，禁止跨库访问和授权转授。
SET @u='r01_t05_qwen', @h='172.24.0.218', @db='bk_rag_t05_qwen';
SET @g=CONCAT(QUOTE(@u),'@',QUOTE(@h));
SELECT (SELECT COUNT(*) FROM mysql.user WHERE User=@u)=1
  AND EXISTS(SELECT 1 FROM mysql.user WHERE User=@u AND Host=@h AND ssl_type='ANY'
             AND max_user_connections=8 AND account_locked='{{LOCKED}}')
  AND NOT EXISTS(SELECT 1 FROM mysql.role_edges WHERE TO_USER=@u)
  AND NOT EXISTS(SELECT 1 FROM mysql.proxies_priv WHERE User=@u)
  AND NOT EXISTS(SELECT 1 FROM mysql.procs_priv WHERE User=@u)
  AND NOT EXISTS(SELECT 1 FROM mysql.global_grants WHERE User=@u)
  AND NOT EXISTS(SELECT 1 FROM information_schema.user_privileges WHERE grantee=@g
                AND (privilege_type<>'USAGE' OR is_grantable<>'NO'))
  AND NOT EXISTS(SELECT 1 FROM information_schema.schema_privileges WHERE grantee=@g)
  AND NOT EXISTS(SELECT 1 FROM information_schema.column_privileges WHERE grantee=@g)
  AND (SELECT COUNT(*)=6 AND SUM(table_schema=@db AND table_name IN ('rag_document_state','rag_index_event')
       AND privilege_type IN ('SELECT','INSERT','UPDATE') AND is_grantable='NO')=6
       FROM information_schema.table_privileges WHERE grantee=@g)
  AND (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=@db)=2
  AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=@db AND table_name='rag_document_state'
       AND column_name IN ('listing_binding_sha256','listing_vector_sha256'))=2;
