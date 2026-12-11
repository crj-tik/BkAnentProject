package com.bkanent.marketing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.marketing.campaign.CampaignDomainException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.BindRequest;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.CaseRightRequest;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.CaseRightReceipt;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.GrantRequest;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.PreReviewRightRequest;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.RightRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/marketing/publication/channels/{accountId}")
public class DepartmentPublicationAdminController {
    private final DepartmentPublicationAuthority authority;
    private final ObjectReader caseRightReader;

    public DepartmentPublicationAdminController(DepartmentPublicationAuthority authority, ObjectMapper mapper) {
        this.authority = authority;
        this.caseRightReader = mapper.readerFor(CaseRightRequest.class).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }

    @PutMapping("/department")
    public ApiResponse<Map<String, Long>> bind(@PathVariable(name = "accountId") long accountId,
                                                @RequestBody BindRequest request) {
        var binding = authority.bind(accountId, request);
        return ApiResponse.ok(Map.of("accountId", binding.accountId(), "departmentId", binding.departmentId(),
                "bindingVersion", binding.version()));
    }

    @PutMapping("/operators/{userId}")
    public ApiResponse<Void> assign(@PathVariable(name = "accountId") long accountId,
                                    @PathVariable(name = "userId") long userId, @RequestBody GrantRequest request) {
        authority.assign(accountId, userId, request);
        return ApiResponse.ok(null);
    }

    @PostMapping("/rights")
    public ApiResponse<Map<String, String>> approve(@PathVariable(name = "accountId") long accountId,
                                                     @RequestBody RightRequest request) {
        return ApiResponse.ok(Map.of("rightId", authority.approve(accountId, request)));
    }

    @PostMapping("/rights/pre-review")
    public ApiResponse<Map<String, String>> approvePreReview(@PathVariable(name = "accountId") long accountId,
                                                              @RequestBody PreReviewRightRequest request) {
        return ApiResponse.ok(Map.of("rightId", authority.approvePreReview(accountId, request)));
    }

    @PostMapping("/rights/trade-case-image")
    public ResponseEntity<ApiResponse<CaseRightReceipt>> approveTradeCaseImage(@PathVariable(name = "accountId") long accountId,
                                                                                @RequestBody byte[] raw) {
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(ApiResponse.ok(authority.approveCaseImage(accountId, caseRightReader.readValue(raw))));
        } catch (java.io.IOException malformed) {
            throw CampaignDomainException.invalid("invalid trade case image right request");
        }
    }

    @PostMapping("/rights/{rightId}/revoke")
    public ApiResponse<Void> revoke(@PathVariable(name = "accountId") long accountId,
                                    @PathVariable(name = "rightId") String rightId) {
        authority.revoke(accountId, rightId);
        return ApiResponse.ok(null);
    }
}
