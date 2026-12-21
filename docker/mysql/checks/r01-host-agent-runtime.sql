-- 既有账号只接受完全相同的来源、认证方式和权限集合；额外权限、角色、可转授或少一项均拒绝。
SET @u = 'agent_host_jvm', @h = '172.24.0.1', @grantee = '''agent_host_jvm''@''172.24.0.1''';
SELECT (SELECT COUNT(*) FROM mysql.user WHERE User=@u) = 1
   AND EXISTS (SELECT 1 FROM mysql.user WHERE User=@u AND Host=@h AND plugin='caching_sha2_password'
               AND ssl_type='ANY' AND account_locked='N' AND password_expired='N')
   AND @@mandatory_roles = ''
   AND NOT EXISTS (SELECT 1 FROM mysql.role_edges WHERE TO_USER=@u OR FROM_USER=@u)
   AND NOT EXISTS (SELECT 1 FROM mysql.proxies_priv WHERE User=@u OR Proxied_user=@u)
   AND NOT EXISTS (SELECT 1 FROM mysql.global_grants WHERE User=@u)
   AND NOT EXISTS (SELECT 1 FROM information_schema.USER_PRIVILEGES WHERE GRANTEE=@grantee
                   AND (PRIVILEGE_TYPE <> 'USAGE' OR IS_GRANTABLE <> 'NO'))
   AND NOT EXISTS (SELECT 1 FROM mysql.db WHERE User=@u)
   AND NOT EXISTS (SELECT 1 FROM mysql.procs_priv WHERE User=@u)
   AND NOT EXISTS (SELECT 1 FROM mysql.columns_priv WHERE User=@u)
   AND (SELECT COUNT(*) FROM mysql.tables_priv WHERE User=@u) = 26
   AND (SELECT COUNT(*) FROM mysql.tables_priv p JOIN information_schema.tables t
          ON t.TABLE_SCHEMA=p.Db AND t.TABLE_NAME=p.Table_name AND t.TABLE_TYPE='BASE TABLE'
        WHERE p.User=@u AND p.Host=@h AND BINARY p.Db='bk_agent' AND p.Column_priv=''
          AND p.Table_priv = CASE
            WHEN BINARY p.Table_name IN ('agent_skill_snapshot','agent_supervised_publication_login_origin') THEN 'Insert'
            WHEN BINARY p.Table_name IN ('agent_task_artifact','agent_supervised_draft_command_origin','agent_supervised_draft_exchange',
                                         'agent_supervised_publication_click_origin','studio_command','studio_artifact_revision') THEN 'Select,Insert'
            WHEN BINARY p.Table_name IN ('agent_async_task','agent_async_workflow','agent_event_audit','agent_governance_override',
                                         'agent_workflow_approval_claim','agent_workflow_checkpoint','agent_orchestration_run','agent_tool_invocation',
                                         'agent_memory_cursor','agent_memory_delivery','agent_supervised_draft_workflow','agent_supervised_draft_command',
                                         'agent_supervised_publication_workflow','agent_supervised_publication_command',
                                         'studio_work','studio_message','studio_run','studio_artifact_series') THEN 'Select,Insert,Update'
          END) = 26;
