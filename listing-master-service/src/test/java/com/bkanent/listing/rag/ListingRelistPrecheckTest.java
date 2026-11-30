package com.bkanent.listing.rag;

import com.bkanent.common.authz.AuthzRestExceptionHandler;
import com.bkanent.listing.controller.ListingRagExceptionHandler;
import com.bkanent.listing.controller.ListingRelistController;
import com.bkanent.listing.model.ListingDelistRequest;
import com.fasterxml.jackson.databind.JsonNode;
import org.h2.api.Trigger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Contract tests at the real HTTP serialization boundary, using the same committed H2 delist as the command tests. */
class ListingRelistPrecheckTest extends ListingDelistH2Fixture {
    private static final String READ = "listing.read";
    private static final String URL = "/listings/{id}/relist/precheck";
    private MockMvc mvc;

    @BeforeEach void setUpMvc() {
        mvc = MockMvcBuilders.standaloneSetup(new ListingRelistController(service))
                .setControllerAdvice(new ListingRagExceptionHandler(), new AuthzRestExceptionHandler()).build();
    }

    @Test void repeatedPreviewOfRealDelistIsUnchangedAndCannotWrite() throws Exception {
        long record = delist(); // fixture has only the legacy 320.25 万 price
        for (String table : List.of("listing_info", "listing_status_record", "listing_delist_snapshot",
                "listing_command_receipt", "listing_rag_revision", "listing_rag_outbox")) {
            jdbc.execute("CREATE TRIGGER forbid_" + table + " BEFORE INSERT, UPDATE, DELETE ON " + table
                    + " CALL '" + RejectWrite.class.getName() + "'");
        }
        try (var ignored = scope(false, READ)) {
            var unchanged = sample("UNCHANGED");
            assertEquals("OFFLINE", unchanged.get("listingStatus").textValue());
            assertEquals("6", unchanged.get("listingVersion").textValue());
            assertEquals(Long.toString(record), unchanged.get("delistRecordId").textValue());
            assertEquals("5", unchanged.get("snapshotVersion").textValue());
            assertTrue(unchanged.get("differences").isEmpty());
            assertTrue(unchanged.get("issues").isEmpty());
            assertEquals(unchanged, preview("UNCHANGED"));
        }
    }

    public static class RejectWrite implements Trigger {
        @Override public void fire(Connection conn, Object[] oldRow, Object[] newRow) throws SQLException {
            throw new SQLException("Precheck attempted to write");
        }
    }

    @Test void comparesQuantitiesByValueAndRecomputesAllBasicDiffsAgainstSameCycleAfterDraftEdit() throws Exception {
        long record = delist();
        // Fixed-scale columns normally erase input-format differences before Java sees them. Force distinct JDBC scales.
        jdbc.execute("ALTER TABLE listing_info ALTER COLUMN area DECIMAL(12,4)");
        jdbc.execute("ALTER TABLE listing_info ALTER COLUMN asking_price_yuan DECIMAL(18,4)");
        jdbc.update("UPDATE listing_info SET asking_price_yuan=3202500.0000,total_price=1,version=7 WHERE id=11");
        try (var ignored = scope(false, READ)) {
            var same = preview("UNCHANGED"); // current yuan wins over stale legacy price; snapshot was captured from 万
            assertTrue(same.get("differences").isEmpty());
            assertEquals("7", same.get("listingVersion").textValue());
            jdbc.update("""
                    UPDATE listing_info SET title='new title',address='new address',layout='3BR',area=89.51,
                      asking_price_yuan=3100022.22,version=8 WHERE id=11
                    """);
            var changed = sample("BASIC_FACTS_CHANGED");
            assertEquals("8", changed.get("listingVersion").textValue());
            assertEquals(Long.toString(record), changed.get("delistRecordId").textValue());
            assertEquals("5", changed.get("snapshotVersion").textValue());
            assertTrue(changed.get("issues").isEmpty());
            var diffs = byField(changed.get("differences"));
            assertEquals(Set.of("title", "address", "layout", "areaSquareMetres", "askingPriceYuan"), diffs.keySet());
            assertDiff(diffs.get("title"), "original title", "new title");
            assertDiff(diffs.get("address"), "original address", "new address");
            assertDiff(diffs.get("layout"), "2BR", "3BR");
            assertNumericDiff(diffs.get("areaSquareMetres"), "88.50", "89.51");
            assertNumericDiff(diffs.get("askingPriceYuan"), "3202500.00", "3100022.22");
            jdbc.update("UPDATE listing_info SET asking_price_yuan=NULL,total_price=310.12,version=9 WHERE id=11");
            var legacy = byField(preview("BASIC_FACTS_CHANGED").get("differences"));
            assertNumericDiff(legacy.get("askingPriceYuan"), "3202500", "3101200");
        }
    }

    @Test void rechecksChangedOrRemovedOwnerAndKeepsConcurrentBasicDiffsAndIssues() throws Exception {
        delist();
        try (var ignored = scope(false, READ)) {
            assertEquals("6", preview("UNCHANGED").get("listingVersion").textValue());
            jdbc.update("UPDATE listing_info SET owner_customer_id=9007199254740993,version=7 WHERE id=11");
            var ownerOnly = preview("OWNER_ADJUSTMENT_REQUIRED");
            assertEquals(Set.of("ownerCustomerId"), byField(ownerOnly.get("differences")).keySet());
            jdbc.update("UPDATE listing_info SET title='edited',version=8 WHERE id=11");
            var changed = sample("OWNER_ADJUSTMENT_REQUIRED");
            assertEquals("8", changed.get("listingVersion").textValue());
            var diffs = byField(changed.get("differences"));
            assertEquals(Set.of("ownerCustomerId", "title"), diffs.keySet());
            assertDiff(diffs.get("ownerCustomerId"), "901", "9007199254740993");
            assertDiff(diffs.get("title"), "original title", "edited");
            assertEquals(Map.of("ownerCustomerId", "REBIND_NOT_VERIFIED"), issueCodes(changed));

            jdbc.update("UPDATE listing_info SET owner_customer_id=NULL,area=0,version=9 WHERE id=11");
            var removed = preview("OWNER_ADJUSTMENT_REQUIRED");
            diffs = byField(removed.get("differences"));
            assertEquals(Set.of("ownerCustomerId", "title", "areaSquareMetres"), diffs.keySet());
            assertDiff(diffs.get("ownerCustomerId"), "901", null);
            assertDiff(diffs.get("title"), "original title", "edited");
            assertNumericDiff(diffs.get("areaSquareMetres"), "88.50", "0");
            assertEquals(Map.of("ownerCustomerId", "MISSING", "areaSquareMetres", "INVALID"), issueCodes(removed));
        }
    }

    @Test void missingBlankOrNonpositiveCurrentFactsAreNotAValidBasicChange() throws Exception {
        delist();
        jdbc.update("""
                UPDATE listing_info SET title=NULL,address='  ',area=-1,asking_price_yuan=0,version=7 WHERE id=11
                """);
        try (var ignored = scope(false, READ)) {
            var invalid = sample("CURRENT_FACTS_INVALID");
            assertEquals(Map.of("title", "MISSING", "address", "INVALID", "areaSquareMetres", "INVALID",
                    "askingPriceYuan", "INVALID"), issueCodes(invalid)); // the positive legacy price cannot mask an explicit zero
            assertDiff(byField(invalid.get("differences")).get("title"), "original title", null);
        }
    }

    @Test void usesLatestRealCycleAndNeverReconstructsMissingHistoryFromOlderSnapshotOrDraft() throws Exception {
        long first = delist();
        jdbc.update("UPDATE listing_info SET status='ON_SALE',owner_customer_id=902,title='cycle two',version=8 WHERE id=11");
        long second;
        try (var ignored = scope(false, OWN)) {
            second = service.delist(11, new ListingDelistRequest("delist-02", 8L, null)).delistRecordId();
        }
        assertNotEquals(first, second);
        try (var ignored = scope(false, READ)) {
            var latest = preview("UNCHANGED");
            assertEquals(Long.toString(second), latest.get("delistRecordId").textValue());
            assertEquals("8", latest.get("snapshotVersion").textValue());
            transition("OFFLINE", "ON_SALE", "unclosed-next-cycle"); // newer sale with no corresponding delist
            assertTrue(preview("HISTORY_INSUFFICIENT").get("differences").isEmpty());
            jdbc.update("DELETE FROM listing_status_record WHERE request_id='unclosed-next-cycle'");
            jdbc.update("UPDATE listing_delist_snapshot SET title=NULL WHERE delist_record_id=?", second);
            assertEquals("8", preview("HISTORY_INSUFFICIENT").get("snapshotVersion").textValue());
            jdbc.update("DELETE FROM listing_delist_snapshot WHERE delist_record_id=?", second);
            jdbc.update("UPDATE listing_info SET owner_customer_id=NULL,title='must not become a baseline',version=10 WHERE id=11");
            var missing = sample("HISTORY_INSUFFICIENT");
            assertEquals(Long.toString(second), missing.get("delistRecordId").textValue());
            assertTrue(missing.get("snapshotVersion").isNull());
            assertTrue(missing.get("differences").isEmpty());
        }
    }

    @Test void firstApplicationRequiresNeverSoldEvidenceAndOtherStatusesAreNotRelistCandidates() throws Exception {
        try (var ignored = scope(false, READ)) {
            assertEquals("ON_SALE", sample("NOT_APPLICABLE").get("listingStatus").textValue());
            jdbc.update("UPDATE listing_info SET status='SOLD' WHERE id=11");
            assertEquals("SOLD", preview("NOT_APPLICABLE").get("listingStatus").textValue());
            jdbc.update("UPDATE listing_info SET status='PENDING_REVIEW' WHERE id=11");
            var first = sample("FIRST_APPLICATION_REQUIRED");
            assertTrue(first.get("delistRecordId").isNull());
            assertTrue(first.get("snapshotVersion").isNull());
            jdbc.update("UPDATE listing_info SET status='OFFLINE' WHERE id=11");
            preview("HISTORY_INSUFFICIENT"); // imported OFFLINE without evidence is not first-time
            transition("PENDING_REVIEW", "OFFLINE", "legacy-withdraw");
            preview("FIRST_APPLICATION_REQUIRED");
            transition("OFFLINE", "ON_SALE", "legacy-list");
            preview("HISTORY_INSUFFICIENT"); // a later sale makes the old withdrawal insufficient evidence
            jdbc.update("UPDATE listing_info SET status='PENDING_REVIEW' WHERE id=11");
            preview("HISTORY_INSUFFICIENT");
        }
    }

    @Test void onlyCurrentResponsibleReaderOrVerifiedLegacyBrokerCanReadAndErrorsDoNotLoadHistory() throws Exception {
        delist();
        jdbc.update("UPDATE listing_info SET owner_user_id=NULL WHERE id=11");
        try (var ignored = scope(false, READ)) { preview("UNCHANGED"); }
        // A history-first implementation fails on SQL here instead of producing the expected 401/403/404.
        jdbc.execute("ALTER TABLE listing_delist_snapshot RENAME TO inaccessible_snapshot");
        jdbc.execute("ALTER TABLE listing_status_record RENAME TO inaccessible_history");
        assertError(11, 401, "AUTHENTICATION_REQUIRED");
        try (var ignored = ListingAuthzScopeFixture.open(false, List.of(READ), List.of(READ), Map.of("STORE", 41L))) {
            assertError(11, 403, "PERMISSION_DENIED");
        }
        jdbc.update("UPDATE listing_info SET owner_user_id=123 WHERE id=11");
        try (var ignored = scope(false, OWN)) { assertError(11, 403, "PERMISSION_DENIED"); }
        jdbc.update("UPDATE listing_info SET owner_user_id=124 WHERE id=11"); // the matching BROKER no longer proves ownership
        for (boolean admin : List.of(false, true)) {
            try (var ignored = scope(admin, READ, "listing.read.all", ALL)) { assertError(11, 403, "PERMISSION_DENIED"); }
        }
        try (var ignored = scope(false, READ)) {
            assertError(12, 404, "NOT_FOUND");
            jdbc.update("UPDATE listing_info SET deleted=1 WHERE id=11");
            assertError(11, 404, "NOT_FOUND");
        }
    }

    private long delist() {
        try (var ignored = scope(false, OWN)) { return service.delist(11, FIRST).delistRecordId(); }
    }

    private void transition(String from, String to, String request) {
        jdbc.update("INSERT INTO listing_status_record(listing_id,from_status,to_status,action,operator_user_id,request_id) "
                + "VALUES(11,?,?,'LEGACY',123,?)", from, to, request);
    }

    private JsonNode preview(String result) throws Exception { return read(result, false); }
    private JsonNode sample(String result) throws Exception { return read(result, true); }

    private JsonNode read(String result, boolean exportSample) throws Exception {
        byte[] bytes = mvc.perform(get(URL, 11)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        var envelope = json.readTree(bytes);
        assertKeys(envelope, "success", "code", "message", "data");
        assertEquals(json.getNodeFactory().booleanNode(true), envelope.get("success"));
        assertEquals("0", envelope.get("code").textValue());
        assertEquals("OK", envelope.get("message").textValue());
        var data = envelope.get("data");
        assertKeys(data, "listingId", "listingStatus", "listingVersion", "delistRecordId", "snapshotVersion", "result", "differences", "issues");
        assertEquals("11", data.get("listingId").textValue());
        assertEquals(result, data.get("result").textValue());
        assertTrue(data.get("differences").isArray() && data.get("issues").isArray());
        for (var diff : data.get("differences")) {
            assertKeys(diff, "field", "before", "after");
            for (String key : List.of("before", "after")) assertTrue(diff.get(key).isNull() || diff.get(key).isTextual());
        }
        for (var issue : data.get("issues")) assertKeys(issue, "field", "code");
        if (exportSample && Boolean.getBoolean("listing.relist.precheck.samples")) {
            String file = switch (result) {
                case "FIRST_APPLICATION_REQUIRED" -> "first.json";
                case "NOT_APPLICABLE" -> "not-applicable.json";
                case "HISTORY_INSUFFICIENT" -> "history.json";
                case "OWNER_ADJUSTMENT_REQUIRED" -> "owner.json";
                case "CURRENT_FACTS_INVALID" -> "invalid.json";
                case "BASIC_FACTS_CHANGED" -> "changed.json";
                case "UNCHANGED" -> "unchanged.json";
                default -> throw new IllegalArgumentException("Unknown sample branch");
            };
            Path output = Files.createDirectories(Path.of("target", "relist-precheck-samples"));
            Files.write(output.resolve(file), bytes);
        }
        return data;
    }

    private void assertError(long id, int status, String code) throws Exception {
        byte[] bytes = mvc.perform(get(URL, id)).andExpect(status().is(status)).andReturn().getResponse().getContentAsByteArray();
        var error = json.readTree(bytes);
        assertKeys(error, "success", "code", "message", "data");
        assertEquals(json.getNodeFactory().booleanNode(false), error.get("success"));
        assertEquals(code, error.get("code").textValue());
        assertEquals(code, error.get("message").textValue());
        assertTrue(error.get("data").isNull());
    }

    private static void assertKeys(JsonNode object, String... names) {
        var fields = new HashSet<String>();
        object.fieldNames().forEachRemaining(fields::add);
        assertEquals(Set.of(names), fields);
    }

    private static Map<String, JsonNode> byField(JsonNode rows) {
        Map<String, JsonNode> fields = new HashMap<>();
        for (var row : rows) assertNull(fields.put(row.get("field").textValue(), row), "duplicate field");
        return fields;
    }

    private static Map<String, String> issueCodes(JsonNode data) {
        Map<String, String> codes = new HashMap<>();
        byField(data.get("issues")).forEach((field, row) -> codes.put(field, row.get("code").textValue()));
        return codes;
    }

    private static void assertDiff(JsonNode diff, String before, String after) {
        assertEquals(before, diff.get("before").textValue());
        assertEquals(after, diff.get("after").textValue());
    }

    private static void assertNumericDiff(JsonNode diff, String before, String after) {
        assertEquals(0, new BigDecimal(before).compareTo(new BigDecimal(diff.get("before").textValue())));
        assertEquals(0, new BigDecimal(after).compareTo(new BigDecimal(diff.get("after").textValue())));
    }
}
