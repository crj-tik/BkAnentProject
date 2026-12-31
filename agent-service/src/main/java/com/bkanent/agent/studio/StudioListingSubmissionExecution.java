package com.bkanent.agent.studio;


import com.bkanent.agent.orchestration.SupervisorCapability;
import com.bkanent.agent.orchestration.ToolLoopState;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.StudioListingApplication.Fact;
import java.util.*;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

/** 窄工具只接受服务器已绑定的单套、单版本和单工作；模型不能改变任何目标、业主或操作。 */
@Component
@ConditionalOnExpression("${agent.studio.v3.enabled:false} and ${agent.studio.v3.listing-application-enabled:false}")
public final class StudioListingSubmissionExecution implements StudioConversationEvents.GoalSource {
    public static final String GOAL="LISTING_APPLICATION_SUBMIT";
    public static final String CAPABILITY="local:studioListingApplicationSubmit";
    private final StudioRepository db;
    private final StudioJson json;
    private final StudioListingSubmissionTransport transport;
    public StudioListingSubmissionExecution(StudioRepository db,StudioJson json,StudioListingSubmissionTransport transport){
        this.db=db;this.json=json;this.transport=transport;
    }
    // 意图模型不是写许可。这里只接受明确、肯定且目标唯一的办理句；引用、否定、问句和复合句均不写。
    public static boolean affirmative(String text){
        if(text==null)return false;
        String ask="(?:请(?:你)?(?:帮我)?|麻烦(?:你)?(?:帮我)?|帮我)?",verb="(?:提交上架申请|申请上架|提交上架审核|提交挂牌申请|申请挂牌|上架|送审上架)";
        String named="(?:我(?:已)?(?:选中|选择|登记)的|刚才(?:选中|选择|登记)的|当前选中的|已选的|选中的|刚才那套|这套|这条|该|本套)?(?:待审核的)?房源";
        String shortRef="(?:这套|刚才那套|刚才选的那套|上面那套)";
        return text.strip().matches(ask+"(?:(?:为|将|把|给)?(?:"+named+"|"+shortRef+")"+verb+"|"+verb+"(?:这套房源)?)[。！!]?");

    }
    static boolean eligible(String instruction,List<Map<String,Object>> resolved,List<Map<String,Object>> explicit){
        if(!affirmative(instruction)||resolved.size()!=1)return false;
        var r=resolved.get(0);if(!"managedListing".equals(r.get("type"))||!"listing-management".equals(r.get("sourceSystem"))
                ||!String.valueOf(r.get("sourceRevision")).matches("row:[0-9]{1,18}")||!String.valueOf(r.get("id")).matches("[1-9][0-9]{0,18}"))return false;
        // 指代从会话的明确选择锚回读；显式引用必须给出管理行版本，不接受模型或空版本代签。
        return explicit.isEmpty()||explicit.size()==1&&explicit.get(0).get("version") instanceof Number
                &&r.get("sourceRevision").equals("row:"+explicit.get(0).get("version"))&&r.get("id").equals(explicit.get(0).get("id"))&&"LISTING".equals(explicit.get(0).get("type"));
    }
    void requireAllowed(String owner){transport.requirePermission(owner);}
    void register(String owner,String cid,String rid,Map<String,Object> accepted,Map<String,Object> ref){
        String work=json.required(accepted.get("workId"),"工作编号",64),run=json.required(accepted.get("runId"),"运行编号",128);
        long id=Long.parseLong(json.text(ref.get("id"))),version=Long.parseLong(json.text(ref.get("sourceRevision")).substring(4));
        var w=db.work(owner,work,false);
        String key="v3-listing-"+json.hash(List.of(owner,work,run,id,version));
        db.update("INSERT INTO studio_v3_listing_submission(owner_id,conversation_id,request_id,work_id,run_id,session_id,listing_id,expected_version,command_key) VALUES (?,?,?,?,?,?,?,?,?)",
                owner,cid,rid,work,run,w.get("session_id"),id,version,key);
    }
    public record Anchor(String owner,String conversation,String work,String run,String session,long listing,long version,String key,String application,Long submitted){}
    private Anchor find(String owner,String work,String run,String session){
        var rows=db.queryForList("""
            SELECT c.* FROM studio_v3_listing_submission c JOIN studio_v3_work_link l ON c.owner_id=l.owner_id AND c.work_id=l.work_id AND c.conversation_id=l.conversation_id
            JOIN studio_work w ON w.owner_id=c.owner_id AND w.work_id=c.work_id AND w.session_id=c.session_id
            JOIN studio_run r ON r.owner_id=c.owner_id AND r.work_id=c.work_id AND r.run_id=c.run_id
            WHERE c.owner_id=? AND c.work_id=? AND c.run_id=? AND c.session_id=?""",owner,work,run,session);
        if(rows.isEmpty())return null;var x=rows.get(0);
        return new Anchor(owner,json.text(x.get("conversation_id")),work,run,session,json.number(x.get("listing_id")),json.number(x.get("expected_version")),
                json.text(x.get("command_key")),(String)x.get("application_id"),x.get("submitted_version")==null?null:json.number(x.get("submitted_version")));
    }
    private Anchor actual(ToolLoopState state){
        if(state==null||state.request==null||state.request.context()==null||!(state.request.context().get("workId") instanceof String work))return null;
        return find(state.userId,work,state.runId,state.sessionId);
    }
    /** 原 Supervisor 动态工具回合、GuardCall 与 ApprovalGate 不变，只缩小本次调用能选的办理动作。 */
    public SupervisorCapability capability(ToolLoopState state){
        var a=actual(state);if(a==null)return null;
        var definition=ToolDefinition.builder().name("submitSelectedListingApplication").description("按经纪人本轮明确要求，为已绑定的房源和管理版本提交一次原上架申请，进入原真实性审核，不代表获准上架。无需传参。")
                .inputSchema("{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}").build();
        ToolCallback cb=new ToolCallback(){
            public ToolDefinition getToolDefinition(){return definition;}
            public String call(String input){throw StudioException.unavailable("必须通过原执行节点提交");}
            public String call(String input,ToolContext c){
                if(c==null||!a.owner.equals(c.getContext().get("userId"))||!a.run.equals(c.getContext().get("runId"))||!a.session.equals(c.getContext().get("sessionId"))
                    ||input==null||!input.matches("\\s*\\{\\s*\\}\\s*"))throw StudioException.invalid("仅允许原工作对指定房源执行一次无参申请");
                var now=find(a.owner,a.work,a.run,a.session);if(now==null||!now.key.equals(a.key))throw StudioException.missing();
                Object proof=c.getContext().get("studioOriginalApproval");
                if(proof!=null&&!(proof instanceof StudioScopedAction.ApprovalAnchor))throw StudioException.invalid("原批准批次不符");
                Fact result=now.application==null?(proof==null?transport.send(now):transport.send(now,(StudioScopedAction.ApprovalAnchor)proof)):transport.read(now);
                if(result.listingId()!=a.listing||result.submittedListingVersion()!=a.version)throw StudioException.unavailable("原申请回执的房源或版本不符");
                if(now.application==null){
                    int count=db.update("UPDATE studio_v3_listing_submission SET application_id=?,submitted_version=? WHERE owner_id=? AND work_id=? AND run_id=? AND command_key=? AND application_id IS NULL",
                         result.applicationId(),result.submittedListingVersion(),a.owner,a.work,a.run,a.key);
                    if(count!=1){var raced=find(a.owner,a.work,a.run,a.session);if(raced==null||!result.applicationId().equals(raced.application))throw StudioException.unavailable("原申请回执冲突");}
                }
                // 原单编号只在重验权限的结构化结果中提供，避免被模型复制到永久聊天文本或无权限提示。
                return json.write(Map.of("submissionStatus","PENDING","meaning","已受理，等待独立真实性审核"));
            }
        };
        return new SupervisorCapability(CAPABILITY,"studio-scoped","listing-master-service","1",cb);
    }
    public boolean admitted(ToolLoopState state){return actual(state)!=null;}
    public void admitApproval(ToolLoopState state,com.bkanent.common.agent.ApprovalRequest approval){
        var a=actual(state);if(a==null)return;
        if(state.pendingCalls.size()!=1||!"submitSelectedListingApplication".equals(state.pendingCalls.get(0).name())
                ||!state.pendingCalls.get(0).arguments().matches("\\s*\\{\\s*}\\s*"))throw StudioException.invalid("原批准命令不符");
        transport.admitApproval(a,new StudioScopedAction.ApprovalAnchor(approval.approvalId(),approval.subjectId(),approval.subjectVersion()));
    }
    public void verifyScopeBeforeDispatch(ToolLoopState state){var a=actual(state);if(a!=null)transport.requirePermission(a.owner());}

    public String actualCompletion(ToolLoopState state){
        var a=actual(state);if(a==null||a.application==null||a.submitted==null)return null;
        // 报完成前按当前权限向原申请再核一次；本地记录或模型文本不能代替受理事实。
        try{var f=transport.read(a);return a.application.equals(f.applicationId())&&f.listingId()==a.listing&&f.submittedListingVersion()==a.submitted
            ?"上架申请已受理。原单当前状态请在有权查看的申请结果卡中核对，是否获准上架以独立真实性审核为准。":null;}
        catch(StudioException|AuthzException inaccessible){return null;}
    }
    public List<StudioConversationEvents.Goal> read(String owner,StudioConversationEvents.Run run){
        var a=find(owner,run.workId(),run.runId(),run.sessionId());if(a==null||a.application==null)return List.of();Fact original;
        try{original=transport.read(a);}catch(StudioException e){if(e.status().value()==403||e.status().value()==404)return List.of();throw e;}
        catch(AuthzException e){if(e.code()==AuthzErrorCode.PERMISSION_DENIED)return List.of();throw e;}
        if(!a.application.equals(original.applicationId())||original.listingId()!=a.listing||a.submitted==null||a.submitted!=original.submittedListingVersion())throw StudioException.unavailable("原申请发生冲突");
        var item=new StudioConversationEvents.Outcome("LISTING",Long.toString(a.listing),a.version,"SUCCEEDED","原上架申请已受理；不代表审核通过。",
                new StudioConversationEvents.BusinessRef("LISTING_APPLICATION",original.applicationId(),original.submittedListingVersion()));
        return List.of(new StudioConversationEvents.Goal("listing.application.submit",1,Set.of("LISTING:"+a.listing),List.of(item),"已提交原上架申请。"));
    }
}
