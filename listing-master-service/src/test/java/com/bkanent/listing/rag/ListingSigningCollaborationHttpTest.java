package com.bkanent.listing.rag;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.authorization.ListingSigningBrokerPairClient;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.controller.ListingSigningCollaborationController;
import com.bkanent.listing.service.ListingSigningCollaborationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ListingSigningCollaborationHttpTest extends ListingRegistrationHttpFixture {
    private static final String PATH = "/listings/11/signing/collaborations";
    private static final List<String> INVITE = List.of(SigningBrokerPair.INVITE);
    private static final List<String> RECEIVE = List.of(SigningBrokerPair.RECEIVE);
    private final ListingSigningBrokerPairClient pair = mock(ListingSigningBrokerPairClient.class);
    private MockMvc http;

    @BeforeEach
    void setupCollaboration() throws Exception {
        insert(11);
        insert(12);
        apply("20261209_listing_primary_signing");
        apply("20261210_listing_signing_collaboration");
        http = endpoint(true);
        when(pair.check(any())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            var request = call.<SigningBrokerPair.Request>getArgument(0);
            long now = Instant.now().getEpochSecond();
            long actor = AuthzRequestScope.actorId();
            if ((request.sellerSide() ? actor == 123 && request.otherUserId() == 456
                    : actor == 456 && request.otherUserId() == 123)) {
                return new SigningBrokerPair.Receipt(101L, 41L, 42L, now + 20, "unused", "unused");
            }
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        });
    }

    @Test
    void exactInviteeAndSellerReadTheSameMinimalRecordWithoutSigningOrChangingTheSeller() throws Exception {
        var created = accepted(http.perform(invite("first", 456, 5)).andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertKeys(created, "collaborationId", "listingId", "listingVersion", "collaborationVersion", "createdAt", "expiresAt", "status");
        var path = PATH + "/" + created.path("collaborationId").asText();
        assertEquals("AWAITING_CONFIRMATIONS", created.path("status").asText());
        assertEquals(1, created.path("collaborationVersion").asInt());
        assertEquals(created, accepted(http.perform(invite("first", 456, 5)).andReturn()));
        assertEquals(created, accepted(http.perform(read(path, 123, 41, 101, INVITE, false)).andReturn()));
        assertEquals(created, accepted(http.perform(read(path, 456, 42, 101, RECEIVE, false)).andReturn()));
        http.perform(read(path, 457, 43, 101, RECEIVE, true)).andExpect(status().isForbidden());
        http.perform(read(path, 456, 42, 102, RECEIVE, false)).andExpect(status().isForbidden());
        http.perform(read(path, 456, 42, 101, List.of(), false)).andExpect(status().isForbidden());
        http.perform(read(path.replace("/11/", "/12/"), 456, 42, 101, RECEIVE, false)).andExpect(status().isForbidden());
        verify(pair, times(4)).check(any());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_collaboration"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_primary_hold"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_registration"));
        assertEquals(901, value("SELECT owner_customer_id FROM listing_info WHERE id=11"));
    }

    @Test
    void wrongStaffDisabledFeatureAndOtherCompanyDoNotCreateRows() throws Exception {
        endpoint(false).perform(invite("disabled", 456, 5)).andExpect(status().isForbidden());
        http.perform(invite("self", 123, 5)).andExpect(status().isForbidden());
        http.perform(signedAs(body("not-owner", 456, 5), INVITE, ids(77, 101), PATH, true,
                "778", HttpMethod.POST)).andExpect(status().isForbidden());
        verifyNoInteractions(pair);
        http.perform(invite("cross-company", 457, 5)).andExpect(status().isForbidden());
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_collaboration"));
    }

    @Test
    void oldVersionExpiredInvitationAndReassignedListingCannotBeReused() throws Exception {
        var created = accepted(http.perform(invite("first", 456, 5)).andReturn());
        var path = PATH + "/" + created.path("collaborationId").asText();
        jdbc.update("UPDATE listing_info SET version=6 WHERE id=11");
        http.perform(read(path, 456, 42, 101, RECEIVE, false)).andExpect(status().isConflict());
        http.perform(invite("first", 456, 5)).andExpect(status().isConflict());
        http.perform(invite("first", 456, 6)).andExpect(status().isConflict());
        jdbc.update("UPDATE listing_info SET owner_user_id=777 WHERE id=11");
        http.perform(invite("reassigned", 456, 6)).andExpect(status().isForbidden());
        jdbc.update("UPDATE listing_signing_collaboration SET created_ms=1, expires_ms=2");
        http.perform(read(path, 456, 42, 101, RECEIVE, false)).andExpect(status().isUnauthorized());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_collaboration"));
    }

    @Test
    void concurrentSameRequestHasOneRecordAndAChangeDuringAuthorityLookupCannotWrite() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            var left = pool.submit(() -> accepted(http.perform(invite("parallel", 456, 5)).andReturn()));
            var right = pool.submit(() -> accepted(http.perform(invite("parallel", 456, 5)).andReturn()));
            assertEquals(left.get(15, TimeUnit.SECONDS), right.get(15, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        doAnswer(call -> {
            jdbc.update("UPDATE listing_info SET version=6 WHERE id=11");
            return new SigningBrokerPair.Receipt(101L, 41L, 42L, Instant.now().getEpochSecond() + 20, "unused", "unused");
        }).when(pair).check(any());
        http.perform(invite("during-lookup", 456, 5)).andExpect(status().isConflict());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_collaboration"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_primary_hold"));
    }

    private MockMvc endpoint(boolean enabled) {
        var props = new ListingAuthorizationProperties();
        props.setEnabled(true);
        props.setAuthorityPublicKeys(Map.of(KEY_ID, ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        return MockMvcBuilders.standaloneSetup(new ListingSigningCollaborationController(
                new ListingSigningCollaborationService(jdbc, tx.getTransactionManager(), pair, enabled)))
                .setControllerAdvice(new AuthzRestExceptionHandler())
                .addFilters(new ListingAuthorizationIngressFilter(props)).build();
    }

    private void apply(String file) throws Exception {
        Path migration = Path.of("sql/migrations/" + file + ".sql");
        if (!Files.isRegularFile(migration)) migration = Path.of("..").resolve(migration);
        String ddl = Files.readString(migration);
        new ResourceDatabasePopulator(new ByteArrayResource(ddl.getBytes(StandardCharsets.UTF_8))).execute(jdbc.getDataSource());
    }

    private MockHttpServletRequestBuilder invite(String requestId, long buyer, int version) {
        return signedAs(body(requestId, buyer, version), INVITE, ids(41, 101), PATH, false, "123", HttpMethod.POST);
    }

    private MockHttpServletRequestBuilder read(String path, long user, long broker, long company, List<String> ops, boolean admin) {
        return signedAs(new byte[0], ops, ids(broker, company), path, admin, Long.toString(user), HttpMethod.GET);
    }

    private static Map<String, Long> ids(long broker, long company) {
        return Map.of("BROKER", broker, "COMPANY", company, "STORE", 8L);
    }

    private static byte[] body(String requestId, long buyer, int version) {
        return ("{\"requestId\":\"" + requestId + "\",\"buyerUserId\":" + buyer
                + ",\"expectedListingVersion\":" + version + "}").getBytes(StandardCharsets.UTF_8);
    }
}
