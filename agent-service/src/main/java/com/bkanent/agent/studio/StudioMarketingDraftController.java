package com.bkanent.agent.studio;

import com.bkanent.common.model.ApiResponse;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
@RequestMapping("/agent/studio/v3/conversations/{cid}/works/{workId}/runs/{runId}/marketing-draft")
public final class StudioMarketingDraftController {
    private final StudioIdentity identity;
    private final StudioMarketingDraftService service;
    public StudioMarketingDraftController(StudioIdentity identity,StudioMarketingDraftService service){this.identity=identity;this.service=service;}
    @GetMapping
    public ApiResponse<Map<String,Object>> view(@PathVariable("cid") String cid,@PathVariable("workId") String work,@PathVariable("runId") String run,HttpServletResponse http){
        http.setHeader("Cache-Control","no-store");identity.requireVersionedEntry();String owner=identity.owner();
        var result=service.view(owner,cid,work,run);if(!owner.equals(identity.owner()))throw StudioException.missing();return ApiResponse.ok(result);
    }
    @GetMapping("/receipts/{requestId}")
    public ApiResponse<Map<String,Object>> receipt(@PathVariable("cid") String cid,@PathVariable("workId") String work,@PathVariable("runId") String run,
            @PathVariable("requestId") String request,HttpServletResponse http){
        http.setHeader("Cache-Control","no-store");identity.requireVersionedEntry();String owner=identity.owner();
        var result=service.receipt(owner,cid,work,run,request);if(!owner.equals(identity.owner()))throw StudioException.missing();return ApiResponse.ok(result);
    }
}
