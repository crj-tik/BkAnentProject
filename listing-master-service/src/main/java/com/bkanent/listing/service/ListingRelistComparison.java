package com.bkanent.listing.service;

import com.bkanent.listing.model.ListingRelistPrecheckResponse;
import com.bkanent.listing.model.ListingRelistPrecheckResponse.Difference;
import com.bkanent.listing.model.ListingRelistPrecheckResponse.Issue;
import com.bkanent.listing.service.ListingDelistService.Facts;
import com.bkanent.listing.service.ListingDelistService.ManagedDraft;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/** Shared local evidence for preview and submission, never proof of Customer access or authority to list. */
final class ListingRelistComparison {
    private final List<Difference> differences = new ArrayList<>();
    private final List<Issue> issues = new ArrayList<>();

    static ListingRelistPrecheckResponse evaluate(long id, ManagedDraft row) {
        var comparison = new ListingRelistComparison();
        String result = comparison.evaluate(row);
        return new ListingRelistPrecheckResponse(Long.toString(id), row.status(), decimalId(row.version()),
                decimalId(row.snapshot().delistRecordId()), decimalId(row.snapshot().listingVersion()), result,
                comparison.differences, comparison.issues);
    }

    private String evaluate(ManagedDraft row) {
        boolean pending = "PENDING_REVIEW".equals(row.status());
        if (!pending && !"OFFLINE".equals(row.status())) return "NOT_APPLICABLE";

        var snapshot = row.snapshot();
        var draft = row.draft();
        boolean currentCycle = !pending && row.lastSaleRecordId() != null
                && row.lastSaleRecordId().equals(snapshot.delistRecordId());
        Facts before = currentCycle ? snapshot.facts() : null;
        boolean verified = row.currentOwnerBindingVerified();
        compareOwner(before == null ? null : before.ownerCustomerId(), draft.ownerCustomerId(), verified);
        compareText("title", before == null ? null : before.title(), draft.title());
        compareText("address", before == null ? null : before.address(), draft.address());
        compareText("layout", before == null ? null : before.layout(), draft.layout());
        compareQuantity("areaSquareMetres", before == null ? null : before.area(), draft.area());
        compareQuantity("askingPriceYuan", before == null ? null : before.askingPriceYuan(), draft.askingPriceYuan());

        if (row.lastSaleRecordId() == null && "NO_DELIST_RECORDED".equals(snapshot.status())) {
            return "FIRST_APPLICATION_REQUIRED";
        }
        if (!row.relistCycleAvailable()) return "HISTORY_INSUFFICIENT";
        boolean ownerChanged = !before.ownerCustomerId().equals(draft.ownerCustomerId());
        if (ownerChanged && !verified) return "OWNER_ADJUSTMENT_REQUIRED";
        if (!issues.isEmpty()) return "CURRENT_FACTS_INVALID";
        if (ownerChanged) return "OWNER_REBIND_VERIFIED";
        return differences.isEmpty() ? "UNCHANGED" : "BASIC_FACTS_CHANGED";
    }

    private void compareOwner(Long before, Long after, boolean verified) {
        String field = "ownerCustomerId";
        if (after == null) issues.add(new Issue(field, "MISSING"));
        else if (after <= 0) issues.add(new Issue(field, "INVALID"));
        if (before != null && before > 0 && !before.equals(after)) {
            differences.add(new Difference(field, before.toString(), decimalId(after)));
            if (after != null && after > 0 && !verified) issues.add(new Issue(field, "REBIND_NOT_VERIFIED"));
        }
    }

    private void compareText(String field, String before, String after) {
        if (after == null) issues.add(new Issue(field, "MISSING"));
        else if (after.isBlank()) issues.add(new Issue(field, "INVALID"));
        if (before != null && !before.isBlank() && !before.equals(after)) {
            differences.add(new Difference(field, before, after));
        }
    }

    private void compareQuantity(String field, BigDecimal before, BigDecimal after) {
        if (after == null) issues.add(new Issue(field, "MISSING"));
        else if (after.signum() <= 0) issues.add(new Issue(field, "INVALID"));
        if (before != null && before.signum() > 0 && (after == null || before.compareTo(after) != 0)) {
            differences.add(new Difference(field, before.toPlainString(), after == null ? null : after.toPlainString()));
        }
    }

    private static String decimalId(Long value) { return value == null ? null : value.toString(); }
}
