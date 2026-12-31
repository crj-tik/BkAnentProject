package com.bkanent.auth.authorization;

import com.bkanent.auth.config.AuthAuthorizationProperties;
import com.bkanent.auth.config.AuthTokenProperties;
import com.bkanent.auth.entity.UserAccountEntity;
import com.bkanent.auth.rpc.AuthAuthorizationRpcServiceImpl;
import com.bkanent.auth.service.AuthTokenService;
import com.bkanent.auth.service.InMemoryTokenRevocationStore;
import com.bkanent.common.authz.AuthzRpcOperation;
import com.bkanent.common.listing.StudioListingApplication;
import com.bkanent.common.security.ServiceIdentityCrypto;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.nio.file.Files;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 隔离链真实令牌、母运行账、授权专账和角色仓库；仅同步 RPC 传输可替换。 */
public final class StudioListingAuthFixture {
    final JdbcTemplate jdbc;
    final AuthAuthorizationProperties properties;
    final AuthorizationRepository repository;
    public final AuthAuthorizationRpcServiceImpl provider;
    private final String accessToken;
    private final AuthTokenService tokens;
    private final long company;

    public StudioListingAuthFixture(KeyPair authority, String authKeyId, KeyPair gateway, String gatewayKeyId,
            KeyPair agent, String agentKeyId, long actor, long broker, long orgStore, long businessStore,
            long company, Set<String> permissions) throws Exception {
        this.company=company;
        var base = new AuthorizationRepositoryTest();
        base.setup();
        jdbc = base.jdbc;
        for (var filename : new String[]{"20261025_authorization_account_events.sql",
                "20261026_authorization_execution_binding.sql","20261230_auth_studio_listing_submission.sql","20261230_auth_studio_scoped_action.sql","20261231_auth_studio_scoped_approval.sql"}) {
            var ddl = Files.readString(AuthorizationRepositoryTest.migrationPath().resolveSibling(filename));
            var table = Pattern.compile("CREATE TABLE IF NOT EXISTS [\\s\\S]+?;", Pattern.CASE_INSENSITIVE).matcher(ddl);
            while (table.find()) jdbc.execute(table.group().replaceAll("CHARACTER SET (ascii|utf8mb4) COLLATE (ascii|utf8mb4)_bin", "")
                    .replace(" ON UPDATE CURRENT_TIMESTAMP(6)", "").replace(" ENGINE=InnoDB", "")
                    .replaceAll(",\\s*KEY idx_auth_logout_[^)]*\\)", ""));
        }
        repository = new AuthorizationRepository(jdbc, new DataSourceTransactionManager(jdbc.getDataSource()), true);
        jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=1 WHERE policy_id=1");
        jdbc.update("INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id) VALUES(?,'SINGLE_COMPANY','本公司','COMPANY',NULL)", company);
        jdbc.update("INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id) VALUES(?,'AGENCY','原店','STORE',?,?)", orgStore,company,businessStore);
        jdbc.update("INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) VALUES(?,'test-studio-broker','not-a-credential','经办人','UNKNOWN','test',0)",actor);
        jdbc.update("INSERT INTO auth_user_authorization_state(user_id,status) VALUES(?,'ACTIVE')",actor);
        jdbc.update("INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES(?,?,1)",actor,orgStore);
        jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES(?,'BROKER',?)",actor,broker);
        jdbc.update("INSERT INTO auth_role(id,role_code,role_name,role_type,active,assignable,deleted) VALUES(702,'STUDIO_OP','房源经办','MANAGEMENT',1,1,0)");
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(?,702,1)",actor);
        grantRolePermissions(702,permissions);
        var tc = new AuthTokenProperties(); tc.setAllowRandomSecret(true);
        tokens = new AuthTokenService(tc,new InMemoryTokenRevocationStore()); tokens.initialize();
        properties = new AuthAuthorizationProperties(){@Override public PrivateKey signingKey(){return authority.getPrivate();}};
        properties.setResponseKeyId(authKeyId);
        properties.setResponsePublicKey(ServiceIdentityCrypto.encodePublicKey(authority.getPublic()));
        properties.setLibraryOrgIdentitiesEnabled(true);
        properties.setStudioListingSubmissionEnabled(true);
        properties.setTrustedCallers(Map.of(gatewayKeyId,caller("gateway",gateway,Set.of("RESOLVE_REQUEST_AUTHORIZATION"),Set.of()),
                agentKeyId,caller(StudioListingApplication.AGENT,agent,Set.of(AuthzRpcOperation.BIND_EXECUTION.name(),
                        StudioListingApplication.BIND_RPC.name(),com.bkanent.common.authz.StudioScopedAction.BIND_RPC.name(),com.bkanent.common.authz.StudioScopedAction.ADMIT_RPC.name(),com.bkanent.common.authz.StudioScopedAction.RESUME_RPC.name()),permissions)));
        provider = new AuthAuthorizationRpcServiceImpl(tokens,repository,properties);
        var account = new UserAccountEntity(); account.setId(actor); account.setUsername("test-studio-broker");
        account.setRoleCode("UNKNOWN"); account.setTenantCode("test");
        accessToken=tokens.issueAccessToken(account);
    }

    public void enableScopedActionWithDaySource(long actor,long company,long org,long business) throws Exception{
        properties.setStudioScopedActionEnabled(true);
        var ddl=Files.readString(AuthorizationRepositoryTest.migrationPath().resolveSibling("20261215_auth_work_store_membership_event.sql"));
        jdbc.execute(ddl.replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4",""));
        // 合成任职带原审计事件，同时验证真实映射、实际店、北京日源记录；不是瞬时店推断。
        long member=jdbc.queryForObject("SELECT id FROM auth_org_membership WHERE user_id=? AND org_id=?",Long.class,actor,org);
        var at=java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(5));
        String event=java.util.UUID.randomUUID().toString();
        jdbc.update("UPDATE auth_org_membership SET valid_from=? WHERE id=?",at,member);
        jdbc.update("""
            INSERT INTO auth_authorization_audit(audit_id,actor_id,actor_revision,action,target_type,target_id,event_id)
              VALUES(?,3,1,'ORG_MEMBER_ADDED','USER',?,?)""",java.util.UUID.randomUUID().toString(),actor,event);
        jdbc.update("""
            INSERT INTO auth_work_store_membership_event(membership_id,event_slot,action_code,user_id,company_id,store_org_id,store_business_id,store_org_revision,valid_from,event_at,operator_user_id,auth_event_id)
              VALUES(?,'OPEN','ADD_EFFECTIVE',?,?,?,?,1,?,?,3,?)""",member,actor,company,org,business,at,at,event);
    }
    /** 仅同壳浏览器测试允许原网关签出指定原领域入口，不更改应用 ACL。 */
    public void allowScopedBrowserOriginals(){
        for(var c:properties.getTrustedCallers().values())if("gateway".equals(c.getService())){
            var audiences=new java.util.HashSet<>(c.getAudiences());
            audiences.addAll(java.util.List.of("customer-service","listing-master-service","marketing-content-service","interview-service"));
            c.setAudiences(audiences);
        }
    }
    public void addScopedDepartment(long actor,long company,long department){
        jdbc.update("INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id) VALUES(?,'SCOPED_DEPT','合成原部门','DEPARTMENT',?)",department,company);
        jdbc.update("UPDATE auth_org_membership SET is_primary=0,status='ENDED' WHERE user_id=?",actor);
        jdbc.update("DELETE FROM auth_user_business_identity WHERE user_id=? AND identity_type='BROKER'",actor);
        jdbc.update("INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES(?,?,1)",actor,department);
    }
    public com.bkanent.common.rpc.AuthPermissionRpcService identity(){
        return new com.bkanent.common.rpc.AuthPermissionRpcService(){
            public boolean validateToken(String token){return resolvePrincipal(token)!=null;}
            public com.bkanent.common.rpc.AuthenticatedPrincipal resolvePrincipal(String token){
                var actor=tokens.parse(token);if(actor==null||!"access".equals(actor.tokenType()))return null;
                var current=repository.snapshot(actor.userId(),java.time.Instant.now()).orElse(null);
                return current==null||!"ACTIVE".equals(current.status())?null:new com.bkanent.common.rpc.AuthenticatedPrincipal(actor.userId());
            }
            public boolean hasPermission(Long id,String permission){var s=repository.snapshot(id,java.time.Instant.now()).orElse(null);return s!=null&&"ACTIVE".equals(s.status())&&s.permissions().contains(permission);}
        };
    }
    /** 专属测试主体：复用已存在职能部门，不授予其他账号业务所有权。 */
    public String addScopedReviewer(long actor,long department,Set<String> permissions){
        jdbc.update("INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) VALUES(?,?, 'synthetic-not-a-credential','隔离另一用户','UNKNOWN','test',0)",actor,"scoped-"+actor);
        jdbc.update("INSERT INTO auth_user_authorization_state(user_id,status) VALUES(?,'ACTIVE')",actor);
        jdbc.update("INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES(?,?,1)",actor,department);
        long role=800000+actor;
        jdbc.update("INSERT INTO auth_role(id,role_code,role_name,role_type,active,assignable,deleted) VALUES(?,?, '隔离角色','MANAGEMENT',1,1,0)",role,"SCOPED_ROLE_"+actor);
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(?,?,1)",actor,role);
        grantRolePermissions(role,permissions);
        var a=new UserAccountEntity();a.setId(actor);a.setUsername("scoped-"+actor);a.setRoleCode("UNKNOWN");a.setTenantCode("test");return tokens.issueAccessToken(a);
    }
    private static AuthAuthorizationProperties.TrustedCaller caller(String service, KeyPair key, Set<String> ops,
            Set<String> permissions) {
        var c = new AuthAuthorizationProperties.TrustedCaller(); c.setService(service);
        c.setPublicKey(ServiceIdentityCrypto.encodePublicKey(key.getPublic())); c.setOperations(ops);
        c.setAudiences(Set.of(StudioListingApplication.AGENT, StudioListingApplication.LISTING)); c.setPermissionCodes(permissions); return c;
    }
    /** 独立审核人仅有指定的职能角色，与经纪不共用账户、岗位或业务身份。 */
    public String addReviewer(long actor, Set<String> permissions) {
        jdbc.update("INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id) VALUES(87,'REVIEW','审核部','DEPARTMENT',?)",company);
        jdbc.update("INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) VALUES(?,'studio-reviewer','not-a-credential','审核员','UNKNOWN','test',0)",actor);
        jdbc.update("INSERT INTO auth_user_authorization_state(user_id,status) VALUES(?,'ACTIVE')",actor);
        jdbc.update("INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES(?,87,1)",actor);
        jdbc.update("INSERT INTO auth_role(id,role_code,role_name,role_type,active,assignable,deleted) VALUES(703,'STUDIO_AUDIT','真实性审核','MANAGEMENT',1,1,0)");
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(?,703,1)",actor);
        grantRolePermissions(703,permissions);
        var a=new UserAccountEntity();a.setId(actor);a.setUsername("studio-reviewer");a.setRoleCode("UNKNOWN");a.setTenantCode("test");
        return tokens.issueAccessToken(a);
    }
    private void grantRolePermissions(long role, Set<String> permissions){
        for (var op : permissions) {
            if (jdbc.queryForObject("SELECT COUNT(*) FROM auth_permission WHERE permission_code=?",Integer.class,op)==0) {
                int dot=op.indexOf('.');
                jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES(?,?,?,1,1)",op,op.substring(0,dot),op.substring(dot+1));
            }
            jdbc.update("INSERT INTO auth_role_permission(role_id,permission_code) VALUES(?,?)",role,op);
        }
    }
    public String token(){ return accessToken; }
    public void revokeScopedPermission(String permission){
        repository.mutateRole(702,"TEST_STUDIO_SCOPED_ROLE_REVOKE",db->db.update("DELETE FROM auth_role_permission WHERE role_id=702 AND permission_code=?",permission));
    }
    public int scopedWrites(){return jdbc.queryForObject("SELECT COUNT(*) FROM auth_studio_scoped_action",Integer.class);}
    public void revokeSubmissionPermission(){
        repository.mutateRole(702,"TEST_STUDIO_ROLE_CHANGE", db -> db.update(
                "DELETE FROM auth_role_permission WHERE role_id=702 AND permission_code=?", StudioListingApplication.OPERATION));
    }
}
