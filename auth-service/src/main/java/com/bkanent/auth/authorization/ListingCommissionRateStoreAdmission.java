package com.bkanent.auth.authorization;

import com.bkanent.common.authz.*;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.Store;
import static com.bkanent.common.authz.ListingCommissionRateStoreReceipt.*;

/** 当前费率提报侧及其当前有权同店经理，不用历史业绩归属或原佣金异议权限代替。 */
public final class ListingCommissionRateStoreAdmission {
    private final AuthorizationRepository repository;
    private final Map<String,PublicKey> authorityKeys,listingKeys;
    private final Clock clock;

    public ListingCommissionRateStoreAdmission(AuthorizationRepository repository,Map<String,PublicKey> authorityKeys,
            Map<String,PublicKey> listingKeys,Clock clock){
        this.repository=repository;this.authorityKeys=Map.copyOf(authorityKeys);this.listingKeys=Map.copyOf(listingKeys);this.clock=clock;
    }

    public ListingCommissionRateStoreReceipt verify(ListingCommissionRateStoreReceipt.Target target,RequestBinding original,
             String credentialDigest,AuthzResponse ingress,CallerProof proof,String keyId,PrivateKey key){
        if(target==null||original==null||credentialDigest==null||ingress==null||proof==null)throw denied();
        var now=clock.instant();var rpc=ListingCommissionRateStoreReceipt.RPC;
        AuthzSignature.verifyCallerProof(proof,ListingCommissionRateStoreReceipt.CALLER,"auth-service",rpc,proof.requestId(),
                ListingCommissionRateStoreReceipt.callerHash(target,ingress,original),proof.nonce(),Set.of(rpc),listingKeys,now);
        try(var scope=AuthzRequestScope.verifyAndOpenForwarded(ingress,ListingCommissionRateStoreReceipt.CALLER,authorityKeys,now)){
            ListingCommissionRateStoreReceipt.requireOriginal(target,ingress,original,credentialDigest,now);
            AuthzRequestScope.requireOperation(target.operation());
            var c=ingress.context();long actor=AuthzRequestScope.actorId();
            if(proof.requestId().equals(original.requestId())||proof.nonce().equals(original.nonce())
                    ||proof.issuedAtEpochSecond()<c.issuedAtEpochSecond()
                    ||proof.expiresAtEpochSecond()-proof.issuedAtEpochSecond()>5
                    ||proof.expiresAtEpochSecond()>Math.min(original.expiresAtEpochSecond(),AuthzDeadlines.effectiveDeadline(c,ingress.snapshot(),ingress.freshness())))
                throw denied();
            if(!repository.consumeNonce(ListingCommissionRateStoreReceipt.CALLER,proof.keyId(),
                    AuthzCanonicalHash.bodyHash(proof.nonce().getBytes(StandardCharsets.US_ASCII)),now,Instant.ofEpochSecond(proof.expiresAtEpochSecond())))
                throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
            return repository.withWriterLock(()->{
                var at=clock.instant();if(!repository.roleOnlyMode())throw denied();
                var operator=repository.snapshot(actor,at).orElseThrow(ListingCommissionRateStoreAdmission::denied);
                var handler=actor==target.handlerActor()?operator:repository.snapshot(target.handlerActor(),at)
                        .orElseThrow(ListingCommissionRateStoreAdmission::denied);
                long company=target.companyId();
                // 新权限必须来自实际有效角色；管理员名称或名义岗位均不获自动审批权。
                if(!"ACTIVE".equals(operator.status())||!"ACTIVE".equals(handler.status())
                        ||operator.permissionRevision()!=c.permissionRevision()||operator.credentialEpoch()!=c.credentialEpoch()
                        ||!operator.permissions().contains(target.operation())
                        ||!Long.valueOf(company).equals(operator.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        ||!Long.valueOf(company).equals(handler.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        ||!Long.valueOf(target.handlerBroker()).equals(handler.businessIdentities().get("BROKER"))
                        ||target.mode().own()&&(actor!=target.handlerActor()
                            ||!Long.valueOf(target.handlerBroker()).equals(c.businessIdentities().get("BROKER"))))throw denied();
                var handlerStore=currentStore(repository,target.handlerActor(),company,handler,at);
                // 实际审批权限或已生效主管关系均触发直属上级审核；不以角色名臆测岗位。
                var relation=activeRelation(repository,target.handlerActor(),company,handlerStore.store(),at);
                boolean special=handler.permissions().contains(REVIEW_STORE)||relation.active();
                var mode=target.mode();
                Store operatorProof=null;SupervisorBinding binding=null;
                boolean reviewEligible=false;
                long until=handlerStore.deadline();
                if(mode.supervisor()){
                    if(!special||relation.exact()==null||relation.exact().supervisor()!=actor||actor==target.handlerActor())throw denied();
                    var upper=currentOrg(repository,actor,company,operator,at);
                    requireOperatorOrg(c,upper);operatorProof=upper.store();
                    binding=supervisorBinding(target,handlerStore.store(),relation.exact(),upper);
                    reviewEligible=operator.permissions().contains(REVIEW_SUPERVISOR)&&signed(c,ingress,REVIEW_SUPERVISOR);
                    if(mode==Mode.REVIEW_SUPERVISOR&&!reviewEligible)throw denied();
                    until=Math.min(until,Math.min(relation.deadline(),upper.deadline()));
                }else if(mode==Mode.FREEZE_CHECK){
                    // 原签约入口的真实操作人不一定是协作买侧经纪；原实际签约资格仍独立校验。
                    var submitter=currentStore(repository,actor,company,operator,at);
                    requireOperatorStore(c,submitter.store());operatorProof=submitter.store();
                    Long submitterBroker=operator.businessIdentities().get("BROKER");
                    if(submitterBroker==null||submitterBroker<=0||!submitterBroker.equals(c.businessIdentities().get("BROKER")))throw denied();
                    if("DRAFT".equals(target.sourceKind())&&actor!=target.handlerActor())throw denied();
                    if("COLLABORATION".equals(target.sourceKind())&&!operator.permissions().containsAll(
                            ListingCollaborationRegistrationDayStoreReceipt.REQUIRED_OPERATIONS))throw denied();
                    var approval=target.freezeApproval();
                    var approver=repository.snapshot(approval.approverActor(),at).orElseThrow(ListingCommissionRateStoreAdmission::denied);
                    if(!"ACTIVE".equals(approver.status())||!Long.valueOf(company).equals(approver.businessIdentities().get(AuthzContract.COMPANY_IDENTITY)))throw denied();
                    if(approval.scope()==ApprovalScope.SUPERVISOR){
                        if(!special||relation.exact()==null||!approval.relationId().equals(relation.exact().id())
                                ||approval.relationVersion()!=relation.exact().version()||approval.approverActor()!=relation.exact().supervisor()
                                ||!approver.permissions().contains(REVIEW_SUPERVISOR))throw denied();
                        var upper=currentOrg(repository,approval.approverActor(),company,approver,at);
                        binding=supervisorBinding(target,handlerStore.store(),relation.exact(),upper);
                        until=Math.min(until,Math.min(relation.deadline(),upper.deadline()));
                    }else{
                        if(special||!approver.permissions().contains(REVIEW_STORE))throw denied();
                        var reviewer=currentStore(repository,approval.approverActor(),company,approver,at);
                        if(!sameStore(reviewer.store(),handlerStore.store()))throw denied();
                        until=Math.min(until,reviewer.deadline());
                    }
                    reviewEligible=true;until=Math.min(until,submitter.deadline());
                }else{
                    var current=actor==target.handlerActor()?handlerStore:currentStore(repository,actor,company,operator,at);
                    operatorProof=current.store();requireOperatorStore(c,operatorProof);
                    if(!sameStore(operatorProof,handlerStore.store()))throw denied();
                    if(!mode.own()){
                        reviewEligible=!special&&actor!=target.handlerActor()&&operator.permissions().contains(REVIEW_STORE)&&signed(c,ingress,REVIEW_STORE);
                        if(mode==Mode.REVIEW_STORE&&!reviewEligible)throw denied();
                    }
                    until=Math.min(until,current.deadline());
                }
                return ListingCommissionRateStoreReceipt.issue(target,ingress,original,proof,actor,company,handlerStore.store(),
                        operatorProof,binding,reviewEligible,clock.instant(),until,keyId,key);
            });
        }
    }

    static boolean signed(AuthorizationContext context,AuthzResponse ingress,String code){
        return AuthzOperationPolicy.allows(code,context.allowedOperations(),ingress.snapshot().permissions());
    }
    static boolean sameStore(Store a,Store b){
        return a.organization()==b.organization()&&a.business()==b.business()&&a.mappingVersion()==b.mappingVersion();
    }
    static void requireOperatorStore(AuthorizationContext c,Store store){
        if(!Long.valueOf(store.organization()).equals(c.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))
                ||!Long.valueOf(store.business()).equals(c.businessIdentities().get("STORE")))throw denied();
    }
    static void requireOperatorOrg(AuthorizationContext c,CurrentOrg org){
        if(org.store()!=null)requireOperatorStore(c,org.store());
        else if(!Long.valueOf(org.organization()).equals(c.businessIdentities().get(AuthzContract.DEPARTMENT_IDENTITY)))throw denied();
    }
    record Relation(String id,long version,long supervisor,long org,long business,long membership,long mapping,
            long validUntil,String kind,long configured,Long reviewed,Long reviewedAt,Boolean reviewApproved,
            long configRevision,Long reviewRevision,String configEvent,String reviewEvent,String proposalHash,boolean configAudited,boolean reviewAudited){}
    record RelationState(boolean active,Relation exact,long deadline){}
    static RelationState activeRelation(AuthorizationRepository repository,long manager,long company,Store store,Instant now){
        var rows=repository.jdbc().query("""
            SELECT relation_id,relation_version,supervisor_user_id,store_org_id,store_business_id,
                store_membership_id,store_mapping_version,valid_until_ms,operation_kind,configured_by,reviewed_by,reviewed_ms,
                review_approved,config_permission_revision,review_permission_revision,config_event_id,review_event_id,proposal_hash,
                EXISTS(SELECT 1 FROM auth_authorization_audit a WHERE a.event_id=r.config_event_id
                    AND a.actor_id=r.configured_by AND a.actor_revision=r.config_permission_revision
                    AND a.action='RATE_SUPERVISOR_CONFIGURED' AND a.target_type='USER' AND a.target_id=r.manager_user_id) AS config_audited,
                EXISTS(SELECT 1 FROM auth_authorization_audit a WHERE a.event_id=r.review_event_id
                    AND a.actor_id=r.reviewed_by AND a.actor_revision=r.review_permission_revision
                    AND a.action='RATE_SUPERVISOR_REVIEW_APPROVED' AND a.target_type='USER' AND a.target_id=r.manager_user_id) AS review_audited
            FROM auth_listing_commission_rate_supervisor r WHERE r.company_id=? AND r.manager_user_id=? AND r.status='ACTIVE'
                AND r.valid_from_ms<=? AND r.valid_until_ms>? LIMIT 2
            """,(rs,n)->new Relation(rs.getString(1),rs.getLong(2),rs.getLong(3),rs.getLong(4),rs.getLong(5),
                    rs.getLong(6),rs.getLong(7),rs.getLong(8),rs.getString(9),rs.getLong(10),
                    rs.getObject(11,Long.class),rs.getObject(12,Long.class),rs.getObject(13,Boolean.class),rs.getLong(14),
                    rs.getObject(15,Long.class),rs.getString(16),rs.getString(17),rs.getString(18),rs.getBoolean(19),rs.getBoolean(20)),company,manager,now.toEpochMilli(),now.toEpochMilli());
        if(rows.isEmpty())return new RelationState(false,null,now.plusSeconds(5).getEpochSecond());
        if(rows.size()!=1)throw denied();
        var r=rows.get(0);
        if(!"ASSIGN".equals(r.kind())||r.version()<=0||r.configured()<=0||r.reviewed()==null||r.reviewed()<=0
                ||r.configured()==r.reviewed()||r.reviewedAt()==null||r.reviewedAt()>now.toEpochMilli()
                ||!Boolean.TRUE.equals(r.reviewApproved())||!r.configAudited()||!r.reviewAudited()||r.configRevision()<=0||r.reviewRevision()==null||r.reviewRevision()<=0
                ||!isUuid(r.configEvent())||!isUuid(r.reviewEvent())||r.configEvent().equals(r.reviewEvent())
                ||r.proposalHash()==null||!r.proposalHash().matches("[a-f0-9]{64}")
                ||r.supervisor()<=0||r.supervisor()==manager||r.configured()==manager||r.reviewed()==manager
                ||r.configured()==r.supervisor()||r.reviewed()==r.supervisor())throw denied();
        // 调店/映射变更后不以旧配置继续审批；已有但不再匹配的主管关系也不能当作普通经纪放行。
        if(r.org()!=store.organization()||r.business()!=store.business()||r.membership()!=store.membership()
                ||r.mapping()!=store.mappingVersion())return new RelationState(true,null,now.plusSeconds(5).getEpochSecond());
        long deadline=Math.min(now.plusSeconds(5).getEpochSecond(),Math.floorDiv(r.validUntil(),1000));
        Long future=repository.jdbc().queryForObject("""
            SELECT MIN(valid_from_ms) FROM auth_listing_commission_rate_supervisor
            WHERE company_id=? AND manager_user_id=? AND status='ACTIVE' AND valid_from_ms>?
            """,Long.class,company,manager,now.toEpochMilli());
        if(future!=null)deadline=Math.min(deadline,Math.floorDiv(future,1000));
        return new RelationState(true,r,deadline);
    }
    private static SupervisorBinding supervisorBinding(Target target,Store store,Relation relation,CurrentOrg upper){
        return new SupervisorBinding(relation.id(),relation.version(),target.handlerActor(),relation.supervisor(),
                target.companyId(),store.organization(),upper.membership(),upper.organization(),upper.revision(),upper.type());
    }
    record CurrentOrg(long membership,long organization,long revision,String type,Store store,long deadline){}
    private record Primary(long membership,long org,long revision,String type,long company,String status,String companyStatus,String companyType,
            Long rootParent,Instant until){}
    static CurrentOrg currentOrg(AuthorizationRepository repository,long user,long company,EffectivePermissionService.Snapshot snapshot,Instant now){
        var at=Timestamp.from(now);var ids=snapshot.businessIdentities();
        var rows=repository.jdbc().query("""
            SELECT m.id,o.id AS org_id,o.revision,o.org_type,o.parent_id,o.status,c.status AS company_status,
                c.org_type AS company_type,c.parent_id AS root_parent,m.valid_until
            FROM auth_org_membership m JOIN auth_org_unit o ON o.id=m.org_id
            LEFT JOIN auth_org_unit c ON c.id=o.parent_id
            WHERE m.user_id=? AND m.status='ACTIVE' AND m.is_primary=1 AND (m.valid_from IS NULL OR m.valid_from<=?)
               AND (m.valid_until IS NULL OR m.valid_until>?) LIMIT 2
            """,(rs,n)->{
                var end=rs.getTimestamp(10);
                return new Primary(rs.getLong(1),rs.getLong(2),rs.getLong(3),rs.getString(4),rs.getLong(5),rs.getString(6),
                    rs.getString(7),rs.getString(8),rs.getObject(9,Long.class),end==null?null:end.toInstant());
            },user,at,at);
        if(rows.size()!=1)throw denied();
        var p=rows.get(0);
        if(p.membership()<=0||p.org()<=0||p.revision()<=0||p.company()!=company||!"ACTIVE".equals(p.status())
                ||!"ACTIVE".equals(p.companyStatus())||!"COMPANY".equals(p.companyType())||p.rootParent()!=null
                ||!"ACTIVE".equals(snapshot.status())||!Long.valueOf(company).equals(ids.get(AuthzContract.COMPANY_IDENTITY)))throw denied();
        if("STORE".equals(p.type())){
            var store=currentStore(repository,user,company,snapshot,now);
            if(p.membership()!=store.store().membership()||p.org()!=store.store().organization()||p.revision()!=store.store().mappingVersion())throw denied();
            return new CurrentOrg(p.membership(),p.org(),p.revision(),p.type(),store.store(),store.deadline());
        }
        if(!"DEPARTMENT".equals(p.type())||!Long.valueOf(p.org()).equals(ids.get(AuthzContract.DEPARTMENT_IDENTITY))
                ||ids.containsKey(AuthzContract.ORG_STORE_IDENTITY)||ids.containsKey("STORE"))throw denied();
        // 职能主管无需经纪人身份，无当前门店；存在互相冲突的门店成员关系时不签发。
        Integer other=repository.jdbc().queryForObject("""
            SELECT COUNT(*) FROM auth_org_membership m JOIN auth_org_unit o ON o.id=m.org_id AND o.org_type='STORE'
            WHERE m.user_id=? AND m.status='ACTIVE' AND (m.valid_from IS NULL OR m.valid_from<=?)
                AND (m.valid_until IS NULL OR m.valid_until>?)
            """,Integer.class,user,at,at);
        if(other==null||other!=0)throw denied();
        long deadline=now.plusSeconds(5).getEpochSecond();
        if(snapshot.grantDeadline()!=null)deadline=Math.min(deadline,snapshot.grantDeadline().getEpochSecond());
        if(p.until()!=null)deadline=Math.min(deadline,p.until().getEpochSecond());
        var next=repository.jdbc().queryForObject("""
            SELECT MIN(m.valid_from) FROM auth_org_membership m JOIN auth_org_unit o ON o.id=m.org_id
            WHERE m.user_id=? AND m.status='ACTIVE' AND (m.is_primary=1 OR o.org_type='STORE')
                AND m.valid_from>? AND (m.valid_until IS NULL OR m.valid_until>m.valid_from)
            """,Timestamp.class,user,at);
        if(next!=null)deadline=Math.min(deadline,next.toInstant().getEpochSecond());
        return new CurrentOrg(p.membership(),p.org(),p.revision(),p.type(),null,deadline);
    }
    record Current(Store store,long deadline){}
    private record Member(long id,boolean primary,long org,long business,long revision,long company,String status,
            String companyStatus,String companyType,Long rootParent,Instant until){}
    static Current currentStore(AuthorizationRepository repository,long user,long company,EffectivePermissionService.Snapshot snapshot,Instant now){
        var ids=snapshot.businessIdentities();
        Long org=ids.get(AuthzContract.ORG_STORE_IDENTITY),business=ids.get("STORE");
        if(org==null||org<=0||business==null||business<=0||!repository.hasUniqueCurrentStore(user,company,org,now))throw denied();
        // 在同一Auth目录锁内直接取当前有效成员、真实当前门店映射版本和公司根。费率申请是实时作用域，不拿上午旧店作授权。
        var at=Timestamp.from(now);
        var rows=repository.jdbc().query("""
            SELECT m.id,m.is_primary,o.id AS org_id,o.store_business_id,o.revision,o.parent_id,o.status,
                c.status AS company_status,c.org_type AS company_type,c.parent_id AS root_parent,m.valid_until
            FROM auth_org_membership m JOIN auth_org_unit o ON o.id=m.org_id AND o.org_type='STORE'
            LEFT JOIN auth_org_unit c ON c.id=o.parent_id
            WHERE m.user_id=? AND m.status='ACTIVE' AND (m.valid_from IS NULL OR m.valid_from<=?)
                AND (m.valid_until IS NULL OR m.valid_until>?) LIMIT 2
            """,(rs,n)->{
                var end=rs.getTimestamp("valid_until");
                return new Member(rs.getLong("id"),rs.getBoolean("is_primary"),rs.getLong("org_id"),rs.getLong("store_business_id"),
                    rs.getLong("revision"),rs.getLong("parent_id"),rs.getString("status"),rs.getString("company_status"),
                    rs.getString("company_type"),rs.getObject("root_parent",Long.class),end==null?null:end.toInstant());
            },user,at,at);
        if(rows.size()!=1)throw denied();
        var m=rows.get(0);
        if(m.id()<=0||!m.primary()||m.org()!=org||m.business()!=business||m.revision()<=0||m.company()!=company
                ||!"ACTIVE".equals(m.status())||!"ACTIVE".equals(m.companyStatus())||!"COMPANY".equals(m.companyType())||m.rootParent()!=null)throw denied();
        // 组织目录是真源；不存在旧镜像可用组织映射，若旧镜像存在且冲突则拒绝而非猜测。
        var legacy=repository.jdbc().queryForList("SELECT store_id FROM auth_user_store_identity WHERE user_id=?",Long.class,user);
        if(!legacy.isEmpty()&&!legacy.equals(List.of(business)))throw denied();
        long deadline=now.plusSeconds(5).getEpochSecond();
        if(snapshot.grantDeadline()!=null)deadline=Math.min(deadline,snapshot.grantDeadline().getEpochSecond());
        if(m.until()!=null)deadline=Math.min(deadline,m.until().getEpochSecond());
        // 任何将生效的主成员或STORE成员会改变当前唯一性，不能让短证据跨过实际起止边界。
        var next=repository.jdbc().queryForObject("""
            SELECT MIN(m.valid_from) FROM auth_org_membership m JOIN auth_org_unit o ON o.id=m.org_id
            WHERE m.user_id=? AND m.status='ACTIVE' AND (m.is_primary=1 OR o.org_type='STORE')
                AND m.valid_from>? AND (m.valid_until IS NULL OR m.valid_until>m.valid_from)
            """,Timestamp.class,user,at);
        if(next!=null)deadline=Math.min(deadline,next.toInstant().getEpochSecond());
        return new Current(new Store(m.id(),m.org(),m.business(),m.revision()),deadline);
    }
    private static boolean isUuid(String value){try{return value!=null&&java.util.UUID.fromString(value).toString().equals(value);}catch(IllegalArgumentException invalid){return false;}}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
