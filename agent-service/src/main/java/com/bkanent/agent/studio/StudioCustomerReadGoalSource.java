package com.bkanent.agent.studio;

import com.bkanent.common.customer.StudioCustomerRef;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** 查询结果只证明指定买卖角色源或项目关系目前可读，不证明实名认证或匹配成功。 */
@Service
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public final class StudioCustomerReadGoalSource implements StudioConversationEvents.GoalSource {
    static final String GOAL="CUSTOMER_REFERENCE_READ";
    private final StudioRepository db; private final StudioJson json; private final StudioCustomerReferenceAdapter customer;
    public StudioCustomerReadGoalSource(StudioRepository db,StudioJson json,StudioCustomerReferenceAdapter customer){
        this.db=db;this.json=json;this.customer=customer;
    }
    // 模型给出的目标不是业务证据；把明显是变更、匹配或带否定的指令误分为核对时，不报只读成功。
    static boolean affirmativeRead(String text){
        return text!=null&&!text.isBlank()
            &&!text.matches("(?s).*(?:不要|不必|别再|转交给|帮我转交|帮我修改|帮我删除|帮我创建|申请签约|帮我匹配|推荐房源).*");
    }
    static boolean supports(List<Map<String,Object>> refs){return !refs.isEmpty()&&refs.stream().allMatch(f->"customer-role-reference".equals(f.get("sourceSystem"))
          &&StudioCustomerRef.supported((String)f.get("customerRefType")));}
    static String versionToken(Map<String,Object> ref,StudioJson json){return json.hash(List.of(
            json.text(ref.get("customerRefType")),json.text(ref.get("id")),json.text(ref.get("sourceRevision")),
            json.text(ref.get("demandVersion")),json.text(ref.get("currentBinding")),json.text(ref.get("matchSourceProfileId"))));}
    static void record(StudioRepository db,StudioJson json,String owner,String cid,String rid,Map<String,Object> receipt,List<Map<String,Object>> refs){
        if(!supports(refs))throw StudioException.invalid("请明确选择买方档、业主档或买方楼盘关系");
        var frozen=new ArrayList<Map<String,Object>>();
        for(var ref:refs){
            String type=json.text(ref.get("customerRefType")),id=json.text(ref.get("id")),revision=json.text(ref.get("sourceRevision"));
            String original=json.text(ref.get("readReceipt"));
            if(!id.matches("[1-9][0-9]{0,18}")||!revision.matches("source:[1-9][0-9]{0,18}")||!original.matches("[0-9a-f]{64}"))
                throw StudioException.unavailable("原客户服务未提供可核验回执");
            frozen.add(Map.of("type",type,"id",id,"version",Long.parseLong(revision.substring(7)),"receipt",original,"snapshot",versionToken(ref,json)));
        }
        db.update("INSERT INTO studio_v3_customer_goal(owner_id,conversation_id,request_id,work_id,run_id,goal_kind,facts_json) VALUES(?,?,?,?,?,?,?)",
            owner,cid,rid,receipt.get("workId"),receipt.get("runId"),GOAL,json.write(Map.of("targets",frozen)));
    }
    public boolean admitted(com.bkanent.agent.orchestration.ToolLoopState state){
        if(state==null||state.request==null||state.request.context()==null||!(state.request.context().get("workId") instanceof String w))return false;
        return db.queryForObject("SELECT COUNT(*) FROM studio_v3_customer_goal WHERE owner_id=? AND work_id=? AND run_id=? AND goal_kind=?",Long.class,state.userId,w,state.runId,GOAL)==1L;
    }
    public List<StudioConversationEvents.Goal> read(String owner,StudioConversationEvents.Run run){
        var rows=db.queryForList("""
            SELECT g.facts_json FROM studio_v3_customer_goal g
            JOIN studio_v3_work_link l ON l.owner_id=g.owner_id AND l.conversation_id=g.conversation_id AND l.work_id=g.work_id
            JOIN studio_work w ON w.owner_id=l.owner_id AND w.work_id=l.work_id
            WHERE g.owner_id=? AND g.work_id=? AND g.run_id=? AND w.session_id=? AND g.goal_kind=?""",
            owner,run.workId(),run.runId(),run.sessionId(),GOAL);
        if(rows.isEmpty())return List.of();var expected=new HashSet<String>();var out=new ArrayList<StudioConversationEvents.Outcome>();
        for(var obj:json.objects(json.read(json.text(rows.get(0).get("facts_json"))).get("targets"))){
            String type=json.text(obj.get("type")),id=json.text(obj.get("id"));long version=json.number(obj.get("version"));
            Map<String,Object> live;
            try{live=customer.resolve(owner,type,id,version);}catch(StudioException e){if(e.status().value()==403||e.status().value()==404||"SOURCE_VERSION_CONFLICT".equals(e.code()))return List.of();throw e;}
            if(!Objects.equals(obj.get("snapshot"),versionToken(live,json)))return List.of();
            expected.add(type+":"+id);
            String name=switch(type){case "BUYER"->"买方源档";case "OWNER"->"业主源档";case "BUYER_PROJECT_RELATION"->"买方楼盘关系";default->throw StudioException.unavailable("客户引用类型不一致");};
            out.add(new StudioConversationEvents.Outcome(type,id,version,"SUCCEEDED","已核实当前"+name+"及版本。",new StudioConversationEvents.BusinessRef("CUSTOMER_READ_RECEIPT",json.text(obj.get("receipt")),null)));
        }
        return List.of(new StudioConversationEvents.Goal("customer.source.read",1,Set.copyOf(expected),List.copyOf(out),"已从客户域核实所选资料。"));
    }
}
