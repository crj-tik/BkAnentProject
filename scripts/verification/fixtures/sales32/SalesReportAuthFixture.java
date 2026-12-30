package com.bkanent.auth.authorization;

import com.bkanent.auth.config.AuthAuthorizationProperties;
import com.bkanent.auth.config.AuthTokenProperties;
import com.bkanent.auth.entity.UserAccountEntity;
import com.bkanent.auth.rpc.AuthAuthorizationRpcServiceImpl;
import com.bkanent.auth.service.AuthTokenService;
import com.bkanent.auth.service.InMemoryTokenRevocationStore;
import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import java.security.*;
import java.time.Clock;
import java.time.Instant;
import java.util.*;

/** 复用真实 Auth H2 schema 和角色仓库，不直接签发虚构权限或门店票据。 */
public final class SalesReportAuthFixture {
    public record Actor(long actor,Long broker,long company,long org,long store,List<String> roles) {}
    private final JdbcTemplate jdbc;
    private final AuthorizationRepository repository;
    private final AuthTokenService tokens;
    public final KeyPair authority;
    public final AuthAuthorizationRpcServiceImpl provider;
    private final AuthAuthorizationProperties properties;
    public SalesReportAuthFixture(KeyPair gateway,KeyPair platform,List<Actor> actors)throws Exception{
        this(gateway,platform,null,actors);
    }
    public SalesReportAuthFixture(KeyPair gateway,KeyPair platform,KeyPair review,List<Actor> actors)throws Exception{
        this(gateway,platform,review,null,null,actors);
    }
    // 独立合成工作委托验收沿用真实Auth角色、令牌和原短票，不改变原销售验收的ACL。
    public SalesReportAuthFixture(KeyPair gateway,KeyPair platform,KeyPair review,KeyPair agent,KeyPair scopedPlatform,List<Actor> actors)throws Exception{
        this(gateway,platform,review,agent,scopedPlatform,null,actors);
    }
    public SalesReportAuthFixture(KeyPair gateway,KeyPair platform,KeyPair review,KeyPair agent,KeyPair scopedPlatform,KeyPair reviewSource,List<Actor> actors)throws Exception{
        var base=new AuthorizationRepositoryTest();base.setup();jdbc=base.jdbc;
        // 原仓库单测没有登出流水；实际网关 token 解析必须核同一真实持久表。
        String logout=java.nio.file.Files.readString(java.nio.file.Path.of("../sql/migrations/20261025_authorization_account_events.sql"));
        String table=logout.substring(logout.indexOf("CREATE TABLE")).replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                .replace(" ON UPDATE CURRENT_TIMESTAMP(6)","").replace(" ENGINE=InnoDB","")
                .replaceAll(",\s*KEY idx_auth_logout_[^\n]+","");
        jdbc.execute(table);
        repository=new AuthorizationRepository(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),true);
        jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=1 WHERE policy_id=1");
        var companies=new HashSet<Long>();var shops=new HashSet<Long>();var roleCodes=new HashMap<String,Long>();long nextRole=500;
        var codes=new LinkedHashSet<>(List.of(SalesReportScopeReceipt.OWN,SalesReportScopeReceipt.STORE,SalesReportScopeReceipt.ALL,SalesReportScopeReceipt.RANK,
                "listing.commission.read.own","listing.commission.confirm.own"));
        actors.forEach(a->codes.addAll(a.roles()));
        for(var code:codes){
            long role=nextRole++;roleCodes.put(code,role);
            jdbc.update("INSERT INTO auth_role(id,role_code,role_name,role_type,active,assignable,deleted) VALUES(?,?,?,'MANAGEMENT',1,1,0)",role,"SYNTHETIC_"+role,code);
            // 预置目录中已有的权限代码沿用原事实，不重复种入或更改权限版本。
            if(jdbc.queryForObject("SELECT COUNT(*) FROM auth_permission WHERE permission_code=?",Integer.class,code)==0)
                jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES(?,?,?,1,1)",code,code.substring(0,code.indexOf('.')),code.substring(code.indexOf('.')+1));
            jdbc.update("INSERT INTO auth_role_permission(role_id,permission_code) VALUES(?,?)",role,code);
        }
        for(var a:actors){
            if(companies.add(a.company()))jdbc.update("INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id) VALUES(?,?,?,'COMPANY',NULL)",a.company(),"COMPANY_"+a.company(),"合成公司"+a.company());
            if(shops.add(a.org()))jdbc.update("INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id) VALUES(?,?,?,'STORE',?,?)",a.org(),"STORE_"+a.org(),"合成门店"+a.org(),a.company(),a.store());
            jdbc.update("INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) VALUES(?,?,'not-a-secret',?,'UNKNOWN','test',0)",a.actor(),"synthetic_"+a.actor(),"合成经办"+a.actor());
            jdbc.update("INSERT INTO auth_user_authorization_state(user_id,status) VALUES(?,'ACTIVE')",a.actor());
            jdbc.update("INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES(?,?,1)",a.actor(),a.org());
            if(a.broker()!=null)jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES(?,'BROKER',?)",a.actor(),a.broker());
            for(var role:a.roles())jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(?,?,1)",a.actor(),roleCodes.get(role));
        }
        var tokenConfig=new AuthTokenProperties();tokenConfig.setAllowRandomSecret(true);
        tokens=new AuthTokenService(tokenConfig,new InMemoryTokenRevocationStore());tokens.initialize();
        authority=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        properties=new AuthAuthorizationProperties(){@Override public PrivateKey signingKey(){return authority.getPrivate();}};
        properties.setResponseKeyId("sales32-auth");properties.setResponsePublicKey(ServiceIdentityCrypto.encodePublicKey(authority.getPublic()));
        properties.setLibraryOrgIdentitiesEnabled(true);
        var gatewayCaller=caller("gateway",gateway,Set.of(AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION.name()),Set.of("platform-operations-service","listing-master-service"));
        var platformCaller=caller("platform-operations-service",platform,Set.of(SalesReportScopeReceipt.RPC.name()),Set.of("platform-operations-service"));
        platformCaller.setPermissionCodes(Set.of(SalesReportScopeReceipt.OWN,SalesReportScopeReceipt.STORE,SalesReportScopeReceipt.ALL,SalesReportScopeReceipt.RANK));
        var callers=new HashMap<>(Map.of("sales32-gateway",gatewayCaller,"platform-sales-report-current",platformCaller));
        if(review!=null){
            var rc=caller("platform-operations-service",review,Set.of("CHECK_REVIEW_ASSIGNEE_SCOPE"),Set.of("platform-operations-service"));
            rc.setPermissionCodes(Set.of("business.review.plan.write.store","business.review.plan.confirm.store"));
            callers.put("platform-review-assignees-current",rc);
        }
        if(agent!=null&&scopedPlatform!=null){
            var statements=java.util.regex.Pattern.compile("CREATE TABLE IF NOT EXISTS [\\s\\S]+?;").matcher(
                    java.nio.file.Files.readString(java.nio.file.Path.of("../sql/migrations/20261026_authorization_execution_binding.sql")));
            while(statements.find())jdbc.execute(statements.group().replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                    .replace(" CHARACTER SET utf8mb4 COLLATE utf8mb4_bin","").replace(" ON UPDATE CURRENT_TIMESTAMP(6)","").replace(" ENGINE=InnoDB",""));
            gatewayCaller.setAudiences(Set.of("platform-operations-service","listing-master-service","agent-service"));
            var a=caller(ReviewScopedDelegation.AGENT,agent,Set.of("BIND_EXECUTION",ReviewScopedDelegation.RPC.name()),
                    Set.of(ReviewScopedDelegation.AGENT,ReviewScopedDelegation.TARGET));
            a.setPermissionCodes(Set.of(ReviewScopedDelegation.WRITE,ReviewScopedDelegation.CONFIRM));
            var p=caller(ReviewScopedDelegation.TARGET,scopedPlatform,Set.of(ReviewScopedDelegation.RPC.name()),Set.of(ReviewScopedDelegation.TARGET));
            p.setPermissionCodes(Set.of(ReviewScopedDelegation.WRITE,ReviewScopedDelegation.CONFIRM));
            callers.put("review-scoped-agent",a);callers.put("review-scoped-platform",p);
            properties.setScopedReviewDelegationEnabled(true);
        }
        if(reviewSource!=null){
            var c=caller(ReviewListingSourceScope.CALLER,reviewSource,Set.of(ReviewListingSourceScope.ADMIT.name()),Set.of(ReviewListingSourceScope.CALLER));
            c.setPermissionCodes(Set.of(ReviewListingSourceScope.OP));callers.put("review-listing-source-platform",c);
        }
        properties.setTrustedCallers(callers);
        provider=new AuthAuthorizationRpcServiceImpl(tokens,repository,properties,Clock.systemUTC());
    }
    private static AuthAuthorizationProperties.TrustedCaller caller(String service,KeyPair keys,Set<String> operations,Set<String> audiences){
        var c=new AuthAuthorizationProperties.TrustedCaller();c.setService(service);c.setPublicKey(ServiceIdentityCrypto.encodePublicKey(keys.getPublic()));c.setOperations(operations);c.setAudiences(audiences);return c;
    }
    /** V3 原受理使用单独明确服务ACL；仅本组合验收，其它夹具仍只允许两项复盘写操作。 */
    public void allowOriginalAgentIngress(Set<String> permissions){
        var caller=properties.getTrustedCallers().get("review-scoped-agent");
        caller.setPermissionCodes(permissions);
    }
    public void allowCustomerViewingFixtureIngress(){
        var caller=properties.getTrustedCallers().get("sales32-gateway");var allowed=new LinkedHashSet<>(caller.getAudiences());
        allowed.add("customer-service");caller.setAudiences(allowed);
    }
    public String token(long actor){
        var account=new UserAccountEntity();account.setId(actor);account.setUsername("synthetic_"+actor);account.setRoleCode("UNKNOWN");account.setTenantCode("test");
        return tokens.issueAccessToken(account);
    }
    /** 合成测试仅用真实token和真实当前角色仓库作同步 RPC 传输替身。 */
    public com.bkanent.common.rpc.AuthPermissionRpcService identity(){
        return new com.bkanent.common.rpc.AuthPermissionRpcService(){
            public boolean validateToken(String token){return resolvePrincipal(token)!=null;}
            public com.bkanent.common.rpc.AuthenticatedPrincipal resolvePrincipal(String token){
                var parsed=tokens.parse(token);
                if(parsed==null||!"access".equals(parsed.tokenType()))return null;
                var s=repository.snapshot(parsed.userId(),Instant.now()).orElse(null);
                if(s==null||!"ACTIVE".equals(s.status()))return null;
                return new com.bkanent.common.rpc.AuthenticatedPrincipal(parsed.userId());
            }
            public boolean hasPermission(Long id,String permission){
                var s=repository.snapshot(id,Instant.now()).orElse(null);
                return s!=null&&"ACTIVE".equals(s.status())&&s.permissions().contains(permission);
            }
        };
    }
    public void enableReviewSource(boolean enabled){properties.setReviewListingSourceEnabled(enabled);}
    public void changeStore(long actor,long org){
        repository.mutateUsers(List.of(actor),"SALES32_COMPOSED_STORE_CHANGE",false,tx->{
            tx.update("UPDATE auth_org_membership SET status='ENDED' WHERE user_id=? AND status='ACTIVE'",actor);
            tx.update("INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES(?,?,1)",actor,org);
        });
    }
    public void revoke(long actor,String operation){
        repository.mutateUsers(List.of(actor),"SALES32_COMPOSED_SCOPE_REVOKED",false,tx->{
            tx.update("UPDATE auth_user_role SET active=0 WHERE user_id=? AND role_id IN (SELECT rp.role_id FROM auth_role_permission rp WHERE rp.permission_code=?)",actor,operation);
        });
    }
}
