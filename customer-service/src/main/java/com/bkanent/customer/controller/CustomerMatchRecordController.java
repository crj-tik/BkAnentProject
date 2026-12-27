package com.bkanent.customer.controller;

import com.bkanent.common.authz.*;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.customer.a2a.CustomerMatchRecordService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

/** 原工作单次匹配的即时有权读回；不开放列表、历史跨人或持久授权。 */
@RestController
@RequestMapping("/customers/matching-records")
public class CustomerMatchRecordController {
    private final CustomerMatchRecordService records;
    public CustomerMatchRecordController(CustomerMatchRecordService records){this.records=records;}
    @GetMapping("/{runId}")
    public ResponseEntity<ApiResponse<JsonNode>> current(@PathVariable("runId") String runId,@RequestParam("sessionId") String sessionId){
        try{return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(records.readCurrent(runId,sessionId)));}
        catch(AuthzException failure){return failed(failure.code().httpStatus(),failure.code().name());}
        catch(RagException failure){return switch(failure.code()){
            case FORBIDDEN,ENDPOINT_POLICY_DENIED,NOT_FOUND -> failed(403,"PERMISSION_DENIED");
            case AUTHENTICATION_FAILED,AUTHENTICATION_EXPIRED -> failed(401,"AUTHENTICATION_REQUIRED");
            case SOURCE_VERSION_CONFLICT -> failed(409,"CONTEXT_CONFLICT");
            default -> failed(503,"DEPENDENCY_UNAVAILABLE");
        };}
        catch(RuntimeException unavailable){return failed(503,"DEPENDENCY_UNAVAILABLE");}
    }
    @GetMapping("/{runId}/history")
    public ResponseEntity<ApiResponse<JsonNode>> history(@PathVariable("runId") String runId,@RequestParam("sessionId") String sessionId,@RequestParam(value="recordId",required=false) String recordId){
        try{return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(records.readHistory(runId,sessionId,recordId)));}
        catch(AuthzException failure){return failed(failure.code().httpStatus(),failure.code().name());}
        catch(RagException failure){return switch(failure.code()){
            case FORBIDDEN,ENDPOINT_POLICY_DENIED,NOT_FOUND -> failed(403,"PERMISSION_DENIED");
            case AUTHENTICATION_FAILED,AUTHENTICATION_EXPIRED -> failed(401,"AUTHENTICATION_REQUIRED");
            case SOURCE_VERSION_CONFLICT -> failed(409,"CONTEXT_CONFLICT");
            default -> failed(503,"DEPENDENCY_UNAVAILABLE");
        };}
        catch(RuntimeException unavailable){return failed(503,"DEPENDENCY_UNAVAILABLE");}
    }
    private static ResponseEntity<ApiResponse<JsonNode>> failed(int status,String code){
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(ApiResponse.fail(code,code));
    }
}
