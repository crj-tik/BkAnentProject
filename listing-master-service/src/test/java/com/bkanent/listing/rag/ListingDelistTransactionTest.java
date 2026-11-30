package com.bkanent.listing.rag;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.rag.RagException;
import com.bkanent.listing.model.ListingDelistRequest;
import com.bkanent.listing.service.ListingDelistConflict;
import com.bkanent.listing.service.ListingDelistService;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

/** No mocked persistence. MyBatis, receipts, projections and business rows share one Spring-managed H2 connection. */
class ListingDelistTransactionTest extends ListingDelistH2Fixture {

    @Test
    void immutableFactsAndOriginalReceiptSurviveDraftEditsAndLaterSaleCycles() throws Exception {
        try (var ignored = scope(false, OWN, "listing.read")) {
            assertEquals(1, domain.searchOnSalePage(null).rows().size());
            var first = service.delist(11, FIRST);
            assertEquals(service.delist(11, FIRST), first);
            assertEquals(6L, first.resultingVersion());
            assertEquals(List.of("delistRecordId", "listingId", "requestId", "resultingVersion", "status"),
                    json.convertValue(first, Map.class).keySet().stream().sorted().toList());
            assertTrue(domain.searchOnSalePage(null).rows().isEmpty());
            assertCounts(1);
            assertEquals("OFFLINE", listingStatus());
            assertEquals(123L, value("SELECT owner_user_id FROM listing_info"));
            assertEquals(41L, value("SELECT broker_id FROM listing_info"));
            assertEquals(901L, value("SELECT owner_customer_id FROM listing_info"));
            assertEquals(first.delistRecordId(), value("SELECT id FROM listing_status_record"));
            assertEquals(first.delistRecordId(), value("SELECT delist_record_id FROM listing_delist_snapshot"));
            assertEquals(123L, value("SELECT operator_user_id FROM listing_status_record"));
            assertEquals("owner request", jdbc.queryForObject("SELECT reason FROM listing_status_record", String.class));
            var event = json.readTree(jdbc.queryForObject("SELECT payload FROM listing_rag_outbox", String.class));
            assertEquals("false", event.at("/document/attributes/active/scalar").asText());
            assertFalse(event.toString().contains("private-cert"));
            jdbc.update("UPDATE listing_info SET title='new title',owner_customer_id=902,asking_price_yuan=3100022.22,version=7 WHERE id=11");
            var snapshot = service.latestSnapshot(11);
            assertEquals("AVAILABLE", snapshot.status());
            assertEquals(first.delistRecordId(), snapshot.delistRecordId());
            assertEquals(5L, snapshot.listingVersion());
            assertEquals(new ListingDelistService.Facts(901L, "original title", "original address", "2BR",
                    new BigDecimal("88.50"), new BigDecimal("3202500.00")), snapshot.facts());
            jdbc.update("UPDATE listing_info SET status='ON_SALE',version=8 WHERE id=11");
            assertEquals(first, service.delist(11, FIRST));
            assertEquals("ON_SALE", listingStatus());
            assertConflict("LISTING_VERSION_CONFLICT", new ListingDelistRequest("late-request", 5L, null));
            assertCounts(1);
            var second = service.delist(11, new ListingDelistRequest("delist-02", 8L, null));
            assertNotEquals(first.delistRecordId(), second.delistRecordId());
            assertEquals(9L, second.resultingVersion());
            assertEquals(902L, service.latestSnapshot(11).facts().ownerCustomerId());
            assertEquals(new BigDecimal("3100022.22"), service.latestSnapshot(11).facts().askingPriceYuan());
            assertEquals(901L, value("SELECT owner_customer_id FROM listing_delist_snapshot WHERE listing_version=5"));
            assertEquals(first, service.delist(11, FIRST));
            assertCounts(2);
        }
    }

    @Test
    void sameKeyRejectsDifferentReasonVersionOrTargetAndDifferentKeyCannotDelistOffline() {
        try (var ignored = scope(false, OWN)) {
            insert(12);
            service.delist(11, FIRST);
            assertConflict("REQUEST_ID_CONFLICT", new ListingDelistRequest(FIRST.requestId(), 5L, "changed"));
            assertConflict("REQUEST_ID_CONFLICT", new ListingDelistRequest(FIRST.requestId(), 6L, FIRST.reason()));
            var differentTarget = assertThrows(ListingDelistConflict.Failure.class, () -> service.delist(12, FIRST));
            assertEquals("REQUEST_ID_CONFLICT", differentTarget.getMessage());
            assertConflict("LISTING_NOT_ON_SALE", new ListingDelistRequest("new", 6L, null));
            assertEquals("ON_SALE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=12", String.class));
            assertThrows(AuthzException.class, () -> service.latestSnapshot(11));
            assertCounts(1);
        }
    }

    @Test
    void outboxConstraintFailureRollsBackStatusVersionHistorySnapshotReceiptAndRevisionThenRetryWorks() {
        jdbc.execute("ALTER TABLE listing_rag_outbox ADD CONSTRAINT reject_event CHECK (state<>'PENDING')");
        try (var ignored = scope(false, OWN)) {
            var rejected = assertThrows(DataIntegrityViolationException.class, () -> service.delist(11, FIRST));
            assertTrue(rejected.getMostSpecificCause().getMessage().contains("REJECT_EVENT"),
                    "rollback must originate at the outbox CHECK after all preceding writes");
            assertEquals("ON_SALE", listingStatus());
            assertEquals(5L, value("SELECT version FROM listing_info"));
            assertEquals(1, domain.searchOnSalePage(null).rows().size());
            assertCounts(0);
            assertEquals(0L, value("SELECT COUNT(*) FROM listing_rag_revision"));
            jdbc.execute("ALTER TABLE listing_rag_outbox DROP CONSTRAINT reject_event");
            assertEquals(6L, service.delist(11, FIRST).resultingVersion());
            assertCounts(1);
        }
    }

    @Test
    void concurrentRetryWaitsForCommitThenReturnsSameResultWithoutSecondWrite() throws Exception {
        var locked = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> tx.execute(s -> {
                try (var ignored = scope(false, OWN)) {
                    var receipt = service.delist(11, FIRST);
                    locked.countDown();
                    await(release);
                    return receipt;
                }
            }));
            await(locked);
            var second = pool.submit(() -> {
                try (var ignored = scope(false, OWN)) {
                    entered.countDown();
                    return service.delist(11, FIRST);
                }
            });
            await(entered);
            assertThrows(TimeoutException.class, () -> second.get(100, TimeUnit.MILLISECONDS));
            release.countDown();
            assertEquals(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));
            assertCounts(1);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void currentOwnerOrVerifiedLegacyFallbackOnlyEvenForAdminAndStoreMembers() {
        jdbc.update("UPDATE listing_info SET owner_user_id=124"); // broker mapping still matches 41
        assertThrows(AuthzException.class, () -> service.delist(11, FIRST));
        for (boolean admin : List.of(false, true)) {
            try (var ignored = scope(admin, OWN, ALL, "listing.read.all")) {
                assertThrows(AuthzException.class, () -> service.delist(11, FIRST));
                assertThrows(AuthzException.class, () -> service.latestSnapshot(11));
            }
        }
        jdbc.update("UPDATE listing_info SET owner_user_id=NULL");
        try (var ignored = ListingAuthzScopeFixture.open(false, List.of(OWN), List.of(OWN), Map.of("STORE", 41L))) {
            assertThrows(AuthzException.class, () -> service.delist(11, FIRST));
        }
        try (var ignored = scope(false, "listing.read")) {
            assertThrows(AuthzException.class, () -> service.delist(11, FIRST));
        }
        assertCounts(0);
        try (var ignored = scope(false, OWN)) {
            service.delist(11, FIRST);
            jdbc.update("UPDATE listing_info SET owner_user_id=124");
            assertThrows(AuthzException.class, () -> service.delist(11, FIRST)); // retry after losing ownership
            assertCounts(1);
        }
    }

    @Test
    void missingOrIncompleteLatestRealTransitionNeverFallsBackToOlderSnapshotOrCurrentDraft() {
        try (var ignored = scope(false, OWN, "listing.read")) {
            jdbc.update("UPDATE listing_info SET status='OFFLINE'");
            assertEquals("HISTORY_INSUFFICIENT", service.latestSnapshot(11).status());
            jdbc.update("INSERT INTO listing_status_record(listing_id,from_status,to_status,action,operator_user_id,request_id) "
                    + "VALUES(11,'PENDING_REVIEW','OFFLINE','DELIST',123,'legacy-pending')");
            assertEquals("NO_DELIST_RECORDED", service.latestSnapshot(11).status());
            jdbc.update("UPDATE listing_info SET status='ON_SALE',owner_customer_id=NULL");
            service.delist(11, FIRST);
            assertEquals("HISTORY_INSUFFICIENT", service.latestSnapshot(11).status());
            assertNull(service.latestSnapshot(11).facts().ownerCustomerId());
            jdbc.update("INSERT INTO listing_status_record(listing_id,from_status,to_status,action,operator_user_id,request_id) "
                    + "VALUES(11,'ON_SALE','OFFLINE','DELIST',123,'legacy-real')");
            var latest = service.latestSnapshot(11);
            assertEquals("HISTORY_INSUFFICIENT", latest.status());
            assertNull(latest.facts());
        }
    }

    @Test
    void commandRequiresStableKeyAndExpectedVersionAndDoesNotAcceptPendingAsDelisting() {
        try (var ignored = scope(false, OWN)) {
            for (var request : List.of(new ListingDelistRequest(null, 5L, null), new ListingDelistRequest("  ", 5L, null),
                    new ListingDelistRequest("req", null, null), new ListingDelistRequest("req", -1L, null))) {
                assertThrows(RagException.class, () -> service.delist(11, request));
            }
            jdbc.update("UPDATE listing_info SET status='PENDING_REVIEW'");
            assertConflict("LISTING_NOT_ON_SALE", FIRST);
            assertCounts(0);
        }
    }

    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new AssertionError(ex); }
    }
    private void assertCounts(long expected) {
        for (String table : List.of("listing_command_receipt", "listing_status_record", "listing_delist_snapshot", "listing_rag_outbox")) {
            assertEquals(expected, value("SELECT COUNT(*) FROM " + table), table);
        }
    }
    private void assertConflict(String code, ListingDelistRequest request) {
        assertEquals(code, assertThrows(ListingDelistConflict.Failure.class, () -> service.delist(11, request)).getMessage());
    }
    private String listingStatus() { return jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class); }
}
