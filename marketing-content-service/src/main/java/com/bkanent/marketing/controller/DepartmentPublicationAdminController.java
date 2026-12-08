package com.bkanent.marketing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.BindRequest;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.GrantRequest;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.PreReviewRightRequest;
import com.bkanent.marketing.campaign.DepartmentPublicationAuthority.RightRequest;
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

    public DepartmentPublicationAdminController(DepartmentPublicationAuthority authority) {
        this.authority = authority;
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

    @PostMapping("/rights/{rightId}/revoke")
    public ApiResponse<Void> revoke(@PathVariable(name = "accountId") long accountId,
                                    @PathVariable(name = "rightId") String rightId) {
        authority.revoke(accountId, rightId);
        return ApiResponse.ok(null);
    }
}
