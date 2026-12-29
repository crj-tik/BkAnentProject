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

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.bkanent.customer.service.CustomerProjectMatchScope projects;
    private CustomerDemandRuntimeService runtime;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private com.bkanent.customer.service.CustomerTransferredHistoryAccess transferredAccess;

    /** 正式全域交接读取同一买方原源的业务事实，不使用原作者身份、旧会话或个人Memory。 */
    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public ObjectNode readTransferredMatches(long source,String cursor,int limit){
        if(limit<1||limit>10)throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        Long before=null;String beforeId=null;
        if(cursor!=null){
            if(!cursor.matches("[1-9][0-9]{0,18}:match-[0-9a-f-]{36}"))throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
            try{before=Long.parseLong(cursor.substring(0,cursor.indexOf(':')));beforeId=cursor.substring(cursor.indexOf(':')+1);}
            catch(NumberFormatException invalid){throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
        }
        if(transferredAccess==null)throw denied();
        var action=com.bkanent.customer.service.CustomerTransferredHistoryAccess.Action.MATCHES;
        var scope=transferredAccess.requireProfile(source,action);
        if(management.requireMatchRecordRole(source)!=scope.roleVersion())throw conflict();
        record Located(Row row,String actor,String run,String session,long recorded){}
        var records=jdbc.query("""
            SELECT record_id,company_id,task_id,message_id,idempotency_key,customer_id,role_version,request_hash,result_json,refs_json,
                   actor_id,run_id,session_id,created_at_ms FROM customer_match_record r
            WHERE customer_id=? AND company_id=? AND NOT EXISTS (SELECT 1 FROM customer_project_match_binding b WHERE b.record_id=r.record_id)
              AND (? IS NULL OR created_at_ms<? OR (created_at_ms=? AND record_id<?))
            ORDER BY created_at_ms DESC,record_id DESC LIMIT ?
            """,(rs,n)->new Located(new Row(rs.getString(1),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getString(5),
                        rs.getLong(6),rs.getLong(7),rs.getString(8),parse(rs.getString(9)),parse(rs.getString(10))),
                        rs.getString(11),rs.getString(12),rs.getString(13),rs.getLong(14)),
                        source,scope.company(),before,before,before,beforeId,limit+1);
        var out=json.createObjectNode().put("sourceProfileId",Long.toString(source)).put("roleVersion",Long.toString(scope.roleVersion()));
        var items=out.putArray("items");out.putNull("nextCursor");
        for(var located:records.stream().limit(limit).toList()){
            var row=located.row();
            requireId(located.actor());requireId(located.run());requireId(located.session());
            if(row.customer()!=source||row.company()!=scope.company()||row.roleVersion()<1||row.roleVersion()>scope.roleVersion()
                    ||located.recorded()<=0)throw conflict();
            // 当前新负责人独立读Listing真源，沿用历史可用/过时/无权判定。
            var availability=check(row,true,located.run(),true);
            var item=items.addObject().put("recordId",row.id()).put("originalActor",located.actor())
                    .put("sourceRunId",located.run()).put("sourceSessionId",located.session()).put("roleVersion",Long.toString(row.roleVersion()))
                    .put("observedAt",row.result().path("observedAt").textValue()).put("outcome",row.result().path("outcome").textValue())
                    .put("demandHash",row.result().path("demandHash").textValue()).putNull("baselineDemandVersion");
            var criteria=(ObjectNode)row.result().path("effectiveCriteria").deepCopy();
            for(var ref:criteria.path("provenanceRefs"))if(ref.asText().startsWith("runtime:"))
                item.put("baselineDemandVersion",Long.toString(com.bkanent.common.a2a.workflow.MatchingDemandRuntime.reference(criteria).baseline()));
            // 仅审计引用和正式业务条件；不把原运行内部来源链、消息或完整原回执输入交给新经办。
            criteria.remove("provenanceRefs");item.set("effectiveCriteria",criteria);
            item.set("matches",row.result().path("matches").deepCopy());item.set("candidateAvailability",availability);
            if(row.result().has("reason"))item.put("zeroReason",row.result().path("reason").textValue());
        }
        if(records.size()>limit){var last=records.get(limit-1);out.put("nextCursor",last.recorded()+":"+last.row().id());}
        if(management.requireMatchRecordRole(source)!=scope.roleVersion())throw conflict();
        transferredAccess.requireUnchanged(scope,action);
        return out;
    }
    /** 只走精确已绑定记录；核权不要求接手人拥有整个原买方档，但始终要求本人是此关系当前经办。 */
    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public ObjectNode readProjectHistory(long relation,String cursor,int limit){
        if(projects==null)throw denied();
        var scope=projects.read(relation);
        if(limit<1||limit>10)throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        Long before=null;String pivot=null;
        if(cursor!=null){
            if(!cursor.matches("[1-9][0-9]{0,18}:match-[0-9a-f-]{36}"))throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
            try{before=Long.parseLong(cursor.substring(0,cursor.indexOf(':')));pivot=cursor.substring(cursor.indexOf(':')+1);}
            catch(NumberFormatException bad){throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
        }
        record Hit(Row row,String run,String actor,long instant,String session){}
        var hits=jdbc.query("""
            SELECT r.record_id,r.company_id,r.task_id,r.message_id,r.idempotency_key,r.customer_id,r.role_version,
                   r.request_hash,r.result_json,r.refs_json,r.run_id,r.actor_id,r.created_at_ms,r.session_id
              FROM customer_project_match_binding b JOIN customer_match_record r ON r.record_id=b.record_id
             WHERE b.relation_id=? AND b.project_key=? AND b.relation_version<=?
               AND r.company_id=? AND r.customer_id=? AND (? IS NULL OR r.created_at_ms<? OR (r.created_at_ms=? AND r.record_id<?))
             ORDER BY r.created_at_ms DESC,r.record_id DESC LIMIT ?
            """,(rs,n)->new Hit(new Row(rs.getString(1),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getString(5),
                   rs.getLong(6),rs.getLong(7),rs.getString(8),parse(rs.getString(9)),parse(rs.getString(10))),
                   rs.getString(11),rs.getString(12),rs.getLong(13),rs.getString(14)),relation,scope.projectKey(),scope.version(),
                   scope.company(),scope.source(),before,before,before,pivot,limit+1);
        var out=json.createObjectNode().put("relationId",Long.toString(relation)).put("relationVersion",Long.toString(scope.version()));
        var items=out.putArray("items");out.putNull("nextCursor");
        for(var hit:hits.stream().limit(limit).toList()){
            var row=hit.row();var raw=row.result();
            var availability=check(row,true,hit.run(),true,scope.projectKey());
            var conditions=(ObjectNode)raw.path("effectiveCriteria").deepCopy();
            conditions.remove("provenanceRefs");
            var item=items.addObject().put("recordId",row.id()).put("originalActor",hit.actor()).put("observedAt",raw.path("observedAt").textValue())
                .put("outcome",raw.path("outcome").textValue()).putNull("demandVersion");
            item.set("matches",raw.path("matches"));item.set("candidateAvailability",availability);item.set("effectiveCriteria",conditions);
            // 只承接该次明确结束新建的版本。绝不输出全档快照中沿用的其他条件、个人偏好或原会话。
            var versions=jdbc.query("""
                SELECT v.demand_version,v.snapshot_json,v.snapshot_hash,k.result_json FROM customer_demand_commit_receipt k
                JOIN customer_demand_revision v ON v.customer_id=k.customer_id AND v.demand_version=k.demand_version
                 AND v.previous_version=k.baseline_version AND v.actor_id=k.actor_id AND v.source_kind='CONVERSATION_FINALIZE'
                WHERE k.actor_id=? AND k.company_id=? AND k.source_run_id=? AND k.session_id=? AND k.customer_id=?
                """,(rs,n)->{
                    var snap=parse(rs.getString(2));var receipt=parse(rs.getString(4));long version=rs.getLong(1);
                    if(!AuthzCanonicalHash.bodyHash(snap.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)).equals(rs.getString(3))
                            ||version!=receipt.path("demandVersion").longValue()||!"UPDATED".equals(receipt.path("outcome").asText()))throw conflict();
                    var filtered=json.createObjectNode();conditions.fields().forEachRemaining(e->{
                        var stored=snap.path(e.getKey());var wanted=e.getValue();
                        if(wanted.isObject()){
                            var subset=filtered.putObject(e.getKey());wanted.fields().forEachRemaining(k->{
                                if(!k.getValue().equals(stored.path(k.getKey())))throw conflict();
                                subset.set(k.getKey(),stored.get(k.getKey()));
                            });
                        }else{if(!wanted.equals(stored))throw conflict();filtered.set(e.getKey(),stored);}
                    });
                    return json.createObjectNode().put("version",Long.toString(version)).set("fields",filtered);
                },hit.actor(),scope.company(),hit.run(),hit.session(),scope.source());
            if(versions.size()>1)throw conflict();
            if(!versions.isEmpty()){
                var first=(JsonNode)versions.get(0);item.put("demandVersion",first.path("version").textValue()).set("formalDemand",first.path("fields"));
            }
        }
        if(hits.size()>limit){var last=hits.get(limit-1);out.put("nextCursor",last.instant()+":"+last.row().id());}
        if(!scope.equals(projects.read(relation)))throw conflict();
        return out;
    }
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
        requireSame(row,original,id,version,criteria);requireProjectReplay(row.id(),invocation.project());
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
        // 与原记录同事务锁定楼盘关系；归属已变更则整次匹配不能成功。
        var project=invocation.project()==null?null:projects.workflow(id,invocation.project(),true);
        var existing=find(original.actor(),original.run(),original.session());
        if(existing!=null){
            requireSame(existing,original,id,version,criteria);requireProjectReplay(existing.id(),invocation.project());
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
            requireSame(winner,original,id,version,criteria);requireProjectReplay(winner.id(),invocation.project());
            check(winner,false,original.run());assertWorkflowRole(id,version);
            return new CustomerMatchingWorkflowHandler.Completion(winner.result(),true);
        }
        if(project!=null&&jdbc.update("""
            INSERT INTO customer_project_match_binding(record_id,relation_id,relation_version,project_key,binding_ref)
            VALUES(?,?,?,?,?)
            """,recordId,project.relation(),project.version(),project.projectKey(),project.binding())!=1)throw conflict();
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
        var bindings=jdbc.query("SELECT relation_id,relation_version,project_key,binding_ref FROM customer_project_match_binding WHERE record_id=?",
                (rs,n)->new Object[]{rs.getLong(1),rs.getLong(2),rs.getString(3),rs.getString(4)},row.id());
        if(bindings.size()>1)throw conflict();
        com.bkanent.customer.service.CustomerProjectMatchScope.Stamp project=null;
        if(!bindings.isEmpty()){
            if(projects==null)throw denied();
            var binding=bindings.get(0);project=projects.read((Long)binding[0]);
            if(project.source()!=row.customer()||project.version()!=(Long)binding[1]||!project.projectKey().equals(binding[2])
                    ||!project.binding().equals(binding[3]))throw conflict();
        }
        check(row,true,run,false,project==null?null:project.projectKey());
        if(project!=null&&!project.equals(projects.read(project.relation())))throw conflict();
        if(management.requireMatchRecordRole(row.customer())!=row.roleVersion())throw conflict();
        AuthzRequestScope.requireCurrent();
        return row.result();
    }

    /** 两套新选择只复核原正式条件及楼盘经办，不要求未选推荐房源仍在售。 */
    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public RecommendationSelectionSource.CustomerCriteria comparisonCriteria(RecommendationSelectionSource.CustomerQuery query){
        return comparisonCriteria(query,false);
    }
    /** 历史仅复核原匹配记录与当前项目经办，不需要重新生成权限，不返回任何当前买方条件。 */
    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public boolean comparisonHistory(RecommendationSelectionSource.CustomerQuery query){
        comparisonCriteria(query,true);return true;
    }
    private RecommendationSelectionSource.CustomerCriteria comparisonCriteria(RecommendationSelectionSource.CustomerQuery query,boolean history){
        requireId(query.runId());requireId(query.sessionId());
        var ctx=AuthzRequestScope.requireCurrent().context();
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("customer.match.all")?"customer.match.all":"customer.match.own");
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("customer.read.all")?"customer.read.all":"customer.read");
        AuthzRequestScope.requireOperation(AuthzRequestScope.hasOperation("listing.read.all")?"listing.read.all":"listing.read");
        AuthzRequestScope.requireOperation(history?"compare.report.read.own":"compare.report.create");
        var row=find(ctx.actorId(),query.runId(),query.sessionId());
        if(row==null||ctx.companyId()==null||row.company()!=ctx.companyId()||!row.id().equals(query.recordId())
                ||!Long.toString(row.customer()).equals(query.customerId()))throw denied();
        if(projects==null||management.requireMatchRecordRole(row.customer())!=row.roleVersion())throw conflict();
        var expected=new com.bkanent.customer.service.CustomerProjectMatchScope.Selection(query.relationId(),query.relationVersion(),query.bindingRef());
        requireProjectReplay(row.id(),expected);
        var project=projects.read(query.relationId());
        if(project.source()!=row.customer()||project.company()!=row.company()||project.version()!=query.relationVersion()
                ||!project.binding().equals(query.bindingRef()))throw conflict();
        var result=row.result();var criteria=result.path("effectiveCriteria");
        if(!row.id().equals(result.path("matchRecordId").textValue())||!query.customerId().equals(result.path("customerId").textValue())
                ||!query.criteriaHash().equals(result.path("demandHash").textValue())||!query.criteriaHash().equals(criteriaHash(criteria)))throw conflict();
        validateResult(result,query.runId(),row.message());
        MatchingHardCriteria.requireCompletedMatches(criteria,result);
        if(!project.equals(projects.read(query.relationId()))||management.requireMatchRecordRole(row.customer())!=row.roleVersion())throw conflict();
        AuthzRequestScope.requireCurrent();
        return new RecommendationSelectionSource.CustomerCriteria(criteria.toString(),project.projectKey());
    }

    /** 正式重新生成：只读取当前正式版本中可证明属于原确切楼盘关系的条件，不继承原运行或整档其他项目。 */
    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public RecommendationSelectionSource.CustomerCriteria comparisonRegenerationCriteria(RecommendationSelectionSource.CustomerQuery query){
        var original=comparisonCriteria(query,false);
        var ctx=AuthzRequestScope.requireCurrent().context();
        long customer=Long.parseLong(query.customerId());
        if(demands==null||projects==null)throw conflict();
        var project=projects.read(query.relationId());
        var current=demands.published(customer);
        long role=management.requireMatchRecordRole(customer);
        if(current==null||!original.projectKey().equals(project.projectKey())||project.source()!=customer
                ||project.version()!=query.relationVersion()||!project.binding().equals(query.bindingRef()))throw conflict();
        // 最新正式指针与同一关系的真实结束回执必须相交；无归属证据或整档已变为其他项目时拒绝，而不猜旧条件。
        record Confirmed(String record,String run,String message,JsonNode match,String closure,long baseline,long revision,JsonNode receipt,JsonNode refs){}
        var rows=jdbc.query("""
            SELECT r.record_id,r.run_id,r.message_id,r.result_json,k.closure_id,k.baseline_version,
                   k.runtime_revision,k.result_json,k.source_refs_json
            FROM customer_demand_commit_receipt k
            JOIN customer_match_record r ON r.customer_id=k.customer_id AND r.company_id=k.company_id
             AND r.actor_id=k.actor_id AND r.run_id=k.source_run_id AND r.session_id=k.session_id AND r.role_version=k.role_version
            JOIN customer_project_match_binding b ON b.record_id=r.record_id
            WHERE k.customer_id=? AND k.company_id=? AND k.actor_id=? AND k.role_version=?
             AND k.demand_version=? AND b.relation_id=? AND b.relation_version=? AND b.project_key=? AND b.binding_ref=?
            ORDER BY k.recorded_at_ms DESC,k.closure_id DESC LIMIT 1
            """,(rs,n)->new Confirmed(rs.getString(1),rs.getString(2),rs.getString(3),parse(rs.getString(4)),
                rs.getString(5),rs.getLong(6),rs.getLong(7),parse(rs.getString(8)),parse(rs.getString(9))),
            customer,project.company(),ctx.actorId(),role,current.version(),project.relation(),project.version(),project.projectKey(),project.binding());
        if(rows.size()!=1)throw conflict();
        var confirmed=rows.get(0);var effective=confirmed.match().path("effectiveCriteria");var receipt=confirmed.receipt();
        if(!confirmed.record().equals(confirmed.match().path("matchRecordId").asText())
                ||!query.customerId().equals(confirmed.match().path("customerId").asText())
                ||!criteriaHash(effective).equals(confirmed.match().path("demandHash").asText())
                ||!confirmed.closure().equals(receipt.path("closureId").asText())||!query.customerId().equals(receipt.path("customerId").asText())
                ||receipt.path("demandVersion").asLong()!=current.version()
                ||!("UPDATED".equals(receipt.path("outcome").asText())&&current.version()==confirmed.baseline()+1
                     &&receipt.path("previousDemandVersion").asLong()==confirmed.baseline()
                    ||"UNCHANGED".equals(receipt.path("outcome").asText())&&current.version()==confirmed.baseline())
                ||!confirmed.refs().equals(effective.path("provenanceRefs")))throw conflict();
        var runtimeRef=com.bkanent.common.a2a.workflow.MatchingDemandRuntime.reference(effective);
        if(runtimeRef.role()!=role||runtimeRef.baseline()!=confirmed.baseline()||runtimeRef.revision()!=confirmed.revision())throw conflict();
        validateResult(confirmed.match(),confirmed.run(),confirmed.message());
        MatchingHardCriteria.requireCompletedMatches(effective,confirmed.match());
        var criteria=json.createObjectNode();
        for(String field:List.of("regionRefs","budgetUpperYuan","exactLayout","preferredLayout","preferredArea")){
            var selected=effective.get(field);
            if(selected==null||selected.isNull())continue; // 未在本项目明确确认的字段不能从整档补入。
            var fact=current.snapshot().path(field);
            if(selected.isObject()){
                var subset=criteria.putObject(field);
                if(!fact.isObject())throw conflict();
                var parts=selected.fields();while(parts.hasNext()){
                    var value=parts.next();var actual=fact.path(value.getKey());
                    if(!sameFormalFact(value.getValue(),actual))throw conflict();
                    subset.set(value.getKey(),actual.deepCopy());
                }
            }else{
                if(!sameFormalFact(selected,fact))throw conflict();
                criteria.set(field,fact.deepCopy());
            }
        }
        var normalized=MatchingHardCriteria.normalizePartial(json,criteria);
        if(!MatchingHardCriteria.missing(normalized).isEmpty())throw conflict();
        for(var region:normalized.path("regionRefs"))if(!MatchingHardCriteria.preciseRegion(region.textValue()))throw conflict();
        // 正式业务指针独立于原运行态标记，且不向工作台复制正式客户条件。
        normalized.putArray("provenanceRefs").add("formal-demand:"+current.version()+":"+current.hash());
        var latest=demands.published(customer);
        if(latest==null||latest.version()!=current.version()||!latest.hash().equals(current.hash())
                ||!project.equals(projects.read(query.relationId()))||management.requireMatchRecordRole(customer)!=role)throw conflict();
        AuthzRequestScope.requireCurrent();
        return new RecommendationSelectionSource.CustomerCriteria(normalized.toString(),project.projectKey());
    }
    private static boolean sameFormalFact(JsonNode first,JsonNode second){
        return first.equals((a,b)->a.isNumber()&&b.isNumber()?a.decimalValue().compareTo(b.decimalValue()):a.equals(b)?0:1,second);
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
    /** 即使原运行与查询条件相同，也不能把第一次的全档/其他楼盘结果重挂到新关系。 */
    private void requireProjectReplay(String record,com.bkanent.customer.service.CustomerProjectMatchScope.Selection expected){
        if(projects==null&&expected==null)return;
        var actual=jdbc.query("SELECT relation_id,relation_version,binding_ref FROM customer_project_match_binding WHERE record_id=?",
            (rs,n)->new com.bkanent.customer.service.CustomerProjectMatchScope.Selection(rs.getLong(1),rs.getLong(2),rs.getString(3)),record);
        if(actual.size()>1||!java.util.Objects.equals(actual.isEmpty()?null:actual.get(0),expected))throw conflict();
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
        return check(row,http,run,history,null);
    }
    private com.fasterxml.jackson.databind.node.ArrayNode check(Row row,boolean http,String run,boolean history,String projectKey){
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
            var query=new ListingBuyerMatchRead.Query(region,criteria.path("budgetUpperYuan").textValue(),null,bedrooms,living,List.of(expected),projectKey);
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
        return com.bkanent.common.a2a.workflow.MatchingCandidateProjection.criteriaHash(criteria);
    }
    private JsonNode parse(String raw){try{return json.readTree(raw);}catch(Exception invalid){throw conflict();}}
    private static void requireId(String id){if(id==null||!id.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"))throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
