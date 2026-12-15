package com.bkanent.listing.source;

import java.time.LocalDate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 真 MySQL 只读账号读本轮实际 API 生成的数据，不写或者绕过业务授权。 */
public final class PackagedReturnedTransferInventory {
    public static void main(String[] args) {
        var ds = new DriverManagerDataSource(args[0], "bk_sale_listing_reader", System.getenv("BK_TEST_LISTING_READ_PW"));
        var jdbc = new JdbcTemplate(ds);
        var source = new ListingHandoffReturnedTransferFacts(jdbc);
        if ("pending-cold".equals(args[1])) {
            // 本轮实际 Auth 签发、冷库仍保存的映射版；另用不同版本证明拒绝。
            var mappings = jdbc.queryForList("""
                    SELECT attributed_mapping_version FROM listing_transfer_correction_day_store_origin
                    WHERE actor_user_id=105 AND attributed_store_org_id=882 AND attributed_store_business_id=1882
                    """, Long.class);
            if (mappings.size()!=1) throw new AssertionError("隔离新店只有一份真实补正来源");
            long mapping=mappings.get(0);
            var currentScope = new ListingHandoffSigningDraftFacts.StoreScope(50,882,1882,105,403);
            var current = source.inspectPending(currentScope,mapping);
            var legacy = source.inspectPending(new ListingHandoffSigningDraftFacts.StoreScope(50,881,1881,103,401),mapping);
            if (current.blocked() || current.items().size()!=1 || !legacy.blocked() || !legacy.items().isEmpty()
                    || !source.inspectPending(currentScope,mapping+1).blocked()) {
                throw new AssertionError("现待审补正和旧无证材料不可混为已知空");
            }
            var item=current.items().get(0);
            if (!item.correction() || item.evidenceRevision()!=2 || !LocalDate.parse(args[2]).equals(item.businessDate())
                    || !source.inspect(currentScope).items().isEmpty()) {
                throw new AssertionError("待审补正必须是本站现有确切版而非现退回");
            }
            System.out.println("TRANSFER_PENDING_HANDOFF_NATIVE_COLD_NO_REVIEW_OK");
            return;
        }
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
