package com.bkanent.listing.rag;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.RagRetrievalRpcService;
import com.bkanent.listing.config.ListingRagProperties;
import com.bkanent.listing.converter.ListingConverter;
import com.bkanent.listing.entity.ListingEntity;
import com.bkanent.listing.mapper.ListingMapper;
import com.bkanent.listing.rpc.RagFilteredListingRpcServiceImpl;
import com.bkanent.listing.search.ListingKnowledgeDocumentAssembler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static com.bkanent.listing.rag.ListingRagFacadeTest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RagFilteredListingTest {
    private static RagFilter filter(String id) {
        return new RagFilter("listingId", RagFilterOperator.EQ, RagValue.string(id));
    }

    private static RagSearchRequest request(RagFailurePolicy policy, RagFilter... filters) {
        return new RagSearchRequest(1, "request", "listing.knowledge", "滨江", List.of(filters),
                new RagRecallOptions(true, null, 100, 100), null, true, 200, 5, policy).normalized();
    }

    @Test void rejectMisleadingOrLossyInputs() {
        var id = filter("1");
        for (var invalid : List.of(request(null), request(null, id, id), request(null, id, filter("2")),
                request(null, filter("0")), request(null, filter("-1")), request(null, filter("01")),
                request(null, filter("9223372036854775808")), request(RagFailurePolicy.ALLOW_DEGRADED, id),
                request(null, new RagFilter("title", RagFilterOperator.EQ, id.value())),
                request(null, new RagFilter("listingId", RagFilterOperator.CONTAINS_CI, id.value())),
                request(null, new RagFilter("listingId", RagFilterOperator.EQ, RagValue.number(BigDecimal.ONE))))) {
            assertEquals(RagErrorCode.INVALID_ARGUMENT,
                    assertThrows(RagException.class, () -> RagListingIdFilter.require(invalid)).code());
        }
    }

    @Test void signatureIncludesIdAndCredentialsAndRequiresAgentUser() {
        var properties = new ListingRagProperties();
        var caller = new ListingRagProperties.TrustedCaller();
        caller.setSecret(UUID.randomUUID().toString());
        caller.setCallerService("agent-service");
        properties.getTrustedCallers().put("test", caller);
        var facade = mock(ListingRagFacade.class);
        var service = new RagFilteredListingRpcServiceImpl(new ListingRagIdentity(properties, null), facade);
        var input = request(null, filter("1"));
        var token = new RagCredentialContext(UUID.randomUUID().toString());
        long now = Instant.now().getEpochSecond();
        var signature = RagRequestSigner.sign(new RagAuthEnvelope(1, "test", ListingRagIdentity.SERVICE,
                "agent-service", RagOperation.SEARCH, input.requestId(), RagCanonicalHash.requestHash(input),
                RagActorMode.USER, "7", now, now + 60, RagCanonicalHash.credentialDigest(token), null),
                caller.getSecret().getBytes(StandardCharsets.UTF_8));
        assertThrows(RagException.class, () -> service.search(request(null, filter("2")), signature, token));
        assertThrows(RagException.class, () -> service.search(input, signature, new RagCredentialContext("different")));
        verifyNoInteractions(facade);
        service.search(input, signature, token);
        verify(facade).searchFiltered(input, token, "7");
    }

    @Test void refillRetainsIdAndOnlyMatchingCurrentRowsCanSurvive() {
        var identity = mock(ListingRagIdentity.class);
        var mapper = mock(ListingMapper.class);
        var grants = mock(ListingRagGrantService.class);
        var token = new RagCredentialContext("test");
        when(identity.requireReader(token)).thenReturn(new AuthRagPrincipal(7L, "BROKER", true, true, Long.MAX_VALUE));
        var row = new ListingEntity();
        row.setId(1L);
        row.setDeleted(0);
        row.setStatus("ON_SALE");
        row.setTitle("业务真源");
        when(mapper.selectProspectReadback(anyCollection())).thenAnswer(call -> {
            assertEquals(Set.of(1L), call.getArgument(0));
            return List.of(row);
        });
        var initial = request(null, filter("1"));
        var calls = new AtomicInteger();
        RagRetrievalRpcService rpc = (r, a, c, s) -> {
            assertEquals(initial.filters(), r.filters());
            assertEquals(RagFailurePolicy.STRICT, r.failurePolicy());
            if (calls.getAndIncrement() == 0) {
                assertEquals(initial, r);
                return response(r, List.of(candidate(2), candidate(3), candidate(4), candidate(5), candidate(6)));
            }
            return response(r, List.of(candidate(1), candidate(2)));
        };
        var factory = new StaticListableBeanFactory();
        factory.addBean("rpc", rpc);
        var outbox = revisions();
        var facade = new ListingRagFacade(identity, grants, factory.getBeanProvider(RagRetrievalRpcService.class),
                mapper, new ListingConverter(), new ListingKnowledgeDocumentAssembler(), outbox);
        assertThrows(RagException.class, () -> facade.searchFiltered(initial, token, "8"));
        var result = facade.searchFiltered(initial, token, "7");
        assertEquals(2, calls.get());
        verify(grants, times(2)).scope(any(), any());
        assertEquals(List.of(1L), result.matches().stream().map(m -> m.listing().id()).toList());
        assertTrue(result.context().contains("业务真源"));
        assertFalse(result.context().contains("STALE"));
        row.setStatus("OFFLINE");
        assertTrue(facade.searchFiltered(initial, token, "7").matches().isEmpty());
        row.setStatus("ON_SALE");
        doReturn(Map.of(1L, new ListingRagOutbox.Revision(2, false, "hash", "event")))
                .when(outbox).revisions(anyCollection());
        assertTrue(facade.searchFiltered(initial, token, "7").matches().isEmpty());
    }
}
