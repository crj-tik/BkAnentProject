package com.bkanent.agent.studio;

import com.bkanent.common.model.ApiResponse;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.web.bind.annotation.*;
import java.util.Map;
import java.util.function.Function;

@RestController
@ConditionalOnExpression("${agent.studio.v3.enabled:false} and ${agent.studio.v3.marketing-generation-enabled:false}")
@RequestMapping("/agent/studio/v3/conversations/{cid}/works/{workId}/runs/{runId}/marketing-generation")
public final class StudioMarketingGenerationController {
    private final StudioIdentity identity;private final StudioMarketingGenerationExecution generation;
    public StudioMarketingGenerationController(StudioIdentity identity,StudioMarketingGenerationExecution generation){this.identity=identity;this.generation=generation;}
    private ApiResponse<Map<String,Object>> guarded(HttpServletResponse response,Function<String,Map<String,Object>> read){
        response.setHeader("Cache-Control","no-store");identity.requireVersionedEntry();String owner=identity.owner();
        var result=read.apply(owner);if(!owner.equals(identity.owner()))throw StudioException.missing();return ApiResponse.ok(result);
    }
    @GetMapping public ApiResponse<Map<String,Object>> list(@PathVariable("cid") String cid,@PathVariable("workId") String work,
            @PathVariable("runId") String run,HttpServletResponse http){return guarded(http,owner->generation.list(owner,cid,work,run));}
    @GetMapping("/{seriesId}/{version}") public ApiResponse<Map<String,Object>> detail(@PathVariable("cid") String cid,@PathVariable("workId") String work,
            @PathVariable("runId") String run,@PathVariable("seriesId") String series,@PathVariable("version") long version,
            @RequestParam("revisionId") String revision,HttpServletResponse http){return guarded(http,owner->generation.detail(owner,cid,work,run,series,version,revision));}
}
