package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.listing.authorization.ListingSigningBrokerPairClient;
import com.bkanent.listing.customer.ListingSigningIdentityClient;
import com.bkanent.common.rag.ListingSigningBuyerRequest;
import com.bkanent.common.rpc.ListingSigningIdentityReceipt;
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
    private static final long INVITATION_VERSION = 1;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ListingSigningBrokerPairClient auth;
    private final ListingSigningIdentityClient identities;
    private final Clock clock;
    private final boolean enabled;

    @org.springframework.beans.factory.annotation.Autowired
    public ListingSigningCollaborationService(JdbcTemplate jdbc, PlatformTransactionManager tx, ListingSigningBrokerPairClient auth,
            ListingSigningIdentityClient identities, @Value("${listing.signing-collaboration.enabled:false}") boolean enabled) {
        this(jdbc, tx, auth, identities, enabled, Clock.systemUTC());
    }

    ListingSigningCollaborationService(JdbcTemplate jdbc, PlatformTransactionManager tx, ListingSigningBrokerPairClient auth,
                                      ListingSigningIdentityClient identities, boolean enabled, Clock clock) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(tx);
        this.auth = auth;
        this.identities = identities;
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

    public BuyerConfirmation confirmBuyer(long listingId, UUID id, BuyerInput input) {
        var actor = actor();
        requireBuyerOperation();
        if (listingId <= 0 || id == null || input == null || input.buyerProfileId() == null
                || input.buyerProfileId() <= 0 || input.expectedCollaborationVersion() == null
                || input.expectedCollaborationVersion() <= 0 || input.requestId() == null
                || !input.requestId().matches("[A-Za-z0-9._:-]{1,96}")) throw invalid();
        var row = buyerCollaboration(listingId, id, actor, false);
        if (clock.millis() >= row.expires()) throw expired();
        if (input.expectedCollaborationVersion() != INVITATION_VERSION) throw conflict();
        if (input.buyerProfileId() == row.sellerProfile()) throw denied();
        var before = listing(listingId, false);
        requireListingBinding(row, before);
        var pair = auth.check(new SigningBrokerPair.Request(listingId, row.listingVersion(), row.seller(), false));
        checkPair(pair, actor, false);
        requireCurrent(row, before, pair);
        var verified = identities.verifyBuyer(input.requestId(), listingId, row.listingVersion(), id,
                INVITATION_VERSION, input.buyerProfileId());
        return Objects.requireNonNull(tx.execute(status -> {
            // 先锁房源再锁协作；等锁期间过期、房源换版或改绑，不写确认。
            var current = listing(listingId, true);
            var locked = buyerCollaboration(listingId, id, actor, true);
            if (!locked.equals(row)) throw conflict();
            requireBuyerOperation();
            checkPair(pair, actor, false);
            requireCurrent(locked, current, pair);
            if (Instant.now().getEpochSecond() >= verified.expiresAtEpochSecond()) throw expired();
            var proof = verified.buyer();
            var previous = confirmationFor(row);
            if (previous != null) {
                // 只回放同一请求和同一份仍有效的原核验证明，永不替换已确认的买方。
                if (!previous.request().equals(input.requestId()) || previous.profile() != input.buyerProfileId()
                        || !matches(previous, proof)) throw conflict();
                return buyerReceipt(row, previous.confirmed());
            }
            long now = clock.millis();
            try {
                jdbc.update("""
                        INSERT INTO listing_signing_buyer_confirmation(collaboration_id,collaboration_version,buyer_user_id,
                            buyer_profile_id,buyer_attestation_id,buyer_identity_revision,request_id,confirmed_ms)
                        VALUES (?,?,?,?,?,?,?,?)
                        """, id.toString(), INVITATION_VERSION, actor.user(), proof.profileId(),
                        proof.attestationId(), proof.identityRevision(), input.requestId(), now);
            } catch (DuplicateKeyException race) {
                throw conflict();
            }
            return buyerReceipt(row, now);
        }));
    }

    public BuyerConfirmation readBuyerConfirmation(long listingId, UUID id) {
        var actor = actor();
        requireBuyerOperation();
        if (listingId <= 0 || id == null) throw invalid();
        var row = buyerCollaboration(listingId, id, actor, false);
        if (clock.millis() >= row.expires()) throw expired();
        var before = listing(listingId, false);
        requireListingBinding(row, before);
        var pair = auth.check(new SigningBrokerPair.Request(listingId, row.listingVersion(), row.seller(), false));
        checkPair(pair, actor, false);
        var previous = confirmationFor(row);
        // 刷新不要求页面记住请求号，也不把历史凭据当作仍然有效的核验。
        var proof = previous == null ? null : identities.verifyBuyer(previous.request(), listingId,
                row.listingVersion(), id, INVITATION_VERSION, previous.profile());
        return Objects.requireNonNull(tx.execute(status -> {
            var current = listing(listingId, true);
            var locked = buyerCollaboration(listingId, id, actor, true);
            if (!locked.equals(row)) throw conflict();
            requireBuyerOperation();
            checkPair(pair, actor, false);
            requireCurrent(row, current, pair);
            if (!Objects.equals(previous, confirmationFor(row))) throw conflict();
            if (previous == null) return new BuyerConfirmation(row.id(), row.listing(), INVITATION_VERSION,
                    null, "BUYER_AWAITING_CONFIRMATION");
            if (Instant.now().getEpochSecond() >= proof.expiresAtEpochSecond()) throw expired();
            if (!matches(previous, proof.buyer())) throw conflict();
            return buyerReceipt(row, previous.confirmed());
        }));
    }

    private static boolean matches(Confirmed previous, ListingSigningIdentityReceipt.Party party) {
        return previous.profile() == party.profileId() && previous.attestation().equals(party.attestationId())
                && previous.revision() == party.identityRevision();
    }

    private Collaboration buyerCollaboration(long listingId, UUID id, Actor actor, boolean lock) {
        var rows = jdbc.query(SELECT + """
                WHERE collaboration_id=? AND listing_id=? AND company_id=? AND buyer_user_id=? AND buyer_broker_id=?
                """ + (lock ? " FOR UPDATE" : ""), this::map, id.toString(), listingId, actor.company(), actor.user(), actor.broker());
        if (rows.isEmpty()) throw denied();
        return rows.get(0);
    }

    private Confirmed confirmationFor(Collaboration row) {
        var rows = jdbc.query("""
                SELECT buyer_profile_id,buyer_attestation_id,buyer_identity_revision,request_id,confirmed_ms
                FROM listing_signing_buyer_confirmation WHERE collaboration_id=? AND collaboration_version=? AND buyer_user_id=?
                """, (r, n) -> new Confirmed(r.getLong(1), r.getString(2), r.getLong(3), r.getString(4), r.getLong(5)),
                row.id().toString(), INVITATION_VERSION, row.buyer());
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static void requireBuyerOperation() {
        AuthzRequestScope.requireOperation(SigningBrokerPair.RECEIVE);
        AuthzRequestScope.requireOperation(ListingSigningBuyerRequest.OPERATION);
        AuthzRequestScope.requireOperation(ListingSigningBuyerRequest.CUSTOMER_OPERATION);
    }

    private static BuyerConfirmation buyerReceipt(Collaboration row, long at) {
        return new BuyerConfirmation(row.id(), row.listing(), INVITATION_VERSION, Instant.ofEpochMilli(at), "BUYER_CONFIRMED");
    }

    private void requireCurrent(Collaboration row, Listing current, SigningBrokerPair.Receipt pair) {
        if (clock.millis() >= row.expires()) throw expired();
        if (row.company() != pair.companyId() || row.sellerBroker() != pair.sellerBrokerId()
                || row.buyerBroker() != pair.buyerBrokerId()) throw denied();
        requireListingBinding(row, current);
    }

    private static void requireListingBinding(Collaboration row, Listing current) {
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
        return new View(row.id(), row.listing(), row.listingVersion(), INVITATION_VERSION,
                Instant.ofEpochMilli(row.created()), Instant.ofEpochMilli(row.expires()), "AWAITING_CONFIRMATIONS");
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException invalid() { return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    private static AuthzException expired() { return new AuthzException(AuthzErrorCode.EXPIRED); }

    public record Invite(Long buyerUserId, Long expectedListingVersion, String requestId) {}
    public record View(UUID collaborationId, long listingId, long listingVersion, long collaborationVersion,
                       Instant createdAt, Instant expiresAt, String status) {}
    public record BuyerInput(Long buyerProfileId, Long expectedCollaborationVersion, String requestId) {}
    public record BuyerConfirmation(UUID collaborationId, long listingId, long collaborationVersion,
                                    Instant confirmedAt, String status) {}
    private record Confirmed(long profile, String attestation, long revision, String request, long confirmed) {}
    private record Actor(long user, long broker, long company) {}
    private record Listing(Long version, Long sellerProfile, Long owner, boolean active) {}
    private record Collaboration(UUID id, long listing, long listingVersion, long sellerProfile, long seller, long buyer,
                                 long sellerBroker, long buyerBroker, long company, long created, long expires) {}
}
