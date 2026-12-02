package com.bkanent.listing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.listing.model.ListingOwnerConfirmRequest;
import com.bkanent.listing.service.ListingOwnerBindingService;
import com.bkanent.listing.service.ListingOwnerBindingService.Receipt;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;

@RestController
@RequestMapping("/listings/{id}/owner")
public class ListingOwnerBindingController {
    private static final Set<String> UNBIND_QUERY = Set.of("requestId", "expectedVersion", "expectedDelistRecordId");
    private final ListingOwnerBindingService service;

    public ListingOwnerBindingController(ListingOwnerBindingService service) {
        this.service = service;
    }

    @PutMapping
    public ApiResponse<Receipt> confirmOwner(@PathVariable(name = "id") long id,
                                              @RequestBody ListingOwnerConfirmRequest request) {
        return ApiResponse.ok(service.bind(id, request));
    }

    @DeleteMapping
    public ApiResponse<Receipt> unbindOwner(@PathVariable(name = "id") long id,
                                           @RequestParam(name = "requestId", required = false) String requestId,
                                           @RequestParam(name = "expectedVersion", required = false) String version,
                                           @RequestParam(name = "expectedDelistRecordId", required = false) String cycle,
                                           @RequestBody(required = false) byte[] body, HttpServletRequest http) {
        if (body != null && body.length != 0) throw new RagException(RagErrorCode.INVALID_ARGUMENT, "body");
        http.getParameterMap().forEach((field, values) -> {
            if (!UNBIND_QUERY.contains(field) || values.length != 1) {
                throw new RagException(RagErrorCode.INVALID_ARGUMENT, "query");
            }
        });
        return ApiResponse.ok(service.unbind(id, requestId, decimal(version, "expectedVersion"),
                cycle == null ? null : decimal(cycle, "expectedDelistRecordId")));
    }

    private static long decimal(String value, String field) {
        if (value == null || !value.matches("[0-9]{1,19}")) throw new RagException(RagErrorCode.INVALID_ARGUMENT, field);
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException overflow) {
            throw new RagException(RagErrorCode.INVALID_ARGUMENT, field);
        }
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse<Void> malformedBody() {
        return ApiResponse.fail(RagErrorCode.INVALID_ARGUMENT.name(), RagErrorCode.INVALID_ARGUMENT.name());
    }
}
