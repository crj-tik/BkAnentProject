package com.bkanent.rag.index;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.RagIndexAuthorizationRpcService;
import com.bkanent.rag.config.*;
import com.bkanent.rag.storage.RagSpaceDefinition;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RagSnapshotPermitTest {
    @Test void snapshotBindsRowsAndOldVectorsAndRejectsWrites() {
        var old = new TreeMap<>(Map.of("a", "a".repeat(64)));
        String hash = ListingRestartAudit.snapshotHash("states", old);
        assertNotEquals(hash, ListingRestartAudit.snapshotHash("changed", old));
        old.put("a", "b".repeat(64));
        assertNotEquals(hash, ListingRestartAudit.snapshotHash("states", old));
        var repository = new JdbcRagIndexRepository(mock(DataSource.class), hash, null,
                Set.of("listing.knowledge"), true);
        assertThrows(RagException.class, repository::requireNormalMode);
        assertThrows(RagException.class, () -> repository.committed(() -> fail("禁止写入")));
    }

    @Test void rejectMissingPermitBodyDriftAndCrossBackendReplay() {
        String secret = UUID.randomUUID().toString();
        var keys = Map.of("m", new RagSecurityProperties.TrustedKey("memory-service", "memory-service",
                Set.of(RagOperation.SUBMIT), secret));
        var permit = new MemoryIndexPermit(new RagMemoryCandidateAuthorizationProperties("r", UUID.randomUUID().toString()),
                new RagSecurityProperties(keys, null, UUID.randomUUID().toString(), null, UUID.randomUUID().toString()));
        var first = new AtomicReference<RagAuthEnvelope>();
        RagIndexAuthorizationRpcService callback = (request, auth) -> {
            assertEquals(RagCanonicalHash.requestHash(request), auth.requestHash());
            long now = Instant.now().getEpochSecond();
            first.compareAndSet(null, RagRequestSigner.sign(new RagAuthEnvelope(1, "m", "rag-service",
                    "memory-service", RagOperation.AUTHORIZE_INDEX_RESPONSE, request.requestId(), auth.requestHash(),
                    RagActorMode.SERVICE, "memory-service", now, now + 3, null, null), secret.getBytes()));
            return first.get();
        };
        ReflectionTestUtils.setField(permit, "memory", callback);
        var space = mock(RagSpaceDefinition.class);
        when(space.spaceId()).thenReturn("memory.preference");
        when(space.ownerDomain()).thenReturn("memory-service");
        var body = new RagDocument("preference", "s", "private", Map.of());
        String hash = RagCanonicalHash.documentHash(RagIndexOperation.UPSERT, body);
        var doc = document(body, hash);
        assertThrows(RagException.class, () -> MemoryIndexPermit.check(null, space, doc, IndexSink.Backend.KEYWORD));
        assertThrows(RagException.class, () -> MemoryIndexPermit.check(permit, space, document(body, "0".repeat(64)), IndexSink.Backend.VECTOR));
        assertNull(first.get());
        MemoryIndexPermit.check(permit, space, doc, IndexSink.Backend.KEYWORD);
        assertThrows(RagException.class, () -> MemoryIndexPermit.check(permit, space, doc, IndexSink.Backend.VECTOR));
        assertThrows(RagException.class, () -> MemoryIndexPermit.check(permit, space, doc, IndexSink.Backend.KEYWORD));
    }

    private IndexDocument document(RagDocument body, String hash) {
        return new IndexDocument(new RagIndexEvent(1, "request", "event", "memory.preference",
                "doc", 1L, "1", RagIndexOperation.UPSERT, hash, body, Instant.now()), "");
    }
}
