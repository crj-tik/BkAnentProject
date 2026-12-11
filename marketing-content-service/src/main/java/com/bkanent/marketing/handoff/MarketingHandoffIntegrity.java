package com.bkanent.marketing.handoff;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 只核对服务端已验证的证据，不验证来源签名，不签发权限、不接收客户端请求、不执行移交。
 * 没有正式的权威提供方和提交时复核，本结果不能用于办结或变更权限。
 */
final class MarketingHandoffIntegrity {
    private MarketingHandoffIntegrity() { }

    static Review review(Assignment assignment, Inventory frozen, Inventory current, Eligibility eligibility,
                         List<Acceptance> acceptances, Instant now) {
        if (now == null || assignment == null || frozen == null || current == null || eligibility == null || acceptances == null) {
            return Review.MISSING_EVIDENCE;
        }
        if (!present(assignment.ref()) || assignment.version() < 1 || assignment.owner() < 1
                || assignment.receiver() < 1 || assignment.owner() == assignment.receiver()
                || !effective(assignment.validFrom(), assignment.expiresAt(), now)) {
            return Review.INVALID_ASSIGNMENT;
        }
        // 两类清单必须由领域权威逐项完整盘点，不能从本人待审分页推定其他项不存在。
        if (!frozen.complete() || !current.complete()) return Review.INCOMPLETE_INVENTORY;
        if (!frozen.validFor(assignment, now) || !current.validFor(assignment, now)
                || current.checkedAt().isBefore(frozen.checkedAt())) return Review.INVALID_INVENTORY;
        if (!frozen.ref().equals(current.ref()) || frozen.version() != current.version()) return Review.INVENTORY_CHANGED;
        var expected = index(frozen.items());
        var rechecked = index(current.items());
        if (expected == null || rechecked == null) return Review.INVALID_INVENTORY;
        if (!expected.equals(rechecked)) return Review.INVENTORY_CHANGED;

        // 账户启用、同店、管理权限都不能替代在岗经纪凭据和同一接手人的逐项权限。
        if (eligibility.receiver() != assignment.receiver() || !eligibility.accountActive() || !eligibility.onDutyBroker()
                || !effective(eligibility.validFrom(), eligibility.expiresAt(), now)
                || eligibility.validFrom().isBefore(current.checkedAt())
                || eligibility.allowedItems() == null || !eligibility.allowedItems().containsAll(expected.values())) {
            return Review.INELIGIBLE_RECEIVER;
        }
        Set<Item> received = new HashSet<>();
        Set<String> receipts = new HashSet<>();
        for (var acceptance : acceptances) {
            if (acceptance == null || !present(acceptance.receiptRef()) || !assignment.ref().equals(acceptance.assignmentRef())
                    || assignment.version() != acceptance.assignmentVersion()
                    || !frozen.ref().equals(acceptance.inventoryRef()) || frozen.version() != acceptance.inventoryVersion()
                    || acceptance.acceptedAt() == null || acceptance.acceptedAt().isBefore(frozen.checkedAt())
                    || !effective(assignment.validFrom(), assignment.expiresAt(), acceptance.acceptedAt())
                    || acceptance.acceptedAt().isAfter(now)) {
                return Review.INVALID_ACCEPTANCE;
            }
            if (acceptance.receiver() != assignment.receiver()) return Review.WRONG_RECEIVER;
            // 回执号和确切清单项都不能重复计数；同一项在旧版本与新版之间不继承接收。
            Item item = acceptance.item();
            if (item == null || !item.equals(expected.get(item.key()))) return Review.ITEM_VERSION_MISMATCH;
            if (!receipts.add(acceptance.receiptRef()) || !received.add(item)) return Review.DUPLICATE_ACCEPTANCE;
        }
        return received.size() == expected.size() ? Review.EVIDENCE_MATCHED_FOR_REVIEW : Review.MISSING_ACCEPTANCE;
    }

    private static Map<ItemKey, Item> index(List<Item> items) {
        Map<ItemKey, Item> index = new HashMap<>();
        for (Item item : items) {
            if (item == null || item.kind() == null || !present(item.ref()) || !present(item.version())
                    || index.putIfAbsent(item.key(), item) != null) return null;
        }
        return index;
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    private static boolean effective(Instant from, Instant until, Instant at) {
        return from != null && until != null && at != null && !at.isBefore(from) && at.isBefore(until);
    }

    enum Review {
        EVIDENCE_MATCHED_FOR_REVIEW, MISSING_EVIDENCE, INVALID_ASSIGNMENT, INCOMPLETE_INVENTORY, INVALID_INVENTORY,
        INVENTORY_CHANGED, INELIGIBLE_RECEIVER, INVALID_ACCEPTANCE, WRONG_RECEIVER, ITEM_VERSION_MISMATCH,
        DUPLICATE_ACCEPTANCE, MISSING_ACCEPTANCE
    }

    enum Kind { MATERIAL, OPEN_WORK }

    record Item(Kind kind, String ref, String version) {
        private ItemKey key() { return new ItemKey(kind, ref); }
    }

    private record ItemKey(Kind kind, String ref) { }

    record Assignment(String ref, long version, long owner, long receiver, Instant validFrom, Instant expiresAt) { }

    // checkedAt 是权威完成盘点/复查时间，version 在两类清单任何一项变化后必须改变。
    record Inventory(String ref, long version, long owner, boolean completeMaterialLibrary, boolean completeOpenWork,
                     Instant checkedAt, Instant evidenceExpiresAt, List<Item> items) {
        private boolean complete() { return completeMaterialLibrary && completeOpenWork && items != null; }

        private boolean validFor(Assignment assignment, Instant now) {
            return present(ref) && version > 0 && owner == assignment.owner()
                    && effective(checkedAt, evidenceExpiresAt, now) && !checkedAt.isBefore(assignment.validFrom());
        }
    }

    // validFrom 是本次在岗及逐项权限核实时间，而非账户创建时间或长期角色授予时间。
    record Eligibility(long receiver, boolean accountActive, boolean onDutyBroker,
                       Instant validFrom, Instant expiresAt, Set<Item> allowedItems) { }

    record Acceptance(String receiptRef, String assignmentRef, long assignmentVersion, String inventoryRef,
                      long inventoryVersion, long receiver, Item item, Instant acceptedAt) { }
}
