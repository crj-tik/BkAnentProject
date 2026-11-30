package com.bkanent.listing.service;

import com.bkanent.listing.model.ListingRelistPrecheckResponse;
import com.bkanent.listing.model.ListingRelistPrecheckResponse.Difference;
import com.bkanent.listing.model.ListingRelistPrecheckResponse.Issue;
import com.bkanent.listing.service.ListingDelistService.Facts;
import com.bkanent.listing.service.ListingDelistService.SnapshotResult;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/** Shared local evidence for preview and submission, never proof of Customer access or authority to list. */
final class ListingRelistComparison {
    private final List<Difference> differences = new ArrayList<>();
    private final List<Issue> issues = new ArrayList<>();

    static ListingRelistPrecheckResponse evaluate(long id, String status, Long version, Facts draft,
                                                  SnapshotResult snapshot, Long lastSaleRecordId) {
        var comparison = new ListingRelistComparison();
        String result = comparison.evaluate(status, version, draft, snapshot, lastSaleRecordId);
        return new ListingRelistPrecheckResponse(Long.toString(id), status, decimalId(version),
                decimalId(snapshot.delistRecordId()), decimalId(snapshot.listingVersion()), result,
                comparison.differences, comparison.issues);
    }

    private String evaluate(String status, Long version, Facts draft, SnapshotResult snapshot, Long lastSaleRecordId) {
        boolean pending = "PENDING_REVIEW".equals(status);
        if (!pending && !"OFFLINE".equals(status)) return "NOT_APPLICABLE";

        // A later sale with no corresponding real delist leaves this cycle without a usable baseline.
        boolean currentCycle = !pending && lastSaleRecordId != null && lastSaleRecordId.equals(snapshot.delistRecordId());
        Facts before = currentCycle ? snapshot.facts() : null;
        compareOwner(before == null ? null : before.ownerCustomerId(), draft.ownerCustomerId());
        compareText("title", before == null ? null : before.title(), draft.title());
        compareText("address", before == null ? null : before.address(), draft.address());
        compareText("layout", before == null ? null : before.layout(), draft.layout());
        compareQuantity("areaSquareMetres", before == null ? null : before.area(), draft.area());
        compareQuantity("askingPriceYuan", before == null ? null : before.askingPriceYuan(), draft.askingPriceYuan());

        if (lastSaleRecordId == null && "NO_DELIST_RECORDED".equals(snapshot.status())) {
            return "FIRST_APPLICATION_REQUIRED";
        }
        // A delist captures the ON_SALE version *before* the transition increments it. A future or
        // negative snapshot version cannot be evidence for this draft, even if its six facts look valid.
        if (!currentCycle || !"AVAILABLE".equals(snapshot.status()) || snapshot.listingVersion() == null
                || snapshot.listingVersion() < 0 || version != null && snapshot.listingVersion() >= version) {
            return "HISTORY_INSUFFICIENT";
        }
        // There is no cycle-bound rebind receipt yet. A positive new ID alone proves no such operation.
        if (!before.ownerCustomerId().equals(draft.ownerCustomerId())) return "OWNER_ADJUSTMENT_REQUIRED";
        if (!issues.isEmpty() || version == null || version < 0) return "CURRENT_FACTS_INVALID";
        return differences.isEmpty() ? "UNCHANGED" : "BASIC_FACTS_CHANGED";
    }

    private void compareOwner(Long before, Long after) {
        String field = "ownerCustomerId";
        if (after == null) issues.add(new Issue(field, "MISSING"));
        else if (after <= 0) issues.add(new Issue(field, "INVALID"));
        if (before != null && before > 0 && !before.equals(after)) {
            differences.add(new Difference(field, before.toString(), decimalId(after)));
            if (after != null && after > 0) issues.add(new Issue(field, "REBIND_NOT_VERIFIED"));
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
