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
                "20261026_authorization_execution_binding.sql","20261230_auth_studio_listing_submission.sql"}) {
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
                        StudioListingApplication.BIND_RPC.name()),permissions)));
        provider = new AuthAuthorizationRpcServiceImpl(tokens,repository,properties);
        var account = new UserAccountEntity(); account.setId(actor); account.setUsername("test-studio-broker");
        account.setRoleCode("UNKNOWN"); account.setTenantCode("test");
        accessToken=tokens.issueAccessToken(account);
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
    public void revokeSubmissionPermission(){
        repository.mutateRole(702,"TEST_STUDIO_ROLE_CHANGE", db -> db.update(
                "DELETE FROM auth_role_permission WHERE role_id=702 AND permission_code=?", StudioListingApplication.OPERATION));
    }
}
