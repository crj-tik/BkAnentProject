package com.bkanent.customer.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.service.CustomerActualViewingService.AnomalyPrecheck;
import com.bkanent.customer.service.CustomerTemporaryActualViewingService;
import com.bkanent.customer.service.CustomerTemporaryActualViewingService.Command;
import com.bkanent.customer.service.CustomerTemporaryActualViewingService.Trip;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/customers/temporary-buyers/{buyerRef}/actual-viewings")
public class CustomerTemporaryActualViewingController {
    private final CustomerTemporaryActualViewingService viewings;

    public CustomerTemporaryActualViewingController(CustomerTemporaryActualViewingService viewings) {
        this.viewings = viewings;
    }

    @PostMapping
    public ResponseEntity<ApiResponse<Trip>> record(@PathVariable(name = "buyerRef") UUID buyer,
                                                    @RequestBody Command command) {
        return response(viewings.record(buyer, command));
    }

    // 精确时间走请求体；仅核实异常说明，不写实看或待办。
    @PostMapping("/anomaly-precheck")
    public ResponseEntity<ApiResponse<AnomalyPrecheck>> precheck(@PathVariable(name = "buyerRef") UUID buyer,
            @RequestBody CustomerTemporaryActualViewingService.PrecheckRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(viewings.precheck(buyer, request)));
    }

    @GetMapping("/{tripId}")
    public ResponseEntity<ApiResponse<Trip>> read(@PathVariable(name = "buyerRef") UUID buyer,
                                                  @PathVariable(name = "tripId") UUID trip) {
        return response(viewings.read(buyer, trip));
    }

    private static ResponseEntity<ApiResponse<Trip>> response(Trip result) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(result));
    }
}
