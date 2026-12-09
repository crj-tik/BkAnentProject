package com.bkanent.customer.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.service.CustomerActualViewingTimelineService;
import com.bkanent.customer.service.CustomerActualViewingTimelineService.Page;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/customers")
public class CustomerActualViewingTimelineController {
    private final CustomerActualViewingTimelineService timeline;

    public CustomerActualViewingTimelineController(CustomerActualViewingTimelineService timeline) {
        this.timeline = timeline;
    }

    @GetMapping("/{buyerId}/actual-viewing-timeline/v1")
    public ResponseEntity<ApiResponse<Page>> history(@PathVariable(name = "buyerId") long buyerId,
            @RequestParam(name = "limit", defaultValue = "10") int limit,
            @RequestParam(name = "after", defaultValue = "") String after) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(timeline.history(buyerId, limit, after)));
    }

    @GetMapping("/temporary-buyers/{buyerRef}/archived-viewing-timeline/v1")
    public ResponseEntity<ApiResponse<Page>> archivedHistory(@PathVariable(name = "buyerRef") UUID buyerRef,
            @RequestParam(name = "limit", defaultValue = "10") int limit,
            @RequestParam(name = "after", defaultValue = "") String after) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.ok(timeline.archivedHistory(buyerRef, limit, after)));
    }
}
