package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.HrHandoffCompletionEvidence;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.bkanent.listing.service.ListingHrEffectMembership.hash;

/** 已正式登记的原双经纪待审，限原卖方办理责任。对方始终是原买方，不取得对方的权利。 */
final class ListingHrRegisteredDualPending {
    record Dual(UUID collaboration,String draft,long buyer,long buyerBroker) { }
    private final JdbcTemplate jdbc;
    ListingHrRegisteredDualPending(JdbcTemplate jdbc){this.jdbc=Objects.requireNonNull(jdbc);}

    ListingHrPendingSigning.Origin read(long company,long store,long seller,long listing,UUID signing){
        var rows=jdbc.query("""
            SELECT d.draft_id,l.version AS listing_version,r.registered_ms,r.signed_at_ms,r.declared_price_yuan,r.declared_evidence,
                   r.request_id,r.request_hash,h.hold_id,c.collaboration_id,c.created_ms,c.expires_ms,
                   c.buyer_user_id,c.buyer_broker_id,c.seller_broker_id,
                   o.invitation_digest,o.declaration_digest,o.party_proof_digest,o.operation_digest,o.ingress_body_hash,o.receipt_digest,
                   o.business_date,o.current_membership_id,o.current_store_org_id,o.current_store_business_id,o.current_mapping_version,
                   o.attributed_membership_id,o.attributed_store_org_id,o.attributed_store_business_id,o.attributed_mapping_version,o.verified_at_epoch,
                   p.current_membership_id AS listing_member,p.current_mapping_version AS listing_mapping,p.receipt_digest AS listing_receipt,ls.authority_digest AS listing_ingress,
                   bc.buyer_profile_id AS buyer_profile,bc.buyer_attestation_id AS buyer_attestation,bc.buyer_identity_revision AS buyer_revision,
                   bc.request_id AS buyer_key,bc.confirmed_ms AS buyer_ms,
                   bs.original_store AS buyer_store,bs.party_digest AS buyer_party,bs.ingress_digest AS buyer_ingress,
                   bs.authority_digest AS buyer_authority,bs.pair_digest AS buyer_pair,
                   sc.seller_profile_id AS seller_profile,sc.seller_attestation_id AS seller_attestation,sc.seller_identity_revision AS seller_revision,
                   sc.request_id AS seller_key,sc.confirmed_ms AS seller_ms,
                   ss.original_store AS seller_store,ss.party_digest AS seller_party,ss.ingress_digest AS seller_ingress,
                   ss.authority_digest AS seller_authority,ss.pair_digest AS seller_pair
              FROM listing_signing_registration r
              JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.actor_user_id=r.actor_user_id
              JOIN listing_info l ON l.id=d.listing_id AND l.version=d.listing_version AND l.deleted=0 AND l.status='ON_SALE'
                 AND l.owner_user_id=d.actor_user_id AND l.broker_id=d.broker_id AND l.owner_customer_id=d.seller_profile_id
              JOIN listing_signing_primary_hold h ON h.signing_id=r.signing_id AND h.hold_id=r.initial_hold_id
                 AND h.listing_id=l.id AND h.held_ms=r.registered_ms
              JOIN listing_signing_collaboration_registration cr ON cr.signing_id=r.signing_id AND cr.collaboration_version=1
              JOIN listing_signing_collaboration c ON c.collaboration_id=cr.collaboration_id AND c.listing_id=l.id AND c.listing_version=l.version
                 AND c.company_id=r.registered_company_id AND c.seller_user_id=d.actor_user_id AND c.seller_broker_id=d.broker_id
                 AND c.seller_profile_id=d.seller_profile_id AND c.buyer_user_id<>c.seller_user_id AND c.buyer_broker_id<>c.seller_broker_id
              JOIN listing_signing_collab_registration_day_store_origin o ON o.signing_id=r.signing_id AND o.draft_id=d.draft_id
                 AND o.hold_id=h.hold_id AND o.collaboration_id=c.collaboration_id AND o.collaboration_version=cr.collaboration_version
                 AND o.listing_id=l.id AND o.listing_version=l.version AND o.actor_user_id=d.actor_user_id AND o.broker_id=d.broker_id
                 AND o.company_id=c.company_id AND o.command_id=r.request_id AND o.verified_at_epoch>0
              JOIN listing_registration_day_store_origin p ON p.listing_id=l.id AND p.listing_version=0 AND p.company_id=c.company_id
                 AND p.actor_user_id=d.actor_user_id AND p.broker_id=d.broker_id AND p.current_store_org_id=o.current_store_org_id
                 AND p.current_store_business_id=o.current_store_business_id AND p.current_membership_id>0
                 AND p.current_mapping_version>0 AND p.verified_at_epoch>0
              JOIN listing_hr_scope_admission ls ON ls.kind='LISTING' AND CAST(ls.entry_id AS BINARY)=CAST(CAST(l.id AS CHAR) AS BINARY)
                 AND ls.actor_id=c.seller_user_id AND ls.company_id=c.company_id AND ls.original_store=p.current_store_org_id
              JOIN listing_signing_buyer_confirmation bc ON bc.collaboration_id=c.collaboration_id AND bc.collaboration_version=1
                 AND bc.buyer_user_id=c.buyer_user_id AND bc.buyer_profile_id=d.buyer_profile_id
                 AND bc.buyer_attestation_id=r.buyer_attestation_id AND bc.buyer_identity_revision=r.buyer_identity_revision
              JOIN listing_signing_seller_confirmation sc ON sc.collaboration_id=c.collaboration_id AND sc.collaboration_version=1
                 AND sc.seller_user_id=c.seller_user_id AND sc.seller_profile_id=d.seller_profile_id
                 AND sc.seller_attestation_id=r.seller_attestation_id AND sc.seller_identity_revision=r.seller_identity_revision
              JOIN listing_hr_collaboration_side bs ON bs.collaboration_id=c.collaboration_id AND bs.collaboration_version=1 AND bs.side_name='buyer'
                 AND bs.actor_user_id=c.buyer_user_id AND bs.broker_id=c.buyer_broker_id AND bs.company_id=c.company_id
                 AND bs.confirmed_ms=bc.confirmed_ms AND bs.command_key=bc.request_id AND bs.original_store>0
              JOIN listing_hr_collaboration_side ss ON ss.collaboration_id=c.collaboration_id AND ss.collaboration_version=1 AND ss.side_name='seller'
                 AND ss.actor_user_id=c.seller_user_id AND ss.broker_id=c.seller_broker_id AND ss.company_id=c.company_id
                 AND ss.confirmed_ms=sc.confirmed_ms AND ss.command_key=sc.request_id AND ss.original_store=p.current_store_org_id
              WHERE r.signing_id=? AND l.id=? AND r.actor_user_id=? AND r.registered_company_id=? AND p.current_store_org_id=?
                 AND r.registration_revision=1 AND r.status='PENDING_REVIEW' AND c.created_ms>0
                 AND r.signed_at_ms>=0 AND r.signed_at_ms<=r.registered_ms
                 AND bc.confirmed_ms>=c.created_ms AND sc.confirmed_ms>=c.created_ms
                 AND bc.confirmed_ms<=r.registered_ms AND sc.confirmed_ms<=r.registered_ms AND r.registered_ms<c.expires_ms
                 AND d.created_ms>=c.created_ms AND d.created_ms<=r.registered_ms
                 AND NOT EXISTS(SELECT 1 FROM listing_hr_collaboration_registration_buyer u WHERE u.collaboration_id=c.collaboration_id OR u.signing_id=r.signing_id)
                 AND NOT EXISTS(SELECT 1 FROM listing_signing_revision x WHERE x.signing_id=r.signing_id)
                 AND NOT EXISTS(SELECT 1 FROM listing_signing_cancellation x WHERE x.signing_id=r.signing_id)
                 AND NOT EXISTS(SELECT 1 FROM listing_signing_approval x WHERE x.signing_id=r.signing_id)
                 AND NOT EXISTS(SELECT 1 FROM listing_transfer_submission x WHERE x.signing_id=r.signing_id)
              LIMIT 2
              """,(r,n)->witness(r,company,store,seller,listing,signing),signing.toString(),listing,seller,company,store);
        return rows.size()==1?rows.get(0).orElse(null):null;
    }

    private static Optional<ListingHrPendingSigning.Origin> witness(ResultSet r,long company,long store,long seller,long listing,UUID signing)throws SQLException{
        try {
            var c=uuid(r.getString("collaboration_id"));
            var draft=uuid(r.getString("draft_id"));
            var hold=uuid(r.getString("hold_id"));
            if(c==null||draft==null||hold==null)return Optional.empty();
            var b=side(r,"buyer");var s=side(r,"seller");
            long buyer=r.getLong("buyer_user_id"),bb=r.getLong("buyer_broker_id"),sb=r.getLong("seller_broker_id");
            long v=r.getLong("listing_version"),registered=r.getLong("registered_ms"),created=r.getLong("created_ms"),end=r.getLong("expires_ms");
            if(b==null||s==null||b.profile()==s.profile()||s.store()!=store||buyer<=0||bb<=0||sb<=0)return Optional.empty();
            var invite=digest("dual-registration-invitation:v1\n"+c+":"+listing+":"+v+":"+seller+":"+buyer+":"+sb+":"+bb+":"+company+":"+created+":"+end);
            var pair=digest("dual-registration-party-confirmations:v1\n"+s.confirmation()+"\n"+b.confirmation());
            byte[] declaration=ListingSigningRegistrationService.declarationFor(new ListingSigningRegistrationService.Submission(r.getString("request_id"),
                    true,Instant.ofEpochMilli(r.getLong("signed_at_ms")),r.getBigDecimal("declared_price_yuan"),r.getString("declared_evidence")),
                    "listing-signing-collaboration:v1",c+"\n1").hash();
            var actual=HexFormat.of().formatHex(declaration);
            if(!Arrays.equals(declaration,r.getBytes("request_hash"))||!actual.equals(r.getString("declaration_digest"))
                    ||!invite.equals(r.getString("invitation_digest"))||!pair.equals(r.getString("party_proof_digest")))return Optional.empty();
            var frame=new ArrayList<String>(List.of("listing-hr-dual-pending-seller:v1",signing.toString(),draft.toString(),hold.toString(),
                    Long.toString(registered),invite,pair,actual,b.witness(),s.witness()));
            var day=r.getObject("business_date",java.time.LocalDate.class);
            if(day==null)return Optional.empty();frame.add(day.toString());
            for(var f:List.of("current_membership_id","current_store_org_id","current_store_business_id","current_mapping_version",
                  "attributed_membership_id","attributed_store_org_id","attributed_store_business_id","attributed_mapping_version",
                  "verified_at_epoch","listing_member","listing_mapping")){
                long fact=r.getLong(f);if(fact<=0)return Optional.empty();frame.add(Long.toString(fact));
            }
            for(var f:List.of("operation_digest","ingress_body_hash","receipt_digest","listing_receipt","listing_ingress")){
                var digest=r.getString(f);if(!hash(digest))return Optional.empty();frame.add(digest);
            }
            return Optional.of(new ListingHrPendingSigning.Origin(listing,signing,seller,sb,v,digest(String.join("\n",frame)),
                    new Dual(c,draft.toString(),buyer,bb)));
        }catch(IllegalArgumentException|AuthzException bad){return Optional.empty();}
    }

    private record Side(long profile,long store,String confirmation,String witness) { }
    private static Side side(ResultSet r,String prefix)throws SQLException{
        long p=r.getLong(prefix+"_profile"),at=r.getLong(prefix+"_ms"),store=r.getLong(prefix+"_store");
        Long rev=r.getObject(prefix+"_revision",Long.class);
        var id=uuid(r.getString(prefix+"_attestation"));var key=r.getString(prefix+"_key");
        if(p<=0||at<=0||store<=0||rev==null||rev<0||id==null||key==null||!key.matches("[A-Za-z0-9._:-]{1,96}"))return null;
        var party=digest("listing-hr-side-identity:v1\n"+p+"\n"+id+"\n"+rev);
        if(!party.equals(r.getString(prefix+"_party")))return null;
        var atoms=new ArrayList<String>(List.of(party,Long.toString(store)));
        for(var k:List.of("ingress","authority","pair")){
            var dig=r.getString(prefix+"_"+k);if(!hash(dig))return null;atoms.add(dig);
        }
        return new Side(p,store,digest(p+":"+id+":"+rev+":"+key+":"+at),digest(String.join("\n",atoms)));
    }
    private static UUID uuid(String s){if(s==null)return null;var id=UUID.fromString(s);return id.toString().equals(s)?id:null;}
    private static String digest(String s){return HrHandoffCompletionEvidence.digest(s);}
}
