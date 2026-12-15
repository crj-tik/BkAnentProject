package com.bkanent.listing.source;

import com.bkanent.common.authz.ListingHandoffTransferReceipt.Subject;
import com.bkanent.common.listing.ListingCompletedTransferBasis;
import com.bkanent.listing.service.ListingMybatisH2Fixture;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.assertj.core.api.Assertions.assertThat;

class ListingHandoffCompletedFactsTest {
    private static final long LISTING = 11, OWNER = 123, VERSION = 5, TRANSFERRED = 5678;
    private static final String DRAFT = "mtd-791fea26-f48d-4be6-8999-dd6f0d658672";
    private static final String DECISION = "75a08752-82c6-4f07-a5f0-a0f8cb58613b";
    private static final String ZERO_HASH = "0".repeat(64);
    private final UUID nonce = UUID.randomUUID(), assignment = UUID.randomUUID();

    @Test
    void onlyTheCurrentExactCompletedTransactionMatches() {
        String port = System.getenv("BK_LISTING_HANDOFF_FACT_TEST_PORT");
        if (port == null) {
            try (var h2 = new ListingMybatisH2Fixture()) {
                var root = Files.isDirectory(Path.of("sql/migrations")) ? Path.of(".") : Path.of("..");
                for (String file : new String[]{"20261209_listing_signing_revision", "20261209_listing_signing_cancellation",
                        "20261210_listing_transfer_return", "20261210_listing_transfer_termination"}) {
                    new ResourceDatabasePopulator(new FileSystemResource(root.resolve("sql/migrations/" + file + ".sql")))
                            .execute(Objects.requireNonNull(h2.jdbc.getDataSource()));
                }
                verify(h2.jdbc, h2.jdbc);
            }
        } else {
            int loopbackPort = Integer.parseInt(port);
            assertThat(loopbackPort).isBetween(1025, 65535);
            String url = "jdbc:mysql://127.0.0.1:" + loopbackPort + "/bk_listing?sslMode=DISABLED"
                    + "&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
            var writer = new JdbcTemplate(new DriverManagerDataSource(url, "bk_listing_fact_writer",
                    Objects.requireNonNull(System.getenv("BK_LISTING_HANDOFF_FACT_WRITE_SECRET"))));
            var reader = new JdbcTemplate(new DriverManagerDataSource(url, "bk_listing_fact_reader",
                    Objects.requireNonNull(System.getenv("BK_LISTING_HANDOFF_FACT_READ_SECRET"))));
            assertThat(reader.queryForObject("SELECT VERSION()", String.class)).startsWith("8.4.");
            assertThat(reader.queryForObject("SELECT nonce FROM bk_listing_handoff_probe_marker", String.class))
                    .isEqualTo(Objects.requireNonNull(System.getenv("BK_LISTING_HANDOFF_FACT_MARKER")));
            verify(writer, reader);
            System.out.println("LISTING_HANDOFF_EXACT_COMPLETION_FACT_MYSQL_OK");
        }
    }

    private void verify(JdbcTemplate db, JdbcTemplate reader) {
        assertThat(db.queryForObject("SELECT COUNT(*) FROM listing_info", Integer.class)).isZero();
        var facts = new ListingHandoffCompletedFacts(reader);
        byte[] hash = new byte[32], changed = new byte[32];
        changed[0] = 3;
        String draft = id(), signing = id(), hold = id(), approval = id(), submission = id(), completion = id();
        String basis = ListingCompletedTransferBasis.of(LISTING, VERSION, completion, TRANSFERRED);
        var exact = subject(LISTING, VERSION, OWNER, basis);
        db.update("""
                INSERT INTO listing_info(id,broker_id,owner_user_id,owner_customer_id,title,address,layout,area,total_price,status,version)
                VALUES (11,41,123,901,'合成房源一','合成地址','四室',200,900,'ON_SALE',5),
                       (12,41,123,901,'合成房源二','合成地址','四室',200,900,'SOLD',5)
                """);
        db.update("""
                INSERT INTO listing_signing_draft(draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,
                  actor_user_id,broker_id,request_id,created_ms) VALUES (?,11,5,9,901,123,41,'fixture-draft',1)
                """, draft);
        // 权威草稿存在，但没有正式登记；同一房源、原经纪和猜中的引用也不是接收凭据。
        assertThat(facts.matches(exact)).isFalse();
        db.update("""
                INSERT INTO listing_signing_registration(signing_id,draft_id,initial_hold_id,actor_user_id,request_id,
                  request_hash,signed_at_ms,declared_price_yuan,declared_evidence,buyer_attestation_id,buyer_identity_revision,
                  seller_attestation_id,seller_identity_revision,registered_ms,status,registration_revision)
                VALUES (?,?,?,123,'fixture-registration',?,1,100,'合成内部材料',?,1,?,1,1,'APPROVED',2)
                """, signing, draft, hold, hash, draft, draft);
        db.update("INSERT INTO listing_signing_primary_hold(listing_id,hold_id,signing_id,held_ms) VALUES (11,?,?,1)", hold, signing);
        db.update("""
                INSERT INTO listing_signing_approval(approval_id,listing_id,signing_id,hold_id,actor_user_id,request_id,
                  request_hash,revision_before,revision_after,facts_revision,listing_version,version_digest,reason,approved_ms)
                VALUES (?,11,?,?,775,'fixture-approve',?,1,2,1,5,?,'合成内部审核',1234)
                """, approval, signing, hold, hash, hash);
        addSubmission(db, submission, signing, approval, hold, 2, "fixture-transfer", hash);
        assertThat(facts.matches(exact)).isFalse();
        String firstReturn = addReturn(db, submission, signing, hash, "pre-completion-return");
        // 专项已退回的材料确实存在，但不应成为可用于交接的完成证明。
        assertThat(facts.matches(exact)).isFalse();
        db.update("DELETE FROM listing_transfer_return WHERE return_id=?", firstReturn);
        db.update("""
                INSERT INTO listing_transfer_completion(completion_id,listing_id,signing_id,approval_id,hold_id,signing_revision,
                  submission_id,evidence_revision,content_digest,actor_user_id,request_id,request_hash,reason,transferred_ms,confirmed_ms)
                VALUES (?,11,?,?,?,2,?,2,?,776,'fixture-complete',?,'合成内部完成',5678,5682)
                """, completion, signing, approval, hold, submission, hash, hash);
        assertThat(facts.matches(exact)).isTrue();
        assertThat(facts.matches(subject(12, VERSION, OWNER, basis))).isFalse();
        assertThat(facts.matches(subject(LISTING, VERSION - 1, OWNER, basis))).isFalse();
        assertThat(facts.matches(subject(LISTING, VERSION, OWNER + 1, basis))).isFalse();
        assertThat(facts.matches(subject(LISTING, VERSION, OWNER, "transfer-completion:" + ZERO_HASH))).isFalse();

        // 合成历史重叠：已经存在旧完成行时，状态推进到确切的退回修订仍不能复用它。
        db.update("UPDATE listing_signing_registration SET status='CORRECTION_REQUIRED',registration_revision=3 WHERE signing_id=?", signing);
        db.update("""
                INSERT INTO listing_signing_revision(signing_id,revision_after,event_id,listing_id,hold_id,actor_user_id,
                  action,request_id,request_hash,reason,recorded_ms)
                VALUES (?,3,?,11,?,775,'RETURN','fixture-return-signing',?,'合成签约退回',5683)
                """, signing, id(), hold, hash);
        assertThat(facts.matches(exact)).isFalse();
        db.update("DELETE FROM listing_signing_revision WHERE signing_id=? AND revision_after=3", signing);
        db.update("UPDATE listing_signing_registration SET status='APPROVED',registration_revision=2 WHERE signing_id=?", signing);
        assertThat(facts.matches(exact)).isTrue();

        db.update("UPDATE listing_transfer_submission SET content_digest=? WHERE submission_id=?", changed, submission);
        assertThat(facts.matches(exact)).isFalse();
        db.update("UPDATE listing_transfer_submission SET content_digest=? WHERE submission_id=?", hash, submission);
        addSubmission(db, id(), signing, approval, hold, 3, "fixture-newer", changed);
        assertThat(facts.matches(exact)).isFalse();
        db.update("DELETE FROM listing_transfer_submission WHERE request_id='fixture-newer'");
        assertThat(facts.matches(exact)).isTrue();

        db.update("UPDATE listing_info SET version=6 WHERE id=11");
        assertThat(facts.matches(exact)).isFalse();
        db.update("UPDATE listing_info SET version=5 WHERE id=11");
        addReturn(db, submission, signing, hash, "fixture-return");
        assertThat(facts.matches(exact)).isFalse();
        db.update("DELETE FROM listing_transfer_return WHERE submission_id=?", submission);
        assertThat(facts.matches(exact)).isTrue();
        db.update("""
                INSERT INTO listing_transfer_termination(termination_id,listing_id,signing_id,approval_id,released_hold_id,
                  revision_before,revision_after,actor_user_id,request_id,request_hash,reason,terminated_ms)
                VALUES (?,11,?,?,?,2,3,776,'fixture-terminate',?,'合成终止',5684)
                """, id(), signing, approval, hold, hash);
        assertThat(facts.matches(exact)).isFalse();
        assertThat(reader.queryForObject("SELECT COUNT(*) FROM listing_transfer_completion", Integer.class)).isOne();
    }

    private static String addReturn(JdbcTemplate db, String submission, String signing, byte[] hash, String request) {
        String id = id();
        db.update("""
                INSERT INTO listing_transfer_return(return_id,listing_id,signing_id,submission_id,evidence_revision,
                  actor_user_id,request_id,request_hash,reason,returned_ms)
                VALUES (?,11,?,?,2,776,?,?,'合成退回',5683)
                """, id, signing, submission, request, hash);
        return id;
    }

    private static void addSubmission(JdbcTemplate db, String submission, String signing, String approval,
                                      String hold, long revision, String request, byte[] digest) {
        db.update("""
                INSERT INTO listing_transfer_submission(submission_id,listing_id,signing_id,approval_id,hold_id,signing_revision,
                   evidence_revision,actor_user_id,broker_id,request_id,request_hash,content_digest,reported_transfer_ms,evidence_note,
                   revision_reason,submitted_ms)
                VALUES (?,11,?,?,?,2,?,123,41,?,?,?,5678,'合成提交材料','内部',5681)
                """, submission, signing, approval, hold, revision, request, digest, digest);
    }

    private Subject subject(long listing, long version, long owner, String basis) {
        return new Subject(nonce, assignment, 1, 1, 1, ZERO_HASH, 5, 8, owner, 9, DRAFT, 2, ZERO_HASH,
                DECISION, 6, 1, listing, version, basis);
    }

    private static String id() { return UUID.randomUUID().toString(); }
}
