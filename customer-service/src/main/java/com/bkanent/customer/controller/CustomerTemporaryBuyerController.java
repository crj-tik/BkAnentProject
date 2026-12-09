package com.bkanent.customer.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.service.CustomerTemporaryBuyerService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/customers/temporary-buyers")
public class CustomerTemporaryBuyerController {
    private final CustomerTemporaryBuyerService buyers;

    public CustomerTemporaryBuyerController(CustomerTemporaryBuyerService buyers) { this.buyers = buyers; }

    @PostMapping
    public ResponseEntity<ApiResponse<CustomerTemporaryBuyerService.Evidence>> verify(
            @RequestBody CustomerTemporaryBuyerService.Verification input) {
        return result(buyers.verify(input));
    }

    @GetMapping("/{buyerRef}")
    public ResponseEntity<ApiResponse<CustomerTemporaryBuyerService.Evidence>> read(
            @PathVariable(name = "buyerRef") UUID buyerRef) {
        return result(buyers.read(buyerRef));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Void>> invalidInput() {
        // Do not format parser errors that may quote a supplied name or contact number.
        return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
                .body(ApiResponse.fail("INVALID_ARGUMENT", "INVALID_ARGUMENT"));
    }

    private static ResponseEntity<ApiResponse<CustomerTemporaryBuyerService.Evidence>> result(
            CustomerTemporaryBuyerService.Evidence evidence) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(evidence));
    }
}
