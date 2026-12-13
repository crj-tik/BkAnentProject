package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzRpcOperation;
import com.bkanent.common.authz.ListingHandoffTransferRpc;
import com.bkanent.common.listing.ListingCompletedTransferBasis;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/** 合成同一套房的权威过户链；仅演习 profile 装入真正 Listing 签发实现。 */
final class HandoffTransferListingFixture {
    private static final String COMPLETION = new UUID(1, 6).toString();
    static final String BASIS = ListingCompletedTransferBasis.of(1, 1, COMPLETION, 5678);

    private final JdbcTemplate writer;
    private final JdbcTemplate reader;
    private final JdbcTemplate nonces;

    HandoffTransferListingFixture(boolean mysql, long owner) {
        if (mysql) {
            var port = Integer.parseInt(Objects.requireNonNull(System.getenv("BK_HANDOFF_MATERIAL_TEST_PORT")));
            if (port <= 1024 || port > 65535) throw new IllegalStateException("隔离过户库端口无效");
            String url = "jdbc:mysql://127.0.0.1:" + port + "/bk_listing?sslMode=DISABLED"
                    + "&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
            writer = connect(url, "bk_transfer_chain_fixture", "BK_TRANSFER_CHAIN_FIXTURE_SECRET");
            reader = connect(url, "bk_transfer_chain_reader", "BK_TRANSFER_CHAIN_READ_SECRET");
            nonces = connect(url, "bk_transfer_chain_nonce", "BK_TRANSFER_CHAIN_NONCE_SECRET");
            if (!Objects.equals(reader.queryForObject("SELECT nonce FROM bk_transfer_chain_probe_marker", String.class),
                    Objects.requireNonNull(System.getenv("BK_TRANSFER_CHAIN_MARKER")))) {
                throw new IllegalStateException("过户链只能写专用隔离库");
            }
        } else {
            var data = new org.h2.jdbcx.JdbcDataSource();
            data.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
            writer = reader = nonces = new JdbcTemplate(data);
            writer.execute("""
                    CREATE TABLE listing_info (id BIGINT PRIMARY KEY, broker_id BIGINT, owner_user_id BIGINT,
                        owner_customer_id BIGINT, title VARCHAR(64), address VARCHAR(64), layout VARCHAR(64),
                        area DECIMAL(10,2), total_price DECIMAL(16,6), status VARCHAR(32), version BIGINT,
                        deleted INT DEFAULT 0)
                    """);
            writer.execute("CREATE TABLE a2a_request_nonce (nonce CHAR(43) PRIMARY KEY, expires_at BIGINT NOT NULL)");
            var root = Files.isDirectory(Path.of("sql/migrations")) ? Path.of(".") : Path.of("..");
            for (String migration : List.of("20261209_listing_primary_signing", "20261209_listing_signing_approval",
                    "20261209_listing_transfer_submission", "20261209_listing_transfer_completion",
                    "20261209_listing_signing_cancellation", "20261210_listing_transfer_return",
                    "20261210_listing_transfer_termination")) {
                new ResourceDatabasePopulator(new FileSystemResource(root.resolve("sql/migrations/" + migration + ".sql"))).execute(data);
            }
        }
        if (writer.queryForObject("SELECT COUNT(*) FROM listing_info", Integer.class) != 0) {
            throw new IllegalStateException("合成过户必须从空 Listing 库开始");
        }
        seed(owner);
    }

    private static JdbcTemplate connect(String url, String user, String secretName) {
        return new JdbcTemplate(new DriverManagerDataSource(url, user, Objects.requireNonNull(System.getenv(secretName))));
    }

    ListingHandoffTransferRpc issuer(KeyPair auth, KeyPair marketing, KeyPair listing, String authId, String marketingId,
            String listingId, Set<AuthzRpcOperation> acl, Clock clock) throws ReflectiveOperationException {
        var fixture = Class.forName("com.bkanent.listing.source.ListingHandoffTransferIssuer");
        return (ListingHandoffTransferRpc) fixture.getConstructor(JdbcTemplate.class, JdbcTemplate.class, Map.class,
                Map.class, Set.class, String.class, PrivateKey.class, PublicKey.class, Clock.class)
                .newInstance(reader, nonces, Map.of(authId, auth.getPublic()), Map.of(marketingId, marketing.getPublic()),
                        acl, listingId, listing.getPrivate(), listing.getPublic(), clock);
    }

    int consumed() {
        return reader.queryForObject("SELECT COUNT(*) FROM a2a_request_nonce", Integer.class);
    }

    void listingVersion(long value) {
        writer.update("UPDATE listing_info SET version=? WHERE id=1", value);
    }

    private void seed(long owner) {
        String draft = new UUID(1, 1).toString(), signing = new UUID(1, 2).toString(), hold = new UUID(1, 3).toString();
        String approval = new UUID(1, 4).toString(), submission = new UUID(1, 5).toString();
        byte[] hash = new byte[32];
        writer.update("""
                INSERT INTO listing_info(id,broker_id,owner_user_id,owner_customer_id,title,address,layout,area,total_price,status,version)
                VALUES (1,17,?,901,'合成房源','合成地址','四室',200,900,'SOLD',1)
                """, owner);
        writer.update("""
                INSERT INTO listing_signing_draft(draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,
                  actor_user_id,broker_id,request_id,created_ms) VALUES (?,1,1,9,901,?,17,'chain-draft',1)
                """, draft, owner);
        writer.update("""
                INSERT INTO listing_signing_registration(signing_id,draft_id,initial_hold_id,actor_user_id,request_id,
                  request_hash,signed_at_ms,declared_price_yuan,declared_evidence,buyer_attestation_id,buyer_identity_revision,
                  seller_attestation_id,seller_identity_revision,registered_ms,status,registration_revision)
                VALUES (?,?,?,?,'chain-sign',?,1,100,'合成内部材料',?,1,?,1,1,'APPROVED',2)
                """, signing, draft, hold, owner, hash, draft, draft);
        writer.update("INSERT INTO listing_signing_primary_hold(listing_id,hold_id,signing_id,held_ms) VALUES (1,?,?,1)", hold, signing);
        writer.update("""
                INSERT INTO listing_signing_approval(approval_id,listing_id,signing_id,hold_id,actor_user_id,request_id,
                  request_hash,revision_before,revision_after,facts_revision,listing_version,version_digest,reason,approved_ms)
                VALUES (?,1,?,?,775,'chain-approve',?,1,2,1,1,?,'合成内部审核',1234)
                """, approval, signing, hold, hash, hash);
        writer.update("""
                INSERT INTO listing_transfer_submission(submission_id,listing_id,signing_id,approval_id,hold_id,signing_revision,
                   evidence_revision,actor_user_id,broker_id,request_id,request_hash,content_digest,reported_transfer_ms,evidence_note,
                   revision_reason,submitted_ms)
                VALUES (?,1,?,?,?,2,2,?,17,'chain-transfer',?,?,5678,'合成提交材料','内部',5681)
                """, submission, signing, approval, hold, owner, hash, hash);
        writer.update("""
                INSERT INTO listing_transfer_completion(completion_id,listing_id,signing_id,approval_id,hold_id,signing_revision,
                  submission_id,evidence_revision,content_digest,actor_user_id,request_id,request_hash,reason,transferred_ms,confirmed_ms)
                VALUES (?,1,?,?,?,2,?,2,?,776,'chain-complete',?,'合成内部完成',5678,5682)
                """, COMPLETION, signing, approval, hold, submission, hash, hash);
    }
}
