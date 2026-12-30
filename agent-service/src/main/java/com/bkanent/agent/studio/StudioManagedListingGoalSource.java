package com.bkanent.agent.studio;

import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** 只发布“查看已选房源当前状态”这个明确目标的实有回执。查看不是上架，也不代表审批成功。 */
@Service
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public final class StudioManagedListingGoalSource implements StudioConversationEvents.GoalSource {
    private final StudioRepository db;private final StudioJson json;private final StudioManagedListingAdapter listing;
    public StudioManagedListingGoalSource(StudioRepository db,StudioJson json,StudioManagedListingAdapter listing){
        this.db=db;this.json=json;this.listing=listing;
    }
    static void record(StudioRepository db,StudioJson json,String owner,String cid,String rid,Map<String,Object> receipt,List<Map<String,Object>> refs){
        var scope=new TreeMap<String,Map<String,Object>>();
        for(var ref:refs){
            // 非管理真源或表达的是其他业务对象时，本读取适配不能代替该目标的事实。
            if(!"managedListing".equals(ref.get("type"))||!"listing-management".equals(ref.get("sourceSystem")))return;
            String id=json.text(ref.get("id")),revision=json.text(ref.get("sourceRevision")),original=json.text(ref.get("readReceipt")),state=json.text(ref.get("managedStatus"));
            if(!id.matches("[1-9][0-9]{0,18}")||!revision.matches("row:[0-9]{1,19}")||!original.matches("[a-f0-9]{64}")||!state.matches("[A-Z][A-Z0-9_]{0,63}"))
                throw StudioException.unavailable("未取得房源管理真源回执");
            if(scope.put(id,Map.of("v",Long.parseLong(revision.substring(4)),"state",state,"receipt",original))!=null)throw StudioException.invalid("读取目标重复");
        }
        // 只记已核验的状态、管理行版本和回执摘要，不保存地址、原凭证、业主或私有原件。
        db.update("INSERT INTO studio_v3_listing_read_goal(owner_id,conversation_id,request_id,work_id,run_id,facts_json) VALUES (?,?,?,?,?,?)",
            owner,cid,rid,receipt.get("workId"),receipt.get("runId"),json.write(scope));
    }
    /** 仅判断本次真实领域目标是否已登记；是否有权回读及业务结果仍由原方法核实。 */
    public boolean admitted(com.bkanent.agent.orchestration.ToolLoopState state){
        if(state==null||state.request==null||state.request.context()==null||!(state.request.context().get("workId") instanceof String work))return false;
        return db.queryForObject("SELECT COUNT(*) FROM studio_v3_listing_read_goal g JOIN studio_v3_work_link l ON l.owner_id=g.owner_id AND l.conversation_id=g.conversation_id AND l.work_id=g.work_id JOIN studio_work w ON w.owner_id=l.owner_id AND w.work_id=l.work_id WHERE g.owner_id=? AND g.work_id=? AND g.run_id=? AND w.session_id=?",Long.class,state.userId,work,state.runId,state.sessionId)==1L;
    }
    public List<StudioConversationEvents.Goal> read(String owner,StudioConversationEvents.Run run){
        var rows=db.queryForList("""
              SELECT g.facts_json FROM studio_v3_listing_read_goal g
              JOIN studio_v3_work_link l ON l.owner_id=g.owner_id AND l.conversation_id=g.conversation_id AND l.work_id=g.work_id
              JOIN studio_work w ON w.owner_id=l.owner_id AND w.work_id=l.work_id
              WHERE g.owner_id=? AND g.work_id=? AND g.run_id=? AND w.session_id=?""",owner,run.workId(),run.runId(),run.sessionId());
        if(rows.isEmpty())return List.of();
        var facts=json.read(json.text(rows.get(0).get("facts_json")));var expected=new HashSet<String>();var results=new ArrayList<StudioConversationEvents.Outcome>();
        for(var item:facts.entrySet()){
            String id=item.getKey();var frozen=json.object(item.getValue());long version=json.number(frozen.get("v"));Map<String,Object> live;
            try{live=listing.resolve(owner,"LISTING",id,version);}
            catch(StudioException denied){if(denied.status().value()==404||denied.status().value()==403||"SOURCE_VERSION_CONFLICT".equals(denied.code()))return List.of();throw denied;}
            catch(com.bkanent.common.authz.AuthzException denied){if(denied.code()==com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED)return List.of();throw denied;}
            if(!Objects.equals(live.get("sourceRevision"),"row:"+version)||!Objects.equals(live.get("managedStatus"),frozen.get("state")))return List.of();
            expected.add("LISTING:"+id);String state=json.text(frozen.get("state"));
            String label=switch(state){case "ON_SALE"->"在售";case "PENDING_REVIEW"->"待审核";case "SOLD"->"已售";case "OFFLINE"->"已下架";default->state;};
            results.add(new StudioConversationEvents.Outcome("LISTING",id,version,"SUCCEEDED","原房源状态："+label,new StudioConversationEvents.BusinessRef("LISTING_READ_RECEIPT",json.text(frozen.get("receipt")),null)));
        }
        return List.of(new StudioConversationEvents.Goal("listing.management.status",1,Set.copyOf(expected),List.copyOf(results),"已核实所选房源的管理状态。"));
    }
}
