package com.bkanent.customer.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.service.ViewingRegistrationMonthPolicy.HistoryReviewRequired;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(assignableTypes = {CustomerActualViewingController.class, CustomerTemporaryActualViewingController.class})
public class ActualViewingMonthExceptionHandler {
    @ExceptionHandler(HistoryReviewRequired.class)
    public ResponseEntity<ApiResponse<Void>> reviewRequired() {
        return ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(CacheControl.noStore())
                .body(ApiResponse.fail(HistoryReviewRequired.CODE, "历史月份的实看需单独审核，本次未登记"));
    }
}
