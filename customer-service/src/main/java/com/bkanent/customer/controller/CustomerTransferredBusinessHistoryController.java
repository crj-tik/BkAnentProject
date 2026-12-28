package com.bkanent.customer.controller;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.ApiResponse;
import com.bkanent.common.rag.RagException;
import com.bkanent.customer.a2a.CustomerMatchRecordService;
import com.bkanent.customer.service.CustomerTransferredDemandHistoryService;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.function.Supplier;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 新负责人在自己的当前上下文读取已正式全域交接的原档业务事实。 */
@RestController
@RequestMapping("/customers")
public class CustomerTransferredBusinessHistoryController {
    private final CustomerTransferredDemandHistoryService demands;
    private final CustomerMatchRecordService matches;
    public CustomerTransferredBusinessHistoryController(CustomerTransferredDemandHistoryService demands,CustomerMatchRecordService matches){
        this.demands=demands;this.matches=matches;
    }
    @GetMapping("/{sourceProfileId}/transferred-business-history/demands")
    public ResponseEntity<ApiResponse<JsonNode>> demands(@PathVariable("sourceProfileId") long source,
            @RequestParam(value="beforeVersion",required=false) String before,@RequestParam(value="limit",defaultValue="20") int limit){
        return response(()->demands.read(source,before,limit));
    }
    @GetMapping("/{sourceProfileId}/transferred-business-history/matches")
    public ResponseEntity<ApiResponse<JsonNode>> matches(@PathVariable("sourceProfileId") long source,
            @RequestParam(value="cursor",required=false) String cursor,@RequestParam(value="limit",defaultValue="10") int limit){
        return response(()->matches.readTransferredMatches(source,cursor,limit));
    }
    @GetMapping("/buyer-project-relations/{relationId}/business-history")
    public ResponseEntity<ApiResponse<JsonNode>> project(@PathVariable("relationId") long relation,
            @RequestParam(value="cursor",required=false) String cursor,@RequestParam(value="limit",defaultValue="10") int limit){
        return response(()->matches.readProjectHistory(relation,cursor,limit));
    }
    private static ResponseEntity<ApiResponse<JsonNode>> response(Supplier<JsonNode> read){
        try{return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(read.get()));}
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
