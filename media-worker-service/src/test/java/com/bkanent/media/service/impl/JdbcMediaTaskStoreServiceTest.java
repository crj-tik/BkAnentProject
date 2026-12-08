package com.bkanent.media.service.impl;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.model.MediaGenerateTaskRequest;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.media.config.MediaAuthorizationProperties;
import com.bkanent.media.model.MediaBackgroundPermit;
import com.bkanent.media.model.MediaImageItemResult;
import com.bkanent.media.model.MediaImageItemResult.Attempt;
import com.bkanent.media.model.MediaImageItemResult.Outcome;
import com.bkanent.media.model.MediaImageItemResult.Status;
import com.bkanent.media.model.MediaTaskContext.RegenerationSource;
import com.bkanent.media.service.MediaBackgroundPermitSigner;
import com.bkanent.media.service.MediaTaskStoreService.WorkerClaim;
import org.h2.jdbcx.JdbcDataSource;
import org.h2.tools.RunScript;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcMediaTaskStoreServiceTest {
    private static final String SHA = "a".repeat(64);
    private static final String OWNER = "73";
    private static final String AUTH_KEY = "test-auth";
    private static final String NONCE = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
    private final String database = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
    private final MutableClock clock = new MutableClock();
    private JdbcMediaTaskStoreService first;
    private JdbcMediaTaskStoreService second;
    private KeyPair key;
    private MediaBackgroundPermitSigner signer;

    @BeforeEach
    void initializeSharedDatabase() throws Exception {
        initializeSchema(dataSource());
        first = store();
        second = store();
        key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var properties = new MediaAuthorizationProperties();
        properties.setEnabled(true);
        properties.setSigningSecret("fixture-media-signing-key-32-bytes");
        properties.setAuthorityPublicKeys(Map.of(AUTH_KEY, ServiceIdentityCrypto.encodePublicKey(key.getPublic())));
        signer = new MediaBackgroundPermitSigner(properties);
    }

    @Test
    void exactAdmissionClaimAttemptAndManualSuccessorSurviveDifferentStoreInstances() throws Exception {
        String batch = id();
        var request = request("室内", "balcony", "balcony");
        var permit = permit(batch, request, OWNER, "first-http-request");
        var replayPermit = permit(batch, request, OWNER, "replayed-http-request");
        assertThat(race(() -> first.admitBoundBatch(batch, request, permit),
                () -> second.admitBoundBatch(batch, request, permit))).containsExactlyInAnyOrder(true, false);
        var initial = first.findOwnedBoundBatch(batch, OWNER);
        assertThat(initial.getRequest()).isEqualTo(request);
        assertThat(initial.getPermit()).isEqualTo(permit);
        signer.verify(initial.getPermit(), batch, initial.getRequest());
        assertThat(second.admitBoundBatch(batch, request, replayPermit)).isFalse();
        assertThatThrownBy(() -> second.admitBoundBatch(batch, request, permit(batch, request, "74", "other")))
                .isInstanceOf(AuthzException.class);
        var different = request("balcony", "室内", "balcony");
        assertThatThrownBy(() -> second.admitBoundBatch(batch, different, permit(batch, different, OWNER, "other")))
                .isInstanceOf(AuthzException.class);
        assertThatThrownBy(() -> second.claimQueuedTask(batch, replayPermit)).isInstanceOf(AuthzException.class);

        var claims = race(() -> first.claimQueuedTask(batch, permit), () -> second.claimQueuedTask(batch, permit));
        assertThat(claims.stream().filter(java.util.Objects::nonNull)).hasSize(1);
        var claim = claims.get(0) != null ? claims.get(0) : claims.get(1);
        var forged = new WorkerClaim(batch, UUID.randomUUID(), claim.snapshot());
        assertThat(second.startAttempt(forged, 0)).isNull();
        assertThat(first.startAttempt(claim, 0).number()).isEqualTo(1);
        assertThat(second.canUpload(forged, 0, 1)).isFalse();
        second.finishAttempt(forged, 0, 1, Outcome.SUCCEEDED, "not-confirmed", SHA);
        assertThat(second.finishTask(forged).status()).isEqualTo("RUNNING");
        second.markDispatchFailed(batch);
        assertThat(first.canUpload(claim, 0, 1)).isTrue();
        first.finishAttempt(claim, 0, 1, Outcome.SUCCEEDED, "asset/first", SHA);
        second.finishAttempt(claim, 0, 1, Outcome.SUCCEEDED, "duplicate", SHA);
        assertThat(second.startAttempt(claim, 0)).isNull();

        assertThat(first.startAttempt(claim, 1).number()).isEqualTo(1);
        first.finishAttempt(claim, 1, 1, Outcome.PROVIDER_FAILURE, null, null);
        assertThat(first.startAttempt(claim, 1).number()).isEqualTo(2);
        second.finishAttempt(claim, 1, 1, Outcome.SUCCEEDED, "stale", SHA);
        first.finishAttempt(claim, 1, 2, Outcome.SUCCEEDED, "asset/second", SHA);
        for (int attempt = 1; attempt <= 4; attempt++) {
            assertThat(first.startAttempt(claim, 2).number()).isEqualTo(attempt);
            first.finishAttempt(claim, 2, attempt, Outcome.PROVIDER_FAILURE, null, null);
        }
        assertThat(first.startAttempt(claim, 2)).isNull();
        var originalResult = first.finishTask(claim);
        assertThat(originalResult.status()).isEqualTo("PARTIAL_SUCCESS");
        assertThat(originalResult.assetUrls()).containsExactly("asset/first", "asset/second");

        var restarted = store();
        var original = restarted.findOwnedBoundBatch(batch, OWNER);
        var items = original.getItems();
        assertThat(original.getResult()).isEqualTo(originalResult);
        assertThat(original.getAdmittedAtMillis()).isEqualTo(initial.getAdmittedAtMillis());
        assertThat(items).extracting(MediaImageItemResult::imageUuid)
                .containsExactlyElementsOf(initial.getItems().stream().map(MediaImageItemResult::imageUuid).toList());
        assertThat(items).extracting(MediaImageItemResult::status)
                .containsExactly(Status.SUCCEEDED, Status.SUCCEEDED, Status.FAILED_AWAITING_BROKER);
        assertThat(items).extracting(item -> item.attempts().size()).containsExactly(1, 2, 4);
        assertThat(restarted.claimQueuedTask(batch, permit)).isNull();
        assertThat(restarted.getTaskImages(batch, OWNER, false)).hasSize(2);

        var source = new RegenerationSource(batch, items.get(2).imageUuid());
        String successor = id();
        var retry = original.regenerationRequest(source.imageUuid());
        var successorPermit = permit(successor, retry, OWNER, "manual-click");
        assertThat(race(() -> restarted.admitRegeneration(successor, source, retry, successorPermit),
                () -> second.admitRegeneration(successor, source, retry, successorPermit)))
                .containsExactlyInAnyOrder(true, false);
        var later = store();
        var replacement = later.findOwnedBoundBatch(successor, OWNER);
        assertThat(replacement.getRegenerationSource()).isEqualTo(source);
        assertThat(replacement.getRequest().angles()).containsExactly("balcony");
        assertThat(replacement.getPermit()).isEqualTo(successorPermit);
        assertThat(replacement.getItems()).singleElement().satisfies(item -> {
            assertThat(item.imageUuid()).isNotEqualTo(source.imageUuid());
            assertThat(item.version()).isEqualTo(1);
            assertThat(item.attempts()).isEmpty();
        });
        assertThat(later.admitRegeneration(successor, source, retry, successorPermit)).isFalse();
        String differentSuccessor = id();
        assertThatThrownBy(() -> later.admitRegeneration(differentSuccessor, source, retry,
                permit(differentSuccessor, retry, OWNER, "another-click"))).isInstanceOf(AuthzException.class);
        assertThat(later.findOwnedBoundBatch(batch, OWNER).getItems()).isEqualTo(items);
        assertThat(later.getTaskResult(batch, OWNER, false)).isEqualTo(originalResult);
    }

    @Test
    void deadlineSealsInFlightAsUncertainAndRejectsLateSuccessWithoutIssuingAnotherClaim() {
        String batch = id();
        var request = request("confirmed", "in-flight", "not-started");
        var permit = permit(batch, request, OWNER, "request");
        assertThat(first.admitBoundBatch(batch, request, permit)).isTrue();
        var claim = first.claimQueuedTask(batch, permit);
        assertThat(first.startAttempt(claim, 0).number()).isEqualTo(1);
        first.finishAttempt(claim, 0, 1, Outcome.SUCCEEDED, "confirmed", SHA);
        var inflight = first.startAttempt(claim, 1);
        assertThat(first.canUpload(claim, 1, inflight.number())).isTrue();
        assertThat(second.claimQueuedTask(batch, permit)).isNull();
        assertThat(second.findOwnedBoundBatch(batch, OWNER).getItems().get(1).status()).isEqualTo(Status.RUNNING);

        clock.now = Instant.ofEpochSecond(permit.expiresAtEpochSecond());
        var restarted = store();
        assertThat(restarted.claimQueuedTask(batch, permit)).isNull();
        assertThat(first.canUpload(claim, 1, inflight.number())).isFalse();
        assertThat(first.startAttempt(claim, 2)).isNull();
        first.finishAttempt(claim, 1, 1, Outcome.SUCCEEDED, "late", SHA);
        assertThat(first.finishTask(claim).assetUrls()).containsExactly("confirmed");
        var terminal = restarted.findOwnedBoundBatch(batch, OWNER);
        assertThat(terminal.getResult().status()).isEqualTo("PARTIAL_SUCCESS");
        assertThat(terminal.getItems()).extracting(MediaImageItemResult::status)
                .containsExactly(Status.SUCCEEDED, Status.OUTCOME_UNCERTAIN, Status.PERMIT_EXPIRED);
        assertThat(terminal.getItems().get(1).attempts()).singleElement().satisfies(attempt -> {
            assertThat(attempt.outcome()).isEqualTo(Outcome.OUTCOME_UNCERTAIN);
            assertThat(attempt.startedAt()).isEqualTo(inflight.startedAt());
            assertThat(attempt.finishedAt()).isEqualTo(clock.instant());
        });
        assertThat(terminal.getItems().get(2).attempts()).isEmpty();
        assertThatThrownBy(() -> terminal.regenerationRequest(terminal.getItems().get(1).imageUuid()))
                .isInstanceOf(AuthzException.class);
        assertThat(restarted.admitBoundBatch(batch, request, permit(batch, request, OWNER, "refresh"))).isFalse();
        assertThat(restarted.getTaskImages(batch, OWNER, false)).hasSize(1);
    }

    @Test
    void queuedAndClaimedButNeverStartedBatchesDoNotGetAnUncertainAttempt() {
        var request = request("never-started");
        String queued = id();
        String claimed = id();
        var queuedPermit = permit(queued, request, OWNER, "queued");
        var claimedPermit = permit(claimed, request, OWNER, "claimed");
        first.admitBoundBatch(queued, request, queuedPermit);
        first.admitBoundBatch(claimed, request, claimedPermit);
        assertThat(second.claimQueuedTask(claimed, claimedPermit)).isNotNull();
        // A worker that considers the delivery expired may never be granted a claim ahead of DB time.
        second.settleExpiredDelivery(queued, queuedPermit);
        assertThat(first.getTaskResult(queued, OWNER, false).status()).isEqualTo("QUEUED");
        clock.now = Instant.ofEpochSecond(queuedPermit.expiresAtEpochSecond());
        for (String batch : List.of(queued, claimed)) {
            var terminal = second.findOwnedBoundBatch(batch, OWNER);
            assertThat(terminal.getResult().status()).isEqualTo("FAILED");
            assertThat(terminal.getItems()).singleElement().satisfies(item -> {
                assertThat(item.status()).isEqualTo(Status.PERMIT_EXPIRED);
                assertThat(item.attempts()).isEmpty();
            });
        }
    }

    @Test
    void productionClockIsTakenFromSharedDatabase() {
        var durable = new JdbcMediaTaskStoreService(dataSource());
        var request = request("angle");
        String batch = id();
        var permit = permit(batch, request, OWNER, "db-clock");
        assertThat(durable.admitBoundBatch(batch, request, permit)).isTrue();
        assertThat(durable.claimQueuedTask(batch, permit)).isNotNull();
        assertThat(durable.findOwnedBoundBatch(batch, OWNER).getAdmittedAtMillis())
                .isBetween(clock.instant().toEpochMilli(), clock.instant().plusSeconds(30).toEpochMilli());
    }

    static void initializeSchema(JdbcDataSource dataSource) throws Exception {
        Path migration = Path.of("../sql/migrations/20261204_media_image_batch_ledger.sql");
        // Use the migration's table DDL; remove only MySQL-specific schema and engine options.
        String ddl = Files.readString(migration)
                .replaceAll("(?m)^CREATE DATABASE[^;]*;\\R", "")
                .replaceAll("(?m)^USE bk_media;\\R", "")
                .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin", "");
        try (var connection = dataSource.getConnection()) {
            RunScript.execute(connection, new StringReader(ddl));
        }
    }

    private JdbcDataSource dataSource() {
        var dataSource = new JdbcDataSource();
        dataSource.setURL(database);
        dataSource.setUser("sa");
        return dataSource;
    }

    private JdbcMediaTaskStoreService store() {
        return new JdbcMediaTaskStoreService(dataSource(), clock);
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private static MediaGenerateTaskRequest request(String... angles) {
        return new MediaGenerateTaskRequest(101L, null, "media-worker-service", "LISTING_IMAGE",
                "  原样 prompt\n", List.of(angles), angles.length);
    }

    private MediaBackgroundPermit permit(String id, MediaGenerateTaskRequest request, String owner, String requestId) {
        long now = clock.instant().getEpochSecond();
        long expiry = now + 30;
        var context = AuthzSignature.sign(new AuthorizationContext(owner, 1, 0, SHA,
                List.of("listing.assets.bind.own", "media.generate.background", "media.task.submit.own"),
                "media-worker-service", requestId, "run", "session", SHA, SHA, NONCE,
                now, expiry, expiry, Map.of("BROKER", 901L), AuthzContract.ALGORITHM, AUTH_KEY, null), key.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(owner, 1, 0, AuthorizationStatus.ACTIVE,
                SHA, now, expiry, NONCE, AuthzContract.ALGORITHM, AUTH_KEY, null), key.getPrivate());
        return signer.create(id, request, new VerifiedDomainAuthorization.VerifiedContext(owner, context, freshness,
                expiry));
    }

    private static <T> List<T> race(Callable<T> first, Callable<T> second) throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try {
            var tasks = Stream.of(first, second).map(call -> executor.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test start timed out");
                return call.call();
            })).toList();
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            return Arrays.asList(tasks.get(0).get(5, TimeUnit.SECONDS), tasks.get(1).get(5, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }

    private static final class MutableClock extends Clock {
        private volatile Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    }
}
