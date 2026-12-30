package com.bkanent.agent.studio;

import com.bkanent.common.model.ApiResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;
import java.util.Map;
import java.util.function.Function;

@RestController
@RequestMapping("/agent/studio/v3/conversations")
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public class StudioConversationController {
    private final StudioIdentity identity;
    private final StudioConversationService conversations;
    public StudioConversationController(StudioIdentity identity,StudioConversationService conversations){this.identity=identity;this.conversations=conversations;}
    private ApiResponse<Map<String,Object>> guarded(Function<String,Map<String,Object>> action){
        identity.requireVersionedEntry();String owner=identity.owner();var value=action.apply(owner);
        // 返回前再次核对当前主体及显式角色，不让会话引用成为凭证。
        if(!owner.equals(identity.owner()))throw StudioConversationService.missing();return ApiResponse.ok(value);
    }
    @PostMapping public ApiResponse<Map<String,Object>> create(@RequestBody Map<String,Object> body){return guarded(o->conversations.create(o,body));}
    @GetMapping public ApiResponse<Map<String,Object>> list(@RequestParam(name="cursor",required=false) String cursor,@RequestParam(name="limit",defaultValue="20") int limit){return guarded(o->conversations.recent(o,cursor,limit));}
    @GetMapping("/{id}") public ApiResponse<Map<String,Object>> get(@PathVariable("id") String id){return guarded(o->conversations.get(o,id));}
    @GetMapping("/{id}/works") public ApiResponse<Map<String,Object>> works(@PathVariable("id") String id,@RequestParam(name="cursor",required=false) String cursor,@RequestParam(name="limit",defaultValue="20") int limit){return guarded(o->conversations.works(o,id,cursor,limit));}
    @GetMapping("/{id}/messages") public ApiResponse<Map<String,Object>> messages(@PathVariable("id") String id,@RequestParam(name="cursor",required=false) String cursor,@RequestParam(name="limit",defaultValue="20") int limit){return guarded(o->conversations.messages(o,id,cursor,limit));}
}
