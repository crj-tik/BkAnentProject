package com.bkanent.interview.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.interview.OwnerTradeInterview;
import com.bkanent.interview.config.InterviewRuntimeProperties;
import com.bkanent.interview.config.InterviewAuthorizationProperties;
import com.bkanent.interview.engine.OutlineRouter;
import com.bkanent.interview.engine.Sanitizer;
import com.bkanent.interview.mapper.InterviewSessionMapper;
import com.bkanent.interview.security.InterviewAuthorizationScope;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@Service
public class OwnerTradeInterviewService {
    public record TradeInput(long listingId,UUID signingId,UUID completionId){}
    public record OpenInput(String requestId,long listingId,UUID signingId,UUID completionId,String expectedSourceRef,
                            String objective,Integer referenceMinutes){}
    public record Eligibility(String listingId,UUID signingId,UUID completionId,String sellerProfileId,
                              String tradeOutcome,String sourceRef,boolean canOpen){}
    public record BindingView(String listingId,UUID signingId,UUID completionId,String sellerProfileId,
                              String tradeOutcome,String sourceRef,String externalParticipation,
                              String currentTradeOutcome,String currentSourceRef){}
    private final InterviewOwnerTradeSourceClient source;
    private final OwnerTradeInterviewBindingStore bindings;
    private final InterviewPrepService prep;
    private final InterviewAuthorizationService authorization;
    private final InterviewSessionMapper sessions;
    private final InterviewRuntimeProperties properties;
    private final InterviewAuthorizationProperties guestAuthorization;
    private final TransactionTemplate tx;
    public OwnerTradeInterviewService(InterviewOwnerTradeSourceClient source,OwnerTradeInterviewBindingStore bindings,
             InterviewPrepService prep,InterviewAuthorizationService authorization,InterviewSessionMapper sessions,
             InterviewRuntimeProperties properties,InterviewAuthorizationProperties guestAuthorization,PlatformTransactionManager transactions){
        this.source=source;this.bindings=bindings;this.prep=prep;this.authorization=authorization;this.sessions=sessions;
        this.properties=properties;this.guestAuthorization=guestAuthorization;this.tx=new TransactionTemplate(transactions);
    }

    public Eligibility eligibility(TradeInput input) {
        validate(input);
        authorization.requireOperation(InterviewAuthorizationService.INITIATE);
        var f=source.qualify(input.listingId(),input.signingId(),input.completionId(),OwnerTradeInterview.Purpose.OPEN);
        return new Eligibility(Long.toString(f.listingId()),f.signingId(),f.completionId(),Long.toString(f.sellerProfileId()),
                f.outcome().name(),f.sourceRef(),true);
    }
    public Map<String,Object> open(OpenInput input){return open(input,null);}
    Map<String,Object> open(OpenInput input,InterviewOwnerTradeSourceClient.StudioCall scoped){
        if(input==null)throw invalid();
        validate(new TradeInput(input.listingId(),input.signingId(),input.completionId()));
        if(input.requestId()==null||!input.requestId().matches("[A-Za-z0-9._:-]{1,96}")
                ||Sanitizer.containsCredentialShape(input.requestId()))throw invalid();
        try{OwnerTradeInterview.source(input.expectedSourceRef());}catch(IllegalArgumentException bad){throw invalid();}
        String objective=input.objective()==null||input.objective().isBlank()?"正式卖方原交易经验访谈":input.objective().trim();
        if(objective.codePointCount(0,objective.length())>500)throw invalid();
        String originalObjective=objective;
        // 目标属于原访谈准备，不绑定客户姓名、联系方式或证件。
        objective=Sanitizer.sanitize(Sanitizer.redactCredentials(objective),java.util.List.of()).sanitizedText();
        if(objective==null||objective.isBlank()||objective.codePointCount(0,objective.length())>500)throw invalid();
        int minutes=input.referenceMinutes()==null?30:input.referenceMinutes();
        if(minutes<5||minutes>120)throw invalid();
        String hash=scoped==null?hash(input,originalObjective,minutes):scopedOpenHash(scoped.access().target(),input.requestId());
        authorization.requireOperation(InterviewAuthorizationService.INITIATE);
        var auth=scoped==null?source.requireCaller(OwnerTradeInterview.Purpose.OPEN):scoped.current();
        long actor=InterviewAuthorizationScope.requireActorId(), broker=auth.context().businessIdentities().get("BROKER");
        var before=bindings.find(actor,input.requestId());
        if(before!=null && !before.requestHash().equals(hash))throw conflict();

        var f=scoped==null?source.qualify(input.listingId(),input.signingId(),input.completionId(),OwnerTradeInterview.Purpose.OPEN):source.qualify(input.listingId(),input.signingId(),input.completionId(),OwnerTradeInterview.Purpose.OPEN,scoped);
        if(before!=null)return replay(before,hash,auth,f);
        if(!f.sourceRef().equals(input.expectedSourceRef()))throw conflict();

        String selectedObjective=objective;
        try {
            return tx.execute(status->{
                var current=bindings.find(actor,input.requestId());
                if(current!=null)return replay(current,hash,auth,f);
                if(scoped==null)source.requireCaller(OwnerTradeInterview.Purpose.OPEN);else scoped.current();
                Map<String,Object> receipt=prep.openOwnerTradeCase(f.outcome(),selectedObjective,minutes);
                long sessionId=((Number)receipt.get("sessionId")).longValue(), caseId=((Number)receipt.get("caseId")).longValue();
                var b=new OwnerTradeInterviewBindingStore.Binding(sessionId,caseId,actor,broker,input.requestId(),hash,
                        f,System.currentTimeMillis(),auth.context().permissionRevision(),auth.context().credentialEpoch());
                bindings.insert(b);
                if(scoped!=null)scoped.current();
                var body=new LinkedHashMap<>(receipt);
                body.put("ownerTradeBinding",view(f,f));
                return body;
            });
        }catch(DuplicateKeyException raced){
            // 原键并发只允许一个场次；失败事务内创建的案例、准备卡和会话一起回滚。
            var existing=bindings.find(actor,input.requestId());
            if(existing==null)throw raced;
            return replay(existing,hash,auth,f);
        }
    }
    public BindingView read(long sessionId) {
        authorization.requireRead(sessionId);
        authorization.requireOperation(InterviewAuthorizationService.READ);
        var auth=InterviewAuthorizationScope.requireGatewayResponse();
        var b=bindings.get(sessionId);
        if(b==null||b.actor()!=InterviewAuthorizationScope.requireActorId()||auth.context().companyId()==null
                ||b.facts().companyId()!=auth.context().companyId()||!authorization.isOwnerTrade(sessionId))throw denied();
        // 历史只展示本场原引用；没有当前域权限时不披露客户关联。
        for(var op:java.util.List.of(OwnerTradeInterview.MATERIAL,OwnerTradeInterview.CUSTOMER_READ))
            if(!AuthzOperationPolicy.allows(op,auth.context().allowedOperations(),auth.snapshot().permissions()))throw denied();
        OwnerTradeInterview.Facts now=null;
        try{
            var read= source.qualify(b.facts().listingId(),b.facts().signingId(),b.facts().completionId(),OwnerTradeInterview.Purpose.HISTORY);
            if(sameOriginal(b.facts(),read))now=read;
        }catch(AuthzException unavailable){ /* 当前无法核实时不把原成功断言为当前成功。 */ }
        return view(b.facts(),now);
    }
    private Map<String,Object> replay(OwnerTradeInterviewBindingStore.Binding b,String hash,AuthzResponse auth,OwnerTradeInterview.Facts current) {
        if(!b.requestHash().equals(hash)||b.facts().companyId()!=auth.context().companyId()||!sameOriginal(b.facts(),current))throw conflict();
        var session=sessions.selectById(b.sessionId());
        if(session==null||!"OWNER_TRADE".equals(session.getEntrySource())||!java.util.Objects.equals(session.getCaseId(),b.caseId())
                ||!java.util.Objects.equals(session.getCreatedByUserId(),b.actor()))throw conflict();
        var route=OutlineRouter.route("SECOND_HAND_PARTY","OWNER",b.facts().outcome()==OwnerTradeInterview.Outcome.SUCCESS?"won":"lost");
        var result=new LinkedHashMap<String,Object>();
        result.put("caseId",b.caseId());result.put("sessionId",b.sessionId());
        result.put("entryPath","/interviews/"+b.sessionId());
        result.put("credentialClaimPath","/interviews/"+b.sessionId()+"/credentials");
        result.put("outlineRoute",route.outlineRoute());result.put("noSuccessPreset",route.noSuccessPreset());
        result.put("mustCollectItems",route.mustCollectItems());
        result.put("questionBudget",properties.questionBudgetFor(session.getReferenceMinutes()==null?30:session.getReferenceMinutes()));
        result.put("entrySource","OWNER_TRADE");result.put("ownerTradeBinding",view(b.facts(),current));
        return result;
    }
    private static boolean sameOriginal(OwnerTradeInterview.Facts old,OwnerTradeInterview.Facts now){
        return old.listingId()==now.listingId()&&old.signingId().equals(now.signingId())&&old.completionId().equals(now.completionId())
                &&old.companyId()==now.companyId()&&old.sellerProfileId()==now.sellerProfileId()&&old.completedMs()==now.completedMs()
                &&old.attestationId().equals(now.attestationId())&&old.identityRevision()==now.identityRevision()
                &&(old.outcome()==now.outcome()?old.equals(now):
                     old.outcome()==OwnerTradeInterview.Outcome.SUCCESS&&now.outcome()==OwnerTradeInterview.Outcome.FAILURE);
    }
    private BindingView view(OwnerTradeInterview.Facts old,OwnerTradeInterview.Facts now){
        // 只投影真实外部参与入口开关，邀请与作答状态以专属场次事实为准。
        return new BindingView(Long.toString(old.listingId()),old.signingId(),old.completionId(),Long.toString(old.sellerProfileId()),
                old.outcome().name(),old.sourceRef(),guestAuthorization.isOwnerGuestEnabled()?"INVITATION_REQUIRED":"UNAVAILABLE",now==null?"UNKNOWN":now.outcome().name(),now==null?null:now.sourceRef());
    }
    /** 跨入口可以回读原场次；普通原单不得被某个模型 Work 凭键认领。 */
    static String scopedOpenHash(com.bkanent.common.interview.StudioOwnerTrade.Target t,String key){
        var i=new OpenInput(key,t.listingId(),t.signingId(),t.completionId(),t.sourceRef(),null,null);
        return com.bkanent.common.interview.StudioInterview.hash("studio.owner-trade.original-command.v1",key,hash(i,"正式卖方原交易经验访谈",30));
    }
    private static String hash(OpenInput in,String objective,int minutes){
        var value=in.listingId()+":"+in.signingId()+":"+in.completionId()+":"+in.expectedSourceRef()+":"+minutes+":"
                +objective.getBytes(StandardCharsets.UTF_8).length+":"+objective;
        return AuthzCanonicalHash.bodyHash(value.getBytes(StandardCharsets.UTF_8));
    }
    private static void validate(TradeInput i){if(i==null||i.listingId()<=0||i.signingId()==null||i.completionId()==null)throw invalid();}
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
