package com.bkanent.auth.authorization;

import com.bkanent.auth.config.AuthAuthorizationProperties;
import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.security.PrivateKey;
import java.time.Clock;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.*;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,HrHandoffAuthorityRpc.SWITCH,"auth.authorization.enabled"},havingValue="true")
class HrHandoffAuthorityConfiguration {
    private static final String P="handoff.hr-rehearsal.case-authority.";
    @Bean
    ServiceBean<HrHandoffAuthorityRpc> hrCaseAuthority(AuthorizationRepository repository,AuthAuthorizationProperties props,
            Environment env,ApplicationContext ctx) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var marketing=pin(env,"marketing");
        var domains=new EnumMap<Domain,Pin>(Domain.class);
        for (var d:Domain.values()) domains.put(d,pin(env,"source-"+d.name().toLowerCase(Locale.ROOT)));
        var auth=new Pin(props.getResponseKeyId(),ServiceIdentityCrypto.decodePublicKey(props.getResponsePublicKey()));
        var service=new ServiceBean<HrHandoffAuthorityRpc>(ctx);
        service.setInterface(HrHandoffAuthorityRpc.class); service.setGroup(HrHandoffAuthorityRpc.GROUP); service.setVersion(HrHandoffAuthorityRpc.VERSION);
        service.setRegister(false); service.setSerialization("fastjson2ctor"); service.setPreferSerialization("fastjson2ctor");
        service.setRef(provider(repository,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class),marketing,auth,props.signingKey(),domains,Clock.systemUTC()));
        return service;
    }
    @Bean
    @ConditionalOnProperty(name=HrHandoffReviewCommandRpc.SWITCH,havingValue="true")
    ServiceBean<HrHandoffReviewCommandRpc> hrReviewCommand(AuthorizationRepository repository,AuthAuthorizationProperties props,
            Environment env,ApplicationContext ctx) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        var marketing=pin(env,"marketing");
        var auth=new Pin(props.getResponseKeyId(),ServiceIdentityCrypto.decodePublicKey(props.getResponsePublicKey()));
        var service=new ServiceBean<HrHandoffReviewCommandRpc>(ctx);
        service.setInterface(HrHandoffReviewCommandRpc.class);service.setGroup(HrHandoffReviewCommandRpc.GROUP);
        service.setVersion(HrHandoffReviewCommandRpc.VERSION);service.setRegister(false);
        service.setSerialization("fastjson2ctor");service.setPreferSerialization("fastjson2ctor");
        service.setRef(reviewCommandProvider(repository,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class),
                marketing,auth,props.signingKey(),Clock.systemUTC()));
        return service;
    }
    static HrHandoffReviewCommandRpc reviewCommandProvider(AuthorizationRepository repository,long company,Pin marketing,Pin auth,
            PrivateKey signer,Clock clock) {
        if(company<1||marketing.key().equals(auth.key()))throw denied();
        // 独立入口保持原同用途实际密钥配对约束。
        String proof="bkanent:auth:hr-review-command:signer-check:v1";
        if(!ServiceIdentityCrypto.verify(proof,AuthzContract.ALGORITHM,new byte[0],
                ServiceIdentityCrypto.sign(proof,AuthzContract.ALGORITHM,new byte[0],signer),auth.key()))
            throw new IllegalStateException("本案待核命令 Auth 签名密钥不配对");
        var store=new AuthHrReviewCommandStore(repository,auth,clock,company);
        var verification=Map.of(auth.id(),auth.key());
        return new HrHandoffReviewCommandRpc() {
            @Override public IntentReceipt remember(IntentRequest request){
                if(request==null||request.target().source().company()!=company)throw denied();
                request.verifyCaller(marketing,clock.instant());
                try(var scope=AuthzRequestScope.verifyAndOpenForwarded(request.ingress(),"marketing-content-service",verification,clock.instant())){
                    // 原用户当前动作仍须由同一原入站证明。待核命令本身不给业务执行资格。
                    var record=store.rememberVerified(request.target(),request.userRequest(),request.originalDigest(),request.accepted());
                    var now=clock.instant();request.verifyCaller(marketing,now);return receipt(record,now);
                }
            }
            @Override public Observation observe(IntentRequest request){
                if(request==null||request.target().source().company()!=company)throw denied();
                request.verifyCaller(marketing,clock.instant());
                try(var scope=AuthzRequestScope.verifyAndOpenForwarded(request.ingress(),"marketing-content-service",verification,clock.instant())){
                    var record=store.observeVerified(request.target(),request.userRequest(),request.accepted());
                    var now=clock.instant();request.verifyCaller(marketing,now);
                    return Observation.sign(request,record==null?null:receipt(record,now),now,auth.id(),signer);
                }
            }
            private IntentReceipt receipt(AuthHrReviewCommandStore.Command record,Instant now){
                return IntentReceipt.sign(record.target(),record.request(),record.reviewer(),record.accept(),record.digest(),record.recorded(),
                        record.deadline(),now,auth.id(),signer);
            }
        };
    }
    private static Pin pin(Environment env,String name) {
        return new Pin(env.getRequiredProperty(P+name+".key-id"),ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(P+name+".public-key")));
    }
    static HrHandoffAuthorityRpc provider(AuthorizationRepository repo,long company,Pin marketing,Pin authority,PrivateKey signer,
            Map<Domain,Pin> supplied,Clock clock) {
        if (company<=0 || !supplied.keySet().equals(EnumSet.allOf(Domain.class))) throw new IllegalStateException("本案 Auth 缺确切隔离源");
        var pins=Map.copyOf(supplied); var distinct=new HashSet<String>();
        for (var key:java.util.stream.Stream.concat(pins.values().stream(),java.util.stream.Stream.of(marketing,authority)).toList())
            if (!distinct.add(Base64.getEncoder().encodeToString(key.key().getEncoded()))) throw new IllegalStateException("本案各信任用途不得共用密钥");
        String verifyAtBoot="bkanent:auth:hr-completion:signer-check:v1";
        if (!ServiceIdentityCrypto.verify(verifyAtBoot,AuthzContract.ALGORITHM,new byte[0],
                ServiceIdentityCrypto.sign(verifyAtBoot,AuthzContract.ALGORITHM,new byte[0],signer),authority.key()))
            throw new IllegalStateException("本案 Auth 签名密钥不配对");
        var verification=Map.of(authority.id(),authority.key());
        return new HrHandoffAuthorityRpc() {
            @Override public HistoryReply historicalOriginalStore(HistoryProbe request) {
                if (request==null || request.exact().company()!=company) throw denied();
                request.verify(marketing,clock.instant());
                return repo.withWriterLock(()->{
                    var now=clock.instant();request.verify(marketing,now);
                    var ids=repo.jdbc().queryForList("""
                            SELECT m.org_id FROM auth_org_membership m JOIN auth_org_unit o ON o.id=m.org_id AND o.org_type='STORE'
                            WHERE m.user_id=? ORDER BY m.id LIMIT 2
                            """,Long.class,request.exact().outgoing());
                    long exact=0;
                    if (ids.size()==1 && ids.get(0)>0) {
                        try {
                            // 必须有唯一历史成员关系并在查询时可验，绝不按人员目录当前主店回推。
                            requireHistoricalStore(repo,new Target(request.exact(),ids.get(0),1,HrHandoffCompletionEvidence.digest("history-anchor-not-an-inventory")),now);
                            exact=ids.get(0);
                        } catch (AuthzException missing) { if (missing.code()!=AuthzErrorCode.PERMISSION_DENIED) throw missing; }
                    }
                    var signedAt=clock.instant();request.verify(marketing,signedAt);
                    return HistoryReply.sign(request,exact,signedAt,authority.id(),signer);
                });
            }
            @Override public UserSeal authorize(Request request) {
            if (request==null || request.target().source().company()!=company) throw denied();
            var now=clock.instant(); request.verifyCaller(marketing,now);
            try (var opened=AuthzRequestScope.verifyAndOpenForwarded(request.ingress(),"marketing-content-service",verification,now)) {
                return repo.withWriterLock(()->{
                    var actual=clock.instant(); request.verifyCaller(marketing,actual);
                    var scope=request.target(); var c=scope.source(); long actor=AuthzRequestScope.actorId();
                    var acted=repo.snapshot(actor,actual).orElseThrow(HrHandoffAuthorityConfiguration::denied);
                    // 基线已支持具备明确 FINALIZE 专项和独审原范围的人拒绝或读取旧收据。
                    // 这两项的专用签名不能用于活案承接、独审通过或实际生效，且下方专项/范围检查照旧。
                    boolean existingRestrictedReceipt=request.action()==Action.INDEPENDENT_REJECT||request.action()==Action.REVIEW_RECEIPT_READ;
                    if (!"ACTIVE".equals(acted.status()) || acted.businessAdmin()!=request.ingress().snapshot().businessAdmin()
                            || acted.businessAdmin()&&!existingRestrictedReceipt&&(!acted.roleOnlyMode()||!HrRolePolicyEvidence.permitsVerified(request.ingress()))
                            || acted.permissionRevision()!=request.ingress().context().permissionRevision()
                            || acted.credentialEpoch()!=request.ingress().context().credentialEpoch()
                            || !Long.valueOf(company).equals(acted.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                            || !Long.valueOf(company).equals(request.ingress().context().companyId())) throw denied();
                    boolean restrictive=!HrHandoffAuthorityRpc.requiresLiveDomains(request.action());
                    Set<Long> departments=restrictive ? Set.of() : request.verifyDomainInputs(pins,actual);
                    // 办结回执只验当前独审人的精确站内权限；已执行版本的旧清单不再参与授权。
                    if(request.action()!=Action.REVIEW_RECEIPT_READ)requireHistoricalStore(repo,scope,actual);
                    long maxUntil=Math.min(request.expires(),AuthzDeadlines.effectiveDeadline(request.ingress().context(),request.ingress().snapshot(),request.ingress().freshness()));
                    if (acted.grantDeadline()!=null) maxUntil=Math.min(maxUntil,acted.grantDeadline().getEpochSecond());
                    long broker=0;
                    if (!restrictive) {
                        var qualified=requireRecipient(repo,scope,actual);
                        var receiver=repo.snapshot(c.receiver(),actual).orElseThrow(HrHandoffAuthorityConfiguration::denied);
                        requireRecipientOperations(scope,request.domains().stream().flatMap(d->d.source().cuts().stream()).toList(),
                                op->receiver.hasPermission(op,actual),AuthzRequestScope.hasOperation("listing.read"));
                        broker=qualified.broker(); maxUntil=Math.min(maxUntil,qualified.until());
                    }
                    if(request.action()==Action.RECIPIENT_STATUS_READ){
                        // 状态摘要沿用当前本单站内接手权限，绝不签发清单或继续办理许可。
                        var qualified=requireRecipient(repo,scope,actual);
                        AuthzRequestScope.requireOperation("marketing.draft.write.own");
                        if(!acted.hasPermission("marketing.draft.write.own",actual))throw denied();
                        broker=qualified.broker();maxUntil=Math.min(maxUntil,qualified.until());
                    }
                    if (request.action()==Action.RECIPIENT_ACCEPT || request.action()==Action.RECIPIENT_MANIFEST_READ || request.action()==Action.RECIPIENT_STATUS_READ) {
                        if (actor!=c.receiver() || !Long.valueOf(scope.originalStore()).equals(request.ingress().context().orgStoreId())) throw denied();
                    } else {
                        AuthzRequestScope.requireOperation(MarketingHandoffOperations.FINALIZE);
                        var dept=acted.businessIdentities().get(AuthzContract.DEPARTMENT_IDENTITY);
                        if (actor==c.receiver() || actor==c.outgoing() || dept==null || !dept.equals(request.ingress().context().departmentId())
                                || !acted.hasPermission(MarketingHandoffOperations.FINALIZE,actual)
                                || departments.stream().anyMatch(n->!n.equals(dept))) throw denied();
                        maxUntil=Math.min(maxUntil,reviewerScope(repo,actor,company,dept,scope.originalStore(),actual));
                    }
                    if (!restrictive) for (var d:request.domains()) maxUntil=Math.min(maxUntil,d.rights().expires());
                    long issued=clock.instant().getEpochSecond();
                    if (maxUntil<=issued) throw new AuthzException(AuthzErrorCode.EXPIRED);
                    var seal=new UserSeal(request.action(),scope.binding(),request.actionRequest(),actor,broker,request.originalDigest(),request.prior(),
                            issued,maxUntil,authority.id(),null);
                    return new UserSeal(seal.action(),seal.target(),seal.request(),actor,broker,seal.originalRequestDigest(),seal.previousStep(),issued,maxUntil,authority.id(),
                            ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign("bkanent:hr-handoff:completion:v1:auth:"+HrHandoffCompletionEvidence.purposeToken(seal.action()),
                                    AuthzContract.ALGORITHM,seal.bytes(),signer)));
                });
            }
            }
        };
    }
    // 同一套已生效的接手能力规则；后台完整来源不能以签名或审批事实替代接手人实际权限。
    static void requireRecipientOperations(Target scope,List<FamilyCut> cuts,java.util.function.Predicate<String> allowed,boolean originalListingRead){
        var covered=cuts.stream().filter(f->!f.items().isEmpty())
                .map(FamilyCut::family).collect(java.util.stream.Collectors.toSet());

        var required=java.util.EnumSet.noneOf(Family.class);
        required.addAll(covered);
        if(required.remove(Family.MARKETING_CONFIRM)){
            var confirmation=cuts.stream()
                .filter(f->f.family()==Family.MARKETING_CONFIRM).findFirst().orElseThrow();
            if(!confirmation.coverageRevision().equals(HrHandoffCompletionEvidence.v2PublicationFollowUpCoverage(scope,confirmation.items())))
                throw denied();
            // 接手人复用本人站内业务权限；绝不要求或签发原部门投递权限。
            requireAll(allowed,"marketing.draft.write.own");
        }
        var work=cuts.stream()
                .filter(familyCut->familyCut.family()==Family.LISTING_APPOINTMENTS_AND_OTHER_WORK).findFirst().orElseThrow();
        var waitlistItems=new java.util.HashSet<String>();
        int commissionSides=0;
        for(var witness:work.storeDraftLinks()){
            if(witness.equals(HrHandoffStoreDraftJoin.commissionWitness(witness.item()))){
                waitlistItems.add(witness.item());commissionSides++;
                requireAll(allowed,"listing.commission.read.own","listing.commission.confirm.own","listing.commission.issue.own");
                continue;
            }
            var mode=HrHandoffStoreDraftJoin.signingWaitlistMode(witness);
            if(mode==null)continue;
            waitlistItems.add(witness.item());
            requireAll(allowed,
                    com.bkanent.common.authz.SigningWaitlistQualification.buyerOperations(mode).toArray(String[]::new));
        }
        // 纯佣金侧不授予房源或预约读取；混合原成员保留原门禁。
        if(covered.contains(Family.LISTING_APPOINTMENTS_AND_OTHER_WORK)&&commissionSides!=work.items().size()&&!originalListingRead)throw denied();
        // 仍给原预约及其他既有成员所需权限；纯候补不以预约操作作为授权借口。
        if(!waitlistItems.isEmpty()&&work.items().size()==waitlistItems.size())
            required.remove(Family.LISTING_APPOINTMENTS_AND_OTHER_WORK);
        requireHandledFamilies(required,allowed);
    }
    static void requireHandledFamilies(Set<Family> covered,java.util.function.Predicate<String> allowed){
        // 只认真实本域已对齐的现有业务动作权限；原店 BROKER 或独审角色都不能替这些操作。
        for(var f:covered) switch(f){
            case CUSTOMER_PROFILES -> { /* 本人档案入口已按原店在岗经纪及客户原属校验。 */ }
            case CUSTOMER_OPEN_INQUIRIES,CUSTOMER_SCOPE_CONTINUITY -> requireAll(allowed,"customer.inquiry.read.own","customer.inquiry.write.own");
            case LISTING_UNSIGNED,LISTING_RETURNED_SIGNING -> requireAll(allowed,"listing.signing.write.own",
                "listing.signing.precheck.own","customer.signing.identity.own");
            case LISTING_PENDING_SIGNING -> requireAll(allowed,"listing.signing.write.own");
            case LISTING_PENDING_TRANSFER,LISTING_RETURNED_TRANSFER -> requireAll(allowed,"listing.transfer.evidence.write.own");
            case LISTING_APPOINTMENTS_AND_OTHER_WORK -> {
                // 只有已覆盖的预约办理入口可继续；域内证明仍须排除未接候补等其它种类。
                requireAll(allowed,"listing.viewing.appointment.read.own","listing.viewing.appointment.cancel.own");
                // listing.read 是已认证执行基线，不是角色授予；Listing 仍独立核对同一挂牌所有权。
            }
            case MARKETING_MATERIALS,MARKETING_MATERIAL_RIGHTS,MARKETING_DRAFTS,MARKETING_RIGHTS_DISPOSITION,AGENT_RECOVERY_AND_OTHER_WORK -> requireAll(allowed,"marketing.draft.write.own");
            // 未接对应真实操作/范围的族不能借共用稿件能力或发布渠道账户获准。
            default -> throw denied();
        }
    }
    private static void requireAll(java.util.function.Predicate<String> allowed,String... keys){
        for(var key:keys)if(!allowed.test(key))throw denied();
    }
    record Recipient(long broker,long until) { }
    static Recipient requireRecipient(AuthorizationRepository repo,Target t,Instant now) {
        var receiver=repo.snapshot(t.source().receiver(),now).orElseThrow(HrHandoffAuthorityConfiguration::denied);
        if (!"ACTIVE".equals(receiver.status()) || receiver.businessAdmin()&&!receiver.roleOnlyMode()
                || !Long.valueOf(t.source().company()).equals(receiver.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                || !Long.valueOf(t.originalStore()).equals(receiver.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))
                || receiver.businessIdentities().get("BROKER")==null) throw denied();
        var at=Timestamp.from(now);
        var stores=repo.jdbc().query("""
                SELECT m.org_id,m.is_primary,o.parent_id,o.status FROM auth_org_membership m JOIN auth_org_unit o ON o.id=m.org_id AND o.org_type='STORE'
                WHERE m.user_id=? AND m.status='ACTIVE' AND (m.valid_from IS NULL OR m.valid_from<=?)
                  AND (m.valid_until IS NULL OR m.valid_until>?) LIMIT 2
                """,(r,n)->r.getLong(1)==t.originalStore() && r.getBoolean(2) && r.getLong(3)==t.source().company() && "ACTIVE".equals(r.getString(4)),
                t.source().receiver(),at,at);
        if (!stores.equals(List.of(true))) throw denied();
        return new Recipient(receiver.businessIdentities().get("BROKER"),receiver.grantDeadline()==null?Long.MAX_VALUE:receiver.grantDeadline().getEpochSecond());
    }
    static void requireHistoricalStore(AuthorizationRepository repo,Target t,Instant now) {
        var at=Timestamp.from(now);
        // 只查四域已绑定的确切历史店，不以当前组织/日期猜旧店；原人员可在职、已离职、或已调店。
        var found=repo.jdbc().queryForList("""
                SELECT DISTINCT o.id FROM auth_work_store_membership_event e
                JOIN auth_org_membership m ON m.id=e.membership_id AND m.user_id=e.user_id AND m.org_id=e.store_org_id AND m.valid_from=e.valid_from
                JOIN auth_org_unit o ON o.id=e.store_org_id AND o.parent_id=e.company_id AND o.org_type='STORE' AND o.status='ACTIVE'
                  AND o.store_business_id=e.store_business_id AND o.revision=e.store_org_revision
                LEFT JOIN auth_work_store_membership_event c ON c.membership_id=e.membership_id AND c.event_slot='CLOSE'
                WHERE e.event_slot='OPEN' AND e.user_id=? AND e.company_id=? AND e.store_org_id=? AND e.event_at<=? AND e.valid_from<=?
                  AND EXISTS (SELECT 1 FROM auth_authorization_audit a WHERE a.event_id=e.auth_event_id AND a.actor_id=e.operator_user_id
                    AND a.target_type='USER' AND a.target_id=e.user_id AND
                      ((e.action_code='MOVE_IN' AND a.action='ORG_MEMBER_MOVED') OR (e.action_code IN ('ADD_EFFECTIVE','ADD_SCHEDULED')
                        AND a.action IN ('ORG_MEMBER_ADDED','ORG_SECONDARY_MEMBER_ADDED'))))
                  AND ((m.status='ACTIVE' AND c.membership_id IS NULL AND
                        ((m.valid_until IS NULL AND e.planned_until IS NULL) OR m.valid_until=e.planned_until))
                    OR (m.status='ENDED' AND c.user_id=e.user_id AND c.company_id=e.company_id AND c.store_org_id=e.store_org_id
                        AND c.store_business_id=e.store_business_id AND c.store_org_revision=e.store_org_revision AND c.valid_from=e.valid_from
                        AND m.valid_until=c.event_at AND c.event_at<=?
                        AND EXISTS (SELECT 1 FROM auth_authorization_audit x WHERE x.event_id=c.auth_event_id AND x.actor_id=c.operator_user_id
                          AND x.target_type='USER' AND x.target_id=e.user_id AND ((c.action_code='MOVE_OUT' AND x.action='ORG_MEMBER_MOVED')
                            OR (c.action_code='END' AND x.action='ORG_MEMBER_ENDED'))))) LIMIT 2
                """,Long.class,t.source().outgoing(),t.source().company(),t.originalStore(),at,at,at);
        if (!found.equals(List.of(t.originalStore()))) throw denied();
    }
    record ReviewerScopeEvidence(long until,String identity) { }
    static long reviewerScope(AuthorizationRepository repo,long actor,long company,long department,long store,Instant now) {
        return reviewerScopeEvidence(repo,actor,company,department,store,now).until();
    }
    static ReviewerScopeEvidence reviewerScopeEvidence(AuthorizationRepository repo,long actor,long company,long department,long store,Instant now) {
        var at=Timestamp.from(now);
        var selected=repo.jdbc().query("""
                SELECT g.valid_until,g.request_id,g.grant_version,g.configure_event_id,g.review_event_id,g.valid_from,g.store_org_revision
                FROM auth_handoff_finalize_scope_grant g
                JOIN auth_handoff_finalize_scope_request q ON q.request_id=g.request_id AND q.reviewer_user_id=g.reviewer_user_id
                  AND q.company_id=g.company_id AND q.department_id=g.department_id AND q.store_org_id=g.store_org_id
                  AND q.store_business_id=g.store_business_id AND q.store_org_revision=g.store_org_revision
                  AND q.prior_grant_version=g.grant_version-1 AND q.configured_by=g.configured_by AND q.reviewed_by=g.reviewed_by
                  AND q.configure_event_id=g.configure_event_id AND q.review_event_id=g.review_event_id AND q.valid_from=g.valid_from
                  AND q.valid_until=g.valid_until AND q.decided_at<=?
                JOIN auth_org_unit co ON co.id=g.company_id AND co.org_type='COMPANY' AND co.parent_id IS NULL AND co.status='ACTIVE'
                JOIN auth_org_unit dept ON dept.id=g.department_id AND dept.parent_id=g.company_id AND dept.org_type='DEPARTMENT' AND dept.status='ACTIVE'
                JOIN auth_org_unit s ON s.id=g.store_org_id AND s.parent_id=g.company_id AND s.org_type='STORE' AND s.status='ACTIVE'
                    AND s.store_business_id=g.store_business_id AND s.revision=g.store_org_revision
                WHERE g.reviewer_user_id=? AND g.company_id=? AND g.department_id=? AND g.store_org_id=? AND g.operation_code=?
                  AND g.valid_from<=? AND g.valid_until>? AND g.revoked_at IS NULL
                  AND EXISTS (SELECT 1 FROM auth_authorization_audit a WHERE a.event_id=g.configure_event_id AND a.actor_id=g.configured_by
                    AND a.target_type='USER' AND a.target_id=g.reviewer_user_id AND a.action='HANDOFF_FINALIZE_SCOPE_CONFIGURED' AND a.created_at<=?)
                  AND EXISTS (SELECT 1 FROM auth_authorization_audit a WHERE a.event_id=g.review_event_id AND a.actor_id=g.reviewed_by
                    AND a.target_type='USER' AND a.target_id=g.reviewer_user_id AND a.action='HANDOFF_FINALIZE_SCOPE_REVIEWED' AND a.created_at<=?) LIMIT 2
                """,(r,n)->new ReviewerScopeEvidence(r.getTimestamp(1).toInstant().getEpochSecond(),
                    HrHandoffCompletionEvidence.digest("hr-review-scope:v1\n"+actor+"\n"+company+"\n"+department+"\n"+store+"\n"+r.getString(2)
                            +"\n"+r.getLong(3)+"\n"+r.getString(4)+"\n"+r.getString(5)+"\n"+r.getTimestamp(6).toInstant()+"\n"+r.getTimestamp(1).toInstant()+"\n"+r.getLong(7))),
                    at,actor,company,department,store,MarketingHandoffOperations.FINALIZE,at,at,at,at);
        if (selected.size()!=1) throw denied();
        return selected.get(0);
    }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
}
