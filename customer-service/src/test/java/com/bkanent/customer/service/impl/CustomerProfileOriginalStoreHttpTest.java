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
        var body = ("{\"profileType\":\""+type+"\",\"name\":\"合成客户\",\"mobile\":\"000000\",\"brokerId\":"+requestedBroker+"}")
                .getBytes(StandardCharsets.UTF_8);
        var identities = new HashMap<>(Map.of(AuthzContract.COMPANY_IDENTITY,COMPANY,"BROKER",broker,"STORE",9999L));
        if (store != null) identities.put(AuthzContract.ORG_STORE_IDENTITY,store);
        long now=Instant.now().getEpochSecond();
        byte[] nonceBytes = new byte[32];
        new java.security.SecureRandom().nextBytes(nonceBytes);
        String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes);
        String digest=AuthzCanonicalHash.bodyHash(body), who=Long.toString(actor),id=UUID.randomUUID().toString();
        var binding=new RequestBinding("gateway","customer-service","POST",PATH,PATH,List.of(),id,null,null,digest,digest,nonce,now,now+30);
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot(who,1,1,admin,List.of(CREATE),null,identities,
                AuthzContract.ALGORITHM,KEY,null),key.getPrivate());
        String permission=AuthzCanonicalHash.snapshotHash(snapshot);
        var context=AuthzSignature.sign(new AuthorizationContext(who,1,0,permission,List.of(CREATE),"customer-service",id,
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
