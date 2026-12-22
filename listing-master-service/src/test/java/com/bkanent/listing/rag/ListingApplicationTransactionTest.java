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
    @Test void hrFirstApplicationPersistsItsActualSignedOriginalStoreInThePostingTransaction() throws Exception {
        firstDraft(); insert(12);jdbc.update("UPDATE listing_info SET status='PENDING_REVIEW' WHERE id=12");
        com.bkanent.listing.service.ListingHrApplicationOriginFixture.attach(jdbc,applications);
        jdbc.update("INSERT INTO listing_registration_store_origin VALUES (11,0,100,123,41,881,8,'hr-source',?,?,?,?)",
                new byte[32],"8".repeat(64),"9".repeat(64),java.time.Instant.now().getEpochSecond());
        String id;
        try(var ignored=hrApplicationScope(11,881,"hr-new-application")){
            id=call(submit(11,"hr-new-application",5)).accepted().path("applicationId").asText();
        }
        assertEquals(1,value("SELECT COUNT(*) FROM listing_hr_application_origin"));
        String digest=com.bkanent.listing.service.ListingHrApplicationOriginFixture.observe(jdbc,11,id,881);
        assertNotNull(digest);assertTrue(digest.matches("[0-9a-f]{64}"));
        assertNull(com.bkanent.listing.service.ListingHrApplicationOriginFixture.observe(jdbc,11,id,882));
        try(var ignored=hrApplicationScope(11,882,"hr-new-application")){
            assertEquals(id,call(submit(11,"hr-new-application",5)).accepted().path("applicationId").asText());
        }
        assertEquals(digest,com.bkanent.listing.service.ListingHrApplicationOriginFixture.observe(jdbc,11,id,881));
        try(var ignored=hrApplicationScope(12,881,"legacy-no-listing-origin")){
            var unknown=call(submit(12,"legacy-no-listing-origin",5)).accepted().path("applicationId").asText();
            assertNull(com.bkanent.listing.service.ListingHrApplicationOriginFixture.observe(jdbc,12,unknown,881));
        }
        assertEquals(1,value("SELECT COUNT(*) FROM listing_hr_application_origin"));
        var isolated=new org.springframework.transaction.support.TransactionTemplate(tx.getTransactionManager());
        isolated.executeWithoutResult(check->{
            jdbc.update("UPDATE listing_application SET title='same-version unexpected change' WHERE application_id=?",id);
            assertThrows(com.bkanent.common.authz.AuthzException.class,()->com.bkanent.listing.service.ListingHrApplicationOriginFixture.observe(jdbc,11,id,881));
            check.setRollbackOnly();
        });
        assertEquals(digest,com.bkanent.listing.service.ListingHrApplicationOriginFixture.observe(jdbc,11,id,881));
        System.out.println("HR_LISTING_NATIVE_APPLICATION_SIGNED_ORIGINAL_STORE_REPLAY_WRONG_AND_UNKNOWN_OK");
    }
    private static com.bkanent.common.authz.AuthzRequestScope.Scope hrApplicationScope(long listing,long store,String command) throws Exception {
        var keys=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        String path="/listings/"+listing+"/listing-applications",token="signed-isolated-application",key="hr-app-real-test";
        var body=("{\"requestId\":\""+command+"\",\"expectedVersion\":5,\"expectedDelistRecordId\":null}")
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var ops=List.of(OWN,READ,"customer.read");
        var ids=java.util.Map.of("COMPANY",100L,"BROKER",41L,"STORE",8L,"ORG_STORE",store);
        var now=java.time.Instant.now();long at=now.getEpochSecond();var req=java.util.UUID.randomUUID().toString();
        var nonce=java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        var b=new com.bkanent.common.authz.RequestBinding("gateway","listing-master-service","POST",path,path,List.of(),req,null,null,
                com.bkanent.common.authz.AuthzCanonicalHash.bodyHash(body),"6".repeat(64),nonce,at,at+20);
        var s=com.bkanent.common.authz.AuthzSignature.sign(new com.bkanent.common.authz.AuthorizationSnapshot("123",1,1,false,ops,null,ids,com.bkanent.common.authz.AuthzContract.ALGORITHM,key,null),keys.getPrivate());
        String d=com.bkanent.common.authz.AuthzCanonicalHash.snapshotHash(s);
        var c=com.bkanent.common.authz.AuthzSignature.sign(new com.bkanent.common.authz.AuthorizationContext("123",1,1,d,ops,"listing-master-service",req,null,null,
                b.policyDigest(),com.bkanent.common.authz.AuthzCanonicalHash.resolveRequestHash(token,b),nonce,at,at+20,at+30,ids,com.bkanent.common.authz.AuthzContract.ALGORITHM,key,null),keys.getPrivate());
        var f=com.bkanent.common.authz.AuthzSignature.sign(new com.bkanent.common.authz.AuthzFreshness("123",1,1,
             com.bkanent.common.authz.AuthorizationStatus.ACTIVE,d,at,at+20,nonce,com.bkanent.common.authz.AuthzContract.ALGORITHM,key,null),keys.getPrivate());
        return com.bkanent.common.authz.AuthzRequestScope.verifyAndOpen(new com.bkanent.common.authz.AuthzResponse(s,c,f),b,token,
                "listing-master-service","POST",path,null,body,java.util.Map.of(key,keys.getPublic()),now);
    }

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
