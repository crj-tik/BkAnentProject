package com.bkanent.customer.service.impl;

import com.bkanent.common.authz.*;
import com.bkanent.customer.controller.CustomerController;
import com.bkanent.customer.converter.CustomerConverter;
import com.bkanent.customer.entity.CustomerEntity;
import com.bkanent.customer.service.CustomerDomainService;
import com.bkanent.customer.service.CustomerProfileCreationOrigin;
import jakarta.servlet.ServletException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CustomerProfileOriginalStoreHttpTest {
    private static final String PATH = "/customers", TOKEN = "profile-origin-test", KEY = "profile-test";
    private static final String CREATE = "customer.create";
    private static final long COMPANY = 50L, ACTOR_A = 123L, ACTOR_B = 124L, BROKER_A = 41L, BROKER_B = 42L;
    private EmbeddedDatabase db;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private MockMvc http;
    private KeyPair key;

    @BeforeEach void setup() throws Exception {
        db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        jdbc = new JdbcTemplate(db);
        tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        jdbc.execute("""
                CREATE TABLE customer_profile(id BIGINT PRIMARY KEY, profile_type VARCHAR(24) NOT NULL,
                    identity_revision BIGINT NOT NULL,owner_user_id BIGINT NOT NULL,broker_id BIGINT NOT NULL,deleted INT NOT NULL)
                """);
        for (String ddl : List.of("20261216_customer_profile_creation_origin.sql", "20261216_customer_profile_original_store.sql")) {
            jdbc.execute(Files.readString(Path.of("../sql/migrations",ddl))
                    .replace(" CHARACTER SET ascii COLLATE ascii_bin", "")
                    .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci", "")
                    .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", ""));
        }
        // 本受控H2测试只模拟已存在的MySQL插入触发器形状；事务内真实RoleStore使用同一数据源。
        jdbc.execute("""
                CREATE TABLE customer_profile_role(profile_id BIGINT, role_code VARCHAR(16), owner_user_id BIGINT,
                    broker_id BIGINT, role_version BIGINT, source_kind VARCHAR(24), created_by_user_id BIGINT,
                    PRIMARY KEY(profile_id,role_code))
                """);
        key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var ids = new AtomicLong(100);
        var domain = mock(CustomerDomainService.class);
        when(domain.save(any(CustomerEntity.class))).thenAnswer(call -> {
            CustomerEntity e = call.getArgument(0);
            e.setId(ids.incrementAndGet());
            jdbc.update("INSERT INTO customer_profile VALUES(?,?,3,?,?,0)",e.getId(),e.getProfileType(),e.getOwnerUserId(),e.getBrokerId());
            jdbc.update("INSERT INTO customer_profile_role VALUES(?,?,?,?,1,'PROFILE_INSERT',NULL)",
                    e.getId(),e.getProfileType(),e.getOwnerUserId(),e.getBrokerId());
            return true;
        });
        var roles = new CustomerProfileRoleStore(jdbc);
        doAnswer(invocation -> { roles.confirmSignedCreation(invocation.getArgument(0)); return null; })
                .when(domain).confirmSignedProfileCreation(any(CustomerEntity.class));
        var converter = mock(CustomerConverter.class);
        var service = new CustomerManagementServiceImpl(domain,null,null,null,converter,null,null);
        service.bindProfileCreationOrigin(new CustomerProfileCreationOrigin(jdbc));
        http = MockMvcBuilders.standaloneSetup(new CustomerController(service,null)).build();
    }

    @AfterEach void close() { if (db != null) db.shutdown(); }

    @Test void signedBuyAndSellKeepTheOriginalCanonicalStoreAfterAnExplicitChange() throws Exception {
        jdbc.update("INSERT INTO customer_profile VALUES (90,'CUSTOMER',8,123,41,0)");
        send(signed("CUSTOMER",ACTOR_A,BROKER_A,501L,BROKER_A,false));
        send(signed("OWNER",ACTOR_B,BROKER_B,502L,BROKER_B,false));
        // 没有签名组织门店或属管理代录，普通建档不增加原店凭证。
        send(signed("CUSTOMER",ACTOR_A,BROKER_A,null,BROKER_A,false));
        send(signed("OWNER",ACTOR_B,BROKER_B,502L,BROKER_B,true));
        assertEquals(5, count("customer_profile"));
        assertEquals(4, count("customer_profile_role"));
        assertEquals(List.of("CUSTOMER:123:41:123","OWNER:124:42:124","CUSTOMER:123:41:123","OWNER:124:42:124"),
                jdbc.queryForList("""
                SELECT CONCAT(role_code,':',owner_user_id,':',broker_id,':',created_by_user_id)
                FROM customer_profile_role WHERE source_kind='SIGNED_CREATE' ORDER BY profile_id
                """,String.class));
        assertEquals(2, count("customer_profile_original_store"));
        assertEquals(2, count("customer_profile_creation_origin"));
        assertEquals(List.of("CUSTOMER:501:123:41:3","OWNER:502:124:42:3"), jdbc.queryForList("""
                SELECT CONCAT(profile_type,':',store_org_id,':',initial_owner_user_id,':',initial_broker_id,':',initial_identity_revision)
                FROM customer_profile_original_store WHERE company_id=50 ORDER BY profile_id
                """, String.class));
        jdbc.update("UPDATE customer_profile SET owner_user_id=124,broker_id=42,identity_revision=4 WHERE id=101");
        assertEquals(501L,jdbc.queryForObject("SELECT store_org_id FROM customer_profile_original_store WHERE profile_id=101",Long.class));
        assertEquals(123L,jdbc.queryForObject("SELECT initial_owner_user_id FROM customer_profile_original_store WHERE profile_id=101",Long.class));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM customer_profile_original_store WHERE profile_id=90",Integer.class));
    }

    @Test void anotherStoresBrokerCannotBeClaimedAndTheSameSignedIngressCannotGenerateASecondProfile() throws Exception {
        var forbidden = signed("OWNER",ACTOR_A,BROKER_A,501L,BROKER_B,false);
        assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,()->send(forbidden)).code());
        assertEquals(0,count("customer_profile"));
        var accepted = signed("OWNER",ACTOR_A,BROKER_A,501L,BROKER_A,false);
        send(accepted);
        assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,assertThrows(AuthzException.class,()->send(accepted)).code());
        assertEquals(1,count("customer_profile"));
        assertEquals(1,count("customer_profile_original_store"));
        assertEquals(0,count("customer_profile_creation_origin"));
    }

    @Test void failureToRecordOriginRollsBackProfileAndTheOldBuyerProof() throws Exception {
        jdbc.execute("ALTER TABLE customer_profile_original_store ADD CHECK (store_org_id<>501)");
        var bad = signed("CUSTOMER",ACTOR_A,BROKER_A,501L,BROKER_A,false);
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->send(bad));
        assertEquals(0,count("customer_profile"));
        assertEquals(0,count("customer_profile_role"));
        assertEquals(0,count("customer_profile_original_store"));
        assertEquals(0,count("customer_profile_creation_origin"));
    }

    @Test void exactSingleRoleNeverGuessesMissingOrDifferentCurrentFact() {
        var roles = new CustomerProfileRoleStore(jdbc);
        CustomerEntity p = new CustomerEntity();
        p.setId(90L); p.setProfileType("CUSTOMER"); p.setOwnerUserId(123L); p.setBrokerId(41L);
        assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,
                assertThrows(AuthzException.class,() -> roles.assertCurrent(p)).code());
        jdbc.update("INSERT INTO customer_profile_role VALUES (90,'CUSTOMER',123,41,1,'LEGACY_OBSERVED',NULL)");
        assertDoesNotThrow(() -> roles.assertCurrent(p));
        p.setOwnerUserId(124L);
        assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,
                assertThrows(AuthzException.class,() -> roles.assertCurrent(p)).code());
        p.setOwnerUserId(123L); p.setProfileType("OWNER");
        assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,
                assertThrows(AuthzException.class,() -> roles.assertCurrent(p)).code());
        p.setProfileType("CUSTOMER");
        jdbc.update("INSERT INTO customer_profile_role VALUES (90,'OWNER',123,41,1,'LEGACY_OBSERVED',NULL)");
        assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,
                assertThrows(AuthzException.class,() -> roles.assertCurrent(p)).code());
        p.setId(91L); p.setOwnerUserId(null);
        jdbc.update("INSERT INTO customer_profile_role VALUES (91,'CUSTOMER',NULL,41,1,'LEGACY_OBSERVED',NULL)");
        assertDoesNotThrow(() -> roles.assertCurrent(p));
        assertNull(jdbc.queryForObject("SELECT created_by_user_id FROM customer_profile_role WHERE profile_id=91",Long.class));
    }

    @Test void crossHandlerSubresourcesRequireTheirOwnGrantAndVerifiedCompany() throws Exception {
        send(signed("CUSTOMER",ACTOR_A,BROKER_A,501L,BROKER_A,false));
        var profile=new CustomerEntity(); profile.setId(101L); profile.setProfileType("CUSTOMER");
        profile.setOwnerUserId(ACTOR_A); profile.setBrokerId(BROKER_A);
        var roles=new CustomerProfileRoleStore(jdbc);
        for (String op : List.of("customer.read.all","customer.follow.read.all","customer.entrust.read.all","customer.favorite.read.all")) {
            try(var ignored=signed("CUSTOMER",ACTOR_B,BROKER_B,502L,BROKER_B,false,COMPANY,List.of(op)).open().get()) {
                assertDoesNotThrow(()->roles.requireRead(profile,op,op));
            }
            try(var ignored=signed("CUSTOMER",ACTOR_B,BROKER_B,502L,BROKER_B,false,COMPANY+1,List.of(op)).open().get()) {
                assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,()->roles.requireRead(profile,op,op)).code());
            }
            try(var ignored=signed("CUSTOMER",ACTOR_B,BROKER_B,502L,BROKER_B,true,COMPANY,List.of()).open().get()) {
                assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,()->roles.requireRead(profile,op,op)).code());
            }
        }
        // 原 HTTP 入口、签名过滤器和 H2 原公司记录一起验证；不以管理员或总档案读放行三个子资源。
        var domain=mock(CustomerDomainService.class);
        when(domain.getById(101L)).thenReturn(profile);
        doAnswer(call->{roles.requireRead(call.getArgument(0),call.getArgument(1),call.getArgument(2));return null;})
                .when(domain).requireCurrentProfileRoleRead(any(),anyString(),anyString());
        var follows=mock(com.bkanent.customer.service.CustomerFollowRecordDomainService.class);
        var entrusts=mock(com.bkanent.customer.service.OwnerEntrustRecordDomainService.class);
        var favorites=mock(com.bkanent.customer.service.CustomerFavoriteListingDomainService.class);
        var api=new CustomerManagementServiceImpl(domain,follows,entrusts,favorites,new CustomerConverter(),null,null);
        var filter=new AuthzIngressFilter("/customers","customer-service",AuthzContract.MAX_BODY_BYTES,
                Map.of("f",com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(key.getPublic())));
        var mvc=MockMvcBuilders.standaloneSetup(new CustomerController(api,null))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(filter).build();
        for(var action:Map.of("follow-records","customer.follow.read.all","entrusts","customer.entrust.read.all","favorites","customer.favorite.read.all").entrySet()){
            String path="/customers/101/"+action.getKey();
            mvc.perform(com.bkanent.customer.service.CustomerSignedHttpFixture.signed(key,"GET",path,"",ACTOR_B,
                Map.of("COMPANY",COMPANY),List.of(action.getValue()))).andExpect(status().isOk());
            mvc.perform(com.bkanent.customer.service.CustomerSignedHttpFixture.signed(key,"GET",path,"",ACTOR_B,
                Map.of("COMPANY",COMPANY+1),List.of(action.getValue()))).andExpect(status().isForbidden());
            mvc.perform(com.bkanent.customer.service.CustomerSignedHttpFixture.signed(key,"GET",path,"",ACTOR_B,
                Map.of("COMPANY",COMPANY),List.of("customer.read.all"))).andExpect(status().isForbidden());
        }
        verify(follows,times(1)).listByCustomerId(101L);verify(entrusts,times(1)).listByCustomerId(101L);verify(favorites,times(1)).listByCustomerId(101L);
        System.out.println("KI296_CURRENT_SIGNED_HTTP_FOLLOW_ENTRUST_FAVORITE_EXACT_ROLE_COMPANY_AND_NO_SIBLING_ACCESS_OK");
    }

    @Test void buyerMatchScopeRequiresExistingCompanyEvidenceForCrossOwnerNotAnAdministratorName() {
        send(signed("CUSTOMER",ACTOR_A,BROKER_A,501L,BROKER_A,false));
        send(signed("CUSTOMER",ACTOR_A,BROKER_A,null,BROKER_A,false));
        send(signed("OWNER",ACTOR_A,BROKER_A,501L,BROKER_A,false));
        // 历史无公司证据的受控旧行，仅用于负例，不制造原公司起点。
        jdbc.update("INSERT INTO customer_profile VALUES (90,'CUSTOMER',3,123,41,0)");
        jdbc.update("INSERT INTO customer_profile_role VALUES (90,'CUSTOMER',123,41,1,'LEGACY_OBSERVED',NULL)");
        assertEquals(2,count("customer_profile_creation_origin"));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM customer_profile_creation_origin WHERE profile_id=90",Integer.class));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM customer_profile_original_store WHERE profile_id=90",Integer.class));
        var roles = new CustomerProfileRoleStore(jdbc);
        var buyer = new CustomerEntity();
        buyer.setId(101L); buyer.setProfileType("CUSTOMER");
        buyer.setOwnerUserId(ACTOR_A); buyer.setBrokerId(BROKER_A);
        try (var ignored=signed("CUSTOMER",ACTOR_B,BROKER_B,502L,BROKER_B,false,COMPANY,
                List.of("customer.match.all")).open().get()) {
            assertDoesNotThrow(() -> roles.requireRead(buyer,"customer.match.all","customer.match.all"));
            buyer.setId(102L); // 无原店但有真实买方建档公司起点，仍同公司可用。
            assertDoesNotThrow(() -> roles.requireRead(buyer,"customer.match.all","customer.match.all"));
            buyer.setId(90L);
            assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,assertThrows(AuthzException.class,
                    () -> roles.requireRead(buyer,"customer.match.all","customer.match.all")).code());
            buyer.setId(103L); buyer.setProfileType("OWNER");
            assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,
                    () -> roles.requireRead(buyer,"customer.match.all","customer.match.all")).code());
        }
        buyer.setId(101L); buyer.setProfileType("CUSTOMER");
        try (var ignored=signed("CUSTOMER",ACTOR_B,BROKER_B,503L,BROKER_B,true,COMPANY+1,
                List.of("customer.match.all")).open().get()) {
            assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,
                    () -> roles.requireRead(buyer,"customer.match.all","customer.match.all")).code());
        }
        try (var ignored=signed("CUSTOMER",ACTOR_A,BROKER_A,503L,BROKER_A,false,COMPANY+1,
                List.of("customer.match.own")).open().get()) {
            assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,
                    () -> roles.requireRead(buyer,"customer.match.own",null)).code());
        }
        buyer.setId(90L);
        try (var ignored=signed("CUSTOMER",ACTOR_A,BROKER_A,null,BROKER_A,false,COMPANY,
                List.of("customer.match.own")).open().get()) {
            assertDoesNotThrow(() -> roles.requireRead(buyer,"customer.match.own",null));
        }
        // 只在本受控H2夹具构造矛盾证据；不准覆盖一方真源通过授权。
        jdbc.update("UPDATE customer_profile_original_store SET company_id=? WHERE profile_id=101",COMPANY+1);
        buyer.setId(101L);
        try (var ignored=signed("CUSTOMER",ACTOR_B,BROKER_B,502L,BROKER_B,false,COMPANY,
                List.of("customer.match.all")).open().get()) {
            assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,assertThrows(AuthzException.class,
                    () -> roles.requireRead(buyer,"customer.match.all","customer.match.all")).code());
        }
    }

    private int count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table,Integer.class); }
    private void send(Signed request) {
        tx.executeWithoutResult(state -> {
            try (var ignored=request.open().get()) {
                http.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(request.body())).andExpect(status().isOk());
            } catch (ServletException rejected) {
                if (rejected.getCause() instanceof RuntimeException cause) throw cause;
                throw new AssertionError(rejected);
            } catch (Exception failure) { throw new AssertionError(failure); }
        });
    }

    private Signed signed(String type,long actor,long broker,Long store,long requestedBroker,boolean admin) {
        return signed(type,actor,broker,store,requestedBroker,admin,COMPANY,List.of(CREATE));
    }

    private Signed signed(String type,long actor,long broker,Long store,long requestedBroker,boolean admin,
                          long company,List<String> operations) {
        var body = ("{\"profileType\":\""+type+"\",\"name\":\"合成客户\",\"mobile\":\"000000\",\"brokerId\":"+requestedBroker+"}")
                .getBytes(StandardCharsets.UTF_8);
        var identities = new HashMap<>(Map.of(AuthzContract.COMPANY_IDENTITY,company,"BROKER",broker,"STORE",9999L));
        if (store != null) identities.put(AuthzContract.ORG_STORE_IDENTITY,store);
        long now=Instant.now().getEpochSecond();
        byte[] nonceBytes = new byte[32];
        new java.security.SecureRandom().nextBytes(nonceBytes);
        String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes);
        String digest=AuthzCanonicalHash.bodyHash(body), who=Long.toString(actor),id=UUID.randomUUID().toString();
        var binding=new RequestBinding("gateway","customer-service","POST",PATH,PATH,List.of(),id,null,null,digest,digest,nonce,now,now+30);
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot(who,1,1,admin,operations,null,identities,
                AuthzContract.ALGORITHM,KEY,null),key.getPrivate());
        String permission=AuthzCanonicalHash.snapshotHash(snapshot);
        var context=AuthzSignature.sign(new AuthorizationContext(who,1,0,permission,operations,"customer-service",id,
                null,null,digest,AuthzCanonicalHash.resolveRequestHash(TOKEN,binding),nonce,now,now+30,now+30,identities,
                AuthzContract.ALGORITHM,KEY,null),key.getPrivate());
        var freshness=AuthzSignature.sign(new AuthzFreshness(who,1,0,AuthorizationStatus.ACTIVE,permission,now,now+30,nonce,
                AuthzContract.ALGORITHM,KEY,null),key.getPrivate());
        var response=new AuthzResponse(snapshot,context,freshness);
        return new Signed(body,()->AuthzRequestScope.verifyAndOpen(response,binding,TOKEN,"customer-service","POST",PATH,null,
                body,Map.of(KEY,key.getPublic()),Instant.now()));
    }
    private record Signed(byte[] body,Supplier<AuthzRequestScope.Scope> open) { }
}
