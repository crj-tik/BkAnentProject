package com.bkanent.agent.studio;

import com.bkanent.agent.orchestration.ToolLoopState;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.*;

/**
 * V3 只表示执行范围须收紧，不授予任何领域操作。版本由已提交的原 /messages 账识别，
 * 不信任模型、请求前缀、客户端 context 或仅迁入新版会话的旧工作。
 */
@Component
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public final class StudioV3RunScope {
    private static final String KIND="V3_RUN_SCOPE", PREFIX="v3.internal.scope:";
    private static final Set<String> NEW_INTENTS=Set.of("NEW_WORK","NEW_RUN","CONTINUE_WORK");
    private static final int LEGACY_CANDIDATE_LIMIT=128;
    private final StudioRepository db;
    private final StudioJson json;
    public StudioV3RunScope(StudioRepository db,StudioJson json){this.db=db;this.json=json;}

    /** 仅原 /messages 更新正式回执后的同一事务调用；补充原 WAIT 不产生新运行，绝不升级旧 V2。 */
    public static void record(StudioRepository db,StudioJson json,String owner,String cid,String requestId,Map<String,Object> receipt){
        if(!NEW_INTENTS.contains(json.text(receipt.get("intent"))))return;
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw unavailable();
        new StudioV3RunScope(db,json).recordNew(owner,cid,requestId,receipt);
    }

    private void recordNew(String owner,String cid,String rid,Map<String,Object> receipt){
        String work=json.required(receipt.get("workId"),"原工作",64),run=json.required(receipt.get("runId"),"原执行",128);
        var w=db.work(owner,work,false);String session=json.text(w.get("session_id"));
        var rows=runRows(owner,session,run);
        var saved=receiptRow(owner,cid,rid);
        if(!receipt.equals(json.read(json.text(saved.get("result_json")))))throw conflict();
        var evidence=prove(owner,session,run,saved,rows);
        if(!work.equals(evidence.get("workId")))throw conflict();
        String key=scopeKey(owner,session,run,work);
        var previous=db.command(owner,work,key);
        if(previous!=null){if(!sameMarker(previous,evidence,key))throw conflict();return;}
        long now=System.currentTimeMillis();
        if(db.update("""
            INSERT INTO studio_command(work_id,owner_id,request_id,request_hash,kind,status,receipt_json,created_at_ms,updated_at_ms)
            VALUES (?,?,?,?,?,?,?,?,?)""",work,owner,key,json.hash(evidence),KIND,"ACCEPTED",json.write(evidence),now,now)!=1)throw conflict();
    }

    /** 由原执行持久归属决定，不根据请求通道或客户端提示赋予范围。 */
    public boolean isV3Run(ToolLoopState state){
        try{return inspect(state);}
        catch(DataAccessException missingOrUnavailable){throw unavailable();}
    }
    private boolean inspect(ToolLoopState state){
        if(state==null||!present(state.userId)||!present(state.sessionId)||!present(state.runId))return false;
        var rows=runRows(state.userId,state.sessionId,state.runId);
        if(rows.isEmpty()){
            // 已存在新版独立会话的原工作却找不到实际 Run 是异常，而不是可回退旧工具的理由。
            if("studio".equals(state.request==null?null:state.request.channel())&&!db.queryForList("""
                SELECT w.work_id FROM studio_work w JOIN studio_v3_work_link l ON l.owner_id=w.owner_id AND l.work_id=w.work_id
                WHERE w.owner_id=? AND w.session_id=? AND l.conversation_id NOT LIKE 'legacy:%'""",state.userId,state.sessionId).isEmpty())throw unavailable();
            return false; // 非工作台的旧执行没有原工作归属，不自动纳入 V3。
        }
        String work=json.text(rows.get(0).get("work_id"));
        if(rows.stream().anyMatch(r->!work.equals(r.get("work_id"))))throw conflict();
        String key=scopeKey(state.userId,state.sessionId,state.runId,work);
        var marker=db.command(state.userId,work,key);
        String cid=json.text(rows.get(0).get("conversation_id"));
        if(marker!=null){
            // 有正式内部记录而真源不完整时停止。不能将损坏的 V3 运行重新落入旧能力目录。
            var stored=json.read(json.text(marker.get("receipt_json")));
            if(!sameMarker(marker,stored,key)||!cid.equals(stored.get("conversationId")))throw conflict();
            var evidence=prove(state.userId,state.sessionId,state.runId,receiptRow(state.userId,cid,json.text(stored.get("sourceRequestId"))),rows);
            if(!stored.equals(evidence))throw conflict();
            requireStateAssociation(state,work);return true;
        }
        if(!present(cid)||rows.stream().noneMatch(r->generatedKey(json.text(r.get("request_id")))))return false;
        // 新版标志部署前已有的真实 V3 请求，通过同一所有人/会话/原命令关联逐项复核。
        // LOCATE 仅用于有界过滤 JSON 候选，最终判定必须精确比对结构化原回执及原运行。
        var candidates=db.queryForList("""
            SELECT owner_id,conversation_id,request_id,request_hash,result_json FROM studio_v3_receipt
            WHERE owner_id=? AND conversation_id=? AND result_json IS NOT NULL AND LOCATE(?,result_json)>0
            LIMIT 129""",state.userId,cid,state.runId);
        if(candidates.size()>LEGACY_CANDIDATE_LIMIT)throw unavailable();
        Map<String,Object> match=null;
        for(var saved:candidates){
            String rid=json.text(saved.get("request_id"));String command=commandKey(state.userId,cid,rid);
            if(rows.stream().noneMatch(r->command.equals(r.get("request_id"))))continue;
            var actual=json.read(json.text(saved.get("result_json")));
            // 原 WAIT 回执可以关联旧运行，但不能用其结果把旧 V2 运行变成 V3。
            if(!NEW_INTENTS.contains(json.text(actual.get("intent"))))continue;
            var evidence=prove(state.userId,state.sessionId,state.runId,saved,rows);
            if(match!=null)throw conflict();match=evidence;
        }
        if(match==null){
            // 原 V3 独立会话的首条创建命令与运行一致却消失了正式回执，不允许回落。
            // 迁入的旧工作（包括 V2 自己使用 v3- 请求前缀）不是这样的证据。
            String creation=json.text(rows.get(0).get("creation_request_id"));
            if(!cid.startsWith("legacy:")&&generatedKey(creation))throw unavailable();
            return false;
        }
        requireStateAssociation(state,work);return true;
    }

    private List<Map<String,Object>> runRows(String owner,String session,String run){
        return db.queryForList("""
            SELECT r.work_id,r.request_id,r.owner_id,r.run_id,r.input_json,w.session_id,w.creation_request_id,l.conversation_id
            FROM studio_work w JOIN studio_run r ON r.owner_id=w.owner_id AND r.work_id=w.work_id
            LEFT JOIN studio_v3_work_link l ON l.owner_id=w.owner_id AND l.work_id=w.work_id
            WHERE w.owner_id=? AND w.session_id=? AND r.run_id=?""",owner,session,run);
    }
    private Map<String,Object> receiptRow(String owner,String cid,String rid){
        var rows=db.queryForList("""
            SELECT owner_id,conversation_id,request_id,request_hash,result_json FROM studio_v3_receipt
            WHERE owner_id=? AND conversation_id=? AND request_id=? AND result_json IS NOT NULL""",owner,cid,rid);
        if(rows.size()!=1)throw unavailable();return rows.get(0);
    }
    private String commandKey(String owner,String cid,String rid){return "v3-"+json.hash(List.of(owner,cid,rid));}
    private String scopeKey(String owner,String session,String run,String work){return PREFIX+json.hash(List.of(owner,session,run,work));}
    private static boolean present(String value){return value!=null&&!value.isBlank();}
    private static boolean generatedKey(String value){return value!=null&&value.matches("v3-[0-9a-f]{64}");}

    private Map<String,Object> prove(String owner,String session,String run,Map<String,Object> saved,List<Map<String,Object>> rows){
        String cid=json.text(saved.get("conversation_id")),rid=json.text(saved.get("request_id")),requestHash=json.text(saved.get("request_hash"));
        var receipt=json.read(json.text(saved.get("result_json")));
        String work=json.text(receipt.get("workId")),message=json.text(receipt.get("messageId")),intent=json.text(receipt.get("intent"));
        if(!owner.equals(saved.get("owner_id"))||!present(cid)||!present(rid)||!requestHash.matches("[0-9a-f]{64}")
                ||!cid.equals(receipt.get("conversationId"))||!rid.equals(receipt.get("requestId"))||!run.equals(receipt.get("runId"))
                ||!present(work)||!present(message)||!NEW_INTENTS.contains(intent))throw conflict();
        String command=commandKey(owner,cid,rid);
        var matching=rows.stream().filter(r->command.equals(r.get("request_id"))).toList();
        if(matching.size()!=1)throw conflict();var r=matching.get(0);
        if(!work.equals(r.get("work_id"))||!owner.equals(r.get("owner_id"))||!session.equals(r.get("session_id"))||!run.equals(r.get("run_id"))
                ||!cid.equals(r.get("conversation_id"))||("NEW_WORK".equals(intent)&&!command.equals(r.get("creation_request_id"))))throw conflict();
        var input=json.read(json.text(r.get("input_json")));var context=json.object(input.get("contextSnapshot"));
        if(!"NEW".equals(input.get("mode"))||!command.equals(input.get("requestId"))||!work.equals(context.get("workId"))
                ||!owner.equals(context.get("userId")))throw conflict();
        var original=db.command(owner,work,command);
        if(original==null||!command.equals(original.get("request_id"))||!"RUN".equals(original.get("kind"))||!"ACCEPTED".equals(original.get("status")))throw conflict();
        var accepted=json.read(json.text(original.get("receipt_json")));var originalRun=json.object(accepted.get("run"));
        if(!command.equals(accepted.get("requestId"))||!work.equals(accepted.get("workId"))||!run.equals(originalRun.get("runId"))
                ||!session.equals(originalRun.get("sessionId")))throw conflict();
        var messages=db.queryForList("SELECT message_id,task_id FROM studio_message WHERE work_id=? AND request_id=? AND role='user'",work,command);
        if(messages.size()!=1||!message.equals(messages.get(0).get("message_id"))||!run.equals(messages.get(0).get("task_id")))throw conflict();
        return Map.of("owner",owner,"conversationId",cid,"sourceRequestId",rid,"workId",work,"sessionId",session,"runId",run,
                "commandKey",command,"ingressHash",requestHash,"receiptHash",json.hash(receipt));
    }
    private boolean sameMarker(Map<String,Object> marker,Map<String,Object> evidence,String key){
        return key.equals(marker.get("request_id"))&&KIND.equals(marker.get("kind"))&&"ACCEPTED".equals(marker.get("status"))
            &&json.hash(evidence).equals(marker.get("request_hash"))&&evidence.equals(json.read(json.text(marker.get("receipt_json"))));
    }
    private static void requireStateAssociation(ToolLoopState state,String work){
        if(state.request==null||!state.userId.equals(state.request.userId())||!state.sessionId.equals(state.request.sessionId())
                ||state.request.context()==null||!work.equals(state.request.context().get("workId")))throw conflict();
    }
    private static StudioException conflict(){return StudioException.conflict("V3_RUN_SCOPE_CONFLICT","原会话执行范围冲突，未调用其他业务能力");}
    private static StudioException unavailable(){return StudioException.unavailable("原会话执行范围暂不能核实，未调用其他业务能力");}
}
