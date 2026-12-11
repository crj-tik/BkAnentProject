package com.bkanent.marketing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.marketing.campaign.CampaignDomainException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.BindRequest;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.CaseRightRequest;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.CaseBodyRightRequest;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.CaseFinalRequest;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.CaseFinalReceipt;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.CasePreparationRequest;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.CasePreparationReceipt;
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
    private final ObjectReader caseBodyReader;
    private final ObjectReader caseFinalReader;
    private final ObjectReader casePreparationReader;

    public DepartmentPublicationAdminController(DepartmentPublicationAuthority authority, ObjectMapper mapper) {
        this.authority = authority;
        this.caseRightReader = strictReader(mapper, CaseRightRequest.class);
        this.caseBodyReader = strictReader(mapper, CaseBodyRightRequest.class);
        this.caseFinalReader = strictReader(mapper, CaseFinalRequest.class);
        this.casePreparationReader = strictReader(mapper, CasePreparationRequest.class);
    }

    private static ObjectReader strictReader(ObjectMapper mapper, Class<?> type) {
        return mapper.readerFor(type).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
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

    @PostMapping("/rights/trade-case-body")
    public ResponseEntity<ApiResponse<CaseRightReceipt>> approveTradeCaseBody(@PathVariable(name = "accountId") long accountId,
                                                                               @RequestBody byte[] raw) {
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(ApiResponse.ok(authority.approveCaseBody(accountId, caseBodyReader.readValue(raw))));
        } catch (java.io.IOException malformed) {
            throw CampaignDomainException.invalid("invalid trade case body right request");
        }
    }

    @PostMapping("/rights/trade-case-body/{rightId}/revoke")
    public ResponseEntity<ApiResponse<Void>> revokeTradeCaseBody(@PathVariable(name = "accountId") long accountId,
                                                                 @PathVariable(name = "rightId") String rightId) {
        authority.revokeCaseBody(accountId, rightId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(null));
    }

    @PostMapping("/rights/trade-case-final")
    public ResponseEntity<ApiResponse<CaseFinalReceipt>> approveTradeCaseFinal(@PathVariable(name = "accountId") long accountId,
                                                                                @RequestBody byte[] raw) {
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(ApiResponse.ok(authority.approveCaseFinal(accountId, caseFinalReader.readValue(raw))));
        } catch (java.io.IOException malformed) {
            throw CampaignDomainException.invalid("invalid trade case final review request");
        }
    }

    @PostMapping("/trade-cases/preparation")
    public ResponseEntity<ApiResponse<CasePreparationReceipt>> prepareTradeCase(
            @PathVariable(name = "accountId") long accountId, @RequestBody byte[] raw) {
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(ApiResponse.ok(authority.prepareCasePublication(accountId, casePreparationReader.readValue(raw))));
        } catch (java.io.IOException malformed) {
            throw CampaignDomainException.invalid("invalid trade case preparation request");
        }
    }

    @PostMapping("/rights/{rightId}/revoke")
    public ApiResponse<Void> revoke(@PathVariable(name = "accountId") long accountId,
                                    @PathVariable(name = "rightId") String rightId) {
        authority.revoke(accountId, rightId);
        return ApiResponse.ok(null);
    }
}
