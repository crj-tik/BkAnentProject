package com.bkanent.listing.rag;

import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSnapshot;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzRestExceptionHandler;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.AuthzTransportHeaders;
import com.bkanent.common.authz.AuthzWireCodec;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.common.rpc.RagPrincipalRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.config.ListingDelistScopeProperties;
import com.bkanent.listing.config.ListingDelistScopeProperties.ScopeGrant;
import com.bkanent.listing.config.ListingRagProperties;
import com.bkanent.listing.controller.ListingController;
import com.bkanent.listing.controller.ListingDelistController;
import com.bkanent.listing.controller.ListingRagExceptionHandler;
import com.bkanent.listing.controller.ListingRelistController;
import com.bkanent.listing.converter.ListingConverter;
import com.bkanent.listing.search.ListingKnowledgeDocumentAssembler;
import com.bkanent.listing.service.ListingDelistAuthorization;
import com.bkanent.listing.service.impl.ListingManagementServiceImpl;
import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SpecVersion;
import org.h2.api.Trigger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.sql.Connection;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/** Real Auth signature verification, Spring transactions, MyBatis and H2 on the existing routes. */
class ListingAdminDelistTransactionTest extends ListingDelistH2Fixture {
    private static final String ADMIN = ListingDelistAuthorization.ADMIN_OPERATION;
    private static final String READ = "listing.read";
    private static final String READ_ALL = "listing.read.all";
    private static final String REVIEW = "listing.application.review";
    private static final long ADMINISTRATOR = 777L;
    private static final long RESPONSIBLE = 123L;
    private static final String PATH = "/listings/11/delist";
    private static final String TOKEN = "delist-test-access";
    private static final String KEY = "delist-test-authority";
    private static final String BODY = """
            {"requestId":"admin-delist-01","expectedVersion":5,"reason":"暂停挂牌"}
            """;
    private static final Map<String, Long> COLLIDING_IDENTITIES = Map.of("STORE", 123L, "BROKER", 41L);
    private final SecureRandom random = new SecureRandom();
    private KeyPair authority;
    private MockMvc mvc;

    @BeforeEach void configureIngress() throws Exception {
        authority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var ingress = new ListingAuthorizationProperties();
        ingress.setEnabled(true);
        ingress.setAuthorityPublicKeys(Map.of(KEY, ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        var identity = new ListingRagIdentity(new ListingRagProperties(),
                new StaticListableBeanFactory().getBeanProvider(RagPrincipalRpcService.class));
        // Legacy status and detail must fail before using dependencies unrelated to their guard.
        var management = transactional(new ListingManagementServiceImpl(domain, new ListingConverter(), null,
                new ListingKnowledgeDocumentAssembler(), outbox, identity,
                null, history, receipts, null, null, null, tx.getTransactionManager(), null));
        mvc = MockMvcBuilders.standaloneSetup(new ListingDelistController(service), new ListingRelistController(service),
                        new ListingController(management))
                .setControllerAdvice(new ListingRagExceptionHandler(), new AuthzRestExceptionHandler())
                .addFilters(new ListingAuthorizationIngressFilter(ingress)).build();
    }

    @Test void authorizedNonOwnerCanGetVersionAndDelistWithoutAcquiringTheDraft() throws Exception {
        grantCurrent();
        assertEquals(1, domain.searchOnSalePage(null).rows().size());
        assertSchema(Contract.INPUT, json.readTree(BODY));
        JsonNode before = accepted(administrator(HttpMethod.GET, PATH, null), Contract.PREFLIGHT);
        assertEquals(Set.of("listingId", "listingStatus", "listingVersion", "canDelist"), fields(before));
        assertEquals("11", before.path("listingId").textValue());
        assertEquals("ON_SALE", before.path("listingStatus").textValue());
        assertEquals("5", before.path("listingVersion").textValue());
        assertTrue(before.path("canDelist").booleanValue());
        assertNothingWritten();

        JsonNode receipt = accepted(administrator(HttpMethod.POST, PATH, BODY), Contract.RECEIPT);
        assertEquals(Set.of("listingId", "requestId", "delistRecordId", "status", "resultingVersion"), fields(receipt));
        assertEquals(11L, receipt.path("listingId").longValue());
        assertEquals("admin-delist-01", receipt.path("requestId").textValue());
        assertEquals("OFFLINE", receipt.path("status").textValue());
        assertEquals(6L, receipt.path("resultingVersion").longValue());
        assertEquals(6L, value("SELECT version FROM listing_info WHERE id=11"));
        assertEquals(ADMINISTRATOR, value("SELECT operator_user_id FROM listing_status_record"));
        assertEquals(ADMINISTRATOR, value("SELECT actor_user_id FROM listing_command_receipt"));
        assertEquals("暂停挂牌", jdbc.queryForObject("SELECT reason FROM listing_status_record", String.class));
        assertEquals("OFFLINE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
        assertEquals(RESPONSIBLE, value("SELECT owner_user_id FROM listing_info WHERE id=11"));
        assertEquals(41L, value("SELECT broker_id FROM listing_info WHERE id=11"));
        assertEquals(901L, value("SELECT owner_customer_id FROM listing_info WHERE id=11"));
        assertEquals(receipt.path("delistRecordId").longValue(),
                value("SELECT delist_record_id FROM listing_delist_snapshot WHERE listing_id=11"));
        assertEquals(5L, value("SELECT listing_version FROM listing_delist_snapshot WHERE listing_id=11"));
        assertEquals(901L, value("SELECT owner_customer_id FROM listing_delist_snapshot WHERE listing_id=11"));
        assertEquals("original address", jdbc.queryForObject("SELECT address FROM listing_delist_snapshot", String.class));
        var event = json.readTree(jdbc.queryForObject("SELECT payload FROM listing_rag_outbox", String.class));
        assertEquals("false", event.at("/document/attributes/active/scalar").asText());
        assertFalse(event.toString().contains("private-cert"));
        assertTrue(domain.searchOnSalePage(null).rows().isEmpty());
        assertCounts(1);

        JsonNode after = accepted(administrator(HttpMethod.GET, PATH, null), Contract.PREFLIGHT);
        assertEquals("OFFLINE", after.path("listingStatus").textValue());
        assertEquals("6", after.path("listingVersion").textValue());
        assertFalse(after.path("canDelist").booleanValue());
        assertEquals(receipt, accepted(administrator(HttpMethod.POST, PATH, BODY)));
        assertCounts(1);

        var ownerSnapshot = accepted(signed(HttpMethod.GET, PATH + "/latest-snapshot", null,
                RESPONSIBLE, false, List.of(READ)));
        assertEquals("AVAILABLE", ownerSnapshot.path("status").textValue());
        assertEquals(901L, ownerSnapshot.at("/facts/ownerCustomerId").longValue());
    }

    enum MissingAuthority { ADMIN_IDENTITY, EXACT_OPERATION, RESOURCE_SCOPE }

    @ParameterizedTest @EnumSource(MissingAuthority.class)
    void allThreeIndependentAuthorityConditionsAreRequired(MissingAuthority missing) throws Exception {
        if (missing != MissingAuthority.RESOURCE_SCOPE) grantCurrent();
        boolean administrator = missing != MissingAuthority.ADMIN_IDENTITY;
        List<String> operations = missing == MissingAuthority.EXACT_OPERATION
                ? List.of(OWN, ALL, READ_ALL, REVIEW) : List.of(ADMIN, OWN, ALL, READ_ALL, REVIEW);
        rejected(signed(HttpMethod.GET, PATH, null, ADMINISTRATOR, administrator, operations), 403, "PERMISSION_DENIED");
        rejected(signed(HttpMethod.POST, PATH, BODY, ADMINISTRATOR, administrator, operations)
                .header("X-Role", "PLATFORM_ADMIN").header("X-User-Id", Long.toString(RESPONSIBLE)),
                403, "PERMISSION_DENIED");
        assertNothingWritten();
    }

    @Test void explicitScopeCannotBeBorrowedAcrossAdministratorOrListingOrLegacyIdentity() throws Exception {
        insert(12);
        for (ScopeGrant wrong : List.of(new ScopeGrant(778L, 11L, RESPONSIBLE, null),
                new ScopeGrant(ADMINISTRATOR, 12L, RESPONSIBLE, null),
                new ScopeGrant(ADMINISTRATOR, 11L, 124L, null),
                new ScopeGrant(ADMINISTRATOR, 11L, null, 41L))) {
            delistScopes.setGrants(List.of(wrong));
            rejected(administrator(HttpMethod.POST, PATH, BODY), 403, "PERMISSION_DENIED");
            assertNothingWritten();
        }
        assertEquals(5L, value("SELECT version FROM listing_info WHERE id=12"));

        // Legacy broker evidence is usable only when the platform owner is absent.
        jdbc.update("UPDATE listing_info SET owner_user_id=NULL WHERE id=11");
        delistScopes.setGrants(List.of(new ScopeGrant(ADMINISTRATOR, 11L, null, 41L)));
        accepted(administrator(HttpMethod.POST, PATH, BODY));
        assertNull(jdbc.queryForObject("SELECT owner_user_id FROM listing_info WHERE id=11", Long.class));
        assertEquals(41L, value("SELECT broker_id FROM listing_info WHERE id=11"));
        assertEquals(ADMINISTRATOR, value("SELECT operator_user_id FROM listing_status_record"));
        assertCounts(1);
    }

    @Test void delistOnlyAdministratorCannotProbeOtherListingIds() throws Exception {
        grantCurrent();
        insert(12);
        for (String path : List.of("/listings/12/delist", "/listings/42/delist")) {
            rejected(administrator(HttpMethod.GET, path, null), 403, "PERMISSION_DENIED");
            rejected(administrator(HttpMethod.POST, path, BODY), 403, "PERMISSION_DENIED");
        }
        assertNothingWritten();
    }

    @Test void revokedGrantLostOperationOrChangedResponsibleDeniesReplay() throws Exception {
        grantCurrent();
        var original = accepted(administrator(HttpMethod.POST, PATH, BODY));
        rejected(signed(HttpMethod.POST, PATH, BODY, ADMINISTRATOR, true, List.of(OWN, ALL)),
                403, "PERMISSION_DENIED");
        delistScopes.setGrants(List.of());
        rejected(administrator(HttpMethod.POST, PATH, BODY), 403, "PERMISSION_DENIED");
        rejected(administrator(HttpMethod.GET, PATH, null), 403, "PERMISSION_DENIED");

        grantCurrent();
        jdbc.update("UPDATE listing_info SET owner_user_id=124 WHERE id=11");
        rejected(administrator(HttpMethod.POST, PATH, BODY), 403, "PERMISSION_DENIED");
        assertEquals(124L, value("SELECT owner_user_id FROM listing_info WHERE id=11"));

        jdbc.update("UPDATE listing_info SET owner_user_id=?,status='ON_SALE',version=8 WHERE id=11", RESPONSIBLE);
        assertEquals(original, accepted(administrator(HttpMethod.POST, PATH, BODY)));
        var current = accepted(administrator(HttpMethod.GET, PATH, null));
        assertEquals("8", current.path("listingVersion").textValue());
        assertTrue(current.path("canDelist").booleanValue());
        assertCounts(1);
    }

    @Test void delistPermissionIsIndependentOfDetailSnapshotRelistAndLegacyWrites() throws Exception {
        grantCurrent();
        accepted(administrator(HttpMethod.GET, PATH, null));
        rejected(signed(HttpMethod.GET, "/listings/11", null, ADMINISTRATOR, true, List.of(ADMIN, READ)),
                403, "PERMISSION_DENIED");
        for (String route : List.of(PATH + "/latest-snapshot", "/listings/11/relist/precheck")) {
            rejected(signed(HttpMethod.GET, route, null, ADMINISTRATOR, true, List.of(ADMIN, READ_ALL)),
                    403, "PERMISSION_DENIED");
        }
        String status = "{\"status\":\"OFFLINE\"}";
        rejected(administrator(HttpMethod.PUT, "/listings/11/status", status), 403, "PERMISSION_DENIED");
        rejected(signed(HttpMethod.PUT, "/listings/11/status", status, ADMINISTRATOR, true,
                List.of(ADMIN, OWN, ALL, READ)), 409, "DELIST_COMMAND_REQUIRED");
        assertNothingWritten();
    }

    @Test void responsibleAgentStillUsesOwnOperationAndAnUnrelatedAgentCannot() throws Exception {
        rejected(signed(HttpMethod.POST, PATH, BODY, 555L, false, List.of(OWN)), 403, "PERMISSION_DENIED");
        rejected(signed(HttpMethod.GET, PATH, null, 555L, false, List.of(OWN)), 403, "PERMISSION_DENIED");
        assertNothingWritten();
        assertTrue(accepted(signed(HttpMethod.GET, PATH, null, RESPONSIBLE, false, List.of(OWN)))
                .path("canDelist").booleanValue());
        accepted(signed(HttpMethod.POST, PATH, BODY, RESPONSIBLE, false, List.of(OWN)));
        assertEquals(RESPONSIBLE, value("SELECT operator_user_id FROM listing_status_record"));
        assertCounts(1);
    }

    @Test void administratorCannotDelistUsingAnOlderVersionAfterPreflight() throws Exception {
        grantCurrent();
        assertEquals("5", accepted(administrator(HttpMethod.GET, PATH, null)).path("listingVersion").textValue());
        jdbc.update("UPDATE listing_info SET version=6 WHERE id=11");
        rejected(administrator(HttpMethod.POST, PATH, BODY), 409, "LISTING_VERSION_CONFLICT");
        assertEquals(6L, value("SELECT version FROM listing_info WHERE id=11"));
        assertEquals(1, domain.searchOnSalePage(null).rows().size());
        assertCounts(0);
        assertEquals(0L, value("SELECT COUNT(*) FROM listing_rag_revision"));
    }

    @ParameterizedTest @ValueSource(strings = {"PENDING_REVIEW", "SOLD"})
    void grantingDelistDoesNotGrantTransitionsFromOtherStates(String status) throws Exception {
        grantCurrent();
        jdbc.update("UPDATE listing_info SET status=? WHERE id=11", status);
        var preflight = accepted(administrator(HttpMethod.GET, PATH, null), Contract.PREFLIGHT);
        assertEquals(status, preflight.path("listingStatus").textValue());
        assertFalse(preflight.path("canDelist").booleanValue());
        rejected(administrator(HttpMethod.POST, PATH, BODY), 409, "LISTING_NOT_ON_SALE");
        assertEquals(status, jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
        assertEquals(5L, value("SELECT version FROM listing_info WHERE id=11"));
        assertEquals(0L, value("SELECT COUNT(*) FROM listing_rag_revision"));
        assertCounts(0);
    }

    @ParameterizedTest @ValueSource(strings = {
            "{\"requestId\":\"req\",\"expectedVersion\":\"5\"}",
            "{\"requestId\":\"req\",\"expectedVersion\":5,\"operatorUserId\":123}",
            "{\"requestId\":\"req\",\"expectedVersion\":5,\"expectedVersion\":6}",
            "{\"requestId\":\"req\"}"
    })
    void malformedCommandsUseTheStandardInvalidArgumentEnvelope(String input) throws Exception {
        grantCurrent();
        rejected(administrator(HttpMethod.POST, PATH, input), 400, "INVALID_ARGUMENT");
        assertNothingWritten();
    }

    @Test void unsignedClaimCannotSupplyAdministratorIdentity() throws Exception {
        grantCurrent();
        mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(BODY)
                .header("X-Role", "PLATFORM_ADMIN").header("X-User-Id", Long.toString(ADMINISTRATOR)))
                .andExpect(result -> assertEquals(401, result.getResponse().getStatus()));
        assertNothingWritten();
    }

    @Test void revokedDuringIndexWriteRollsBackTheEntireRealTransaction() throws Exception {
        grantCurrent();
        jdbc.execute("CREATE TRIGGER revoke_delist_scope BEFORE INSERT ON listing_rag_outbox CALL '"
                + RevokeDuringOutbox.class.getName() + "'");
        RevokeDuringOutbox.onInsert.set(() -> delistScopes.setGrants(List.of()));
        try {
            rejected(administrator(HttpMethod.POST, PATH, BODY), 403, "PERMISSION_DENIED");
        } finally {
            RevokeDuringOutbox.onInsert.remove();
            jdbc.execute("DROP TRIGGER revoke_delist_scope");
        }
        assertTrue(delistScopes.getGrants().isEmpty());
        assertNothingWritten();
        grantCurrent();
        accepted(administrator(HttpMethod.POST, PATH, BODY));
        assertCounts(1);
    }

    @Test void configurationBindsOnlyExplicitAdministratorListingAndOwner() {
        var runner = new ApplicationContextRunner().withUserConfiguration(DelistScopeConfiguration.class);
        runner.run(context -> assertTrue(context.getBean(ListingDelistScopeProperties.class).getGrants().isEmpty()));
        runner.withPropertyValues("listing.delist.grants[0].administrator-user-id=777",
                        "listing.delist.grants[0].listing-id=11", "listing.delist.grants[0].expected-owner-user-id=123")
                .run(context -> assertEquals(List.of(new ScopeGrant(777L, 11L, 123L, null)),
                        context.getBean(ListingDelistScopeProperties.class).getGrants()));
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(ListingDelistScopeProperties.class)
    static class DelistScopeConfiguration { }

    public static class RevokeDuringOutbox implements Trigger {
        private static final ThreadLocal<Runnable> onInsert = new ThreadLocal<>();

        @Override public void fire(Connection connection, Object[] before, Object[] after) {
            Runnable revoke = onInsert.get();
            if (revoke != null) revoke.run();
        }
    }

    private void grantCurrent() {
        delistScopes.setGrants(List.of(new ScopeGrant(ADMINISTRATOR, 11L, RESPONSIBLE, null)));
    }

    private MockHttpServletRequestBuilder administrator(HttpMethod method, String path, String body) {
        return signed(method, path, body, ADMINISTRATOR, true, List.of(ADMIN));
    }

    private MockHttpServletRequestBuilder signed(HttpMethod method, String path, String body,
                                                 long actor, boolean administrator, List<String> operations) {
        long now = Instant.now().getEpochSecond();
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        String bodyHash = AuthzCanonicalHash.bodyHash(bytes);
        byte[] nonceBytes = new byte[32];
        random.nextBytes(nonceBytes);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes);
        String actorId = Long.toString(actor);
        var binding = new RequestBinding("gateway", "listing-master-service", method.name(), path, path,
                List.of(), UUID.randomUUID().toString(), null, null, bodyHash, bodyHash, nonce, now, now + 60);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actorId, 1, 1, administrator, operations,
                null, COLLIDING_IDENTITIES, AuthzContract.ALGORITHM, KEY, null), authority.getPrivate());
        String permissionHash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext(actorId, 1, 0, permissionHash, operations,
                "listing-master-service", binding.requestId(), null, null, bodyHash,
                AuthzCanonicalHash.resolveRequestHash(TOKEN, binding), nonce, now, now + 60, now + 300,
                COLLIDING_IDENTITIES, AuthzContract.ALGORITHM, KEY, null), authority.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(actorId, 1, 0, AuthorizationStatus.ACTIVE,
                permissionHash, now, now + 30, nonce, AuthzContract.ALGORITHM, KEY, null), authority.getPrivate());
        return request(method, path).contentType(MediaType.APPLICATION_JSON).content(bytes)
                .header("Authorization", "Bearer " + TOKEN)
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER, AuthzWireCodec.encodeBinding(binding))
                .header(AuthzTransportHeaders.RESPONSE_HEADER,
                        AuthzWireCodec.encodeResponse(new AuthzResponse(snapshot, context, freshness)));
    }

    private JsonNode accepted(MockHttpServletRequestBuilder request) throws Exception {
        return accepted(request, null);
    }

    private JsonNode accepted(MockHttpServletRequestBuilder request, JsonSchema schema) throws Exception {
        var response = mvc.perform(request).andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(200, response.getStatus(), body);
        var envelope = json.readTree(body);
        assertTrue(envelope.path("success").booleanValue(), body);
        assertEquals("0", envelope.path("code").textValue(), body);
        if (schema != null) assertSchema(schema, envelope);
        assertFalse(AuthzRequestScope.present());
        return envelope.path("data");
    }

    private void rejected(MockHttpServletRequestBuilder request, int status, String code) throws Exception {
        var response = mvc.perform(request).andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(status, response.getStatus(), body);
        var envelope = json.readTree(body);
        assertFalse(envelope.path("success").booleanValue(), body);
        assertEquals(code, envelope.path("code").textValue(), body);
        assertFalse(AuthzRequestScope.present());
    }

    private void assertNothingWritten() {
        assertEquals(5L, value("SELECT version FROM listing_info WHERE id=11"));
        assertEquals("ON_SALE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
        assertEquals(0L, value("SELECT COUNT(*) FROM listing_rag_revision"));
        assertCounts(0);
    }

    private void assertCounts(long expected) {
        for (String table : List.of("listing_status_record", "listing_delist_snapshot",
                "listing_command_receipt", "listing_rag_outbox")) {
            assertEquals(expected, value("SELECT COUNT(*) FROM " + table), table);
        }
    }

    private static Set<String> fields(JsonNode node) {
        var fields = new HashSet<String>();
        node.fieldNames().forEachRemaining(fields::add);
        return fields;
    }

    private static void assertSchema(JsonSchema schema, JsonNode node) {
        var errors = schema.validate(node);
        assertTrue(errors.isEmpty(), errors::toString);
    }

    private static class Contract {
        private static final JsonSchemaFactory FACTORY = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
        private static final String URI = Path.of("..", "docs", "contracts", "listing-delist.schema.json")
                .toAbsolutePath().normalize().toUri().toString();
        private static final JsonSchema INPUT = FACTORY.getSchema(SchemaLocation.of(URI + "#/$defs/DelistInput"));
        private static final JsonSchema PREFLIGHT = FACTORY.getSchema(SchemaLocation.of(URI + "#/$defs/PreflightSuccess"));
        private static final JsonSchema RECEIPT = FACTORY.getSchema(SchemaLocation.of(URI + "#/$defs/ReceiptSuccess"));
    }
}
