package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.listing.authorization.ListingSigningBrokerPairClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Service
public class ListingSigningCollaborationService {
    private static final Duration INVITATION_LIFETIME = Duration.ofHours(24);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ListingSigningBrokerPairClient auth;
    private final Clock clock;
    private final boolean enabled;

    @org.springframework.beans.factory.annotation.Autowired
    public ListingSigningCollaborationService(JdbcTemplate jdbc, PlatformTransactionManager tx, ListingSigningBrokerPairClient auth,
            @Value("${listing.signing-collaboration.enabled:false}") boolean enabled) {
        this(jdbc, tx, auth, enabled, Clock.systemUTC());
    }

    ListingSigningCollaborationService(JdbcTemplate jdbc, PlatformTransactionManager tx, ListingSigningBrokerPairClient auth,
                                      boolean enabled, Clock clock) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(tx);
        this.auth = auth;
        this.enabled = enabled;
        this.clock = clock;
    }

    public View invite(long listingId, Invite input) {
        var actor = actor();
        AuthzRequestScope.requireOperation(SigningBrokerPair.INVITE);
        if (listingId <= 0 || input == null || input.buyerUserId() == null || input.buyerUserId() <= 0
                || input.expectedListingVersion() == null || input.expectedListingVersion() < 0 || input.requestId() == null
                || !input.requestId().matches("[A-Za-z0-9._:-]{1,96}")) throw invalid();
        if (input.buyerUserId() == actor.user()) throw denied();

        // 先核当前房源归属，不能借发起接口查询其他公司的人员。
        var before = listing(listingId, false);
        requireSeller(before, actor.user());
        if (!before.version().equals(input.expectedListingVersion())) throw conflict();
        var pair = auth.check(new SigningBrokerPair.Request(listingId, before.version(), input.buyerUserId(), true));
        return Objects.requireNonNull(tx.execute(status -> {
            var current = listing(listingId, true);
            AuthzRequestScope.requireOperation(SigningBrokerPair.INVITE);
            requireSeller(current, actor.user());
            if (!current.equals(before)) throw conflict();
            checkPair(pair, actor, true);
            var previous = byRequest(actor.user(), input.requestId());
            if (previous != null) {
                if (previous.listing() != listingId || previous.buyer() != input.buyerUserId()) throw conflict();
                requireCurrent(previous, current, pair);
                return view(previous);
            }
            long created = clock.millis();
            var row = new Collaboration(UUID.randomUUID(), listingId, current.version(), current.sellerProfile(),
                    actor.user(), input.buyerUserId(), pair.sellerBrokerId(), pair.buyerBrokerId(),
                    pair.companyId(), created, created + INVITATION_LIFETIME.toMillis());
            // 此表只记协作。没有签约登记、主位、客户档案写入或对外通知。
            try {
                jdbc.update("""
                        INSERT INTO listing_signing_collaboration(collaboration_id,listing_id,listing_version,seller_profile_id,
                            seller_user_id,buyer_user_id,seller_broker_id,buyer_broker_id,company_id,request_id,created_ms,expires_ms)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                        """, row.id().toString(), row.listing(), row.listingVersion(), row.sellerProfile(), row.seller(), row.buyer(),
                        row.sellerBroker(), row.buyerBroker(), row.company(), input.requestId(), row.created(), row.expires());
            } catch (DuplicateKeyException race) {
                throw conflict();
            }
            return view(row);
        }));
    }

    public View read(long listingId, UUID id) {
        var actor = actor();
        if (listingId <= 0 || id == null) throw invalid();
        // 精确参与人和公司先进入查询条件；同店、管理员身份都不是本笔读取授权。
        var rows = jdbc.query(SELECT + """
                WHERE collaboration_id=? AND listing_id=? AND company_id=? AND (seller_user_id=? OR buyer_user_id=?)
                """, this::map, id.toString(), listingId, actor.company(), actor.user(), actor.user());
        if (rows.isEmpty()) throw denied();
        var row = rows.get(0);
        boolean seller = row.seller() == actor.user();
        String operation = seller ? SigningBrokerPair.INVITE : SigningBrokerPair.RECEIVE;
        AuthzRequestScope.requireOperation(operation);
        if (clock.millis() >= row.expires()) throw expired();
        var pair = auth.check(new SigningBrokerPair.Request(listingId, row.listingVersion(),
                seller ? row.buyer() : row.seller(), seller));
        return Objects.requireNonNull(tx.execute(status -> {
            var current = listing(listingId, true);
            AuthzRequestScope.requireOperation(operation);
            checkPair(pair, actor, seller);
            requireCurrent(row, current, pair);
            return view(row);
        }));
    }

    private void requireCurrent(Collaboration row, Listing current, SigningBrokerPair.Receipt pair) {
        if (clock.millis() >= row.expires()) throw expired();
        if (row.company() != pair.companyId() || row.sellerBroker() != pair.sellerBrokerId()
                || row.buyerBroker() != pair.buyerBrokerId()) throw denied();
        if (!Objects.equals(current.version(), row.listingVersion()) || !Objects.equals(current.sellerProfile(), row.sellerProfile())
                || !Objects.equals(current.owner(), row.seller()) || !current.active()) throw conflict();
    }

    private void checkPair(SigningBrokerPair.Receipt pair, Actor actor, boolean seller) {
        pair.requireLive(Instant.now());
        if (actor.company() != pair.companyId() || actor.broker() != (seller ? pair.sellerBrokerId() : pair.buyerBrokerId())) {
            throw denied();
        }
    }

    private Actor actor() {
        if (!enabled) throw denied();
        long user = AuthzRequestScope.actorId();
        long broker = AuthzRequestScope.requireBrokerIdentity();
        Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        if (company == null) throw denied();
        return new Actor(user, broker, company);
    }

    private Listing listing(long id, boolean lock) {
        var rows = jdbc.query("""
                SELECT version, owner_customer_id, owner_user_id, status, deleted FROM listing_info WHERE id=?
                """ + (lock ? " FOR UPDATE" : ""), (r, n) -> new Listing(r.getObject(1, Long.class), r.getObject(2, Long.class),
                r.getObject(3, Long.class), "ON_SALE".equals(r.getString(4)) && Integer.valueOf(0).equals(r.getObject(5, Integer.class))), id);
        if (rows.isEmpty()) throw denied();
        return rows.get(0);
    }

    private static void requireSeller(Listing listing, long user) {
        // 这一新入口只接受已确认的平台用户归属，不用旧经纪号推定组织和业主。
        if (!listing.active() || !Objects.equals(listing.owner(), user) || listing.version() == null
                || listing.sellerProfile() == null || listing.sellerProfile() <= 0) throw denied();
    }

    private static final String SELECT = """
            SELECT collaboration_id,listing_id,listing_version,seller_profile_id,seller_user_id,buyer_user_id,
                   seller_broker_id,buyer_broker_id,company_id,created_ms,expires_ms FROM listing_signing_collaboration
            """;
    private Collaboration byRequest(long actor, String requestId) {
        var rows = jdbc.query(SELECT + "WHERE seller_user_id=? AND request_id=?", this::map, actor, requestId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Collaboration map(java.sql.ResultSet r, int n) throws java.sql.SQLException {
        return new Collaboration(UUID.fromString(r.getString(1)), r.getLong(2), r.getLong(3), r.getLong(4),
                r.getLong(5), r.getLong(6), r.getLong(7), r.getLong(8), r.getLong(9), r.getLong(10), r.getLong(11));
    }

    private static View view(Collaboration row) {
        return new View(row.id(), row.listing(), row.listingVersion(), 1,
                Instant.ofEpochMilli(row.created()), Instant.ofEpochMilli(row.expires()), "AWAITING_CONFIRMATIONS");
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    private static AuthzException expired() { return new AuthzException(AuthzErrorCode.EXPIRED); }

    public record Invite(Long buyerUserId, Long expectedListingVersion, String requestId) {}
    public record View(UUID collaborationId, long listingId, long listingVersion, long collaborationVersion,
                       Instant createdAt, Instant expiresAt, String status) {}
    private record Actor(long user, long broker, long company) {}
    private record Listing(Long version, Long sellerProfile, Long owner, boolean active) {}
    private record Collaboration(UUID id, long listing, long listingVersion, long sellerProfile, long seller, long buyer,
                                 long sellerBroker, long buyerBroker, long company, long created, long expires) {}
}
