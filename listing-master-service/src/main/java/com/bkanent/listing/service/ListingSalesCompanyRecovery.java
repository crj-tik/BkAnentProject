package com.bkanent.listing.service;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.sales.SalesBusinessEvent;
import com.bkanent.common.sales.SalesReportFacts;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

@Service
public final class ListingSalesCompanyRecovery {
    private final JdbcTemplate jdbc;private final TransactionTemplate tx;private final ListingSalesEventOutbox events;
    public ListingSalesCompanyRecovery(JdbcTemplate jdbc,PlatformTransactionManager manager,ListingSalesEventOutbox events){
        this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.events=events;
    }
    private record Candidate(String signing,long listing){}
    private record Original(String signing,String draft,String hold,long listing,long version,long buyer,long seller,long draftActor,long broker,
                            long created,long actor,String command,String declaration,String buyerAttestation,long buyerRevision,
                            String sellerAttestation,long sellerRevision,long registered,Long company){}
    private record Proof(long company,String kind,String sourceDigest){}
    /** 仅清理一次迁移登记的待办；不是周期扫描经营业务。 */
    @Scheduled(fixedDelayString="${listing.sales-events.recovery-delay-ms:2000}")
    public void recoverPending(){
        var pending=jdbc.query("SELECT signing_id,listing_id FROM listing_sales_company_recovery WHERE state='PENDING' AND next_attempt_ms<=? ORDER BY next_attempt_ms,created_ms,signing_id LIMIT 20",
                (r,n)->new Candidate(r.getString(1),r.getLong(2)),System.currentTimeMillis());
        for(var candidate:pending){
            // 一个坏来源或临时数据库失败不能阻塞本轮其他待办；数据库异常回滚该条，下轮继续重试。
            try{tx.executeWithoutResult(st->recover(candidate,st));}
            catch(RuntimeException failure){ defer(candidate); }
        }
    }
    private void recover(Candidate c,org.springframework.transaction.TransactionStatus status){
        // 与真实签约/过户/作废同一原房锁，再锁本迁移待办；不触碰其他房源或已确认历史。
        var lock=jdbc.queryForList("SELECT id FROM listing_info WHERE id=? FOR UPDATE",Long.class,c.listing());
        var state=jdbc.queryForMap("SELECT state,next_attempt_ms,candidate_source_kind,candidate_company_id,candidate_receipt_digest,candidate_proof_hash FROM listing_sales_company_recovery WHERE signing_id=? FOR UPDATE",c.signing());
        if(!"PENDING".equals(value(state,"state"))||number(state,"next_attempt_ms")>System.currentTimeMillis())return;
        if(lock.size()!=1){blocked(c,"ORIGINAL_LISTING_MISSING");return;}
        var originals=jdbc.query("""
            SELECT r.signing_id,r.draft_id,r.initial_hold_id,d.listing_id,d.listing_version,d.buyer_profile_id,d.seller_profile_id,
                   d.actor_user_id,d.broker_id,d.created_ms,r.actor_user_id,r.request_id,r.request_hash,r.buyer_attestation_id,
                   r.buyer_identity_revision,r.seller_attestation_id,r.seller_identity_revision,r.registered_ms,r.registered_company_id
            FROM listing_signing_registration r JOIN listing_signing_draft d ON d.draft_id=r.draft_id
            WHERE r.signing_id=? AND d.listing_id=? FOR UPDATE
            """,(r,n)->new Original(r.getString(1),r.getString(2),r.getString(3),r.getLong(4),r.getLong(5),r.getLong(6),r.getLong(7),
                r.getLong(8),r.getLong(9),r.getLong(10),r.getLong(11),r.getString(12),r.getBytes(13)==null?"":HexFormat.of().formatHex(r.getBytes(13)),
                r.getString(14),r.getLong(15),r.getString(16),r.getLong(17),r.getLong(18),r.getObject(19,Long.class)),c.signing(),c.listing());
        if(originals.size()!=1){blocked(c,"ORIGINAL_SIGNING_MISSING");return;}
        var o=originals.get(0);if(o.company()!=null){blocked(c,"COMPANY_ALREADY_PRESENT");return;}
        var single=jdbc.queryForList("SELECT * FROM listing_signing_single_submission_day_store_origin WHERE signing_id=?",c.signing());
        var dual=jdbc.queryForList("SELECT * FROM listing_signing_collab_registration_day_store_origin WHERE signing_id=?",c.signing());
        if(single.size()+dual.size()!=1){blocked(c,"ORIGINAL_PROOF_CONFLICT");return;}
        var originalProof=single.isEmpty()?dual.get(0):single.get(0);
        String sourceKind=single.isEmpty()?"DUAL":"SINGLE";
        Proof proof;
        try{
            if(!sourceKind.equals(value(state,"candidate_source_kind"))||number(state,"candidate_company_id")!=number(originalProof,"company_id")
                ||!Objects.equals(value(state,"candidate_receipt_digest"),value(originalProof,"receipt_digest"))
                ||!Objects.equals(value(state,"candidate_proof_hash"),candidateFingerprint(originalProof,sourceKind))){
                blocked(c,"ORIGINAL_PROOF_CHANGED");return;
            }
            proof=single.isEmpty()?verifyDual(o,originalProof):verifySingle(o,originalProof);
        }
        catch(IllegalArgumentException|NullPointerException malformed){blocked(c,"ORIGINAL_PROOF_UNVERIFIED");return;}
        if(proof==null||!consistentCompany(o,proof.company())){blocked(c,"ORIGINAL_PROOF_UNVERIFIED");return;}
        long now=System.currentTimeMillis();
        Object savepoint=status.createSavepoint();
        try{
            if(jdbc.update("UPDATE listing_signing_registration SET registered_company_id=? WHERE signing_id=? AND registered_company_id IS NULL",proof.company(),c.signing())!=1)
                throw new IllegalStateException("原公司恢复竞态");
            events.append(SalesBusinessEvent.Kind.SOURCE_RECOVERED,c.signing(),c.signing(),now);
            var eventId=SalesBusinessEvent.deterministicId(SalesBusinessEvent.Kind.SOURCE_RECOVERED,c.signing());
            String outbound=jdbc.queryForObject("SELECT state FROM listing_sales_event_outbox WHERE event_id=?",String.class,eventId);
            if(!"PENDING".equals(outbound)){
                status.rollbackToSavepoint(savepoint);blocked(c,"ORIGINAL_PERIOD_UNKNOWN");return;
            }
        }catch(com.bkanent.common.rag.RagException inconsistent){
            status.rollbackToSavepoint(savepoint);blocked(c,"ORIGINAL_PERIOD_OR_FACT_UNKNOWN");return;
        }catch(com.bkanent.common.authz.AuthzException conflict){
            if(conflict.code()!=com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT)throw conflict;
            status.rollbackToSavepoint(savepoint);blocked(c,"ORIGINAL_PERIOD_OR_FACT_UNKNOWN");return;
        }catch(IllegalArgumentException malformed){
            status.rollbackToSavepoint(savepoint);blocked(c,"ORIGINAL_PERIOD_OR_FACT_UNKNOWN");return;
        }
        status.releaseSavepoint(savepoint);
        jdbc.update("""
            UPDATE listing_sales_company_recovery SET state='RECOVERED',recovered_company_id=?,source_kind=?,source_digest=?,recovered_ms=?
            WHERE signing_id=? AND state='PENDING'
            """,proof.company(),proof.kind(),proof.sourceDigest(),now,c.signing());
    }
    private boolean consistentCompany(Original o,long company){
        // 已存在任何独立冻结事实必须与原日票一致，不因恢复而改费率、金额或原侧。
        return !Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM listing_commission_terms WHERE signing_id=? AND company_id<>?)
             OR EXISTS(SELECT 1 FROM listing_commission_side WHERE signing_id=? AND company_id<>?)
            """,Boolean.class,o.signing(),company,o.signing(),company));
    }
    private Proof verifySingle(Original o,Map<String,Object> m){
        if(!common(o,m)||number(m,"broker_id")!=o.broker()||o.actor()!=o.draftActor()
            ||Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM listing_signing_collaboration_registration WHERE signing_id=?)",Boolean.class,o.signing())))return null;
        String draft=hash("single-signing-draft:v1\n"+o.draft()+":"+o.listing()+":"+o.version()+":"+o.buyer()+":"+o.seller()+":"+o.draftActor()+":"+o.created());
        String parties=hash("single-signing-party-proof:v1\n"+o.buyerAttestation()+":"+o.buyerRevision()+":"+o.buyer()+"\n"
            +o.sellerAttestation()+":"+o.sellerRevision()+":"+o.seller());
        if(!draft.equals(value(m,"draft_digest"))||!parties.equals(value(m,"party_proof_digest")))return null;
        return proven(m,"SINGLE");
    }
    private Proof verifyDual(Original o,Map<String,Object> m){
        if(!common(o,m)||number(m,"broker_id")!=o.broker()||o.actor()!=o.draftActor()||number(m,"collaboration_version")!=1)return null;
        var links=jdbc.queryForList("""
            SELECT c.*,b.buyer_user_id confirmed_buyer,b.buyer_profile_id,b.buyer_attestation_id,b.buyer_identity_revision,b.request_id buyer_request,b.confirmed_ms buyer_confirmed,
                         s.seller_user_id confirmed_seller,s.seller_profile_id confirmed_seller_profile,s.seller_attestation_id,s.seller_identity_revision,s.request_id seller_request,s.confirmed_ms seller_confirmed
            FROM listing_signing_collaboration_registration x JOIN listing_signing_collaboration c ON c.collaboration_id=x.collaboration_id
            JOIN listing_signing_buyer_confirmation b ON b.collaboration_id=x.collaboration_id AND b.collaboration_version=x.collaboration_version
            JOIN listing_signing_seller_confirmation s ON s.collaboration_id=x.collaboration_id AND s.collaboration_version=x.collaboration_version
            WHERE x.signing_id=? AND x.collaboration_version=1 AND c.collaboration_id=?
            """,o.signing(),value(m,"collaboration_id"));
        if(links.size()!=1)return null;
        var c=links.get(0);long company=number(m,"company_id");
        if(number(c,"company_id")!=company||number(c,"listing_id")!=o.listing()||number(c,"listing_version")!=o.version()
            ||number(c,"seller_user_id")!=o.actor()||number(c,"seller_broker_id")!=o.broker()||number(c,"seller_profile_id")!=o.seller()
            ||number(c,"confirmed_seller")!=o.actor()||number(c,"confirmed_seller_profile")!=o.seller()||number(c,"confirmed_buyer")!=number(c,"buyer_user_id")
            ||number(c,"buyer_profile_id")!=o.buyer()||!Objects.equals(value(c,"seller_attestation_id"),o.sellerAttestation())||
            !Objects.equals(value(c,"buyer_attestation_id"),o.buyerAttestation())||number(c,"seller_identity_revision")!=o.sellerRevision()
            ||number(c,"buyer_identity_revision")!=o.buyerRevision()||number(c,"seller_confirmed")>o.registered()||number(c,"buyer_confirmed")>o.registered()
            ||number(c,"created_ms")>number(c,"buyer_confirmed")||number(c,"created_ms")>number(c,"seller_confirmed")||number(c,"expires_ms")<o.registered())return null;
        String invite=hash("dual-registration-invitation:v1\n"+value(c,"collaboration_id")+":"+o.listing()+":"+o.version()+":"+o.actor()+":"
            +number(c,"buyer_user_id")+":"+o.broker()+":"+number(c,"buyer_broker_id")+":"+company+":"+number(c,"created_ms")+":"+number(c,"expires_ms"));
        String seller=hash(o.seller()+":"+o.sellerAttestation()+":"+o.sellerRevision()+":"+value(c,"seller_request")+":"+number(c,"seller_confirmed"));
        String buyer=hash(o.buyer()+":"+o.buyerAttestation()+":"+o.buyerRevision()+":"+value(c,"buyer_request")+":"+number(c,"buyer_confirmed"));
        String parties=hash("dual-registration-party-confirmations:v1\n"+seller+"\n"+buyer);
        if(!invite.equals(value(m,"invitation_digest"))||!parties.equals(value(m,"party_proof_digest")))return null;
        return proven(m,"DUAL");
    }
    private static boolean common(Original o,Map<String,Object> m){
        if(!o.draft().equals(value(m,"draft_id"))||!o.hold().equals(value(m,"hold_id"))||o.listing()!=number(m,"listing_id")
            ||o.version()!=number(m,"listing_version")||o.actor()!=number(m,"actor_user_id")||!o.command().equals(value(m,"command_id"))
            ||!o.declaration().equals(value(m,"declaration_digest")))return false;
        for(String k:List.of("declaration_digest","party_proof_digest","operation_digest","ingress_body_hash","receipt_digest"))
            if(!Objects.toString(value(m,k),"").matches("[a-f0-9]{64}"))return false;
        for(String k:List.of("company_id","broker_id","attributed_membership_id","attributed_store_org_id","attributed_store_business_id",
            "attributed_mapping_version","current_membership_id","current_store_org_id","current_store_business_id","current_mapping_version","verified_at_epoch"))
            if(number(m,k)<=0)return false;
        long issued=number(m,"verified_at_epoch");
        long recorded=o.registered()/1000;
        return recorded>=issued&&recorded<issued+5&&Instant.ofEpochMilli(o.registered()).atZone(ZoneId.of("Asia/Shanghai")).toLocalDate().toString().equals(value(m,"business_date"));
    }
    private static String candidateFingerprint(Map<String,Object> row,String kind){
        // 与候选迁移 SQL 同一固定字段序列；缺字段与篡改均不可通过，不存票据或原文。
        var keys=new ArrayList<>(List.of("signing_id","draft_id","hold_id","listing_id","listing_version","declaration_digest","party_proof_digest","business_date","company_id","actor_user_id","broker_id","attributed_membership_id","attributed_store_org_id","attributed_store_business_id","attributed_mapping_version","current_membership_id","current_store_org_id","current_store_business_id","current_mapping_version","command_id","operation_digest","ingress_body_hash","receipt_digest","verified_at_epoch"));
        if("SINGLE".equals(kind))keys.add("draft_digest");else keys.addAll(List.of("collaboration_id","collaboration_version","invitation_digest"));
        var values=new ArrayList<String>();for(String key:keys)values.add(Objects.requireNonNull(value(row,key)));
        return hash(String.join("|",values));
    }
    private static Proof proven(Map<String,Object> m,String kind){
        // 摘要来自当时已验真且事务留痕的来源；不是重新验证已过期、从未持久化的签名短票。
        return new Proof(number(m,"company_id"),kind,SalesReportFacts.digest(List.of(kind,value(m,"receipt_digest"),value(m,"operation_digest"),value(m,"party_proof_digest"))));
    }
    private static String value(Map<String,Object> row,String key){return Objects.toString(row.get(key),null);}
    private static long number(Map<String,Object> row,String key){return row.get(key) instanceof Number n?n.longValue():-1;}
    private static String hash(String data){return AuthzCanonicalHash.bodyHash(data.getBytes(StandardCharsets.US_ASCII));}
    private void defer(Candidate c){
        // 失败事务已结束：另一次短写只推迟仍待办的同一候选，不污染原事实/异常详情。
        try{
            var n=jdbc.queryForObject("SELECT attempts FROM listing_sales_company_recovery WHERE signing_id=?",Integer.class,c.signing());
            long delay=Math.min(300000L,1000L<<Math.min(8,Math.max(0,n==null?0:n)));
            jdbc.update("""
                UPDATE listing_sales_company_recovery SET attempts=CASE WHEN attempts<30 THEN attempts+1 ELSE attempts END,
                 next_attempt_ms=?,reason_code='RECOVERY_RETRY_PENDING' WHERE signing_id=? AND state='PENDING'
                """,System.currentTimeMillis()+delay,c.signing());
        }catch(org.springframework.dao.DataAccessException unavailable){ /* 数据库不可用时保留耐久记录，恢复后下一轮重试 */ }
    }
    private void blocked(Candidate c,String reason){jdbc.update("UPDATE listing_sales_company_recovery SET state='BLOCKED_SOURCE',reason_code=? WHERE signing_id=? AND state='PENDING'",reason,c.signing());}
}
