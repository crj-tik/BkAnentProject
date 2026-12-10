package com.bkanent.customer.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.service.CustomerArchivedTimelineService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/customers/temporary-buyers/{buyerRef}/archived-timeline")
public class CustomerArchivedTimelineController {
    private final CustomerArchivedTimelineService timeline;

    public CustomerArchivedTimelineController(CustomerArchivedTimelineService timeline) {
        this.timeline = timeline;
    }

    @GetMapping("/v1")
    public ResponseEntity<ApiResponse<CustomerArchivedTimelineService.Page>> history(
            @PathVariable(name = "buyerRef") UUID buyerRef,
            @RequestParam(name = "limit", defaultValue = "10") int limit,
            @RequestParam(name = "after", defaultValue = "") String after) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(timeline.history(buyerRef, limit, after)));
    }
}
