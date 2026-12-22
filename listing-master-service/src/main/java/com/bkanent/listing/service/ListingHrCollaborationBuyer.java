package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.rpc.ListingSigningIdentityReceipt;
import java.time.Clock;
import java.security.PrivateKey;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static com.bkanent.listing.service.ListingHrEffectMembership.*;

/** 只接本笔既有双经纪买方一侧当前人；原卖方与两份历史确认不写，消费须再次核对现时任职及两侧档案。 */
final class ListingHrCollaborationBuyer {
    private final JdbcTemplate jdbc;
    private final ListingHrCollaborationOrigin origin;
    private final HrHandoffEffectiveVisibilityRpc central;
    private final Pin marketing;
    private final String id;
    private final PrivateKey key;
    private final Clock clock;
    ListingHrCollaborationBuyer(JdbcTemplate jdbc,ListingHrCollaborationOrigin origin,HrHandoffEffectiveVisibilityRpc central,
            Pin marketing,String id,PrivateKey key,Clock clock){
        this.jdbc=jdbc;this.origin=origin;this.central=central;this.marketing=marketing;this.id=id;this.key=key;this.clock=clock;
    }
    record Raw(long company,long buyer,long buyerBroker,long seller,long sellerBroker,long listingVersion,long deadline){
        boolean matches(long seller,long broker,long v,long end){return this.seller==seller&&sellerBroker==broker&&listingVersion==v&&deadline==end;}
    }
    Raw raw(long listing,UUID c){
        var rows=jdbc.query("""
             SELECT company_id,buyer_user_id,buyer_broker_id,seller_user_id,seller_broker_id,listing_version,expires_ms
               FROM listing_signing_collaboration WHERE collaboration_id=? AND listing_id=?
            """,(r,n)->new Raw(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getLong(5),r.getLong(6),r.getLong(7)),c.toString(),listing);
        if(rows.size()!=1)throw denied();return rows.get(0);
    }
    record Slot(long listing,UUID collaboration,UUID exact,long v,String target,String source,long receiver,long newBroker,long company,long shop,
                long original,long oldBroker,long deadline,String prepared,String effect,String originalRequest,String manifest){ }
    Slot exact(long listing,UUID c,boolean lock){
        var rows=jdbc.query("""
              SELECT case_ref,version_no,target_digest,source_digest,next_actor,next_broker,company_id,original_store,
                    original_actor,original_broker,deadline_ms,prepared_id,effect_id,original_request_digest,manifest_digest
              FROM listing_hr_collaboration_buyer_handler WHERE collaboration_id=? AND listing_id=?
            """+(lock?" FOR UPDATE":""),(r,n)->new Slot(listing,c,UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),r.getString(4),
                r.getLong(5),r.getLong(6),r.getLong(7),r.getLong(8),r.getLong(9),r.getLong(10),r.getLong(11),r.getString(12),r.getString(13),r.getString(14),r.getString(15)),
                c.toString(),listing);
        if(rows.size()>1)throw denied();return rows.isEmpty()?null:rows.get(0);
    }
    String persistVerified(Target t,long listing,UUID c,String source,long broker,String prepared,boolean apply){
        writable();if(!hash(source)||broker<1)throw conflict();
        if(!jdbc.queryForList("SELECT id FROM listing_info WHERE id=? AND deleted=0 FOR UPDATE",Long.class,listing).equals(List.of(listing))
                ||!jdbc.queryForList("SELECT collaboration_id FROM listing_signing_collaboration WHERE listing_id=? AND collaboration_id=? FOR UPDATE",
                    String.class,listing,c.toString()).equals(List.of(c.toString())))throw conflict();
        var nativeOwner=raw(listing,c);var h=exact(listing,c,true);
        if(nativeOwner.company()!=t.source().company()||nativeOwner.buyer()!=t.source().outgoing()||nativeOwner.seller()==t.source().receiver()
                ||nativeOwner.buyerBroker()==broker||nativeOwner.sellerBroker()==broker)throw denied();
        String p=digest("listing-hr-collaboration-buyer-prepare:v1\n"+t.binding()+"\n"+c+"\n"+source+"\n"+broker);
        String e=digest("listing-hr-collaboration-buyer-effect:v1\n"+p);
        if(h!=null&&(!h.target().equals(t.binding())||!h.source().equals(source)||!h.prepared().equals(p)
                ||h.original()!=t.source().outgoing()||h.receiver()!=t.source().receiver()||h.newBroker()!=broker
                ||h.deadline()!=nativeOwner.deadline()||h.shop()!=t.originalStore()))throw conflict();
        if(apply&&(h==null||!p.equals(prepared)))throw conflict();
        if(apply&&h.effect()!=null){if(!e.equals(h.effect()))throw conflict();return e;}
        if(!source.equals(origin.source(t,listing,c)))throw conflict();
        if(!apply){
            if(h==null&&jdbc.update("""
              INSERT INTO listing_hr_collaboration_buyer_handler(collaboration_id,listing_id,case_ref,version_no,target_digest,source_digest,
                company_id,original_store,original_actor,original_broker,next_actor,next_broker,deadline_ms,prepared_id,original_request_digest,manifest_digest)
              VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
              """,c.toString(),listing,t.source().caseRef().toString(),t.version(),t.binding(),source,t.source().company(),t.originalStore(),
              nativeOwner.buyer(),nativeOwner.buyerBroker(),t.source().receiver(),broker,nativeOwner.deadline(),p,t.source().registeredDigest(),t.manifestDigest())!=1)throw conflict();
            return p;
        }
        if(jdbc.update("UPDATE listing_hr_collaboration_buyer_handler SET effect_id=? WHERE collaboration_id=? AND prepared_id=? AND effect_id IS NULL",
                e,c.toString(),p)!=1)throw conflict();return e;
    }
    void requireEffective(Slot h,long actor,long broker,long company){
        if(h.receiver()!=actor||h.newBroker()!=broker||h.company()!=company
                ||!Objects.equals(h.shop(),AuthzRequestScope.requireCurrent().context().orgStoreId()))throw denied();
        requireVisible(h);
    }
    void requireVisible(Slot h){
        if(clock.millis()>=h.deadline())throw new AuthzException(AuthzErrorCode.EXPIRED);
        if(h.effect()==null)throw conflict();
        var m=new Member(Kind.COLLABORATION_BUYER,h.listing(),h.collaboration(),h.effect());
        var receipt=new ListingHrEffectMembership(jdbc).require(h.exact(),h.v(),h.target(),m);
        var q=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.LISTING,h.exact(),h.v(),h.target(),receipt,clock.instant(),id,key);
        var proof=central.check(q);if(proof==null)throw conflict();proof.verify(q,marketing,clock.instant());
        var row=raw(h.listing(),h.collaboration());
        if(row.deadline()!=h.deadline()||row.buyer()!=h.original()||row.buyerBroker()!=h.oldBroker())throw conflict();
        var exact=new Target(new HrHandoffCustomerOriginRpc.CaseSource(h.exact(),h.company(),h.original(),h.receiver(),h.originalRequest()),
                h.shop(),h.v(),h.manifest());
        if(!h.target().equals(exact.binding()))throw conflict();
        var consumed=registered(h.listing(),h.collaboration());
        if(consumed==null){
            if(!h.source().equals(origin.source(exact,h.listing(),h.collaboration())))throw conflict();
        }else{
            var actual=confirmation(h);
            if(actual==null||!consumed.effect().equals(h.effect())||!consumed.fact().equals(commitment(h,actual))
                    ||consumed.buyer()!=h.receiver()||consumed.broker()!=h.newBroker())throw conflict();
        }
        AuthzRequestScope.requireCurrent();
    }
    record Registered(String signing,long buyer,long broker,String effect,String fact){}
    private Registered registered(long listing,UUID collaboration){
        var result=jdbc.query("""
            SELECT u.signing_id,u.actual_buyer,u.actual_broker,u.effect_id,u.confirmation_digest
              FROM listing_hr_collaboration_registration_buyer u
              JOIN listing_signing_collaboration_registration r ON r.collaboration_id=u.collaboration_id AND r.signing_id=u.signing_id
             WHERE u.collaboration_id=? AND u.listing_id=?
            """,(r,n)->new Registered(r.getString(1),r.getLong(2),r.getLong(3),r.getString(4),r.getString(5)),collaboration.toString(),listing);
        if(result.size()>1)throw conflict();
        return result.isEmpty()?null:result.get(0);
    }
    void persistRegistration(Slot h,Confirmation fact,String signing){
        writable();
        if(h==null||fact==null||!fact.equals(confirmation(h))||jdbc.update("""
           INSERT INTO listing_hr_collaboration_registration_buyer(signing_id,collaboration_id,listing_id,actual_buyer,actual_broker,case_ref,version_no,
                  effect_id,confirmation_digest) VALUES(?,?,?,?,?,?,?,?,?)
           """,signing,h.collaboration().toString(),h.listing(),h.receiver(),h.newBroker(),h.exact().toString(),h.v(),h.effect(),commitment(h,fact))!=1)throw conflict();
    }
    boolean bindingExists(long listing,String signing){
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM listing_hr_collaboration_registration_buyer WHERE listing_id=? AND signing_id=?)
            """,Boolean.class,listing,signing));
    }
    static String reviewerScope(String sql){
        // 无额外占位符；原买方和实际新买方均排除，当事人不能因兼任专项角色而独审。
        return sql.replace("c.buyer_user_id=?","? IN (c.buyer_user_id, COALESCE((SELECT actual.actual_buyer FROM "
                +"listing_hr_collaboration_registration_buyer actual WHERE actual.signing_id=interest.signing_id "
                +"AND actual.collaboration_id=c.collaboration_id AND actual.listing_id=c.listing_id),0))");
    }
    static String commitment(Slot s,Confirmation b){
        return digest("listing-hr-collaboration-buyer-registration:v1\n"+s.target()+"\n"+s.effect()+"\n"+s.receiver()+"\n"
              +s.newBroker()+"\n"+b.profile()+"\n"+b.attestation()+"\n"+b.rev()+"\n"+b.request()+"\n"+b.at());
    }
    record Confirmation(long profile,String attestation,long rev,String request,long at){
        boolean matches(ListingSigningIdentityReceipt.Party p){return profile==p.profileId()&&attestation.equals(p.attestationId())&&rev==p.identityRevision();}
    }
    Confirmation confirmation(Slot h){
        var rows=jdbc.query("""
           SELECT profile_id,attestation_id,identity_revision,request_id,confirmed_ms FROM listing_hr_collaboration_buyer_decision
            WHERE collaboration_id=? AND case_ref=? AND version_no=? AND effect_id=? AND actual_actor=? AND actual_broker=?
            """,(r,n)->new Confirmation(r.getLong(1),r.getString(2),r.getLong(3),r.getString(4),r.getLong(5)),
            h.collaboration().toString(),h.exact().toString(),h.v(),h.effect(),h.receiver(),h.newBroker());
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    void record(Slot h,ListingSigningIdentityReceipt.Party fact,String request,long at){
        if(!org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                ||org.springframework.transaction.support.TransactionSynchronizationManager.isCurrentTransactionReadOnly()||at>=h.deadline())throw conflict();
        var signed=AuthzRequestScope.requireOriginalIngress().binding();
        String path="/listings/"+h.listing()+"/signing/collaborations/"+h.collaboration()+"/buyer-confirmation";
        if(!"gateway".equals(signed.callerService())||!"listing-master-service".equals(signed.audience())||!"POST".equals(signed.method())
                ||!path.equals(signed.originalPath())||!path.equals(signed.targetPath())||!signed.query().isEmpty())throw denied();
        if(jdbc.update("""
           INSERT INTO listing_hr_collaboration_buyer_decision(collaboration_id,case_ref,version_no,effect_id,actual_actor,actual_broker,
                 profile_id,attestation_id,identity_revision,request_id,confirmed_ms,scope_digest)
           VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
           """,h.collaboration().toString(),h.exact().toString(),h.v(),h.effect(),h.receiver(),h.newBroker(),fact.profileId(),fact.attestationId(),
            fact.identityRevision(),request,at,AuthzCanonicalHash.signedResponseHash(AuthzRequestScope.requireCurrent()))!=1)throw conflict();
    }
    private static String digest(String s){return HrHandoffCompletionEvidence.digest(s);}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
