package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.jdbc.core.JdbcTemplate;

/** 隔离站内原有两项管理员登记；不签收、不办结、不恢复或改任何归属。 */
final class HandoffIsolatedAdminWorkflow {
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final MarketingHandoffFirstView.Trust trust;
    private final PrivateKey key;
    private final HandoffIsolatedAdminAuthRpc auth;
    private final HandoffIsolatedFirstViewCustomerRpc customer;
    private final MarketingHandoffStation station;
    private final MarketingHandoffMoveCase cases;
    private final MarketingHandoffJointArchive archives;
    private final MarketingHandoffParticipantCut cuts;
    private final boolean privateImages;
    private final Semaphore slots=new Semaphore(8);
    private final ConcurrentHashMap<UUID,Pending> pending=new ConcurrentHashMap<>();

    HandoffIsolatedAdminWorkflow(JdbcTemplate jdbc,Clock clock,Instant activation,MarketingHandoffFirstView.Trust trust,
            PrivateKey key,HandoffIsolatedAdminAuthRpc auth,HandoffIsolatedFirstViewCustomerRpc customer,boolean privateImages) {
        this.privateImages=privateImages;
        this.jdbc=jdbc; this.clock=clock; this.trust=trust; this.key=key; this.auth=auth; this.customer=customer;
        var ledger=new MarketingHandoffEvidenceLedger(jdbc,clock);
        station=new MarketingHandoffStation(ledger,(c,b,d,i,p)->auth.duty(new HandoffIsolatedAdminAuthRpc.Administration(c,b,d,i),p),
                Map.of(trust.auth().id(),trust.auth().key()),trust.marketing().id(),key,clock);
        cases=new MarketingHandoffMoveCase(ledger,clock,activation);
        archives=new MarketingHandoffJointArchive(jdbc,clock);
        cuts=new MarketingHandoffParticipantCut(jdbc,clock,activation);
    }

    void duty(MarketingHandoffIdentityCommand command) {
        var origin=AuthzRequestScope.requireOriginalIngress();
        station.register(command,origin.binding(),origin.credentialDigest());
    }

    Result assign(MarketingHandoffIdentityCommand command) {
        var origin=AuthzRequestScope.requireOriginalIngress();
        var actor=AuthzRequestScope.requireCurrent();
        var verifiedMove=new AtomicReference<MarketingHandoffEffectiveMove.Fact>();
        var request=new HandoffIsolatedAdminAuthRpc.Administration(command,origin.binding(),origin.credentialDigest(),actor);
        UUID caseRef=station.registerEffectiveMove(command,origin.binding(),origin.credentialDigest(),cases,(c,b,d,i,p)->{
            var signed=auth.assign(request,p);
            if (signed!=null && signed.move()!=null) verifiedMove.set(signed.move().fact());
            return signed;
        });
        if (!slots.tryAcquire()) return new Result(caseRef,null,"FIRST_VIEW_PENDING",false);
        Long version=null;
        String stage="archive";
        try {
            // 指派已经原子落账；同一次管理员命令在后台自动准备，绝不等待独立审核员。
            var archive=archives.capture(command.outgoing());
            version=archive.ref().version();
            stage="scope";
            var scope=scope(caseRef,command,verifiedMove.get(),archive,actor);
            long deadline=Math.min(origin.binding().expiresAtEpochSecond(),AuthzDeadlines.effectiveDeadline(actor.context(),actor.snapshot(),actor.freshness()));
            var offer=MarketingHandoffFirstView.offer(scope,AuthzCanonicalHash.requestBindingHash(origin.binding()),clock.instant(),deadline,trust.marketing().id(),key);
            stage="auth";
            var permit=auth.firstView(request,offer);
            MarketingHandoffFirstView.verify(offer,permit,trust,clock.instant());
            var work=new Pending(request,offer,permit,archive.ref());
            if (pending.putIfAbsent(permit.challenge(),work)!=null) throw denied();
            try {
                stage="customer";
                var proof=customer.preview(offer,permit);
                stage="seal";
                archives.requireCurrent(command.outgoing(),archive.ref());
                // 同案归档与 Auth 核准的调店事实只能用于隔离首看；不接通签收资格。
                return new Result(caseRef,version,cuts.bindFirstView(offer,permit,proof,trust,
                        privateImages?archive:null,privateImages?verifiedMove.get():null)
                        ?"INCOMPLETE_INVENTORY":"FIRST_VIEW_PENDING",false);
            } finally { pending.remove(permit.challenge(),work); }
        } catch (RuntimeException retryableOrInvalid) {
            org.slf4j.LoggerFactory.getLogger(HandoffIsolatedAdminWorkflow.class).warn("隔离首看待核阶段={} 原因={}",stage,
                    retryableOrInvalid instanceof AuthzException problem?problem.code():retryableOrInvalid.getClass().getSimpleName());
            // 成功登记不伪装成失败或清单可读；无可信投影时只保留已登记案号。
            return new Result(caseRef,version,"FIRST_VIEW_PENDING",false);
        } finally { slots.release(); }
    }

    MarketingHandoffFirstView.LivePair live(MarketingHandoffFirstView.Offer offer,MarketingHandoffFirstView.Permit permit,UUID challenge,String clientProof) {
        MarketingHandoffFirstView.verify(offer,permit,trust,clock.instant());
        HandoffIsolatedAdminSupport.verifyCustomerLive(permit,challenge,clientProof,trust.customer().key());
        var work=pending.get(permit.challenge());
        if (work==null || !work.offer().equals(offer) || !work.permit().equals(permit)) throw denied();
        // Customer 双活回调仅复核正在准备的同案，不切换/伪造用户身份或授予执行权。
        try (var ignored=AuthzRequestScope.verifyAndOpenForwarded(work.request().ingress(),"marketing-content-service",
                Map.of(trust.auth().id(),trust.auth().key()),clock.instant())) {
            archives.requireCurrent(offer.scope().outgoing(),work.archive());
            var authLive=auth.live(work.request(),offer,permit,challenge);
            var pair=new MarketingHandoffFirstView.LivePair(MarketingHandoffFirstView.attestMarketing(permit,challenge,clock.instant(),trust.marketing().id(),key),authLive);
            MarketingHandoffFirstView.verifyLive(permit,challenge,pair,trust,clock.instant());
            return pair;
        }
    }

    private MarketingHandoffFirstView.Scope scope(UUID caseRef,MarketingHandoffIdentityCommand command,MarketingHandoffEffectiveMove.Fact fact,
            MarketingHandoffJointArchive.Snapshot archive,AuthzResponse ingress) {
        if (fact==null) throw denied();
        var locate=MarketingHandoffEffectiveMove.locator(command);
        var rows=jdbc.query("""
                SELECT assigner_user_id,duty_verifier_user_id,assignment_version,duty_version,scope_hash,created_at
                FROM marketing_handoff_move_case WHERE case_ref=? AND auth_event_id=? AND company_id=? AND outgoing_user_id=? AND receiver_user_id=?
                    AND original_store_id=? AND original_membership_id=? AND assignment_ref=? AND assignment_version=? AND duty_version=? LIMIT 2
                """,(r,n)->new Basis(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getString(5),r.getTimestamp(6).toInstant()),
                caseRef.toString(),fact.event().toString(),fact.company(),fact.outgoing(),command.receiver(),fact.originalStore(),fact.originalMembership(),
                archive.ref().assignment().toString(),Math.incrementExact(command.expectedVersion()),locate.dutyVersion());
        if (rows.size()!=1) throw denied();
        var b=rows.get(0);
        if (!ingress.context().actorId().equals(Long.toString(b.assigner())) || archive.observedAt().isBefore(b.formedAt())) throw denied();
        return new MarketingHandoffFirstView.Scope(caseRef,fact.event(),fact.company(),fact.outgoing(),command.receiver(),
                b.assigner(),b.dutyVerifier(),fact.originalStore(),fact.originalMembership(),fact.originalBusinessStore(),fact.originalMappingRevision(),
                archive.ref().department(),b.assignmentVersion(),b.dutyVersion(),archive.ref().version(),b.scopeHash(),archive.digest());
    }
    static record Result(UUID caseRef,Long archiveVersion,String state,boolean confirmable) { }
    private record Basis(long assigner,long dutyVerifier,long assignmentVersion,long dutyVersion,String scopeHash,Instant formedAt) { }
    private record Pending(HandoffIsolatedAdminAuthRpc.Administration request,MarketingHandoffFirstView.Offer offer,
                           MarketingHandoffFirstView.Permit permit,MarketingHandoffJointArchive.Ref archive) { }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
}
