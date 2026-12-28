package com.bkanent.businessreview.web;

import com.bkanent.businessreview.domain.ReviewDomain.*;
import com.bkanent.businessreview.service.ReviewApplicationService;
import com.bkanent.businessreview.service.ReviewApplicationService.CursorPage;
import com.bkanent.common.model.ApiResponse;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;

@RestController
@RequestMapping("/platform-operations/reviews")
public class ReviewController {
    private final ReviewApplicationService service;
    public ReviewController(ReviewApplicationService service) { this.service = service; }

    @PostMapping
    public ApiResponse<ReviewMatter> create(@RequestBody CreateReviewRequest request) {
        return ApiResponse.ok(service.create(request.storeId(),request.month(),request.reportId(),request.reportVersion(),request.requestId()));
    }

    @GetMapping
    public ApiResponse<CursorPage<ReviewMatter>> list(@RequestParam(name = "storeId", required=false) Long storeId,
                                                       @RequestParam(name = "cursor", required = false) String cursor,
                                                       @RequestParam(name = "limit", defaultValue = "20") int limit) {
        return ApiResponse.ok(service.list(storeId, cursor, limit));
    }

    @GetMapping("/assignees")
    public ApiResponse<ReviewApplicationService.Assignees> assignees(){return ApiResponse.ok(service.assignees());}

    @GetMapping("/actions/mine")
    public ApiResponse<CursorPage<ReviewAction>> ownActions(@RequestParam(name="cursor",required=false)String cursor,
                                                         @RequestParam(name="limit",defaultValue="20")int limit) {
        return ApiResponse.ok(service.ownActions(cursor,limit));
    }

    @GetMapping("/{reviewId}")
    public ApiResponse<ReviewMatter> get(@PathVariable(name = "reviewId") String reviewId) {
        return ApiResponse.ok(service.get(reviewId));
    }

    @PostMapping("/{reviewId}/refresh")
    public ApiResponse<ReviewMatter> refresh(@PathVariable(name="reviewId")String reviewId,@RequestBody RefreshReviewRequest request){
        return ApiResponse.ok(service.refresh(reviewId,request.expectedMatterVersion(),request.reportId(),request.reportVersion(),request.requestId()));
    }
    @GetMapping("/{reviewId}/diagnoses")
    public ApiResponse<List<DiagnosisHistory>> diagnoses(@PathVariable(name="reviewId")String reviewId){
        return ApiResponse.ok(service.diagnoses(reviewId));
    }

    @GetMapping("/{reviewId}/diagnosis-version")
    public ApiResponse<ReviewApplicationService.DiagnosisVersion> diagnosisVersion(@PathVariable(name = "reviewId") String reviewId) {
        return ApiResponse.ok(service.diagnosisVersion(reviewId));
    }

    @GetMapping("/{reviewId}/plans")
    public ApiResponse<List<ReviewPlan>> plans(@PathVariable(name = "reviewId") String reviewId) {
        return ApiResponse.ok(service.listPlans(reviewId));
    }

    @PostMapping("/{reviewId}/plans")
    public ApiResponse<ReviewPlan> writePlan(@PathVariable(name = "reviewId") String reviewId,
                                             @RequestBody WritePlanRequest request) {
        return ApiResponse.ok(service.writePlan(reviewId, request.expectedMatterVersion(),
                request.expectedDiagnosisRevision(),request.requestId(),request.actions()));
    }

    @PostMapping("/{reviewId}/plans/confirm")
    public ApiResponse<ConfirmationReceipt> confirm(@PathVariable(name = "reviewId") String reviewId,
                                                    @RequestBody ConfirmPlanRequest request) {
        return ApiResponse.ok(service.confirm(reviewId, request.expectedPlanVersion(),
                request.requestId(), request.parameterHash()));
    }

    @GetMapping("/{reviewId}/actions")
    public ApiResponse<List<ReviewAction>> actions(@PathVariable(name = "reviewId") String reviewId) {
        return ApiResponse.ok(service.listActions(reviewId));
    }

    @PostMapping("/{reviewId}/actions/{actionId}/feedback")
    public ApiResponse<ReviewAction> feedback(@PathVariable(name = "reviewId") String reviewId, @PathVariable(name = "actionId") String actionId,
                                              @RequestBody ActionFeedbackRequest request) {
        return ApiResponse.ok(service.feedback(reviewId, actionId, request.status(),
                request.evidenceLevel(), request.note(), request.expectedActionVersion(), request.requestId()));
    }

    @GetMapping("/{reviewId}/observations")
    public ApiResponse<ReviewObservation> observations(@PathVariable(name = "reviewId") String reviewId) {
        return ApiResponse.ok(service.observe(reviewId));
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CreateReviewRequest(Long storeId,String month,String reportId,long reportVersion,String requestId) { }
    public record RefreshReviewRequest(long expectedMatterVersion,String reportId,long reportVersion,String requestId) {}
    public record WritePlanRequest(long expectedMatterVersion, int expectedDiagnosisRevision,
                                   String requestId,List<PlanAction> actions) { }
    public record ConfirmPlanRequest(int expectedPlanVersion, String requestId, String parameterHash) { }
    public record ActionFeedbackRequest(String requestId, long expectedActionVersion, ActionStatus status,
                                       EvidenceLevel evidenceLevel, String note) { }
}
