package com.bkanent.rag.retrieval;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.bkanent.common.rag.*;
import com.bkanent.rag.index.RagIndexService;
import com.bkanent.rag.security.RagAccessControl.SearchAccess;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.bkanent.rag.retrieval.RetrievalTestFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RagFixedListingFlowTest {
    private final RagIndexService ledger = mock(RagIndexService.class);
    private final RagSearchRequest request = request(true, RagFailurePolicy.STRICT);
    private final RagFilter mandatory = new RagFilter("active", RagFilterOperator.EQ, RagValue.bool(true));
    private final RagRetrievalService.Rerank rank = mock(RagRetrievalService.Rerank.class);

    private SearchAccess access() {
        long now = System.nanoTime();
        return new SearchAccess(List.of(mandatory), now, now + TimeUnit.SECONDS.toNanos(5));
    }

    private RagRetrievalService service(String mode, RagRetrievalService.Recall keyword,
                                        RagRetrievalService.Recall vector) {
        return new RagRetrievalService(registry(), keyword, vector, rank,
                new RagHitVisibility(ledger, "batch-v1"), null, 2, mode);
    }

    @Test
    void expiredWindowCannotStartEitherBackendAndUnknownModeUsesLegacyDispatch() {
        var adapter = mock(RagRetrievalService.Recall.class);
        var selected = service("fixed-v1", adapter, adapter);
        var expired = new SearchAccess(List.of(mandatory), 0, System.nanoTime() - 1);
        try {
            assertEquals(RagErrorCode.AUTHENTICATION_EXPIRED, assertThrows(RagException.class,
                    () -> selected.searchAuthorized(request, expired)).code());
            verifyNoInteractions(ledger, adapter, rank);
        } finally {
            selected.close();
        }
        var legacy = service("unexpected", adapter, adapter);
        try {
            // 未知配置不启用试点，仍应对合法请求执行原有两路。
            assertTrue(legacy.searchAuthorized(request, access()).candidates().isEmpty());
            verify(adapter, times(2)).search(any(), eq(request.query()), eq(List.of(mandatory)), eq(2), any());
            verifyNoInteractions(ledger);
            verifyNoInteractions(rank);
        } finally {
            legacy.close();
        }
    }

    @Test
    void expiredRecallWindowAndBackendOverrunNeverReachLedgerOrRerank() {
        var calls = new AtomicInteger();
        var service = service("fixed-v1", (s, q, filters, limit, time) -> {
            calls.incrementAndGet();
            return List.of(hit("a", 1, RagRecallMode.KEYWORD), hit("b", 1, RagRecallMode.KEYWORD),
                    hit("c", 1, RagRecallMode.KEYWORD));
        }, (s, q, filters, limit, time) -> List.of());
        try {
            long now = System.nanoTime();
            var queued = new SearchAccess(List.of(mandatory), now - TimeUnit.MILLISECONDS.toNanos(400),
                    now + TimeUnit.SECONDS.toNanos(1));
            assertEquals(RagErrorCode.TIMEOUT, assertThrows(RagException.class,
                    () -> service.searchAuthorized(request, queued)).code());
            assertEquals(0, calls.get());
            assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE, assertThrows(RagException.class,
                    () -> service.searchAuthorized(request, access())).code());
            assertEquals(1, calls.get());
            verifyNoInteractions(ledger, rank);
        } finally {
            service.close();
        }
    }

    @Test
    void failedBatchLogsOnlyCountersAndDoesNotFallbackOrRerank() {
        var logger = (Logger) LoggerFactory.getLogger(RagRetrievalService.class);
        Level original = logger.getLevel();
        var records = new ListAppender<ILoggingEvent>();
        records.start();
        logger.addAppender(records);
        logger.setLevel(Level.DEBUG);
        var privateId = "private-listing-123";
        RagRetrievalService.Recall keyword = (s, q, filters, limit, time) -> {
            assertEquals(List.of(mandatory), filters);
            return List.of(hit(privateId, 1, RagRecallMode.KEYWORD));
        };
        var service = service("fixed-v1", keyword, (s, q, filters, limit, time) -> {
            assertEquals(List.of(mandatory), filters);
            return List.of(hit(privateId, .8, RagRecallMode.VECTOR));
        });
        try {
            when(ledger.visibleBatch(anyString(), anyList(), any(Runnable.class))).thenAnswer(call -> {
                call.getArgument(2, Runnable.class).run();
                throw new IllegalStateException("private-error-body");
            });
            assertEquals(RagErrorCode.DEPENDENCY_UNAVAILABLE, assertThrows(RagException.class,
                    () -> service.searchAuthorized(request, access())).code());
            verify(ledger).visibleBatch(eq(request.spaceId()), anyList(), any(Runnable.class));
            verifyNoMoreInteractions(ledger);
            verifyNoInteractions(rank);
            assertEquals(1, records.list.size());
            var event = records.list.get(0);
            String line = event.getFormattedMessage();
            for (var expected : List.of("result=DEPENDENCY_UNAVAILABLE", "keywordAttempts=1", "vectorAttempts=1",
                    "ledgerReads=1", "rerankAttempts=0", "perRequest=1", "sharedSlots=1", "waiters=2",
                    "maxAdmissionNanos=50000000", "retryLimit=1")) assertTrue(line.contains(expected));
            for (var secret : List.of(privateId, "private-error-body", request.requestId(), request.query(), "active")) {
                assertFalse(line.contains(secret));
            }
            assertNull(event.getThrowableProxy());
        } finally {
            service.close();
            logger.detachAppender(records);
            logger.setLevel(original);
            records.stop();
        }
    }
}
