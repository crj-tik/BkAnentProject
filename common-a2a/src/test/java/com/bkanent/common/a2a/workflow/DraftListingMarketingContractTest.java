package com.bkanent.common.a2a.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Offline OpenSpec 2.4 examples. Draft schemas validate shape; the in-memory authority below
 * demonstrates policy with synthetic facts. Neither grants nor tests production eligibility.
 */
class DraftListingMarketingContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String BROKER = "fixture-broker";
    private static final String OTHER_BROKER = "fixture-other-broker";
    private static final String FOR_SALE = "FOR_SALE";
    private static final String SHOWCASE = "SHOWCASE";
    private static final String COMPLETED_CASE = "COMPLETED_CASE";
    private static final String CREATE = "MARKETING_DRAFT_CREATE";
    private static final String CONFIRM = "MARKETING_DRAFT_CONFIRM";
    private static final String OBSERVED_AT = "2026-12-03T10:00:00Z";
    private static final String HASH = "1".repeat(64);
    private static final ObjectNode UNAVAILABLE = object().put("status", "UNAVAILABLE");

    // Maven packages the existing OpenSpec documents from the active change or its dated archive.
    private static final WorkflowSchemas SCHEMAS = new WorkflowSchemas(
            WorkflowSchemas.readResource("a2a-workflow.schema.json"),
            WorkflowSchemas.readResource("listing-actions.schema.json"),
            WorkflowSchemas.readResource("marketing-actions.schema.json"));
    private static final List<JsonSchema> CANDIDATE_INPUTS = List.of(
            listing("DraftCandidateSearchInput"), marketing("DraftCandidateSearchInput"));
    private static final List<JsonSchema> CANDIDATE_RESULTS = List.of(
            listing("DraftCandidateSearchResult"), marketing("DraftCandidateSearchResult"));
    private static final JsonSchema SHOWCASE_INPUT = listing("DraftShowcaseReadInput");
    private static final JsonSchema SHOWCASE_RESULT = listing("DraftShowcaseReadResult");
    private static final JsonSchema PLAN_INPUT = marketing("DraftShowcasePlanInput");
    private static final JsonSchema PLAN_RESULT = marketing("DraftShowcasePlanResult");

    @Test
    void bothCandidateContractsFilterRealStatusesWithinCurrentScopeAndUse() {
        FixtureAuthority authority = new FixtureAuthority();
        assertCandidates(authority, query(null, List.of("SOLD"), List.of()), 40, 50);
        assertCandidates(authority, query(null, List.of(), List.of("ON_SALE")), 40, 50);
        assertCandidates(authority, query(null, List.of("ON_SALE", "SOLD"), List.of("OFFLINE")), 20, 30, 40, 50);
        assertCandidates(authority, query(null, List.of("ON_SALE", "SOLD"), List.of("ON_SALE")), 40, 50);
        assertCandidates(authority, query(null, List.of("SOLD"), List.of("SOLD")));
        assertCandidates(authority, object(), 20, 30, 40, 50);
        assertCandidates(authority, query(null, List.of("OFFLINE", "PENDING_REVIEW"), List.of()));
        assertCandidates(authority, query(FOR_SALE, List.of("ON_SALE", "SOLD"), List.of()), 20);
        assertCandidates(authority, query(SHOWCASE, List.of("ON_SALE"), List.of()), 30);
        assertCandidates(authority, query(COMPLETED_CASE, List.of("ON_SALE"), List.of()));
    }

    @Test
    void bothCandidateContractsRejectMalformedFiltersAndExtraFields() {
        for (JsonSchema schema : CANDIDATE_INPUTS) {
            for (String field : List.of("includeStatuses", "excludeStatuses")) {
                ObjectNode invalid = object();
                ArrayNode statuses = invalid.putArray(field);
                rejects(schema, invalid);
                statuses.add("SOLD").add("SOLD");
                rejects(schema, invalid);
                statuses.removeAll().add("TRADE_SUCCESS");
                rejects(schema, invalid);
            }
            rejects(schema, object().put("pageSize", 0));
            rejects(schema, object().put("pageSize", 51));
            rejects(schema, object().put("cursor", "https://fixture.invalid/next"));
            for (String field : List.of("actorId", "storeId", "allStores", "authorizationRef")) {
                rejects(schema, object().put(field, "caller_claim"));
            }
        }
        ObjectNode sold = new FixtureAuthority().search(BROKER, query(COMPLETED_CASE, List.of(), List.of()));
        for (JsonSchema schema : CANDIDATE_RESULTS) {
            accepts(schema, sold);
            rejects(schema, sold.deepCopy().put("total", 3));
            ObjectNode badItem = sold.deepCopy();
            ((ObjectNode) badItem.at("/items/0")).put("marketingUse", FOR_SALE);
            rejects(schema, badItem); // SOLD cannot be returned as FOR_SALE.
            ((ObjectNode) badItem.at("/items/0")).put("marketingUse", COMPLETED_CASE).remove("basisRef");
            rejects(schema, badItem);
        }
    }

    @Test
    void filtersPrecedePaginationAndCursorIsBoundToSubjectAndRechecked() {
        FixtureAuthority authority = new FixtureAuthority();
        ObjectNode query = query(null, List.of("ON_SALE", "SOLD"), List.of("ON_SALE")).put("pageSize", 1);
        ObjectNode first = candidatePage(authority, query, 40);
        assertTrue(first.hasNonNull("nextCursor"));
        ObjectNode next = query.deepCopy().put("cursor", first.get("nextCursor").textValue());
        assertFalse(candidatePage(authority, next, 50).has("nextCursor"));

        assertThrows(IllegalArgumentException.class, () -> authority.search(OTHER_BROKER, next));
        assertThrows(IllegalArgumentException.class, () -> authority.search(BROKER, next.deepCopy().put("marketingUse", FOR_SALE)));
        authority.revokeScope(BROKER, 50);
        assertEquals(emptyPage(), candidatePage(authority, next));
        assertCandidates(authority, query(SHOWCASE, List.of(), List.of()).put("pageSize", 1), 30);
    }

    @ParameterizedTest
    @ValueSource(strings = {SHOWCASE, COMPLETED_CASE})
    void showcaseReadAndMarketingPlanValidateByDraftRefs(String use) {
        FixtureAuthority authority = new FixtureAuthority();
        int id = SHOWCASE.equals(use) ? 30 : 40;
        ObjectNode create = showcaseRequest(id, use, CREATE);
        ObjectNode confirm = showcaseRequest(id, use, CONFIRM);
        accepts(SHOWCASE_INPUT, create);
        accepts(SHOWCASE_INPUT, confirm);
        ObjectNode read = authority.readShowcase(BROKER, create);
        accepts(SHOWCASE_RESULT, read);
        assertEquals("AVAILABLE", read.path("status").textValue());
        assertEquals(SHOWCASE.equals(use) ? "ON_SALE" : "SOLD", read.at("/source/listingStatus").textValue());
        assertEquals(use, read.at("/source/marketingUse").textValue());
        assertEquals(read, authority.readShowcase(BROKER, confirm));

        ObjectNode plan = object().put("marketingUse", use);
        plan.set("listingRef", listingRef(id));
        plan.set("materials", read.get("materials").deepCopy());
        accepts(PLAN_INPUT, plan); // New draft.
        plan.set("previousRevision", revision(1));
        accepts(PLAN_INPUT, plan); // Same-task continuation shape; task ownership is not schema validation.

        ObjectNode approved = object().put("rightsReviewRef", "rights-2").put("privacyReviewRef", "privacy-2")
                .put("approvedAt", OBSERVED_AT).put("allowListingBooking", false);
        approved.set("revision", revision(2));
        approved.set("source", read.get("source"));
        approved.set("materials", read.get("materials"));
        accepts(PLAN_RESULT, approved);
        rejects(PLAN_RESULT, approved.deepCopy().put("allowListingBooking", true));
        rejects(PLAN_RESULT, approved.deepCopy().put("address", "private fixture address"));
        rejects(PLAN_RESULT, approved.deepCopy().put("certificateNo", "fixture certificate"));
        for (String field : List.of("rightsReviewRef", "privacyReviewRef")) {
            ObjectNode missingReview = approved.deepCopy();
            missingReview.remove(field);
            rejects(PLAN_RESULT, missingReview);
        }

        rejects(SHOWCASE_INPUT, create.deepCopy().put("tradeDecision", "caller_claim"));
        rejects(SHOWCASE_INPUT, create.deepCopy().put("authorizationRef", "caller_claim"));
        rejects(SHOWCASE_INPUT, create.deepCopy().put("marketingUse", FOR_SALE));
        rejects(SHOWCASE_RESULT, read.deepCopy().put("allowListingBooking", true));
        rejects(PLAN_INPUT, plan.deepCopy().put("approved", true));
        for (String field : List.of("rawText", "originalPhotoUrl", "transferProofRef")) {
            ObjectNode original = plan.deepCopy();
            ((ObjectNode) original.at("/materials/0")).put(field, "not_a_projection");
            rejects(PLAN_INPUT, original);
        }
    }

    @Test
    void currentAuthorityRejectsForgedSoldAndRevokedProofWithoutLeakingDetails() {
        FixtureAuthority authority = new FixtureAuthority();
        // Status only, outside scope, ordinary offline, signing approved but not complete, and missing.
        for (int id : List.of(10, 11, 12, 30, 999)) {
            ObjectNode request = showcaseRequest(id, COMPLETED_CASE, CONFIRM);
            accepts(SHOWCASE_INPUT, request);
            assertEquals(UNAVAILABLE, authority.readShowcase(BROKER, request), "listing " + id);
        }
        assertEquals(UNAVAILABLE, authority.readShowcase(BROKER, showcaseRequest(40, SHOWCASE, CONFIRM)));

        ObjectNode confirm = showcaseRequest(40, COMPLETED_CASE, CONFIRM);
        ObjectNode previouslyAvailable = authority.readShowcase(BROKER, showcaseRequest(40, COMPLETED_CASE, CREATE));
        assertEquals("AVAILABLE", previouslyAvailable.path("status").textValue());
        authority.revokeSuccess(40);
        accepts(SHOWCASE_RESULT, previouslyAvailable); // An old valid payload is not current proof.
        assertEquals(UNAVAILABLE, authority.readShowcase(BROKER, confirm));
        assertCandidates(authority, query(COMPLETED_CASE, List.of("SOLD"), List.of()), 50);
        accepts(SHOWCASE_RESULT, UNAVAILABLE);
        ObjectNode leaky = UNAVAILABLE.deepCopy();
        leaky.set("source", previouslyAvailable.get("source"));
        rejects(SHOWCASE_RESULT, leaky);
        rejects(SHOWCASE_RESULT, UNAVAILABLE.deepCopy().put("reason", "revoked proof"));

        authority.sourceReachable = false;
        // Authority outage is a technical failure, not an ordinary unavailable result or an empty page.
        assertThrows(FixtureSourceUnavailable.class, () -> authority.readShowcase(BROKER, confirm));
        assertThrows(FixtureSourceUnavailable.class, () -> authority.search(BROKER, object()));
    }

    @Test
    void authorizedProjectionsAreRecheckedApartFromTradeProof() {
        FixtureAuthority authority = new FixtureAuthority();
        ObjectNode read = showcaseRequest(40, COMPLETED_CASE, CONFIRM);
        ObjectNode selected = authority.readShowcase(BROKER, read);
        assertEquals("AVAILABLE", selected.path("status").textValue());
        authority.revokeProjectionRights(40);
        accepts(SHOWCASE_RESULT, selected); // Prior projection references still have a valid shape.
        assertEquals(UNAVAILABLE, authority.readShowcase(BROKER, read));
        assertCandidates(authority, query(COMPLETED_CASE, List.of("SOLD"), List.of()), 50);
    }

    @Test
    void showcaseAndCompletedCaseAreNotNewRecommendationBookingOrShowingEligibility() {
        FixtureAuthority authority = new FixtureAuthority();
        assertEquals(Set.of(SalesAction.RECOMMEND, SalesAction.BOOK, SalesAction.SHOW), authority.newSalesActions(BROKER, 20));
        for (int id : List.of(30, 40)) {
            assertTrue(authority.newSalesActions(BROKER, id).isEmpty(), "no new sales actions for listing " + id);
        }
        assertTrue(authority.newSalesActions(OTHER_BROKER, 20).isEmpty());
    }

    @Test
    void versionOneKeepsExactOnSaleYuanAndDoesNotCarryShowcasePayloads() {
        JsonNode examples = WorkflowSchemas.readResource("examples/draft-workflow.json");
        ObjectNode response = (ObjectNode) examples.at("/listingResult").deepCopy();
        ObjectNode snapshot = (ObjectNode) response.at("/payload/snapshot");
        JsonSchema v1Result = listing("SnapshotReadResult");
        accepts(v1Result, response.get("payload"));
        assertTrue(snapshot.get("askingPriceYuan").isTextual());
        assertEquals(310000025L, new BigDecimal(snapshot.get("askingPriceYuan").textValue()).movePointRight(2).longValueExact());
        snapshot.put("askingPriceYuan", "3100000.251");
        rejects(v1Result, response.get("payload"));
        snapshot.put("askingPriceYuan", new BigDecimal("3100000.25"));
        rejects(v1Result, response.get("payload"));
        snapshot.put("askingPriceYuan", "3100000.25").put("listingStatus", "SOLD");
        rejects(v1Result, response.get("payload"));

        ObjectNode marketingSnapshot = (ObjectNode) examples.at("/draftWait/payload/view/draft/listingSnapshot").deepCopy();
        JsonSchema v1MarketingSnapshot = marketing("ListingSnapshot");
        accepts(v1MarketingSnapshot, marketingSnapshot);
        rejects(v1MarketingSnapshot, marketingSnapshot.put("status", "SOLD"));

        FixtureAuthority authority = new FixtureAuthority();
        ObjectNode input = showcaseRequest(40, COMPLETED_CASE, CREATE);
        ObjectNode result = authority.readShowcase(BROKER, input);
        accepts(SHOWCASE_INPUT, input);
        accepts(SHOWCASE_RESULT, result);
        rejects(listing("SnapshotReadRequest"), input);
        rejects(v1Result, result);
        rejects(SCHEMAS.compile(WorkflowSchemas.LISTING), result);
        WorkflowContractRegistry registry = new WorkflowContractRegistry();
        response.set("payload", result);
        assertThrows(IllegalArgumentException.class,
                () -> registry.validateResponse("listing-agent", "listing.snapshot.read", "1.0", response));
    }

    private static void assertCandidates(FixtureAuthority authority, ObjectNode query, int... expectedIds) {
        assertFalse(candidatePage(authority, query, expectedIds).has("nextCursor"));
    }

    private static ObjectNode candidatePage(FixtureAuthority authority, ObjectNode query, int... expectedIds) {
        CANDIDATE_INPUTS.forEach(schema -> accepts(schema, query));
        ObjectNode page = authority.search(BROKER, query);
        CANDIDATE_RESULTS.forEach(schema -> accepts(schema, page));
        List<Integer> actualIds = new ArrayList<>();
        page.get("items").forEach(item -> actualIds.add(item.at("/listingRef/sourceId").asInt()));
        assertEquals(Arrays.stream(expectedIds).boxed().toList(), actualIds, query.toString());
        return page;
    }

    private static ObjectNode query(String use, List<String> include, List<String> exclude) {
        ObjectNode query = object();
        if (use != null) query.put("marketingUse", use);
        if (!include.isEmpty()) include.forEach(query.putArray("includeStatuses")::add);
        if (!exclude.isEmpty()) exclude.forEach(query.putArray("excludeStatuses")::add);
        return query;
    }

    private static ObjectNode showcaseRequest(int id, String use, String purpose) {
        ObjectNode request = object().put("marketingUse", use).put("purpose", purpose);
        request.set("listingRef", listingRef(id));
        return request;
    }

    private static ObjectNode emptyPage() {
        ObjectNode page = object();
        page.putArray("items");
        return page;
    }

    private static ObjectNode object() {
        return JSON.createObjectNode();
    }

    private static ObjectNode listingRef(int id) {
        return object().put("sourceSystem", "legacy-local").put("sourceId", Integer.toString(id));
    }

    private static ObjectNode revision(int number) {
        return object().put("contentId", "fixture-draft").put("revision", number).put("contentHash", HASH);
    }

    private static JsonSchema listing(String definition) {
        return SCHEMAS.compile(WorkflowSchemas.LISTING + "#/$defs/" + definition);
    }

    private static JsonSchema marketing(String definition) {
        return SCHEMAS.compile(WorkflowSchemas.MARKETING + "#/$defs/" + definition);
    }

    private static void accepts(JsonSchema schema, JsonNode payload) {
        var errors = schema.validate(payload);
        assertTrue(errors.isEmpty(), () -> payload + ": " + errors);
    }

    private static void rejects(JsonSchema schema, JsonNode payload) {
        assertFalse(schema.validate(payload).isEmpty(), () -> "Unexpectedly accepted " + payload);
    }

    private enum TradeEvidence { NONE, SIGNING_PENDING, SIGNING_APPROVED, SUCCESS_CONFIRMED, SUCCESS_REVOKED }

    private enum SalesAction { RECOMMEND, BOOK, SHOW }

    private record ListingFact(int id, String status, TradeEvidence tradeEvidence) {
        String eligibleUse() {
            return switch (tradeEvidence) {
                case SIGNING_APPROVED -> SHOWCASE;
                case SUCCESS_CONFIRMED -> COMPLETED_CASE;
                case NONE, SIGNING_PENDING -> "ON_SALE".equals(status) ? FOR_SALE : null;
                case SUCCESS_REVOKED -> null;
            };
        }

        ObjectNode candidate() {
            ObjectNode candidate = object().put("listingStatus", status).put("marketingUse", eligibleUse())
                    .put("listingVersion", "fixture-v1").put("observedAt", OBSERVED_AT)
                    .put("basisRef", tradeEvidence.name() + "_" + id);
            candidate.set("listingRef", listingRef(id));
            return candidate;
        }
    }

    private record Cursor(String actor, ObjectNode conditions, int afterId) { }

    private static final class FixtureSourceUnavailable extends RuntimeException { }

    /** Mutable synthetic source and scope, kept separate from every request and response. */
    private static final class FixtureAuthority {
        private final List<ListingFact> facts = new ArrayList<>(List.of(
                new ListingFact(50, "SOLD", TradeEvidence.SUCCESS_CONFIRMED),
                new ListingFact(10, "SOLD", TradeEvidence.NONE),
                new ListingFact(11, "SOLD", TradeEvidence.SUCCESS_CONFIRMED),
                new ListingFact(12, "OFFLINE", TradeEvidence.NONE),
                new ListingFact(13, "PENDING_REVIEW", TradeEvidence.NONE),
                new ListingFact(20, "ON_SALE", TradeEvidence.SIGNING_PENDING),
                new ListingFact(30, "ON_SALE", TradeEvidence.SIGNING_APPROVED),
                new ListingFact(40, "SOLD", TradeEvidence.SUCCESS_CONFIRMED)));
        private final Map<String, Set<Integer>> scopes = Map.of(
                BROKER, new HashSet<>(Set.of(10, 12, 13, 20, 30, 40, 50)), OTHER_BROKER, Set.of(11));
        private final Set<Integer> authorizedProjections = new HashSet<>(Set.of(11, 30, 40, 50));
        private final Map<String, Cursor> cursors = new HashMap<>();
        private boolean sourceReachable = true;

        ObjectNode search(String actor, ObjectNode query) {
            requireSource();
            ObjectNode conditions = query.deepCopy();
            JsonNode token = conditions.remove("cursor");
            Cursor cursor = token == null ? new Cursor(actor, conditions, 0) : cursors.get(token.textValue());
            if (cursor == null || !actor.equals(cursor.actor()) || !conditions.equals(cursor.conditions())) {
                throw new IllegalArgumentException("Cursor does not match fixture subject and conditions");
            }

            int pageSize = conditions.path("pageSize").asInt(20);
            List<ListingFact> hits = facts.stream()
                    .filter(fact -> inScope(actor, fact.id()))
                    .filter(this::hasCandidateUse)
                    .filter(fact -> !conditions.has("marketingUse") || conditions.get("marketingUse").asText().equals(fact.eligibleUse()))
                    .filter(fact -> !conditions.has("includeStatuses") || hasStatus(conditions.get("includeStatuses"), fact.status()))
                    .filter(fact -> !hasStatus(conditions.path("excludeStatuses"), fact.status()))
                    .filter(fact -> fact.id() > cursor.afterId())
                    .sorted(Comparator.comparingInt(ListingFact::id)) // Stable fixture order, not a production sort promise.
                    .limit(pageSize + 1L)
                    .toList();
            ObjectNode result = object();
            ArrayNode items = result.putArray("items");
            hits.stream().limit(pageSize).forEach(fact -> items.add(fact.candidate()));
            if (hits.size() > pageSize) {
                String next = "fixture_cursor_" + (cursors.size() + 1);
                cursors.put(next, new Cursor(actor, conditions, hits.get(pageSize - 1).id()));
                result.put("nextCursor", next);
            }
            return result;
        }

        ObjectNode readShowcase(String actor, ObjectNode request) {
            requireSource();
            ListingFact fact = currentFact(actor, request.at("/listingRef/sourceId").asInt());
            if (fact == null || !authorizedProjections.contains(fact.id())
                    || !request.path("marketingUse").asText().equals(fact.eligibleUse())) {
                return UNAVAILABLE.deepCopy();
            }
            ObjectNode result = object().put("status", "AVAILABLE");
            result.set("source", fact.candidate());
            result.putArray("materials")
                    .add(material("TEXT", "fixture_text_" + fact.id()))
                    .add(material("PHOTO", "fixture_photo_" + fact.id()));
            return result;
        }

        Set<SalesAction> newSalesActions(String actor, int id) {
            requireSource();
            ListingFact fact = currentFact(actor, id);
            return fact != null && FOR_SALE.equals(fact.eligibleUse()) ? Set.of(SalesAction.values()) : Set.of();
        }

        void revokeScope(String actor, int id) {
            scopes.get(actor).remove(id);
        }

        void revokeSuccess(int id) {
            facts.replaceAll(fact -> fact.id() == id
                    ? new ListingFact(id, fact.status(), TradeEvidence.SUCCESS_REVOKED) : fact);
        }

        void revokeProjectionRights(int id) {
            authorizedProjections.remove(id);
        }

        private boolean hasCandidateUse(ListingFact fact) {
            String use = fact.eligibleUse();
            return use != null && (FOR_SALE.equals(use) || authorizedProjections.contains(fact.id()));
        }

        private ListingFact currentFact(String actor, int id) {
            return inScope(actor, id) ? facts.stream().filter(fact -> fact.id() == id).findFirst().orElse(null) : null;
        }

        private boolean inScope(String actor, int id) {
            return scopes.getOrDefault(actor, Set.of()).contains(id);
        }

        private void requireSource() {
            if (!sourceReachable) throw new FixtureSourceUnavailable();
        }

        private static boolean hasStatus(JsonNode statuses, String value) {
            for (JsonNode status : statuses) {
                if (value.equals(status.asText())) return true;
            }
            return false;
        }

        private static ObjectNode material(String kind, String ref) {
            return object().put("kind", kind).put("projectionRef", ref).put("version", 1).put("contentHash", HASH);
        }
    }
}
