package com.bkanent.customer.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.service.CustomerInquiryOwnerVerification;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty(prefix="customer.inquiry-verification-v1", name="enabled", havingValue="true")
@RequestMapping("/customers/inquiries/{inquiryId}/verification/v1")
public class CustomerInquiryVerificationV1Controller {
    private final CustomerInquiryOwnerVerification verification;
    public CustomerInquiryVerificationV1Controller(CustomerInquiryOwnerVerification verification) {
        this.verification=verification;
    }

    @GetMapping
    public ResponseEntity<ApiResponse<CustomerInquiryOwnerVerification.Eligibility>> eligibility(
            @PathVariable(name="inquiryId") long inquiryId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(verification.eligibility(inquiryId)));
    }

    @PostMapping
    public ResponseEntity<ApiResponse<CustomerInquiryOwnerVerification.Receipt>> confirm(
            @PathVariable(name="inquiryId") long inquiryId, @RequestBody CustomerInquiryOwnerVerification.Command command) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(verification.confirm(inquiryId,command)));
    }
}
