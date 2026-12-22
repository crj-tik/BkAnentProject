package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Target;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** 挂牌原店不是签约或补正原店；只并列验证同案新源和仍在办理的实际前件。 */
final class ListingHrExistingWorkOrigins {
    private final JdbcTemplate jdbc;
    ListingHrExistingWorkOrigins(JdbcTemplate jdbc){this.jdbc=jdbc;}
    String unsigned(Target t,long listing,UUID draft){return unsigned(t.source().company(),t.originalStore(),t.source().outgoing(),listing,draft);}
    String unsigned(long company,long originalStore,long outgoing,long listing,UUID draft){
        var rows=jdbc.query("""
           SELECT d.draft_id,d.listing_id,d.listing_version,d.buyer_profile_id,d.seller_profile_id,d.actor_user_id,d.broker_id,d.created_ms,
                  o.receipt_digest,o.ingress_body_hash,o.operation_digest,p.receipt_digest
             FROM listing_signing_draft d JOIN listing_info l ON l.id=d.listing_id AND l.version=d.listing_version
                 AND l.owner_user_id=d.actor_user_id AND l.owner_customer_id=d.seller_profile_id AND l.broker_id=d.broker_id
                 AND l.deleted=0 AND l.status='ON_SALE'
             JOIN listing_signing_draft_day_store_origin o ON o.draft_id=d.draft_id AND o.listing_id=d.listing_id
                 AND o.listing_version=d.listing_version AND o.actor_user_id=d.actor_user_id AND o.broker_id=d.broker_id
                 AND o.command_id=d.request_id AND o.verified_at_epoch>0
             JOIN listing_registration_store_origin p ON p.listing_id=l.id AND p.listing_version=0 AND p.company_id=o.company_id
                 AND p.actor_user_id=d.actor_user_id AND p.broker_id=d.broker_id AND p.store_org_id=o.current_store_org_id
                 AND p.store_business_id=o.current_store_business_id AND p.verified_at_epoch>0
            WHERE d.draft_id=? AND d.listing_id=? AND d.actor_user_id=? AND o.company_id=? AND o.current_store_org_id=?
              AND NOT EXISTS(SELECT 1 FROM listing_signing_registration r WHERE r.draft_id=d.draft_id)
              AND NOT EXISTS(SELECT 1 FROM listing_signing_primary_hold h WHERE h.listing_id=d.listing_id)
            """,(r,n)->{
                var fields=new ArrayList<String>();for(int i=1;i<=12;i++){String v=r.getString(i);if(v==null||i>=9&&!hex(v))throw unknown();fields.add(v);}
                return digest("listing-hr-unsigned:v1\n"+String.join("\n",fields));
            },draft.toString(),listing,outgoing,company,originalStore);return only(rows);
    }
    String returnedSigning(Target t,long listing,UUID signing){return returnedSigning(t.source().company(),t.originalStore(),t.source().outgoing(),listing,signing);}
    String returnedSigning(long company,long originalStore,long outgoing,long listing,UUID signing){
        // 本分支只复用真实 2330 首提与紧接其后的第一次独立退回；双经纪与后续轮次继续待核。
        var rows=jdbc.query("""
           SELECT d.draft_id,d.listing_version,d.buyer_profile_id,d.seller_profile_id,d.actor_user_id,d.broker_id,d.created_ms,
                  r.signed_at_ms,r.declared_price_yuan,r.declared_evidence,r.request_id,r.request_hash,r.buyer_attestation_id,r.buyer_identity_revision,
                  r.seller_attestation_id,r.seller_identity_revision,h.hold_id,r.registered_ms,o.draft_digest,o.declaration_digest,
                  o.party_proof_digest,o.receipt_digest,o.operation_digest,p.receipt_digest,x.event_id,x.actor_user_id,x.request_hash,x.recorded_ms,x.reason
             FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.actor_user_id=r.actor_user_id
             JOIN listing_info l ON l.id=d.listing_id AND l.version=d.listing_version AND l.owner_user_id=d.actor_user_id
                  AND l.owner_customer_id=d.seller_profile_id AND l.broker_id=d.broker_id AND l.deleted=0 AND l.status='ON_SALE'
             JOIN listing_signing_primary_hold h ON h.listing_id=l.id AND h.signing_id=r.signing_id AND h.hold_id=r.initial_hold_id AND h.held_ms=r.registered_ms
             JOIN listing_signing_single_submission_day_store_origin o ON o.signing_id=r.signing_id AND o.draft_id=d.draft_id
                  AND o.listing_id=l.id AND o.listing_version=l.version AND o.hold_id=h.hold_id AND o.company_id=r.registered_company_id
                  AND o.actor_user_id=r.actor_user_id AND o.broker_id=d.broker_id AND o.command_id=r.request_id AND o.verified_at_epoch>0
             JOIN listing_registration_store_origin p ON p.listing_id=l.id AND p.listing_version=0 AND p.verified_at_epoch>0
                  AND p.actor_user_id=r.actor_user_id AND p.broker_id=d.broker_id AND p.company_id=o.company_id
                  AND p.store_org_id=o.current_store_org_id AND p.store_business_id=o.current_store_business_id
             JOIN listing_signing_revision x ON x.signing_id=r.signing_id AND x.revision_after=2 AND x.listing_id=l.id AND x.hold_id=h.hold_id
                  AND x.action='RETURN' AND x.actor_user_id<>r.actor_user_id AND x.recorded_ms>=r.registered_ms
            WHERE r.signing_id=? AND d.listing_id=? AND r.actor_user_id=? AND r.registered_company_id=? AND o.current_store_org_id=?
              AND r.status='CORRECTION_REQUIRED' AND r.registration_revision=2 AND x.signed_at_ms IS NULL
              AND NOT EXISTS(SELECT 1 FROM listing_signing_collaboration_registration c WHERE c.signing_id=r.signing_id)
              AND NOT EXISTS(SELECT 1 FROM listing_signing_revision u WHERE u.signing_id=r.signing_id AND u.revision_after<>2)
              AND NOT EXISTS(SELECT 1 FROM listing_signing_cancellation c WHERE c.signing_id=r.signing_id)
              AND NOT EXISTS(SELECT 1 FROM listing_signing_approval c WHERE c.signing_id=r.signing_id)
              AND NOT EXISTS(SELECT 1 FROM listing_transfer_submission c WHERE c.signing_id=r.signing_id)
            """,(r,n)->{
            String draft=digest("single-signing-draft:v1\n"+r.getString(1)+":"+listing+":"+r.getLong(2)+":"+r.getLong(3)+":"+r.getLong(4)+":"+r.getLong(5)+":"+r.getLong(7));
            String party=digest("single-signing-party-proof:v1\n"+r.getString(13)+":"+r.getLong(14)+":"+r.getLong(3)+"\n"+r.getString(15)+":"+r.getLong(16)+":"+r.getLong(4));
            var original=ListingSigningRegistrationService.declarationFor(new ListingSigningRegistrationService.Submission(
                r.getString(11),true,Instant.ofEpochMilli(r.getLong(8)),r.getBigDecimal(9),r.getString(10)),"listing-signing:v1",r.getString(1)).hash();
            var returned=ListingSigningRevisionJournal.hash("RETURN",listing,signing,UUID.fromString(r.getString(17)),1,null,r.getString(29));
            if(!Arrays.equals(original,r.getBytes(12))||!Arrays.equals(returned,r.getBytes(27))||!draft.equals(r.getString(19))
                ||!HexFormat.of().formatHex(original).equals(r.getString(20))||!party.equals(r.getString(21))
                ||!hex(r.getString(22))||!hex(r.getString(23))||!hex(r.getString(24)))throw unknown();
            return digest("listing-hr-returned-signing:v1\n"+signing+"\n"+r.getString(17)+"\n"+r.getLong(18)+"\n"+draft+"\n"+party
                +"\n"+r.getString(20)+"\n"+r.getString(22)+"\n"+r.getString(23)+"\n"+r.getString(24)+"\n"+r.getString(25)+"\n"
                +r.getLong(26)+"\n"+r.getLong(28)+"\n"+HexFormat.of().formatHex(returned));
        },signing.toString(),listing,outgoing,company,originalStore);return only(rows);
    }
    String pendingTransfer(Target t,long listing,UUID signing){
        var a=t.source();
        // 最新待核首次材料不是批准签约本身；不能拿退回、完成、终止或新一轮补正当前件。
        var rows=jdbc.query("""
           SELECT s.submission_id,s.approval_id,s.hold_id,s.signing_revision,s.evidence_revision,s.content_digest,s.request_hash,s.submitted_ms,
                  p.receipt_digest,o.material_digest,o.operation_digest,o.receipt_digest,o.ingress_body_hash,a.actor_user_id,a.approved_ms,
                  s.reported_transfer_ms,s.evidence_note,s.revision_reason
             FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.actor_user_id=r.actor_user_id
             JOIN listing_info l ON l.id=d.listing_id AND l.owner_user_id=r.actor_user_id AND l.owner_customer_id=d.seller_profile_id
                  AND l.broker_id=d.broker_id AND l.deleted=0 AND l.status='ON_SALE'
             JOIN listing_registration_store_origin p ON p.listing_id=l.id AND p.company_id=r.registered_company_id
                  AND p.actor_user_id=r.actor_user_id AND p.broker_id=d.broker_id AND p.listing_version=0 AND p.verified_at_epoch>0
             JOIN listing_signing_primary_hold h ON h.listing_id=l.id AND h.signing_id=r.signing_id AND h.hold_id=r.initial_hold_id
             JOIN listing_signing_approval a ON a.listing_id=l.id AND a.signing_id=r.signing_id AND a.hold_id=h.hold_id AND a.revision_after=r.registration_revision
             JOIN listing_transfer_submission s ON s.listing_id=l.id AND s.signing_id=r.signing_id AND s.signing_revision=r.registration_revision
                  AND s.approval_id=a.approval_id AND s.hold_id=h.hold_id AND s.actor_user_id=r.actor_user_id AND s.broker_id=d.broker_id
                  AND s.evidence_revision=1 AND s.submitted_ms>=a.approved_ms
             JOIN listing_transfer_first_day_store_origin o ON o.submission_id=s.submission_id AND o.listing_id=s.listing_id AND o.signing_id=s.signing_id
                  AND o.approval_id=s.approval_id AND o.hold_id=s.hold_id AND o.signing_revision=s.signing_revision AND o.evidence_revision=s.evidence_revision
                  AND o.actor_user_id=s.actor_user_id AND o.broker_id=s.broker_id AND o.command_id=s.request_id AND o.company_id=p.company_id
                  AND o.current_store_org_id=p.store_org_id AND o.current_store_business_id=p.store_business_id AND o.verified_at_epoch>0
            WHERE r.signing_id=? AND d.listing_id=? AND r.actor_user_id=? AND r.registered_company_id=? AND p.store_org_id=? AND r.status='APPROVED'
              AND a.actor_user_id<>r.actor_user_id
              AND NOT EXISTS(SELECT 1 FROM listing_transfer_submission x WHERE x.signing_id=r.signing_id AND x.evidence_revision>s.evidence_revision)
              AND NOT EXISTS(SELECT 1 FROM listing_transfer_return x WHERE x.submission_id=s.submission_id)
              AND NOT EXISTS(SELECT 1 FROM listing_transfer_completion x WHERE x.signing_id=r.signing_id)
              AND NOT EXISTS(SELECT 1 FROM listing_transfer_termination x WHERE x.signing_id=r.signing_id)
            """,(r,n)->{
            var content=r.getBytes(6);var command=r.getBytes(7);
            if(content==null||content.length!=32||command==null||command.length!=32||!HexFormat.of().formatHex(content).equals(r.getString(10)))throw unknown();
            String material=digest(String.join("\n","listing-transfer-material:v1",Long.toString(listing),signing.toString(),r.getString(2),
                    r.getString(3),r.getString(4),r.getString(16),utf8(r.getString(17)),utf8(r.getString(18))));
            if(!material.equals(r.getString(10))||!digest("listing-transfer-submit:v1\n0\n"+material).equals(HexFormat.of().formatHex(command)))throw unknown();
            var fields=new ArrayList<String>();fields.add(signing.toString());
            for(int i=1;i<=15;i++) {
                String v=i==6?HexFormat.of().formatHex(content):i==7?HexFormat.of().formatHex(command):r.getString(i);
                if(v==null||(i>=9&&i<=13&&!hex(v)))throw unknown();fields.add(v);
            }
            return digest("listing-hr-pending-transfer:v1\n"+String.join("\n",fields));
        },signing.toString(),listing,a.outgoing(),a.company(),t.originalStore());return only(rows);
    }
    private static String only(List<String> rows){if(rows.size()>1)throw unknown();return rows.isEmpty()?null:rows.get(0);}
    private static boolean hex(String s){return s!=null&&s.matches("[a-f0-9]{64}");}
    private static String utf8(String s){if(s==null)throw unknown();return AuthzCanonicalHash.bodyHash(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));}
    private static String digest(String s){return HrHandoffCompletionEvidence.digest(s);}
    private static AuthzException unknown(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
