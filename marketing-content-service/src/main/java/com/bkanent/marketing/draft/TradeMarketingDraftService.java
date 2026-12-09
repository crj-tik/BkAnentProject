package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.listing.ListingMarketingCandidateCheckInput;
import com.bkanent.common.listing.ListingRef;
import com.bkanent.marketing.service.MarketingCandidateReadClient;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

@Service
public class TradeMarketingDraftService {
    private static final String WRITE = "marketing.draft.write.own";
    private static final String SHOWCASE = "SHOWCASE";
    private static final String CASE = "COMPLETED_CASE";
    private static final String PREFIX = "mtd-";
    private static final String ID_PATTERN = "mtd-[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}";
    private static final String REVISION_SELECT = """
            SELECT r.draft_id,r.revision,r.source_system,r.source_id,r.marketing_use,r.listing_version,r.basis_ref,
                   r.title,r.body,r.content_digest,r.saved_ms,r.request_hash
            FROM marketing_trade_draft_revision r
            JOIN marketing_trade_draft d ON d.draft_id=r.draft_id AND d.actor_user_id=r.actor_user_id
            """;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final MarketingCandidateReadClient candidates;

    public TradeMarketingDraftService(JdbcTemplate jdbc, PlatformTransactionManager tx, MarketingCandidateReadClient candidates) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(tx);
        this.candidates = candidates;
    }

    public DraftView save(SaveRequest input) {
        long actor = actor();
        if (input == null || input.candidate() == null || input.requestId() == null
                || !input.requestId().matches("[A-Za-z0-9._:-]{1,96}") || input.expectedRevision() == null
                || input.expectedRevision() == Long.MAX_VALUE
                || (input.draftId() == null ? input.expectedRevision() != 0
                : !input.draftId().matches(ID_PATTERN) || input.expectedRevision() < 1)) throw invalid();
        var exact = input.candidate();
        if (!SHOWCASE.equals(exact.marketingUse()) && !CASE.equals(exact.marketingUse())) throw invalid();
        if (!"legacy-local".equals(exact.listingRef().sourceSystem()) || !exact.listingRef().sourceId().matches("[1-9][0-9]{0,18}")) {
            throw invalid();
        }
        String requestMaterial = String.join("\n", "trade-marketing-save:v2", input.draftId() == null ? "" : input.draftId(),
                input.expectedRevision().toString(), exact.listingRef().sourceSystem(), exact.listingRef().sourceId(),
                exact.marketingUse(), exact.expectedListingVersion(), exact.expectedBasisRef());
        byte[] hash = bytes(digest(requestMaterial));
        var observed = input.draftId() == null ? null : readHead(input.draftId(), actor, false);
        var previous = byRequest(actor, input.requestId());
        if (previous != null) return replay(previous, hash, actor);
        if (observed != null) {
            ensureEditable(observed, input);
            if (observed.revision() != input.expectedRevision()) throw conflict();
        }

        // Network evidence must be obtained before taking a draft database lock. Only a private draft results.
        var checked = candidates.check(exact);
        if (checked == null || !checked.listingRef().equals(exact.listingRef()) || !checked.marketingUse().equals(exact.marketingUse())
                || !checked.listingVersion().equals(exact.expectedListingVersion()) || !checked.basisRef().equals(exact.expectedBasisRef())) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }

        try {
            return Objects.requireNonNull(transaction.execute(tx -> {
                ensureActor(actor);
                var head = input.draftId() == null ? null : readHead(input.draftId(), actor, true);
                var repeated = byRequest(actor, input.requestId());
                if (repeated != null) return replay(repeated, hash, actor);
                if (head != null) {
                    ensureEditable(head, input);
                    if (head.revision() != input.expectedRevision()) throw conflict();
                }
                String id = head == null ? PREFIX + UUID.randomUUID() : input.draftId();
                long revision = input.expectedRevision() + 1;
                long now = System.currentTimeMillis();
                var template = template(exact.marketingUse());
                String content = digest(String.join("\n", "trade-marketing-content:v2", checked.listingRef().sourceSystem(),
                        checked.listingRef().sourceId(), checked.marketingUse(), checked.listingVersion(), checked.basisRef(),
                        template.title(), template.body()));
                if (head == null) {
                    jdbc.update("""
                            INSERT INTO marketing_trade_draft(draft_id,actor_user_id,source_system,source_id,marketing_use,current_revision)
                            VALUES (?,?,?,?,?,1)
                            """, id, actor, checked.listingRef().sourceSystem(), checked.listingRef().sourceId(), checked.marketingUse());
                } else {
                    int updated = jdbc.update("""
                        UPDATE marketing_trade_draft SET current_revision=?,marketing_use=?
                        WHERE draft_id=? AND actor_user_id=? AND current_revision=?
                        """, revision, checked.marketingUse(), id, actor, head.revision());
                    if (updated != 1) throw conflict();
                }
                jdbc.update("""
                        INSERT INTO marketing_trade_draft_revision(draft_id,revision,actor_user_id,request_id,request_hash,
                            source_system,source_id,marketing_use,listing_version,basis_ref,title,body,content_digest,saved_ms)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """, id, revision, actor, input.requestId(), hash, checked.listingRef().sourceSystem(),
                        checked.listingRef().sourceId(), checked.marketingUse(), checked.listingVersion(), checked.basisRef(),
                        template.title(), template.body(), bytes(content), now);
                ensureActor(actor);
                return new DraftView(id, revision, checked.listingRef(), checked.marketingUse(), checked.listingVersion(),
                        checked.basisRef(), template.title(), template.body(), content, Instant.ofEpochMilli(now), "DRAFT", false);
            }));
        } catch (DuplicateKeyException race) {
            // A first-save loser rolls back its temporary parent. Return only the committed matching original receipt.
            var committed = byRequest(actor, input.requestId());
            if (committed != null) return replay(committed, hash, actor);
            throw conflict();
        }
    }

    public DraftView read(String id, Long revision) {
        long actor = actor();
        if (id == null || !id.matches(ID_PATTERN) || revision != null && revision <= 0) throw invalid();
        var rows = revision == null ? jdbc.query(REVISION_SELECT + """
                WHERE d.actor_user_id=? AND d.draft_id=? AND r.revision=d.current_revision
                """, TradeMarketingDraftService::row, actor, id) : jdbc.query(REVISION_SELECT + """
                WHERE d.actor_user_id=? AND d.draft_id=? AND r.revision=?
                """, TradeMarketingDraftService::row, actor, id, revision);
        ensureActor(actor);
        if (rows.size() != 1) throw denied();
        return rows.get(0).view();
    }

    private Head readHead(String id, long actor, boolean locked) {
        var rows = jdbc.query("""
                SELECT source_system,source_id,marketing_use,current_revision FROM marketing_trade_draft
                WHERE actor_user_id=? AND draft_id=?
                """ + (locked ? " FOR UPDATE" : ""), (r, n) -> new Head(new ListingRef(r.getString(1), r.getString(2)),
                r.getString(3), r.getLong(4)), actor, id);
        if (rows.size() != 1) throw denied();
        return rows.get(0);
    }

    private static void ensureEditable(Head head, SaveRequest input) {
        if (!head.ref().equals(input.candidate().listingRef())
                || CASE.equals(head.use()) && !CASE.equals(input.candidate().marketingUse())) throw conflict();
    }

    private Stored byRequest(long actor, String requestId) {
        var rows = jdbc.query(REVISION_SELECT + """
                WHERE d.actor_user_id=? AND r.request_id=?
                """, TradeMarketingDraftService::row, actor, requestId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static Stored row(java.sql.ResultSet r, int n) throws java.sql.SQLException {
        return new Stored(new DraftView(r.getString(1), r.getLong(2), new ListingRef(r.getString(3), r.getString(4)),
                r.getString(5), r.getString(6), r.getString(7), r.getString(8), r.getString(9),
                HexFormat.of().formatHex(r.getBytes(10)), Instant.ofEpochMilli(r.getLong(11)), "DRAFT", false), r.getBytes(12));
    }

    private static DraftView replay(Stored stored, byte[] hash, long actor) {
        ensureActor(actor);
        if (!MessageDigest.isEqual(hash, stored.requestHash())) throw conflict();
        return stored.view();
    }

    private static Template template(String use) {
        if (SHOWCASE.equals(use)) return new Template("签约样板·内部草稿",
                "历史签约流程示例，仅供内部草拟。本房源不作为在售房对外宣传，不接受购买咨询或带看预约。");
        return new Template("已成交案例·内部草稿",
                "历史成交与过户流程示例，仅供内部草拟。本房源已完成过户，不在售、不接受购买咨询或带看预约。");
    }

    private static long actor() {
        AuthzRequestScope.requireOperation(WRITE);
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("listing.read.all") ? "listing.read.all" : "listing.read");
        return AuthzRequestScope.actorId();
    }
    private static void ensureActor(long actor) { if (actor() != actor) throw denied(); }
    private static String digest(String content) { return AuthzCanonicalHash.bodyHash(content.getBytes(StandardCharsets.UTF_8)); }
    private static byte[] bytes(String hash) { return HexFormat.of().parseHex(hash); }
    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }

    public record SaveRequest(String requestId, String draftId, Long expectedRevision, ListingMarketingCandidateCheckInput candidate) { }
    public record DraftView(String draftId, long revision, ListingRef listingRef, String marketingUse, String listingVersion,
                            String basisRef, String title, String body, String contentDigest, Instant savedAt, String status,
                            boolean publishable) { }
    private record Template(String title, String body) { }
    private record Head(ListingRef ref, String use, long revision) { }
    private record Stored(DraftView view, byte[] requestHash) { }
}
