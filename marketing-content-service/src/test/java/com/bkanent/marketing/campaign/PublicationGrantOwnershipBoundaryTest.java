package com.bkanent.marketing.campaign;

import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSnapshot;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.RequestBinding;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import static com.bkanent.marketing.campaign.PublicationGrantOwnershipBoundary.*;
import static com.bkanent.marketing.campaign.PublicationWorkGrantLedger.CHANNEL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PublicationGrantOwnershipBoundaryTest {
    private static final Instant AT = Instant.parse("2026-12-14T08:00:00Z");
    private static final UUID WORK = UUID.fromString("03ad5a47-c401-4f85-96f0-db31978c4ef1");
    private static final UUID GRANT = UUID.fromString("e4b23685-cf58-473f-8f1f-b97dd4089f6c");
    private static final WorkKey SCOPE = new WorkKey(31, WORK);
    private static final GrantRequest CREATE = new GrantRequest(WORK, 13, CHANNEL, null, null, "仅备注");
    private static final RevokeRequest REVOKE = new RevokeRequest(WORK, GRANT);

    @Test
    void onlyCurrentHolderCanGrantAndRevokeEvenWhenOriginalHolderChanges() throws Exception {
        var f = new Fixture();
        f.evidence = known(11, 1, null);
        try (var scope = f.signed(11, false, 31)) {
            assertThat(f.boundary.grant(CREATE)).isEqualTo(GRANT);
        }
        assertThat(f.created.actorUserId()).isEqualTo(11);
        assertThat(f.created.ownership().sourceRef()).isEqualTo("verified-fixture-evidence");
        assertThat(f.created.ownership().version()).isEqualTo(1);

        f.evidence = known(12, 2, null);
        try (var scope = f.signed(11, true, 31)) {
            denied(() -> f.boundary.grant(CREATE));
            denied(() -> f.boundary.revoke(REVOKE));
        }
        assertThat(f.revoked).isNull();
        assertThat(f.grantReads).isZero();
        try (var scope = f.signed(12, false, 31)) {
            assertThat(f.boundary.revoke(REVOKE)).isTrue();
        }
        assertThat(f.revoked.actorUserId()).isEqualTo(12);
        assertThat(f.revoked.ownership().version()).isEqualTo(2);
        assertThat(f.revoked.target().grantId()).isEqualTo(GRANT);
    }

    @Test
    void deniesMissingUnverifiedWrongTenantAndExpiredFactsWithoutWrites() throws Exception {
        var f = new Fixture();
        assertThat(assertThrows(AuthzException.class, () -> f.boundary.grant(CREATE)).code())
                .isEqualTo(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        assertThat(f.ownerReads).isZero();
        try (var scope = f.signed(12, true, 31)) {
            denied(() -> f.boundary.grant(CREATE));
            f.evidence = new OwnershipEvidence(SCOPE, 12, 2, "unconfirmed", AT.minusSeconds(1), null,
                    Verification.UNVERIFIED);
            denied(() -> f.boundary.grant(CREATE));
            f.evidence = new OwnershipEvidence(new WorkKey(32, WORK), 12, 2, "other-company",
                    AT.minusSeconds(1), null, Verification.VERIFIED);
            denied(() -> f.boundary.grant(CREATE));
            f.evidence = known(12, 2, AT.plusNanos(200));
            f.now = AT.plusNanos(500);
            denied(() -> f.boundary.grant(CREATE));
            denied(() -> f.boundary.revoke(REVOKE));
        }
        assertThat(f.created).isNull();
        assertThat(f.revoked).isNull();
        assertThat(f.grantReads).isZero();
    }

    @Test
    void deniesCrossWorkGrantAndRechecksExpiryAfterGrantLock() throws Exception {
        var f = new Fixture();
        f.evidence = known(12, 3, AT.plusMillis(1));
        f.target = new GrantTarget(GRANT, new WorkKey(31, UUID.randomUUID()), CHANNEL);
        try (var scope = f.signed(12, false, 31)) {
            denied(() -> f.boundary.revoke(REVOKE));
            f.target = new GrantTarget(GRANT, SCOPE, CHANNEL);
            f.afterLock = () -> f.now = AT.plusMillis(1);
            denied(() -> f.boundary.revoke(REVOKE));
        }
        assertThat(f.ownerReads).isEqualTo(2);
        assertThat(f.grantReads).isEqualTo(2);
        assertThat(f.revoked).isNull();
    }

    private static OwnershipEvidence known(long actor, long version, Instant expires) {
        return new OwnershipEvidence(SCOPE, actor, version, "verified-fixture-evidence",
                AT.minusSeconds(1), expires, Verification.VERIFIED);
    }

    private static void denied(Runnable work) {
        assertThat(assertThrows(AuthzException.class, work::run).code()).isEqualTo(AuthzErrorCode.PERMISSION_DENIED);
    }

    private static final class Fixture implements LockedOwnershipSource, ScopedMutationStore {
        private static final String KEY = "auth-fixture";
        private static final String PATH = "/fixture/market-rights";
        private static final String TOKEN = "fixture-token";
        private static final String SERVICE = "marketing-content-service";
        private static final byte[] BODY = new byte[0];
        private static final String NONCE = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);

        private final KeyPair key;
        private Instant now = AT;
        private OwnershipEvidence evidence;
        private GrantTarget target = new GrantTarget(GRANT, SCOPE, CHANNEL);
        private Runnable afterLock = () -> { };
        private AuthorizedGrant created;
        private AuthorizedRevocation revoked;
        private int ownerReads;
        private int grantReads;
        private boolean inside;
        private final PublicationGrantOwnershipBoundary boundary;

        private Fixture() throws Exception {
            key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            boundary = new PublicationGrantOwnershipBoundary(this, this, new Clock() {
                @Override public Instant instant() { return now; }
                @Override public ZoneId getZone() { return ZoneOffset.UTC; }
                @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
            });
        }

        @Override
        public <T> Optional<T> withCurrentLocked(WorkKey work, Function<OwnershipEvidence, T> mutation) {
            ownerReads++;
            assertThat(work).isEqualTo(SCOPE);
            if (evidence == null) return Optional.empty();
            inside = true;
            try {
                return Optional.of(mutation.apply(evidence));
            } finally {
                inside = false;
            }
        }

        @Override
        public UUID create(AuthorizedGrant command) {
            assertThat(inside).isTrue();
            created = command;
            return GRANT;
        }

        @Override
        public Optional<GrantTarget> lockExactGrant(WorkKey work, UUID grantId) {
            assertThat(inside).isTrue();
            assertThat(work).isEqualTo(SCOPE);
            assertThat(grantId).isEqualTo(GRANT);
            grantReads++;
            afterLock.run();
            return Optional.of(target);
        }

        @Override
        public boolean revoke(AuthorizedRevocation command) {
            assertThat(inside).isTrue();
            revoked = command;
            return true;
        }

        private AuthzRequestScope.Scope signed(long actor, boolean admin, long company) {
            Instant now = Instant.now();
            long issued = now.getEpochSecond();
            String actorId = Long.toString(actor);
            String digest = AuthzCanonicalHash.bodyHash(BODY);
            var identities = Map.of(AuthzContract.COMPANY_IDENTITY, company);
            var binding = new RequestBinding("gateway", SERVICE, "POST", PATH, PATH, List.of(), "ownership-fixture",
                    null, null, digest, digest, NONCE, issued, issued + 60);
            var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actorId, 1, 1, admin, List.of(),
                    null, identities, AuthzContract.ALGORITHM, KEY, null), key.getPrivate());
            String hash = AuthzCanonicalHash.snapshotHash(snapshot);
            var context = AuthzSignature.sign(new AuthorizationContext(actorId, 1, 0, hash, List.of(),
                    SERVICE, binding.requestId(), null, null, digest, AuthzCanonicalHash.resolveRequestHash(TOKEN, binding),
                    NONCE, issued, issued + 60, issued + 300, identities, AuthzContract.ALGORITHM, KEY, null), key.getPrivate());
            var freshness = AuthzSignature.sign(new AuthzFreshness(actorId, 1, 0, AuthorizationStatus.ACTIVE, hash,
                    issued, issued + 30, NONCE, AuthzContract.ALGORITHM, KEY, null), key.getPrivate());
            return AuthzRequestScope.verifyAndOpen(new AuthzResponse(snapshot, context, freshness), binding, TOKEN,
                    SERVICE, "POST", PATH, null, BODY, Map.of(KEY, key.getPublic()), now);
        }
    }
}
