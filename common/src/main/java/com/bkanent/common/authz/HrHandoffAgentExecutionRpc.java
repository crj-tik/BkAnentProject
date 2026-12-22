package com.bkanent.common.authz;

import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.*;

/** 只传经真实中央审核的原案冻结证，不发送请求账号、登录或私会话。 */
public interface HrHandoffAgentExecutionRpc {
    String SWITCH="handoff.hr-rehearsal.agent-case-execution-enabled";
    String GROUP="isolated-hr-case-agent";
    String VERSION="1.0.0";
    String SIGN="bkanent:marketing-to-agent:hr-handoff:business-domain:";
    DomainReceipt apply(Order order);
    String COVERAGE_SWITCH="handoff.hr-rehearsal.agent-physical-vacancy-enabled";
    enum Read { SOURCE, RIGHTS }
    record ScopeRequest(Read read,Target target,SourceSeal previous,UUID nonce,long issued,long expires,String keyId,String signature) implements Serializable {
        public ScopeRequest {
            if(read==null||target==null||nonce==null||keyId==null||read==Read.SOURCE&&previous!=null||read==Read.RIGHTS&&previous==null)
                throw denied();
        }
        public byte[] bytes(){return ascii(read.name()+"\n"+target.binding()+"\n"+(previous==null?"-":digest(new String(previous.bytes(),StandardCharsets.US_ASCII)+"\n"+previous.signature()))
                +"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId);}
        public void verify(Read expected,Pin key,Instant now){
            try {
                long at=now.getEpochSecond();
                if(read!=expected||signature==null||!keyId.equals(key.id())||issued>at||at>=expires||expires-issued>8
                   ||!ServiceIdentityCrypto.verify("bkanent:marketing-to-agent:hr-case-source:v1",AuthzContract.ALGORITHM,bytes(),
                        ServiceIdentityCrypto.decodeSignature(signature),key.key()))throw denied();
            }catch(IllegalArgumentException invalid){throw denied();}
        }
        public static ScopeRequest sign(Read read,Target t,SourceSeal p,UUID nonce,Instant at,Pin sender,PrivateKey key){
            long seconds=at.getEpochSecond();
            var u=new ScopeRequest(read,t,p,nonce,seconds,seconds+8,sender.id(),null);
            return new ScopeRequest(read,t,p,nonce,seconds,seconds+8,sender.id(),ServiceIdentityCrypto.encodeSignature(
                ServiceIdentityCrypto.sign("bkanent:marketing-to-agent:hr-case-source:v1",AuthzContract.ALGORITHM,u.bytes(),key)));
        }
    }
    SourceSeal source(ScopeRequest request);
    HrHandoffAuthorityRpc.RightsSeal rights(ScopeRequest request);

    record Order(Effect effect,Target target,String manifest,String approved,String source,UUID nonce,long issued,long expires,
                 String signer,UserSeal accept,UserSeal review,UserSeal activation,Map<Domain,String> prepares,String signature) implements Serializable {
        public Order {
            if(effect==null||target==null||manifest==null||manifest.length()>80000||!hash(approved)||!hash(source)||nonce==null
                    ||signer==null||accept==null||review==null||prepares==null)throw denied();
            prepares=Map.copyOf(prepares);
        }
        public String purpose(){return SIGN+HrHandoffCompletionEvidence.purposeToken(effect)+":v1";}
        public byte[] bytes(){
            var all=Arrays.stream(Domain.values()).map(d->Objects.toString(prepares.get(d),"-")).toList();
            return ascii(String.join("\n",target.binding(),digest(manifest),approved,source,nonce.toString(),Long.toString(issued),
                Long.toString(expires),signer,wire(accept),wire(review),activation==null?"-":wire(activation),String.join("\n",all)));
        }
        public long verify(Pin market,Pin auth,Instant now) {
            try{
                long t=now.getEpochSecond();
                if(issued>t||expires<=t||expires-issued>8||!market.id().equals(signer)||signature==null
                        ||!target.manifestDigest().equals(digest(manifest))
                        ||!ServiceIdentityCrypto.verify(purpose(),AuthzContract.ALGORITHM,bytes(),ServiceIdentityCrypto.decodeSignature(signature),market.key())
                        ||accept.issued()>review.issued()||review.issued()>issued||accept.actor()!=target.source().receiver()
                        ||review.actor()==accept.actor()||review.actor()==target.source().outgoing()
                        ||accept.recipientBroker()!=review.recipientBroker()
                        ||!review.previousStep().equals(action(accept,target.manifestDigest())) ||!approved.equals(action(review,review.previousStep())))
                    throw denied();
                accept.verify(Action.RECIPIENT_ACCEPT,target,accept.request(),accept.actor(),accept.originalRequestDigest(),target.manifestDigest(),auth,Instant.ofEpochSecond(accept.issued()));
                review.verify(Action.INDEPENDENT_REVIEW,target,review.request(),review.actor(),review.originalRequestDigest(),review.previousStep(),auth,
                        effect==Effect.PREPARED_NO_EFFECT?now:Instant.ofEpochSecond(review.issued()));
                if(effect==Effect.PREPARED_NO_EFFECT){
                    if(activation!=null||!prepares.isEmpty())throw denied();
                }else {
                    if(activation==null||!prepares.keySet().equals(EnumSet.allOf(Domain.class))||prepares.values().stream().anyMatch(v->!hash(v))
                            ||review.issued()>activation.issued()||activation.issued()>issued||activation.actor()!=review.actor()
                            ||activation.recipientBroker()!=review.recipientBroker()
                            ||!activation.request().equals(UUID.nameUUIDFromBytes(ascii("activate:"+target.binding()+":"+review.request()))))throw denied();
                    String prior=digest(approved+"\n"+String.join("\n",Arrays.stream(Domain.values()).map(prepares::get).toList()));
                    // 原尝试各自验签；激活仍绑定同审决、确定请求号及四域准备回执。
                    activation.verify(Action.ACTIVATE,target,activation.request(),review.actor(),activation.originalRequestDigest(),prior,auth,Instant.ofEpochSecond(activation.issued()));
                }
                return accept.recipientBroker();
            }catch(IllegalArgumentException bad){throw denied();}
        }
        String action(UserSeal a,String prior){return digest(a.action().name()+"\n"+target.binding()+"\n"+a.actor()+"\n"+a.request()+"\n"+prior);}
        private static String wire(UserSeal e){return digest(new String(e.bytes(),StandardCharsets.US_ASCII)+"\n"+e.signature());}
    }


    static Order sign(Effect e,Target t,String manifest,String approved,String source,UUID nonce,long issued,long expires,
            UserSeal accepted,UserSeal reviewed,UserSeal active,Map<Domain,String> prepared,Pin sender,PrivateKey key){
        var x=new Order(e,t,manifest,approved,source,nonce,issued,expires,sender.id(),accepted,reviewed,active,prepared,null);
        var sig=ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(x.purpose(),AuthzContract.ALGORITHM,x.bytes(),key));
        return new Order(e,t,manifest,approved,source,nonce,issued,expires,sender.id(),accepted,reviewed,active,prepared,sig);
    }
    private static byte[] ascii(String s){return s.getBytes(StandardCharsets.US_ASCII);}
    private static String digest(String s){return HrHandoffCompletionEvidence.digest(s);}
    private static boolean hash(String s){return s!=null&&s.matches("[a-f0-9]{64}");}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
