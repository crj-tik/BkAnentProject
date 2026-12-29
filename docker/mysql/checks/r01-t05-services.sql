-- 账号、来源、传输和表权均须与既定清单相等。拒绝同名其它来源和额外权限。
SET @a='r01_t05_agent', @m='r01_t05_memory', @h='{{HOST}}';
SET @ga=CONCAT(QUOTE(@a),'@',QUOTE(@h)), @gm=CONCAT(QUOTE(@m),'@',QUOTE(@h));
SELECT (SELECT COUNT(*)=2 AND SUM(Host=@h AND ssl_type='ANY' AND max_user_connections=2
            AND account_locked='{{LOCKED}}')=2 FROM mysql.user WHERE User IN (@a,@m))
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
