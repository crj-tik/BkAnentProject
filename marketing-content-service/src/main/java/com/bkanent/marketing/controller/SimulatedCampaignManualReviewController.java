package com.bkanent.marketing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.marketing.campaign.CampaignManualReviewService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("!production")
@ConditionalOnProperty(prefix = "marketing.campaign", name = "manual-simulation-enabled", havingValue = "true")
@RequestMapping("/marketing/campaigns/simulation")
public class SimulatedCampaignManualReviewController {
    private final CampaignManualReviewService reviews;

    public SimulatedCampaignManualReviewController(CampaignManualReviewService reviews) {
        this.reviews = reviews;
    }

    @PostMapping("/attempts/{attemptId}/mark-not-published")
    public ApiResponse<CampaignManualReviewService.Correction> markNotPublished(
            @PathVariable(name = "attemptId") String attemptId, @RequestBody CampaignManualReviewService.ReviewRequest request) {
        return ApiResponse.ok(reviews.markNotPublished(attemptId, request));
    }

    @PostMapping("/corrections/{correctionId}/confirm-resend")
    public ApiResponse<CampaignManualReviewService.ResendReceipt> confirmResend(
            @PathVariable(name = "correctionId") String correctionId, @RequestBody CampaignManualReviewService.ResendRequest request) {
        return ApiResponse.ok(reviews.confirmSimulatedResend(correctionId, request));
    }
}
