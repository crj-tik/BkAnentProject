-- 限制来源、连接上限及权限。禁止同名其他来源、角色、全局权限或额外授权。
SET @u='r01_t05_listing_ro', @h='{{HOST}}';
SET @g=CONCAT(QUOTE(@u),'@',QUOTE(@h));
SELECT
    (SELECT COUNT(*) FROM mysql.user WHERE User=@u)=1
    AND EXISTS(SELECT 1 FROM mysql.user WHERE User=@u AND Host=@h AND ssl_type='ANY'
               AND max_user_connections=2 AND account_locked='{{LOCKED}}')
    AND NOT EXISTS(SELECT 1 FROM mysql.role_edges WHERE TO_USER=@u)
    AND NOT EXISTS(SELECT 1 FROM mysql.proxies_priv WHERE User=@u)
    AND NOT EXISTS(SELECT 1 FROM mysql.procs_priv WHERE User=@u)
    AND NOT EXISTS(SELECT 1 FROM mysql.global_grants WHERE User=@u)
    AND NOT EXISTS(SELECT 1 FROM information_schema.user_privileges WHERE grantee=@g
                   AND (privilege_type<>'USAGE' OR is_grantable<>'NO'))
    AND NOT EXISTS(SELECT 1 FROM information_schema.schema_privileges WHERE grantee=@g)
    AND NOT EXISTS(SELECT 1 FROM information_schema.column_privileges WHERE grantee=@g)
    AND (SELECT COUNT(*)=5 AND COUNT(DISTINCT table_name)=5
         AND SUM(table_schema='bk_listing' AND privilege_type='SELECT' AND is_grantable='NO'
                 AND table_name IN ('listing_info','listing_rag_revision','listing_signing_primary_hold',
                                    'listing_signing_registration','listing_signing_draft'))=5
         FROM information_schema.table_privileges WHERE grantee=@g);
