package com.bkanent.listing.source;

import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 复用实际退回事实，以仅 SELECT 的合成账户直接核只读来源。 */
public final class PackagedReturnedSigningInventory {
    public static void main(String[] args) {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:mysql://127.0.0.1:" + args[0]
                + "/bk_listing?allowPublicKeyRetrieval=true&useSSL=false", "signed_inventory_reader",
                System.getenv("BK_SIGNING_INVENTORY_DB_PASSWORD")));
        var source = new ListingHandoffReturnedSigningFacts(jdbc);
        var scope = new ListingHandoffSigningDraftFacts.StoreScope(50, 881, 1881, 103, 401);
        var expected = Set.of(args[2].split(","));
        long expectedRevision = Long.parseLong(args[3]);
        var facts = source.inspect(scope);
        require(!facts.blocked(), "同店现退不可阻断");
        require(facts.items().size() == expected.size(), "退回数不匹配");
        require(facts.items().stream().map(ListingHandoffReturnedSigningFacts.Item::returnId)
                .collect(Collectors.toSet()).equals(expected), "不是原退回");
        for (var item : facts.items()) {
            require(item.returnRevision() == expectedRevision && item.materialRevision() == expectedRevision - 1, "错材料修订");
            var bytes = expectedRevision == 2
                    ? jdbc.queryForObject("SELECT request_hash FROM listing_signing_registration WHERE signing_id=?",
                    byte[].class, item.signingId())
                    : jdbc.queryForObject("SELECT request_hash FROM listing_signing_revision WHERE signing_id=? AND revision_after=?",
                    byte[].class, item.signingId(), item.materialRevision());
            require(item.digest().equals(java.util.HexFormat.of().formatHex(bytes)), "不是原材料摘要");
        }
        var otherStore = source.inspect(new ListingHandoffSigningDraftFacts.StoreScope(50, 882, 1882, 103, 401));
        require(!otherStore.blocked() && otherStore.items().isEmpty(), "办理店不能读旧归属事实");
        var otherActor = source.inspect(new ListingHandoffSigningDraftFacts.StoreScope(50, 881, 1881, 199, 401));
        require(otherActor.items().isEmpty(), "不是原经办");
        var ambiguous = source.inspect(new ListingHandoffSigningDraftFacts.StoreScope(50, 881, 1882, 103, 401));
        require(ambiguous.blocked() && ambiguous.items().isEmpty(), "冲突门店只能阻断");
        System.out.println("HANDOFF_SIGNING_RETURN_READONLY_" + args[1] + "_OK");
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
