package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.bkanent.listing.service.ListingCompletedTransferVoidLedger.*;
import static org.junit.jupiter.api.Assertions.*;

class ListingCompletedTransferVoidLedgerTest {
    private static final UUID SIGN = id(1), DRAFT = id(2), HOLD = id(3), APPROVAL = id(4), SUB = id(5), COMPLETE = id(6);
    private static final String ZERO = "00".repeat(32), WRONG = "01".repeat(32);
    private static final Clock CLOCK = fixed(1000);

    private static UUID id(long value) { return new UUID(0, value); }
    private static Clock fixed(long millis) { return Clock.fixed(Instant.ofEpochMilli(millis), ZoneOffset.UTC); }

    private static String basis(long company) {
        return AuthzCanonicalHash.bodyHash(String.join("\n", "listing-completed-transfer-void-basis:v1",
                Long.toString(company), "42", SIGN.toString(), COMPLETE.toString(), APPROVAL.toString(), HOLD.toString(),
                SUB.toString(), "2", "3", ZERO, "6", "8").getBytes(StandardCharsets.UTF_8));
    }

    private static Command initiate(String key, String expected) {
        return new Command(Action.INITIATE, 42, SIGN, COMPLETE, null, expected, null, key,"合成作废理由");
    }

    private static Command confirm(Receipt proposal, String key) {
        return new Command(Action.CONFIRM, 42, SIGN, COMPLETE, proposal.proposalId(), basis(50), proposal.proposalDigest(), key);
    }

    private static Grant grant(Command command, long actor, long company, boolean explicit, boolean admin) {
        return new Grant(command.action(), actor, company, explicit, admin, 1, 2, 3, commandDigest(command));
    }

    private static void assertCode(AuthzErrorCode code, Executable call) {
        assertEquals(code, assertThrows(AuthzException.class, call).code());
    }

    private static final class Fixture implements AutoCloseable {
        final ListingMybatisH2Fixture schema = new ListingMybatisH2Fixture(Files.isDirectory(Path.of("sql/migrations")) ? Path.of(".") : Path.of(".."), false);
        final JdbcTemplate jdbc = schema.jdbc;
        final DataSourceTransactionManager tx = new DataSourceTransactionManager(jdbc.getDataSource());
        final ListingSigningCurrentVersionService listing = new ListingSigningCurrentVersionService(jdbc, tx, null, null);
        final ListingTransferVoidEffect effect;

        Fixture() {
            Path root = Files.isDirectory(Path.of("sql/migrations")) ? Path.of(".") : Path.of("..");
            jdbc.execute("ALTER TABLE listing_signing_registration ADD COLUMN registered_company_id BIGINT NULL");
            new ResourceDatabasePopulator(new FileSystemResource(root.resolve("sql/migrations/20261216_listing_completed_transfer_void.sql")))
                    .execute(jdbc.getDataSource());
            jdbc.execute("CREATE TABLE listing_status_record(id BIGINT AUTO_INCREMENT PRIMARY KEY,listing_id BIGINT,from_status VARCHAR(32),to_status VARCHAR(32),action VARCHAR(32),reason VARCHAR(255),operator_user_id BIGINT,request_id VARCHAR(128),created_at TIMESTAMP)");
            jdbc.execute("CREATE TABLE listing_delist_snapshot(delist_record_id BIGINT PRIMARY KEY,listing_id BIGINT,listing_version BIGINT,owner_customer_id BIGINT,title VARCHAR(128),address VARCHAR(255),layout VARCHAR(32),area DECIMAL(10,2),asking_price_yuan DECIMAL(16,2))");
            jdbc.execute("CREATE TABLE listing_rag_revision(listing_id BIGINT PRIMARY KEY,revision BIGINT,tombstone BOOLEAN,content_hash VARCHAR(64),latest_event_id VARCHAR(64),updated_at TIMESTAMP)");
            jdbc.execute("CREATE TABLE listing_rag_outbox(event_id VARCHAR(64) PRIMARY KEY,listing_id BIGINT,revision BIGINT,content_hash VARCHAR(64),payload CLOB,state VARCHAR(32),attempts INT,next_attempt_at TIMESTAMP,created_at TIMESTAMP)");
            var cfg=new com.baomidou.mybatisplus.core.MybatisConfiguration();
            cfg.setEnvironment(new org.apache.ibatis.mapping.Environment("void-real",new org.mybatis.spring.transaction.SpringManagedTransactionFactory(),jdbc.getDataSource()));
            cfg.addMapper(com.bkanent.listing.mapper.ListingMapper.class);cfg.addMapper(com.bkanent.listing.mapper.ListingStatusRecordMapper.class);
            var session=new org.mybatis.spring.SqlSessionTemplate(new com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder().build(cfg));
            var mapper=session.getMapper(com.bkanent.listing.mapper.ListingMapper.class);
            var outbox=new com.bkanent.listing.rag.ListingRagOutbox(jdbc,mapper,new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules(),
                new com.bkanent.listing.converter.ListingConverter(),new com.bkanent.listing.search.ListingKnowledgeDocumentAssembler(),new com.bkanent.listing.config.ListingRagProperties());
            effect=new ListingTransferVoidEffect(jdbc,mapper,session.getMapper(com.bkanent.listing.mapper.ListingStatusRecordMapper.class),outbox);
            jdbc.update("INSERT INTO listing_info(id,broker_id,owner_user_id,owner_customer_id,version,status,deleted,title,address,layout,area,asking_price_yuan) VALUES(42,101,11,201,50,'SOLD',0,'合成房','合成地址','2室',80,1000000)");
            jdbc.update("INSERT INTO listing_signing_draft VALUES(?,42,1,202,201,11,101,'draft',1)", DRAFT.toString());
            jdbc.update("""
                    INSERT INTO listing_signing_registration(signing_id,draft_id,initial_hold_id,actor_user_id,request_id,
                        request_hash,signed_at_ms,declared_price_yuan,declared_evidence,buyer_attestation_id,buyer_identity_revision,
                        seller_attestation_id,seller_identity_revision,registered_ms,status,registration_revision,registered_company_id)
                    VALUES(?,?,?,11,'sign',?,1,1,'',?,1,?,1,2,'APPROVED',2,50)
                    """, SIGN.toString(), DRAFT.toString(), HOLD.toString(), new byte[32], id(7).toString(), id(8).toString());
            jdbc.update("INSERT INTO listing_signing_approval VALUES(?,42,?,?,12,'approval',?,1,2,1,1,?,'',3)",
                    APPROVAL.toString(), SIGN.toString(), HOLD.toString(), new byte[32], new byte[32]);
            jdbc.update("INSERT INTO listing_transfer_submission VALUES(?,42,?,?,?,2,3,11,101,'material',?,?,6,'','',7)",
                    SUB.toString(), SIGN.toString(), APPROVAL.toString(), HOLD.toString(), new byte[32], new byte[32]);
            jdbc.update("INSERT INTO listing_transfer_completion VALUES(?,42,?,?,?,2,?,3,?,13,'complete',?,'',6,8)",
                    COMPLETE.toString(), SIGN.toString(), APPROVAL.toString(), HOLD.toString(), SUB.toString(),
                    new byte[32], new byte[32]);
            jdbc.update("INSERT INTO listing_signing_primary_hold(listing_id,hold_id,signing_id,held_ms) VALUES(42,?,?,1)",HOLD.toString(),SIGN.toString());
        }

        ListingCompletedTransferVoidLedger lane(boolean enabled, Authority authority) {
            return lane(enabled, authority, CLOCK);
        }
        ListingCompletedTransferVoidLedger lane(boolean enabled, Authority authority, Clock clock) {
            return new ListingCompletedTransferVoidLedger(enabled, jdbc, tx, listing, authority, clock,effect,java.util.function.UnaryOperator.identity());
        }
        ListingCompletedTransferVoidLedger actor(long actor, boolean admin) {
            return lane(true, command -> grant(command, actor, 50, true, admin));
        }
        int requests() { return jdbc.queryForObject("SELECT COUNT(*) FROM listing_transfer_void_request", Integer.class); }
        int decisions() { return jdbc.queryForObject("SELECT COUNT(*) FROM listing_transfer_void_confirmation", Integer.class); }
        Map<String, Object> oldCutoff() {
            return jdbc.queryForMap("SELECT completion_id, transferred_ms, confirmed_ms, actor_user_id FROM listing_transfer_completion WHERE confirmed_ms<=8");
        }
        @Override public void close() { schema.close(); }
    }

    @Test void requiresExactCurrentAuthorityAndDoesNotMakeUpOldCompany() {
        try (var f = new Fixture()) {
            assertCode(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE, () -> f.lane(false, c -> {
                throw new AssertionError("关闭时不能访问授权器");
            }).initiate(initiate("apply", basis(50))));
            assertCode(AuthzErrorCode.PERMISSION_DENIED,
                    () -> f.lane(true, c -> grant(c, 21, 50, false, true)).initiate(initiate("apply", basis(50))));
            assertCode(AuthzErrorCode.PERMISSION_DENIED, () -> f.actor(21, false).initiate(initiate("apply", basis(50))));
            assertCode(AuthzErrorCode.PERMISSION_DENIED,
                    () -> f.lane(true, c -> grant(c, 21, 60, true, true)).initiate(initiate("apply", basis(60))));
            assertCode(AuthzErrorCode.CONTEXT_CONFLICT, () -> f.actor(21, true).initiate(initiate("apply", WRONG)));
            f.jdbc.update("UPDATE listing_signing_registration SET registered_company_id=NULL WHERE signing_id=?", SIGN.toString());
            assertCode(AuthzErrorCode.PERMISSION_DENIED, () -> f.actor(21, true).initiate(initiate("apply", basis(50))));
            assertEquals(0, f.requests());
        }
    }

    @Test void confirmationRequiresAnotherLiveReviewerAndKeepsHistoricalReceipt() {
        try (var f = new Fixture()) {
            var original = f.oldCutoff();
            var administrator = f.actor(21, true);
            var reviewer = f.actor(22, false);
            var initial=administrator.inspect(Action.INITIATE,42,SIGN,COMPLETE);
            assertEquals(Status.NOT_PROPOSED,initial.status());assertEquals(basis(50),initial.completionDigest());
            assertTrue(initial.canInitiate());assertFalse(initial.canConfirm());
            var proposal = administrator.initiate(initiate("apply", basis(50)));
            var pending=reviewer.inspect(Action.CONFIRM,42,SIGN,COMPLETE);
            assertEquals(Status.PENDING_REVIEW,pending.status());assertEquals(proposal.id(),pending.proposalId());
            assertEquals(proposal.proposalDigest(),pending.proposalDigest());assertTrue(pending.canConfirm());
            assertEquals("合成作废理由",pending.reason());assertEquals(21L,pending.proposedByUserId());
            assertEquals(Status.PENDING_REVIEW, proposal.status());
            assertEquals(proposal, administrator.initiate(initiate("apply", basis(50))));
            assertEquals(0, f.decisions());

            assertCode(AuthzErrorCode.PERMISSION_DENIED, () -> administrator.confirm(confirm(proposal, "self")));
            assertCode(AuthzErrorCode.PERMISSION_DENIED,
                    () -> f.lane(true, c -> grant(c, 23, 50, false, true)).confirm(confirm(proposal, "old-role")));
            assertCode(AuthzErrorCode.CONTEXT_CONFLICT, () -> reviewer.confirm(new Command(
                    Action.CONFIRM, 42, SIGN, COMPLETE, proposal.proposalId(), basis(50), WRONG, "wrong-version")));

            var reads = new AtomicInteger();
            assertCode(AuthzErrorCode.PERMISSION_DENIED,
                    () -> f.lane(true, c -> grant(c, 22, 50, reads.incrementAndGet() < 3, false)).confirm(confirm(proposal, "approve")));
            assertEquals(0, f.decisions());

            // 原凭证摘要不依赖现在的房源版本。
            f.jdbc.update("UPDATE listing_info SET version=51 WHERE id=42");
            var decision = reviewer.confirm(confirm(proposal, "approve"));
            assertEquals(Status.VOID_CONFIRMED, decision.status());
            assertEquals(decision, reviewer.confirm(confirm(proposal, "approve")));
            var finished=reviewer.inspect(Action.CONFIRM,42,SIGN,COMPLETE);
            assertEquals(Status.VOID_CONFIRMED,finished.status());assertEquals(decision.id(),finished.confirmationId());
            assertEquals(22L,finished.confirmedByUserId());assertTrue(finished.effectApplied());assertFalse(finished.canConfirm());
            assertEquals(proposal, administrator.initiate(initiate("apply", basis(50))));
            assertEquals(original, f.oldCutoff());
            assertEquals("OFFLINE", f.jdbc.queryForObject("SELECT status FROM listing_info WHERE id=42", String.class));
            assertEquals(52L, f.jdbc.queryForObject("SELECT version FROM listing_info WHERE id=42", Long.class));
            assertEquals("CANCELLED",f.jdbc.queryForObject("SELECT status FROM listing_signing_registration",String.class));
            assertEquals(0,f.jdbc.queryForObject("SELECT COUNT(*) FROM listing_signing_primary_hold",Integer.class));
            assertEquals(1,f.jdbc.queryForObject("SELECT COUNT(*) FROM listing_transfer_void_effect",Integer.class));
            assertEquals(1,f.jdbc.queryForObject("SELECT COUNT(*) FROM listing_rag_outbox",Integer.class));
        }
    }

    @Test void verifiesStoredProposalBeforeIndependenceAndBeforeEitherReplay() {
        try (var f = new Fixture()) {
            var administrator = f.actor(21, true);
            var reviewer = f.actor(22, false);
            var apply = initiate("apply", basis(50));
            var proposal = administrator.initiate(apply);
            var approve = confirm(proposal, "approve");
            // 提案发起人漂移后，原发起人也不能借此自审。
            f.jdbc.update("UPDATE listing_transfer_void_request SET proposer_user_id=23");
            assertCode(AuthzErrorCode.CONTEXT_CONFLICT, () -> administrator.confirm(approve));
            assertCode(AuthzErrorCode.CONTEXT_CONFLICT, () -> f.actor(23, true).initiate(apply));
            f.jdbc.update("UPDATE listing_transfer_void_request SET proposer_user_id=21, proposer_key='changed'");
            assertCode(AuthzErrorCode.CONTEXT_CONFLICT, () -> reviewer.confirm(approve));
            assertCode(AuthzErrorCode.CONTEXT_CONFLICT, () -> administrator.initiate(initiate("changed", basis(50))));
            f.jdbc.update("UPDATE listing_transfer_void_request SET proposer_key='apply', proposed_ms=999");
            assertCode(AuthzErrorCode.CONTEXT_CONFLICT, () -> reviewer.confirm(approve));
            assertEquals(0, f.decisions());
            f.jdbc.update("UPDATE listing_transfer_void_request SET proposed_ms=1000");
            assertEquals(proposal, administrator.initiate(apply));
            var receipt = reviewer.confirm(approve);
            assertEquals(receipt, reviewer.confirm(approve));
            f.jdbc.update("UPDATE listing_transfer_void_request SET proposer_key='changed'");
            assertCode(AuthzErrorCode.CONTEXT_CONFLICT, () -> reviewer.confirm(approve));
            f.jdbc.update("UPDATE listing_transfer_void_request SET proposer_key='apply'");
            assertEquals(proposal, administrator.initiate(apply));
            assertEquals(receipt, reviewer.confirm(approve));
            assertEquals(1, f.requests());
            assertEquals(1, f.decisions());
        }
    }

    @Test void rejectsWrongCompanyOrCommandAuthorityAndDoesNotReplaceAConfirmedDecision() {
        try (var f = new Fixture()) {
            var proposal = f.actor(21, true).initiate(initiate("apply", basis(50)));
            var approve = confirm(proposal, "approve");
            assertCode(AuthzErrorCode.PERMISSION_DENIED,
                    () -> f.lane(true, c -> grant(c, 22, 60, true, false)).confirm(approve));
            assertCode(AuthzErrorCode.PERMISSION_DENIED,
                    () -> f.lane(true, c -> grant(confirm(proposal, "different"), 22, 50, true, false)).confirm(approve));
            assertEquals(0, f.decisions());
            var reviewer = f.actor(22, false);
            var receipt = reviewer.confirm(approve);
            assertCode(AuthzErrorCode.CONTEXT_CONFLICT, () -> reviewer.confirm(confirm(proposal, "different")));
            assertCode(AuthzErrorCode.CONTEXT_CONFLICT, () -> f.actor(23, false).confirm(approve));
            assertEquals(receipt, reviewer.confirm(approve));
            assertEquals(1, f.decisions());
        }
    }

    @Test void competingIndependentReviewersHaveExactlyOneDurableDecision() throws Exception {
        try (var f = new Fixture()) {
            var proposal = f.actor(21, true).initiate(initiate("apply", basis(50)));
            var start = new CountDownLatch(1);
            var pool = Executors.newFixedThreadPool(2);
            try {
                var left = pool.submit(() -> attempt(f, proposal, 22, start));
                var right = pool.submit(() -> attempt(f, proposal, 23, start));
                start.countDown();
                assertNotEquals(left.get(8, TimeUnit.SECONDS), right.get(8, TimeUnit.SECONDS));
                assertEquals(1, f.decisions());
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test void actualCandidateAndScopedTradeBasisExcludeOnlyConfirmedVoid() {
        try (var f = new Fixture()) {
            var current = new ListingTradeCaseStatus(f.jdbc,f.listing,f.tx);
            var fact = com.bkanent.common.listing.ListingCompletedTransferBasis.of(42,50,COMPLETE.toString(),6);
            var q = new com.bkanent.common.rag.ListingTradeCaseStatusCheck(id(9).toString(),50,11,42,50,fact);
            assertEquals("ACTIVE",current.exact(q).state());
            assertEquals(1,f.schema.listingMapper.selectTradeMarketingCandidates(true,null,2,11L,101L,42L,
                    java.util.Set.of(),java.util.Set.of()).size());
            var p = f.actor(21,true).initiate(initiate("propose",basis(50)));
            assertEquals("ACTIVE",current.exact(q).state());
            var receipt=f.actor(22,false).confirm(confirm(p,"review"));
            var status=current.exact(q);
            assertEquals("VOID",status.state());
            assertEquals(receipt.id().toString(),status.confirmationId());
            assertEquals(receipt.recordedMs(),status.recordedMs());
            assertEquals("UNKNOWN",current.exact(new com.bkanent.common.rag.ListingTradeCaseStatusCheck(
                    id(10).toString(),50,12,42,50,fact)).state());
            assertEquals("UNKNOWN",current.exact(new com.bkanent.common.rag.ListingTradeCaseStatusCheck(
                    id(11).toString(),50,11,42,51,fact)).state());
            // 新真实请求不沿用这只测试 SqlSession 缓存的作废前查询；保留原参数验证同一精确来源。
            f.schema.clearMapperSessionCache();
            assertTrue(f.schema.listingMapper.selectTradeMarketingCandidates(true,null,2,11L,101L,42L,
                    java.util.Set.of(),java.util.Set.of()).isEmpty());
            assertEquals(8L,f.oldCutoff().get("CONFIRMED_MS"));
        }
    }

    @Test void conflictingEarlierFactOrClockRollbackDoesNotCreateVoid() {
        try (var f = new Fixture()) {
            assertCode(AuthzErrorCode.CONTEXT_CONFLICT,
                    () -> f.lane(true, c -> grant(c, 21, 50, true, true), fixed(7)).initiate(initiate("backwards", basis(50))));
            assertEquals(0, f.requests());
            f.jdbc.update("INSERT INTO listing_transfer_return VALUES(?,42,?,?,3,12,'return',?,'',7)",
                    id(9).toString(), SIGN.toString(), SUB.toString(), new byte[32]);
            assertCode(AuthzErrorCode.PERMISSION_DENIED, () -> f.actor(21, true).initiate(initiate("wrong-source", basis(50))));
            assertEquals(0, f.requests());
            assertEquals(0, f.decisions());
        }
    }

    private static boolean attempt(Fixture f, Receipt proposal, long actor, CountDownLatch start) throws Exception {
        assertTrue(start.await(4, TimeUnit.SECONDS));
        try {
            f.actor(actor, false).confirm(confirm(proposal, "approve-" + actor));
            return true;
        } catch (AuthzException e) {
            assertEquals(AuthzErrorCode.CONTEXT_CONFLICT, e.code());
            return false;
        }
    }
}
