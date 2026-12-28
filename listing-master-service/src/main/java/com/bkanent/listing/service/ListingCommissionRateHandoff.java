package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.Clock;
import java.security.PrivateKey;
import java.util.*;
import static com.bkanent.listing.service.ListingHrEffectMembership.*;

/** 仅复用原未提交草稿或双经纪买侧已生效中央交接事实，不创建另外一套交接。 */
final class ListingCommissionRateHandoff {
    private final JdbcTemplate jdbc;private final HrHandoffEffectiveVisibilityRpc central;private final Pin market;
    private final String keyId;private final PrivateKey key;private final Clock clock;
    ListingCommissionRateHandoff(JdbcTemplate jdbc,HrHandoffEffectiveVisibilityRpc central,Pin market,String keyId,PrivateKey key,Clock clock){
        this.jdbc=jdbc;this.central=central;this.market=market;this.keyId=keyId;this.key=key;this.clock=clock;
    }
    record Edge(UUID ref,long version,String target,long company,long shop,long original,long originalBroker,
                long actor,long broker,String source,String effect,String originalRequest,String manifest){}
    record Prepared(Edge edge,HrHandoffEffectiveVisibilityRpc.Query query,HrHandoffEffectiveVisibilityRpc.Proof proof){}
    private Edge edge(long listing,String kind,String id){
        var rows="DRAFT".equals(kind)?jdbc.query("""
            SELECT case_ref,version_no,target_digest,company_id,original_store,original_actor,original_broker,next_actor,next_broker,source_digest,effect_id
              FROM listing_hr_unsigned_signing_handler WHERE listing_id=? AND draft_id=?
            """,(r,n)->new Edge(UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),r.getLong(4),r.getLong(5),r.getLong(6),r.getLong(7),r.getLong(8),r.getLong(9),r.getString(10),r.getString(11),null,null),listing,id):
            jdbc.query("""
            SELECT case_ref,version_no,target_digest,company_id,original_store,original_actor,original_broker,next_actor,next_broker,source_digest,effect_id,
             original_request_digest,manifest_digest FROM listing_hr_collaboration_buyer_handler WHERE listing_id=? AND collaboration_id=?
            """,(r,n)->new Edge(UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),r.getLong(4),r.getLong(5),r.getLong(6),r.getLong(7),r.getLong(8),r.getLong(9),r.getString(10),r.getString(11),r.getString(12),r.getString(13)),listing,id);
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    private String verifyOrigin(long listing,String kind,String id,long company,long actor,long broker,Edge edge,String consumedSigning){
        if(edge==null||edge.company!=company||edge.original!=actor||edge.originalBroker!=broker||edge.actor<=0||edge.broker<=0||edge.effect==null)
            throw conflict();
        var ref=UUID.fromString(id);String origin;
        if(consumedSigning!=null){
            // 已实际登记只读取精确被消费的原接手关系，不借过期邀请或当前新客户事实。
            if("DRAFT".equals(kind)){
                var nativeProof=new ListingHrUnsignedSigning(jdbc,central,market,keyId,key,clock);
                var b=nativeProof.registered(listing,consumedSigning);
                if(b==null||!b.draft().equals(ref)||b.original()!=edge.original||b.originalBroker()!=edge.originalBroker
                    ||b.receiver()!=edge.actor||b.receiverBroker()!=edge.broker||b.company()!=company||b.store()!=edge.shop)throw conflict();
            }else{
                var nativeProof=new ListingHrCollaborationBuyer(jdbc,new ListingHrCollaborationOrigin(jdbc,company,clock),central,market,keyId,key,clock);
                var slot=nativeProof.exact(listing,ref,false);var decision=slot==null?null:nativeProof.confirmation(slot);
                if(decision==null||slot.receiver()!=edge.actor||slot.newBroker()!=edge.broker||!slot.effect().equals(edge.effect))throw conflict();
                var exact=jdbc.queryForList("""
                    SELECT b.confirmation_digest FROM listing_hr_collaboration_registration_buyer b
                      JOIN listing_signing_collaboration_registration c ON c.collaboration_id=b.collaboration_id AND c.signing_id=b.signing_id
                      JOIN listing_signing_registration r ON r.signing_id=b.signing_id AND r.registered_company_id=?
                     WHERE b.signing_id=? AND b.listing_id=? AND b.collaboration_id=? AND b.case_ref=? AND b.version_no=?
                      AND b.actual_buyer=? AND b.actual_broker=? AND b.effect_id=?
                    """,String.class,company,consumedSigning,listing,id,edge.ref.toString(),edge.version,edge.actor,edge.broker,edge.effect);
                if(!exact.equals(List.of(ListingHrCollaborationBuyer.commitment(slot,decision))))throw conflict();
            }
            return new ListingHrEffectMembership(jdbc).require(edge.ref,edge.version,edge.target,
                new Member("DRAFT".equals(kind)?Kind.UNSIGNED_SIGNING:Kind.COLLABORATION_BUYER,listing,ref,edge.effect));
        }
        if("DRAFT".equals(kind))origin=new ListingHrExistingWorkOrigins(jdbc).unsigned(company,edge.shop,edge.original,listing,ref);
        else{
            var target=new Target(new HrHandoffCustomerOriginRpc.CaseSource(edge.ref,edge.company,edge.original,edge.actor,edge.originalRequest),edge.shop,edge.version,edge.manifest);
            if(!target.binding().equals(edge.target))throw conflict();
            origin=new ListingHrCollaborationOrigin(jdbc,company,clock).source(target,listing,ref);
        }
        if(!Objects.equals(edge.source,origin))throw conflict();
        return new ListingHrEffectMembership(jdbc).require(edge.ref,edge.version,edge.target,
            new Member("DRAFT".equals(kind)?Kind.UNSIGNED_SIGNING:Kind.COLLABORATION_BUYER,listing,ref,edge.effect));
    }
    Prepared prepare(long listing,String kind,String id,long company,long actor,long broker,String consumedSigning){
        var edge=edge(listing,kind,id);if(edge==null)return null;
        String aggregate=verifyOrigin(listing,kind,id,company,actor,broker,edge,consumedSigning);
        var query=HrHandoffEffectiveVisibilityRpc.Query.sign(Domain.LISTING,edge.ref,edge.version,edge.target,aggregate,clock.instant(),keyId,key);
        var proof=central.check(query);if(proof==null)throw conflict();proof.verify(query,market,clock.instant());return new Prepared(edge,query,proof);
    }
    void check(long listing,String kind,String id,long company,long actor,long broker,Prepared prepared,String consumedSigning){
        var edge=edge(listing,kind,id);
        if(prepared==null){if(edge!=null)throw conflict();return;}
        if(!prepared.edge.equals(edge))throw conflict();
        verifyOrigin(listing,kind,id,company,actor,broker,edge,consumedSigning);prepared.proof.verify(prepared.query,market,clock.instant());
    }
}
