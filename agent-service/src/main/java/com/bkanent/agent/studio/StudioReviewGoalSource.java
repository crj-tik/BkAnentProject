package com.bkanent.agent.studio;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.orchestration.ToolLoopState;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.ReviewScopedDelegation;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 选中事项只是待核验锚；原平台确认回执是不可变历史事实，不把待确认或模型文案当完成。 */
@Component
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public final class StudioReviewGoalSource implements StudioConversationEvents.GoalSource {
    public static final String GOAL="REVIEW_PLAN_CONFIRM";
    public static final String SELECTION="REVIEW_V3_SELECTION";
    static final String INTERNAL_PREFIX="v3.internal.review:";
    private static final String ID="[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private final StudioRepository db;
    private final StudioJson json;
    private final StudioReviewDelegationService delegation;
    public StudioReviewGoalSource(StudioRepository db,StudioJson json,StudioReviewDelegationService delegation){
        this.db=db;this.json=json;this.delegation=delegation;
    }
    public static boolean eligible(String instruction,List<Map<String,Object>> refs){
        if(instruction==null||refs.size()!=1)return false;
        var ref=refs.get(0);
        return "REVIEW".equals(ref.get("type"))&&ref.get("id") instanceof String s&&s.matches(ID)
            &&ref.get("version") instanceof Number n&&n.longValue()>0
            &&instruction.strip().matches("(?:请(?:你)?(?:帮我)?|麻烦(?:你)?(?:帮我)?|帮我)?(?:为|对)?(?:这份|这项|本次|选中的|已选的|当前)?(?:经营)?复盘(?:事项)?(?:拟定|拟订|制定|准备)(?:行动)?计划(?:并由我确认)?[。！!]?");
    }
    public void requireAllowed(String owner){
        if(!delegation.configured())throw StudioException.unavailable("原复盘受限委托未开放，本次没有办理");
        var e=entry(owner);e.session().requirePermission(ReviewScopedDelegation.WRITE);
        requireScope(e);
    }
    private static AgentAuthorizationScope.Entry entry(String owner){
        var e=AgentAuthorizationScope.current();
        if(e==null)throw StudioException.missing();
        e.requireActor(owner);
        for(var permission:List.of(ReviewScopedDelegation.WORK_READ,ReviewScopedDelegation.REVIEW_READ,ReviewScopedDelegation.REPORT))
            e.session().requirePermission(permission);
        return e;
    }
    private static void requireScope(AgentAuthorizationScope.Entry entry){
        var scope=entry.session().context().businessIdentities();
        for(var name:List.of("COMPANY","ORG_STORE","STORE"))
            if(scope.getOrDefault(name,0L)<=0)throw StudioException.missing();
    }
    /** 调用方尚未验证复盘真源，不往已核引用目录/模型/工作正文写入业务事实。 */
    public void register(String owner,String cid,String request,Map<String,Object> receipt,Map<String,Object> explicit){
        requireAllowed(owner);
        if(!"REVIEW".equals(explicit.get("type"))||!(explicit.get("id") instanceof String s)||!s.matches(ID)
            ||!(explicit.get("version") instanceof Number n)||n.longValue()<1)throw changed();
        String work=json.required(receipt.get("workId"),"原工作编号",64),
                run=json.required(receipt.get("runId"),"原运行编号",128);
        var w=db.work(owner,work,false);
        var rows=db.queryForList("""
            SELECT r.context_revision FROM studio_v3_work_link l JOIN studio_run r ON r.owner_id=l.owner_id AND r.work_id=l.work_id
            WHERE l.owner_id=? AND l.conversation_id=? AND l.work_id=? AND r.run_id=?""",owner,cid,work,run);
        if(rows.size()!=1||json.number(w.get("context_revision"))!=json.number(rows.get(0).get("context_revision")))throw changed();
        var scope=entry(owner).session().context().businessIdentities();
        var value=new LinkedHashMap<String,Object>();value.put("reviewId",explicit.get("id"));value.put("matterVersion",explicit.get("version"));
        value.put("runId",run);value.put("sessionId",w.get("session_id"));value.put("contextRevision",w.get("context_revision"));
        value.put("company",scope.get("COMPANY"));value.put("storeOrg",scope.get("ORG_STORE"));value.put("store",scope.get("STORE"));
        // 内部锚不使用用户可查询、可提交的通用指令入口，与原业务准备/确认键严格区分。
        String key=INTERNAL_PREFIX+json.hash(List.of(owner,cid,request));String hash=json.hash(value);
        value.put("requestId",key);value.put("workId",work);value.put("status","ACCEPTED");
        long now=System.currentTimeMillis();
        if(db.update("INSERT INTO studio_command(work_id,owner_id,request_id,request_hash,kind,status,receipt_json,created_at_ms,updated_at_ms) VALUES (?,?,?,?,?,?,?,?,?)",
            work,owner,key,hash,SELECTION,"ACCEPTED",json.write(value),now,now)!=1)throw changed();
    }
    public record Selection(String review,long version,String run,String session,long context,long company,long storeOrg,long store) {
        public void requireMatches(String requested,String actualSession,long currentContext,AgentAuthorizationScope.Entry entry){
            var scope=entry.session().context().businessIdentities();
            if(!review.equals(requested)||!session.equals(actualSession)||currentContext!=context
                ||!Long.valueOf(company).equals(scope.get("COMPANY"))||!Long.valueOf(storeOrg).equals(scope.get("ORG_STORE"))
                ||!Long.valueOf(store).equals(scope.get("STORE")))throw changed();
        }
    }
    static Selection selection(StudioRepository db,StudioJson json,String owner,String work) {
        var rows=db.queryForList("SELECT request_id,receipt_json FROM studio_command WHERE owner_id=? AND work_id=? AND kind=? AND status='ACCEPTED' AND request_id LIKE 'v3.internal.review:%'",owner,work,SELECTION);
        if(rows.isEmpty())return null;if(rows.size()!=1)throw changed();
        var x=json.read(json.text(rows.get(0).get("receipt_json")));
        String key=json.text(rows.get(0).get("request_id"));
        if(!key.matches("v3\\.internal\\.review:[a-f0-9]{64}")||!key.equals(x.get("requestId")))throw changed();
        var r=new Selection(json.text(x.get("reviewId")),json.number(x.get("matterVersion")),json.text(x.get("runId")),
                json.text(x.get("sessionId")),json.number(x.get("contextRevision")),json.number(x.get("company")),json.number(x.get("storeOrg")),json.number(x.get("store")));
        if(!r.review.matches(ID)||r.version<=0||r.run.isBlank()||r.session.isBlank()||r.context<=0||r.company<=0||r.storeOrg<=0||r.store<=0||!work.equals(x.get("workId")))throw changed();
        return r;
    }
    static Selection checkSelected(StudioRepository db,StudioJson json,String owner,String workId,Map<String,Object> work,String review){
        var selected=selection(db,json,owner,workId);
        // 原V2工作仍走原入口；V3新建工作没有明确复盘选择时不冒用同店其他事项。
        if(selected==null){
            if(json.text(work.get("creation_request_id")).matches("v3-[a-f0-9]{64}"))throw changed();
            return null;
        }
        selected.requireMatches(review,json.text(work.get("session_id")),json.number(work.get("context_revision")),entry(owner));
        return selected;
    }
    public boolean admitted(ToolLoopState state){
        if(state==null||state.request==null||state.request.context()==null||!(state.request.context().get("workId") instanceof String w))return false;
        var s=selection(db,json,state.userId,w);
        return s!=null&&s.run.equals(state.runId)&&s.session.equals(state.sessionId);
    }
    public String actualCompletion(ToolLoopState state){
        if(!admitted(state))return null;
        String w=(String)state.request.context().get("workId");
        return read(state.userId,new StudioConversationEvents.Run(w,state.runId,state.sessionId)).isEmpty()?null:
            "原复盘计划已由本人确认，平台已创建行动。当前计划和行动进度以原经营复盘工作台为准。";
    }
    @Override public List<StudioConversationEvents.Goal> read(String owner,StudioConversationEvents.Run run){
        var selected=selection(db,json,owner,run.workId());
        if(selected==null||!selected.run.equals(run.runId())||!selected.session.equals(run.sessionId()))return List.of();
        try{
            var w=db.work(owner,run.workId(),false); selected.requireMatches(selected.review,json.text(w.get("session_id")),json.number(w.get("context_revision")),entry(owner));
        }catch(StudioException|AuthzException inaccessible){return List.of();}
        var rows=db.queryForList("""
            SELECT receipt_json FROM studio_command WHERE owner_id=? AND work_id=? AND kind=? AND status='COMPLETED'
            ORDER BY created_at_ms DESC,request_id DESC LIMIT 2""",owner,run.workId(),StudioReviewDelegationService.confirmKind(selected.review));
        if(rows.isEmpty())return List.of();
        // 同目标仅第一份实际确认；多个确认不能任选一条冒充同一原目标完成。
        if(rows.size()!=1)throw changed();
        var receipt=json.read(json.text(rows.get(0).get("receipt_json")));
        String prior=json.text(receipt.get("prepareRequestId")),domain=json.text(receipt.get("domainRequestId")),digest=json.text(receipt.get("confirmedResultDigest"));
        if(!matches(receipt,selected,owner,run.workId())||prior.isEmpty()||!domain.matches(ID)||!digest.matches("[a-f0-9]{64}")
                ||json.number(receipt.get("confirmedActionCount"))<1||json.number(receipt.get("confirmedActionCount"))>12)return List.of();
        var prep=db.command(owner,run.workId(),prior);
        if(prep==null||!StudioReviewDelegationService.prepareKind(selected.review).equals(prep.get("kind"))||!"COMPLETED".equals(prep.get("status")))return List.of();
        var plan=json.read(json.text(prep.get("receipt_json")));
        if(!matches(plan,selected,owner,run.workId())||!json.text(plan.get("preparedResultDigest")).matches("[a-f0-9]{64}")
            ||json.number(plan.get("matterVersion"))!=selected.version
            ||json.number(plan.get("planVersion"))!=json.number(receipt.get("planVersion"))||!Objects.equals(plan.get("parameterHash"),receipt.get("parameterHash"))
            ||json.number(plan.get("preparedActionCount"))!=json.number(receipt.get("confirmedActionCount")))return List.of();
        long version=json.number(receipt.get("planVersion"));if(version<1)return List.of();
        var outcome=new StudioConversationEvents.Outcome("REVIEW",selected.review,selected.version,"SUCCEEDED","原复盘计划已确认并创建行动。",
                new StudioConversationEvents.BusinessRef("REVIEW_CONFIRMATION",domain,version));
        return List.of(new StudioConversationEvents.Goal("review.plan.confirm",1,Set.of("REVIEW:"+selected.review),List.of(outcome),"原复盘计划已确认；后续行动仍按原复盘工作台执行。"));
    }
    private boolean matches(Map<String,Object> receipt,Selection s,String owner,String work){
        return s.review.equals(receipt.get("reviewId"))&&owner.equals(receipt.get("actor"))&&work.equals(receipt.get("workId"))
            &&s.run.equals(receipt.get("runId"))&&s.session.equals(receipt.get("sessionId"))
            &&s.context==json.number(receipt.get("contextRevision"))&&s.company==json.number(receipt.get("company"))
            &&s.storeOrg==json.number(receipt.get("storeOrg"))&&s.store==json.number(receipt.get("store"));
    }
    private static StudioException changed(){return StudioException.conflict("REVIEW_SCOPE_OR_PLAN_CHANGED","本次明确选中复盘事项、版本或原工作已有变化，请重新核对");}
}
