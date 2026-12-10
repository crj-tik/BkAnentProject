package com.bkanent.customer.controller;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.service.CustomerActualViewingTimelineService;
import com.bkanent.customer.service.ListingAppointmentHistoryClient;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/customers/temporary-buyers/{buyerRef}/archived-appointment-history")
public class CustomerArchivedAppointmentController {
    private final CustomerActualViewingTimelineService timeline;
    private final ListingAppointmentHistoryClient listings;

    public CustomerArchivedAppointmentController(CustomerActualViewingTimelineService timeline,
                                                 ListingAppointmentHistoryClient listings) {
        this.timeline = timeline;
        this.listings = listings;
    }

    @GetMapping("/v1")
    public ResponseEntity<ApiResponse<ListingAppointmentHistoryClient.Page>> history(
            @PathVariable(name = "buyerRef") UUID buyerRef,
            @RequestParam(name = "limit", defaultValue = "10") int limit,
            @RequestParam(name = "after", defaultValue = "") String after) {
        String before = timeline.archiveDigest(buyerRef);
        // No transaction is held across the RPC. Recheck in a new local read before returning the result.
        var page = listings.history(buyerRef, limit, after, before);
        if (!before.equals(timeline.archiveDigest(buyerRef))) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(page));
    }
}
