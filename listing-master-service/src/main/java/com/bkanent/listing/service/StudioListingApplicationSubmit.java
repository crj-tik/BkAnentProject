package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.listing.StudioListingApplication;
import com.bkanent.common.listing.StudioListingApplicationReceipt;
import com.bkanent.common.listing.StudioListingApplication.*;
import com.bkanent.common.rag.*;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.config.ListingRagProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/** 单独开关只开放 Agent 当前工作的一次首上架提审；不能获得原 HTTP 身份或办理批准。 */
@Component
@ConditionalOnProperty(name={"listing.studio.v3.enabled","listing.studio.v3.application-submit-enabled"},havingValue="true")
public final class StudioListingApplicationSubmit {
    private static final String AGENT = "agent-service", LISTING = "listing-master-service";
    private static final String OPERATION = "listing.status.update.own";
    private final ListingApplicationService applications;
    private final ListingAuthorizationProperties authority;
    private final ListingRagProperties transport;

    public StudioListingApplicationSubmit(ListingApplicationService applications, ListingAuthorizationProperties authority,
                                          ListingRagProperties transport) {
        this.applications = applications;
        this.authority = authority;
        this.transport = transport;
    }

    public Reply submit(Command command, RagAuthEnvelope caller, Delegation delegation) {
        if (!authority.isEnabled() || command == null || caller == null || delegation == null
                || caller.actorMode() != RagActorMode.USER || !AGENT.equals(caller.callerService())) throw refused();
        var now = Instant.now();
        var keys = authority.decodedAuthorityPublicKeys();
        // Auth 独立签发的本次执行范围和传输方签名缺一不可，旧的通用查询凭据不能升级为写权。
        delegation.verify(command, keys, now);
        String actor = delegation.ingress().context().actorId();
        var peer = transport.getTrustedCallers().get(caller.keyId());
        if (!actor.equals(caller.actorId()) || peer == null || !AGENT.equals(peer.getCallerService())
                || peer.getSecret() == null || caller.issuedAtEpochSecond() < delegation.issuerProof().issued()
                || caller.expiresAtEpochSecond() > delegation.deadline()) throw refused();
        byte[] secret = peer.getSecret().getBytes(StandardCharsets.UTF_8);
        RagRequestSigner.verify(caller, command.digest(), LISTING, RagOperation.SUBMIT, command.requestId(), null,
                new RagSigningKey(caller.keyId(), AGENT, null, Set.of(RagOperation.SUBMIT), secret), now);
        try (var ignored = AuthzRequestScope.verifyAndOpenForwarded(delegation.bound(), AGENT, keys, now)) {
            var grant = new Verified(command, delegation, caller.expiresAtEpochSecond());
            grant.requireLive();
            var saved = applications.submitStudio(grant);
            grant.requireLive();
            if (!actor.equals(saved.actorUserId()) || !Long.toString(command.listingId()).equals(saved.listingId())
                    || !Long.toString(command.expectedVersion()).equals(saved.submittedVersion())
                    || !"FIRST".equals(saved.type()) || !"PENDING".equals(saved.status())
                    || !grant.businessKey().equals(saved.requestId())) throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE);
            var fact = new Fact(saved.applicationId(), command.listingId(), command.expectedVersion(), saved.status());
            return new Reply(fact, RagRequestSigner.sign(new RagAuthEnvelope(1, caller.keyId(), AGENT, LISTING,
                    RagOperation.SUBMIT, command.requestId(), StudioListingApplication.responseDigest(command, fact),
                    RagActorMode.USER, actor, Instant.now().getEpochSecond(), grant.expires(), null, null), secret));
        }
    }

    public StudioListingApplicationReceipt.Reply readReceipt(StudioListingApplicationReceipt.Request req,
                                                            RagAuthEnvelope caller, AuthzResponse auth) {
        if (!authority.isEnabled() || req == null || caller == null || auth == null || caller.actorMode() != RagActorMode.USER
                || !AGENT.equals(caller.callerService()) || !AGENT.equals(auth.context().audience())
                || !req.authorizationHash().equals(AuthzCanonicalHash.signedResponseHash(auth))
                || !auth.context().actorId().equals(caller.actorId()) || caller.expiresAtEpochSecond() >
                    AuthzDeadlines.effectiveDeadline(auth.context(), auth.snapshot(), auth.freshness())) throw refused();
        var peer=transport.getTrustedCallers().get(caller.keyId());
        if (peer == null || !AGENT.equals(peer.getCallerService()) || peer.getSecret() == null) throw refused();
        var secret=peer.getSecret().getBytes(StandardCharsets.UTF_8);
        var now=Instant.now();
        RagRequestSigner.verify(caller,req.digest(),LISTING,RagOperation.READ,req.requestId(),null,
                new RagSigningKey(caller.keyId(),AGENT,null,Set.of(RagOperation.READ),secret),now);
        try (var scope=AuthzRequestScope.verifyAndOpenForwarded(auth,AGENT,authority.decodedAuthorityPublicKeys(),now)) {
            if (!HrRolePolicyEvidence.permitsVerified(auth)) throw refused();
            var fact=applications.readStudioReceipt(req);
            AuthzRequestScope.requireCurrent();
            long issued=Instant.now().getEpochSecond();
            if (issued>=caller.expiresAtEpochSecond()) throw refused();
            return new StudioListingApplicationReceipt.Reply(fact,RagRequestSigner.sign(
                    new RagAuthEnvelope(1,caller.keyId(),AGENT,LISTING,RagOperation.READ,req.requestId(),
                            StudioListingApplicationReceipt.responseDigest(req,fact),RagActorMode.USER,caller.actorId(),
                            issued,caller.expiresAtEpochSecond(),null,null),secret));
        }
    }

    static final String RECEIPT="studio.listing.first.application";
    static String businessKey(String work,String run) {
        String framed=work.length()+":"+work+run.length()+":"+run;
        return "studio.first:"+AuthzCanonicalHash.bodyHash(framed.getBytes(StandardCharsets.UTF_8));
    }
    static List<?> receiptBinding(String work,String run,long listing,String application,long version,long actor,long company) {
        return List.of(RECEIPT,work,run,listing,application,version,actor,company);
    }

    /** 构造器仅供本入口在双重验签后使用；域事务不接受外部调用方注入检查回调或自报权证。 */
    static final class Verified {
        private final Command cmd;
        private final Delegation delegation;
        private final long expires;
        private Verified(Command cmd, Delegation delegation, long expires) {
            this.cmd = cmd; this.delegation = delegation; this.expires = expires;
        }
        Command command() { return cmd; }
        Delegation delegation() { return delegation; }
        long expires() { return expires; }
        String businessKey() {
            // 同一 Work/Run 只有一个命令槽；命令键或对象变化时原业务幂等摘要必须冲突。
            return StudioListingApplicationSubmit.businessKey(cmd.workId(),cmd.runId());
        }
        void requireBoundReceipt(ListingCommandReceiptService receipts,String application) {
            long actor=AuthzRequestScope.actorId(),company=delegation.bound().context().companyId();
            var hash=receipts.requestHash(receiptBinding(cmd.workId(),cmd.runId(),cmd.listingId(),application,cmd.expectedVersion(),actor,company));
            var own=receipts.find(actor,RECEIPT,businessKey());
            if (own.isEmpty() || !"COMPLETED".equals(own.get().status()) || !Long.valueOf(cmd.listingId()).equals(own.get().listingId())
                    || !java.util.Arrays.equals(hash,own.get().requestHash())) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        void bindReceipt(ListingCommandReceiptService receipts,String application) {
            long actor=AuthzRequestScope.actorId(),company=delegation.bound().context().companyId();
            var hash=receipts.requestHash(receiptBinding(cmd.workId(),cmd.runId(),cmd.listingId(),application,cmd.expectedVersion(),actor,company));
            // 不靠可自选的手工 requestId 猜工作归属；独立用途回执与实际申请同事务提交。
            receipts.insertSameTransaction(actor,RECEIPT,businessKey(),hash,cmd.listingId(),"COMPLETED");
        }
        List<?> intent() {
            var ctx = delegation.bound().context();
            // 刷新短时签名不改办业务的意图；主体、公司、经纪身份和目标版本仍不可重绑。
            return List.of("studio.listing.first.submit:1",cmd.requestId(),cmd.workId(),cmd.runId(),cmd.listingId(),
                    cmd.expectedVersion(), ctx.actorId(), ctx.companyId(), AuthzRequestScope.requireBrokerIdentity());
        }
        void requireLive() {
            if (expires <= Instant.now().getEpochSecond()) throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
            var scoped = AuthzRequestScope.requireCurrent();
            var original = delegation.ingress();
            boolean ownerRead = List.of("customer.read", "customer.read.all").stream().anyMatch(op ->
                    AuthzOperationPolicy.allows(op, original.context().allowedOperations(), original.snapshot().permissions()));
            if (scoped != delegation.bound()) throw refused();
            if (!ownerRead || scoped.context().companyId() == null
                    || !HrRolePolicyEvidence.permitsBoundVerified(original, scoped.context(), scoped.snapshot()))
                throw new RagException(RagErrorCode.FORBIDDEN);
            AuthzRequestScope.requireOperation(OPERATION);
            AuthzRequestScope.requireBrokerIdentity();
        }
        void requireCurrentOwner(JdbcTemplate jdbc) {
            requireLive();
            // 只办理有原正式登记证据的房源。宽读权限、同号的旧经纪身份或另一公司均不能替代当前归属。
            var count = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM listing_info WHERE id=? AND deleted=0 AND owner_user_id=? AND broker_id=?
                       AND seller_first_company=? AND physical_identity_origin='NEW_REGISTRATION'
                    """, Integer.class, cmd.listingId(), AuthzRequestScope.actorId(), AuthzRequestScope.requireBrokerIdentity(),
                    delegation.bound().context().companyId());
            if (!Integer.valueOf(1).equals(count)) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
        void requireFirst(ListingDelistService.ManagedDraft row, String type) {
            if (!"FIRST".equals(type) || !"PENDING_REVIEW".equals(row.status()) || row.lastSaleRecordId() != null)
                throw new ListingApplicationConflict("STUDIO_FIRST_APPLICATION_REQUIRED");
        }
    }

    private static RagException refused() { return new RagException(RagErrorCode.AUTHENTICATION_FAILED); }
}
