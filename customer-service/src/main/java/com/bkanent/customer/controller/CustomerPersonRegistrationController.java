package com.bkanent.customer.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.model.CustomerRegistrationRequest;
import com.bkanent.customer.service.CustomerPersonRegistrationService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/customers/registrations")
public class CustomerPersonRegistrationController {
    private final CustomerPersonRegistrationService registrations;
    public CustomerPersonRegistrationController(CustomerPersonRegistrationService registrations){this.registrations=registrations;}

    @PostMapping
    public ResponseEntity<ApiResponse<CustomerPersonRegistrationService.Receipt>> register(@RequestBody CustomerRegistrationRequest input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(registrations.register(input)));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Void>> invalidInput() {
        return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(ApiResponse.fail("INVALID_ARGUMENT","INVALID_ARGUMENT"));
    }
}
