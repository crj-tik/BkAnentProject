package com.bkanent.common.authz;

import com.bkanent.common.security.ServiceIdentityCrypto;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.Objects;

/** 隔离用途：只登记保存后的原店在岗事实，不提供部门、稿件归属或交接权限。 */
public interface HandoffStoreSaveWitnessRpc {
    String GROUP = "handoff-store-save-witness-v1";
    String VERSION = "1.0";
    String WRITE = "marketing.draft.write.own";
    String READ_LISTING = "listing.read";
    String CALL_DOMAIN = "bkanent:handoff:store-save-witness:agent:v1";
    String RECORD_DOMAIN = "bkanent:handoff:store-save-witness:auth:v1";

    boolean record(Request request);

    record Save(String run,String request,String root,String continuation,String receipt,
                String content,long revision,String hash) implements Serializable {
        public Save {
            AuthzContract.require(Proof.id(run) && Proof.id(request) && Proof.id(root) && Proof.id(continuation) && Proof.id(receipt)
                    && !root.equals(continuation) && !receipt.equals(continuation) && !root.equals(receipt)
                    && content!=null && content.matches("mwd-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}") && revision>0);
            AuthzContract.hash(hash);
        }
        public String receiptHash(long actor) {
            return Proof.digest("store-save-exact-receipt-v1",actor,run,request,root,continuation,receipt,draftHash());
        }
        public String draftHash() { return Proof.digest("store-save-exact-draft-v1",content,revision,hash); }
        @Override public String toString() { return "StoreSaveWitnessSave[受限]"; }
    }

    record Request(Save save,AuthzResponse authority,long issued,long expires,String signature) implements Serializable {
        public Request {
            Objects.requireNonNull(save); Objects.requireNonNull(authority);
            AuthzContract.period(issued,expires,5);
        }
        @Override public String toString() { return "StoreSaveWitnessRequest[受限]"; }
    }

    /** 本地签名工具不是 RPC 方法；仅 record 可出现在导出契约。 */
    final class Proof {
        private Proof() { }

        public static Request issue(Save save,AuthzResponse authority,Instant now,PrivateKey agent) {
            var context=authority.context();
            requireStore(save,context);
            long at=now.getEpochSecond();
            var signable=new Request(save,authority,at,Math.min(at+5,
                    AuthzDeadlines.effectiveDeadline(context,authority.snapshot(),authority.freshness())),null);
            return new Request(save,authority,at,signable.expires(),ServiceIdentityCrypto.encodeSignature(
                    ServiceIdentityCrypto.sign(CALL_DOMAIN,AuthzContract.ALGORITHM,requestBytes(signable),agent)));
        }

        public static void verify(Request request,PublicKey agent,Instant now) {
            long at=now.getEpochSecond();
            AuthzContract.check(request!=null && request.signature()!=null && request.issued()<=at && at<request.expires()
                    && ServiceIdentityCrypto.verify(CALL_DOMAIN,AuthzContract.ALGORITHM,requestBytes(request),
                       ServiceIdentityCrypto.decodeSignature(request.signature()),agent),AuthzErrorCode.PERMISSION_DENIED);
            requireStore(request.save(),request.authority().context());
        }

        private static void requireStore(Save save,AuthorizationContext context) {
            AuthzContract.check("agent-service".equals(context.audience()) && save.run().equals(context.runId())
                    && context.sessionId()!=null && context.companyId()!=null && context.orgStoreId()!=null
                    && context.departmentId()==null && context.allowedOperations().contains(WRITE),AuthzErrorCode.PERMISSION_DENIED);
        }

        private static byte[] requestBytes(Request request) {
            return bytes(AuthzCanonicalHash.signedResponseHash(request.authority()),
                    request.save().receiptHash(Long.parseLong(request.authority().context().actorId())),request.issued(),request.expires());
        }
        public static byte[] bytes(Object... values) {
            return String.join("\n",java.util.Arrays.stream(values).map(Objects::toString).toList()).getBytes(StandardCharsets.US_ASCII);
        }
        private static String digest(Object... values) { return AuthzCanonicalHash.bodyHash(bytes(values)); }
        private static boolean id(String value) { return value!=null && value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"); }
    }
}
