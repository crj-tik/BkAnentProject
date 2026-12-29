package com.bkanent.interview.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.interview.OwnerTradeInterview;
import com.bkanent.interview.security.InterviewAuthorizationScope;
import com.bkanent.interview.engine.Sanitizer;
import com.fasterxml.jackson.annotation.JsonFormat;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

@Service
public class OwnerTradeInvitationService {
    private static final SecureRandom RANDOM=new SecureRandom();
    private static final long INVITE_TTL_MS=24*60*60*1000L, LEASE_TTL_MS=15*60*1000L;
    private final JdbcTemplate jdbc;
    private final OwnerTradeInterviewBindingStore bindings;
    private final InterviewOwnerTradeSourceClient source;
    private final InterviewAuthorizationService authorization;
    private final TransactionTemplate tx;
    private final ObjectProvider<OwnerTradeInvitationDelivery> delivery;
    private final boolean enabled;
    public OwnerTradeInvitationService(JdbcTemplate jdbc,OwnerTradeInterviewBindingStore bindings,
                                      InterviewOwnerTradeSourceClient source,InterviewAuthorizationService authorization,
                                      PlatformTransactionManager manager,ObjectProvider<OwnerTradeInvitationDelivery> delivery,
                                      @Value("${interview.authorization.owner-guest-enabled:false}") boolean enabled) {
        this.jdbc=jdbc;this.bindings=bindings;this.source=source;this.authorization=authorization;
        this.tx=new TransactionTemplate(manager);this.delivery=delivery;this.enabled=enabled;
    }
    public record CreateInput(String requestId,String phone) {
        @Override public String toString(){return "CreateInput[REDACTED]";}
    }
    public record ExchangeInput(long sessionId,String exchangeRef) {
        @Override public String toString(){return "ExchangeInput[REDACTED]";}
    }
    public record InvitationView(String invitationId,String sessionId,String participantId,long relationRevision,
                                 @JsonFormat(shape=JsonFormat.Shape.STRING) Instant expiresAt,String status,String deliveryStatus,boolean independentIdentityVerified,
                                 String exchangeRef) {
        @Override public String toString(){return "InvitationView[REDACTED]";}
    }
    public record ExchangeReceipt(String sessionId,String participantId,String credential,@JsonFormat(shape=JsonFormat.Shape.STRING) Instant expiresAt,
                                  String purpose,boolean independentIdentityVerified) {
        @Override public String toString(){return "ExchangeReceipt[REDACTED]";}
    }
    public record RespondLease(long sessionId,String participantId,String invitationId,long relationRevision,
                               long expiresAtMs,String credentialHash) {
        @Override public String toString(){return "RespondLease[REDACTED]";}
    }
    private record Invitation(String id,long session,String participant,long revision,long creator,long company,
                              String subjectType,long subject,String deal,String completion,long identityRevision,String sourceRef,
                              String requestId,String requestHash,String hash,long issued,long expires,Long revoked,String deliveryStatus) {}
    private record Prepared(Invitation invitation,String exchangeRef){}
    public boolean enabled(){return enabled;}

    public List<InvitationView> list(long sessionId){
        requireManager(sessionId);
        return jdbc.query("SELECT * FROM interview_owner_invitation WHERE session_id=? ORDER BY relation_revision DESC LIMIT 100",
                this::map,sessionId).stream().map(i->view(i,null)).toList();
    }
    public InvitationView create(long sessionId,CreateInput input){
        requireEnabled();
        if(input==null||input.requestId()==null||!input.requestId().matches("[A-Za-z0-9._:-]{1,96}")
                ||Sanitizer.containsCredentialShape(input.requestId()))throw invalid();
        String phone=input.phone()==null||input.phone().isBlank()?null:input.phone().trim();
        if(phone!=null&&!phone.matches("\\+?[0-9]{7,15}"))throw invalid();
        var binding=requireManager(sessionId);
        // 经纪人核档，手机号仅为可选投递目标；摘要绑定本次请求，不作为人或场次的唯一标识。
        // 不存电话号码或电话摘要（低熵号码可枚举），重复键不重发或重现原秘密。
        String requestHash=hash("owner-invite:v1:"+sessionId+":"+input.requestId());
        var old=byRequest(sessionId,input.requestId());
        if(old!=null){if(!old.requestHash().equals(requestHash))throw conflict();return view(old,null);}
        var f=binding.facts();
        var verified=source.qualify(f.listingId(),f.signingId(),f.completionId(),OwnerTradeInterview.Purpose.OPEN);
        if(!sameOriginal(f,verified))throw conflict();
        Prepared prepared=tx.execute(status->{
            lockBinding(sessionId);
            var current=requireManager(sessionId);
            if(!sameOriginal(f,current.facts()))throw conflict();
            var prior=byRequest(sessionId,input.requestId());
            if(prior!=null){if(!prior.requestHash().equals(requestHash))throw conflict();return new Prepared(prior,null);}
            var session=authorization.requireSession(sessionId);
            if(!Set.of("DRAFT","QUESTIONS_CONFIRMED","IN_PROGRESS","COLLECT_PENDING").contains(session.getStatus()))throw conflict();
            Invitation latest=one(jdbc.query("SELECT * FROM interview_owner_invitation WHERE session_id=? ORDER BY relation_revision DESC LIMIT 1",this::map,sessionId));
            long now=System.currentTimeMillis();
            if(latest!=null&&active(latest,now))throw conflict();
            var auth=source.requireCaller(OwnerTradeInterview.Purpose.OPEN);
            String id=UUID.randomUUID().toString(),raw=secret("oi1_"),participant=latest==null?UUID.randomUUID().toString():latest.participant();
            long revision=latest==null?1:Math.addExact(latest.revision(),1);
            String result=phone==null?"NOT_REQUESTED":"UNAVAILABLE";
            jdbc.update("""
                INSERT INTO interview_owner_invitation(invitation_id,session_id,participant_id,relation_revision,
                  creator_user_id,company_id,subject_type,subject_ref,deal_ref,completion_ref,identity_revision,original_source_ref,
                  request_id,request_hash,secret_hash,issued_ms,expires_ms,permission_revision,credential_epoch,delivery_status)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,id,sessionId,participant,revision,binding.actor(),f.companyId(),"CUSTOMER_PROFILE",f.sellerProfileId(),
                    f.signingId().toString(),f.completionId().toString(),f.identityRevision(),f.sourceRef(),input.requestId(),requestHash,
                    hash(raw),now,now+INVITE_TTL_MS,auth.context().permissionRevision(),auth.context().credentialEpoch(),result);
            return new Prepared(byId(id,false),raw);
        });
        if(prepared.exchangeRef()!=null&&phone!=null){
            // 外部投递只在显式隔离模拟适配器存在时执行；失败保留已创建邀请和手工复制能力，不冒称送达。
            try {
                var adapter=delivery.getIfAvailable();
                if(adapter!=null){
                    adapter.simulate(phone,"/interviews/external/respond#sessionId="+sessionId+"&exchangeRef="+prepared.exchangeRef());
                    jdbc.update("UPDATE interview_owner_invitation SET delivery_status='ISOLATED_SIMULATED' WHERE invitation_id=? AND delivery_status='UNAVAILABLE'",prepared.invitation().id());
                }
            }catch(RuntimeException ignored){ /* 禁止打印手机号、链接或适配器异常消息。 */ }
        }
        return view(byId(prepared.invitation().id(),false),prepared.exchangeRef());
    }
    public InvitationView revoke(long sessionId,String invitationId){
        requireManager(sessionId);uuid(invitationId);
        return tx.execute(status->{
            lockBinding(sessionId);
            var b=requireManager(sessionId);
            var i=byId(invitationId,true);
            if(i==null||i.session()!=sessionId||!matches(i,b))throw denied();
            if(i.revoked()==null)jdbc.update("UPDATE interview_owner_invitation SET revoked_ms=?,revoked_by_user_id=? WHERE invitation_id=? AND revoked_ms IS NULL",
                    System.currentTimeMillis(),b.actor(),invitationId);
            return view(byId(invitationId,false),null);
        });
    }
    public ExchangeReceipt exchange(ExchangeInput input){
        requireEnabled();
        if(input==null||input.sessionId()<=0||!validSecret(input.exchangeRef(),"oi1_"))throw denied();
        return tx.execute(status->{
            // 以场次绑定锁序列化换票与撤销，不映射平台用户，也不借原旧票。
            var before=one(jdbc.query("SELECT * FROM interview_owner_invitation WHERE secret_hash=? AND session_id=?",this::map,hash(input.exchangeRef()),input.sessionId()));
            if(before==null)throw denied();
            lockBinding(input.sessionId());
            var i=byId(before.id(),true);
            long now=System.currentTimeMillis();
            requireActive(i,input.sessionId(),now);
            String raw=secret("or1_");long expires=Math.min(i.expires(),now+LEASE_TTL_MS);
            // 受限续换只新增短期散列凭据，旧凭据的效力仍独立受该邀请撤销与到期控制。
            jdbc.update("""
                INSERT INTO interview_owner_respond_lease(credential_hash,invitation_id,session_id,participant_id,relation_revision,purpose,issued_ms,expires_ms)
                VALUES(?,?,?,?,?,'RESPOND',?,?)
                """,hash(raw),i.id(),i.session(),i.participant(),i.revision(),now,expires);
            return new ExchangeReceipt(Long.toString(i.session()),i.participant(),raw,Instant.ofEpochMilli(expires),"RESPOND",false);
        });
    }
    public RespondLease validate(long sessionId,String credential){
        requireEnabled();
        if(sessionId<=0||!validSecret(credential,"or1_"))throw denied();
        var lease=readLease(sessionId,hash(credential));requireCurrent(lease);return lease;
    }
    public boolean isCurrent(RespondLease lease){
        try{requireCurrent(lease);return true;}catch(AuthzException e){return false;}
    }
    public void requireStartEligible(long sessionId){
        requireEnabled();
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        lockBinding(sessionId);
        var latest=one(jdbc.query("SELECT * FROM interview_owner_invitation WHERE session_id=? ORDER BY relation_revision DESC LIMIT 1 FOR UPDATE",this::map,sessionId));
        requireActive(latest,sessionId,System.currentTimeMillis());
    }
    public void requireCurrent(RespondLease lease){verifyLease(lease,false);}
    public void requireCurrentForUpdate(RespondLease lease){
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        if(lease==null)throw denied();
        lockBinding(lease.sessionId());verifyLease(lease,true);
    }
    private void verifyLease(RespondLease lease,boolean lock){
        requireEnabled();
        if(lease==null||lease.credentialHash()==null||!lease.credentialHash().matches("[0-9a-f]{64}"))throw denied();
        var row=readLease(lease.sessionId(),lease.credentialHash());
        if(!lease.equals(row))throw denied();
        long now=System.currentTimeMillis();
        if(row.expiresAtMs()<=now)throw expired();
        var i=byId(row.invitationId(),lock);
        requireActive(i,row.sessionId(),now);
        if(!i.participant().equals(row.participantId())||i.revision()!=row.relationRevision()||row.expiresAtMs()>i.expires())throw denied();
    }
    private RespondLease readLease(long session,String digest){
        return one(jdbc.query("SELECT session_id,participant_id,invitation_id,relation_revision,expires_ms,credential_hash FROM interview_owner_respond_lease WHERE credential_hash=? AND session_id=? AND purpose='RESPOND'",
                (r,n)->new RespondLease(r.getLong(1),r.getString(2),r.getString(3),r.getLong(4),r.getLong(5),r.getString(6)),digest,session));
    }
    private void requireActive(Invitation i,long session,long now){
        if(i==null||i.session()!=session||i.revoked()!=null)throw denied();
        if(i.expires()<=now)throw expired();
        var b=bindings.get(session);
        if(b==null||!matches(i,b)||!validSession(b))throw denied();
    }
    private boolean validSession(OwnerTradeInterviewBindingStore.Binding b){
        if(!authorization.isOwnerTrade(b.sessionId()))return false;
        var s=authorization.requireSession(b.sessionId());
        return Objects.equals(s.getCaseId(),b.caseId())&&Objects.equals(s.getCreatedByUserId(),b.actor());
    }
    private OwnerTradeInterviewBindingStore.Binding requireManager(long session){
        var auth=InterviewAuthorizationScope.requireGatewayResponse();
        if(session<=0||!InterviewAuthorizationScope.hasGatewayRestrictedPermission(InterviewAuthorizationService.INITIATE))throw denied();
        authorization.requireInitiator(session,InterviewAuthorizationService.INITIATE);
        var b=bindings.get(session);
        if(b==null||b.actor()!=InterviewAuthorizationScope.requireActorId()||!Objects.equals(auth.context().companyId(),b.facts().companyId())
                ||!Objects.equals(auth.context().businessIdentities().get("BROKER"),b.broker())||!validSession(b))throw denied();
        return b;
    }
    private static boolean matches(Invitation i,OwnerTradeInterviewBindingStore.Binding b){
        var f=b.facts();
        return i.session()==b.sessionId()&&i.creator()==b.actor()&&i.company()==f.companyId()
                &&"CUSTOMER_PROFILE".equals(i.subjectType())&&i.subject()==f.sellerProfileId()&&i.deal().equals(f.signingId().toString())
                &&i.completion().equals(f.completionId().toString())&&i.identityRevision()==f.identityRevision()&&i.sourceRef().equals(f.sourceRef());
    }
    private static boolean sameOriginal(OwnerTradeInterview.Facts a,OwnerTradeInterview.Facts b){
        return a.listingId()==b.listingId()&&a.signingId().equals(b.signingId())&&a.completionId().equals(b.completionId())
                &&a.sellerProfileId()==b.sellerProfileId()&&a.companyId()==b.companyId()&&a.completedMs()==b.completedMs()
                &&a.identityRevision()==b.identityRevision()&&a.attestationId().equals(b.attestationId())
                &&(a.outcome()==b.outcome()?a.equals(b):a.outcome()==OwnerTradeInterview.Outcome.SUCCESS&&b.outcome()==OwnerTradeInterview.Outcome.FAILURE);
    }
    private void lockBinding(long session){
        if(jdbc.query("SELECT session_id FROM interview_owner_trade_binding WHERE session_id=? FOR UPDATE",(r,n)->r.getLong(1),session).isEmpty())throw denied();
    }
    private Invitation byRequest(long session,String key){
        return one(jdbc.query("SELECT * FROM interview_owner_invitation WHERE session_id=? AND request_id=?",this::map,session,key));
    }
    private Invitation byId(String id,boolean lock){
        return one(jdbc.query("SELECT * FROM interview_owner_invitation WHERE invitation_id=?"+(lock?" FOR UPDATE":""),this::map,id));
    }
    private Invitation map(ResultSet r,int n)throws SQLException{
        return new Invitation(r.getString("invitation_id"),r.getLong("session_id"),r.getString("participant_id"),r.getLong("relation_revision"),
                r.getLong("creator_user_id"),r.getLong("company_id"),r.getString("subject_type"),r.getLong("subject_ref"),r.getString("deal_ref"),
                r.getString("completion_ref"),r.getLong("identity_revision"),r.getString("original_source_ref"),r.getString("request_id"),
                r.getString("request_hash"),r.getString("secret_hash"),r.getLong("issued_ms"),r.getLong("expires_ms"),r.getObject("revoked_ms",Long.class),r.getString("delivery_status"));
    }
    private static <T> T one(List<T> rows){if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);}
    private static boolean active(Invitation i,long now){return i.revoked()==null&&i.expires()>now;}
    private static InvitationView view(Invitation i,String secret){
        return new InvitationView(i.id(),Long.toString(i.session()),i.participant(),i.revision(),Instant.ofEpochMilli(i.expires()),
                i.revoked()!=null?"REVOKED":i.expires()<=System.currentTimeMillis()?"EXPIRED":"ACTIVE",i.deliveryStatus(),false,secret);
    }
    private static void uuid(String id){try{if(id==null||!UUID.fromString(id).toString().equals(id))throw invalid();}catch(IllegalArgumentException e){throw invalid();}}
    private static String secret(String prefix){byte[] bytes=new byte[32];RANDOM.nextBytes(bytes);return prefix+Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);}
    private static boolean validSecret(String value,String prefix){return value!=null&&value.startsWith(prefix)&&value.length()==47&&value.substring(4).matches("[A-Za-z0-9_-]{43}");}
    private static String hash(String s){return AuthzCanonicalHash.bodyHash(s.getBytes(StandardCharsets.UTF_8));}
    private void requireEnabled(){if(!enabled||!authorization.isEnabled())throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    private static AuthzException invalid(){return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException expired(){return new AuthzException(AuthzErrorCode.EXPIRED);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
