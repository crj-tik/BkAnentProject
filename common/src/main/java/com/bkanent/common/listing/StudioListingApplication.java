package com.bkanent.common.listing;

import com.bkanent.common.authz.*;
import com.bkanent.common.rag.RagAuthEnvelope;

import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 对话办理一次房源上架申请；请求、业主核验与两个方向的回执各自使用独立用途。 */
public final class StudioListingApplication {
    public static final String AGENT = "agent-service", LISTING = "listing-master-service", CUSTOMER = "customer-service";
    public static final String OPERATION = "listing.status.update.own";
    private StudioListingApplication() {}

    public record Command(String requestId, String workId, String runId, long listingId, long expectedVersion,
                          String authHash) implements Serializable {
        public Command {
            require(id(requestId) && id(workId) && id(runId) && listingId > 0 && expectedVersion >= 0
                    && authHash != null && authHash.matches("[0-9a-f]{64}"));
        }
        /** 固定原目标摘要不包含回调时必须重新取得的当前授权摘要。 */
        public String intentHash(String session){require(id(session));return hash("studio.listing-application.intent.v1",requestId,workId,runId,session,Long.toString(listingId),Long.toString(expectedVersion));}
        public String digest() {
            return hash("studio.listing-application.submit.v1", AGENT, LISTING, OPERATION, requestId, workId, runId,
                    Long.toString(listingId), Long.toString(expectedVersion), authHash);
        }
    }

    public static final AuthzRpcOperation BIND_RPC = AuthzRpcOperation.BIND_STUDIO_LISTING_SUBMISSION;
    private static final String ISSUER_DOMAIN = "bkanent:auth:studio-listing-submission:v1";

    /** Agent 的调用证明绑定整个父授权、原签名、子相关项和本次精确命令。 */
    public static String submissionBindingHash(Command command, Delegation parent, ExecutionBinding child) {
        require(command != null && parent != null && child != null && parent.issuerProof() == null);
        return hash("studio.listing-application.auth-bind.v1", command.digest(),
                AuthzCanonicalHash.signedResponseHash(parent.ingress()),
                AuthzCanonicalHash.executionBindingRequestHash(parent.ingress(), parent.execution()),
                AuthzCanonicalHash.signedResponseHash(parent.bound()),
                AuthzCanonicalHash.executionBindingRequestHash(parent.ingress(), child));
    }

    /** 同一安全确认机制，仍使用独立房源命令的全部原字段与签发协议。 */
    public static String approvalBindingHash(Command command,Delegation parent,ExecutionBinding child,RequestBinding entry,String credential,
            StudioScopedAction.ApprovalAnchor admitted,StudioScopedAction.ApprovalResume resume){
        require((admitted==null)!=(resume==null)&&entry!=null);
        return hash("studio.listing-application.approval-bind.v1",submissionBindingHash(command,parent,child),
                AuthzCanonicalHash.resolveRequestHashFromDigest(credential,entry),admitted==null?"-":admitted.digest(),resume==null?"-":resume.digest());
    }

    /** 与通用 bind 分域签名，证明独立专账已受理。普通 Auth 运行票无法替代。 */
    public record IssuerProof(long issued, long expires, String keyId, String signature) implements Serializable {
        public IssuerProof {
            require(issued > 0 && expires > issued && expires - issued <= AuthzDeadlines.REQUEST_SECONDS
                    && id(keyId));
            ServiceIdentityCrypto.decodeSignature(signature);
        }
        @Override public String toString() { return "StudioListingIssuerProof[受限]"; }
    }
    public record SubmissionGrant(AuthzResponse bound, IssuerProof issuerProof) implements Serializable {
        public SubmissionGrant { require(bound != null && issuerProof != null); }
        @Override public String toString() { return "StudioListingSubmissionGrant[受限]"; }
    }
    /** 仅 Auth 持签发私钥；期限由父授权、当前权限和来件证明共同收紧。 */
    public static SubmissionGrant issue(Command command, AuthzResponse ingress, ExecutionBinding child,
            AuthzResponse bound, Instant now, long deadline, String keyId, PrivateKey key) {
        long at = now.getEpochSecond();
        long until = Math.min(deadline, new Delegation(ingress, child, bound).deadline());
        require(at < until && command.digest().equals(child.executionHash()));
        var sig = ServiceIdentityCrypto.sign(ISSUER_DOMAIN, AuthzContract.ALGORITHM,
                grantBytes(command, ingress, child, bound, at, until, keyId), key);
        return new SubmissionGrant(bound, new IssuerProof(at, until, keyId, ServiceIdentityCrypto.encodeSignature(sig)));
    }
    private static byte[] grantBytes(Command command, AuthzResponse ingress, ExecutionBinding child,
            AuthzResponse bound, long at, long until, String keyId) {
        return hash("studio.listing-application.auth-issued.v1", command.digest(),
                AuthzCanonicalHash.signedResponseHash(ingress), AuthzCanonicalHash.executionBindingRequestHash(ingress, child),
                AuthzCanonicalHash.signedResponseHash(bound), Long.toString(at), Long.toString(until), keyId)
                .getBytes(StandardCharsets.US_ASCII);
    }

    /** 本次签名执行是单操作；原入口的客户读权仅用作核验前提，不产生通用转授权。 */
    public record Delegation(AuthzResponse ingress, ExecutionBinding execution, AuthzResponse bound, IssuerProof issuerProof) implements Serializable {
        public Delegation(AuthzResponse ingress, ExecutionBinding execution, AuthzResponse bound) { this(ingress, execution, bound, null); }
        public Delegation { require(ingress != null && execution != null && bound != null); }

        public void verify(Command command, Map<String, PublicKey> authority, Instant now) {
            AuthzSignature.verifyExecutionBindingResponse(ingress, execution, bound, authority, now);
            var current = bound.context();
            // 真实登录的有效角色、公司、门店、经纪身份须与 Auth 绑定后完全相同；不使用兼容管理员标记。
            if (command == null || issuerProof == null || !AGENT.equals(execution.callerService())
                    || !command.authHash().equals(AuthzCanonicalHash.signedResponseHash(ingress))
                    || !command.runId().equals(execution.runId()) || !command.digest().equals(execution.executionHash())
                    || !List.of(OPERATION).equals(execution.operations())
                    || !positive(current.companyId()) || !positive(current.orgStoreId())
                    || !positive(current.businessIdentities().get("BROKER")))
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            if (now.getEpochSecond() < issuerProof.issued() || now.getEpochSecond() >= deadline())
                throw new AuthzException(AuthzErrorCode.EXPIRED);
            var key = authority.get(issuerProof.keyId());
            if (key == null || !issuerProof.keyId().equals(current.keyId()) || issuerProof.issued() < current.issuedAtEpochSecond()
                    || !ServiceIdentityCrypto.verify(ISSUER_DOMAIN, AuthzContract.ALGORITHM,
                    grantBytes(command, ingress, execution, bound, issuerProof.issued(), issuerProof.expires(), issuerProof.keyId()),
                    ServiceIdentityCrypto.decodeSignature(issuerProof.signature()), key))
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }

        public long deadline() {
            // 取原入口、运行绑定及当前快照中的最短有效期，任何下游回执都不能续期。
            return Math.min(issuerProof == null ? Long.MAX_VALUE : issuerProof.expires(), Math.min(execution.expiresAtEpochSecond(), Math.min(
                    AuthzDeadlines.effectiveDeadline(ingress.context(), ingress.snapshot(), ingress.freshness()),
                    AuthzDeadlines.effectiveDeadline(bound.context(), bound.snapshot(), bound.freshness()))));
        }
        @Override public String toString() { return "StudioListingDelegation[受限]"; }
    }

    /** 只有 Listing 读取当前管理行后才生成；不让 Agent 或对话客户端选择业主编号。 */
    public record OwnerCheck(String requestId, Command command, long ownerCustomerId) implements Serializable {
        public OwnerCheck { require(id(requestId) && command != null && ownerCustomerId > 0); }
        public String digest() {
            return hash("studio.listing-application.owner-check.v1", LISTING, CUSTOMER, requestId,
                    command.digest(), Long.toString(ownerCustomerId));
        }
        @Override public String toString() { return "StudioListingOwnerCheck[受限]"; }
    }

    public record OwnerReply(boolean verified, Long ownerIdentityRevision, RagAuthEnvelope proof) implements Serializable {
        public OwnerReply { require(proof != null && validResult(verified, ownerIdentityRevision)); }
    }
    public static String ownerResponseDigest(OwnerCheck request, boolean verified, Long revision) {
        require(request != null && validResult(verified, revision));
        return hash("studio.listing-application.owner-result.v1", CUSTOMER, LISTING, request.digest(),
                Boolean.toString(verified), verified ? revision.toString() : "-");
    }

    /** 仅受理回执，不含业主原文；不得解释为批准或已上架。 */
    public record Fact(String applicationId, long listingId, long submittedListingVersion, String status) implements Serializable {
        public Fact { require(id(applicationId) && listingId > 0 && submittedListingVersion >= 0 && "PENDING".equals(status)); }
    }
    public record Reply(Fact fact, RagAuthEnvelope proof) implements Serializable {
        public Reply { require(fact != null && proof != null); }
    }
    public static String responseDigest(Command command, Fact fact) {
        require(command != null && fact != null && command.listingId() == fact.listingId()
                && command.expectedVersion() == fact.submittedListingVersion());
        return hash("studio.listing-application.receipt.v1", LISTING, AGENT, command.digest(), fact.applicationId(),
                Long.toString(fact.listingId()), Long.toString(fact.submittedListingVersion()), fact.status());
    }

    private static boolean validResult(boolean verified, Long revision) {
        return verified ? revision != null && revision >= 0 : revision == null;
    }
    private static boolean positive(Long n) { return n != null && n > 0; }
    private static boolean id(String s) { return s != null && s.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"); }
    private static void require(boolean valid) { if (!valid) throw new IllegalArgumentException("房源上架申请证明无效"); }
    private static String hash(String... parts) {
        var bytes = new StringBuilder();
        for (String p : parts) bytes.append(p.length()).append(':').append(p);
        return AuthzCanonicalHash.bodyHash(bytes.toString().getBytes(StandardCharsets.UTF_8));
    }
}
