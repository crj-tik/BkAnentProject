package com.bkanent.common.rpc;
import com.bkanent.common.authz.*;
import com.bkanent.common.authz.StudioScopedAction.*;
import com.bkanent.common.rag.*;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

/** 两种原文动作专用的受限委托，不提供正文、人工审核决定或实际入队。 */
public interface StudioIndependentTextRpcService {
    String TYPE="MARKETING_INDEPENDENT_TEXT", AGENT="agent-service", DOMAIN="marketing-content-service";
    String WRITE="marketing.draft.write.own", PUBLISH="marketing.campaign.publish";
    String EMPTY=AuthzCanonicalHash.bodyHash("{}".getBytes(StandardCharsets.UTF_8));
    Reply execute(Command command,Delegation delegation,RagAuthEnvelope proof);
    Reply read(Read command,AuthzResponse current,RagAuthEnvelope proof);
    record Original(String work,String sha) implements Serializable{}
    static boolean uuid(String s){
        try{return s!=null&&UUID.fromString(s).toString().equals(s);}catch(IllegalArgumentException ignored){return false;}
    }
    static Original original(String target,long version){
        String[] p=target==null?new String[0]:target.split(":",-1);
        if(version!=1||p.length!=2||!uuid(p[0])||!p[1].matches("[a-f0-9]{64}"))throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        return new Original(p[0],p[1]);
    }
    static String permission(Action a){
        if(a==Action.MARKETING_INDEPENDENT_TEXT_SUBMIT)return WRITE;
        if(a==Action.MARKETING_DEPARTMENT_APPLICATION)return PUBLISH;
        throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
    }
    static String originalKey(String actor,String work,String run,String session,Action action,String target,long version){
        return UUID.nameUUIDFromBytes(hash("command-key",actor,work,run,session,action.name(),target,Long.toString(version)).getBytes(StandardCharsets.US_ASCII)).toString();
    }
    record Read(String requestId,String actor,String work,String run,String session,Action action,String target,long version,String receiptId,String authHash) implements Serializable{
        public Read{
            permission(action);original(target,version);
            if(!uuid(requestId)||actor==null||!actor.matches("[1-9][0-9]{0,18}")||!uuid(receiptId)
                ||authHash==null||!authHash.matches("[a-f0-9]{64}")||java.util.stream.Stream.of(work,run,session)
                        .anyMatch(s->s==null||!s.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")))throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        public String digest(){return hash("receipt-read",requestId,actor,work,run,session,action.name(),target,Long.toString(version),receiptId,authHash);}
    }
    record Fact(Action action,String target,long version,String receiptId,String status) implements Serializable{
        public Fact{
            permission(action);original(target,version);
            if(!uuid(receiptId)||!(action==Action.MARKETING_INDEPENDENT_TEXT_SUBMIT?"SUBMITTED":"ACCEPTED").equals(status))throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        }
        public String digest(String input){return hash("response",input,action.name(),target,Long.toString(version),receiptId,status);}
    }
    record Reply(Fact fact,RagAuthEnvelope proof) implements Serializable{}
    private static String hash(String... parts){
        var b=new StringBuilder("studio.marketing-independent-text.v1:");
        for(var s:parts)b.append(s.length()).append(':').append(s);return AuthzCanonicalHash.bodyHash(b.toString().getBytes(StandardCharsets.UTF_8));
    }
    static RagAuthEnvelope sign(String kid,byte[] secret,String audience,String caller,RagOperation op,String id,String actor,String hash,long deadline){
        long now=Instant.now().getEpochSecond(),end=Math.min(now+30,deadline);
        if(end<=now)throw new AuthzException(AuthzErrorCode.EXPIRED);
        return RagRequestSigner.sign(new RagAuthEnvelope(1,kid,audience,caller,op,id,hash,RagActorMode.USER,actor,now,end,null,null),secret);
    }
    static void verify(RagAuthEnvelope e,String kid,byte[] secret,String audience,String caller,RagOperation op,String id,String actor,String hash,long deadline){
        if(e==null||!actor.equals(e.actorId())||e.actorMode()!=RagActorMode.USER||e.expiresAtEpochSecond()>deadline)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        RagRequestSigner.verify(e,hash,audience,op,id,null,new RagSigningKey(kid,caller,null,Set.of(op),secret),Instant.now());
    }
}
