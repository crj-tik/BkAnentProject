package com.bkanent.customer.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.service.CustomerOwnViewingMonthService;
import com.bkanent.customer.service.CustomerOwnViewingMonthService.Summary;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class CustomerOwnViewingMonthController {
    private final CustomerOwnViewingMonthService service;

    public CustomerOwnViewingMonthController(CustomerOwnViewingMonthService service) {
        this.service = service;
    }

    @GetMapping("/customers/actual-viewing-summary/mine/current-month/v1")
    public ResponseEntity<ApiResponse<Summary>> current() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(service.current()));
    }
}
