package com.bkanent.business.sales;

import com.bkanent.common.authz.SalesReportScopeReceipt.Scope;
import com.bkanent.common.model.ApiResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import static com.bkanent.business.sales.SalesReportModel.*;

@RestController
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(prefix="platform-operations.sales",name="enabled",havingValue="true")
@RequestMapping("/platform-operations/analytics/sales-reports/v1")
public class SalesReportController {
    private final SalesReportService service;
    public SalesReportController(SalesReportService service){this.service=service;}
    @GetMapping("/months/{month}")
    public ResponseEntity<ApiResponse<Snapshot>> current(@PathVariable String month,@RequestParam Scope scope){
        return ok(service.current(month,scope));
    }
    @PostMapping("/months/{month}/refresh")
    public ResponseEntity<ApiResponse<Snapshot>> refresh(@PathVariable String month,@RequestParam Scope scope,@RequestBody Refresh body){
        return ok(service.refresh(month,scope,body));
    }
    @GetMapping("/months/{month}/versions")
    public ResponseEntity<ApiResponse<ReportPage>> versions(@PathVariable String month,@RequestParam Scope scope,
             @RequestParam(required=false)Long before,@RequestParam(defaultValue="25")int limit){
        return ok(service.versions(month,scope,before,limit));
    }
    @GetMapping("/months/{month}/versions/{version}")
    public ResponseEntity<ApiResponse<Snapshot>> version(@PathVariable String month,@PathVariable long version,@RequestParam Scope scope){
        return ok(service.version(month,scope,version));
    }
    @GetMapping("/rankings")
    public ResponseEntity<ApiResponse<RankPage>> rank(@RequestParam String month,@RequestParam(defaultValue="CONFIRMED_COMMISSION")Metric metric,
            @RequestParam(required=false)String before,@RequestParam(defaultValue="25")int limit){
        return ok(service.rank(month,metric,before,limit));
    }
    private static <T>ResponseEntity<ApiResponse<T>> ok(T value){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(value));}
}
