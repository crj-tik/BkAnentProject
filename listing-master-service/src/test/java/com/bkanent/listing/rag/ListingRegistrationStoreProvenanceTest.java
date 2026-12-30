package com.bkanent.listing.rag;

import static org.junit.jupiter.api.Assertions.*;

import com.bkanent.common.authz.*;
import com.bkanent.listing.service.ListingRegistrationDayStoreProvenance;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class ListingRegistrationStoreProvenanceTest extends ListingRegistrationHttpFixture {
    private static final Map<String, Long> DAY_IDENTITIES = Map.of("BROKER", 41L, "COMPANY", 100L, "DEPARTMENT", 88L);
    private static final Map<String, Long> IDENTITIES = Map.of("BROKER", 41L, "COMPANY", 100L, "ORG_STORE", 900L, "STORE", 1900L);
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicLong store = new AtomicLong(800);
    private final AtomicReference<ListingRegistrationDayStoreReceipt> originalTicket = new AtomicReference<>();
    private KeyPair listingKey;
    private KeyPair authKey;

    @BeforeEach void storeFixture() throws Exception {
        // 使用同一受管迁移，仅去掉 H2 不支持的字符集和引擎选项。
        String migration = Files.readString(Path.of("../sql/migrations/20261215_listing_registration_day_store_origin.sql"));
        jdbc.execute(migration.replaceAll(" CHARACTER SET (ascii|utf8mb4) COLLATE (ascii|utf8mb4)_bin", "")
                .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", ""));
        var keys = KeyPairGenerator.getInstance("Ed25519");
        listingKey = keys.generateKeyPair();
        authKey = keys.generateKeyPair();
    }

    @Test void verifiedStoreAndActualBodyAreFrozenInOriginalRegistrationAndMoveDoesNotRewrite() throws Exception {
        install(this::issue, Clock.systemUTC());
        var request = request("fixture-original-store", null);
        byte[] body = json.writeValueAsBytes(request);
        var first = accepted(send(body));
        long listing = first.path("id").asLong();
        assertEquals(0L, first.path("version").asLong());
        var fact = jdbc.queryForMap("""
                SELECT listing_version,company_id,actor_user_id,broker_id,attributed_store_org_id,attributed_store_business_id,
                       command_id,ingress_body_hash,receipt_digest,business_date,attributed_mapping_version,current_store_org_id,
                       current_store_business_id,current_mapping_version
                FROM listing_registration_day_store_origin WHERE listing_id=?
                """, listing);
        assertEquals(0L, fact.get("listing_version"));
        assertEquals(100L, fact.get("company_id"));
        assertEquals(123L, fact.get("actor_user_id"));
        assertEquals(41L, fact.get("broker_id"));
        assertEquals(800L, fact.get("attributed_store_org_id"));
        assertEquals(1800L, fact.get("attributed_store_business_id"));
        assertEquals(900L, fact.get("current_store_org_id"));
        assertEquals(800L, jdbc.queryForObject("SELECT seller_first_store FROM listing_info WHERE id=?",Long.class,listing));
        assertEquals(1900L, fact.get("current_store_business_id"));
        assertEquals(6L, fact.get("current_mapping_version"));
        assertEquals(4L, fact.get("attributed_mapping_version"));
        assertEquals(ListingRegistrationDayStoreReceipt.businessDate(Instant.now()).toString(), fact.get("business_date").toString());
        assertEquals("fixture-original-store", fact.get("command_id"));
        assertEquals(AuthzCanonicalHash.bodyHash(body), fact.get("ingress_body_hash"));
        assertTrue(((String) fact.get("receipt_digest")).matches("[a-f0-9]{64}"));
        assertFalse(first.has("storeOrgId"), "不扩大原房源响应数据范围");

        store.set(801);
        // 归属核验时钟已跨天；原成功键先读取旧记录，不能向 Auth 重取新日票据。
        install(this::issue, Clock.offset(Clock.systemUTC(), java.time.Duration.ofDays(1)));
        assertEquals(first, accepted(send(body)));
        assertEquals(1, calls.get(), "旧键不得在当前门店重核或回填");
        install(this::issue, Clock.systemUTC());
        // 原入口未携带已签名现店时仍须由原真实注册日票证明，不用当前门店猜归属。
        var second = accepted(registrationMvc.perform(signed(json.writeValueAsBytes(request("fixture-after-store-move", null)),
                List.of(CREATE,"customer.read"),DAY_IDENTITIES)).andReturn());
        assertNotEquals(listing, second.path("id").asLong());
        assertEquals(800L, jdbc.queryForObject("SELECT attributed_store_org_id FROM listing_registration_day_store_origin WHERE listing_id=?",
                Long.class, listing));
        assertEquals(801L, jdbc.queryForObject("SELECT attributed_store_org_id FROM listing_registration_day_store_origin WHERE listing_id=?",
                Long.class, second.path("id").asLong()));
        assertEquals(801L,jdbc.queryForObject("SELECT seller_first_store FROM listing_info WHERE id=?",Long.class,second.path("id").asLong()));
        assertEquals(800L,jdbc.queryForObject("SELECT seller_first_store FROM listing_info WHERE id=?",Long.class,listing));
        assertEquals(2, calls.get());
    }

    @Test void oldRegistrationReplayAfterEnablingDoesNotBackfill() throws Exception {
        byte[] body = json.writeValueAsBytes(request("fixture-legacy-no-store", null));
        var old = accepted(send(body));
        assertEquals(900L,jdbc.queryForObject("SELECT seller_first_store FROM listing_info WHERE id=?",Long.class,old.path("id").asLong()));
        install(this::issue, Clock.systemUTC());
        assertEquals(old, accepted(send(body)));
        assertEquals(0, count("listing_registration_day_store_origin"));
        assertEquals(0, calls.get());
        assertEquals(900L,jdbc.queryForObject("SELECT seller_first_store FROM listing_info WHERE id=?",Long.class,old.path("id").asLong()));
    }

    @Test void wrongMaterialWrongActorAndUnavailableProofNeverWrite() throws Exception {
        install(this::issue, Clock.systemUTC());
        accepted(send(json.writeValueAsBytes(request("fixture-original-ticket", null))));
        var firstTicket = originalTicket.get();
        install((binding, digest, ingress, proof) -> firstTicket, Clock.systemUTC());
        assertEquals(403, send(json.writeValueAsBytes(request("fixture-different-body", null))).getResponse().getStatus());
        var other = registrationMvc.perform(signedAs(json.writeValueAsBytes(request("fixture-other-actor", null)),
                List.of(CREATE), IDENTITIES, PATH, false, "321", org.springframework.http.HttpMethod.POST)).andReturn();
        assertEquals(403, other.getResponse().getStatus());
        install((binding, digest, ingress, proof) -> null, Clock.systemUTC());
        assertEquals(503, send(json.writeValueAsBytes(request("fixture-store-unavailable", null))).getResponse().getStatus());
        assertEquals(1, count("listing_info"));
        assertEquals(1, count("listing_registration_day_store_origin"));
        assertEquals(1, count("listing_command_receipt"));
    }

    @Test void unconfiguredDayProofRequiresKnownStoreAndCurrentScopeMustMatchActualDayReceipt() throws Exception {
        byte[] body=json.writeValueAsBytes(request("fixture-store-scope",null));
        assertEquals(403,registrationMvc.perform(signed(body,List.of(CREATE,"customer.read"),DAY_IDENTITIES))
                .andReturn().getResponse().getStatus());
        assertEmpty();
        install(this::issue,Clock.systemUTC());
        var otherStore=Map.of("BROKER",41L,"COMPANY",100L,"ORG_STORE",901L,"STORE",1900L);
        assertEquals(403,registrationMvc.perform(signed(body,List.of(CREATE,"customer.read"),otherStore))
                .andReturn().getResponse().getStatus());
        assertEmpty();
    }

    @Test void expiryAtLocalWriteAndLedgerFailureRollBackEveryWrite() throws Exception {
        var now = Instant.now();
        var counter = new AtomicInteger();
        var accelerated = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { throw new UnsupportedOperationException(); }
            @Override public Instant instant() { return counter.incrementAndGet() <= 3 ? now : now.plusSeconds(6); }
        };
        install(this::issue, accelerated);
        var expired = send(json.writeValueAsBytes(request("fixture-expired-in-transaction", null)));
        assertEquals(AuthzErrorCode.EXPIRED.httpStatus(), expired.getResponse().getStatus());
        assertEmpty();

        install(this::issue, Clock.systemUTC());
        jdbc.execute("ALTER TABLE listing_registration_day_store_origin ADD CONSTRAINT fixture_store_unavailable CHECK (attributed_store_org_id < 1)");
        assertThrows(Exception.class, () -> send(json.writeValueAsBytes(request("fixture-durable-write-failed", null))));
        assertEmpty();
    }

    @Test void manualRegistrationCanBeReadFromIsolatedAgentWithoutOriginalConversationOrNewWork() throws Exception {
        install(this::issue, Clock.systemUTC());
        var manual=accepted(send(json.writeValueAsBytes(request("manual-then-dialog",null))));
        long id=manual.path("id").longValue(),version=manual.path("version").longValue();
        var keys=new com.bkanent.listing.config.ListingRagProperties();var callerKey=new com.bkanent.listing.config.ListingRagProperties.TrustedCaller();
        String secret=java.util.UUID.randomUUID().toString();callerKey.setCallerService("agent-service");callerKey.setSecret(secret);
        keys.setTrustedCallers(Map.of("fixture",callerKey));var rights=new com.bkanent.listing.config.ListingAuthorizationProperties();rights.setEnabled(true);
        rights.setAuthorityPublicKeys(Map.of("auth",com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(authKey.getPublic())));
        var now=Instant.now().getEpochSecond();String nonce=java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]),hash="c".repeat(64);
        var ops=List.of("listing.read");var snap=AuthzSignature.sign(new AuthorizationSnapshot("123",9,3,false,ops,null,IDENTITIES,AuthzContract.ALGORITHM,"auth",null),authKey.getPrivate());
        var sh=AuthzCanonicalHash.snapshotHash(snap);var context=AuthzSignature.sign(new AuthorizationContext("123",9,0,sh,ops,"agent-service","new-conversation-read",null,null,
                hash,hash,nonce,now-1,now+60,now+120,IDENTITIES,AuthzContract.ALGORITHM,"auth",null),authKey.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness("123",9,0,AuthorizationStatus.ACTIVE,sh,now-1,now+29,nonce,AuthzContract.ALGORITHM,"auth",null),authKey.getPrivate());
        var auth=new AuthzResponse(snap,context,fresh);var request=new com.bkanent.common.listing.StudioManagedListingRef.Request("verify-manual",id,version,AuthzCanonicalHash.signedResponseHash(auth));
        byte[] key=secret.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var caller=com.bkanent.common.rag.RagRequestSigner.sign(new com.bkanent.common.rag.RagAuthEnvelope(1,"fixture","listing-master-service","agent-service",
                com.bkanent.common.rag.RagOperation.READ,request.requestId(),request.digest(),com.bkanent.common.rag.RagActorMode.USER,"123",now,now+15,null,null),key);
        var reader=new com.bkanent.listing.rpc.StudioManagedListingRead(management,keys,rights);
        var observed=reader.read(request,caller,auth);assertEquals(id,observed.fact().listingId());assertEquals(version,observed.fact().rowVersion());
        assertEquals(manual.path("status").asText(),observed.fact().status());assertEquals("PENDING_REVIEW",observed.fact().status());
        assertNotNull(observed.proof());assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM listing_application WHERE listing_id=?",Integer.class,id));
    }

    private int count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class); }

    private void assertEmpty() {
        for (var table : List.of("listing_info", "listing_registration_day_store_origin", "listing_status_record",
                "listing_command_receipt", "listing_asset", "listing_rag_outbox")) assertEquals(0, count(table), table);
    }

    private void install(ListingRegistrationDayStoreProvenance.Source provider, Clock clock) {
        management.setRegistrationDayStoreProvenance(new ListingRegistrationDayStoreProvenance(jdbc, provider, "listing",
                listingKey.getPrivate(), Map.of("store-auth", authKey.getPublic()), clock));
    }

    private MvcResult send(byte[] body) throws Exception {
        return registrationMvc.perform(signed(body, List.of(CREATE, "customer.read"), IDENTITIES)).andReturn();
    }

    private ListingRegistrationDayStoreReceipt issue(RequestBinding binding, String digest, AuthzResponse ingress, CallerProof proof) {
        calls.incrementAndGet();
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        assertEquals(AuthzCanonicalHash.credentialDigest(TOKEN), digest);
        assertNotEquals(TOKEN, digest);
        var now = Instant.ofEpochSecond(proof.issuedAtEpochSecond());
        // 转发 scope 即使有同一原签名，也不能借外层已验入口的原命令绑定。
        try (var ignored = AuthzRequestScope.verifyAndOpenForwarded(ingress, "listing-master-service",
                Map.of(KEY_ID, authority.getPublic()), now)) {
            assertEquals(AuthzErrorCode.PERMISSION_DENIED,
                    assertThrows(AuthzException.class, AuthzRequestScope::requireOriginalIngress).code());
        }
        assertEquals(binding, AuthzRequestScope.requireOriginalIngress().binding());
        AuthzSignature.verifyCallerProof(proof, "listing-master-service", "auth-service",
                AuthzRpcOperation.CHECK_LISTING_REGISTRATION_DAY_STORE, proof.requestId(), ListingRegistrationDayStoreReceipt.callerHash(ingress, binding),
                proof.nonce(), java.util.Set.of(AuthzRpcOperation.CHECK_LISTING_REGISTRATION_DAY_STORE),
                Map.of("listing", listingKey.getPublic()), now);
        ListingRegistrationStoreReceipt.requireOriginal(ingress, binding, digest, now);
        var attributed = new ListingRegistrationDayStoreReceipt.Store(71L, store.get(), store.get() + 1000, 4L);
        var actual = new ListingRegistrationDayStoreReceipt.Store(72L, 900L, 1900L, 6L);
        var ticket = ListingRegistrationDayStoreReceipt.issue(ingress, binding, proof,
                Long.parseLong(ingress.context().actorId()), 100L, 41L,
                ListingRegistrationDayStoreReceipt.businessDate(java.time.Instant.ofEpochSecond(binding.issuedAtEpochSecond())),
                attributed, actual, now, now.plusSeconds(4).getEpochSecond(), "store-auth", authKey.getPrivate());
        originalTicket.compareAndSet(null, ticket);
        return ticket;
    }
}
