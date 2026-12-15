package com.bkanent.listing.source;

import java.time.LocalDate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 真 MySQL 只读账号读本轮实际 API 生成的数据，不写或者绕过业务授权。 */
public final class PackagedReturnedTransferInventory {
    public static void main(String[] args) {
        var ds = new DriverManagerDataSource(args[0], "bk_sale_listing_reader", System.getenv("BK_TEST_LISTING_READ_PW"));
        var source = new ListingHandoffReturnedTransferFacts(new JdbcTemplate(ds));
        var base = switch (args[1]) {
            case "first-before" -> new ListingHandoffSigningDraftFacts.StoreScope(50, 882, 1882, 105, 403);
            case "corrected-cold" -> new ListingHandoffSigningDraftFacts.StoreScope(50, 881, 1881, 103, 401);
            default -> throw new IllegalArgumentException("未知阶段");
        };
        var result = source.inspect(base);
        var wrong = source.inspect(new ListingHandoffSigningDraftFacts.StoreScope(50, 882, 1882, 103, 401));
        if (result.blocked() || result.items().size() != 1 || !wrong.items().isEmpty()
                || !LocalDate.parse(args[2]).equals(result.items().get(0).businessDate())
                || result.items().get(0).evidenceRevision() != ("first-before".equals(args[1]) ? 1 : 2)) {
            throw new AssertionError("独立门店现退回范围与原材料证明不一致");
        }
        var legacyOrUnknown = source.inspect(new ListingHandoffSigningDraftFacts.StoreScope(50, 881, 1881, 103, 401));
        if ("first-before".equals(args[1]) && (!legacyOrUnknown.blocked() || !legacyOrUnknown.items().isEmpty())) {
            throw new AssertionError("主动补件缺可信范围，不能用同人的首份材料冒充完整");
        }
        System.out.println("TRANSFER_RETURN_HANDOFF_NATIVE_" + args[1].toUpperCase(java.util.Locale.ROOT).replace('-', '_') + "_OK");
    }
}
