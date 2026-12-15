package com.bkanent.listing.source;

import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

public final class ReturnedTransferInventoryAssertions {
    private ReturnedTransferInventoryAssertions() { }

    private static ListingHandoffSigningDraftFacts.StoreScope scope(long company, long org, long store, long actor) {
        return new ListingHandoffSigningDraftFacts.StoreScope(company, org, store, actor, 41);
    }

    public static void pending(JdbcTemplate jdbc, String submission, long revision) {
        var source = new ListingHandoffReturnedTransferFacts(jdbc);
        var result = source.inspectPending(scope(101, 881, 1881, 123), 9);
        assertFalse(result.blocked());
        if (submission == null) {
            assertTrue(result.items().isEmpty());
            return;
        }
        assertEquals(1, result.items().size());
        var item = result.items().get(0);
        assertEquals(submission, item.submissionId());
        assertEquals(revision, item.evidenceRevision());
        assertNotNull(item.materialDigest());
        assertTrue(source.inspectPending(scope(101, 882, 1882, 123), 9).items().isEmpty());
        assertTrue(source.inspectPending(scope(101, 881, 1881, 321), 9).items().isEmpty());
        assertTrue(source.inspectPending(scope(101, 881, 1881, 123), 10).blocked());
    }

    public static void blocked(JdbcTemplate jdbc) {
        var facts = new ListingHandoffReturnedTransferFacts(jdbc).inspect(scope(101, 881, 1881, 123));
        assertTrue(facts.blocked());
        assertTrue(facts.items().isEmpty());
    }

    public static void none(JdbcTemplate jdbc) {
        var facts = new ListingHandoffReturnedTransferFacts(jdbc).inspect(scope(101, 881, 1881, 123));
        assertFalse(facts.blocked());
        assertTrue(facts.items().isEmpty());
    }

    public static void exact(JdbcTemplate jdbc, String returnId, String submission, long revision) {
        var source = new ListingHandoffReturnedTransferFacts(jdbc);
        var result = source.inspect(scope(101, 881, 1881, 123));
        assertFalse(result.blocked());
        assertEquals(1, result.items().size());
        var item = result.items().get(0);
        assertEquals(returnId, item.returnId());
        assertEquals(submission, item.submissionId());
        assertEquals(revision, item.evidenceRevision());
        assertNotNull(item.businessDate());
        assertTrue(source.inspect(scope(101, 882, 1882, 123)).items().isEmpty());
        assertTrue(source.inspect(scope(101, 881, 1881, 321)).items().isEmpty());
        assertTrue(source.inspect(scope(102, 881, 1881, 123)).items().isEmpty());
        assertTrue(source.inspect(scope(101, 881, 1882, 123)).blocked());
    }
}
