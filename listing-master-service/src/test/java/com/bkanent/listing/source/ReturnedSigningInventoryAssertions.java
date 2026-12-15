package com.bkanent.listing.source;

import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

public final class ReturnedSigningInventoryAssertions {
    private ReturnedSigningInventoryAssertions() { }

    private static ListingHandoffSigningDraftFacts.StoreScope scope(long company, long org, long store, long actor) {
        return new ListingHandoffSigningDraftFacts.StoreScope(company, org, store, actor, 41);
    }

    public static void blocked(JdbcTemplate jdbc) {
        var result = new ListingHandoffReturnedSigningFacts(jdbc).inspect(scope(101, 881, 1881, 123));
        assertTrue(result.blocked());
        assertTrue(result.items().isEmpty());
    }

    public static void none(JdbcTemplate jdbc) {
        var result = new ListingHandoffReturnedSigningFacts(jdbc).inspect(scope(101, 881, 1881, 123));
        assertFalse(result.blocked());
        assertTrue(result.items().isEmpty());
    }

    public static void exact(JdbcTemplate jdbc, String signing, String returned, long rev) {
        var source = new ListingHandoffReturnedSigningFacts(jdbc);
        var result = source.inspect(scope(101, 881, 1881, 123));
        assertFalse(result.blocked());
        assertEquals(1, result.items().size());
        var item = result.items().get(0);
        assertEquals(signing, item.signingId());
        assertEquals(returned, item.returnId());
        assertEquals(rev, item.returnRevision());
        assertEquals(rev-1, item.materialRevision());
        assertTrue(item.digest().matches("[a-f0-9]{64}"));
        assertNotNull(item.businessDate());
        assertTrue(source.inspect(scope(101, 882, 8, 123)).items().isEmpty());
        assertTrue(source.inspect(scope(101, 881, 1881, 456)).items().isEmpty());
        assertTrue(source.inspect(scope(102, 881, 1881, 123)).items().isEmpty());
        assertTrue(source.inspect(scope(101, 881, 8, 123)).blocked());
    }
}
