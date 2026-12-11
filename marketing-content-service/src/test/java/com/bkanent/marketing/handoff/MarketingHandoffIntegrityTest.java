package com.bkanent.marketing.handoff;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static com.bkanent.marketing.handoff.MarketingHandoffIntegrity.*;
import static com.bkanent.marketing.handoff.MarketingHandoffIntegrity.Review.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

class MarketingHandoffIntegrityTest {
    private static final Instant NOW = Instant.parse("2026-12-11T04:30:00Z");
    private static final Instant ASSIGNED = NOW.minusSeconds(100);
    private static final Instant FROZEN_AT = NOW.minusSeconds(80);
    private static final Instant ACCEPTED = NOW.minusSeconds(60);
    private static final Instant CURRENT_AT = NOW.minusSeconds(20);
    private static final Instant CHECKED_AT = NOW.minusSeconds(10);
    private static final Instant EXPIRES = NOW.plusSeconds(30);
    private static final Assignment ASSIGNMENT = new Assignment("assignment-1", 2, 41, 42, ASSIGNED, EXPIRES);
    private static final Item PRIVATE_IMAGE = new Item(Kind.MATERIAL, "never-used-private-image", "1");
    private static final Item WORK = new Item(Kind.OPEN_WORK, "pending-decision", "3");
    private static final Item UPDATED_WORK = new Item(Kind.OPEN_WORK, "pending-decision", "4");
    private static final List<Item> ITEMS = List.of(PRIVATE_IMAGE, WORK);
    private static final Inventory FROZEN = inventory(3, 41, true, true, FROZEN_AT, EXPIRES, ITEMS);
    private static final Inventory CURRENT = inventory(3, 41, true, true, CURRENT_AT, EXPIRES, List.of(WORK, PRIVATE_IMAGE));
    private static final Eligibility ELIGIBLE = new Eligibility(42, true, true, CHECKED_AT, EXPIRES, Set.copyOf(ITEMS));
    private static final Acceptance IMAGE_RECEIPT = receipt("image-receipt", 42, PRIVATE_IMAGE, 3, ACCEPTED);
    private static final Acceptance WORK_RECEIPT = receipt("work-receipt", 42, WORK, 3, ACCEPTED);
    private static final List<Acceptance> RECEIPTS = List.of(IMAGE_RECEIPT, WORK_RECEIPT);

    @Test
    void completeEvidenceMatchesForReviewButDoesNotIssueHandoff() {
        assertEquals(EVIDENCE_MATCHED_FOR_REVIEW, review(ASSIGNMENT, FROZEN, CURRENT, ELIGIBLE, RECEIPTS, NOW));
        // 空清单也必须由两个权威域明确证明完整，不能以一次空分页作证。
        var frozenEmpty = inventory(4, 41, true, true, FROZEN_AT, EXPIRES, List.of());
        var currentEmpty = inventory(4, 41, true, true, CURRENT_AT, EXPIRES, List.of());
        var eligible = new Eligibility(42, true, true, CHECKED_AT, EXPIRES, Set.of());
        assertEquals(EVIDENCE_MATCHED_FOR_REVIEW, review(ASSIGNMENT, frozenEmpty, currentEmpty, eligible, List.of(), NOW));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("blockedEvidence")
    void incompleteOrMismatchedEvidenceCannotPass(String scenario, Assignment assignment, Inventory frozen, Inventory current,
                                                   Eligibility eligibility, List<Acceptance> acceptances, Review expected) {
        assertEquals(expected, review(assignment, frozen, current, eligibility, acceptances, NOW), scenario);
    }

    private static Stream<Arguments> blockedEvidence() {
        return Stream.of(
                scenario("没可信指派", null, FROZEN, CURRENT, ELIGIBLE, RECEIPTS, MISSING_EVIDENCE),
                scenario("没有不同的接手人", new Assignment("assignment-1", 2, 41, 41, ASSIGNED, EXPIRES),
                        FROZEN, CURRENT, ELIGIBLE, RECEIPTS, INVALID_ASSIGNMENT),
                scenario("指派已到期", new Assignment("assignment-1", 2, 41, 42, ASSIGNED, NOW),
                        FROZEN, CURRENT, ELIGIBLE, RECEIPTS, INVALID_ASSIGNMENT),
                scenario("未证明全库", ASSIGNMENT, inventory(3, 41, false, true, FROZEN_AT, EXPIRES, ITEMS),
                        CURRENT, ELIGIBLE, RECEIPTS, INCOMPLETE_INVENTORY),
                scenario("未证明未结业务完整", ASSIGNMENT, FROZEN, inventory(3, 41, true, false, CURRENT_AT, EXPIRES, ITEMS),
                        ELIGIBLE, RECEIPTS, INCOMPLETE_INVENTORY),
                scenario("旧盘点已失效", ASSIGNMENT, inventory(3, 41, true, true, FROZEN_AT, NOW, ITEMS),
                        CURRENT, ELIGIBLE, RECEIPTS, INVALID_INVENTORY),
                scenario("旧清单版本", ASSIGNMENT, FROZEN, inventory(4, 41, true, true, CURRENT_AT, EXPIRES, ITEMS),
                        ELIGIBLE, RECEIPTS, INVENTORY_CHANGED),
                scenario("清单没升版但事项已改", ASSIGNMENT, FROZEN,
                        inventory(3, 41, true, true, CURRENT_AT, EXPIRES, List.of(PRIVATE_IMAGE, UPDATED_WORK)),
                        ELIGIBLE, RECEIPTS, INVENTORY_CHANGED),
                scenario("新生私图漏盘", ASSIGNMENT, FROZEN, inventory(3, 41, true, true, CURRENT_AT, EXPIRES,
                        List.of(PRIVATE_IMAGE, WORK, new Item(Kind.MATERIAL, "new-private-image", "1"))),
                        ELIGIBLE, RECEIPTS, INVENTORY_CHANGED),
                scenario("重复盘点项", ASSIGNMENT, FROZEN, inventory(3, 41, true, true, CURRENT_AT, EXPIRES,
                        List.of(PRIVATE_IMAGE, WORK, PRIVATE_IMAGE)), ELIGIBLE, RECEIPTS, INVALID_INVENTORY),
                scenario("他人清单", ASSIGNMENT, FROZEN, inventory(3, 43, true, true, CURRENT_AT, EXPIRES, ITEMS),
                        ELIGIBLE, RECEIPTS, INVALID_INVENTORY),
                scenario("账户启用但无在岗凭据", ASSIGNMENT, FROZEN, CURRENT,
                        new Eligibility(42, true, false, CHECKED_AT, EXPIRES, Set.copyOf(ITEMS)), RECEIPTS, INELIGIBLE_RECEIVER),
                scenario("接手账号已停权", ASSIGNMENT, FROZEN, CURRENT,
                        new Eligibility(42, false, true, CHECKED_AT, EXPIRES, Set.copyOf(ITEMS)), RECEIPTS, INELIGIBLE_RECEIVER),
                scenario("接手人只有素材权限", ASSIGNMENT, FROZEN, CURRENT,
                        new Eligibility(42, true, true, CHECKED_AT, EXPIRES, Set.of(PRIVATE_IMAGE)), RECEIPTS, INELIGIBLE_RECEIVER),
                scenario("权限核验早于最新盘点", ASSIGNMENT, FROZEN, CURRENT,
                        new Eligibility(42, true, true, FROZEN_AT, EXPIRES, Set.copyOf(ITEMS)), RECEIPTS, INELIGIBLE_RECEIVER),
                scenario("漏交从未用过的私图", ASSIGNMENT, FROZEN, CURRENT, ELIGIBLE, List.of(WORK_RECEIPT), MISSING_ACCEPTANCE),
                scenario("漏交未结事项", ASSIGNMENT, FROZEN, CURRENT, ELIGIBLE, List.of(IMAGE_RECEIPT), MISSING_ACCEPTANCE),
                scenario("拆给两人", ASSIGNMENT, FROZEN, CURRENT, ELIGIBLE,
                        List.of(IMAGE_RECEIPT, receipt("work-receipt", 43, WORK, 3, ACCEPTED)), WRONG_RECEIVER),
                scenario("回执来自旧盘点", ASSIGNMENT, FROZEN, CURRENT, ELIGIBLE,
                        List.of(IMAGE_RECEIPT, receipt("work-receipt", 42, WORK, 2, ACCEPTED)), INVALID_ACCEPTANCE),
                scenario("回执引用其他指派版本", ASSIGNMENT, FROZEN, CURRENT, ELIGIBLE,
                        List.of(IMAGE_RECEIPT, new Acceptance("work-receipt", "assignment-1", 1, "inventory-1", 3, 42, WORK, ACCEPTED)),
                        INVALID_ACCEPTANCE),
                scenario("回执用了其他事项版本", ASSIGNMENT, FROZEN, CURRENT, ELIGIBLE,
                        List.of(IMAGE_RECEIPT, receipt("work-receipt", 42, UPDATED_WORK, 3, ACCEPTED)), ITEM_VERSION_MISMATCH),
                scenario("重复回执不能抵漏项", ASSIGNMENT, FROZEN, CURRENT, ELIGIBLE,
                        List.of(IMAGE_RECEIPT, IMAGE_RECEIPT), DUPLICATE_ACCEPTANCE),
                scenario("同一回执号不能用于两项", ASSIGNMENT, FROZEN, CURRENT, ELIGIBLE,
                        List.of(IMAGE_RECEIPT, receipt("image-receipt", 42, WORK, 3, ACCEPTED)), DUPLICATE_ACCEPTANCE),
                scenario("同一项重复接收不是两项", ASSIGNMENT, FROZEN, CURRENT, ELIGIBLE,
                        List.of(IMAGE_RECEIPT, receipt("another-receipt", 42, PRIVATE_IMAGE, 3, ACCEPTED)), DUPLICATE_ACCEPTANCE),
                scenario("冻结前的回执不算", ASSIGNMENT, FROZEN, CURRENT, ELIGIBLE,
                        List.of(IMAGE_RECEIPT, receipt("work-receipt", 42, WORK, 3, ASSIGNED)), INVALID_ACCEPTANCE));
    }

    private static Arguments scenario(String label, Assignment assignment, Inventory frozen, Inventory current,
                                      Eligibility eligibility, List<Acceptance> receipts, Review result) {
        return Arguments.of(label, assignment, frozen, current, eligibility, receipts, result);
    }

    private static Inventory inventory(long version, long owner, boolean material, boolean work, Instant checkedAt,
                                       Instant expiresAt, List<Item> items) {
        return new Inventory("inventory-1", version, owner, material, work, checkedAt, expiresAt, items);
    }

    private static Acceptance receipt(String id, long receiver, Item item, long inventoryVersion, Instant accepted) {
        return new Acceptance(id, "assignment-1", 2, "inventory-1", inventoryVersion, receiver, item, accepted);
    }
}
