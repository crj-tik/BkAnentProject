package com.bkanent.agent.studio;

import com.bkanent.common.model.ApiResponse;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;
import java.util.Map;
import java.util.function.Function;

@RestController
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
@RequestMapping("/agent/studio/v3/conversations/{cid}/works/{workId}/runs/{runId}/recommendations")
public final class StudioConversationRecommendationController {
    private final StudioIdentity identity;
    private final StudioConversationRecommendationService service;
    public StudioConversationRecommendationController(StudioIdentity identity,StudioConversationRecommendationService service){
        this.identity=identity;this.service=service;
    }
    private ApiResponse<Map<String,Object>> actual(HttpServletResponse http,Function<String,Map<String,Object>> action){
        http.setHeader("Cache-Control","no-store");identity.requireVersionedEntry();
        String owner=identity.owner();identity.require("agent.workflow.artifact.read");
        var result=action.apply(owner);
        if(!owner.equals(identity.owner()))throw StudioException.missing();
        return ApiResponse.ok(result);
    }
    @GetMapping
    public ApiResponse<Map<String,Object>> list(@PathVariable("cid") String cid,@PathVariable("workId") String work,@PathVariable("runId") String run,HttpServletResponse h){
        return actual(h,owner->service.list(owner,cid,work,run));
    }
    @GetMapping("/{seriesId}/{version}")
    public ApiResponse<Map<String,Object>> detail(@PathVariable("cid") String cid,@PathVariable("workId") String work,@PathVariable("runId") String run,
          @PathVariable("seriesId") String series,@PathVariable("version") long version,@RequestParam("revisionId") String revision,HttpServletResponse h){
        return actual(h,owner->service.detail(owner,cid,work,run,series,version,revision));
    }
    @GetMapping("/{seriesId}/{version}/candidates")
    public ApiResponse<Map<String,Object>> candidates(@PathVariable("cid") String cid,@PathVariable("workId") String work,@PathVariable("runId") String run,
          @PathVariable("seriesId") String series,@PathVariable("version") long version,@RequestParam("revisionId") String revision,
          @RequestParam(name="cursor",required=false) String cursor,HttpServletResponse h){
        return actual(h,owner->service.candidates(owner,cid,work,run,series,version,revision,cursor));
    }
    @PostMapping("/{seriesId}/{version}/comparison")
    public ApiResponse<Map<String,Object>> compare(@PathVariable("cid") String cid,@PathVariable("workId") String work,@PathVariable("runId") String run,
          @PathVariable("seriesId") String series,@PathVariable("version") long version,@RequestBody Map<String,Object> body,HttpServletResponse h){
        return actual(h,owner->service.compare(owner,cid,work,run,series,version,body));
    }
    @GetMapping("/receipts/{requestId}")
    public ApiResponse<Map<String,Object>> receipt(@PathVariable("cid") String cid,@PathVariable("workId") String work,@PathVariable("runId") String run,
          @PathVariable("requestId") String requestId,HttpServletResponse h){
        return actual(h,owner->service.receipt(owner,cid,work,run,requestId));
    }
}
