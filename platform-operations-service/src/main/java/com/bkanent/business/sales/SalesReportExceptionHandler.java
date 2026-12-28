package com.bkanent.business.sales;

import com.bkanent.common.model.ApiResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestControllerAdvice(assignableTypes=SalesReportController.class)
public class SalesReportExceptionHandler {
    @ExceptionHandler(SalesReportService.NotFound.class)
    public ResponseEntity<ApiResponse<Void>> missing(){return response(HttpStatus.NOT_FOUND,"SALES_REPORT_NOT_FOUND");}
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResponse<Void>> invalid(){return response(HttpStatus.BAD_REQUEST,"INVALID_SALES_REPORT_ARGUMENT");}
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<ApiResponse<Void>> unavailable(){return response(HttpStatus.SERVICE_UNAVAILABLE,"SALES_REPORT_SOURCE_UNAVAILABLE");}
    private static ResponseEntity<ApiResponse<Void>> response(HttpStatus status,String code){
        return ResponseEntity.status(status).body(ApiResponse.fail(code,code));
    }
}
