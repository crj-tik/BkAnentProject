package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.authorization.AgentExecutionBindingCoordinator;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.orchestration.CustomerMatchRunProjection;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.agent.service.SupervisorWorkflowQueryService;
import com.bkanent.common.a2a.workflow.WorkflowContractRegistry;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.stereotype.Service;

/** 当前已有工作明确结束事件。原事件持久后才调用本域正式落档，不把模型终态当作结束。 */
@Service
public class StudioCustomerDemandClosureService {
    public static final String ACTION=WorkflowContractRegistry.CUSTOMER_FINALIZE_ACTION;
    private final StudioRepository repository;
    private final StudioJson studio;
    private final ObjectMapper json;
    private final OrchestrationStore orchestration;
    private final SupervisorWorkflowQueryService queries;
    private final AgentExecutionBindingCoordinator binding;
    private final SupervisedWorkflowTransport transport;

    public StudioCustomerDemandClosureService(StudioRepository repository,StudioJson studio,ObjectMapper json,
            OrchestrationStore orchestration,SupervisorWorkflowQueryService queries,
            AgentExecutionBindingCoordinator binding,SupervisedWorkflowTransport transport){
        this.repository=repository;this.studio=studio;this.json=json;this.orchestration=orchestration;
        this.queries=queries;this.binding=binding;this.transport=transport;
    }
    private record Event(String id,String requestId,String owner,String work,String session,String run,String state,ObjectNode payload){}
    private static StudioException conflict(){return StudioException.conflict("DEMAND_CLOSURE_CONFLICT","原工作、已接受消息或需求条件已变化，请核对");}
    private static StudioException pending(){return StudioException.conflict("DEMAND_CLOSURE_PENDING","原结束处理结果尚未核实，请保留原请求编号");}
    private static StudioException unavailable(){return StudioException.unavailable("原结束结果暂不能核实，请保留原请求编号");}
    private static String id(String material){return UUID.nameUUIDFromBytes(material.getBytes(StandardCharsets.UTF_8)).toString();}

    private Map<String,Object> latest(String owner,String work){
        var rows=repository.queryForList("""
            SELECT * FROM studio_customer_demand_closure WHERE owner_id=? AND work_id=?
            ORDER BY accepted_message_sequence DESC LIMIT 1
            """,owner,work);
        return rows.isEmpty()?null:rows.get(0);
    }
    private long accepted(String work){
        // user消息在原Work锁内随接受的任务一次插入，原请求号去重；不以时间戳或助手消息猜顺序。
        return repository.queryForObject("SELECT COUNT(*) FROM studio_message WHERE work_id=? AND role='user'",Long.class,work);
    }
    public void requireNoPending(String owner,String work){
        var last=latest(owner,work);
        if(last!=null&&"PENDING".equals(last.get("state")))throw pending();
    }
    public Map<String,Object> safeState(String owner,String work){
        var last=latest(owner,work);
        if(last==null)return Map.of();
        return Map.of("closureId",studio.text(last.get("closure_id")),"requestId",studio.text(last.get("request_id")),
            "sourceRunId",studio.text(last.get("source_run_id")),"state",studio.text(last.get("state")),
            "acceptedMessageSequence",studio.text(last.get("accepted_message_sequence")));
    }
    public boolean available(String owner,String work,String run){
        var last=latest(owner,work);
        if(last==null)return true;
        if("PENDING".equals(last.get("state")))return false;
        return !run.equals(last.get("source_run_id"));
    }

    /** 同一已结束工作的显式重新开始，只从原冻结事件提取可信业务引用，不携历史材料。 */
    public Map<String,Object> reopenInput(String owner,String work,String priorRun,Map<String,Object> input){
        var last=latest(owner,work);var current=repository.work(owner,work,true);
        StudioProjectDemandBoundary.requireNoDowngrade(studio,current);
        if(last==null||!"COMPLETED".equals(last.get("state"))||!priorRun.equals(last.get("source_run_id"))
                ||!priorRun.equals(input.get("previousRunId"))||!last.get("closure_id").equals(input.get("closureId"))
                ||!Set.of("previousRunId","closureId","criteria","clearFields").containsAll(input.keySet())
                ||accepted(work)!=studio.number(last.get("accepted_message_sequence"))
                ||studio.number(current.get("context_revision"))!=studio.number(last.get("context_revision")))throw conflict();
        var prior=event(last);var refs=studio.objects(studio.read(studio.text(current.get("context_json"))).get("refs")).stream()
                .filter(ref->"customer".equals(ref.get("type"))).toList();
        if(refs.size()!=1||!studio.text(refs.get(0).get("id")).equals(prior.payload().path("customerId").asText()))throw conflict();
        var result=new LinkedHashMap<String,Object>();result.put("previousRunId",priorRun);
        result.put("runtimeRef",prior.payload().path("runtimeRef").asText());
        long committed=studio.number(last.get("committed_demand_version"));
        if(committed<1)throw conflict();
        result.put("closureRef","closure-reopen:"+prior.id()+":"+committed);
        if(input.containsKey("criteria"))result.put("criteria",input.get("criteria"));
        if(input.containsKey("clearFields"))result.put("clearFields",input.get("clearFields"));
        return result;
    }

    public boolean rebaseAvailable(String owner,String work,String run){
        var last=latest(owner,work);
        if(last==null||!"REJECTED".equals(last.get("state"))||!run.equals(last.get("source_run_id")))return false;
        var cmd=repository.command(owner,work,studio.text(last.get("request_id")));
        return cmd!=null&&"CONTEXT_CONFLICT".equals(studio.read(studio.text(cmd.get("receipt_json"))).get("code"));
    }
    /** 真实结束冲突后，本人明确选择当前正式版本；不是已完成结束，也不借旧用户材料。 */
    public Map<String,Object> rebaseInput(String owner,String work,String priorRun,Map<String,Object> input){
        var last=latest(owner,work);var current=repository.work(owner,work,true);
        StudioProjectDemandBoundary.requireNoDowngrade(studio,current);
        if(last==null||!rebaseAvailable(owner,work,priorRun)||!priorRun.equals(input.get("previousRunId"))
                ||!last.get("closure_id").equals(input.get("closureId"))
                ||!Set.of("previousRunId","closureId","currentDemandVersion","criteria","clearFields").containsAll(input.keySet())
                ||accepted(work)!=studio.number(last.get("accepted_message_sequence"))
                ||studio.number(current.get("context_revision"))!=studio.number(last.get("context_revision")))throw conflict();
        var prior=event(last);var refs=studio.objects(studio.read(studio.text(current.get("context_json"))).get("refs")).stream()
                .filter(ref->"customer".equals(ref.get("type"))).toList();
        if(refs.size()!=1||!studio.text(refs.get(0).get("id")).equals(prior.payload().path("customerId").asText()))throw conflict();
        long version=studio.number(input.get("currentDemandVersion"));
        if(version<=prior.payload().path("baseDemandVersion").asLong())throw conflict();
        var result=new LinkedHashMap<String,Object>();result.put("previousRunId",priorRun);
        result.put("runtimeRef",prior.payload().path("runtimeRef").asText());
        result.put("closureRef","demand-rebase:"+prior.id()+":"+version);
        if(input.containsKey("criteria"))result.put("criteria",input.get("criteria"));
        if(input.containsKey("clearFields"))result.put("clearFields",input.get("clearFields"));
        return result;
    }

    public Map<String,Object> execute(String owner,String work,Map<String,Object> body,StudioWorkspaceService works){
        if(!Set.of("actionId","requestId","expectedContextRevision","input","artifactRefs").containsAll(body.keySet())
                ||!body.keySet().containsAll(Set.of("actionId","requestId","expectedContextRevision","input"))
                ||(body.containsKey("artifactRefs")&&(!(body.get("artifactRefs") instanceof List<?> refs)||!refs.isEmpty())))throw conflict();
        var input=studio.object(body.get("input"));
        boolean recover=Map.of("recoverOriginal",true).equals(input);
        var entry=AgentAuthorizationScope.current();
        if(entry==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        entry.requireActor(owner);
        String operation=entry.session().context().allowedOperations().contains("customer.update.all")
                ?"customer.update.all":"customer.update.own";
        entry.session().requirePermission(operation);
        if(!transport.customerMatchingConfigured())throw unavailable();
        String request=studio.required(body.get("requestId"),"结束请求编号",128),hash=studio.hash(body);
        // 先封原接受事件/消息界限，事务结束后才真实请求；超时不会丢失原编号或允许后续编辑抢越。
        Event event=repository.transaction(()->recover?recover(owner,work,body,request,works)
                :reserve(owner,work,body,request,hash,works));
        if("REJECTED".equals(event.state()))return works.receipt(owner,work,request,null);
        binding.bindCustomerDemandClosure(owner,event.run(),event.session(),work,event.payload(),operation);
        // 先持久记录一次可能发送；若更早响应丢失，后来授权拒绝不能被解释为原写未生效。
        repository.transaction(()->{
            repository.work(owner,work,true);
            var actual=byRequest(owner,work,request);
            if(actual==null||!event.id().equals(actual.get("closure_id")))throw conflict();
            if("PENDING".equals(actual.get("state"))){
                if(repository.update("UPDATE studio_customer_demand_closure SET attempt_count=attempt_count+1 WHERE work_id=? AND closure_id=? AND state='PENDING'",
                        work,event.id())!=1)throw conflict();
            }else if(!"COMPLETED".equals(actual.get("state")))throw conflict();
            return null;
        });
        ObjectNode envelope=json.createObjectNode().put("schemaVersion","1.0").put("kind","REQUEST")
            .put("messageId",event.id()).put("workflowId",event.run()).put("sourceAgent","supervisor")
            .put("targetAgent","customer-agent").put("action",ACTION).put("contractVersion","1.0")
            .put("sentAt",Instant.now().toString()).put("idempotencyKey",event.id());
        envelope.set("payload",event.payload());
        // 相同业务结束键可明确恢复，不复制原人票；新的SDK传输是本次当前受签请求，不是新结束事件。
        var result=transport.exchangeCustomerDemandFinalize(UUID.randomUUID().toString(),event.session(),envelope,operation);
        var remote=result.path("payload");
        if("SUCCEEDED".equals(result.path("status").asText())){
            return repository.transaction(()->{
                repository.work(owner,work,true);
                var row=byRequest(owner,work,request);
                if(row==null||!event.id().equals(row.get("closure_id"))||"REJECTED".equals(row.get("state")))throw conflict();
                var safe=new LinkedHashMap<String,Object>(Map.of("closureId",event.id(),"sourceRunId",event.run(),"status","COMPLETED",
                        "outcome",remote.path("outcome").asText()));
                long committed=remote.path("demandVersion").longValue();
                if(committed<1||("COMPLETED".equals(row.get("state"))&&studio.number(row.get("committed_demand_version"))!=committed))throw conflict();
                if("COMPLETED".equals(row.get("state"))){
                    var originalReceipt=works.receipt(owner,work,request,null);
                    if(originalReceipt==null||!safe.get("outcome").equals(originalReceipt.get("outcome")))throw conflict();
                    // 真正已完成后的同键恢复只取当前核准原回执，不重写本地已完成历史或工作修订。
                }else finish(event,"COMPLETED",safe,committed);
                var response=new LinkedHashMap<String,Object>(safe);
                response.put("sessionId",event.session());
                response.put("demandVersion",remote.path("demandVersion").asText());
                response.put("recordedAt",remote.path("recordedAt").asText());
                if(remote.has("previousDemandVersion"))response.put("previousDemandVersion",remote.path("previousDemandVersion").asText());
                response.put("requestId",request);response.put("workId",work);
                return response;
            });
        }
        if(!"FAILED".equals(result.path("status").asText()))throw unavailable();
        // 只有真实域已知事务未生效的拒绝才释放本轮；传输或状态未知保持PENDING，不冒称零效果。
        String code=remote.path("code").asText();
        if(!Set.of("CONTEXT_CONFLICT","PERMISSION_DENIED","INVALID_ARGUMENT").contains(code))throw unavailable();
        return repository.transaction(()->{
            repository.work(owner,work,true);
            var row=byRequest(owner,work,request);
            if(row==null||!event.id().equals(row.get("closure_id")))throw conflict();
            if(!"PENDING".equals(row.get("state"))||studio.number(row.get("attempt_count"))!=1)
                throw pending(); // 先前或同时发出的请求可能已提交，当前拒绝不是原未生效证明。
            var safe=Map.<String,Object>of("closureId",event.id(),"sourceRunId",event.run(),"status","FAILED","code",code);
            finish(event,"REJECTED",safe,null);
            return works.receipt(owner,work,request,null);
        });
    }

    private Map<String,Object> byRequest(String owner,String work,String request){
        var rows=repository.queryForList("""
            SELECT * FROM studio_customer_demand_closure WHERE owner_id=? AND work_id=? AND request_id=? FOR UPDATE
            """,owner,work,request);
        return rows.isEmpty()?null:rows.get(0);
    }
    private Event event(Map<String,Object> row){
        try{
            return new Event(studio.text(row.get("closure_id")),studio.text(row.get("request_id")),studio.text(row.get("owner_id")),
                    studio.text(row.get("work_id")),studio.text(row.get("session_id")),studio.text(row.get("source_run_id")),
                    studio.text(row.get("state")),(ObjectNode)json.readTree(studio.text(row.get("payload_json"))));
        }catch(Exception invalid){throw conflict();}
    }
    private Event recover(String owner,String work,Map<String,Object> body,String request,StudioWorkspaceService works){
        var current=repository.work(owner,work,true);var row=byRequest(owner,work,request);
        var last=latest(owner,work);
        if(row==null||last==null||!row.get("closure_id").equals(last.get("closure_id"))
                ||works.receipt(owner,work,request,null)==null
                ||studio.number(body.get("expectedContextRevision"))!=studio.number(current.get("context_revision"))
                ||studio.number(row.get("context_revision"))!=studio.number(current.get("context_revision"))
                ||accepted(work)!=studio.number(row.get("accepted_message_sequence")))throw conflict();
        var event=event(row);verifyOriginalProject(current,event);
        return event;
    }
    private void verifyOriginalProject(Map<String,Object> row,Event event){
        if(!StudioProjectDemandBoundary.marked(studio,row))return;
        var original=orchestration.originalRequest(event.run());
        if(original==null||original.context()==null||!event.owner().equals(original.userId())||!event.session().equals(original.sessionId())
                ||!event.work().equals(original.context().get("workId"))
                ||!event.payload().path("customerId").asText().equals(original.context().get("customerId")))throw conflict();
        StudioProjectDemandBoundary.requireOriginal(studio,row,event.run(),original);
    }
    private Event reserve(String owner,String work,Map<String,Object> body,String request,String hash,StudioWorkspaceService works){
        var row=repository.work(owner,work,true);
        var recorded=works.receipt(owner,work,request,hash);
        var earlier=byRequest(owner,work,request);
        if(earlier!=null){
            if(recorded==null||!hash.equals(earlier.get("request_hash"))
                    ||studio.number(earlier.get("context_revision"))!=studio.number(row.get("context_revision")))throw conflict();
            var prior=event(earlier);
            var refs=studio.objects(studio.read(studio.text(row.get("context_json"))).get("refs")).stream()
                    .filter(ref->"customer".equals(ref.get("type"))).toList();
            if(refs.size()!=1||!studio.text(refs.get(0).get("id")).equals(prior.payload().path("customerId").textValue()))throw conflict();
            verifyOriginalProject(row,prior);
            return prior;
        }
        if(recorded!=null)throw conflict();
        long context=studio.number(body.get("expectedContextRevision"));
        if(context!=studio.number(row.get("context_revision")))throw conflict();
        var input=studio.object(body.get("input"));
        if(!Set.of("runId","sessionId","runtimeRef","runtimeRevision","baselineDemandVersion","roleVersion").equals(input.keySet()))throw conflict();
        String run=studio.required(input.get("runId"),"原执行编号",128),session=studio.required(input.get("sessionId"),"原会话编号",64);
        if(!session.equals(row.get("session_id")))throw conflict();
        var last=latest(owner,work);
        if(last!=null&&("PENDING".equals(last.get("state"))||run.equals(last.get("source_run_id"))))throw pending();
        var runs=repository.queryForList("""
            SELECT run_id,context_revision,request_id FROM studio_run WHERE work_id=? AND owner_id=?
            ORDER BY created_at_ms DESC,request_id DESC LIMIT 1
            """,work,owner);
        if(runs.size()!=1||!run.equals(runs.get(0).get("run_id"))||context!=studio.number(runs.get(0).get("context_revision")))throw conflict();
        var state=queries.findWorkflow(run,owner).orElseThrow(StudioCustomerDemandClosureService::conflict);
        if(!"COMPLETED".equals(state.workflowStatus())||!session.equals(state.sessionId())
                ||!Set.of("MATCHED","NO_MATCH").contains(studio.text(studio.object(state.orchestration().get("customerMatch")).get("outcome"))))throw conflict();
        var original=orchestration.originalRequest(run);
        var refs=studio.objects(studio.read(studio.text(row.get("context_json"))).get("refs")).stream()
                .filter(ref->"customer".equals(ref.get("type"))).toList();
        if(!owner.equals(original.userId())||!session.equals(original.sessionId())
                ||!work.equals(original.context().get("workId"))||!CustomerMatchRunProjection.requested(original)
                ||refs.size()!=1||!studio.text(refs.get(0).get("id")).equals(original.context().get("customerId")))throw conflict();
        StudioProjectDemandBoundary.requireOriginal(studio,row,run,original);
        long sequence=accepted(work);if(sequence<1)throw conflict();
        String closure=id(owner+":"+work+":"+request);
        var payload=json.createObjectNode().put("customerId",studio.text(refs.get(0).get("id"))).put("closureId",closure)
            .put("endEventRef","closure:"+closure).put("sourceRunId",run).put("acceptedMessageSequence",sequence)
            .put("baseDemandVersion",studio.number(input.get("baselineDemandVersion"))).put("expectedRoleVersion",studio.number(input.get("roleVersion")))
            .put("runtimeRevision",studio.number(input.get("runtimeRevision"))).put("runtimeRef",studio.required(input.get("runtimeRef"),"原条件引用",160));
        // 原事件的结构须先校验，非法输入不能占用结束序号。
        if(!payload.path("runtimeRef").asText().matches("runtime:[1-9][0-9]{0,18}:[1-9][0-9]{0,18}:[1-9][0-9]{0,18}:[a-f0-9]{64}")
                ||payload.path("baseDemandVersion").asLong()<1||payload.path("expectedRoleVersion").asLong()<1||payload.path("runtimeRevision").asLong()<1)
            throw conflict();
        long now=System.currentTimeMillis();
        if(repository.update("""
            INSERT INTO studio_customer_demand_closure(work_id,closure_id,owner_id,session_id,source_run_id,
            context_revision,accepted_message_sequence,request_id,request_hash,payload_json,state,created_at_ms,updated_at_ms)
            VALUES(?,?,?,?,?,?,?,?,?,?,'PENDING',?,?)
            """,work,closure,owner,session,run,context,sequence,request,hash,payload.toString(),now,now)!=1)throw conflict();
        works.recordReceipt(owner,work,request,hash,"DEMAND_CLOSURE","PENDING",Map.of("closureId",closure,"sourceRunId",run));
        repository.touch(work);
        return new Event(closure,request,owner,work,session,run,"PENDING",payload);
    }
    private void finish(Event event,String state,Map<String,Object> safe,Long committedVersion){
        if(repository.update("""
            UPDATE studio_customer_demand_closure SET state=?,committed_demand_version=?,updated_at_ms=? WHERE work_id=? AND closure_id=? AND state IN ('PENDING',?)
            """,state,committedVersion,System.currentTimeMillis(),event.work(),event.id(),state)!=1)throw conflict();
        var receipt=new LinkedHashMap<String,Object>(safe);receipt.put("requestId",event.requestId());receipt.put("workId",event.work());
        if(repository.update("""
            UPDATE studio_command SET status=?,receipt_json=?,updated_at_ms=? WHERE work_id=? AND owner_id=? AND request_id=? AND kind='DEMAND_CLOSURE'
            """,safe.get("status"),studio.write(receipt),System.currentTimeMillis(),event.work(),event.owner(),event.requestId())!=1)throw conflict();
        repository.touch(event.work());
    }
}
