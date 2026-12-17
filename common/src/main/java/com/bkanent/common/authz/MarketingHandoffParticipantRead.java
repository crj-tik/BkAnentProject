package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.UUID;

/** 本案 GET 的服务间身份核验；不能用于枚举、签收或改业务数据。 */
public record MarketingHandoffParticipantRead(UUID caseRef,long archiveVersion,long assignmentVersion,long dutyVersion,
        long company,long outgoing,long receiver,long originalStore,long originalMembership,String cutHash,String projectionHash)
        implements Serializable {
    public static final String CALLER="marketing-content-service";
    public static final String PREFIX="/marketing/handoff/cases/";
    private static final String DOMAIN="bkanent:auth:marketing-handoff-participant-live:v1";

    public MarketingHandoffParticipantRead {
        AuthzContract.require(caseRef!=null && archiveVersion>0 && assignmentVersion>0 && dutyVersion>0 && company>0
                && outgoing>0 && receiver>0 && outgoing!=receiver && originalStore>0 && originalMembership>0);
        AuthzContract.hash(cutHash); AuthzContract.hash(projectionHash);
    }
    public String path() { return PREFIX+caseRef+"/versions/"+archiveVersion+"/participant-list"; }
    private String canonical() {
        return caseRef+":"+archiveVersion+":"+assignmentVersion+":"+dutyVersion+":"+company+":"+outgoing+":"+receiver
                +":"+originalStore+":"+originalMembership+":"+cutHash+":"+projectionHash;
    }
    public String callerHash(RequestBinding origin,AuthzResponse ingress) {
        return hash(DOMAIN+"\n"+canonical()+"\n"+AuthzCanonicalHash.requestBindingHash(origin)+"\n"+AuthzCanonicalHash.signedResponseHash(ingress));
    }
    public long requireOriginal(RequestBinding origin,String credentialDigest,AuthzResponse ingress,Instant now) {
        check(origin!=null && ingress!=null && credentialDigest!=null);
        var c=ingress.context();
        // 不接受转发成其他资源的凭据、查询参数、Agent 内部会话或客户端自报身份。
        check("gateway".equals(origin.callerService()) && CALLER.equals(origin.audience()) && CALLER.equals(c.audience())
                && "GET".equals(origin.method()) && path().equals(origin.originalPath()) && path().equals(origin.targetPath())
                && origin.query().isEmpty() && origin.runId()==null && origin.sessionId()==null && c.runId()==null && c.sessionId()==null
                && origin.requestId().equals(c.requestId()) && origin.nonce().equals(c.nonce())
                && origin.policyDigest().equals(c.policyDigest()) && hash("").equals(origin.bodyHash())
                && c.requestHash().equals(AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest,origin))
                && Long.valueOf(company).equals(c.businessIdentities().get(AuthzContract.COMPANY_IDENTITY)));
        if (now.getEpochSecond()<origin.issuedAtEpochSecond() || now.getEpochSecond()>=deadline(origin,ingress))
            throw new AuthzException(AuthzErrorCode.EXPIRED);
        long who=Long.parseLong(c.actorId()); check(who==outgoing || who==receiver); return who;
    }
    private static long deadline(RequestBinding origin,AuthzResponse ingress) {
        return Math.min(origin.expiresAtEpochSecond(),AuthzDeadlines.effectiveDeadline(ingress.context(),ingress.snapshot(),ingress.freshness()));
    }
    public Receipt issue(RequestBinding origin,AuthzResponse ingress,CallerProof proof,Instant now,String keyId,PrivateKey key) {
        long from=now.getEpochSecond(), until=Math.min(Math.min(from+5,deadline(origin,ingress)),proof.expiresAtEpochSecond());
        if (until<=from) throw new AuthzException(AuthzErrorCode.EXPIRED);
        check(callerHash(origin,ingress).equals(proof.requestHash()));
        var r=new Receipt(proof.requestHash(),proof.nonce(),from,until,keyId,null);
        return new Receipt(r.requestHash(),r.challenge(),from,until,keyId,ServiceIdentityCrypto.encodeSignature(
                ServiceIdentityCrypto.sign(DOMAIN,AuthzContract.ALGORITHM,r.bytes(),key)));
    }
    public void verify(Receipt reply,RequestBinding origin,AuthzResponse ingress,CallerProof proof,Instant now,String keyId,PublicKey key) {
        check(reply!=null && keyId.equals(reply.keyId()) && proof.nonce().equals(reply.challenge())
                && reply.requestHash().equals(proof.requestHash()) && reply.requestHash().equals(callerHash(origin,ingress))
                && reply.issuedAt()>=proof.issuedAtEpochSecond() && reply.expiresAt()<=proof.expiresAtEpochSecond()
                && reply.expiresAt()<=deadline(origin,ingress) && reply.signature()!=null
                && ServiceIdentityCrypto.verify(DOMAIN,AuthzContract.ALGORITHM,reply.bytes(),ServiceIdentityCrypto.decodeSignature(reply.signature()),key));
        if (now.getEpochSecond()<reply.issuedAt() || now.getEpochSecond()>=reply.expiresAt()) throw new AuthzException(AuthzErrorCode.EXPIRED);
    }
    private static void check(boolean valid) { AuthzContract.check(valid,AuthzErrorCode.PERMISSION_DENIED); }
    private static String hash(String value) { return AuthzCanonicalHash.bodyHash(value.getBytes(StandardCharsets.US_ASCII)); }
    @Override public String toString() { return "MarketingHandoffParticipantRead[受限]"; }

    public record Receipt(String requestHash,String challenge,long issuedAt,long expiresAt,String keyId,String signature) implements Serializable {
        public Receipt {
            AuthzContract.hash(requestHash);
            AuthzContract.require(challenge!=null && challenge.matches("[A-Za-z0-9_-]{43}"));
            AuthzContract.period(issuedAt,expiresAt,5);
            AuthzContract.signature(AuthzContract.ALGORITHM,keyId,signature);
        }
        private byte[] bytes() { return String.join("\n",requestHash,challenge,Long.toString(issuedAt),Long.toString(expiresAt),keyId).getBytes(StandardCharsets.US_ASCII); }
        @Override public String toString() { return "MarketingHandoffParticipantReceipt[受限]"; }
    }
}
