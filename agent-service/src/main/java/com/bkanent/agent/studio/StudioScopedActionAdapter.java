package com.bkanent.agent.studio;

import com.bkanent.common.authz.StudioScopedAction.*;
import java.util.List;
import java.util.Map;

/** 每个实现只能承接自己的冻结业务；准备参数来自原明确选择，执行和回读均使用真正领域。 */
public interface StudioScopedActionAdapter {
    record Prepared(Action action,String targetType,String targetId,long version,Map<String,Object> payload,String payloadHash){
        public Prepared{if(action==null||targetType==null||!targetType.matches("[A-Z][A-Z0-9_]{0,63}")
            ||targetId==null||!targetId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")||version<0||payload==null||payloadHash==null||!payloadHash.matches("[0-9a-f]{64}"))throw StudioException.invalid("业务目标不完整");payload=Map.copyOf(payload);}
    }
    record Anchor(String owner,String conversation,String work,String run,String session,String key,Prepared prepared){}
    boolean acceptsGoal(String goal);
    Prepared prepare(String owner,String goal,String instruction,List<Map<String,Object>> explicit,List<Map<String,Object>> resolved);
    StudioConversationEvents.Outcome invoke(Anchor anchor,Command command,Delegation delegation);
    /** 回读必须重新核实当前权限和原单事实，不能用先前授权缓存。 */
    StudioConversationEvents.Outcome read(Anchor anchor,StudioConversationEvents.Outcome stored);
}
