package com.bkanent.agent.studio;

import com.bkanent.common.model.ApiResponse;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
@RequestMapping("/agent/studio/v3/conversations/{id}/events")
public class StudioConversationEventController {
    private final StudioIdentity identity;private final StudioConversationEvents events;
    public StudioConversationEventController(StudioIdentity identity,StudioConversationEvents events){this.identity=identity;this.events=events;}
    @GetMapping public ApiResponse<Map<String,Object>> events(@PathVariable("id") String id,@RequestParam(name="cursor",required=false) String cursor,@RequestParam(name="limit",defaultValue="20") int limit){
        identity.requireVersionedEntry();String owner=identity.owner();var result=events.read(owner,id,cursor,limit);
        if(!owner.equals(identity.owner()))throw StudioConversationService.missing();return ApiResponse.ok(result);
    }
}
