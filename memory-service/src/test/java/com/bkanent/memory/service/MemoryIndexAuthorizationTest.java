package com.bkanent.memory.service;

import com.bkanent.common.rag.*;
import com.bkanent.memory.config.MemoryRagProperties;
import com.bkanent.memory.rpc.RagIndexAuthorizationRpcServiceImpl;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MemoryIndexAuthorizationTest {
    @Test void bindTargetEventAndCurrentSourceBeforeIssuingReceipt() {
        var properties = new MemoryRagProperties();
        String secret = UUID.randomUUID().toString();
        properties.setCandidateAuthorizationKeyId("r");
        properties.setCandidateAuthorizationSecret(secret);
        properties.setKeyId("m");
        properties.setSigningSecret(UUID.randomUUID().toString());
        var source = mock(MemoryRagCandidateAuthorizationService.class);
        var rpc = new RagIndexAuthorizationRpcServiceImpl(new MemoryRagSecurity(properties, null), source);
        var ref = new RagCandidateReference("doc", "preference", "s", 1, "1", "f".repeat(64));
        var req = new RagIndexAuthorizationRequest(1, "request", "event", "memory.preference", "VECTOR", ref);
        long now = Instant.now().getEpochSecond();
        var auth = RagRequestSigner.sign(new RagAuthEnvelope(1, "r", "memory-service", "rag-service",
                RagOperation.AUTHORIZE_INDEX, "request", RagCanonicalHash.requestHash(req),
                RagActorMode.SERVICE, "rag-service", now, now + 10, null, null), secret.getBytes());
        assertThrows(RagException.class, () -> rpc.authorizeIndex(new RagIndexAuthorizationRequest(
                1, "request", "event", "memory.preference", "KEYWORD", ref), auth));
        assertThrows(RagException.class, () -> rpc.authorizeIndex(new RagIndexAuthorizationRequest(
                1, "request", "other", "memory.preference", "VECTOR", ref), auth));
        verifyNoInteractions(source);
        when(source.currentForIndex(req)).thenReturn(true, false);
        var receipt = rpc.authorizeIndex(req, auth);
        assertEquals(RagOperation.AUTHORIZE_INDEX_RESPONSE, receipt.operation());
        assertTrue(receipt.expiresAtEpochSecond() - receipt.issuedAtEpochSecond() <= 3);
        assertThrows(RagException.class, () -> rpc.authorizeIndex(req, auth));
    }
}
