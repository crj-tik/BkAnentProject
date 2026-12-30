package com.bkanent.agent.studio;

import com.bkanent.common.model.ApiResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

/** 仅回读本工作冻结预约和原操作键。取消由真人在原工作台执行；没有新的代理写入口。 */
@RestController
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
@RequestMapping("/agent/studio/v1/works/{workId}/viewing-selection")
public class StudioViewingSelectionController {
    private final StudioIdentity identity;
    private final StudioViewingGoalSource source;
    public StudioViewingSelectionController(StudioIdentity identity,StudioViewingGoalSource source){this.identity=identity;this.source=source;}
    @GetMapping public ApiResponse<Map<String,Object>> read(@PathVariable("workId") String work,HttpServletResponse response){
        response.setHeader(HttpHeaders.CACHE_CONTROL,"no-store");
        identity.requireVersionedEntry();String owner=identity.owner();
        var result=source.selection(owner,work);if(!owner.equals(identity.owner()))throw StudioException.missing();
        return ApiResponse.ok(result);
    }
}
