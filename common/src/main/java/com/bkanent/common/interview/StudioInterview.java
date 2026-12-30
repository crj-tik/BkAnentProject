package com.bkanent.common.interview;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.*;

/** 普通访谈既有治理动作的精确指针。独立签名只绑定调用/回执，不新增业务权限。 */
public final class StudioInterview {
    public static final String AGENT="agent-service", INTERVIEW="interview-service";
    public static final String INITIATE="interview.initiate", READ="interview.read", READ_ALL="interview.read.all";
    public enum Action { PREPARE, PREPARE_START, START; public boolean opens(){return this!=START;} }
    public enum Phase { PREPARED, AWAITING_CONFIRMATION, STARTED }
    private static final String DOMAIN="bkanent:studio:ordinary-interview:v1";
    private StudioInterview(){}
    public record Spec(String scene,String role,String objective,String caseStatus,int minutes) implements Serializable {
        public Spec {
            ensure(Set.of("STORE_MANAGER","AGENT_DEAL","NEW_HOUSE_FIELD","COMMUNITY_EXPERT").contains(scene)
                && allowed(role,32)&&allowed(objective,500)&&Set.of("active","won","lost","churned").contains(caseStatus)
                &&Set.of(15,30,45,60).contains(minutes));
            if("NEW_HOUSE_FIELD".equals(scene))ensure(Set.of("MARKETING_DIRECTOR","FIELD_OP","CONSULTANT","CUSTOMER").contains(role));
        }
        public String digest(){return hash(scene,role,objective,caseStatus,Integer.toString(minutes));}
        @Override public String toString(){return "StudioInterviewSpec[受限]";}
    }
    public record Question(String content,String focusLabel,String riskHint,boolean core) implements Serializable {
        public Question {
            ensure(allowed(content,600)&&allowed(focusLabel,64)&&(riskHint==null||allowed(riskHint,200)));
        }
        String digest(){return hash(content,focusLabel,riskHint==null?"":riskHint,Boolean.toString(core));}
        @Override public String toString(){return "StudioInterviewQuestion[受限]";}
    }
    public record Command(String key,String work,String run,String workSession,Action action,Long target,Long expectedVersion,
                          Spec spec,List<Question> questions) implements Serializable {
        public Command {
            ensure(id(key)&&id(work)&&id(run)&&id(workSession)&&action!=null&&questions!=null);
            questions=List.copyOf(questions);
            ensure(action.opens()?target==null&&expectedVersion==null&&spec!=null&&!questions.isEmpty()&&questions.size()<=12
                    :target!=null&&target>0&&expectedVersion!=null&&expectedVersion>=0&&spec==null&&questions.isEmpty());
        }
        public String digest(){
            String qs=hash(questions.stream().map(Question::digest).toArray(String[]::new));
            return hash("interview.action",key,work,run,workSession,action.name(),target==null?"":target.toString(),
                    expectedVersion==null?"":expectedVersion.toString(),spec==null?"":spec.digest(),qs);
        }
        public Lookup lookup(){return new Lookup(key,work,run,workSession,digest());}
        @Override public String toString(){return "StudioInterviewCommand[受限]";}
    }
    public record Selection(long sessionId,Long expectedVersion) implements Serializable {
        public Selection {ensure(sessionId>0&&(expectedVersion==null||expectedVersion>=0));}
        public String digest(){return hash("interview.resolve",Long.toString(sessionId),Objects.toString(expectedVersion,""));}
    }
    public record Lookup(String key,String work,String run,String workSession,String commandHash) implements Serializable {
        public Lookup{ensure(id(key)&&id(work)&&id(run)&&id(workSession)&&digestString(commandHash));}
        public String digest(){return hash("interview.receipt",key,work,run,workSession,commandHash);}
    }
    public record Session(long sessionId,long caseId,long version,String status) implements Serializable {
        public Session {ensure(sessionId>0&&caseId>0&&version>=0&&Set.of("DRAFT","QUESTIONS_CONFIRMED","IN_PROGRESS","CLOSING_LOCKED","COLLECT_PENDING","ARCHIVED").contains(status));}
        public String digest(){return hash(Long.toString(sessionId),Long.toString(caseId),Long.toString(version),status);}
    }
    public record Fact(long sessionId,long caseId,long originalVersion,Phase phase) implements Serializable {
        public Fact{ensure(sessionId>0&&caseId>0&&originalVersion>=0&&phase!=null);}
        public String digest(){return hash(Long.toString(sessionId),Long.toString(caseId),Long.toString(originalVersion),phase.name());}
    }
    /** 每次调用及回应独立签发，按本次授权摘要及短期限收紧。不能用 A2A 文本或通用凭证伪造领域结果。 */
    public record Proof(String caller,String audience,String purpose,String id,String actor,String hash,long issued,long expires,String keyId,String signature) implements Serializable {
        public Proof{
            ensure(StudioInterview.id(caller)&&StudioInterview.id(audience)&&StudioInterview.id(purpose)&&StudioInterview.id(id)&&actor!=null&&actor.matches("[1-9][0-9]{0,18}")&&digestString(hash)
                    &&issued>0&&expires>issued&&expires-issued<=AuthzDeadlines.FRESHNESS_SECONDS&&StudioInterview.id(keyId));
            if(signature!=null)ServiceIdentityCrypto.decodeSignature(signature);
        }
        byte[] bytes(){return StudioInterview.hash(caller,audience,purpose,id,actor,hash,Long.toString(issued),Long.toString(expires),keyId).getBytes(StandardCharsets.US_ASCII);}
        @Override public String toString(){return "StudioInterviewProof[受限]";}
    }
    public record SelectionReply(Session session,Proof proof) implements Serializable{}
    public record FactReply(Fact fact,Proof proof) implements Serializable{}
    public static String requestHash(String operation,String digest,AuthzResponse authorization){
        return hash("interview.request",operation,digest,AuthzCanonicalHash.signedResponseHash(authorization));
    }
    public static String replyHash(Proof request,String digest){
        return hash("interview.response",request.hash(),request.id(),request.actor(),digest);
    }
    public static Proof sign(String caller,String audience,String purpose,String id,String actor,String digest,long now,long until,String keyId,PrivateKey key){
        var p=new Proof(caller,audience,purpose,id,actor,digest,now,until,keyId,null);
        return new Proof(caller,audience,purpose,id,actor,digest,now,until,keyId,ServiceIdentityCrypto.encodeSignature(
            ServiceIdentityCrypto.sign(DOMAIN,AuthzContract.ALGORITHM,p.bytes(),key)));
    }
    public static void verify(Proof p,String caller,String audience,String purpose,String id,String actor,String digest,Map<String,PublicKey> keys,Instant now){
        if(p==null||!caller.equals(p.caller())||!audience.equals(p.audience())||!purpose.equals(p.purpose())||!id.equals(p.id())
                ||!actor.equals(p.actor())||!digest.equals(p.hash())||now.getEpochSecond()<p.issued()||now.getEpochSecond()>=p.expires()
                ||p.signature()==null||!ServiceIdentityCrypto.verify(DOMAIN,AuthzContract.ALGORITHM,p.bytes(),
                ServiceIdentityCrypto.decodeSignature(p.signature()),keys.get(p.keyId())))
            throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
    }
    public static void verifyCurrent(AuthzResponse auth,Map<String,PublicKey> authority,Instant now,String operation){
        if(auth==null||auth.context()==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        var c=auth.context();
        AuthzSignature.verifyResponse(auth,AGENT,c.requestId(),c.requestHash(),c.nonce(),authority,now);
        if(!c.allowedOperations().contains(operation)||!AuthzOperationPolicy.allows(operation,c.allowedOperations(),auth.snapshot().permissions()))
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
    }
    public static String readOperation(AuthzResponse auth){
        if(auth==null||auth.context()==null)throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        return auth.context().allowedOperations().contains(READ_ALL)?READ_ALL:READ;
    }
    public static String hash(String... parts){
        var b=new StringBuilder();for(String p:parts)b.append(p.length()).append(':').append(p);
        return AuthzCanonicalHash.bodyHash(b.toString().getBytes(StandardCharsets.UTF_8));
    }
    private static final java.util.regex.Pattern CREDENTIAL_SHAPE=java.util.regex.Pattern.compile(
        "(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]{12,}|(?<![A-Za-z0-9_-])eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}|(?<![A-Za-z0-9_-])[A-Za-z0-9_-]{40,128}(?![A-Za-z0-9_-])|\\b(?:access[_-]?token|refresh[_-]?token|session[_-]?ticket|participant[_-]?ticket|ticket|authorization|credential)\\s*[:=]\\s*[^\\s,;]+");
    private static boolean allowed(String s,int max){return s!=null&&!s.isBlank()&&s.length()<=max&&!s.codePoints().anyMatch(Character::isISOControl)&&!CREDENTIAL_SHAPE.matcher(s).find();}
    private static boolean digestString(String s){return s!=null&&s.matches("[a-f0-9]{64}");}
    private static boolean id(String s){return s!=null&&s.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");}
    private static void ensure(boolean condition){if(!condition)throw new IllegalArgumentException("普通访谈受限契约无效");}
}
