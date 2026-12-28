package com.bkanent.customer.controller;

import com.bkanent.common.authz.ViewingHistoryReviewProof;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.service.ViewingAnomalyLiveService;
import com.bkanent.customer.service.ViewingHistoryReviewService.BuyerKind;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("!viewing-history-rehearsal")
@ConditionalOnProperty(prefix="customer.viewing-history",name="enabled",havingValue="true")
@RequestMapping(ViewingHistoryReviewProof.ANOMALIES)
public final class ViewingAnomalyLiveController {
    private final ViewingAnomalyLiveService anomalies;
    public ViewingAnomalyLiveController(ViewingAnomalyLiveService anomalies){this.anomalies=anomalies;}
    @GetMapping
    public ResponseEntity<ApiResponse<ViewingAnomalyLiveService.Page>> list(@RequestParam(name="before",defaultValue="")String before,
            @RequestParam(name="limit",defaultValue="20")int limit){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(anomalies.list(before,limit)));
    }
    @GetMapping("/{kind}/{trip}/{listing}")
    public ResponseEntity<ApiResponse<ViewingAnomalyLiveService.Detail>> exact(@PathVariable("kind") BuyerKind kind,
            @PathVariable("trip")UUID trip,@PathVariable("listing")long listing){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(anomalies.read(kind,trip,listing)));
    }
}
