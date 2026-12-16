package com.bkanent.auth.authorization;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzDeadlines;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.ListingRegistrationDayStoreReceipt;
import com.bkanent.common.authz.HandoffFinalizeCaseEvidence;
import com.bkanent.common.authz.MarketingHandoffOperations;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** 先实现可验正本选择，不注册 RPC、HTTP，未接真实授予命令。此票不是正式办结。 */
final class HandoffFinalizeScopeSelection {
    private static final String DOMAIN = "bkanent:auth:handoff-finalize-explicit-scope:v1";
    private final AuthorizationRepository repository;
    private final Clock clock;

    HandoffFinalizeScopeSelection(AuthorizationRepository repository, Clock clock) {
        this.repository = Objects.requireNonNull(repository);
        this.clock = Objects.requireNonNull(clock);
    }

    Proof issueForCase(HandoffFinalizeCaseEvidence.DepartmentProof department, String marketingKeyId, PublicKey marketing,
            HandoffFinalizeCaseEvidence.ListingProof listing, String listingKeyId, PublicKey listingAuthority,
            long expectedGrantVersion, String keyId, PrivateKey signingKey) {
        if (marketing == null || marketing.equals(listingAuthority)) throw denied();
        var caseScope = HandoffFinalizeCaseEvidence.verifyDepartment(department, marketingKeyId, marketing, clock.instant());
        var store = HandoffFinalizeCaseEvidence.verifyListing(department, listing, listingKeyId, listingAuthority);
        var exact = new Subject(caseScope.company(), caseScope.department(), store.organization(), store.business(),
                store.mappingRevision(), store.originMembership(), LocalDate.parse(store.businessDate()), caseScope.outgoing(),
                caseScope.receiver(), caseScope.reviewer(), caseScope.assigner(), caseScope.assignment(), caseScope.archiveVersion(),
                caseScope.assignmentVersion(),caseScope.dutyVersion(), caseScope.cutDigest(), caseScope.expiresAt(), expectedGrantVersion,
                caseScope.nonce());
        return issueBound(exact, store.threeKindsDigest(), keyId, signingKey);
    }

    Proof issue(Subject subject, String keyId, PrivateKey signingKey) {
        // 仅内部单范围测试使用；真实案卷入口另验两个来源并签入 Listing 快照摘要。
        return issueBound(subject, null, keyId, signingKey);
    }

    HandoffFinalizeCaseEvidence.ReadPermit preRead(HandoffFinalizeCaseEvidence.DepartmentProof department,
            String marketingId,PublicKey marketing,HandoffFinalizeCaseEvidence.FrozenStore locator,
            long grantVersion,String keyId,PrivateKey key) {
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        var bound=eligible(subject(scope,locator,grantVersion),true,true);
        return HandoffFinalizeCaseEvidence.issueReadPermit(department,locator,bound.id(),bound.version(),
                bound.permissionRevision(),bound.issued(),bound.until(),keyId,key);
    }

    HandoffFinalizeCaseEvidence.LiveCheck recheckRead(HandoffFinalizeCaseEvidence.DepartmentProof department,
            String marketingId,PublicKey marketing,HandoffFinalizeCaseEvidence.ReadPermit pre,UUID challenge,
            HandoffFinalizeCaseEvidence.LiveCheck marketLive,String keyId,PublicKey auth,PrivateKey key) {
        if (marketing==null || marketing.equals(auth)) throw denied();
        var now=clock.instant();
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,now);
        HandoffFinalizeCaseEvidence.verifyReadPermit(department,pre,keyId,auth,now);
        HandoffFinalizeCaseEvidence.verifyLiveMarketing(pre,challenge,marketLive,now,marketingId,marketing);
        var bound=eligible(subject(scope,pre.store(),pre.grantVersion()),true,true);
        if (!bound.id().equals(pre.grantId()) || bound.permissionRevision()!=pre.permissionRevision()) throw denied();
        HandoffFinalizeCaseEvidence.verifyReadPermit(department,pre,keyId,auth,clock.instant());
        return HandoffFinalizeCaseEvidence.attestAuthCurrent(pre,challenge,clock.instant(),keyId,key);
    }

    HandoffFinalizeCaseEvidence.ReadPermit preReadListingAdditional(HandoffFinalizeCaseEvidence.DepartmentProof department,
            String marketingId,PublicKey marketing,HandoffFinalizeCaseEvidence.FrozenStore locator,
            long grantVersion,String keyId,PrivateKey key) {
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        var bound=eligible(subject(scope,locator,grantVersion),true,true);
        return HandoffFinalizeCaseEvidence.issueListingAdditionalReadPermit(department,locator,bound.id(),bound.version(),
                bound.permissionRevision(),bound.issued(),bound.until(),keyId,key);
    }

    HandoffFinalizeCaseEvidence.LiveCheck recheckListingAdditionalRead(HandoffFinalizeCaseEvidence.DepartmentProof department,
            String marketingId,PublicKey marketing,HandoffFinalizeCaseEvidence.ReadPermit pre,UUID challenge,
            HandoffFinalizeCaseEvidence.LiveCheck marketLive,String keyId,PublicKey auth,PrivateKey key) {
        if (marketing==null || marketing.equals(auth)) throw denied();
        var now=clock.instant();
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,now);
        HandoffFinalizeCaseEvidence.verifyListingAdditionalReadPermit(department,pre,keyId,auth,now);
        HandoffFinalizeCaseEvidence.verifyListingAdditionalLiveMarketing(pre,challenge,marketLive,now,marketingId,marketing);
        var bound=eligible(subject(scope,pre.store(),pre.grantVersion()),true,true);
        if (!bound.id().equals(pre.grantId()) || bound.permissionRevision()!=pre.permissionRevision()) throw denied();
        HandoffFinalizeCaseEvidence.verifyListingAdditionalReadPermit(department,pre,keyId,auth,clock.instant());
        return HandoffFinalizeCaseEvidence.attestListingAdditionalAuthCurrent(pre,challenge,clock.instant(),keyId,key);
    }

    HandoffFinalizeCaseEvidence.ReadPermit preReadListingFive(HandoffFinalizeCaseEvidence.DepartmentProof department,
            String marketingId,PublicKey marketing,HandoffFinalizeCaseEvidence.FrozenStore locator,
            long grantVersion,String keyId,PrivateKey key) {
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        var bound=eligible(subject(scope,locator,grantVersion),true,true);
        return HandoffFinalizeCaseEvidence.issueListingFiveReadPermit(department,locator,bound.id(),bound.version(),
                bound.permissionRevision(),bound.issued(),bound.until(),keyId,key);
    }

    HandoffFinalizeCaseEvidence.LiveCheck recheckListingFiveRead(HandoffFinalizeCaseEvidence.DepartmentProof department,
            String marketingId,PublicKey marketing,HandoffFinalizeCaseEvidence.ReadPermit pre,UUID challenge,
            HandoffFinalizeCaseEvidence.LiveCheck marketLive,String keyId,PublicKey auth,PrivateKey key) {
        if (marketing==null || marketing.equals(auth)) throw denied();
        var now=clock.instant();
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,now);
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,pre,keyId,auth,now);
        HandoffFinalizeCaseEvidence.verifyListingFiveLiveMarketing(pre,challenge,marketLive,now,marketingId,marketing);
        var bound=eligible(subject(scope,pre.store(),pre.grantVersion()),true,true);
        if (!bound.id().equals(pre.grantId()) || bound.permissionRevision()!=pre.permissionRevision()) throw denied();
        HandoffFinalizeCaseEvidence.verifyListingFiveReadPermit(department,pre,keyId,auth,clock.instant());
        return HandoffFinalizeCaseEvidence.attestListingFiveAuthCurrent(pre,challenge,clock.instant(),keyId,key);
    }

    HandoffFinalizeCaseEvidence.ReadPermit preReadCustomer(HandoffFinalizeCaseEvidence.DepartmentProof department,
            String marketingId,PublicKey marketing,HandoffFinalizeCaseEvidence.FrozenStore locator,
            long grantVersion,String keyId,PrivateKey key) {
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        var bound=eligible(subject(scope,locator,grantVersion),true,true);
        return HandoffFinalizeCaseEvidence.issueCustomerReadPermit(department,locator,bound.id(),bound.version(),
                bound.permissionRevision(),bound.issued(),bound.until(),keyId,key);
    }

    HandoffFinalizeCaseEvidence.LiveCheck recheckCustomerRead(HandoffFinalizeCaseEvidence.DepartmentProof department,
            String marketingId,PublicKey marketing,HandoffFinalizeCaseEvidence.ReadPermit pre,UUID challenge,
            HandoffFinalizeCaseEvidence.LiveCheck marketLive,String keyId,PublicKey auth,PrivateKey key) {
        if (marketing==null || marketing.equals(auth)) throw denied();
        var now=clock.instant();
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,now);
        HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,pre,keyId,auth,now);
        HandoffFinalizeCaseEvidence.verifyCustomerLiveMarketing(pre,challenge,marketLive,now,marketingId,marketing);
        var bound=eligible(subject(scope,pre.store(),pre.grantVersion()),true,true);
        if (!bound.id().equals(pre.grantId()) || bound.permissionRevision()!=pre.permissionRevision()) throw denied();
        HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,pre,keyId,auth,clock.instant());
        return HandoffFinalizeCaseEvidence.attestCustomerAuthCurrent(pre,challenge,clock.instant(),keyId,key);
    }

    HandoffFinalizeCaseEvidence.ReadPermit preReadMovedCustomerAsset(HandoffFinalizeCaseEvidence.DepartmentProof department,
            String marketingId,PublicKey marketing,HandoffFinalizeCaseEvidence.FrozenStore locator,long grantVersion,String keyId,PrivateKey key) {
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,clock.instant());
        var bound=eligible(subject(scope,locator,grantVersion),true,false,true);
        return HandoffFinalizeCaseEvidence.issueMovedCustomerAssetReadPermit(department,locator,bound.id(),bound.version(),
                bound.permissionRevision(),bound.issued(),bound.until(),keyId,key);
    }

    HandoffFinalizeCaseEvidence.LiveCheck recheckMovedCustomerAsset(HandoffFinalizeCaseEvidence.DepartmentProof department,
            String marketingId,PublicKey marketing,HandoffFinalizeCaseEvidence.ReadPermit pre,UUID challenge,
            HandoffFinalizeCaseEvidence.LiveCheck marketLive,String keyId,PublicKey auth,PrivateKey key) {
        if (marketing==null || marketing.equals(auth)) throw denied();
        var now=clock.instant();
        var scope=HandoffFinalizeCaseEvidence.verifyDepartment(department,marketingId,marketing,now);
        HandoffFinalizeCaseEvidence.verifyMovedCustomerAssetReadPermit(department,pre,keyId,auth,now);
        HandoffFinalizeCaseEvidence.verifyMovedCustomerAssetLiveMarketing(pre,challenge,marketLive,now,marketingId,marketing);
        var bound=eligible(subject(scope,pre.store(),pre.grantVersion()),true,false,true);
        if (!bound.id().equals(pre.grantId()) || bound.permissionRevision()!=pre.permissionRevision()) throw denied();
        HandoffFinalizeCaseEvidence.verifyMovedCustomerAssetReadPermit(department,pre,keyId,auth,clock.instant());
        return HandoffFinalizeCaseEvidence.attestMovedCustomerAssetAuthCurrent(pre,challenge,clock.instant(),keyId,key);
    }

    private static Subject subject(HandoffFinalizeCaseEvidence.Case scope,HandoffFinalizeCaseEvidence.FrozenStore store,long version) {
        if (store==null) throw denied();
        return new Subject(scope.company(),scope.department(),store.organization(),store.business(),store.mappingRevision(),
                store.originMembership(),LocalDate.parse(store.businessDate()),scope.outgoing(),scope.receiver(),scope.reviewer(),
                scope.assigner(),scope.assignment(),scope.archiveVersion(),scope.assignmentVersion(),scope.dutyVersion(),
                scope.cutDigest(),scope.expiresAt(),version,scope.nonce());
    }

    private Proof issueBound(Subject subject, String inventoryDigest, String keyId, PrivateKey signingKey) {
        var chosen=eligible(subject,inventoryDigest!=null,false);
        var unsigned = new Proof(subject, chosen.id(), chosen.version(), chosen.permissionRevision(), chosen.issued(),
                chosen.until(), keyId, inventoryDigest, null);
        var signed = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                ServiceIdentityCrypto.sign(DOMAIN, AuthzContract.ALGORITHM, unsigned.payload(), signingKey));
        return new Proof(subject, chosen.id(), chosen.version(), chosen.permissionRevision(), chosen.issued(),
                chosen.until(), keyId, inventoryDigest, signed);
    }

    private Eligible eligible(Subject subject,boolean requireReceiver,boolean requireDeparted) {
        return eligible(subject,requireReceiver,requireDeparted,false);
    }

    private Eligible eligible(Subject subject,boolean requireReceiver,boolean requireDeparted,boolean movedCustomerAsset) {
        AuthzRequestScope.requireOperation(MarketingHandoffOperations.FINALIZE);
        var ingress = AuthzRequestScope.requireCurrent();
        if (!"marketing-content-service".equals(ingress.context().audience()) || subject == null
                || AuthzRequestScope.actorId() != subject.reviewer()
                || !Long.valueOf(subject.company()).equals(ingress.context().companyId())
                || !Long.valueOf(subject.department()).equals(AuthzRequestScope.businessIdentity(AuthzContract.DEPARTMENT_IDENTITY))) throw denied();
        return repository.withWriterLock(() -> {
            var now = clock.instant();
            var context = ingress.context();
            var live = repository.snapshot(subject.reviewer(), now).orElseThrow(HandoffFinalizeScopeSelection::denied);
            // 只认专项操作及实时版，管理员与指派资格均不能替代。
            if (!"ACTIVE".equals(live.status()) || !live.permissions().contains(MarketingHandoffOperations.FINALIZE)
                    || live.permissionRevision() != context.permissionRevision() || live.credentialEpoch() != context.credentialEpoch()
                    || !Long.valueOf(subject.company()).equals(live.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                    || !Long.valueOf(subject.department()).equals(live.businessIdentities().get(AuthzContract.DEPARTMENT_IDENTITY))) throw denied();
            if (requireReceiver) {
                var receiver = repository.snapshot(subject.receiver(), now).orElseThrow(HandoffFinalizeScopeSelection::denied);
                if (!"ACTIVE".equals(receiver.status()) || !Long.valueOf(subject.company()).equals(
                        receiver.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))) throw denied();
            }
            if (!historicalStore(subject, now) || (requireDeparted && hasCurrentWorkStore(subject.outgoing(),now))
                    || (movedCustomerAsset && !verifiedCustomerAssetMove(subject,now))) throw denied();
            var rows = repository.jdbc().query("""
                    SELECT g.grant_id,g.grant_version,g.valid_until
                    FROM auth_handoff_finalize_scope_grant g
                    JOIN auth_handoff_finalize_scope_request req ON req.request_id=g.request_id
                        AND req.reviewer_user_id=g.reviewer_user_id AND req.company_id=g.company_id
                        AND req.department_id=g.department_id AND req.store_org_id=g.store_org_id
                        AND req.store_business_id=g.store_business_id AND req.store_org_revision=g.store_org_revision
                        AND req.prior_grant_version=g.grant_version-1 AND req.configured_by=g.configured_by
                        AND req.configure_event_id=g.configure_event_id AND req.reviewed_by=g.reviewed_by
                        AND req.review_event_id=g.review_event_id AND req.valid_from=g.valid_from AND req.valid_until=g.valid_until
                        AND req.decided_at IS NOT NULL
                    JOIN auth_org_unit c ON c.id=g.company_id AND c.org_type='COMPANY' AND c.status='ACTIVE' AND c.parent_id IS NULL
                    JOIN auth_org_unit d ON d.id=g.department_id AND d.parent_id=c.id AND d.org_type='DEPARTMENT' AND d.status='ACTIVE'
                    JOIN auth_org_unit s ON s.id=g.store_org_id AND s.parent_id=c.id AND s.org_type='STORE' AND s.status='ACTIVE'
                        AND s.store_business_id=g.store_business_id AND s.revision=g.store_org_revision
                    WHERE g.reviewer_user_id=? AND g.company_id=? AND g.department_id=? AND g.store_org_id=?
                        AND g.store_business_id=? AND g.store_org_revision=? AND g.grant_version=? AND g.operation_code=?
                        AND g.valid_from<=? AND g.valid_until>? AND g.revoked_at IS NULL
                        AND EXISTS (SELECT 1 FROM auth_authorization_audit a WHERE a.event_id=g.configure_event_id
                            AND a.actor_id=g.configured_by AND a.target_type='USER' AND a.target_id=g.reviewer_user_id
                            AND a.action='HANDOFF_FINALIZE_SCOPE_CONFIGURED' AND a.created_at<=?)
                        AND EXISTS (SELECT 1 FROM auth_authorization_audit a WHERE a.event_id=g.review_event_id
                            AND a.actor_id=g.reviewed_by AND a.target_type='USER' AND a.target_id=g.reviewer_user_id
                            AND a.action='HANDOFF_FINALIZE_SCOPE_REVIEWED' AND a.created_at<=?)
                    """, (rs, n) -> new Grant(UUID.fromString(rs.getString(1)), rs.getLong(2), rs.getTimestamp(3).toInstant()),
                    subject.reviewer(), subject.company(), subject.department(), subject.storeOrg(), subject.storeBusiness(),
                    subject.mappingRevision(), subject.grantVersion(), MarketingHandoffOperations.FINALIZE,
                    Timestamp.from(now), Timestamp.from(now), Timestamp.from(now), Timestamp.from(now));
            if (rows.size() != 1) throw denied();
            var selected = rows.get(0);
            long issued = now.getEpochSecond();
            long until = Math.min(Math.min(issued + 5, selected.until().getEpochSecond()), Math.min(subject.caseUntil(),
                    AuthzDeadlines.effectiveDeadline(context, ingress.snapshot(), ingress.freshness())));
            if (until <= issued || clock.instant().getEpochSecond() >= until) throw new AuthzException(AuthzErrorCode.EXPIRED);
            return new Eligible(selected.id(),selected.version(),context.permissionRevision(),issued,until);
        });
    }

    private boolean verifiedCustomerAssetMove(Subject s,Instant now) {
        var from=repository.snapshot(s.outgoing(),now).orElseThrow(HandoffFinalizeScopeSelection::denied);
        var to=repository.snapshot(s.receiver(),now).orElseThrow(HandoffFinalizeScopeSelection::denied);
        Long newStore=from.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY);
        // 原经办须仍在确切的调入店；接手人必须在原店，不能借职能部门身份或旧业务店号。
        if (!"ACTIVE".equals(from.status()) || !"ACTIVE".equals(to.status())
                || !Long.valueOf(s.company()).equals(from.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                || !Long.valueOf(s.company()).equals(to.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                || newStore==null || newStore==s.storeOrg()
                || !Long.valueOf(s.storeOrg()).equals(to.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))
                || !to.hasPermission("customer.inquiry.read.own",now)) return false;
        var at=Timestamp.from(now);
        if (!uniqueCurrentStore(s.outgoing(),newStore,at) || !uniqueCurrentStore(s.receiver(),s.storeOrg(),at)) return false;
        // 旧成员的 CLOSE 是唯一槽，定位同事件、同操作者、同生效时点的唯一 OPEN；不拿当前成员关系伪造调动。
        Integer exact=repository.jdbc().queryForObject("""
                SELECT COUNT(*) FROM auth_work_store_membership_event out_evt
                JOIN auth_work_store_membership_event in_evt ON in_evt.auth_event_id=out_evt.auth_event_id
                    AND in_evt.event_slot='OPEN' AND in_evt.action_code='MOVE_IN'
                    AND in_evt.user_id=out_evt.user_id AND in_evt.company_id=out_evt.company_id
                    AND in_evt.event_at=out_evt.event_at AND in_evt.valid_from=out_evt.event_at
                    AND in_evt.operator_user_id=out_evt.operator_user_id
                JOIN auth_org_membership active_member ON active_member.id=in_evt.membership_id
                    AND active_member.org_id=in_evt.store_org_id AND active_member.user_id=in_evt.user_id
                    AND active_member.is_primary=1 AND active_member.status='ACTIVE'
                    AND active_member.valid_from=in_evt.valid_from
                JOIN auth_org_unit active_store ON active_store.id=in_evt.store_org_id AND active_store.org_type='STORE'
                    AND active_store.status='ACTIVE' AND active_store.parent_id=in_evt.company_id
                    AND active_store.store_business_id=in_evt.store_business_id AND active_store.revision=in_evt.store_org_revision
                WHERE out_evt.membership_id=? AND out_evt.event_slot='CLOSE' AND out_evt.action_code='MOVE_OUT'
                    AND out_evt.user_id=? AND out_evt.company_id=? AND out_evt.store_org_id=?
                    AND out_evt.store_business_id=? AND out_evt.store_org_revision=? AND in_evt.store_org_id=?
                    AND out_evt.event_at<=? AND active_member.valid_from<=?
                    AND (active_member.valid_until IS NULL OR active_member.valid_until>?)
                    AND NOT EXISTS (SELECT 1 FROM auth_work_store_membership_event terminal
                        WHERE terminal.membership_id=in_evt.membership_id AND terminal.event_slot='CLOSE')
                    AND (SELECT COUNT(*) FROM auth_work_store_membership_event paired
                        WHERE paired.auth_event_id=out_evt.auth_event_id)=2
                    AND EXISTS (SELECT 1 FROM auth_authorization_audit audit
                        WHERE audit.event_id=out_evt.auth_event_id AND audit.actor_id=out_evt.operator_user_id
                            AND audit.action='ORG_MEMBER_MOVED' AND audit.target_type='USER'
                            AND audit.target_id=out_evt.user_id AND audit.created_at<=?)
                """,Integer.class,s.originMembership(),s.outgoing(),s.company(),s.storeOrg(),s.storeBusiness(),
                s.mappingRevision(),newStore,at,at,at,at);
        return Integer.valueOf(1).equals(exact);
    }

    private boolean uniqueCurrentStore(long actor,long store,Timestamp at) {
        var stores=repository.jdbc().queryForList("""
                SELECT m.org_id FROM auth_org_membership m JOIN auth_org_unit o ON o.id=m.org_id AND o.org_type='STORE'
                WHERE m.user_id=? AND m.status='ACTIVE' AND (m.valid_from IS NULL OR m.valid_from<=?)
                  AND (m.valid_until IS NULL OR m.valid_until>?) LIMIT 2
                """,Long.class,actor,at,at);
        return stores.equals(java.util.List.of(store));
    }

    private boolean hasCurrentWorkStore(long actor,Instant now) {
        var active=repository.jdbc().queryForObject("""
                SELECT COUNT(*) FROM auth_org_membership m JOIN auth_org_unit o ON o.id=m.org_id AND o.org_type='STORE'
                WHERE m.user_id=? AND m.status='ACTIVE' AND (m.valid_from IS NULL OR m.valid_from<=?)
                  AND (m.valid_until IS NULL OR m.valid_until>?)
                """,Integer.class,actor,Timestamp.from(now),Timestamp.from(now));
        return !Integer.valueOf(0).equals(active);
    }

    private record Eligible(UUID id,long version,long permissionRevision,long issued,long until) { }

    private boolean historicalStore(Subject s, Instant now) {
        Instant from = ListingRegistrationDayStoreReceipt.dayStart(s.businessDate());
        Instant until = ListingRegistrationDayStoreReceipt.dayStart(s.businessDate().plusDays(1));
        if (from.isAfter(now)) return false;
        // 引用已有签名门店台账与审计；无原 OPEN、被取消、结束无证或店映射漂移一律不猜。
        Integer count = repository.jdbc().queryForObject("""
                SELECT COUNT(*)
                FROM auth_org_membership m
                JOIN auth_work_store_membership_event e ON e.membership_id=m.id AND e.event_slot='OPEN'
                LEFT JOIN auth_work_store_membership_event x ON x.membership_id=m.id AND x.event_slot='CLOSE'
                WHERE m.id=? AND m.user_id=? AND m.org_id=? AND m.valid_from=e.valid_from
                    AND e.user_id=m.user_id AND e.store_org_id=m.org_id AND e.company_id=?
                    AND e.store_business_id=? AND e.store_org_revision=?
                    AND e.valid_from<? AND e.valid_from<=? AND e.event_at<=?
                    AND EXISTS (SELECT 1 FROM auth_authorization_audit a WHERE a.event_id=e.auth_event_id
                        AND a.actor_id=e.operator_user_id AND a.target_type='USER' AND a.target_id=e.user_id
                        AND ((e.action_code='MOVE_IN' AND a.action='ORG_MEMBER_MOVED')
                             OR (e.action_code IN ('ADD_EFFECTIVE','ADD_SCHEDULED')
                                 AND a.action IN ('ORG_MEMBER_ADDED','ORG_SECONDARY_MEMBER_ADDED'))))
                    AND ((m.status='ACTIVE' AND x.membership_id IS NULL
                        AND ((m.valid_until IS NULL AND e.planned_until IS NULL) OR m.valid_until=e.planned_until))
                        OR (m.status='ENDED' AND x.user_id=e.user_id AND x.company_id=e.company_id
                            AND x.store_org_id=e.store_org_id AND x.store_business_id=e.store_business_id
                            AND x.store_org_revision=e.store_org_revision AND x.valid_from=e.valid_from
                            AND m.valid_until=x.event_at AND x.event_at<=?
                            AND EXISTS (SELECT 1 FROM auth_authorization_audit b WHERE b.event_id=x.auth_event_id
                                AND b.actor_id=x.operator_user_id AND b.target_type='USER' AND b.target_id=x.user_id
                                AND ((x.action_code='MOVE_OUT' AND b.action='ORG_MEMBER_MOVED')
                                    OR (x.action_code='END' AND b.action='ORG_MEMBER_ENDED')))))
                    AND (m.valid_until IS NULL OR m.valid_until>?)
                """, Integer.class, s.originMembership(), s.outgoing(), s.storeOrg(), s.company(), s.storeBusiness(),
                s.mappingRevision(), Timestamp.from(until), Timestamp.from(now), Timestamp.from(now), Timestamp.from(now), Timestamp.from(from));
        return Integer.valueOf(1).equals(count);
    }

    void verifyCurrent(Subject expected, Proof proof, String key, PublicKey authority, PrivateKey signer) {
        verifySignature(expected, proof, key, authority, clock.instant());
        // 落入撤回、换版或实时资格失效的旧短票也不能继续；这里只核验，不消费或生效。
        if (proof.inventoryDigest() != null) throw denied();
        var current = issue(expected, key, signer);
        if (!current.grantId().equals(proof.grantId()) || current.permissionRevision() != proof.permissionRevision()) throw denied();
    }

    private static void verifySignature(Subject expected, Proof proof, String key, PublicKey authority, Instant now) {
        if (expected == null || proof == null || !expected.equals(proof.subject()) || proof.grantId() == null
                || proof.grantVersion() != expected.grantVersion() || proof.permissionRevision() < 1
                || !Objects.equals(key, proof.keyId()) || proof.signature() == null
                || !verifyEncoded(proof, authority)) throw denied();
        if (proof.issuedAt() > now.getEpochSecond() || proof.expiresAt() <= now.getEpochSecond()
                || proof.expiresAt() > expected.caseUntil() || proof.expiresAt() - proof.issuedAt() > 5) {
            throw new AuthzException(AuthzErrorCode.EXPIRED);
        }
    }

    private static boolean verifyEncoded(Proof proof, PublicKey authority) {
        try {
            return ServiceIdentityCrypto.verify(DOMAIN, AuthzContract.ALGORITHM, proof.payload(),
                    java.util.Base64.getUrlDecoder().decode(proof.signature()), authority);
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    record Subject(long company, long department, long storeOrg, long storeBusiness, long mappingRevision,
                   long originMembership, LocalDate businessDate, long outgoing, long receiver, long reviewer, long assigner,
                   UUID archive, long archiveVersion, long assignmentVersion, long dutyVersion, String cutDigest,
                   long caseUntil, long grantVersion, UUID nonce) {
        Subject {
            if (company <= 0 || department <= 0 || storeOrg <= 0 || department == storeOrg
                    || storeBusiness <= 0 || mappingRevision <= 0 || originMembership <= 0 || businessDate == null
                    || outgoing <= 0 || receiver <= 0 || reviewer <= 0 || assigner <= 0 || outgoing == receiver
                    || reviewer == outgoing || reviewer == receiver || reviewer == assigner || assigner == outgoing || assigner == receiver
                    || archive == null || archiveVersion < 1 || assignmentVersion < 1 || dutyVersion < 1
                    || cutDigest == null || !cutDigest.matches("[a-f0-9]{64}") || caseUntil <= 0 || grantVersion <= 0 || nonce == null) throw denied();
        }

        String canonical() {
            // 案卷 nonce 与原各方、域、时间及版本共同签，不是可单独移用的授权。
            return company + ":" + department + ":" + storeOrg + ":" + storeBusiness + ":" + mappingRevision + ":"
                    + originMembership + ":" + businessDate + ":" + outgoing + ":" + receiver + ":" + reviewer + ":" + assigner
                    + ":" + archive + ":" + archiveVersion + ":" + assignmentVersion + ":" + dutyVersion + ":" + cutDigest + ":"
                    + caseUntil + ":" + grantVersion + ":" + nonce;
        }
    }

    record Proof(Subject subject, UUID grantId, long grantVersion, long permissionRevision, long issuedAt,
                 long expiresAt, String keyId, String inventoryDigest, String signature) {
        byte[] payload() {
            return (subject.canonical() + "\n" + grantId + "\n" + grantVersion + "\n" + permissionRevision + "\n"
                    + issuedAt + "\n" + expiresAt + "\n" + keyId + "\n" + (inventoryDigest == null ? "" : inventoryDigest)).getBytes(StandardCharsets.US_ASCII);
        }
    }

    private record Grant(UUID id, long version, Instant until) { }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
}
