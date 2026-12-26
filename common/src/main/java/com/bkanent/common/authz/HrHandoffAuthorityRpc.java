package com.bkanent.common.authz;

import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.*;

/** 同案实际接收/审核短证，只供受信 Marketing，不替 HR 或用户执行任何操作。 */
public interface HrHandoffAuthorityRpc {
    String GROUP="handoff-hr-case-authority-isolated-v1", VERSION="1.0";
    String SWITCH="handoff.hr-rehearsal.case-authority-enabled";
    String PURPOSE="bkanent:marketing-to-auth:hr-case-authority:v1";
    UserSeal authorize(Request request);
    default HistoryReply historicalOriginalStore(HistoryProbe request) { throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
    record HistoryProbe(CaseSource exact,UUID nonce,long issued,long expires,String keyId,String signature) implements Serializable {
        private static final String HISTORY="bkanent:marketing-to-auth:hr-history-anchor:v1";
        public HistoryProbe { AuthzContract.require(exact!=null && nonce!=null); AuthzContract.period(issued,expires,8);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature); }
        public static HistoryProbe sign(CaseSource exact,Instant now,String keyId,PrivateKey signer) {
            var q=new HistoryProbe(exact,UUID.randomUUID(),now.getEpochSecond(),now.getEpochSecond()+8,keyId,null);
            return new HistoryProbe(exact,q.nonce,q.issued,q.expires,keyId,ServiceIdentityCrypto.encodeSignature(
                    ServiceIdentityCrypto.sign(HISTORY,AuthzContract.ALGORITHM,q.bytes(),signer)));
        }
        private byte[] bytes() { return ascii(String.join("\n",exact.caseRef().toString(),Long.toString(exact.company()),Long.toString(exact.outgoing()),
                Long.toString(exact.receiver()),exact.registeredDigest(),nonce.toString(),Long.toString(issued),Long.toString(expires),keyId)); }
        private String binding() { return HrHandoffCompletionEvidence.digest(new String(bytes(),StandardCharsets.US_ASCII)+"\n"+signature); }
        public void verify(Pin trusted,Instant now) { checkSignature(HISTORY,bytes(),issued,expires,keyId,signature,trusted,now); }
    }
    record HistoryReply(String requestDigest,long store,long issued,long expires,String keyId,String signature) implements Serializable {
        private static final String HISTORY="bkanent:auth-to-marketing:hr-history-anchor:v1";
        public HistoryReply { AuthzContract.hash(requestDigest); AuthzContract.require(store>=0); AuthzContract.period(issued,expires,8);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature); }
        public static HistoryReply sign(HistoryProbe q,long store,Instant now,String keyId,PrivateKey signer) {
            var p=new HistoryReply(q.binding(),store,now.getEpochSecond(),q.expires(),keyId,null);
            return new HistoryReply(p.requestDigest,store,p.issued,p.expires,keyId,ServiceIdentityCrypto.encodeSignature(
                    ServiceIdentityCrypto.sign(HISTORY,AuthzContract.ALGORITHM,p.bytes(),signer)));
        }
        private byte[] bytes() { return ascii(requestDigest+"\n"+store+"\n"+issued+"\n"+expires+"\n"+keyId); }
        public void verify(HistoryProbe q,Pin trusted,Instant now) {
            AuthzContract.check(q.binding().equals(requestDigest) && issued>=q.issued() && expires<=q.expires(),AuthzErrorCode.PERMISSION_DENIED);
            checkSignature(HISTORY,bytes(),issued,expires,keyId,signature,trusted,now);
        }
    }


    record RightsSeal(Domain domain,String target,long recipient,String sourceDigest,List<Long> departments,UUID nonce,
                      long issued,long expires,String keyId,String signature) implements Serializable {
        public RightsSeal {
            AuthzContract.require(domain!=null && recipient>0 && departments!=null && departments.size()<=8 && nonce!=null);
            AuthzContract.hash(target); AuthzContract.hash(sourceDigest); AuthzContract.period(issued,expires,10);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
            long before=0;
            for (Long id:departments) { AuthzContract.require(id!=null && id>before); before=id; }
            departments=List.copyOf(departments);
        }
        public byte[] bytes() { return ascii(domain.name()+"\n"+target+"\n"+recipient+"\n"+sourceDigest+"\n"
                +String.join(",",departments.stream().map(Object::toString).toList())+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId); }
        public void verify(Target t,SourceSeal source,Pin pin,Instant now) {
            verifyCapturedRoot(t,source.domain(),source.stableDigest(),source.nonce(),source.expires(),pin,now);
        }
        // 仅供本包已独立验域原采集签名的锚使用；旧完整来源验签仍走完全相同条件/原签名。
        void verifyCapturedRoot(Target t,Domain actualDomain,String actualRoot,UUID actualNonce,long sourceExpires,Pin pin,Instant now){
            AuthzContract.check(domain==actualDomain && target.equals(t.binding()) && recipient==t.source().receiver()
                    && sourceDigest.equals(actualRoot) && nonce.equals(actualNonce) && expires<=sourceExpires, AuthzErrorCode.PERMISSION_DENIED);
            checkSignature("bkanent:domain-to-auth:hr-case-rights:v1:"+HrHandoffCompletionEvidence.purposeToken(domain),bytes(),issued,expires,keyId,signature,pin,now);
        }
    }
    record DomainInput(SourceSeal source,RightsSeal rights) implements Serializable {
        public DomainInput { AuthzContract.require(source!=null && rights!=null); }
    }
    record Request(Action action,Target target,RequestBinding original,String credentialDigest,AuthzResponse ingress,UUID userRequest,
                   UUID actionRequest,String prior,List<DomainInput> domains,long issued,long expires,String keyId,String signature)
            implements Serializable {
        public Request {
            AuthzContract.require(action!=null && target!=null && original!=null && ingress!=null && userRequest!=null && actionRequest!=null
                    && domains!=null && domains.size()==(requiresLiveDomains(action) ? Domain.values().length : 0));
            AuthzContract.hash(credentialDigest); AuthzContract.hash(prior); AuthzContract.period(issued,expires,8);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
            int i=0;
            for (var in:domains) AuthzContract.require(in!=null && in.source().domain().ordinal()==i++);
            domains=List.copyOf(domains);
        }
        public static Request sign(Action action,Target t,RequestBinding binding,String credential,AuthzResponse ingress,UUID userRequest,
                UUID actionRequest,String prior,List<DomainInput> domains,Instant now,String keyId,PrivateKey key) {
            long at=now.getEpochSecond();
            long until=Math.min(at+8,binding.expiresAtEpochSecond());
            var u=new Request(action,t,binding,credential,ingress,userRequest,actionRequest,prior,domains,at,until,keyId,null);
            return new Request(action,t,binding,credential,ingress,userRequest,actionRequest,prior,domains,at,until,keyId,
                    ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(PURPOSE,AuthzContract.ALGORITHM,u.bytes(),key)));
        }
        public String originalDigest() { return HrHandoffCompletionEvidence.digest(AuthzCanonicalHash.requestBindingHash(original)+"\n"+credentialDigest); }
        public byte[] bytes() {
            var nested=domains.stream().map(x->HrHandoffCompletionEvidence.digest(
                    new String(x.source().bytes(),StandardCharsets.US_ASCII)+"\n"+x.source().signature()+"\n"
                            +new String(x.rights().bytes(),StandardCharsets.US_ASCII)+"\n"+x.rights().signature())).toList();
            return ascii(action.name()+"\n"+target.binding()+"\n"+originalDigest()+"\n"+AuthzCanonicalHash.signedResponseHash(ingress)+"\n"
                    +userRequest+"\n"+actionRequest+"\n"+prior+"\n"+String.join("\n",nested)+"\n"+issued+"\n"+expires+"\n"+keyId);
        }
        public void verifyCaller(Pin marketing,Instant now) {
            checkSignature(PURPOSE,bytes(),issued,expires,keyId,signature,marketing,now);
            var ctx=ingress.context();
            String path="/marketing/handoff/cases/"+target.source().caseRef()+"/versions/"+target.version()+"/"+verb(action);
            boolean reading=manifestRead(action)||statusRead(action);
            var currentPath="/marketing/handoff/cases/"+target.source().caseRef()+"/versions/0/participant-list";
            if(manifestRead(action)&&currentPath.equals(original.originalPath()))path=currentPath;
            if(reading)AuthzContract.check(userRequest.equals(manifestReadKey(original,credentialDigest))
                    && prior.equals(target.manifestDigest()),AuthzErrorCode.PERMISSION_DENIED);
            UUID actualKey=action==Action.ACTIVATE?activationKey(target,userRequest):userRequest;
            AuthzContract.check(actionRequest.equals(actualKey) && "gateway".equals(original.callerService())
                    && (reading?"GET":"POST").equals(original.method())
                    && "marketing-content-service".equals(original.audience()) && original.audience().equals(ctx.audience())
                    && path.equals(original.originalPath()) && path.equals(original.targetPath())
                    && (reading?original.query().equals(List.of(new RequestBinding.QueryParameter("handoff","hr"))):original.query().isEmpty())
                    && original.runId()==null && original.sessionId()==null && ctx.runId()==null && ctx.sessionId()==null
                    && original.requestId().equals(ctx.requestId()) && original.nonce().equals(ctx.nonce()) && original.policyDigest().equals(ctx.policyDigest())
                    && AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest,original).equals(ctx.requestHash())
                    && HrHandoffCompletionEvidence.digest(reading?"":userRequest+"\n"+target.manifestDigest()+"\n").equals(original.bodyHash())
                    && now.getEpochSecond()<original.expiresAtEpochSecond(),AuthzErrorCode.PERMISSION_DENIED);
        }
        public Set<Long> verifyDomainInputs(Map<Domain,Pin> pins,Instant now) {
            var homes=new TreeSet<Long>(); var seals=new ArrayList<SourceSeal>();
            var exact=HrHandoffCompletionEvidence.caseKey(target.source(),target.originalStore());
            for (var entry:domains) {
                var s=entry.source(); var pin=pins.get(s.domain());
                s.verify(s.domain(),exact,s.nonce(),pin,now);
                entry.rights().verify(target,s,pin,now);
                homes.addAll(entry.rights().departments()); seals.add(s);
            }
            HrHandoffStoreDraftJoin.requirePaired(seals);
            AuthzContract.check(target.manifestDigest().equals(HrHandoffCompletionEvidence.digest(manifest(target.source(),target.originalStore(),seals))),
                    AuthzErrorCode.CONTEXT_CONFLICT);
            return Set.copyOf(homes);
        }
    }
    static String manifest(CaseSource source,long store,List<SourceSeal> seals) {
        AuthzContract.require(seals!=null && seals.size()==Domain.values().length);
        var exact=HrHandoffCompletionEvidence.caseKey(source,store); var rows=new ArrayList<String>(); var seen=new HashSet<String>();
        rows.add("HR_CASE_SET_V1:"+exact); int index=0;
        for (var s:seals) {
            AuthzContract.require(s!=null && s.domain().ordinal()==index++ && exact.equals(s.caseKey()));
            rows.add(s.domain().name()+":"+s.stableDigest());
            for (var f:s.cuts()) {
                rows.add(f.family().name()+":"+f.coverageRevision()+":"+f.items().size());
                for (var item:f.items()) {
                    AuthzContract.check(seen.add(item.opaqueRef()),AuthzErrorCode.CONTEXT_CONFLICT);
                    rows.add(item.opaqueRef()+":"+item.versionDigest());
                }
            }
        }
        return String.join("\n",rows);
    }
    /** 按同案根核完整归档：旧清单原字节不变；十进制数量由实际源决定，不设业务项上限。 */
    static List<FamilyCut> parseManifest(Target target,String archived) {
        if(target==null||archived==null||!target.manifestDigest().equals(HrHandoffCompletionEvidence.digest(archived)))throw conflict();
        var exact=HrHandoffCompletionEvidence.caseKey(target.source(),target.originalStore());var rows=archived.split("\\n",-1);
        if(rows.length<2||!rows[0].equals("HR_CASE_SET_V1:"+exact))throw conflict();
        int i=1;var seen=new HashSet<String>();var all=new ArrayList<FamilyCut>();
        for(var d:Domain.values()){
            if(i>=rows.length||!rows[i].matches(d.name()+":[0-9a-f]{64}"))throw conflict();
            var domainDigest=rows[i++].substring(d.name().length()+1);
            var cuts=new ArrayList<FamilyCut>();
            for(var f:Family.values())if(f.domain()==d){
                if(i>=rows.length)throw conflict();var h=rows[i++].split(":",-1);
                if(h.length!=3||!h[0].equals(f.name())||!h[1].matches("[0-9a-f]{64}")||!h[2].matches("0|[1-9][0-9]*"))throw conflict();
                final int count;try{count=Integer.parseInt(h[2]);}catch(NumberFormatException invalid){throw conflict();}
                if(count>rows.length-i)throw conflict();
                String last="";var items=new ArrayList<Item>();
                for(int n=0;n<count;n++){
                    var row=rows[i++];
                    if(!row.matches("[0-9a-f]{64}:[0-9a-f]{64}"))throw conflict();
                    var ref=row.substring(0,64);
                    if(ref.compareTo(last)<=0||!seen.add(ref))throw conflict();
                    items.add(new Item(ref,row.substring(65)));last=ref;
                }
                var cut=new FamilyCut(f,h[1],items);cuts.add(cut);all.add(cut);
            }
            if(!domainDigest.equals(HrHandoffCompletionEvidence.sourceDigest(d,exact,cuts)))throw conflict();
        }
        if(i!=rows.length)throw conflict();
        return List.copyOf(all);
    }
    /** 只认同版完整归档中的特定原项；未知、重复、截断和错族均拒绝。 */
    static boolean archivedMember(Target target,String archived,Family family,Item item) {
        if(family==null||item==null)return false;
        try{return parseManifest(target,archived).stream().filter(f->f.family()==family).anyMatch(f->f.items().contains(item));}
        catch(AuthzException invalid){return false;}
    }
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    static UUID activationKey(Target t,UUID reviewRequest) { return UUID.nameUUIDFromBytes(ascii("activate:"+t.binding()+":"+reviewRequest)); }
    static boolean requiresLiveDomains(Action action) {
        return action==Action.RECIPIENT_ACCEPT || action==Action.INDEPENDENT_REVIEW || action==Action.ACTIVATE || manifestRead(action);
    }
    static boolean manifestRead(Action action) {
        return action==Action.RECIPIENT_MANIFEST_READ||action==Action.REVIEW_MANIFEST_READ;
    }
    static boolean statusRead(Action action) { return action==Action.RECIPIENT_STATUS_READ||action==Action.REVIEW_STATUS_READ; }
    static UUID manifestReadKey(RequestBinding binding,String credentialDigest) {
        return UUID.nameUUIDFromBytes(ascii("hr-manifest-read:"+AuthzCanonicalHash.requestBindingHash(binding)+":"+credentialDigest));
    }
    static String verb(Action action) { return switch(action) {
        case RECIPIENT_MANIFEST_READ, REVIEW_MANIFEST_READ -> "participant-list";
        case RECIPIENT_STATUS_READ, REVIEW_STATUS_READ -> "status";
        case RECIPIENT_ACCEPT -> "accept";
        case INDEPENDENT_REVIEW, ACTIVATE, REVIEW_RECEIPT_READ -> "approve";
        case INDEPENDENT_REJECT -> "reject";
        case REVIEW_REVOKE -> "revoke-review";
    }; }
    private static void checkSignature(String purpose,byte[] value,long issued,long expires,String keyId,String signature,Pin pin,Instant now) {
        try {
            AuthzContract.check(pin!=null && pin.id().equals(keyId) && signature!=null && now.getEpochSecond()>=issued && now.getEpochSecond()<expires
                    && ServiceIdentityCrypto.verify(purpose,AuthzContract.ALGORITHM,value,ServiceIdentityCrypto.decodeSignature(signature),pin.key()),
                    AuthzErrorCode.PERMISSION_DENIED);
        } catch (IllegalArgumentException bad) { throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    }
    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }
}
