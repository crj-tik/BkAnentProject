package com.bkanent.customer.controller;

import com.bkanent.common.authz.ViewingHistoryReviewProof;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.service.CustomerOwnViewingMonthService;
import com.bkanent.customer.service.ViewingHistoryReviewService;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile(ViewingHistoryReviewProof.PROFILE)
@ConditionalOnProperty(prefix="customer.viewing-history.rehearsal",name="enabled",havingValue="true")
@RequestMapping(ViewingHistoryReviewProof.BASE)
public class ViewingHistoryReviewController {
    private final ViewingHistoryReviewService service;
    private final CustomerOwnViewingMonthService months;
    public ViewingHistoryReviewController(ViewingHistoryReviewService service,CustomerOwnViewingMonthService months){this.service=service;this.months=months;}
    @PostMapping
    ResponseEntity<ApiResponse<ViewingHistoryReviewService.View>> submit(@RequestBody ViewingHistoryReviewService.Submit request){return ok(service.submit(null,request));}
    @PostMapping("/{id}/resubmit")
    ResponseEntity<ApiResponse<ViewingHistoryReviewService.View>> resubmit(@PathVariable("id") UUID id,@RequestBody ViewingHistoryReviewService.Submit request){return ok(service.submit(id,request));}
    @PostMapping("/{id}/decision")
    ResponseEntity<ApiResponse<ViewingHistoryReviewService.View>> decide(@PathVariable("id") UUID id,@RequestBody ViewingHistoryReviewService.Decision request){return ok(service.decide(id,request));}
    @GetMapping("/{id}")
    ResponseEntity<ApiResponse<ViewingHistoryReviewService.View>> own(@PathVariable("id") UUID id){return ok(service.readOwn(id));}
    @GetMapping("/mine/months/{month}")
    ResponseEntity<ApiResponse<CustomerOwnViewingMonthService.Summary>> month(@PathVariable("month") String month){return ok(months.originalMonth(month));}
    @GetMapping("/mine/months/{month}/versions/{version}")
    ResponseEntity<ApiResponse<CustomerOwnViewingMonthService.ReportVersion>> version(@PathVariable("month") String month,
            @PathVariable("version") String version){return ok(months.monthReport(month,version));}
    private static <T> ResponseEntity<ApiResponse<T>> ok(T body){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(body));}
}
