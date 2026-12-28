package com.bkanent.memory.service;

import com.bkanent.common.memory.MemoryContextKey;
import com.bkanent.common.memory.MemoryErrorCode;
import com.bkanent.common.memory.MemoryException;
import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.MemoryRagRetrievalRpcService;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PrivatePreferenceRagPolicyTest {
    private static final String SPACE = "memory.v2.preference-history.marketing.marketing-agent";
    private static final String PURPOSE = "preference-history-search";
    private static final MemoryRagRecordType TYPE = MemoryRagRecordType.PREFERENCE_HISTORY;

    @Test void onlyTheDedicatedPrivateRouteIsSelectable() {
        var policy = new PrivatePreferencePolicy("ALLOW_DEGRADED");
        assertThrows(IllegalArgumentException.class, () -> new PrivatePreferencePolicy("unknown"));
        assertEquals(RagFailurePolicy.STRICT, policy.select(SPACE + "2", TYPE, null, List.of(), PURPOSE));
        assertEquals(RagFailurePolicy.STRICT, policy.select(SPACE, TYPE, "matter", List.of(), PURPOSE));
        assertEquals(RagFailurePolicy.STRICT, policy.select(SPACE, TYPE, null, List.of("grant"), PURPOSE));
        assertEquals(RagFailurePolicy.STRICT, policy.select(SPACE, TYPE, null, List.of(), "other"));
        assertEquals(RagFailurePolicy.STRICT, policy.select(SPACE, MemoryRagRecordType.EXPERIENCE, null, List.of(), PURPOSE));
    }

    @Test void bothPoliciesAreSignedAndNeitherAcceptsDegradedOrFailedAuthorization() {
        var f = new MemoryRagTestSupport();
        f.properties.setDomainSearchEnabled(true);
        var key = MemoryRagTestSupport.MEMORY_SECRET.getBytes(StandardCharsets.UTF_8);
        var calls = new AtomicInteger();
        MemoryRagRetrievalRpcService provider = (request, auth, scope) -> {
            int call = calls.getAndIncrement();
            assertEquals(call < 3 ? RagFailurePolicy.STRICT : RagFailurePolicy.ALLOW_DEGRADED, request.failurePolicy());
            assertEquals(SPACE, request.spaceId());
            assertEquals(TYPE, scope.recordType());
            RagRequestSigner.verify(auth, RagCanonicalHash.requestHash(request), "rag-service",
                    RagOperation.MEMORY_SEARCH, request.requestId(), null,
                    new RagSigningKey(f.properties.getKeyId(), "memory-service", "memory-service",
                            Set.of(RagOperation.MEMORY_SEARCH), key), Instant.now());
            MemoryRagScopeSigner.verify(scope, f.properties.getKeyId(), key, request,
                    "42", "marketing", "marketing-agent", Instant.now());
            if (call % 3 == 2) throw new RagException(RagErrorCode.FORBIDDEN);
            return new RagSearchResponse(1, request.requestId(), SPACE, "rrf-v1", request.requestedMode(),
                    request.requestedMode(), call % 3 == 1, List.of(), List.of(), List.of());
        };
        var service = new MemoryRagSearchFacade((r, a, c, s) -> { throw new AssertionError(); },
                f.security, f.jdbc, f.properties, f.projection, provider);
        var context = new MemoryContextKey("42", "marketing", "marketing-agent", "conversation-1");
        for (int i = 0; i < 2; i++) {
            if (i == 1) service.usePreferencePolicy(new PrivatePreferencePolicy("ALLOW_DEGRADED"));
            assertTrue(service.searchDomainCandidates(context, TYPE, "preference history", 20, null, List.of(), PURPOSE).isEmpty());
            for (int j = 0; j < 2; j++) {
                var failure = assertThrows(MemoryException.class, () ->
                        service.searchDomainCandidates(context, TYPE, "preference history", 20, null, List.of(), PURPOSE));
                assertEquals(MemoryErrorCode.MEMORY_UNAVAILABLE, failure.code());
            }
        }
        assertEquals(6, calls.get());
    }
}
