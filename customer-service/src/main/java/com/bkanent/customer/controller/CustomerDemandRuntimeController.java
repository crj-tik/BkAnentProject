package com.bkanent.customer.controller;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.a2a.CustomerDemandRuntimeService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 原当前会话运行态恢复，沿用真实买方匹配权限，不是历史或共享档案查询。 */
@RestController
@RequestMapping("/customers/matching-runtime")
public class CustomerDemandRuntimeController {
    private final CustomerDemandRuntimeService runtime;
    public CustomerDemandRuntimeController(CustomerDemandRuntimeService runtime){this.runtime=runtime;}
    @GetMapping("/{runId}")
    public ResponseEntity<ApiResponse<JsonNode>> current(@PathVariable("runId") String runId,@RequestParam("sessionId") String sessionId){
        try{return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(runtime.readCurrent(runId,sessionId)));}
        catch(AuthzException failure){return failed(failure.code().httpStatus(),failure.code().name());}
        catch(RuntimeException unavailable){return failed(503,"DEPENDENCY_UNAVAILABLE");}
    }
    @GetMapping("/{runId}/closure-preview")
    public ResponseEntity<ApiResponse<JsonNode>> closurePreview(@PathVariable("runId") String runId,@RequestParam("sessionId") String sessionId){
        try{return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(runtime.closurePreview(runId,sessionId)));}
        catch(AuthzException failure){return failed(failure.code().httpStatus(),failure.code().name());}
        catch(RuntimeException unavailable){return failed(503,"DEPENDENCY_UNAVAILABLE");}
    }
    private static ResponseEntity<ApiResponse<JsonNode>> failed(int status,String code){
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(ApiResponse.fail(code,code));
    }
}
