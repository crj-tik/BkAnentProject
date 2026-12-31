package com.bkanent.rag.model;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.RagPrincipalRpcService;
import com.bkanent.rag.config.*;
import com.bkanent.rag.index.*;
import com.bkanent.rag.rpc.RagSpaceAdminRpcServiceImpl;
import com.bkanent.rag.security.RagAccessControl;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;

import static com.bkanent.rag.model.SelfHostedModelsTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class ListingRecoveryTest extends ListingLedgerFixture {
    private final RagReplayRequest replay = new RagReplayRequest(1, "replay", SPACE, "first", null);
    private final RagCredentialContext credential = new RagCredentialContext(UUID.randomUUID().toString());
    private final String caller = UUID.randomUUID().toString();
    private final String response = UUID.randomUUID().toString();

    private MockRestServiceServer probes(int rounds) {
        var http = MockRestServiceServer.bindTo(client).build();
        for (int i = 0; i < rounds; i++) {
            http.expect(requestTo(EMBED)).andRespond(withSuccess(VECTORS, MediaType.APPLICATION_JSON));
            http.expect(requestTo(RANK)).andRespond(withSuccess(SCORES, MediaType.APPLICATION_JSON));
        }
        return http;
    }

    private void interrupted() throws IOException {
        instance("fresh").run(ctx -> ctx.getBean(RagIndexService.class).submit(first));
        clearInvocations(keyword, vector);
    }

    private void lag(String side) throws IOException {
        seed(0);
        if (side.equals("keyword")) textRows.clear(); else vectorRows.clear();
        sql.update("UPDATE rag_document_state SET state='RETRY_PENDING'," + side + "_applied_revision=0,"
                + side + "_attempts=1," + side + "_error='TIMEOUT'," + side + "_next_retry_at=TIMESTAMP '2020-01-01 00:00:00'"
                + (side.equals("vector") ? ",listing_vector_sha256=NULL" : ""));
        sql.update("UPDATE rag_index_event SET state='RETRY_PENDING',error_code='TIMEOUT'");
    }

    private static void pending(ManagedRagSpaceRegistry registry) {
        var check = registry.inspect("inspect", SPACE);
        assertThat(check.ready()).isFalse();
        assertThat(check.failedStages()).containsExactly(new RagStageFailure(RagStage.LEDGER, RagErrorCode.SPACE_NOT_READY));
    }

    @ParameterizedTest @ValueSource(strings = {"keyword", "vector"})
    void signedAdminRepairsOnlyLaggingSideAndResumeRechecksBoth(String side) throws IOException {
        lag(side);
        instance("resume").run(ctx -> assertThat(ctx).hasFailed());
        var http = probes(2);
        instance("recover").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            var registry = ctx.getBean(ManagedRagSpaceRegistry.class);
            var service = ctx.getBean(RagIndexService.class);
            var rpc = admin(registry, service, "ADMIN");
            var inspect = new RagInspectRequest(1, "inspect", SPACE);
            var signature = sign(replay, RagOperation.REPLAY, "replay");
            assertThatThrownBy(() -> rpc.replay(replay, signature, credential)).hasMessageContaining("listingRecoveryInspect");
            assertThat(rpc.inspect(inspect, sign(inspect, RagOperation.INSPECT, "inspect"), credential)
                    .failedStages().get(0).stage()).isEqualTo(RagStage.LEDGER);
            assertThatThrownBy(() -> admin(registry, service, "BROKER").replay(replay, signature, credential))
                    .hasMessageContaining("FORBIDDEN");
            assertThatThrownBy(() -> rpc.replay(replay, null, null)).isInstanceOf(RagException.class);
            var result = rpc.replay(replay, signature, credential);
            assertThat(result.state()).isEqualTo(RagIndexState.APPLIED);
            assertThat(result.keyword().appliedRevision()).isOne();
            assertThat(result.vector().appliedRevision()).isOne();
            assertThat(rpc.replay(replay, signature, credential)).isEqualTo(result);
            verify(keyword, times(side.equals("keyword") ? 1 : 0)).upsert(any());
            verify(vector, times(side.equals("vector") ? 1 : 0)).upsertWithDigest(any());
            assertThat(registry.inspect("final", SPACE).failedStages())
                    .containsExactly(new RagStageFailure(RagStage.SPACE, RagErrorCode.SPACE_NOT_READY));
            assertThat(registry.snapshot().get(0).ready()).isFalse();
            assertThatThrownBy(() -> registry.requireReady(SPACE, Set.of(RagStage.KEYWORD), RagFailurePolicy.ALLOW_DEGRADED))
                    .hasMessageContaining("listingRecovery");
        });
        http.verify();
        instance("resume").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(RagIndexService.class).submit(first).state()).isEqualTo(RagIndexState.APPLIED);
        });
    }

    @Test void interruptedAfterPhysicalKeywordWriteDoesNotRewriteItOrAdoptUnconfirmedVector() throws IOException {
        interrupted();
        sql.update("UPDATE rag_document_state SET state='APPLYING'");
        textRows.put("one", new IndexSink.StoredRevision(1, first.contentHash(), false));
        vectorRows.put("one", new IndexSink.StoredRevision(1, first.contentHash(), false, SHA));
        var http = probes(1);
        instance("recover").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            var registry = ctx.getBean(ManagedRagSpaceRegistry.class);
            var worker = ctx.getBean(RagIndexWorker.class);
            var service = ctx.getBean(RagIndexService.class);
            assertThatThrownBy(() -> service.submit(first)).hasMessageContaining("listingRecovery");
            assertThatThrownBy(() -> worker.runBatch(1)).hasMessageContaining("listingRecovery");
            assertThatThrownBy(() -> worker.reconcileBatch(1)).hasMessageContaining("listingRecovery");
            assertThatThrownBy(() -> worker.apply(SPACE, "one")).hasMessageContaining("listingRecovery");
            assertThatThrownBy(() -> registry.requireReady(SPACE)).hasMessageContaining("listingRecovery");
            assertThatThrownBy(() -> registry.provision(new RagProvisionRequest(1, "p", SPACE, "1", 2)))
                    .hasMessageContaining("FORBIDDEN");
            pending(registry);
            assertThatThrownBy(() -> service.replay(new RagReplayRequest(1, "req", SPACE, null, "one")))
                    .hasMessageContaining("eventId");
            assertThat(service.replay(replay).state()).isEqualTo(RagIndexState.APPLIED);
            verify(keyword, never()).upsert(any());
            verify(vector).upsertWithDigest(any());
        });
        http.verify();
        instance("resume").run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test void staleRequestCannotReplayNewerDeleteAndTombstoneCannotResurrect() throws IOException {
        seed(0);
        var deletion = event("remove", "one", 2, true);
        instance("resume").run(ctx -> ctx.getBean(RagIndexService.class).submit(deletion));
        var http = probes(1);
        instance("recover").run(ctx -> {
            var service = ctx.getBean(RagIndexService.class);
            pending(ctx.getBean(ManagedRagSpaceRegistry.class));
            assertThatThrownBy(() -> service.replay(replay)).hasMessageContaining("INDEX_CONFLICT");
            var status = service.replay(new RagReplayRequest(1, "r", SPACE, "remove", null));
            assertThat(status.tombstone()).isTrue();
            assertThat(status.state()).isEqualTo(RagIndexState.APPLIED);
            verify(keyword).delete(any());
            verify(vector).delete(any());
            assertThat(textRows).isEmpty();
            assertThat(vectorRows).isEmpty();
        });
        http.verify();
        instance("resume").run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @ParameterizedTest @ValueSource(strings = {"future", "exhausted", "forbidden", "changed"})
    void replayNeverResetsBackoffOrTrustsChangedLedger(String scenario) throws IOException {
        lag("vector");
        switch (scenario) {
            case "future" -> sql.update("UPDATE rag_document_state SET vector_next_retry_at=TIMESTAMP '2035-01-01 00:00:00'");
            case "exhausted" -> sql.update("UPDATE rag_document_state SET vector_attempts=6,vector_next_retry_at=NULL");
            case "forbidden" -> {
                sql.update("UPDATE rag_document_state SET vector_error='FORBIDDEN',vector_attempts=6,vector_next_retry_at=NULL");
                sql.update("UPDATE rag_index_event SET error_code='FORBIDDEN'");
            }
        }
        var http = probes(1);
        instance("recover").run(ctx -> {
            var service = ctx.getBean(RagIndexService.class);
            pending(ctx.getBean(ManagedRagSpaceRegistry.class));
            if (scenario.equals("changed")) sql.update("UPDATE rag_document_state SET vector_attempts=2");
            var before = sql.queryForList("SELECT * FROM rag_document_state");
            if (scenario.equals("future")) assertThat(service.replay(replay).state()).isEqualTo(RagIndexState.RETRY_PENDING);
            else assertThatThrownBy(() -> service.replay(replay)).isInstanceOf(RagException.class);
            assertThat(sql.queryForList("SELECT * FROM rag_document_state")).isEqualTo(before);
            verify(vector, never()).upsertWithDigest(any());
        });
        http.verify();
    }

    @Test void recoveryFailurePersistsRetryOnlyForAffectedSide() throws IOException {
        lag("vector");
        doThrow(new RagException(RagErrorCode.TIMEOUT)).when(vector).upsertWithDigest(any());
        var http = probes(1);
        instance("recover").run(ctx -> {
            pending(ctx.getBean(ManagedRagSpaceRegistry.class));
            var answer = ctx.getBean(RagIndexService.class).replay(replay);
            assertThat(answer.state()).isEqualTo(RagIndexState.RETRY_PENDING);
            assertThat(answer.keyword().appliedRevision()).isOne();
            assertThat(answer.vector().attempts()).isEqualTo(2);
            assertThat(answer.vector().nextRetryAt()).isNotNull();
            verify(keyword, never()).upsert(any());
        });
        http.verify();
        instance("resume").run(ctx -> assertThat(ctx).hasFailed());
    }

    @ParameterizedTest @ValueSource(strings = {"orphan", "newer", "foreignHash", "mismatch"})
    void neverCompensatesForeignDataOrBrokenHealthySide(String problem) throws IOException {
        lag("vector");
        switch (problem) {
            case "orphan" -> vectorRows.put("other", textRows.get("one"));
            case "newer" -> vectorRows.put("one", new IndexSink.StoredRevision(2, first.contentHash(), false, SHA));
            case "foreignHash" -> vectorRows.put("one", new IndexSink.StoredRevision(1, "a".repeat(64), false, SHA));
            case "mismatch" -> doThrow(new RagException(RagErrorCode.SPACE_NOT_READY)).when(keyword).verifyListingPage(any(), anyMap());
        }
        var http = probes(1);
        instance("recover").run(ctx -> {
            assertThatThrownBy(() -> ctx.getBean(ManagedRagSpaceRegistry.class).inspect("fail", SPACE))
                    .isInstanceOf(RagException.class);
            assertThatThrownBy(() -> ctx.getBean(RagIndexService.class).replay(replay)).isInstanceOf(RagException.class);
            verify(vector, never()).upsertWithDigest(any());
        });
        http.verify();
    }

    @Test void interruptedBatchResumesAfterSecondFailureAndRechecksAllDocuments() throws IOException {
        instance("fresh").run(ctx -> {
            var index = ctx.getBean(RagIndexService.class);
            index.submit(first);
            index.submit(event("second", "two", 1, false));
        });
        var attempts = new AtomicInteger();
        doAnswer(call -> {
            IndexDocument d = call.getArgument(0);
            if (attempts.incrementAndGet() == 1) throw new RagException(RagErrorCode.TIMEOUT);
            vectorRows.put(d.documentId(), new IndexSink.StoredRevision(d.revision(), d.contentHash(), false, SHA));
            return SHA;
        }).when(vector).upsertWithDigest(any());
        var http = probes(3);
        instance("recover").run(ctx -> {
            pending(ctx.getBean(ManagedRagSpaceRegistry.class));
            var index = ctx.getBean(RagIndexService.class);
            var partial = index.replay(replay);
            assertThat(partial.keyword().appliedRevision()).isOne();
            assertThat(partial.vector().attempts()).isOne();
            assertThat(partial.state()).isEqualTo(RagIndexState.RETRY_PENDING);
            assertThatThrownBy(() -> index.replay(replay)).hasMessageContaining("listingChanged");
            assertThat(index.replay(new RagReplayRequest(1, "next", SPACE, "second", null)).state())
                    .isEqualTo(RagIndexState.APPLIED);
        });
        instance("resume").run(ctx -> assertThat(ctx).hasFailed());
        sql.update("UPDATE rag_document_state SET vector_next_retry_at=TIMESTAMP '2020-01-01 00:00:00' WHERE document_id='one'");
        instance("recover").run(ctx -> {
            var registry = ctx.getBean(ManagedRagSpaceRegistry.class);
            pending(registry);
            var result = ctx.getBean(RagIndexService.class).replay(replay);
            assertThat(result.state()).isEqualTo(RagIndexState.APPLIED);
            assertThat(result.vector().attempts()).isOne();
            assertThat(result.vector().nextRetryAt()).isNull();
            assertThat(registry.inspect("verify", SPACE).failedStages().get(0).stage()).isEqualTo(RagStage.SPACE);
            verify(keyword, times(2)).upsert(any());
            verify(vector, times(3)).upsertWithDigest(any());
        });
        http.verify();
        instance("resume").run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @ParameterizedTest @ValueSource(strings = {"healthy", "lag", "unknown"})
    void refusesPhysicalChangesBetweenInspectAndReplay(String side) throws IOException {
        lag("vector");
        var http = probes(1);
        instance("recover").run(ctx -> {
            pending(ctx.getBean(ManagedRagSpaceRegistry.class));
            if (side.equals("healthy")) {
                doThrow(new RagException(RagErrorCode.SPACE_NOT_READY, "listingProjection"))
                        .when(keyword).verifyListingPage(any(), anyMap());
            } else {
                long revision = side.equals("lag") ? 1 : 2;
                vectorRows.put("one", new IndexSink.StoredRevision(revision, first.contentHash(), false, SHA));
            }
            assertThatThrownBy(() -> ctx.getBean(RagIndexService.class).replay(replay)).isInstanceOf(RagException.class);
            verify(vector, never()).upsertWithDigest(any());
            assertThat(sql.queryForObject("SELECT state FROM rag_document_state", String.class)).isEqualTo("RETRY_PENDING");
        });
        http.verify();
    }

    @Test void expiredAuthorizationStopsRetriesAndCannotBeResetByAnotherInspection() throws IOException {
        lag("vector");
        doThrow(new RagException(RagErrorCode.AUTHENTICATION_EXPIRED)).when(vector).upsertWithDigest(any());
        var http = probes(2);
        instance("recover").run(ctx -> {
            var registry = ctx.getBean(ManagedRagSpaceRegistry.class);
            pending(registry);
            var index = ctx.getBean(RagIndexService.class);
            var result = index.replay(replay);
            assertThat(result.vector().attempts()).isEqualTo(RagIndexWorker.MAX_RETRIES + 1);
            assertThat(result.vector().nextRetryAt()).isNull();
            pending(registry);
            assertThatThrownBy(() -> index.replay(replay)).hasMessageContaining("listingRecoveryStopped");
            verify(vector, times(1)).upsertWithDigest(any());
        });
        http.verify();
    }

    @Test void failedProbeRevokesEarlierInspectionEvenWithExistingPlan() throws IOException {
        interrupted();
        var http = probes(1);
        http.expect(requestTo(EMBED)).andRespond(withSuccess(VECTORS, MediaType.APPLICATION_JSON));
        http.expect(requestTo(RANK)).andRespond(withSuccess(SCORES.replace("0.8", "0.79"), MediaType.APPLICATION_JSON));
        instance("recover").run(ctx -> {
            var registry = ctx.getBean(ManagedRagSpaceRegistry.class);
            pending(registry);
            var check = registry.inspect("changed", SPACE);
            assertThat(check.ready()).isFalse();
            assertThatThrownBy(() -> ctx.getBean(RagIndexService.class).replay(replay)).hasMessageContaining("listingRecoveryInspect");
            verify(vector, never()).upsertWithDigest(any());
            verify(keyword, never()).upsert(any());
        });
        http.verify();
    }

    @Test void onlyAuthorizedSinkMayWriteWhileAnotherReplayAndInspectionAreBlocked() throws IOException {
        lag("vector");
        var http = probes(1);
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        instance("recover").run(ctx -> {
            var registry = ctx.getBean(ManagedRagSpaceRegistry.class);
            pending(registry);
            var index = ctx.getBean(RagIndexService.class);
            doAnswer(call -> {
                var space = registry.requireReady(SPACE);
                started.countDown();
                if (!finish.await(4, TimeUnit.SECONDS)) throw new AssertionError();
                vectorRows.put("one", new IndexSink.StoredRevision(1, first.contentHash(), false, SHA));
                assertThat(space.spaceId()).isEqualTo(SPACE);
                return SHA;
            }).when(vector).upsertWithDigest(any());
            var result = CompletableFuture.supplyAsync(() -> index.replay(replay));
            try {
                assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> registry.requireReady(SPACE)).hasMessageContaining("listingRecovery");
                assertThatThrownBy(() -> index.replay(replay)).hasMessageContaining("listingRecoveryBusy");
                assertThatThrownBy(() -> registry.inspect("racing", SPACE)).hasMessageContaining("listingRecoveryBusy");
            } finally {
                finish.countDown();
            }
            assertThat(result.get(5, TimeUnit.SECONDS).state()).isEqualTo(RagIndexState.APPLIED);
            verify(vector).upsertWithDigest(any());
        });
        http.verify();
    }

    @Test void appliedStatusAloneCannotPassFinalInspectionOrRestart() throws IOException {
        lag("keyword");
        var http = probes(2);
        instance("recover").run(ctx -> {
            var registry = ctx.getBean(ManagedRagSpaceRegistry.class);
            pending(registry);
            var index = ctx.getBean(RagIndexService.class);
            assertThat(index.replay(replay).state()).isEqualTo(RagIndexState.APPLIED);
            vectorRows.clear();
            assertThatThrownBy(() -> registry.inspect("final", SPACE)).hasMessageContaining("listingVectorCount");
            assertThatThrownBy(() -> index.replay(replay)).hasMessageContaining("listingRecoveryInspect");
            assertThat(registry.snapshot().get(0).ready()).isFalse();
        });
        http.verify();
        instance("resume").run(ctx -> assertThat(ctx).hasFailed());
    }

    @ParameterizedTest @ValueSource(strings = {"time", "attempts", "event", "hash", "newer"})
    void malformedPendingRowsCannotEnterRecovery(String fault) throws IOException {
        lag("keyword");
        switch (fault) {
            case "time" -> sql.update("UPDATE rag_document_state SET keyword_next_retry_at=NULL");
            case "attempts" -> sql.update("UPDATE rag_document_state SET keyword_attempts=0");
            case "event" -> sql.update("UPDATE rag_index_event SET error_code=NULL");
            case "hash" -> sql.update("UPDATE rag_index_event SET canonical_payload='{}'");
            case "newer" -> sql.update("UPDATE rag_document_state SET vector_applied_revision=2");
        }
        instance("recover").run(ctx -> assertThat(ctx).hasFailed());
        verifyNoInteractions(keyword, vector);
    }

    @Test void mixedOrUnboundLedgerAndAutomaticWorkerAreRefusedBeforeAnyIo() throws IOException {
        interrupted();
        instance("recover").withPropertyValues("rag.index.worker.enabled=true").run(ctx -> assertThat(ctx).hasFailed());
        sql.update("UPDATE rag_document_state SET listing_binding_sha256=NULL");
        instance("recover").run(ctx -> assertThat(ctx).hasFailed());
        verifyNoInteractions(keyword, vector);
    }

    private RagSpaceAdminRpcServiceImpl admin(ManagedRagSpaceRegistry registry, RagIndexService index, String role) {
        var config = new RagSecurityProperties(Map.of("listing-current", new RagSecurityProperties.TrustedKey(
                "listing-master-service", "listing-master-service", EnumSet.allOf(RagOperation.class), caller)),
                "rag-current", UUID.randomUUID().toString(), "auth-response", response);
        RagPrincipalRpcService resolver = (credentials, request) -> {
            long now = Instant.now().getEpochSecond();
            var facts = new AuthRagPrincipal(7L, role, true, true, now + 300,
                    AuthRagPrincipal.VERSIONED_AUTHORIZATION_VERSION, 17, 4, "ADMIN".equals(role), List.of(role),
                    "ADMIN".equals(role) ? List.of("rag.space.manage") : List.of(), null);
            var attestation = RagRequestSigner.sign(new RagAuthEnvelope(1, "auth-response", "rag-service", "auth-service",
                    RagOperation.RESOLVE_PRINCIPAL_RESPONSE, request.requestId(), RagCanonicalHash.principalHash(facts),
                    RagActorMode.USER, "7", now, now + 60, RagCanonicalHash.credentialDigest(credentials), null),
                    RagSecurityProperties.bytes(response));
            return facts.withAttestation(attestation);
        };
        return new RagSpaceAdminRpcServiceImpl(new RagAccessControl(registry, config, () -> resolver, Clock.systemUTC()), registry, index);
    }

    private RagAuthEnvelope sign(Object request, RagOperation operation, String id) {
        long now = Instant.now().getEpochSecond();
        return RagRequestSigner.sign(new RagAuthEnvelope(1, "listing-current", "rag-service", "listing-master-service",
                operation, id, RagCanonicalHash.requestHash(request), RagActorMode.USER, "7", now, now + 60,
                RagCanonicalHash.credentialDigest(credential), null), RagSecurityProperties.bytes(caller));
    }
}
