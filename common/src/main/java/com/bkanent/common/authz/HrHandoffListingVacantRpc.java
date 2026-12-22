package com.bkanent.common.authz;

import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.*;

/** 同一交接原案在 Listing 的检查、准备和生效，权限与签名用途不与其它域互用。 */
public interface HrHandoffListingVacantRpc {
    String SWITCH="handoff.hr-rehearsal.listing-case-execution-enabled";
    String GROUP="isolated-hr-case-listing";
    String VERSION="1.0.0";
    String SIGN="bkanent:marketing-to-listing:hr-handoff:business-domain:";
    DomainReceipt apply(Order order);
    String COVERAGE_SWITCH="handoff.hr-rehearsal.listing-physical-vacancy-enabled";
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
                   ||!ServiceIdentityCrypto.verify("bkanent:marketing-to-listing:hr-case-source:v1",AuthzContract.ALGORITHM,bytes(),
                        ServiceIdentityCrypto.decodeSignature(signature),key.key()))throw denied();
            }catch(IllegalArgumentException invalid){throw denied();}
        }
        public static ScopeRequest sign(Read read,Target t,SourceSeal p,UUID nonce,Instant at,Pin sender,PrivateKey key){
            long seconds=at.getEpochSecond();
            var u=new ScopeRequest(read,t,p,nonce,seconds,seconds+8,sender.id(),null);
            return new ScopeRequest(read,t,p,nonce,seconds,seconds+8,sender.id(),ServiceIdentityCrypto.encodeSignature(
                ServiceIdentityCrypto.sign("bkanent:marketing-to-listing:hr-case-source:v1",AuthzContract.ALGORITHM,u.bytes(),key)));
        }
    }
    SourceSeal source(ScopeRequest request);
    HrHandoffAuthorityRpc.RightsSeal rights(ScopeRequest request);
    default CompletedTradeProof completedTrade(CompletedTradeRead request){throw denied();}

    /** 仅复核已完成同案的确切成交历史源，不接受任意房源读或原人会话。 */
    record CompletedTradeRead(Target target,long broker,String listingEffect,long listing,long listingVersion,String basis,
                              UUID nonce,long issued,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:marketing-to-listing:hr-completed-trade-source:v1";
        public CompletedTradeRead {
            if(target==null||broker<1||!hash(listingEffect)||listing<1||listingVersion<0||basis==null
                    ||!basis.matches("transfer-completion:[a-f0-9]{64}")||nonce==null||keyId==null)throw denied();
        }
        byte[] bytes(){return ascii(String.join("\n",target.binding(),Long.toString(broker),listingEffect,Long.toString(listing),
                Long.toString(listingVersion),basis,nonce.toString(),Long.toString(issued),Long.toString(expires),keyId));}
        String binding(){return digest(new String(bytes(),StandardCharsets.US_ASCII)+"\n"+signature);}
        public static CompletedTradeRead sign(Target t,long broker,String effect,long listing,long version,String basis,Instant at,Pin pin,PrivateKey key){
            long time=at.getEpochSecond();
            var u=new CompletedTradeRead(t,broker,effect,listing,version,basis,UUID.randomUUID(),time,time+8,pin.id(),null);
            return new CompletedTradeRead(t,broker,effect,listing,version,basis,u.nonce(),time,time+8,pin.id(),seal(PURPOSE,u.bytes(),key));
        }
        public void verify(Pin pin,Instant now){requireSeal(PURPOSE,bytes(),signature,keyId,issued,expires,pin,now);}
    }
    record CompletedTradeProof(String request,String member,String listingStatus,long issued,long expires,String keyId,String signature) implements Serializable {
        private static final String PURPOSE="bkanent:listing-to-marketing:hr-completed-trade-source:v1";
        public CompletedTradeProof {
            if(!hash(request)||!hash(member)||keyId==null||!("ON_SALE".equals(listingStatus)||"SOLD".equals(listingStatus)))throw denied();
        }
        private byte[] bytes(){return ascii(String.join("\n",request,member,listingStatus,Long.toString(issued),Long.toString(expires),keyId));}
        public static CompletedTradeProof sign(CompletedTradeRead q,String member,String listingStatus,Instant now,Pin pin,PrivateKey key){
            var u=new CompletedTradeProof(q.binding(),member,listingStatus,now.getEpochSecond(),q.expires(),pin.id(),null);
            return new CompletedTradeProof(u.request(),member,listingStatus,u.issued(),u.expires(),u.keyId(),seal(PURPOSE,u.bytes(),key));
        }
        public void verify(CompletedTradeRead q,Pin pin,Instant now){
            if(q==null||!q.binding().equals(request)||issued<q.issued()||expires>q.expires())throw denied();
            requireSeal(PURPOSE,bytes(),signature,keyId,issued,expires,pin,now);
        }
    }
    private static String seal(String purpose,byte[] body,PrivateKey key){
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,body,key));
    }
    private static void requireSeal(String purpose,byte[] body,String signature,String id,long issued,long expires,Pin pin,Instant now){
        try{
            long at=now.getEpochSecond();
            if(pin==null||!pin.id().equals(id)||signature==null||issued<=0||issued>at||at>=expires||expires-issued>8
                ||!ServiceIdentityCrypto.verify(purpose,AuthzContract.ALGORITHM,body,ServiceIdentityCrypto.decodeSignature(signature),pin.key()))
                throw denied();
        }catch(IllegalArgumentException malformed){throw denied();}
    }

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
