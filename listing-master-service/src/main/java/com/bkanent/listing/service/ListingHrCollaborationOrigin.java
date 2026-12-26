package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Target;
import com.bkanent.common.rpc.ListingSigningIdentityReceipt;
import java.time.Clock;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 每一方仅能在本人真实确认事务中冻结其原店；不把卖方挂牌店、邀请或对方资格当买方确认。 */
@Component
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,"handoff.hr-rehearsal.listing-collaboration-origin-enabled"},havingValue="true")
final class ListingHrCollaborationOrigin {
    private final JdbcTemplate jdbc;
    private final long company;
    private final Clock clock;
    @org.springframework.beans.factory.annotation.Autowired
    ListingHrCollaborationOrigin(JdbcTemplate jdbc,Environment env){
        this(jdbc,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class),Clock.systemUTC());
        HandoffIsolatedAdminSupport.requireLoopback(env);
    }
    ListingHrCollaborationOrigin(JdbcTemplate jdbc,long company,Clock clock){
        if(company<1||jdbc==null||clock==null)throw denied();
        this.jdbc=jdbc;this.company=company;this.clock=clock;
    }
    long now(){return clock.millis();}
    void record(long listing,UUID id,long version,String side,long actor,long broker,long company,String pairSignature,
            String request,long at,ListingSigningIdentityReceipt.Party fact){
        if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                   ||!TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource())))throw denied();
        if(!Set.of("buyer","seller").contains(side))throw denied();
        var auth=AuthzRequestScope.requireCurrent();var scope=auth.context();var shop=scope.orgStoreId();
        if(this.company!=company||!Long.valueOf(company).equals(scope.companyId())||shop==null||shop<1||scope.departmentId()!=null||!com.bkanent.common.authz.HrRolePolicyEvidence.permitsVerified(auth)
                ||actor!=AuthzRequestScope.actorId()||!Long.valueOf(broker).equals(scope.businessIdentities().get("BROKER")))return;
        RequestBinding b;
        try{b=AuthzRequestScope.requireOriginalIngress().binding();}
        catch(AuthzException e){if(e.code()==AuthzErrorCode.PERMISSION_DENIED)return;throw e;}
        String path="/listings/"+listing+"/signing/collaborations/"+id+"/"+side+"-confirmation";
        if(!"gateway".equals(b.callerService())||!"listing-master-service".equals(b.audience())||!"POST".equals(b.method())
                ||!path.equals(b.originalPath())||!path.equals(b.targetPath())||!b.query().isEmpty()||pairSignature==null||pairSignature.isBlank())return;
        // 不复制个人资料，仅将已实名审核的本侧版本与精确原确认提交值绑定。
        if(jdbc.update("""
            INSERT INTO listing_hr_collaboration_side(collaboration_id,collaboration_version,side_name,actor_user_id,broker_id,
                company_id,original_store,confirmed_ms,party_digest,command_key,ingress_digest,authority_digest,pair_digest)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,id.toString(),version,side,actor,broker,company,shop,at,party(fact.profileId(),fact.attestationId(),fact.identityRevision()),
                request,b.bodyHash(),AuthzCanonicalHash.signedResponseHash(auth),hash(pairSignature))!=1)throw denied();
    }
    String source(Target target,long listing,UUID id){
        if(target==null||target.source().company()!=company)throw denied();
        var p=target.source();var rows=jdbc.query("""
              SELECT c.listing_version,c.created_ms,c.expires_ms,c.seller_user_id,c.seller_broker_id,c.buyer_user_id,c.buyer_broker_id,
                     b.original_store,s.original_store,b.confirmed_ms,s.confirmed_ms,b.party_digest,s.party_digest,b.ingress_digest,s.ingress_digest,
                     b.authority_digest,s.authority_digest,b.pair_digest,s.pair_digest,bf.buyer_profile_id,sf.seller_profile_id,
                     bf.buyer_attestation_id,sf.seller_attestation_id,bf.buyer_identity_revision,sf.seller_identity_revision
                FROM listing_signing_collaboration c
                JOIN listing_signing_buyer_confirmation bf ON bf.collaboration_id=c.collaboration_id AND bf.buyer_user_id=c.buyer_user_id
                JOIN listing_signing_seller_confirmation sf ON sf.collaboration_id=c.collaboration_id AND sf.seller_user_id=c.seller_user_id
                JOIN listing_hr_collaboration_side b ON b.collaboration_id=c.collaboration_id AND b.side_name='buyer' AND b.actor_user_id=c.buyer_user_id
                   AND b.broker_id=c.buyer_broker_id AND b.company_id=c.company_id AND b.collaboration_version=1 AND bf.collaboration_version=1
                   AND b.confirmed_ms=bf.confirmed_ms AND b.command_key=bf.request_id
                JOIN listing_hr_collaboration_side s ON s.collaboration_id=c.collaboration_id AND s.side_name='seller' AND s.actor_user_id=c.seller_user_id
                   AND s.broker_id=c.seller_broker_id AND s.company_id=c.company_id AND s.collaboration_version=1 AND sf.collaboration_version=1
                   AND s.confirmed_ms=sf.confirmed_ms AND s.command_key=sf.request_id
                JOIN listing_info l ON l.id=c.listing_id AND l.version=c.listing_version AND l.owner_user_id=c.seller_user_id
                   AND l.owner_customer_id=c.seller_profile_id AND l.deleted=0 AND l.status='ON_SALE'
               WHERE c.collaboration_id=? AND c.listing_id=? AND c.company_id=? AND c.expires_ms>?
                   AND ((c.buyer_user_id=? AND b.original_store=?) OR (c.seller_user_id=? AND s.original_store=?))
                   AND c.buyer_user_id<>c.seller_user_id AND bf.confirmed_ms>=c.created_ms AND sf.confirmed_ms>=c.created_ms
                   AND bf.confirmed_ms<c.expires_ms AND sf.confirmed_ms<c.expires_ms
                   AND NOT EXISTS(SELECT 1 FROM listing_signing_collaboration_registration r WHERE r.collaboration_id=c.collaboration_id)
                """,(r,n)->{
                    for(int i=12;i<=19;i++)if(!isHash(r.getString(i)))throw denied();
                    if(!party(r.getLong(20),r.getString(22),r.getLong(24)).equals(r.getString(12))
                       ||!party(r.getLong(21),r.getString(23),r.getLong(25)).equals(r.getString(13)))throw denied();
                    var stable=new ArrayList<String>();stable.add(HrHandoffCompletionEvidence.caseKey(p,target.originalStore()));
                    stable.add(id.toString());stable.add(Long.toString(listing));stable.add(r.getLong(4)==p.outgoing()?"seller":"buyer");
                    for(int i=1;i<=19;i++)stable.add(r.getString(i));
                    return hash("listing-hr-two-real-confirmations:v1\n"+String.join("\n",stable));
                },id.toString(),listing,company,now(),p.outgoing(),target.originalStore(),p.outgoing(),target.originalStore());
        return rows.size()==1?rows.get(0):null;
    }
    private static String party(long profile,String id,long rev){
        if(profile<1||id==null||!UUID.fromString(id).toString().equals(id)||rev<0)throw denied();
        return hash("listing-hr-side-identity:v1\n"+profile+"\n"+id+"\n"+rev);
    }
    private static String hash(String s){return AuthzCanonicalHash.bodyHash(s.getBytes(StandardCharsets.UTF_8));}
    private static boolean isHash(String s){return s!=null&&s.matches("[a-f0-9]{64}");}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
