package com.bkanent.customer.controller;

import com.bkanent.common.authz.ViewingHistoryReviewProof;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.service.CustomerOwnViewingMonthService;
import com.bkanent.customer.service.ViewingHistoryReviewService;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnExpression("${customer.viewing-history.enabled:false} || ${customer.viewing-history.rehearsal.enabled:false}")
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
    @GetMapping("/mine")
    ResponseEntity<ApiResponse<ViewingHistoryReviewService.CasePage>> mine(
            @RequestParam(name="before",defaultValue="") String before,@RequestParam(name="limit",defaultValue="25") int limit){
        return ok(service.mine(before,limit));
    }
    @GetMapping("/review")
    ResponseEntity<ApiResponse<ViewingHistoryReviewService.CasePage>> review(
            @RequestParam(name="before",defaultValue="") String before,@RequestParam(name="limit",defaultValue="25") int limit){
        return ok(service.reviewQueue(before,limit));
    }
    @PostMapping("/{id}/problem-notes")
    ResponseEntity<ApiResponse<com.bkanent.customer.service.ViewingLifecycleService.HistoricalProblem>> problemNote(
            @PathVariable("id") UUID id,@RequestBody ViewingHistoryReviewService.HistoricalNote request){return ok(service.problemNote(id,request));}
    @GetMapping("/{id}/material")
    ResponseEntity<ApiResponse<ViewingHistoryReviewService.Detail>> material(@PathVariable("id") UUID id,
            @RequestParam(name="revision",required=false) Long revision){return ok(service.detail(id,revision,false));}
    @GetMapping("/{id}/review-material")
    ResponseEntity<ApiResponse<ViewingHistoryReviewService.Detail>> reviewMaterial(@PathVariable("id") UUID id,
            @RequestParam(name="revision",required=false) Long revision){return ok(service.detail(id,revision,true));}
    @GetMapping("/mine/months/{month}/versions")
    ResponseEntity<ApiResponse<CustomerOwnViewingMonthService.ReportPage>> versions(@PathVariable("month") String month,
            @RequestParam(name="before",defaultValue="") String before,@RequestParam(name="limit",defaultValue="25") int limit){
        return ok(months.monthVersions(month,before,limit));
    }
    @GetMapping("/mine/months/{month}")
    ResponseEntity<ApiResponse<CustomerOwnViewingMonthService.Summary>> month(@PathVariable("month") String month){return ok(months.originalMonth(month));}
    @GetMapping("/mine/months/{month}/versions/{version}")
    ResponseEntity<ApiResponse<CustomerOwnViewingMonthService.ReportVersion>> version(@PathVariable("month") String month,
            @PathVariable("version") String version){return ok(months.monthReport(month,version));}
    private static <T> ResponseEntity<ApiResponse<T>> ok(T body){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(body));}
}
