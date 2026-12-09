package com.bkanent.customer.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.service.CustomerTemporaryBuyerLinkService;
import com.bkanent.customer.service.CustomerTemporaryBuyerLinkService.ArchiveReceipt;
import com.bkanent.customer.service.CustomerTemporaryBuyerLinkService.Command;
import com.bkanent.customer.service.CustomerTemporaryBuyerLinkService.Evidence;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/customers/temporary-buyers/{buyerRef}")
public class CustomerTemporaryBuyerLinkController {
    private final CustomerTemporaryBuyerLinkService links;

    public CustomerTemporaryBuyerLinkController(CustomerTemporaryBuyerLinkService links) { this.links = links; }

    @PostMapping("/formal-link")
    public ResponseEntity<ApiResponse<Evidence>> link(@PathVariable(name = "buyerRef") UUID ref,
                                                       @RequestBody Command input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(links.link(ref, input)));
    }

    @PostMapping("/identity-archive")
    public ResponseEntity<ApiResponse<ArchiveReceipt>> archive(@PathVariable(name = "buyerRef") UUID ref,
                                                               @RequestBody Command input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(links.archive(ref, input)));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Void>> invalidInput() {
        return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
                .body(ApiResponse.fail("INVALID_ARGUMENT", "INVALID_ARGUMENT"));
    }
}
