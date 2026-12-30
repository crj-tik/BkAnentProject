package com.bkanent.agent.studio;

import com.bkanent.agent.model.distributed.SupervisorTaskRequest;
import java.util.*;

/** V3 原项目工作不能借普通 V1 全客户运行态入口降级；原正式落档仍复用同客户原契约。 */
final class StudioProjectDemandBoundary {
    private static final String SCOPED="customer-project-match-only", RELATION="buyerProjectRelation";
    private StudioProjectDemandBoundary(){}
    private static List<Map<String,Object>> refs(StudioJson json,Map<String,Object> work){
        return json.objects(json.read(json.text(work.get("context_json"))).get("refs"));
    }
    static boolean marked(StudioJson json,Map<String,Object> work){
        return refs(json,work).stream().anyMatch(r->SCOPED.equals(r.get("sourceSystem")));
    }
    static void requireNoDowngrade(StudioJson json,Map<String,Object> work){
        if(marked(json,work))throw StudioException.conflict("MATCHING_REVISION_CONFLICT","楼盘匹配不得沿用整档需求修订；请为新一轮明确选择原楼盘和本次条件");
    }
    static void requireSelection(StudioJson json,Map<String,Object> work,Map<String,Object> selection,String profile){
        if(!marked(json,work))return;
        var refs=refs(json,work);
        var roles=refs.stream().filter(r->"customer".equals(r.get("type"))&&SCOPED.equals(r.get("sourceSystem"))).toList();
        var projects=refs.stream().filter(r->RELATION.equals(r.get("type"))&&"customer-role-reference".equals(r.get("sourceSystem"))).toList();
        if(refs.size()!=2||roles.size()!=1||projects.size()!=1)throw conflict();
        var role=roles.get(0);var project=projects.get(0);
        String version=json.text(selection.get("expectedVersion"));
        // 关系与原买方源档分开核对；不接受同一自然人、其他楼盘或全档版本替代关系。
        if(!profile.equals(role.get("id"))||!json.text(project.get("id")).equals(selection.get("relationId"))
                ||!version.matches("[1-9][0-9]{0,18}")||!("source:"+version).equals(project.get("sourceRevision"))
                ||!Objects.equals(role.get("sourceRevision"),project.get("sourceRevision"))
                ||!json.text(selection.get("bindingRef")).matches("[a-f0-9]{64}"))throw conflict();
    }
    static void requireOriginal(StudioJson json,Map<String,Object> work,String expectedRun,SupervisorTaskRequest original){
        if(!marked(json,work))return;
        if(original==null||original.context()==null||!expectedRun.equals(original.requestId())
                ||!json.text(work.get("work_id")).equals(original.context().get("workId"))
                ||!json.text(work.get("owner_id")).equals(original.userId())
                ||!json.text(work.get("session_id")).equals(original.sessionId())
                ||json.number(work.get("context_revision"))!=json.number(original.context().get("contextRevision")))throw conflict();
        var match=json.object(original.context().get("customerMatch"));
        var selection=json.object(match.get("projectRelation"));
        if(!selection.keySet().equals(Set.of("relationId","expectedVersion","bindingRef")))throw conflict();
        requireSelection(json,work,selection,json.text(original.context().get("customerId")));
        // 正式落档是已核对当前项目来源的全客户原业务动作；项目现权和角色仍由原 Customer 方法独立验。
    }
    private static StudioException conflict(){return StudioException.conflict("DEMAND_CLOSURE_CONFLICT","原楼盘关系、源档或版本已变化，请由原业务入口核对");}
}
