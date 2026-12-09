package com.bkanent.listing.rag;

import com.bkanent.listing.config.ListingApplicationReviewScopeProperties.ScopeGrant;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** No seeded listing facts: all business writes go through signed management HTTP on the same database. */
public final class LocalListingMarketingJourney extends ListingRegistrationHttpFixture {
    private static final String OWNER = "42";
    private static final Map<String, Long> IDENTITIES = Map.of("BROKER", 41L, "STORE", 8L);
    private final long id;

    public LocalListingMarketingJourney() throws Exception {
        setUp();
        createApplications();
        registrationSetup();
        byte[] body = json.writeValueAsBytes(request("journey-register", null));
        var registered = ownerRequest(HttpMethod.POST, "/listings", List.of(CREATE, "customer.read"), body);
        id = registered.path("id").asLong();
        assertTrue(id > 0);
        assertEquals("PENDING_REVIEW", registered.path("status").asText());
        assertEquals(0L, registered.path("version").asLong());
        assertEquals(registered, ownerRequest(HttpMethod.POST, "/listings", List.of(CREATE, "customer.read"), body));
        assertTrue(domain.searchOnSalePage(null).rows().isEmpty());

        String path = "/listings/" + id + "/listing-applications";
        var application = ownerRequest(HttpMethod.POST, path, List.of(OWN, READ, "customer.read"), json.writeValueAsBytes(
                Map.of("requestId", "journey-submit", "expectedVersion", 0)));
        assertEquals("PENDING", application.path("status").asText());
        assertTrue(domain.searchOnSalePage(null).rows().isEmpty());
        reviewScopes.setGrants(List.of(new ScopeGrant(123L, id, Long.parseLong(OWNER), null)));
        var approved = accepted(registrationMvc.perform(signed(json.writeValueAsBytes(
                Map.of("requestId", "journey-approve", "expectedSubmittedVersion", 0, "decision", "APPROVE")),
                List.of("listing.application.review"), Map.of(), path + "/" + application.path("applicationId").asText() + "/review", true))
                .andReturn());
        assertEquals("APPROVED", approved.path("applicationStatus").asText());
        assertEquals("ON_SALE", approved.path("listingStatus").asText());
        assertEquals(id, domain.searchOnSalePage(null).rows().get(0).getId());
    }

    public void reprice() throws Exception {
        var corrected = ownerRequest(HttpMethod.PUT, "/listings/" + id, List.of("listing.update.own", READ),
                json.writeValueAsBytes(Map.of("expectedVersion", 1, "askingPriceYuan", new BigDecimal("3302500.23"))));
        assertEquals(2L, corrected.path("version").asLong());
        assertEquals("ON_SALE", corrected.path("status").asText());
    }

    public JsonNode candidates() throws Exception {
        return ownerRequest(HttpMethod.POST, "/listings/business/v1/marketing-candidates", List.of(READ),
                json.writeValueAsBytes(Map.of("marketingUse", "FOR_SALE", "includeStatuses", List.of("ON_SALE"))));
    }

    public void delistThroughHttp() throws Exception {
        var result = ownerRequest(HttpMethod.POST, "/listings/" + id + "/delist", List.of(OWN),
                json.writeValueAsBytes(Map.of("requestId", "journey-delist", "expectedVersion", 2, "reason", "owner request")));
        assertEquals(id, result.path("listingId").asLong());
        assertEquals("OFFLINE", result.path("status").asText());
        assertEquals(3L, result.path("resultingVersion").asLong());
    }

    private JsonNode ownerRequest(HttpMethod method, String path, List<String> operations, byte[] body) throws Exception {
        return accepted(registrationMvc.perform(signedAs(body, operations, IDENTITIES, path, false, OWNER, method)).andReturn());
    }

    public long id() { return id; }

    public JdbcTemplate database() { return jdbc; }

    public com.fasterxml.jackson.databind.node.ObjectNode evidence() {
        var data = json.createObjectNode().put("listingId", id);
        data.set("prices", json.valueToTree(jdbc.queryForList("""
                SELECT new_price_yuan FROM listing_price_record WHERE listing_id=? ORDER BY id
                """, BigDecimal.class, id).stream().map(BigDecimal::toPlainString).toList()));
        data.set("statuses", json.valueToTree(jdbc.queryForList("""
                SELECT to_status FROM listing_status_record WHERE listing_id=? ORDER BY id
                """, String.class, id)));
        data.put("approvedApplications", value("SELECT COUNT(*) FROM listing_application_review WHERE decision='APPROVE'"));
        data.put("corrections", value("SELECT COUNT(*) FROM listing_correction_record"));
        data.put("indexEvents", value("SELECT COUNT(*) FROM listing_rag_outbox"));
        return data;
    }
}
