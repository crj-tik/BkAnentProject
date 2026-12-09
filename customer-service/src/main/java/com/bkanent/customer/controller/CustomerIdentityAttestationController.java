package com.bkanent.customer.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.service.CustomerIdentityAttestationService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/customers/{id}/identity-attestation")
public class CustomerIdentityAttestationController {
    private final CustomerIdentityAttestationService identities;

    public CustomerIdentityAttestationController(CustomerIdentityAttestationService identities) { this.identities = identities; }

    @PostMapping
    public ResponseEntity<ApiResponse<CustomerIdentityAttestationService.Evidence>> attest(@PathVariable(name = "id") long id,
            @RequestBody CustomerIdentityAttestationService.Check check) {
        return result(identities.attest(id, check));
    }

    @GetMapping
    public ResponseEntity<ApiResponse<CustomerIdentityAttestationService.Evidence>> read(@PathVariable(name = "id") long id) {
        return result(identities.read(id));
    }

    private static ResponseEntity<ApiResponse<CustomerIdentityAttestationService.Evidence>> result(
            CustomerIdentityAttestationService.Evidence evidence) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(evidence));
    }
}
