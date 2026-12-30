package com.bkanent.agent.studio;
import com.bkanent.common.model.ApiResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import java.util.Map;

@RestController
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
@RequestMapping("/agent/studio/v1/works/{workId}/actual-viewing-selection")
public class StudioViewingHumanSelectionController {
    private final StudioIdentity identity;
    private final StudioViewingHumanGoalSource source;
    public StudioViewingHumanSelectionController(StudioIdentity identity,StudioViewingHumanGoalSource source){this.identity=identity;this.source=source;}
    @GetMapping public ApiResponse<Map<String,Object>> selection(@PathVariable("workId") String workId,HttpServletResponse response){
        response.setHeader(HttpHeaders.CACHE_CONTROL,"no-store");identity.requireVersionedEntry();String owner=identity.owner();
        var result=source.selection(owner,workId);if(!owner.equals(identity.owner()))throw StudioException.missing();return ApiResponse.ok(result);
    }
}
