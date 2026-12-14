package com.bkanent.listing.rag;

import com.bkanent.listing.model.ListingDelistRequest;
import org.h2.api.Trigger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Connection;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ListingApplicationTransactionTest extends ListingApplicationH2Fixture {
    enum Mutation { EDIT, REBIND, NEW_DELIST, NEW_RESPONSIBLE_USER }

    @ParameterizedTest @EnumSource(Mutation.class)
    void secondTransactionRechecksActualDraftOwnerAndCycleAfterCustomerVerification(Mutation change) throws Exception {
        long cycle = delist();
        var verified = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        holdAtCustomer(verified, release);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var submission = pool.submit(() -> {
                try (var ignored = submitScope()) { return call(submit(11, "during-rpc", 6, cycle)); }
            });
            await(verified);
            assertApplications(0);
            switch (change) {
                case EDIT -> jdbc.update("UPDATE listing_info SET title='later edit',version=7 WHERE id=11");
                // Preserve the version so checking just expectedVersion cannot pass this test.
                case REBIND -> jdbc.update("UPDATE listing_info SET owner_customer_id=902 WHERE id=11");
                case NEW_RESPONSIBLE_USER -> jdbc.update("UPDATE listing_info SET owner_user_id=124 WHERE id=11");
                case NEW_DELIST -> {
                    jdbc.update("UPDATE listing_info SET status='ON_SALE',version=7 WHERE id=11");
                    try (var ignored = scope(false, OWN)) {
                        long later = service.delist(11, new ListingDelistRequest("later-delist", 7L, null)).delistRecordId();
                        assertNotEquals(cycle, later);
                    }
                    // Even a legacy importer reusing a version must not associate the old RPC with this new cycle.
                    jdbc.update("UPDATE listing_info SET version=6 WHERE id=11");
                }
            }
            release.countDown();
            var result = submission.get(8, TimeUnit.SECONDS);
            switch (change) {
                case EDIT -> result.rejected(409, "LISTING_VERSION_CONFLICT");
                case REBIND -> result.rejected(409, "OWNER_ADJUSTMENT_REQUIRED");
                case NEW_DELIST -> result.rejected(409, "DELIST_CYCLE_CONFLICT");
                case NEW_RESPONSIBLE_USER -> result.rejected(403, "PERMISSION_DENIED");
            }
            assertApplications(0);
            assertListingUnchanged("OFFLINE", change == Mutation.EDIT ? 7 : 6, change == Mutation.NEW_DELIST ? 2 : 1);
            assertEquals(0, value("SELECT COUNT(*) FROM listing_command_receipt WHERE request_id='during-rpc'"));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    enum Competition { IDENTICAL_RETRY, TWO_PENDING, SAME_KEY_OTHER_LISTING }

    @ParameterizedTest @EnumSource(Competition.class)
    void twoIndependentlyVerifiedRequestsResolveToAtMostOneDurableApplication(Competition mode) throws Exception {
        firstDraft();
        insert(12);
        jdbc.update("UPDATE listing_info SET status='PENDING_REVIEW' WHERE id=12");
        long secondListing = mode == Competition.SAME_KEY_OTHER_LISTING ? 12 : 11;
        String secondKey = mode == Competition.TWO_PENDING ? "another-key" : "race-key";
        var bothInRpc = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        holdAtCustomer(bothInRpc, release);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> {
                try (var ignored = submitScope()) { return call(submit(11, "race-key", 5)); }
            });
            var b = pool.submit(() -> {
                try (var ignored = submitScope()) { return call(submit(secondListing, secondKey, 5)); }
            });
            await(bothInRpc); // both saw no prior request before either can write
            assertApplications(0);
            release.countDown();
            var results = List.of(a.get(8, TimeUnit.SECONDS), b.get(8, TimeUnit.SECONDS));
            if (mode == Competition.IDENTICAL_RETRY) {
                assertEquals(results.get(0).accepted(), results.get(1).accepted());
            } else {
                assertEquals(List.of(200, 409), results.stream().map(Reply::status).sorted().toList());
                results.stream().filter(r -> r.status() == 409).findFirst().orElseThrow().rejected(409,
                        mode == Competition.TWO_PENDING ? "LISTING_APPLICATION_PENDING" : "REQUEST_ID_CONFLICT");
            }
            var winner = results.stream().filter(r -> r.status() == 200).findFirst().orElseThrow().accepted();
            try (var ignored = scope(false, READ)) {
                assertEquals(winner, call(read(Long.parseLong(winner.get("listingId").textValue()),
                        winner.get("applicationId").textValue())).accepted());
            }
            assertApplications(1);
            assertListingUnchanged("PENDING_REVIEW", 5, 0);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private void holdAtCustomer(CountDownLatch entered, CountDownLatch release) {
        doAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            entered.countDown();
            await(release);
            return ownerEvidence(freshUntil());
        }).when(customer).verifyForListingSubmissionEvidence(anyLong(), anyLong(), anyLong(), anyString());
    }

    @Test void failureAtCommitRollsBackInsertedApplicationAndFreesTheExactRequestKey() throws Exception {
        firstDraft();
        jdbc.execute("CREATE TRIGGER fail_commit AFTER INSERT ON listing_application CALL '" + FailAtCommit.class.getName() + "'");
        try (var ignored = submitScope()) {
            var failure = assertThrows(Exception.class, () -> call(submit(11, "rollback", 5)));
            Throwable root = failure;
            while (root.getCause() != null) root = root.getCause();
            assertInstanceOf(InjectedCommitFailure.class, root, "the insert must have succeeded before the rollback");
            assertApplications(0);
            assertEquals(0, value("SELECT COUNT(*) FROM listing_command_receipt WHERE request_id='rollback'"));
            assertListingUnchanged("PENDING_REVIEW", 5, 0);
            jdbc.execute("DROP TRIGGER fail_commit");
            var accepted = call(submit(11, "rollback", 5)).accepted();
            assertEquals(accepted, call(submit(11, "rollback", 5)).accepted());
            assertApplications(1);
        }
    }

    public static class FailAtCommit implements Trigger {
        @Override public void fire(Connection conn, Object[] oldRow, Object[] newRow) {
            // Fail between the completed JDBC INSERT and the real DataSourceTransactionManager commit.
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void beforeCommit(boolean readOnly) { throw new InjectedCommitFailure(); }
            });
        }
    }

    private static class InjectedCommitFailure extends RuntimeException { }
}
