package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.*;

/** 仅中央已经真实提交的同案同域原页效果/回执。不重新授权、不允许替换人员或重做原独审。 */
public interface HrHandoffCommittedPageRpc {
    String GROUP="handoff-hr-committed-page-isolated-v1",VERSION="1.0",SWITCH="handoff.hr-rehearsal.committed-page-enabled";
    enum Mode { OBSERVE, APPLY }
    enum State { NOT_ACCEPTED, EFFECT_RECORDED }
    View observe(Command q);
    View apply(Command q);
    record Command(Mode mode,Target target,String originalCommand,String approval,UserSeal accepted,UserSeal reviewed,UserSeal activation,
                   Map<Domain,String> prepared,Domain domain,String source,String partialRef,UUID finalAttempt,HrHandoffBatchPlan.Page page,
                   UUID nonce,long issued,long expires,String keyId,String signature) implements Serializable{
        private static final String PURPOSE="bkanent:marketing-to-domain:hr-committed-page:v1";
        public Command{
            AuthzContract.require(mode!=null&&target!=null&&accepted!=null&&reviewed!=null&&activation!=null&&prepared!=null
                    &&prepared.keySet().equals(EnumSet.allOf(Domain.class))&&domain!=null&&finalAttempt!=null&&page!=null&&nonce!=null
                    &&page.family().domain()==domain&&HrHandoffBatchPlan.canonicalPage(target,page)
                    &&accepted.signature()!=null&&reviewed.signature()!=null&&activation.signature()!=null);
            prepared=Map.copyOf(prepared);prepared.values().forEach(AuthzContract::hash);
            AuthzContract.hash(originalCommand);AuthzContract.hash(approval);AuthzContract.hash(source);AuthzContract.hash(partialRef);
            AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private String wire(UserSeal u){return digest(new String(u.bytes(),StandardCharsets.US_ASCII)+"\n"+u.signature());}
        private byte[] bytes(){return ascii(mode.name()+"\n"+target.binding()+"\n"+originalCommand+"\n"+approval+"\n"+wire(accepted)+"\n"+wire(reviewed)+"\n"+wire(activation)
                +"\n"+String.join("\n",Arrays.stream(Domain.values()).map(d->d.name()+":"+prepared.get(d)).toList())
                +"\n"+domain.name()+"\n"+source+"\n"+partialRef+"\n"+finalAttempt+"\n"+page.digest()+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId);}
        private String proof(){return digest(new String(bytes(),StandardCharsets.US_ASCII)+"\n"+signature);}
        public static Command sign(Mode mode,Target t,String originalCommand,String approval,UserSeal accept,UserSeal review,UserSeal activation,Map<Domain,String> prepared,
                                   Domain domain,String source,String partialRef,UUID finalAttempt,HrHandoffBatchPlan.Page p,Instant now,String id,PrivateKey key){
            var stamp=now.getEpochSecond();var u=new Command(mode,t,originalCommand,approval,accept,review,activation,prepared,domain,source,partialRef,finalAttempt,p,UUID.randomUUID(),stamp,stamp+8,id,null);
            return new Command(mode,t,originalCommand,approval,accept,review,activation,prepared,domain,source,partialRef,finalAttempt,p,u.nonce(),stamp,stamp+8,id,signed(PURPOSE,u.bytes(),key));
        }
        public void verify(Mode expected,Domain actual,Pin market,Pin auth,Instant now){
            AuthzContract.check(expected==mode&&domain==actual&&market!=null&&auth!=null&&!market.key().equals(auth.key())
                    &&accepted.actor()==target.source().receiver()&&reviewed.actor()!=target.source().outgoing()&&reviewed.actor()!=target.source().receiver()
                    &&accepted.recipientBroker()==reviewed.recipientBroker()&&reviewed.recipientBroker()==activation.recipientBroker()
                    &&activation.issued()>=reviewed.issued()&&reviewed.issued()>=accepted.issued()&&issued>=activation.issued(),AuthzErrorCode.PERMISSION_DENIED);
            verifySignature(PURPOSE,bytes(),issued,expires,keyId,signature,market,now);
            accepted.verify(Action.RECIPIENT_ACCEPT,target,accepted.request(),target.source().receiver(),accepted.originalRequestDigest(),
                    target.manifestDigest(),auth,Instant.ofEpochSecond(accepted.issued()));
            String prior=digest(Action.RECIPIENT_ACCEPT.name()+"\n"+target.binding()+"\n"+accepted.actor()+"\n"+accepted.request()+"\n"+target.manifestDigest());
            reviewed.verify(Action.INDEPENDENT_REVIEW,target,reviewed.request(),reviewed.actor(),reviewed.originalRequestDigest(),prior,auth,Instant.ofEpochSecond(reviewed.issued()));
            AuthzContract.check(approval.equals(digest(Action.INDEPENDENT_REVIEW.name()+"\n"+target.binding()+"\n"+reviewed.actor()+"\n"+reviewed.request()+"\n"+prior)),AuthzErrorCode.PERMISSION_DENIED);
            String fence=digest(approval+"\n"+String.join("\n",Arrays.stream(Domain.values()).map(prepared::get).toList()));
            // 原不可逆ACTIVATE只按原时刻核真，不能由当前操作制造替代审批或新用户身份。
            activation.verify(Action.ACTIVATE,target,HrHandoffAuthorityRpc.activationKey(target,reviewed.request()),reviewed.actor(),
                    reviewed.originalRequestDigest(),fence,auth,Instant.ofEpochSecond(activation.issued()));
        }
    }
    record View(String commandProof,Domain domain,String target,String page,String partialRef,State state,String localEffect,int count,
                String effectReceipt,long issued,long expires,String keyId,String signature) implements Serializable{
        private static final String PURPOSE="bkanent:domain-to-marketing:hr-committed-page-view:v1";
        public View{
            AuthzContract.hash(commandProof);AuthzContract.hash(target);AuthzContract.hash(page);AuthzContract.hash(partialRef);
            AuthzContract.require(domain!=null&&state!=null&&count>=0&&count<=HrHandoffJdbcPages.PAGE_SIZE);
            if(state==State.EFFECT_RECORDED)AuthzContract.hash(localEffect);else AuthzContract.require(localEffect==null&&count==0&&effectReceipt==null);
            if(effectReceipt!=null)AuthzContract.hash(effectReceipt);
            AuthzContract.period(issued,expires,8);AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private byte[] bytes(){return ascii(String.join("\n",commandProof,domain.name(),target,page,partialRef,state.name(),Objects.toString(localEffect,"-"),
                Integer.toString(count),Objects.toString(effectReceipt,"-"),Long.toString(issued),Long.toString(expires),keyId));}
        public static View sign(Command c,State state,String effect,int count,String complete,Instant now,String id,PrivateKey key){
            var u=new View(c.proof(),c.domain(),c.target().binding(),c.page().digest(),c.partialRef(),state,effect,count,complete,now.getEpochSecond(),c.expires(),id,null);
            u.matches(c);return new View(u.commandProof(),u.domain(),u.target(),u.page(),u.partialRef(),u.state(),u.localEffect(),u.count(),
                    u.effectReceipt(),u.issued(),u.expires(),id,signed(PURPOSE,u.bytes(),key));
        }
        private void matches(Command c){
            var p=c.page();boolean last=p.last()&&(p.family().ordinal()+1==Family.values().length||Family.values()[p.family().ordinal()+1].domain()!=c.domain());
            AuthzContract.check(commandProof.equals(c.proof())&&domain==c.domain()&&target.equals(c.target().binding())&&page.equals(p.digest())
                    &&partialRef.equals(c.partialRef())&&issued>=c.issued()&&expires<=c.expires()
                    &&(state==State.EFFECT_RECORDED?count==p.items().size()&&last==(effectReceipt!=null):c.mode()==Mode.OBSERVE),AuthzErrorCode.PERMISSION_DENIED);
        }
        public void verify(Command c,Pin domainPin,Instant now){matches(c);verifySignature(PURPOSE,bytes(),issued,expires,keyId,signature,domainPin,now);}
    }
    private static byte[] ascii(String s){return s.getBytes(StandardCharsets.US_ASCII);}
    private static String signed(String purpose,byte[] data,PrivateKey key){
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,data,key));
    }
    private static void verifySignature(String purpose,byte[] bytes,long issued,long expires,String id,String sig,Pin pin,Instant now){
        try{AuthzContract.check(pin!=null&&pin.id().equals(id)&&sig!=null&&now.getEpochSecond()>=issued&&now.getEpochSecond()<expires
                &&ServiceIdentityCrypto.verify(purpose,AuthzContract.ALGORITHM,bytes,ServiceIdentityCrypto.decodeSignature(sig),pin.key()),AuthzErrorCode.PERMISSION_DENIED);}
        catch(IllegalArgumentException invalid){throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    }
}
