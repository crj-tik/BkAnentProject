package com.bkanent.listing.source;

import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

public final class SigningDraftInventoryAssertions {
    private SigningDraftInventoryAssertions() { }

    public static void check(JdbcTemplate jdbc, String draftId) {
        var source = new ListingHandoffSigningDraftFacts(jdbc);
        var original = new ListingHandoffSigningDraftFacts.StoreScope(100, 881, 1881, 123, 41);
        var otherStore = new ListingHandoffSigningDraftFacts.StoreScope(100, 882, 1882, 123, 41);
        var anotherActor = new ListingHandoffSigningDraftFacts.StoreScope(100, 881, 1881, 321, 41);
        var snapshot = source.inspect(original);
        assertFalse(snapshot.blocked());
        assertEquals(1, snapshot.items().size());
        var row = snapshot.items().get(0);
        assertEquals(draftId, row.draftId());
        assertEquals(5, row.listingVersion());
        assertEquals(1882, row.currentStoreBusinessId());
        assertTrue(source.inspect(otherStore).items().isEmpty());
        assertTrue(source.inspect(anotherActor).items().isEmpty());
        assertTrue(source.inspect(new ListingHandoffSigningDraftFacts.StoreScope(101, 881, 1881, 123, 41)).items().isEmpty());
        assertTrue(source.inspect(new ListingHandoffSigningDraftFacts.StoreScope(100, 881, 1882, 123, 41)).blocked());

        jdbc.update("UPDATE listing_info SET version=6 WHERE id=11");
        assertTrue(source.inspect(original).blocked());
        assertTrue(source.inspect(original).items().isEmpty());
        jdbc.update("UPDATE listing_info SET version=5 WHERE id=11");
        jdbc.update("UPDATE listing_signing_draft_day_store_origin SET command_id='wrong-origin' WHERE draft_id=?", draftId);
        assertTrue(source.inspect(original).blocked());
        assertTrue(source.inspect(original).items().isEmpty());
        jdbc.update("UPDATE listing_signing_draft_day_store_origin SET command_id='draft-store-one' WHERE draft_id=?", draftId);
        jdbc.update("""
                INSERT INTO listing_signing_draft(draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,
                    actor_user_id,broker_id,request_id,created_ms)
                SELECT '00000000-0000-0000-0000-000000000999',listing_id,listing_version,buyer_profile_id,seller_profile_id,
                    actor_user_id,broker_id,'source-legacy-test',created_ms
                FROM listing_signing_draft WHERE draft_id=?
                """, draftId);
        assertTrue(source.inspect(original).blocked());
        assertTrue(source.inspect(original).items().isEmpty());
        jdbc.update("DELETE FROM listing_signing_draft WHERE request_id='source-legacy-test'");
    }

    public static void checkSubmitted(JdbcTemplate jdbc) {
        var source = new ListingHandoffSigningDraftFacts(jdbc);
        var snapshot = source.inspect(new ListingHandoffSigningDraftFacts.StoreScope(100, 881, 1881, 123, 41));
        assertFalse(snapshot.blocked());
        assertTrue(snapshot.items().isEmpty());
    }
}
