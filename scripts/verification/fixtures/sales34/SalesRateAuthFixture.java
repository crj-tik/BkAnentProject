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
import java.nio.file.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.stream.*;

/** 完全隔离的合成组织：实际目录 API 记录任职历史，角色专权与当前店由真实 Auth 服务核验。 */
public final class SalesRateAuthFixture {
    public static final String KEY_ID="registration-test-authority",GATEWAY="sales34-test-gateway",
          RATE="listing-commission-rate-current",DAY="sales34-signing-day",PAIR="sales34-signing-pair";
    public static final long COMPANY=101,STORE_A=881,STORE_B=882,STORE_C=883,STORE_A_ID=1881,STORE_B_ID=1882,STORE_C_ID=1883;
    public static final long SELLER=123,BUYER=456,SELLER_BROKER=41,BUYER_BROKER=42,MANAGER_A=700,MANAGER_B=701,
       OTHER=702,OUTSIDE=703,UNPRIVILEGED=704,SIGN_REVIEW=775,SIGN_RETURN=776,TRANSFER_REVIEW=774,ORG_ADMIN=750,
       UPPER=751,RELATION_REVIEWER=752,UNRELATED_UPPER=753,DEPARTMENT=885,SAME_STORE_OTHER_MANAGER=705;
    public static final String OWN_READ="listing.commission.rate.read.own",OWN_REQUEST="listing.commission.rate.request.own",
       STORE_READ="listing.commission.rate.read.store",STORE_REVIEW="listing.commission.rate.review.store",
       UPPER_READ="listing.commission.rate.read.supervisor",UPPER_REVIEW="listing.commission.rate.review.supervisor",
       CONFIGURE="auth.commission.rate.supervisor.configure",REVIEW_RELATION="auth.commission.rate.supervisor.review";
    private final JdbcTemplate jdbc;
    private final AuthorizationRepository repository;
    private final AuthTokenService tokens;
    private final OrganizationManagementService organization;
    public final KeyPair authority;
    public final AuthAuthorizationRpcServiceImpl provider;
    public final KeyPair dayKey,rateKey,pairKey,gateway,refundKey,reportKey;
    public static final String REPORT_CALLER="platform-sales-report-current";
    public static final long COMPANY_READER=706;
    public static final String REFUND_KEY="listing-commission-refund-current";
    public static final String REFUND_PREFIX="listing.commission.refund.";
    public static final long VOID_INIT=777;
    private record Actor(long user,Long broker,long org,List<String> permissions) {}
    private static List<String> union(List<String> a,String...b){return Stream.concat(a.stream(),Arrays.stream(b)).distinct().toList();}
    public SalesRateAuthFixture()throws Exception {this(false);}
    public SalesRateAuthFixture(boolean refunds)throws Exception {this(refunds,false);}
    public SalesRateAuthFixture(boolean refunds,boolean reports)throws Exception {
        this(refunds,reports,null,false);
    }
    /** 冷重启测试只持久化隔离合成的Auth数据和临时生成的签名根；启动时重新签发请求票。 */
    public SalesRateAuthFixture(boolean refunds,boolean reports,Path directory,boolean reopen)throws Exception {
        authority=fixtureKey(directory,"authority",reopen); gateway=fixtureKey(directory,"gateway",reopen);
        dayKey=fixtureKey(directory,"day",reopen);rateKey=fixtureKey(directory,"rate",reopen);
        pairKey=fixtureKey(directory,"pair",reopen);refundKey=fixtureKey(directory,"refund",reopen);reportKey=fixtureKey(directory,"report",reopen);
        if(reopen){
            jdbc=new JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:file:"+directory.resolve("auth-db").toAbsolutePath()+";MODE=MySQL;IFEXISTS=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000","sa",""));
        }else{
            var base=new AuthorizationRepositoryTest();
            if(directory==null)base.setup();
            else base.setup(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:file:"+directory.resolve("auth-db").toAbsolutePath()+";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000","sa",""));
            jdbc=base.jdbc;
        }
        var memberships=new ArrayList<Actor>();
        if(!reopen){
        jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=1 WHERE policy_id=1");
        var logout=Files.readString(Path.of("../sql/migrations/20261025_authorization_account_events.sql"));
        jdbc.execute(logout.substring(logout.indexOf("CREATE TABLE")).replace(" CHARACTER SET ascii COLLATE ascii_bin","")
            .replace(" ON UPDATE CURRENT_TIMESTAMP(6)","").replace(" ENGINE=InnoDB","").replaceAll(",\\s*KEY idx_auth_logout_[a-zA-Z0-9_]+\\s*\\([^)]*\\)",""));
        var history=Files.readString(Path.of("../sql/migrations/20261215_auth_work_store_membership_event.sql"));
        jdbc.execute(history.replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","")
           .replaceAll(",\\s*KEY idx_auth_work_store_[a-zA-Z0-9_]+\\s*\\([^)]*\\)",""));
        var relation=Files.readString(Path.of("../sql/migrations/20261228_auth_commission_rate_supervisor.sql"));
        var relationDdl=relation.substring(relation.indexOf("CREATE TABLE"),relation.indexOf("START TRANSACTION"))
                .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","")
                .replaceAll(",\\s*KEY ix_rate_supervisor_[a-zA-Z0-9_]+\\s*\\([^)]*\\)","")
                .replaceAll("UNIQUE KEY ([a-zA-Z0-9_]+)\\s*\\(","CONSTRAINT $1 UNIQUE (");
        jdbc.execute(relationDdl);
        jdbc.update("INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id) VALUES (101,'C','合成公司','COMPANY',NULL,NULL),(102,'O','隔离其他公司','COMPANY',NULL,NULL),(881,'A','合成原店A','STORE',101,1881),(882,'B','合成原店B','STORE',101,1882),(883,'C2','合成其他店','STORE',101,1883),(884,'X','合成异公司店','STORE',102,1884),(885,'FUNCTION','合成职能部门','DEPARTMENT',101,NULL)");
        jdbc.update("INSERT INTO auth_role(id,role_code,role_name,role_type,active,assignable,deleted) VALUES(499,'PLATFORM_ADMIN','合成组织管理员','MANAGEMENT',1,0,0)");
        jdbc.update("INSERT INTO auth_role_permission(role_id,permission_code) VALUES(499,'auth.users.manage')");
        jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES(?,'auth','commission.rate.supervisor.configure',1,1)",CONFIGURE);
        jdbc.update("INSERT INTO auth_role_permission(role_id,permission_code) VALUES(499,?)",CONFIGURE);
        seed(ORG_ADMIN,null);jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(?,499,1)",ORG_ADMIN);
        var seller=union(SigningRegistrationQualification.SELLER_OPERATIONS,
            SigningRegistrationQualification.REGISTER,SigningBrokerPair.INVITE,com.bkanent.common.rag.ListingSigningSellerRequest.OPERATION,
            com.bkanent.common.rag.ListingSigningSellerRequest.CUSTOMER_OPERATION,
            ListingSingleSigningSubmissionDayStoreReceipt.OPERATION,
            com.bkanent.common.rag.ListingSigningIdentityRequest.OPERATION,
            com.bkanent.common.rag.ListingSigningIdentityRequest.CUSTOMER_OPERATION,
            "listing.transfer.submit.own","listing.transfer.evidence.write.own","listing.commission.read.own","listing.commission.confirm.own",
            OWN_READ,OWN_REQUEST);
        var buyer=union(SigningRegistrationQualification.BUYER_OPERATIONS,
            SigningBrokerPair.RECEIVE,com.bkanent.common.rag.ListingSigningBuyerRequest.OPERATION,
            com.bkanent.common.rag.ListingSigningBuyerRequest.CUSTOMER_OPERATION,
            "listing.commission.read.own","listing.commission.confirm.own",OWN_READ,OWN_REQUEST);
        var actors=new ArrayList<>(List.of(new Actor(SELLER,SELLER_BROKER,STORE_A,seller),
            new Actor(BUYER,BUYER_BROKER,STORE_B,buyer),new Actor(MANAGER_A,null,STORE_A,List.of(STORE_READ,STORE_REVIEW)),
            new Actor(MANAGER_B,null,STORE_B,List.of(STORE_READ,STORE_REVIEW)),new Actor(OTHER,43L,STORE_C,List.of(OWN_READ,OWN_REQUEST,STORE_READ,STORE_REVIEW)),
            new Actor(OUTSIDE,44L,884,List.of(OWN_READ,OWN_REQUEST,STORE_READ,STORE_REVIEW)),new Actor(UNPRIVILEGED,45L,STORE_A,List.of()),
            new Actor(UPPER,null,DEPARTMENT,List.of(UPPER_READ,UPPER_REVIEW)),new Actor(RELATION_REVIEWER,null,DEPARTMENT,List.of(REVIEW_RELATION)),
            new Actor(UNRELATED_UPPER,null,DEPARTMENT,List.of(UPPER_READ,UPPER_REVIEW)),new Actor(SAME_STORE_OTHER_MANAGER,null,STORE_A,List.of(STORE_READ,STORE_REVIEW)),
            new Actor(SIGN_REVIEW,null,STORE_C,List.of("listing.signing.review.read","listing.signing.review.approve")),
            new Actor(SIGN_RETURN,null,STORE_C,List.of("listing.signing.return","listing.signing.review.read")),
            new Actor(TRANSFER_REVIEW,null,STORE_C,List.of("listing.transfer.evidence.review.read","listing.transfer.complete","listing.transfer.evidence.return"))));
        // 仅新退款合成组合显式授予测试角色，不修改之前3.4的真实受限夹具或生产授权。
        if(refunds){
            var own=List.of("read.own","request.own","register.own");
            var store=List.of("read.store","review.store");
            actors.replaceAll(a->{
                var codes=new ArrayList<>(a.permissions);
                if(Set.of(SELLER,BUYER,OTHER,OUTSIDE).contains(a.user))own.forEach(x->codes.add(REFUND_PREFIX+x));
                if(Set.of(MANAGER_A,MANAGER_B,OTHER,OUTSIDE,SAME_STORE_OTHER_MANAGER).contains(a.user))store.forEach(x->codes.add(REFUND_PREFIX+x));
                if(a.user==SIGN_RETURN)codes.add("listing.transfer.void.confirm");
                return new Actor(a.user,a.broker,a.org,List.copyOf(codes));
            });
            actors.add(new Actor(VOID_INIT,null,DEPARTMENT,List.of("listing.transfer.void.initiate")));
        }
        // 4.1 只在合成同一交易链启用真实经营角色；旧3.4/3.5构造不增加任何能力。
        if(reports){
            actors.replaceAll(a->{
                var codes=new ArrayList<>(a.permissions);
                if(Set.of(SELLER,BUYER,OTHER,OUTSIDE).contains(a.user))codes.add(SalesReportScopeReceipt.OWN);
                if(Set.of(SELLER,BUYER,OTHER,OUTSIDE,MANAGER_A,MANAGER_B,SAME_STORE_OTHER_MANAGER).contains(a.user))
                    codes.add(SalesReportScopeReceipt.RANK);
                if(Set.of(MANAGER_A,MANAGER_B,SAME_STORE_OTHER_MANAGER,OUTSIDE).contains(a.user))codes.add(SalesReportScopeReceipt.STORE);
                return new Actor(a.user,a.broker,a.org,List.copyOf(codes));
            });
            // 公司级读者具明确独立权限及真实同公司职能组织，不依赖平台管理员名称。
            actors.add(new Actor(COMPANY_READER,null,DEPARTMENT,List.of(SalesReportScopeReceipt.ALL)));
        }
        memberships.addAll(actors);
        var policy=new TreeMap<String,Long>();long next=500;
        for(var a:actors){
            seed(a.user,a.broker);
            for(var code:a.permissions){
                Long role=policy.get(code);
                if(role==null){
                    role=next++;policy.put(code,role);
                    jdbc.update("INSERT INTO auth_role(id,role_code,role_name,role_type,active,assignable,deleted) VALUES(?,?,?,'MANAGEMENT',1,1,0)",role,"SYNTHETIC_"+role,code);
                    if(jdbc.queryForObject("SELECT COUNT(*) FROM auth_permission WHERE permission_code=?",Integer.class,code)==0)
                        jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES(?,?,?,1,1)",code,code.substring(0,code.indexOf('.')),code.substring(code.indexOf('.')+1));
                    jdbc.update("INSERT INTO auth_role_permission(role_id,permission_code) VALUES(?,?)",role,code);
                }
                jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(?,?,1)",a.user,role);
            }
        }
        }
        repository=new AuthorizationRepository(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),true);
        var tokenConfig=new AuthTokenProperties();tokenConfig.setAllowRandomSecret(true);
        tokens=new AuthTokenService(tokenConfig,new InMemoryTokenRevocationStore());tokens.initialize();
        organization=new OrganizationManagementService(tokens,repository,Clock.systemUTC(),true);
        // 先建立真实目录事件、再使用任何门店短票。真实调店同一目录方法，不篡改历史任职。
        if(!reopen){
            organization.addPrimaryMember(token(ORG_ADMIN),DEPARTMENT,ORG_ADMIN);
            for(var a:memberships)organization.addPrimaryMember(token(ORG_ADMIN),a.org,a.user);
        }
        var p=new AuthAuthorizationProperties(){@Override public PrivateKey signingKey(){return authority.getPrivate();}};
        p.setLibraryOrgIdentitiesEnabled(true);p.setResponseKeyId(KEY_ID);p.setResponsePublicKey(ServiceIdentityCrypto.encodePublicKey(authority.getPublic()));
        p.setListingSigningDraftDayStoreEnabled(true);p.setListingSingleSigningSubmissionDayStoreEnabled(true);p.setListingSingleSigningResubmissionDayStoreEnabled(true);
        p.setListingCollaborationRegistrationDayStoreEnabled(true);
        var callers=new HashMap<>(Map.of(
            GATEWAY,caller("gateway",gateway,Set.of("RESOLVE_REQUEST_AUTHORIZATION"),
                reports?Set.of("listing-master-service","platform-operations-service"):Set.of("listing-master-service"),Set.of()),
            RATE,caller("listing-master-service",rateKey,Set.of("CHECK_LISTING_COMMISSION_RATE_STORE"),Set.of("listing-master-service"),Set.of(OWN_READ,OWN_REQUEST,STORE_READ,STORE_REVIEW,UPPER_READ,UPPER_REVIEW,
                ListingSingleSigningSubmissionDayStoreReceipt.OPERATION,ListingCollaborationRegistrationDayStoreReceipt.OPERATION)),
            DAY,caller("listing-master-service",dayKey,Set.of("CHECK_LISTING_SIGNING_DRAFT_DAY_STORE","CHECK_LISTING_SINGLE_SIGNING_SUBMISSION_DAY_STORE","CHECK_LISTING_SINGLE_SIGNING_RESUBMISSION_DAY_STORE","CHECK_LISTING_COLLABORATION_REGISTRATION_DAY_STORE"),Set.of("listing-master-service"),Set.of()),
            PAIR,caller("listing-master-service",pairKey,Set.of("CHECK_SIGNING_BROKER_PAIR","CHECK_SIGNING_REGISTRATION_PAIR"),Set.of("listing-master-service"),Set.of())
        ));
        if(refunds) {
            var operations=new HashSet<String>();
            for(String code:List.of("read.own","request.own","register.own","read.store","review.store"))operations.add(REFUND_PREFIX+code);
            callers.put(REFUND_KEY,caller("listing-master-service",refundKey,Set.of("CHECK_LISTING_COMMISSION_REFUND_SCOPE"),Set.of("listing-master-service"),operations));
        }
        if(reports)callers.put(REPORT_CALLER,caller("platform-operations-service",reportKey,
                Set.of(SalesReportScopeReceipt.RPC.name()),Set.of("platform-operations-service"),
                Set.of(SalesReportScopeReceipt.OWN,SalesReportScopeReceipt.STORE,SalesReportScopeReceipt.ALL,SalesReportScopeReceipt.RANK)));
        p.setTrustedCallers(Map.copyOf(callers));
        provider=new AuthAuthorizationRpcServiceImpl(tokens,repository,p,Clock.systemUTC());
    }
    // 合成凭据只存本次 mktemp 私有目录，不使用真实环境密钥；恢复读取原精确签名根。
    public static KeyPair fixtureKey(Path directory,String name,boolean reopen)throws Exception{
        if(directory==null)return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        if(!name.matches("[a-z-]+"))throw new IllegalArgumentException("非合成签名根名称");
        Path secret=directory.resolve(name+".test-private"),pub=directory.resolve(name+".test-public");
        if(reopen){
            var factory=KeyFactory.getInstance("Ed25519");
            return new KeyPair(factory.generatePublic(new java.security.spec.X509EncodedKeySpec(Files.readAllBytes(pub))),
                factory.generatePrivate(new java.security.spec.PKCS8EncodedKeySpec(Files.readAllBytes(secret))));
        }
        var pair=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Files.write(secret,pair.getPrivate().getEncoded(),StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
        Files.write(pub,pair.getPublic().getEncoded(),StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
        return pair;
    }
    private void seed(long actor,Long broker){
        jdbc.update("INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) VALUES(?,?,'not-a-secret',?,'UNKNOWN','test',0)",actor,"sales34_synthetic_"+actor,"合成经办"+actor);
        jdbc.update("INSERT INTO auth_user_authorization_state(user_id,status) VALUES(?,'ACTIVE')",actor);
        if(broker!=null)jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES(?,'BROKER',?)",actor,broker);
    }
    private static AuthAuthorizationProperties.TrustedCaller caller(String service,KeyPair key,Set<String> ops,Set<String> aud,Set<String> permissions){
        var c=new AuthAuthorizationProperties.TrustedCaller();c.setService(service);c.setPublicKey(ServiceIdentityCrypto.encodePublicKey(key.getPublic()));c.setOperations(ops);c.setAudiences(aud);c.setPermissionCodes(permissions);return c;
    }
    public org.springframework.test.web.servlet.MockMvc governanceHttp(){
        return org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                new CommissionRateSupervisorController(new CommissionRateSupervisorManagement(tokens,repository))).build();
    }
    public String token(long actor){var a=new UserAccountEntity();a.setId(actor);a.setUsername("sales34_synthetic_"+actor);a.setRoleCode("UNKNOWN");a.setTenantCode("test");return tokens.issueAccessToken(a);}
    /** 与原Listing入口共享真实用户、Gateway signer与Auth provider，精确绑定报告HTTP目标和请求体。 */
    public MockHttpServletRequestBuilder reportSigned(AuthAuthorizationRpcService auth,long actor,String method,String path,String content){
        URI uri=URI.create(path);String token=token(actor);byte[] body=content.getBytes(StandardCharsets.UTF_8);
        long now=Instant.now().getEpochSecond();String hash=AuthzCanonicalHash.bodyHash(body);
        byte[] nonceBytes=new byte[32];new SecureRandom().nextBytes(nonceBytes);
        String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes);
        var b=new RequestBinding("gateway","platform-operations-service",method,uri.getPath(),uri.getPath(),
                AuthzWireCodec.parseQuery(uri.getRawQuery()),UUID.randomUUID().toString(),null,null,hash,hash,nonce,now,now+60);
        var proof=AuthzSignature.sign(new CallerProof("gateway","auth-service",AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION,
                b.requestId(),AuthzCanonicalHash.resolveRequestHash(token,b),b.nonce(),now,now+60,AuthzContract.ALGORITHM,GATEWAY,null),gateway.getPrivate());
        var a=auth.resolveRequestAuthorization(token,b,proof);
        var builder=request(HttpMethod.valueOf(method),uri).header("Authorization","Bearer "+token)
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER,AuthzWireCodec.encodeBinding(b))
                .header(AuthzTransportHeaders.RESPONSE_HEADER,AuthzWireCodec.encodeResponse(a));
        if(body.length!=0)builder.contentType(MediaType.APPLICATION_JSON).content(body);
        return builder;
    }
    public void grant(long actor,String operation){repository.mutateUsers(List.of(actor),"SALES34_COMPOSED_ASSIGN",false,tx->{
        long role=tx.queryForObject("SELECT role_id FROM auth_role_permission WHERE permission_code=?",Long.class,operation);
        if(tx.update("UPDATE auth_user_role SET active=1 WHERE user_id=? AND role_id=?",actor,role)==0)
            tx.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(?,?,1)",actor,role);
    });}
    public void move(long actor,long before,long after){organization.movePrimaryMember(token(ORG_ADMIN),before,actor,after);}
    public void revoke(long actor,String operation){repository.mutateUsers(List.of(actor),"SALES34_COMPOSED_REVOKE",false,tx->tx.update("""
         UPDATE auth_user_role SET active=0 WHERE user_id=? AND role_id IN (SELECT role_id FROM auth_role_permission WHERE permission_code=?)
         """,actor,operation));}
}
