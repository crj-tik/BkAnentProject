package com.bkanent.agent.studio;

import com.bkanent.common.model.ApiResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@RequestMapping("/agent/studio/v3/conversations/{id}")
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public class StudioConversationCommandController {
    private final StudioIdentity identity;
    private final StudioConversationIngress ingress;
    public StudioConversationCommandController(StudioIdentity identity,StudioConversationIngress ingress){this.identity=identity;this.ingress=ingress;}
    @PostMapping("/messages") public ApiResponse<Map<String,Object>> submit(@PathVariable("id") String id,@RequestBody Map<String,Object> body){
        identity.requireVersionedEntry();String owner=identity.owner();Runnable verify=()->{if(!owner.equals(identity.owner()))throw StudioConversationService.missing();identity.require("agent.chat.use");};
        verify.run();var result=ingress.submit(owner,id,body,verify);verify.run();return ApiResponse.ok(result);
    }
    @GetMapping("/receipts/{requestId}") public ApiResponse<Map<String,Object>> receipt(@PathVariable("id") String id,@PathVariable("requestId") String requestId){
        identity.requireVersionedEntry();String owner=identity.owner();var result=ingress.receipt(owner,id,requestId);if(!owner.equals(identity.owner()))throw StudioConversationService.missing();return ApiResponse.ok(result);
    }
}
