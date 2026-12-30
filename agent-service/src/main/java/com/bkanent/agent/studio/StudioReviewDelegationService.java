package com.bkanent.agent.studio;
import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.authorization.AgentExecutionBindingCoordinator;
import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.ReviewScopedDelegationRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import java.security.PublicKey;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** 现行Work真人明确的两项操作。只保存本工作回执元数据，报告与计划状态以原平台业务服务为准。 */
@Service
public final class StudioReviewDelegationService {
    private static final String PREPARE="REVIEW_SCOPED_PREPARE:",CONFIRM="REVIEW_SCOPED_CONFIRM:";
    private final StudioRepository repository;
    private final StudioWorkspaceService works;
    private final StudioJson studio;
    private final ObjectMapper mapper;
    private final OrchestrationStore original;
    private final AgentExecutionBindingCoordinator binder;
    private final ObjectProvider<ReviewScopedDelegationRpcService> targets;
    private final AgentAuthorizationProperties auth;
    private final boolean enabled;
    private final Map<String,PublicKey> targetKeys;
    public StudioReviewDelegationService(StudioRepository repository,StudioWorkspaceService works,StudioJson studio,ObjectMapper mapper,
            OrchestrationStore original,AgentExecutionBindingCoordinator binder,ObjectProvider<ReviewScopedDelegationRpcService> targets,
            AgentAuthorizationProperties auth,
            @Value("${agent.studio.review-delegation.enabled:false}") boolean enabled,
            @Value("${agent.studio.review-delegation.platform-key-id:}") String targetKeyId,
            @Value("${agent.studio.review-delegation.platform-public-key:}") String targetPublicKey){
        this.repository=repository;this.works=works;this.studio=studio;this.mapper=mapper;this.original=original;this.binder=binder;
        this.targets=targets;this.auth=auth;this.enabled=enabled;
        this.targetKeys=enabled&&!targetKeyId.isBlank()&&!targetPublicKey.isBlank()
                ?Map.of(targetKeyId,ServiceIdentityCrypto.decodePublicKey(targetPublicKey)):Map.of();
    }
    private record Anchor(String work,String run,String session,long context,long company,long storeOrg,long store){}
    boolean configured(){return enabled&&auth.isEnabled()&&!targetKeys.isEmpty()&&targets.getIfAvailable()!=null;}
    static boolean privateReceiptKind(String kind){return kind!=null&&(kind.startsWith(PREPARE)||kind.startsWith(CONFIRM)||StudioReviewGoalSource.SELECTION.equals(kind));}
    static String prepareKind(String review){return PREPARE+review;}
    static String confirmKind(String review){return CONFIRM+review;}
    private static void id(String id){if(id==null||!id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))throw StudioException.invalid("复盘事项编号无效");}
    private static AgentAuthorizationScope.Entry entry(String owner){
        var e=AgentAuthorizationScope.current();if(e==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        e.requireActor(owner);for(String p:List.of(ReviewScopedDelegation.WORK_READ,ReviewScopedDelegation.REVIEW_READ,ReviewScopedDelegation.REPORT))
            e.session().requirePermission(p);
        return e;
    }
    private Anchor anchor(String owner,String workId,Map<String,Object> work,String requestedRun){
        var e=entry(owner);var ids=e.session().context().businessIdentities();
        Long company=ids.get("COMPANY"),org=ids.get("ORG_STORE"),store=ids.get("STORE");
        if(company==null||org==null||store==null||company<=0||org<=0||store<=0)throw denied();
        var runs=requestedRun==null?repository.queryForList(
                "SELECT run_id,context_revision FROM studio_run WHERE work_id=? AND owner_id=? ORDER BY created_at_ms DESC,request_id DESC LIMIT 1",workId,owner)
            :repository.queryForList("SELECT run_id,context_revision FROM studio_run WHERE work_id=? AND owner_id=? AND run_id=?",workId,owner,requestedRun);
        if(runs.size()!=1)throw changed();
        String run=studio.text(runs.get(0).get("run_id")),session=studio.text(work.get("session_id"));
        long context=studio.number(work.get("context_revision"));
        original.assertOwner(run,owner);var request=original.originalRequest(run);
        if(!owner.equals(request.userId())||!session.equals(request.sessionId())||!workId.equals(request.context().get("workId"))
                ||context!=studio.number(runs.get(0).get("context_revision"))||context!=studio.number(request.context().get("contextRevision")))throw changed();
        return new Anchor(workId,run,session,context,company,org,store);
    }
    private boolean sameScope(Map<String,Object> meta,Anchor a,String reviewId,String owner){
        return reviewId.equals(meta.get("reviewId"))&&owner.equals(meta.get("actor"))&&a.session().equals(meta.get("sessionId"))
                &&a.context()==studio.number(meta.get("contextRevision"))&&a.company()==studio.number(meta.get("company"))
                &&a.store()==studio.number(meta.get("store"))&&a.storeOrg()==studio.number(meta.get("storeOrg"));
    }
    private Map<String,Object> meta(Map<String,Object> row){return studio.read(studio.text(row.get("receipt_json")));}
    private Map<String,Object> prepared(String owner,Anchor current,String reviewId){
        // 只查本人原Work及指定复盘的最后实际准备回执，不猜工作台历史计划的来源。
        var rows=repository.queryForList("SELECT receipt_json FROM studio_command WHERE owner_id=? AND work_id=? AND kind=? AND status='COMPLETED' ORDER BY created_at_ms DESC,request_id DESC LIMIT 1",
                owner,current.work(),PREPARE+reviewId);
        if(rows.isEmpty())return null;var p=meta(rows.get(0));
        return sameScope(p,current,reviewId,owner)?p:null;
    }
    public Map<String,Object> selection(String owner,String workId){
        id(workId);if(!configured())throw StudioException.missing();
        var work=repository.work(owner,workId,false);var s=StudioReviewGoalSource.selection(repository,studio,owner,workId);
        if(s==null)throw StudioException.missing();
        try{
            s.requireMatches(s.review(),studio.text(work.get("session_id")),studio.number(work.get("context_revision")),entry(owner));
            anchor(owner,workId,work,s.run());
        }catch(AuthzException|StudioException inaccessible){throw StudioException.missing();}
        // 这只是用户明确选择过的对象指针。当前状态和版本必须由原复盘工作台读取，不从这里推断。
        return Map.of("type","REVIEW","id",s.review(),"version",s.version(),"state","PENDING_SOURCE_VERIFICATION","runId",s.run());
    }
    public Map<String,Object> availability(String owner,String workId,String reviewId){
        id(workId);id(reviewId);var work=repository.work(owner,workId,false);
        var result=new LinkedHashMap<String,Object>();result.put("enabled",enabled);result.put("canPrepare",false);result.put("canConfirm",false);
        result.put("workId",workId);result.put("reviewId",reviewId);result.put("contextRevision",studio.number(work.get("context_revision")));result.put("prepared",null);
        if(!configured())return result;
        try{
            var selection=StudioReviewGoalSource.checkSelected(repository,studio,owner,workId,work,reviewId);
            var a=anchor(owner,workId,work,selection==null?null:selection.run());var e=entry(owner);var ctx=e.session().context();var perms=e.session().snapshot().permissions();
            boolean write=AuthzOperationPolicy.allows(ReviewScopedDelegation.WRITE,ctx.allowedOperations(),perms);
            boolean confirm=AuthzOperationPolicy.allows(ReviewScopedDelegation.CONFIRM,ctx.allowedOperations(),perms);
            result.put("canPrepare",write);result.put("canConfirm",confirm);
            var p=prepared(owner,a,reviewId);
            if(p!=null){anchor(owner,workId,work,studio.text(p.get("runId")));result.put("prepared",Map.of(
                    "prepareRequestId",p.get("requestId"),"planVersion",p.get("planVersion"),"parameterHash",p.get("parameterHash")));}
        }catch(AuthzException|StudioException unavailable){result.put("canPrepare",false);result.put("canConfirm",false);result.put("prepared",null);}
        return result;
    }
    public Map<String,Object> prepare(String owner,String workId,String reviewId,byte[] body){return execute(owner,workId,reviewId,ReviewScopedDelegation.WRITE,body);}
    public Map<String,Object> confirm(String owner,String workId,String reviewId,byte[] body){return execute(owner,workId,reviewId,ReviewScopedDelegation.CONFIRM,body);}
    private Map<String,Object> execute(String owner,String workId,String reviewId,String op,byte[] body){
        id(workId);id(reviewId);if(!configured())throw StudioException.unavailable("对话复盘受限委托尚未开放");
        try{
            var input=ReviewDelegationCommand.parse(mapper,op,body);String hash=AuthzCanonicalHash.bodyHash(body);
            if(input.requestId().startsWith("v3.internal.")||input instanceof ReviewDelegationCommand.Confirm c&&c.prepareRequestId().startsWith("v3.internal."))
                throw StudioException.invalid("不能使用内部指令编号");
            return repository.transaction(()->{
                var e=entry(owner);e.session().requirePermission(op);var work=repository.work(owner,workId,true);
                if(input.expectedContextRevision()!=studio.number(work.get("context_revision")))throw changed();
                var selected=StudioReviewGoalSource.checkSelected(repository,studio,owner,workId,work,reviewId);
                if(selected!=null&&input instanceof ReviewDelegationCommand.Prepare p&&p.expectedMatterVersion()!=selected.version())throw changed();
                String kind=(ReviewScopedDelegation.WRITE.equals(op)?PREPARE:CONFIRM)+reviewId;
                var existing=repository.command(owner,workId,input.requestId());
                if(existing!=null&&(!kind.equals(existing.get("kind"))||!hash.equals(existing.get("request_hash"))))
                    throw StudioException.conflict("COMMAND_CONFLICT","同一请求编号不能用于不同复盘操作");
                Map<String,Object> previous=existing==null?null:meta(existing);Map<String,Object> prep=null;
                String run=previous==null?(selected==null?null:selected.run()):studio.text(previous.get("runId"));
                if(selected!=null){
                    var confirmations=repository.queryForList("SELECT request_id FROM studio_command WHERE owner_id=? AND work_id=? AND kind=? AND status='COMPLETED'",owner,workId,confirmKind(reviewId));
                    if(!confirmations.isEmpty()&&(confirmations.size()!=1||!confirmations.get(0).get("request_id").equals(input.requestId())||!(input instanceof ReviewDelegationCommand.Confirm)))
                        throw changed();
                }
                if(input instanceof ReviewDelegationCommand.Confirm c){
                    var row=repository.command(owner,workId,c.prepareRequestId());
                    if(row==null||!(PREPARE+reviewId).equals(row.get("kind"))||!"COMPLETED".equals(row.get("status")))throw denied();
                    prep=meta(row);run=studio.text(prep.get("runId"));
                    if(c.expectedPlanVersion()!=studio.number(prep.get("planVersion"))||!c.parameterHash().equals(prep.get("parameterHash")))throw changed();
                }
                if(selected!=null&&!selected.run().equals(run))throw changed();
                var a=anchor(owner,workId,work,run);
                if(previous!=null&&!sameScope(previous,a,reviewId,owner)||prep!=null&&!sameScope(prep,a,reviewId,owner))throw changed();
                var intent=new ReviewScopedDelegation.Intent(op,owner,a.company(),a.storeOrg(),a.store(),workId,a.run(),a.session(),reviewId,input.requestId(),hash);
                binder.bindScopedReview(intent);
                var bound=new AuthzResponse(e.session().snapshot(),e.session().context(),e.session().freshness());
                String credential=e.requireVerifiedCredentialDigest();
                var originalBinding=e.binding();var execution=e.executionBinding();
                if(execution==null)throw denied();
                long until=Math.min(originalBinding.expiresAtEpochSecond(),Math.min(execution.expiresAtEpochSecond(),
                        Math.min(AuthzDeadlines.effectiveDeadline(e.response().context(),e.response().snapshot(),e.response().freshness()),
                                AuthzDeadlines.effectiveDeadline(bound.context(),bound.snapshot(),bound.freshness()))));
                var agentProof=ReviewScopedDelegation.sign(ReviewScopedDelegation.AGENT,ReviewScopedDelegation.TARGET,
                        ReviewScopedDelegation.requestDigest(intent,originalBinding,e.response(),execution,bound),until,
                        auth.getKeyId(),auth.signingKey(),Instant.now());
                var call=new ReviewScopedDelegation.Admission(intent,originalBinding,credential,e.response(),execution,bound,agentProof);
                var target=targets.getIfAvailable();if(target==null)throw unavailable();
                final ReviewScopedDelegationRpcService.Reply reply;
                try{reply=input instanceof ReviewDelegationCommand.Prepare?target.prepare(call,body):target.confirm(call,body);}
                catch(AuthzException denied){throw denied;}catch(RuntimeException failed){throw unavailable();}
                if(reply==null)throw unavailable();reply.verify(call,targetKeys,Instant.now());
                e.requireActor(owner);e.session().requirePermission(op);
                JsonNode result;try{result=mapper.readTree(reply.resultJson());}catch(Exception malformed){throw unavailable();}
                var metadata=new LinkedHashMap<String,Object>();metadata.put("reviewId",reviewId);metadata.put("actor",owner);
                metadata.put("company",a.company());metadata.put("storeOrg",a.storeOrg());metadata.put("store",a.store());
                metadata.put("runId",a.run());metadata.put("sessionId",a.session());metadata.put("contextRevision",a.context());
                metadata.put("domainRequestId",intent.domainRequestId());
                var response=new LinkedHashMap<String,Object>();response.put("workId",workId);response.put("reviewId",reviewId);response.put("requestId",input.requestId());
                if(input instanceof ReviewDelegationCommand.Prepare p){
                    validatePlan(result,p,reviewId,owner);metadata.put("planVersion",result.path("version").intValue());
                    metadata.put("parameterHash",result.path("parameterHash").asText());
                    if(selected!=null){
                        metadata.put("matterVersion",p.expectedMatterVersion());metadata.put("preparedActionCount",p.actions().size());
                        metadata.put("preparedResultDigest",AuthzCanonicalHash.bodyHash(reply.resultJson().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                    }
                    response.put("plan",result);
                }else if(input instanceof ReviewDelegationCommand.Confirm c){
                    validateConfirmation(result,c,intent);metadata.put("planVersion",c.expectedPlanVersion());metadata.put("parameterHash",c.parameterHash());
                    metadata.put("prepareRequestId",c.prepareRequestId());
                    if(selected!=null){
                        if(studio.number(prep.get("matterVersion"))!=selected.version()||studio.number(prep.get("preparedActionCount"))!=result.path("actions").size())throw unavailable();
                        metadata.put("confirmedActionCount",result.path("actions").size());
                        metadata.put("confirmedResultDigest",AuthzCanonicalHash.bodyHash(reply.resultJson().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                    }
                    response.put("prepareRequestId",c.prepareRequestId());response.put("receipt",result);
                }
                if(previous!=null){
                    for(String field:metadata.keySet())
                        if(!sameMetadata(previous.get(field),metadata.get(field)))throw changed();
                }else works.recordReceipt(owner,workId,input.requestId(),hash,kind,"COMPLETED",metadata);
                return response;
            });
        }catch(AuthzException denied){throw new StudioException(org.springframework.http.HttpStatus.valueOf(denied.code().httpStatus()),
                denied.code().name(),"本次复盘未确认：原工作、当前授权或业务来源无法核实，请按原请求核对");}
    }
    private boolean sameMetadata(Object a,Object b){
        if(a instanceof Number&&b instanceof Number)return studio.number(a)==studio.number(b);
        return Objects.equals(a,b);
    }
    private static void validatePlan(JsonNode p,ReviewDelegationCommand.Prepare input,String reviewId,String owner){
        var actions=p.path("actions");
        if(!reviewId.equals(p.path("reviewId").asText())||!owner.equals(p.path("createdByActorId").asText())
                ||!p.path("version").isIntegralNumber()||p.path("version").asInt()<1
                ||p.path("diagnosisRevision").asInt()!=input.expectedDiagnosisRevision()||!"PENDING".equals(p.path("status").asText())
                ||p.path("legacyHistoryOnly").asBoolean(true)||!p.path("parameterHash").asText().matches("[a-f0-9]{64}")
                ||!p.path("sourceRevisions").isArray()||p.path("sourceRevisions").isEmpty()||!actions.isArray()||actions.size()!=input.actions().size())throw unavailable();
        for(int i=0;i<actions.size();i++){
            var actual=actions.get(i);var wanted=input.actions().get(i);
            try{
                if(!wanted.description().strip().equals(actual.path("description").asText())||wanted.ownerActorId()!=actual.path("ownerActorId").asLong()
                        ||!wanted.dueAt().truncatedTo(ChronoUnit.MILLIS).equals(Instant.parse(actual.path("dueAt").asText())))throw unavailable();
            }catch(java.time.DateTimeException invalid){throw unavailable();}
        }
    }
    private static void validateConfirmation(JsonNode r,ReviewDelegationCommand.Confirm c,ReviewScopedDelegation.Intent intent){
        var actions=r.path("actions");
        if(!intent.reviewId().equals(r.path("reviewId").asText())||!intent.actor().equals(r.path("confirmedByActorId").asText())
                ||!intent.domainRequestId().equals(r.path("requestId").asText())||r.path("planVersion").asInt()!=c.expectedPlanVersion()
                ||!c.parameterHash().equals(r.path("parameterHash").asText())||!actions.isArray()||actions.isEmpty()||actions.size()>12)throw unavailable();
        for(var action:actions)if(!intent.reviewId().equals(action.path("reviewId").asText())||action.path("planVersion").asInt()!=c.expectedPlanVersion()
                ||action.path("actionId").asText().isBlank()||action.path("legacyHistoryOnly").asBoolean(true))throw unavailable();
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static StudioException changed(){return StudioException.conflict("REVIEW_SCOPE_OR_PLAN_CHANGED","复盘工作、原准备计划或授权已有变化，本次未确认");}
    private static StudioException unavailable(){return StudioException.unavailable("复盘委托未能核实真实结果，请使用原请求号核对或重试，不重新执行其它操作");}
}
