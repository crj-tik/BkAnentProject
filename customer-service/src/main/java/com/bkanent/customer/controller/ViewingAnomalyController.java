package com.bkanent.customer.controller;

import com.bkanent.common.authz.ViewingHistoryReviewProof;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.service.ViewingAnomalyService;
import com.bkanent.customer.service.ViewingHistoryReviewService.BuyerKind;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile(ViewingHistoryReviewProof.PROFILE)
@ConditionalOnProperty(prefix="customer.viewing-history.rehearsal",name={"enabled","anomaly-read-enabled"},havingValue="true")
@RequestMapping(ViewingHistoryReviewProof.ANOMALIES)
public class ViewingAnomalyController {
    private final ViewingAnomalyService anomalies;
    public ViewingAnomalyController(ViewingAnomalyService anomalies) { this.anomalies=anomalies; }
    @GetMapping("/{kind}/{trip}/{listing}")
    public ResponseEntity<ApiResponse<ViewingAnomalyService.View>> exact(@PathVariable("kind") BuyerKind kind,
            @PathVariable("trip") UUID trip,@PathVariable("listing") long listing) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(anomalies.read(kind,trip,listing)));
    }
}
