-- 账号、来源、传输和表权均须与既定清单相等。拒绝同名其它来源和额外权限。
SET @a='r01_t05_agent', @m='r01_t05_memory', @ah='172.24.0.202', @mh='172.24.0.211';
SET @ga=CONCAT(QUOTE(@a),'@',QUOTE(@ah)), @gm=CONCAT(QUOTE(@m),'@',QUOTE(@mh));
SET @services_ok=(SELECT COUNT(*)=2 AND SUM(Host=IF(User=@a,@ah,@mh) AND ssl_type='ANY' AND max_user_connections=2
            AND account_locked='N')=2 FROM mysql.user WHERE User IN (@a,@m))
    AND NOT EXISTS(SELECT 1 FROM mysql.role_edges WHERE TO_USER IN (@a,@m))
    AND NOT EXISTS(SELECT 1 FROM mysql.proxies_priv WHERE User IN (@a,@m))
    AND NOT EXISTS(SELECT 1 FROM mysql.procs_priv WHERE User IN (@a,@m))
    AND NOT EXISTS(SELECT 1 FROM mysql.global_grants WHERE User IN (@a,@m))
    AND NOT EXISTS(SELECT 1 FROM information_schema.user_privileges WHERE grantee IN (@ga,@gm)
                   AND (privilege_type<>'USAGE' OR is_grantable<>'NO'))
    AND NOT EXISTS(SELECT 1 FROM information_schema.schema_privileges WHERE grantee IN (@ga,@gm))
    AND NOT EXISTS(SELECT 1 FROM information_schema.column_privileges WHERE grantee IN (@ga,@gm))
    AND (SELECT COUNT(*)=11 AND SUM(privilege_type='SELECT' AND is_grantable='NO')=11
         AND SUM(grantee=@ga AND table_schema='bk_agent' AND table_name='agent_governance_override')=1
         AND SUM(grantee=@gm AND table_schema='bk_memory' AND table_name IN (
             'memory_rag_lock','memory_rag_projection','memory_preference_block','memory_preference_revision',
             'memory_preference_transition','memory_message','memory_source_dependency','memory_conversation',
             'memory_processing_job','memory_privacy_deletion'))=10
         FROM information_schema.table_privileges WHERE grantee IN (@ga,@gm));
-- 限制来源、连接上限及权限。禁止同名其他来源、角色、全局权限或额外授权。
SET @u='r01_t05_listing_ro', @h='172.24.0.204';
SET @g=CONCAT(QUOTE(@u),'@',QUOTE(@h));
SELECT @services_ok AND
    (SELECT COUNT(*) FROM mysql.user WHERE User=@u)=1
    AND EXISTS(SELECT 1 FROM mysql.user WHERE User=@u AND Host=@h AND ssl_type='ANY'
               AND max_user_connections=2 AND account_locked='N')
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
