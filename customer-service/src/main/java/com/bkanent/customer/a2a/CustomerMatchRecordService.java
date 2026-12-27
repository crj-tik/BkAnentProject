package com.bkanent.customer.a2a;

import com.bkanent.common.a2a.A2aCredentialContext;
import com.bkanent.common.a2a.workflow.MatchingHardCriteria;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.*;
import com.bkanent.common.rag.RagCanonicalHash;
import com.bkanent.customer.service.CustomerManagementService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Customer 权威业务记录；仅原匹配执行及本人当前受权精确读取，不开历史列表或转交权限。 */
@Service
public class CustomerMatchRecordService implements CustomerMatchingWorkflowHandler.CompletedMatchingFacts {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final CustomerManagementService management;
    private final ListingBuyerMatchClient listing;
    private final com.bkanent.common.a2a.workflow.WorkflowContractRegistry contracts=new com.bkanent.common.a2a.workflow.WorkflowContractRegistry();
    public CustomerMatchRecordService(JdbcTemplate jdbc,ObjectMapper json,CustomerManagementService management,ListingBuyerMatchClient listing){
        this.jdbc=jdbc;this.json=json;this.management=management;this.listing=listing;
    }

    private CustomerDemandRuntimeService runtime;
    @org.springframework.beans.factory.annotation.Autowired
    private com.bkanent.customer.service.CustomerDemandRevisionStore demands;
    @org.springframework.beans.factory.annotation.Autowired
    public void bindRuntime(CustomerDemandRuntimeService runtime){this.runtime=runtime;}
    private void requireRuntime(long id,long version,JsonNode criteria,CustomerMatchingWorkflowHandler.Invocation invocation){
        for(var ref:criteria.path("provenanceRefs"))if(ref.asText().startsWith("runtime:")){
            if(runtime==null)throw conflict();
            runtime.requireOriginal(id,version,criteria,invocation);
            return;
        }
    }

    @Override public JsonNode complete(long id,long version,JsonNode criteria,CustomerMatchingCandidateService.Prepared prepared){
        throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
    }

    @Override public JsonNode replay(long id,long version,JsonNode criteria,CustomerMatchingWorkflowHandler.Invocation invocation){
        var original=original(invocation);
        var row=find(original.actor(),original.run(),original.session());
        if(row==null)return null;
        requireSame(row,original,id,version,criteria);
        requireRuntime(id,version,criteria,invocation);
        assertWorkflowRole(id,version);
        check(row,false,original.run());
        assertWorkflowRole(id,version);
        return row.result();
    }

    @Override @Transactional(rollbackFor=Exception.class)
    public CustomerMatchingWorkflowHandler.Completion completeOriginal(long id,long version,JsonNode criteria,
            CustomerMatchingCandidateService.Prepared prepared,CustomerMatchingWorkflowHandler.Invocation invocation){
        var original=original(invocation);
        requireRuntime(id,version,criteria,invocation);
        assertWorkflowRole(id,version);
        var existing=find(original.actor(),original.run(),original.session());
        if(existing!=null){
            requireSame(existing,original,id,version,criteria);
            check(existing,false,original.run());assertWorkflowRole(id,version);
            return new CustomerMatchingWorkflowHandler.Completion(existing.result(),true);
        }
        // 记录的每项内容只取实际已完成排序的不可变真源；零候选同样是一份成功业务事实。
        String recordId="match-"+UUID.randomUUID();
        var result=json.createObjectNode().put("customerId",Long.toString(id))
                .put("matchRecordId",recordId).put("demandHash",criteriaHash(criteria))
                .put("observedAt",Instant.now().toString()).put("outcome",prepared.ranked().isEmpty()?"NO_MATCH":"MATCHED");
        result.set("effectiveCriteria",criteria.deepCopy());
        var matches=result.putArray("matches");
        var refs=json.createArrayNode();
        for(var item:prepared.ranked()){
            matches.add(item.item(json));
            var snap=item.candidate().snapshot();
            var ref=refs.addObject().put("region",snap.facts().attributes().get("districtCode"));
            ref.set("expected",json.valueToTree(new ListingBuyerMatchRead.Expected(snap.listingRef(),snap.revision(),snap.contentHash())));
        }
        if(matches.isEmpty())result.put("reason","本次已完成获准房源来源查询与复查，无符合明确硬条件的候选。");
        MatchingHardCriteria.requireCompletedMatches(criteria,result);prepared.requireCompleted(json,result);
        validateResult(result,original.run(),original.message());
        assertWorkflowRole(id,version);
        try{
            jdbc.update("""
                INSERT INTO customer_match_record(record_id,actor_id,company_id,run_id,session_id,task_id,message_id,idempotency_key,
                customer_id,role_version,request_hash,result_json,refs_json,created_at_ms)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,recordId,original.actor(),original.company(),original.run(),original.session(),original.task(),
                    original.message(),original.key(),id,version,requestHash(original,criteria),result.toString(),refs.toString(),System.currentTimeMillis());
        }catch(DuplicateKeyException concurrent){
            // 仅精确同原键可重放；任务号冲突、不同输入或实际来源变化绝不产生新成功记录。
            var winner=find(original.actor(),original.run(),original.session(),true);
            if(winner==null)throw conflict();
            requireSame(winner,original,id,version,criteria);
            check(winner,false,original.run());assertWorkflowRole(id,version);
            return new CustomerMatchingWorkflowHandler.Completion(winner.result(),true);
        }
        assertWorkflowRole(id,version);
        return new CustomerMatchingWorkflowHandler.Completion(result,false);
    }

    public JsonNode readCurrent(String run,String session){
        requireId(run);requireId(session);
        // 本轮仅原作者当前有权查看其原运行，不允许凭 recordId 或全读权限枚举他人的记录。
        var auth=AuthzRequestScope.requireCurrent();
        var context=auth.context();
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("customer.match.all")?"customer.match.all":"customer.match.own");
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("listing.read.all")?"listing.read.all":"listing.read");
        var row=find(context.actorId(),run,session);
        if(row==null||context.companyId()==null||row.company()!=context.companyId())throw denied();
        if(management.requireMatchRecordRole(row.customer())!=row.roleVersion())throw conflict();
        check(row,true,run);
        if(management.requireMatchRecordRole(row.customer())!=row.roleVersion())throw conflict();
        AuthzRequestScope.requireCurrent();
        return row.result();
    }

    /** 原作者当前受权的固定历史来源；不代替转交授权或其他历史范围。 */
    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public JsonNode readHistory(String run,String session,String recordId){
        requireId(run);requireId(session);
        var ctx=AuthzRequestScope.requireCurrent().context();
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("customer.match.all")?"customer.match.all":"customer.match.own");
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("listing.read.all")?"listing.read.all":"listing.read");
        var row=find(ctx.actorId(),run,session);
        if(row==null||ctx.companyId()==null||row.company()!=ctx.companyId()||recordId!=null&&!recordId.equals(row.id()))throw denied();
        if(management.requireMatchRecordRole(row.customer())!=row.roleVersion())throw conflict();
        if(demands==null)throw conflict();
        var availability=check(row,true,run,true);
        var current=demands.published(row.customer());
        var out=json.createObjectNode();out.set("record",row.result().deepCopy());
        out.put("observedAt",row.result().path("observedAt").textValue()).putNull("baselineDemandVersion").putNull("currentDemandVersion").putNull("currentDemand");
        out.set("candidateAvailability",availability);
        var criteria=row.result().path("effectiveCriteria");
        com.bkanent.common.a2a.workflow.MatchingDemandRuntime.Reference ref=null;
        for(var r:criteria.path("provenanceRefs"))if(r.asText().startsWith("runtime:"))ref=com.bkanent.common.a2a.workflow.MatchingDemandRuntime.reference(criteria);
        if(ref!=null)out.put("baselineDemandVersion",Long.toString(ref.baseline()));
        var diff=out.putArray("demandDifferences");
        if(current!=null){
            out.put("currentDemandVersion",Long.toString(current.version())).set("currentDemand",current.snapshot().deepCopy());
            for(String field:java.util.List.of("regionRefs","budgetUpperYuan","exactLayout","preferredLayout","preferredArea")){
                var before=criteria.get(field);if(before==null)before=json.getNodeFactory().nullNode();
                var now=current.snapshot().path(field);
                if(before.equals((a,b)->a.isNumber()&&b.isNumber()?a.decimalValue().compareTo(b.decimalValue()):a.equals(b)?0:1,now))continue;
                var item=diff.addObject().put("field",field);item.set("previous",before.deepCopy());item.set("current",now.deepCopy());
            }
            if(ref!=null&&current.version()>ref.baseline()){
                var head=jdbc.queryForList("SELECT current_revision FROM customer_demand_runtime WHERE actor_id=? AND session_id=? AND company_id=? AND customer_id=? AND role_version=?",
                    Long.class,ctx.actorId(),session,row.company(),row.customer(),row.roleVersion());
                if(head.size()==1&&head.get(0)==ref.revision())
                    out.putObject("selection").put("previousRunId",run).put("runtimeRef",ref.value()).put("recordId",row.id()).put("currentDemandVersion",Long.toString(current.version()));
            }
        }
        if(management.requireMatchRecordRole(row.customer())!=row.roleVersion())throw conflict();
        AuthzRequestScope.requireCurrent();return out;
    }

    private record Original(String actor,long company,String run,String session,String task,String message,String key,String requestFingerprint){}
    private Original original(CustomerMatchingWorkflowHandler.Invocation invocation){
        var lease=A2aCredentialContext.required();
        if(!lease.versioned()||!"agent-service".equals(lease.verifiedCallerService()))throw denied();
        var ctx=lease.authorizationContext();
        String operation=lease.requireDelegatedOperation();
        if(!"customer.match.own".equals(operation)&&!"customer.match.all".equals(operation))throw denied();
        lease.requireOperation(ctx.allowedOperations().contains("listing.read.all")?"listing.read.all":"listing.read");
        if(ctx.companyId()==null||ctx.companyId()<=0||invocation==null)throw conflict();
        requireId(ctx.runId());requireId(ctx.sessionId());requireId(invocation.taskId());requireId(invocation.messageId());requireId(invocation.idempotencyKey());
        if(invocation.requestFingerprint()==null||!invocation.requestFingerprint().matches("[a-f0-9]{64}"))throw conflict();
        return new Original(ctx.actorId(),ctx.companyId(),ctx.runId(),ctx.sessionId(),invocation.taskId(),invocation.messageId(),invocation.idempotencyKey(),invocation.requestFingerprint());
    }
    private record Row(String id,long company,String task,String message,String key,long customer,long roleVersion,
                       String hash,JsonNode result,JsonNode refs){}
    private Row find(String actor,String run,String session){return find(actor,run,session,false);}
    private Row find(String actor,String run,String session,boolean currentLock){
        var rows=jdbc.query("""
            SELECT record_id,company_id,task_id,message_id,idempotency_key,customer_id,role_version,request_hash,result_json,refs_json
            FROM customer_match_record WHERE actor_id=? AND run_id=? AND session_id=?
            """+(currentLock?" FOR UPDATE":""),(rs,n)->new Row(rs.getString(1),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getString(5),
                rs.getLong(6),rs.getLong(7),rs.getString(8),parse(rs.getString(9)),parse(rs.getString(10))),actor,run,session);
        if(rows.size()>1)throw conflict();
        return rows.isEmpty()?null:rows.get(0);
    }
    private void requireSame(Row row,Original original,long id,long version,JsonNode criteria){
        if(row.company()!=original.company()||row.customer()!=id||row.roleVersion()!=version
                ||!row.task().equals(original.task())||!row.message().equals(original.message())||!row.key().equals(original.key())
                ||!row.hash().equals(requestHash(original,criteria)))throw conflict();
    }
    private void assertWorkflowRole(long id,long version){
        if(management.workflowMatchProfile(id).roleVersion()!=version)throw conflict();
        A2aCredentialContext.required().verify();
    }
    private void check(Row row,boolean http,String run){check(row,http,run,false);}
    private com.fasterxml.jackson.databind.node.ArrayNode check(Row row,boolean http,String run,boolean history){
        var availability=json.createArrayNode();
        var result=row.result();
        var criteria=result.path("effectiveCriteria");
        if(!row.id().equals(result.path("matchRecordId").textValue())||!Long.toString(row.customer()).equals(result.path("customerId").textValue())
                ||!criteriaHash(criteria).equals(result.path("demandHash").textValue())
                ||!row.refs().isArray()||!result.path("matches").isArray()||row.refs().size()!=result.path("matches").size()
                ||row.refs().size()>10)throw conflict();
        validateResult(result,run,row.message());
        MatchingHardCriteria.requireCompletedMatches(criteria,result);
        var layout=criteria.path("exactLayout");
        Integer bedrooms=layout.has("bedrooms")?layout.path("bedrooms").intValue():null;
        Integer living=layout.has("livingRooms")?layout.path("livingRooms").intValue():null;
        for(int i=0;i<row.refs().size();i++){
            var ref=row.refs().get(i);var item=result.path("matches").get(i);
            ListingBuyerMatchRead.Expected expected;
            try{expected=json.treeToValue(ref.path("expected"),ListingBuyerMatchRead.Expected.class);}
            catch(Exception invalid){throw conflict();}
            String region=ref.path("region").textValue();
            if(!json.valueToTree(expected.listingRef()).equals(item.path("listingRef"))
                    ||!expected.revision().equals(item.path("listingVersion").textValue())
                    ||!java.util.Objects.equals(region,item.path("regionRef").textValue()))throw conflict();
            var query=new ListingBuyerMatchRead.Query(region,criteria.path("budgetUpperYuan").textValue(),null,bedrooms,living,List.of(expected));
            // 当前授权与原在售/价格/版本/内容均复验，任一失败整个结果不返回，而非过滤成伪零。
            var reply=http?listing.readRecord(row.customer(),query,history):listing.read(row.customer(),query);
            if(reply.nextCursor()!=null||reply.items().size()!=1||!expected.listingRef().equals(reply.items().get(0).listingRef()))throw conflict();
            var current=reply.items().get(0);
            if(current.status()==ListingSourceStatus.NOT_ACCESSIBLE)throw denied();
            if(current.status()==ListingSourceStatus.UNAVAILABLE)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            if(history&&current.status()==ListingSourceStatus.STALE){
                var entry=availability.addObject().put("status","STALE");entry.set("listingRef",item.path("listingRef").deepCopy());continue;
            }
            if(current.status()!=ListingSourceStatus.CURRENT||current.snapshot()==null
                    ||!expected.revision().equals(current.snapshot().revision())
                    ||!expected.contentHash().equals(current.snapshot().contentHash()))throw conflict();
            var fresh=CustomerMatchingCandidateService.rank(List.of(CustomerMatchingCandidateService.candidate(current.snapshot(),criteria)),criteria)
                    .ranked().get(0).item(json);
            // 保留原观测时间，其他业务事实、理由和偏好分层必须精确相等。
            fresh.set("observedAt",item.path("observedAt"));
            if(!fresh.equals(item))throw conflict();
            if(history)availability.addObject().put("status","CURRENT").set("listingRef",item.path("listingRef").deepCopy());
        }
        return availability;
    }
    private String requestHash(Original original,JsonNode criteria){
        // 原请求及实际采用条件双摘要；即使规整后条件相同，也不能覆盖同键不同原输入。
        return AuthzCanonicalHash.bodyHash((original.requestFingerprint()+":"+criteriaHash(criteria))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    private void validateResult(JsonNode payload,String run,String message){
        var envelope=json.createObjectNode().put("schemaVersion","1.0").put("kind","RESULT")
                .put("messageId",payload.path("matchRecordId").asText()).put("workflowId",run).put("inReplyTo",message)
                .put("sourceAgent","customer-agent").put("targetAgent","supervisor")
                .put("action","customer.listings.match").put("contractVersion","1.0")
                .put("sentAt",payload.path("observedAt").asText()).put("status","SUCCEEDED");
        envelope.set("payload",payload);
        contracts.validateResponse("customer-agent","customer.listings.match","1.0",envelope);
    }
    private String criteriaHash(JsonNode criteria){
        return AuthzCanonicalHash.bodyHash(canonical(criteria).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    private JsonNode canonical(JsonNode node){
        if(node.isObject()){
            var out=json.createObjectNode();var keys=new java.util.TreeSet<String>();node.fieldNames().forEachRemaining(keys::add);
            for(String key:keys)out.set(key,canonical(node.get(key)));return out;
        }
        if(node.isArray()){var out=json.createArrayNode();node.forEach(value->out.add(canonical(value)));return out;}
        return node;
    }
    private JsonNode parse(String raw){try{return json.readTree(raw);}catch(Exception invalid){throw conflict();}}
    private static void requireId(String id){if(id==null||!id.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"))throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
