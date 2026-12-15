package com.bkanent.common.a2a.workflow;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** 分别由 Marketing 和 Agent 签署的短期、只读盘点证明。方向、字段和版本独立，不复用用户会话。 */
public final class MarketingRecoveryInventoryProof {
    public static final int LIMIT = 64;
    public static final long MAX_SECONDS = 20;
    private static final String REQUEST = "bkanent:marketing-to-agent:handoff-recovery:v1";
    private static final String RESPONSE = "bkanent:agent-to-marketing:handoff-recovery:v1";

    private static final String REVIEW_REQUEST = "bkanent:marketing-to-agent:handoff-live-review-inventory:v1";
    private static final String REVIEW_RESPONSE = "bkanent:agent-to-marketing:handoff-live-review-inventory:v1";
    private static final String REVIEW_OPAQUE = "bkanent:agent:handoff-live-review-item:v1";
    private static final String REVIEW_VERSION = "bkanent:agent:handoff-live-review-version:v1";

    public enum ReviewCoverage { UNPROVEN, PROVEN_EMPTY, EXACT_ITEMS }

    public record ReviewItem(String opaqueRef,String versionDigest) {
        public ReviewItem {
            check(opaqueRef!=null && opaqueRef.matches("[a-f0-9]{64}")
                    && versionDigest!=null && versionDigest.matches("[a-f0-9]{64}"));
        }
    }

    public record ReviewInventoryProof(String requestHash,long observedAt,ReviewCoverage coverage,
            List<ReviewItem> items,String keyId,String signature) {
        public ReviewInventoryProof { items=List.copyOf(items); }
    }

    public static RequestProof reviewInventoryRequest(Request request,String keyId,PrivateKey key) {
        return new RequestProof(request,keyId,sign(REVIEW_REQUEST,requestBytes(request,keyId),key));
    }

    public static Request verifyReviewInventoryRequest(RequestProof proof,String keyId,PublicKey key,Instant now) {
        check(proof!=null && Objects.equals(keyId,proof.keyId()));
        verify(REVIEW_REQUEST,requestBytes(proof.request(),proof.keyId()),proof.signature(),key);
        live(proof.request(),now);
        return proof.request();
    }

    public static ReviewItem reviewItem(Scope scope,String run,String originalSubmit,String approval,
            String ownedDraft,long revision,String hash,PrivateKey key) {
        // 私有标识只参与源端不可逆签名，不进入跨服证明或操作日志。
        String root=frame(scope.assignment().toString(),Long.toString(scope.company()),Long.toString(scope.department()),
                Long.toString(scope.outgoing()),run,originalSubmit,approval);
        return new ReviewItem(AuthzCanonicalHash.bodyHash(ascii(sign(REVIEW_OPAQUE,root.getBytes(StandardCharsets.UTF_8),key))),
                AuthzCanonicalHash.bodyHash(ascii(sign(REVIEW_VERSION,
                        frame(root,ownedDraft,Long.toString(revision),hash).getBytes(StandardCharsets.UTF_8),key))));
    }

    private static String frame(String... strings) {
        var wire=new StringBuilder();
        for (String field:strings) {
            check(field!=null && !field.isBlank());
            wire.append(field.length()).append(':').append(field);
        }
        return wire.toString();
    }

    public static ReviewInventoryProof reviewInventoryResponse(RequestProof request,ReviewCoverage coverage,
            List<ReviewItem> items,Instant observed,String keyId,PrivateKey key) {
        live(request.request(),observed);
        var unsigned=new ReviewInventoryProof(requestHash(request),observed.getEpochSecond(),coverage,items,keyId,null);
        return new ReviewInventoryProof(unsigned.requestHash(),unsigned.observedAt(),coverage,items,keyId,
                sign(REVIEW_RESPONSE,reviewInventoryBytes(unsigned),key));
    }

    public static ReviewInventoryProof verifyReviewInventoryResponse(RequestProof original,ReviewInventoryProof reply,String keyId,
            PublicKey key,Instant now) {
        check(reply!=null && Objects.equals(keyId,reply.keyId()));
        live(original.request(),now);
        verify(REVIEW_RESPONSE,reviewInventoryBytes(reply),reply.signature(),key);
        check(requestHash(original).equals(reply.requestHash()) && reply.observedAt()>=original.request().issuedAt()
                && reply.observedAt()<=now.getEpochSecond() && reply.observedAt()<original.request().expiresAt());
        return reply;
    }

    private static byte[] reviewInventoryBytes(ReviewInventoryProof proof) {
        check(proof.coverage()!=null && proof.items().size()<=LIMIT
                && (proof.coverage()==ReviewCoverage.EXACT_ITEMS)==!proof.items().isEmpty());
        var wire=new StringBuilder(frame(proof.keyId(),proof.requestHash(),Long.toString(proof.observedAt()),
                proof.coverage().name(),Integer.toString(proof.items().size())));
        String last="";
        for (var item:proof.items()) {
            check(last.compareTo(item.opaqueRef())<0);
            last=item.opaqueRef();
            wire.append(frame(item.opaqueRef(),item.versionDigest()));
        }
        return ascii(wire.toString());
    }

    private static final String FLIGHT_REQUEST="bkanent:marketing-to-agent:handoff-original-inflight-enum:v1";
    private static final String FLIGHT_RESPONSE="bkanent:agent-to-marketing:handoff-original-inflight-enum:v1";
    private static final String FLIGHT_REF="bkanent:agent:handoff-original-inflight-ref:v1";
    private static final String FLIGHT_VERSION="bkanent:agent:handoff-original-inflight-version:v1";

    public enum InFlightAction { SAVE, RETURN, APPROVE, KEEP_PRICE }
    public record InFlightItem(InFlightAction action,String opaqueRef,String versionDigest,String challengeJoin) {
        public InFlightItem {
            check(action!=null && digestText(opaqueRef) && digestText(versionDigest) && digestText(challengeJoin));
        }
    }

    public record InFlightProof(String requestHash,long observedAt,ReviewCoverage coverage,List<InFlightItem> items,
            String keyId,String signature) {
        public InFlightProof { items=List.copyOf(items); }
    }

    public static RequestProof inFlightRequest(Request request,String keyId,PrivateKey key) {
        return new RequestProof(request,keyId,sign(FLIGHT_REQUEST,requestBytes(request,keyId),key));
    }

    public static Request verifyInFlightRequest(RequestProof proof,String keyId,PublicKey key,Instant now) {
        check(proof!=null && Objects.equals(keyId,proof.keyId()));
        verify(FLIGHT_REQUEST,requestBytes(proof.request(),proof.keyId()),proof.signature(),key);
        live(proof.request(),now);
        return proof.request();
    }

    public static InFlightItem inFlightItem(Request original,MarketingSaveLineage.AgentCommand save,
            MarketingReturnLineage.Pending decision,String admissionHash,PrivateKey key) {
        check((save==null)!=(decision==null) && digestText(admissionHash));
        var origin=save!=null?save.origin():decision.origin();
        var scope=original.scope();
        var action=inFlightAction(save,decision);
        var work=frame(scope.assignment().toString(),Long.toString(scope.company()),Long.toString(scope.department()),
                origin.actor(),origin.run(),origin.request(),action.name());
        var material=inFlightMaterial(save,decision);
        // 归属、版和命令只在签名源本地；一次性关联摘要不能跨案用于查原请求。
        String opaque=AuthzCanonicalHash.bodyHash(ascii(sign(FLIGHT_REF,work.getBytes(StandardCharsets.UTF_8),key)));
        String version=AuthzCanonicalHash.bodyHash(ascii(sign(FLIGHT_VERSION,frame(work,admissionHash,material)
                .getBytes(StandardCharsets.UTF_8),key)));
        return new InFlightItem(action,opaque,version,inFlightJoin(original,save,decision));
    }

    public static String inFlightJoin(Request original,MarketingSaveLineage.AgentCommand save,MarketingReturnLineage.Pending decision) {
        check((save==null)!=(decision==null));
        return AuthzCanonicalHash.bodyHash(frame("agent-recovery-join-v1",original.nonce().toString(),
                original.scope().cutDigest(),inFlightMaterial(save,decision)).getBytes(StandardCharsets.UTF_8));
    }

    private static InFlightAction inFlightAction(MarketingSaveLineage.AgentCommand save,MarketingReturnLineage.Pending decision) {
        if (save!=null) return InFlightAction.SAVE;
        if (decision.completion()==null) return InFlightAction.RETURN;
        return decision.price()==null?InFlightAction.APPROVE:InFlightAction.KEEP_PRICE;
    }

    private static String inFlightMaterial(MarketingSaveLineage.AgentCommand save,MarketingReturnLineage.Pending decision) {
        var origin=save!=null?save.origin():decision.origin();
        var head=frame(inFlightAction(save,decision).name(),origin.actor(),Long.toString(origin.company()),
                Long.toString(origin.department()),origin.run(),origin.request(),origin.rootMessage());
        if (save!=null) return frame(head,save.continuation()==null?"WAITING_CONTINUATION":save.continuation());
        var continuation=decision.completion();
        var price=decision.price();
        var old=frame(head,decision.decision(),decision.waitMessage(),decision.approval(),decision.requestHash(),
                decision.content(),Long.toString(decision.revision()),decision.contentHash());
        if (continuation==null) return old;
        var completed=frame(old,continuation.message(),continuation.waitMessage(),continuation.dependency(),continuation.observation(),continuation.hash());
        return price==null?completed:frame(completed,price.originalApproval(),price.noticeHash());
    }

    public static InFlightProof inFlightResponse(RequestProof original,ReviewCoverage coverage,List<InFlightItem> rows,
            Instant observed,String keyId,PrivateKey key) {
        live(original.request(),observed);
        var reply=new InFlightProof(requestHash(original),observed.getEpochSecond(),coverage,rows,keyId,null);
        return new InFlightProof(reply.requestHash(),reply.observedAt(),coverage,rows,keyId,sign(FLIGHT_RESPONSE,inFlightBytes(reply),key));
    }

    public static InFlightProof verifyInFlightResponse(RequestProof original,InFlightProof proof,String keyId,PublicKey key,Instant now) {
        check(proof!=null && Objects.equals(keyId,proof.keyId()));
        live(original.request(),now);
        verify(FLIGHT_RESPONSE,inFlightBytes(proof),proof.signature(),key);
        check(requestHash(original).equals(proof.requestHash()) && proof.observedAt()>=original.request().issuedAt()
                && proof.observedAt()<=now.getEpochSecond() && proof.observedAt()<original.request().expiresAt());
        return proof;
    }

    private static byte[] inFlightBytes(InFlightProof proof) {
        check(proof.coverage()!=null && proof.items().size()<=LIMIT
                && (proof.coverage()==ReviewCoverage.EXACT_ITEMS)==!proof.items().isEmpty());
        var wire=new StringBuilder(frame(proof.keyId(),proof.requestHash(),Long.toString(proof.observedAt()),proof.coverage().name(),
                Integer.toString(proof.items().size())));
        var joins=new java.util.HashSet<String>();
        String last="";
        for (var row:proof.items()) {
            check(last.compareTo(row.opaqueRef())<0 && joins.add(row.challengeJoin()));
            last=row.opaqueRef();
            wire.append(frame(row.action().name(),row.opaqueRef(),row.versionDigest(),row.challengeJoin()));
        }
        return ascii(wire.toString());
    }

    private static boolean digestText(String value) { return value!=null && value.matches("[a-f0-9]{64}"); }

    private static final String PREPARE_REQUEST="bkanent:marketing-to-agent:handoff-original-prepare:v1";
    private static final String PREPARE_RESPONSE="bkanent:agent-to-marketing:handoff-original-prepare:v1";

    // 只有本域 DAO 使用直接标识，跨域响应只输出匿名项、版摘要和挑战绑定的对账位。
    public record PrepareAnchor(String task,String commandHash,String draft,long revision,String draftHash,
            String plan,long planVersion,String snapshotHash,String result) {
        public PrepareAnchor {
            check(validId(task) && digestText(commandHash) && validId(draft) && revision>0 && digestText(draftHash)
                    && validId(plan) && planVersion>0 && digestText(snapshotHash) && validId(result));
        }
        private String immutable() {
            return frame(task,commandHash,draft,Long.toString(revision),draftHash,plan,
                    Long.toString(planVersion),snapshotHash,result);
        }
    }

    private static boolean validId(String value) {
        return value!=null && value.matches("[A-Za-z0-9._:-]{1,128}");
    }

    public record PrepareItem(String opaqueRef,String versionDigest,String challengeJoin) {
        public PrepareItem { check(digestText(opaqueRef) && digestText(versionDigest) && digestText(challengeJoin)); }
    }

    public record PrepareProof(String requestHash,long observedAt,ReviewCoverage coverage,List<PrepareItem> items,
            String keyId,String signature) {
        public PrepareProof { items=List.copyOf(items); }
    }

    public static RequestProof prepareInventoryRequest(Request request,String keyId,PrivateKey key) {
        return new RequestProof(request,keyId,sign(PREPARE_REQUEST,requestBytes(request,keyId),key));
    }

    public static Request verifyPrepareInventoryRequest(RequestProof proof,String keyId,PublicKey key,Instant now) {
        check(proof!=null && Objects.equals(keyId,proof.keyId()));
        verify(PREPARE_REQUEST,requestBytes(proof.request(),proof.keyId()),proof.signature(),key);
        live(proof.request(),now);
        return proof.request();
    }

    public static String prepareJoin(Request request,PrepareAnchor anchor) {
        var s=request.scope();
        return AuthzCanonicalHash.bodyHash(ascii(frame(PREPARE_REQUEST,request.nonce().toString(),
                s.assignment().toString(),Long.toString(s.company()),Long.toString(s.department()),
                Long.toString(s.outgoing()),anchor.immutable())));
    }

    public static PrepareItem prepareItem(Request request,PrepareAnchor anchor,PrivateKey key) {
        var s=request.scope();
        var root=frame(s.assignment().toString(),Long.toString(s.company()),Long.toString(s.department()),
                Long.toString(s.outgoing()),anchor.task());
        return new PrepareItem(AuthzCanonicalHash.bodyHash(ascii(sign(PREPARE_RESPONSE+":ref",ascii(root),key))),
                AuthzCanonicalHash.bodyHash(ascii(sign(PREPARE_RESPONSE+":version",ascii(frame(root,anchor.immutable())),key))),
                prepareJoin(request,anchor));
    }

    private static final String PREPARE_RECEIPT_REQUEST="bkanent:marketing-to-agent:handoff-prepare-receipt-item:v1";
    private static final String PREPARE_RECEIPT_RESPONSE="bkanent:agent-to-marketing:handoff-prepare-receipt-item:v1";

    public record PrepareReceiptSelection(Request request,String opaqueRef,String versionDigest,String receiverCommandHash) {
        public PrepareReceiptSelection {
            check(request!=null && digestText(opaqueRef) && digestText(versionDigest) && digestText(receiverCommandHash));
        }
    }
    public record PrepareReceiptRequest(PrepareReceiptSelection selection,String keyId,String signature) { }
    public record PrepareReceiptProof(String challengeHash,long observedAt,PrepareItem item,String keyId,String signature) { }

    public static PrepareReceiptRequest prepareReceiptRequest(PrepareReceiptSelection selection,String keyId,PrivateKey key) {
        return new PrepareReceiptRequest(selection,keyId,sign(PREPARE_RECEIPT_REQUEST,prepareReceiptBytes(selection,keyId),key));
    }

    public static PrepareReceiptSelection verifyPrepareReceiptRequest(PrepareReceiptRequest signed,String keyId,PublicKey key,Instant now) {
        check(signed!=null && signed.selection()!=null && Objects.equals(keyId,signed.keyId()));
        verify(PREPARE_RECEIPT_REQUEST,prepareReceiptBytes(signed.selection(),keyId),signed.signature(),key);
        live(signed.selection().request(),now);
        return signed.selection();
    }

    public static PrepareReceiptProof prepareReceiptProof(PrepareReceiptRequest signed,PrepareItem item,Instant now,
            String keyId,PrivateKey key) {
        var selection=signed.selection();
        live(selection.request(),now);
        check(prepareItemMatches(selection,item));
        String hash=prepareReceiptHash(signed);
        long observed=now.getEpochSecond();
        return new PrepareReceiptProof(hash,observed,item,keyId,
                sign(PREPARE_RECEIPT_RESPONSE,prepareReceiptProofBytes(hash,observed,item,keyId),key));
    }

    public static PrepareItem verifyPrepareReceiptProof(PrepareReceiptRequest signed,PrepareReceiptProof proof,
            String keyId,PublicKey key,Instant now) {
        check(signed!=null && signed.selection()!=null && proof!=null && Objects.equals(keyId,proof.keyId()));
        var selection=signed.selection();
        live(selection.request(),now);
        check(prepareReceiptHash(signed).equals(proof.challengeHash()) && prepareItemMatches(selection,proof.item())
                && proof.observedAt()>=selection.request().issuedAt() && proof.observedAt()<=now.getEpochSecond()
                && proof.observedAt()<selection.request().expiresAt());
        verify(PREPARE_RECEIPT_RESPONSE,prepareReceiptProofBytes(proof.challengeHash(),proof.observedAt(),proof.item(),keyId),
                proof.signature(),key);
        return proof.item();
    }

    private static boolean prepareItemMatches(PrepareReceiptSelection selection,PrepareItem item) {
        return item!=null && selection.opaqueRef().equals(item.opaqueRef()) && selection.versionDigest().equals(item.versionDigest());
    }

    private static byte[] prepareReceiptBytes(PrepareReceiptSelection selection,String keyId) {
        return ascii(frame(new String(requestBytes(selection.request(),keyId),StandardCharsets.US_ASCII),selection.opaqueRef(),
                selection.versionDigest(),selection.receiverCommandHash()));
    }

    private static String prepareReceiptHash(PrepareReceiptRequest signed) {
        return AuthzCanonicalHash.bodyHash(ascii(frame(new String(prepareReceiptBytes(signed.selection(),signed.keyId()),
                StandardCharsets.US_ASCII),signed.signature())));
    }

    private static byte[] prepareReceiptProofBytes(String hash,long at,PrepareItem item,String keyId) {
        return ascii(frame(hash,Long.toString(at),item.opaqueRef(),item.versionDigest(),item.challengeJoin(),keyId));
    }

    public static PrepareProof prepareInventoryResponse(RequestProof request,ReviewCoverage coverage,List<PrepareItem> items,
            Instant observed,String keyId,PrivateKey key) {
        live(request.request(),observed);
        var reply=new PrepareProof(requestHash(request),observed.getEpochSecond(),coverage,items,keyId,null);
        return new PrepareProof(reply.requestHash(),reply.observedAt(),coverage,items,keyId,
                sign(PREPARE_RESPONSE,prepareBytes(reply),key));
    }

    public static PrepareProof verifyPrepareInventoryResponse(RequestProof request,PrepareProof reply,String keyId,
            PublicKey key,Instant now) {
        check(reply!=null && Objects.equals(keyId,reply.keyId()));
        live(request.request(),now);
        verify(PREPARE_RESPONSE,prepareBytes(reply),reply.signature(),key);
        check(requestHash(request).equals(reply.requestHash()) && reply.observedAt()>=request.request().issuedAt()
                && reply.observedAt()<=now.getEpochSecond() && reply.observedAt()<request.request().expiresAt());
        return reply;
    }

    private static byte[] prepareBytes(PrepareProof reply) {
        check(reply.coverage()!=null && reply.items().size()<=LIMIT
                && (reply.coverage()==ReviewCoverage.EXACT_ITEMS)==!reply.items().isEmpty());
        var wire=new StringBuilder(frame(reply.keyId(),reply.requestHash(),Long.toString(reply.observedAt()),
                reply.coverage().name(),Integer.toString(reply.items().size())));
        var joins=new HashSet<String>();
        String last="";
        for (var item:reply.items()) {
            check(last.compareTo(item.opaqueRef())<0 && joins.add(item.challengeJoin()));
            last=item.opaqueRef();
            wire.append(frame(item.opaqueRef(),item.versionDigest(),item.challengeJoin()));
        }
        return ascii(wire.toString());
    }

    private static final String CLICK_REQUEST="bkanent:marketing-to-agent:handoff-original-publish-click:v1";
    private static final String CLICK_RESPONSE="bkanent:agent-to-marketing:handoff-original-publish-click:v1";

    public enum ClickState { WAIT_LOGIN_NO_ATTEMPT, OUTCOME_UNKNOWN }

    public record ClickAnchor(ClickState state,PrepareAnchor original,String click,String waitMessage,String attempt,String receipt) {
        public ClickAnchor {
            check(state!=null && original!=null && validId(click) && validId(waitMessage) && !click.equals(waitMessage)
                    && (state==ClickState.WAIT_LOGIN_NO_ATTEMPT ? attempt==null && receipt==null : validId(attempt) && (receipt==null || validId(receipt))));
        }
        private String immutable() {
            return frame(state.name(),original.immutable(),click,waitMessage,
                    attempt==null?"NO_ATTEMPT":attempt,receipt==null?"NO_ATTEMPT_RECEIPT":receipt);
        }
    }

    public record ClickItem(ClickState state,String opaqueRef,String versionDigest,String challengeJoin) {
        public ClickItem { check(state!=null && digestText(opaqueRef) && digestText(versionDigest) && digestText(challengeJoin)); }
    }

    public record ClickProof(String requestHash,long observedAt,ReviewCoverage coverage,List<ClickItem> items,
            String keyId,String signature) {
        public ClickProof { items=List.copyOf(items); }
    }

    public static RequestProof clickInventoryRequest(Request request,String keyId,PrivateKey key) {
        return new RequestProof(request,keyId,sign(CLICK_REQUEST,requestBytes(request,keyId),key));
    }

    public static Request verifyClickInventoryRequest(RequestProof proof,String keyId,PublicKey key,Instant now) {
        check(proof!=null && Objects.equals(keyId,proof.keyId()));
        verify(CLICK_REQUEST,requestBytes(proof.request(),proof.keyId()),proof.signature(),key);
        live(proof.request(),now);
        return proof.request();
    }

    public static String clickJoin(Request request,ClickAnchor anchor) {
        var s=request.scope();
        return AuthzCanonicalHash.bodyHash(ascii(frame(CLICK_REQUEST,request.nonce().toString(),s.assignment().toString(),
                Long.toString(s.company()),Long.toString(s.department()),Long.toString(s.outgoing()),anchor.immutable())));
    }

    public static ClickItem clickItem(Request request,ClickAnchor anchor,PrivateKey key) {
        var s=request.scope();
        var root=frame(s.assignment().toString(),Long.toString(s.company()),Long.toString(s.department()),
                Long.toString(s.outgoing()),anchor.original().task(),anchor.click());
        return new ClickItem(anchor.state(),AuthzCanonicalHash.bodyHash(ascii(sign(CLICK_RESPONSE+":ref",ascii(root),key))),
                AuthzCanonicalHash.bodyHash(ascii(sign(CLICK_RESPONSE+":version",ascii(frame(root,anchor.immutable())),key))),
                clickJoin(request,anchor));
    }

    public static ClickProof clickInventoryResponse(RequestProof request,ReviewCoverage coverage,List<ClickItem> items,
            Instant observed,String keyId,PrivateKey key) {
        live(request.request(),observed);
        var reply=new ClickProof(requestHash(request),observed.getEpochSecond(),coverage,items,keyId,null);
        return new ClickProof(reply.requestHash(),reply.observedAt(),coverage,items,keyId,
                sign(CLICK_RESPONSE,clickBytes(reply),key));
    }

    public static ClickProof verifyClickInventoryResponse(RequestProof request,ClickProof reply,String keyId,
            PublicKey key,Instant now) {
        check(reply!=null && Objects.equals(keyId,reply.keyId()));
        live(request.request(),now);
        verify(CLICK_RESPONSE,clickBytes(reply),reply.signature(),key);
        check(requestHash(request).equals(reply.requestHash()) && reply.observedAt()>=request.request().issuedAt()
                && reply.observedAt()<=now.getEpochSecond() && reply.observedAt()<request.request().expiresAt());
        return reply;
    }

    private static byte[] clickBytes(ClickProof reply) {
        check(reply.coverage()!=null && reply.items().size()<=LIMIT
                && (reply.coverage()==ReviewCoverage.EXACT_ITEMS)==!reply.items().isEmpty());
        var wire=new StringBuilder(frame(reply.keyId(),reply.requestHash(),Long.toString(reply.observedAt()),
                reply.coverage().name(),Integer.toString(reply.items().size())));
        var joins=new HashSet<String>();
        String last="";
        for (var item:reply.items()) {
            check(last.compareTo(item.opaqueRef())<0 && joins.add(item.challengeJoin()));
            last=item.opaqueRef();
            wire.append(frame(item.state().name(),item.opaqueRef(),item.versionDigest(),item.challengeJoin()));
        }
        return ascii(wire.toString());
    }

    private MarketingRecoveryInventoryProof() { }

    public static RequestProof request(Request request, String keyId, PrivateKey key) {
        return new RequestProof(request, keyId, sign(REQUEST, requestBytes(request, keyId), key));
    }

    public static Request verifyRequest(RequestProof proof, String keyId, PublicKey key, Instant now) {
        check(proof != null && Objects.equals(keyId, proof.keyId()));
        verify(REQUEST, requestBytes(proof.request(), proof.keyId()), proof.signature(), key);
        live(proof.request(), now);
        return proof.request();
    }

    private static final String BLOCK_REQUEST = "bkanent:marketing-to-agent:handoff-review-blocker:v1";
    private static final String BLOCK_RESPONSE = "bkanent:agent-to-marketing:handoff-review-blocker:v1";

    public static RequestProof blockerRequest(Request request, String keyId, PrivateKey key) {
        return new RequestProof(request, keyId, sign(BLOCK_REQUEST, requestBytes(request, keyId), key));
    }

    public static Request verifyBlockerRequest(RequestProof proof, String keyId, PublicKey key, Instant now) {
        check(proof != null && Objects.equals(keyId, proof.keyId()));
        verify(BLOCK_REQUEST, requestBytes(proof.request(), proof.keyId()), proof.signature(), key);
        live(proof.request(), now);
        return proof.request();
    }

    public static BlockerProof blockerResponse(RequestProof original, boolean blocked, Instant observed,
            String keyId, PrivateKey key) {
        live(original.request(), observed);
        String digest = requestHash(original);
        long seen = observed.getEpochSecond();
        return new BlockerProof(digest, blocked, seen, keyId,
                sign(BLOCK_RESPONSE, blockerBytes(digest, blocked, seen, keyId), key));
    }

    public static boolean verifyBlockerResponse(RequestProof original, BlockerProof reply, String keyId,
            PublicKey key, Instant now) {
        check(reply != null && Objects.equals(keyId, reply.keyId()));
        live(original.request(), now);
        verify(BLOCK_RESPONSE, blockerBytes(reply.requestHash(), reply.blocked(), reply.observedAt(), keyId), reply.signature(), key);
        check(requestHash(original).equals(reply.requestHash()) && reply.observedAt() >= original.request().issuedAt()
                && reply.observedAt() <= now.getEpochSecond() && reply.observedAt() < original.request().expiresAt());
        return reply.blocked();
    }

    private static byte[] blockerBytes(String hash, boolean blocked, long at, String key) {
        check(hash != null && hash.matches("[a-f0-9]{64}") && at > 0 && key != null && key.matches("[A-Za-z0-9._:-]{1,96}"));
        return ascii(String.join("\n", key, hash, Boolean.toString(blocked), Long.toString(at)));
    }

    // 只签一个阻断位，不回原待办、会话或未知事项的数量。
    public record BlockerProof(String requestHash, boolean blocked, long observedAt, String keyId, String signature) { }

    public static ResponseProof response(RequestProof original, List<MarketingSaveLineage.AgentCommand> candidates,
                                         int notClassifiable, Instant observed, String keyId, PrivateKey key) {
        return response(original, candidates, List.of(), notClassifiable, observed, keyId, key);
    }

    public static ResponseProof response(RequestProof original, List<MarketingSaveLineage.AgentCommand> candidates,
                                         List<MarketingReturnLineage.Pending> returns, int notClassifiable,
                                         Instant observed, String keyId, PrivateKey key) {
        live(original.request(), observed);
        var reply = new Response(requestHash(original), observed.getEpochSecond(), candidates, notClassifiable, returns);
        exactScope(original.request(), reply);
        return new ResponseProof(reply, keyId, sign(RESPONSE, responseBytes(reply, keyId), key));
    }

    public static Response verifyResponse(RequestProof original, ResponseProof proof, String keyId,
                                          PublicKey key, Instant now) {
        check(proof != null && Objects.equals(keyId, proof.keyId()));
        live(original.request(), now);
        var reply = proof.response();
        verify(RESPONSE, responseBytes(reply, proof.keyId()), proof.signature(), key);
        check(requestHash(original).equals(reply.requestHash())
                && reply.observedAt() >= original.request().issuedAt()
                && reply.observedAt() <= now.getEpochSecond()
                && reply.observedAt() < original.request().expiresAt());
        exactScope(original.request(), reply);
        return reply;
    }

    private static void exactScope(Request request, Response response) {
        var scope = request.scope();
        var keys = new HashSet<List<String>>();
        for (var row : response.candidates()) {
            var origin = row.origin();
            // 只读源返回的仍是 Agent 未确认的原命令，不接受伪装成已完成的返回。
            check(Long.toString(scope.outgoing()).equals(origin.actor()) && scope.company() == origin.company()
                    && scope.department() == origin.department() && row.accepted() == null
                    && keys.add(List.of(origin.run(), origin.request())));
        }
        for (var row : response.returns()) {
            var origin = row.origin();
            check(Long.toString(scope.outgoing()).equals(origin.actor()) && scope.company() == origin.company()
                    && scope.department() == origin.department() && keys.add(List.of(origin.run(), origin.request())));
        }
    }

    private static void live(Request request, Instant at) {
        check(request != null && at != null);
        long now = at.getEpochSecond();
        if (now < request.issuedAt() || now >= request.expiresAt()) {
            throw new AuthzException(AuthzErrorCode.EXPIRED);
        }
    }

    private static byte[] requestBytes(Request request, String key) {
        check(request != null && key != null && key.matches("[A-Za-z0-9._:-]{1,96}"));
        var s = request.scope();
        return ascii(String.join("\n", key, request.nonce().toString(), Long.toString(request.issuedAt()),
                Long.toString(request.expiresAt()), Long.toString(s.company()), Long.toString(s.department()),
                Long.toString(s.outgoing()), Long.toString(s.receiver()), Long.toString(s.operator()),
                s.assignment().toString(), Long.toString(s.assignmentVersion()), Long.toString(s.dutyVersion()),
                Long.toString(s.cutVersion()), s.cutDigest()));
    }

    private static byte[] responseBytes(Response reply, String key) {
        check(reply != null && key != null && key.matches("[A-Za-z0-9._:-]{1,96}"));
        var raw = new StringBuilder().append(key).append('\n').append(reply.requestHash()).append('\n')
                .append(reply.observedAt()).append('\n').append(reply.notClassifiable()).append('\n')
                .append(reply.candidates().size());
        for (var row : reply.candidates()) {
            var o = row.origin();
            raw.append('\n').append(o.actor()).append('\n').append(o.company()).append('\n').append(o.department())
                    .append('\n').append(o.run()).append('\n').append(o.request()).append('\n').append(o.rootMessage())
                    .append('\n').append(row.continuation() == null ? "" : row.continuation());
            check(row.accepted() == null);
        }
        // 空扩展保持原规范字节；有退回证据时签名覆盖每一项，删掉或改类型会验签失败。
        if (!reply.returns().isEmpty()) {
            raw.append("\nreturns-v1\n").append(reply.returns().size());
            for (var row : reply.returns()) {
                var o = row.origin();
                raw.append('\n').append(o.actor()).append('\n').append(o.company()).append('\n').append(o.department())
                        .append('\n').append(o.run()).append('\n').append(o.request()).append('\n').append(o.rootMessage())
                        .append('\n').append(row.decision()).append('\n').append(row.waitMessage()).append('\n').append(row.approval())
                        .append('\n').append(row.requestHash()).append('\n').append(row.content()).append('\n').append(row.revision())
                        .append('\n').append(row.contentHash());
            }
        }
        // 旧退回的签名原字节不变；新的完成证据必须签齐续办、依赖及消息摘要，不能被删成旧格式。
        var approvals = reply.returns().stream().filter(row -> row.completion() != null).toList();
        if (!approvals.isEmpty()) {
            raw.append("\napproval-continuations-v1\n").append(approvals.size());
            for (var row : approvals) {
                var end = row.completion();
                raw.append('\n').append(row.origin().run()).append('\n').append(row.origin().request())
                        .append('\n').append(end.message()).append('\n').append(end.waitMessage())
                        .append('\n').append(end.dependency()).append('\n').append(end.observation()).append('\n').append(end.hash());
            }
        }
        var retained = approvals.stream().filter(row -> row.price() != null).toList();
        if (!retained.isEmpty()) {
            raw.append("\nretained-price-v1\n").append(retained.size());
            for (var row : retained) {
                raw.append('\n').append(row.origin().run()).append('\n').append(row.origin().request())
                        .append('\n').append(row.price().originalApproval()).append('\n').append(row.price().noticeHash());
            }
        }
        return ascii(raw.toString());
    }

    private static String requestHash(RequestProof proof) {
        return AuthzCanonicalHash.bodyHash(ascii(new String(requestBytes(proof.request(), proof.keyId()),
                StandardCharsets.US_ASCII) + "\n" + proof.signature()));
    }

    private static String sign(String domain, byte[] value, PrivateKey key) {
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(domain, ServiceIdentityCrypto.ED25519, value, key));
    }

    private static void verify(String domain, byte[] value, String signature, PublicKey key) {
        try {
            check(ServiceIdentityCrypto.verify(domain, ServiceIdentityCrypto.ED25519, value,
                    ServiceIdentityCrypto.decodeSignature(signature), key));
        } catch (IllegalArgumentException malformed) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
    }

    private static byte[] ascii(String value) { return value.getBytes(StandardCharsets.US_ASCII); }
    private static void check(boolean valid) {
        if (!valid) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
    }

    public record Scope(long company, long department, long outgoing, long receiver, long operator, UUID assignment,
                        long assignmentVersion, long dutyVersion, long cutVersion, String cutDigest) {
        public Scope {
            check(company > 0 && department > 0 && outgoing > 0 && receiver > 0 && operator > 0
                    && receiver != outgoing && receiver != operator && new UUID(company, outgoing).equals(assignment)
                    && assignmentVersion > 0 && dutyVersion > 0 && cutVersion > 0
                    && cutDigest != null && cutDigest.matches("[a-f0-9]{64}"));
        }
    }

    public record Request(Scope scope, UUID nonce, long issuedAt, long expiresAt) {
        public Request {
            check(scope != null && nonce != null && issuedAt > 0 && expiresAt > issuedAt
                    && expiresAt - issuedAt <= MAX_SECONDS);
        }
    }

    public record RequestProof(Request request, String keyId, String signature) {
        @Override public String toString() { return "待恢复盘点请求[受限]"; }
    }

    public record Response(String requestHash, long observedAt, List<MarketingSaveLineage.AgentCommand> candidates,
                           int notClassifiable, List<MarketingReturnLineage.Pending> returns) {
        public Response(String requestHash, long observedAt, List<MarketingSaveLineage.AgentCommand> candidates,
                        int notClassifiable) {
            this(requestHash, observedAt, candidates, notClassifiable, List.of());
        }

        public Response {
            returns = returns == null ? List.of() : List.copyOf(returns);
            check(requestHash != null && requestHash.matches("[a-f0-9]{64}") && observedAt > 0
                    && candidates != null && candidates.size() <= LIMIT && notClassifiable >= 0
                    && returns.size() <= LIMIT - candidates.size()
                    && notClassifiable <= LIMIT - candidates.size() - returns.size());
            candidates = List.copyOf(candidates);
        }
    }

    public record ResponseProof(Response response, String keyId, String signature) {
        @Override public String toString() { return "待恢复盘点证明[受限]"; }
    }
}
