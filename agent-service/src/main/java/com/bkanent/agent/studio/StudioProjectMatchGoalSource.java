package com.bkanent.agent.studio;

import com.bkanent.agent.service.SupervisorWorkflowQueryService;
import com.bkanent.common.authz.*;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** 只投影原 Customer 匹配动作的签收业务记录，不以通用 Work 完成、模型回答或候选数为替代。 */
@Service
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public final class StudioProjectMatchGoalSource implements StudioConversationEvents.GoalSource {
    private final StudioRepository db;private final StudioJson json;private final StudioCustomerReferenceAdapter source;private final SupervisorWorkflowQueryService queries;
    public StudioProjectMatchGoalSource(StudioRepository db,StudioJson json,StudioCustomerReferenceAdapter source,SupervisorWorkflowQueryService queries){
        this.db=db;this.json=json;this.source=source;this.queries=queries;
    }
    static void record(StudioRepository db,StudioJson json,String owner,String cid,String rid,Map<String,Object> receipt,Map<String,Object> rel){
        db.update("INSERT INTO studio_v3_customer_goal(owner_id,conversation_id,request_id,work_id,run_id,goal_kind,facts_json) VALUES(?,?,?,?,?,?,?)",
            owner,cid,rid,receipt.get("workId"),receipt.get("runId"),StudioProjectMatchInput.GOAL,json.write(Map.of("relation",rel.get("id"),
            "version",Long.parseLong(((String)rel.get("sourceRevision")).substring(7)),"scope",StudioCustomerReadGoalSource.versionToken(rel,json))));
    }
    /** 仅判断本次真实领域目标是否已登记；是否有权回读及业务结果仍由原方法核实。 */
    public boolean admitted(com.bkanent.agent.orchestration.ToolLoopState state){
        if(state==null||state.request==null||state.request.context()==null||!(state.request.context().get("workId") instanceof String work))return false;
        return db.queryForObject("SELECT COUNT(*) FROM studio_v3_customer_goal g JOIN studio_v3_work_link l ON l.owner_id=g.owner_id AND l.conversation_id=g.conversation_id AND l.work_id=g.work_id JOIN studio_work w ON w.owner_id=l.owner_id AND w.work_id=l.work_id WHERE g.owner_id=? AND g.work_id=? AND g.run_id=? AND w.session_id=? AND g.goal_kind='BUYER_PROJECT_MATCH'",Long.class,state.userId,work,state.runId,state.sessionId)==1L;
    }
    public List<StudioConversationEvents.Goal> read(String owner,StudioConversationEvents.Run run){
        var rows=db.queryForList("""
            SELECT g.facts_json,r.input_json FROM studio_v3_customer_goal g
            JOIN studio_v3_work_link l ON l.owner_id=g.owner_id AND l.conversation_id=g.conversation_id AND l.work_id=g.work_id
            JOIN studio_work w ON w.owner_id=l.owner_id AND w.work_id=l.work_id
            JOIN studio_run r ON r.owner_id=w.owner_id AND r.work_id=g.work_id AND r.run_id=g.run_id
            WHERE g.owner_id=? AND g.work_id=? AND g.run_id=? AND w.session_id=? AND g.goal_kind=?""",owner,run.workId(),run.runId(),run.sessionId(),StudioProjectMatchInput.GOAL);
        if(rows.size()!=1)return List.of();
        var row=rows.get(0);if(!"customer.listings.match".equals(json.read(json.text(row.get("input_json"))).get("action")))return List.of();
        var obj=json.read(json.text(row.get("facts_json")));String id=json.text(obj.get("relation"));long version=json.number(obj.get("version"));
        try{
            StudioProjectMatchInput.authorize(owner);
            var current=source.resolve(owner,"BUYER_PROJECT_RELATION",id,version);
            if(!Objects.equals(obj.get("scope"),StudioCustomerReadGoalSource.versionToken(current,json)))return List.of();
        }catch(StudioException e){if(e.status().value()==403||e.status().value()==404||"SOURCE_VERSION_CONFLICT".equals(e.code()))return List.of();throw e;}
        catch(AuthzException e){if(e.code()==AuthzErrorCode.PERMISSION_DENIED)return List.of();throw e;}
        var result=queries.findWorkflow(run.runId(),owner);if(result.isEmpty())return List.of();var original=result.get();
        if(!run.runId().equals(original.taskId())||!run.sessionId().equals(original.sessionId()))return List.of();
        var summary=json.object(original.orchestration().get("customerMatch"));
        String record=json.text(summary.get("recordId")),outcome=json.text(summary.get("outcome"));
        if(!record.matches("match-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")||!Set.of("MATCHED","NO_MATCH").contains(outcome))return List.of();
        // 原业务返回零条也是本次匹配完成；展示候选或读历史仍须由原 Customer API 按当前人逐条核权。
        String text="NO_MATCH".equals(outcome)?"已按该楼盘条件匹配，原记录未找到符合条件的房源。":"该楼盘的原匹配记录已生成。";
        return List.of(new StudioConversationEvents.Goal("customer.project.match",1,Set.of("BUYER_PROJECT_RELATION:"+id),
            List.of(new StudioConversationEvents.Outcome("BUYER_PROJECT_RELATION",id,version,"SUCCEEDED",text,
                new StudioConversationEvents.BusinessRef("CUSTOMER_MATCH_RECORD",record,null))),text));
    }
}
