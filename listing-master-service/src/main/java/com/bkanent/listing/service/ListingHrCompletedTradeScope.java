package com.bkanent.listing.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.listing.ListingCompletedTransferBasis;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 只为已有同案范围核对原成交事实：不写 Listing 状态、原经办、材料、主占位或任何旧回执。 */
final class ListingHrCompletedTradeScope {
    private final JdbcTemplate jdbc;
    private final ListingHrRegisteredProperty property;
    ListingHrCompletedTradeScope(JdbcTemplate jdbc,ListingHrRegisteredProperty property){
        this.jdbc=Objects.requireNonNull(jdbc);this.property=Objects.requireNonNull(property);
    }
    record Closed(long listing,String draft,String submission,String application,String status,Item item) { }
    private record Completion(long listing,long version,String id,long transferred,String draft,String submission,
                              long saleVersion,long broker,String content,String sign,String transfer,String status) { }

    List<Closed> closed(Target t,boolean committed){
        if(t==null||!TransactionSynchronizationManager.isActualTransactionActive()
                ||!Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE).equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel()))
            throw unknown();
        long actor=t.source().outgoing(),company=t.source().company(),store=t.originalStore();
        // 用真实完成行枚举，不依赖 SOLD；确认原完成时不会改挂牌状态。只有一笔真实相交证才可从未完成族中剔除历史。
        var raw=jdbc.query("""
            SELECT l.id,o.current_store_org_id FROM listing_info l
            JOIN listing_transfer_completion c ON c.listing_id=l.id
            LEFT JOIN listing_registration_day_store_origin o ON o.listing_id=l.id AND o.actor_user_id=l.owner_user_id
              AND o.company_id=? AND o.broker_id=l.broker_id AND o.listing_version=0 AND o.current_membership_id>0
              AND o.current_mapping_version>0 AND o.verified_at_epoch>0 AND CHAR_LENGTH(o.receipt_digest)=64
            WHERE l.owner_user_id=? ORDER BY l.id LIMIT 65
            """,(r,n)->new AbstractMap.SimpleImmutableEntry<>(r.getLong(1),r.getObject(2,Long.class)),company,actor);
        if(raw.size()>64||raw.stream().map(Map.Entry::getKey).distinct().count()!=raw.size())throw unknown();
        var out=new ArrayList<Closed>();
        for(var candidate:raw){
            if(candidate.getValue()==null||candidate.getValue()<=0)throw unknown();
            if(candidate.getValue()!=store)continue;
            var id=candidate.getKey();
            // 首次过户材料及单经纪原登记必须各有本域同事务当前门店证；不能把归因日或现时部门当作原店。
            var rows=jdbc.query("""
                SELECT l.id,l.version,c.completion_id,c.transferred_ms,d.draft_id,s.submission_id,z.listing_version,l.broker_id,
                       LOWER(HEX(c.content_digest)),z.receipt_digest,fo.receipt_digest,l.status
                FROM listing_info l
                JOIN listing_signing_primary_hold h ON h.listing_id=l.id
                JOIN listing_signing_registration r ON r.signing_id=h.signing_id AND r.initial_hold_id=h.hold_id
                      AND r.actor_user_id=l.owner_user_id AND r.status='APPROVED'
                JOIN listing_signing_draft d ON d.draft_id=r.draft_id AND d.actor_user_id=r.actor_user_id AND d.listing_id=l.id
                      AND d.seller_profile_id=l.owner_customer_id AND d.broker_id=l.broker_id
                JOIN listing_signing_approval a ON a.signing_id=r.signing_id AND a.hold_id=h.hold_id AND a.listing_id=l.id
                      AND a.revision_after=r.registration_revision AND a.revision_before=1 AND a.revision_after=2 AND a.facts_revision=1
                      AND a.actor_user_id<>r.actor_user_id AND a.approved_ms>=r.registered_ms AND a.listing_version=d.listing_version
                JOIN listing_signing_single_submission_day_store_origin z ON z.signing_id=r.signing_id AND z.draft_id=d.draft_id
                      AND z.listing_id=l.id AND z.listing_version=d.listing_version AND z.hold_id=h.hold_id
                      AND z.actor_user_id=r.actor_user_id AND z.broker_id=d.broker_id AND z.company_id=?
                      AND z.current_store_org_id=? AND z.current_membership_id>0 AND z.current_mapping_version>0
                      AND z.verified_at_epoch>0 AND z.command_id=r.request_id AND r.registered_company_id=z.company_id
                      AND z.declaration_digest=LOWER(HEX(r.request_hash))
                JOIN listing_signing_draft_day_store_origin g ON g.draft_id=d.draft_id AND g.listing_id=l.id
                      AND g.listing_version=d.listing_version AND g.actor_user_id=d.actor_user_id AND g.broker_id=d.broker_id
                      AND g.company_id=z.company_id AND g.current_store_org_id=z.current_store_org_id
                      AND g.command_id=d.request_id AND g.verified_at_epoch>0
                JOIN listing_hr_scope_admission da ON da.kind='DRAFT' AND CAST(da.entry_id AS BINARY)=CAST(d.draft_id AS BINARY)
                      AND da.company_id=z.company_id AND da.actor_id=d.actor_user_id AND da.original_store=z.current_store_org_id
                JOIN listing_transfer_completion c ON c.listing_id=l.id AND c.signing_id=r.signing_id
                      AND c.approval_id=a.approval_id AND c.hold_id=h.hold_id AND c.signing_revision=r.registration_revision
                      AND c.actor_user_id<>r.actor_user_id
                JOIN listing_transfer_submission s ON s.submission_id=c.submission_id AND s.signing_id=r.signing_id AND s.listing_id=l.id
                      AND s.approval_id=a.approval_id AND s.hold_id=h.hold_id AND s.signing_revision=r.registration_revision
                      AND s.evidence_revision=1 AND s.evidence_revision=c.evidence_revision AND s.content_digest=c.content_digest
                      AND s.reported_transfer_ms=c.transferred_ms AND s.actor_user_id=r.actor_user_id AND s.broker_id=d.broker_id
                JOIN listing_transfer_first_day_store_origin fo ON fo.submission_id=s.submission_id AND fo.listing_id=l.id
                      AND fo.signing_id=r.signing_id AND fo.approval_id=a.approval_id AND fo.hold_id=h.hold_id
                      AND fo.signing_revision=s.signing_revision AND fo.evidence_revision=s.evidence_revision
                      AND fo.material_digest=LOWER(HEX(s.content_digest)) AND fo.company_id=z.company_id
                      AND fo.actor_user_id=s.actor_user_id AND fo.broker_id=s.broker_id AND fo.current_store_org_id=z.current_store_org_id
                      AND fo.current_membership_id>0 AND fo.current_mapping_version>0 AND fo.verified_at_epoch>0 AND fo.command_id=s.request_id
                JOIN listing_hr_scope_admission ta ON ta.kind='TRANSFER' AND CAST(ta.entry_id AS BINARY)=CAST(s.submission_id AS BINARY)
                      AND ta.company_id=z.company_id AND ta.actor_id=s.actor_user_id AND ta.original_store=z.current_store_org_id
                WHERE l.id=? AND l.owner_user_id=? AND l.deleted=0 AND l.status IN ('ON_SALE','SOLD')
                   AND l.version>=a.listing_version AND s.submitted_ms>=a.approved_ms
                   AND c.confirmed_ms>=s.submitted_ms AND c.confirmed_ms>=c.transferred_ms
                   AND NOT EXISTS(SELECT 1 FROM listing_transfer_submission x WHERE x.signing_id=r.signing_id AND x.evidence_revision>s.evidence_revision)
                   AND NOT EXISTS(SELECT 1 FROM listing_transfer_return x WHERE x.signing_id=r.signing_id AND x.submission_id=s.submission_id)
                   AND NOT EXISTS(SELECT 1 FROM listing_transfer_termination x WHERE x.signing_id=r.signing_id)
                   AND NOT EXISTS(SELECT 1 FROM listing_signing_cancellation x WHERE x.signing_id=r.signing_id)
                   AND NOT EXISTS(SELECT 1 FROM listing_signing_collaboration_registration x WHERE x.signing_id=r.signing_id)
                   -- 已作法定中央提交后的恢复才读不可变历史，不把原交易恢复有效。
                   AND (? OR NOT EXISTS(SELECT 1 FROM listing_transfer_void_confirmation x WHERE x.completion_id=c.completion_id))
                LIMIT 2
                """,(r,n)->new Completion(r.getLong(1),r.getLong(2),r.getString(3),r.getLong(4),r.getString(5),r.getString(6),
                        r.getLong(7),r.getLong(8),r.getString(9),r.getString(10),r.getString(11),r.getString(12)),company,store,id,actor,committed);
            if(rows.size()!=1)throw unknown();
            var row=rows.get(0);
            if(!ListingHrEffectMembership.hash(row.content())||!ListingHrEffectMembership.hash(row.sign())||!ListingHrEffectMembership.hash(row.transfer()))throw unknown();
            var original=property.completedFirst(t,row.listing(),row.saleVersion(),row.broker());
            var basis=ListingCompletedTransferBasis.of(row.listing(),row.version(),row.id(),row.transferred());
            var pointer=HrHandoffStoreDraftJoin.completedListingPointer(t,row.listing(),row.version(),basis);
            var version=HrHandoffCompletionEvidence.digest(String.join("\n","hr-listing-completed-trade-source:v1",pointer,row.content(),row.sign(),row.transfer(),
                    String.join("\n",original)));
            out.add(new Closed(row.listing(),row.draft(),row.submission(),original.get(0),row.status(),new Item(pointer,version)));
        }
        return List.copyOf(out);
    }
    private record Stage(String item,String version,String target,String prepare,String effect) { }
    private java.util.UUID local(Target t,Closed c){
        return java.util.UUID.nameUUIDFromBytes((t.binding()+"\n"+c.listing()+"\n"+c.item().opaqueRef())
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }
    private List<Stage> stage(Target t,Closed c,boolean lock){
        return jdbc.query("""
            SELECT source_ref,source_version,target_digest,prepared_id,effect_id FROM listing_hr_completed_trade_receipt
             WHERE local_ref=? AND listing_id=? AND case_ref=? AND version_no=?
            """+(lock?" FOR UPDATE":""),(r,n)->new Stage(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5)),
                local(t,c).toString(),c.listing(),t.source().caseRef().toString(),t.version());
    }
    ListingHrEffectMembership.Member step(HrHandoffListingVacantRpc.Order order,Closed c,String prior){
        ListingHrEffectMembership.writable();
        var t=order.target();var id=local(t,c);var kind=ListingHrEffectMembership.Kind.TRADE_COMPLETION_EVIDENCE;
        var rows=stage(t,c,true);
        String prep=HrHandoffCompletionEvidence.digest("listing-hr-completed-trade-prepare:v1\n"+t.binding()+"\n"+order.approved()+"\n"
                +order.source()+"\n"+c.item().opaqueRef()+"\n"+c.item().versionDigest());
        if(rows.size()>1||!rows.isEmpty()&&!same(t,c,rows.get(0),prep))throw unknown();
        if(order.effect()==Effect.PREPARED_NO_EFFECT){
            if(!rows.isEmpty()&&rows.get(0).effect()!=null)throw unknown();
            if(rows.isEmpty()&&jdbc.update("""
               INSERT INTO listing_hr_completed_trade_receipt(local_ref,listing_id,case_ref,version_no,target_digest,source_ref,source_version,prepared_id)
               VALUES(?,?,?,?,?,?,?,?)
               """,id.toString(),c.listing(),t.source().caseRef().toString(),t.version(),t.binding(),c.item().opaqueRef(),c.item().versionDigest(),prep)!=1)
                throw unknown();
            return new ListingHrEffectMembership.Member(kind,c.listing(),id,prep);
        }
        if(rows.size()!=1||prior==null||!prior.equals(new ListingHrEffectMembership(jdbc).requirePrepared(t.source().caseRef(),t.version(),
                t.binding(),new ListingHrEffectMembership.Member(kind,c.listing(),id,prep))))throw unknown();
        String effect=HrHandoffCompletionEvidence.digest("listing-hr-completed-trade-effect:v1\n"+prep+"\n"+
                order.activation().request()+"\n"+order.activation().previousStep());
        var old=rows.get(0);
        if(old.effect()!=null&&!effect.equals(old.effect()))throw unknown();
        if(old.effect()==null&&jdbc.update("""
            UPDATE listing_hr_completed_trade_receipt SET effect_id=? WHERE local_ref=? AND target_digest=? AND prepared_id=? AND effect_id IS NULL
            """,effect,id.toString(),t.binding(),prep)!=1)throw unknown();
        return new ListingHrEffectMembership.Member(kind,c.listing(),id,effect);
    }
    void requireEffective(Target t,Closed c,String domain){
        var rows=stage(t,c,false);
        if(rows.size()!=1)throw unknown();var row=rows.get(0);
        if(!same(t,c,row,row.prepare())||!ListingHrEffectMembership.hash(row.effect()))throw unknown();
        var key=new ListingHrEffectMembership.Member(ListingHrEffectMembership.Kind.TRADE_COMPLETION_EVIDENCE,c.listing(),local(t,c),row.effect());
        if(!domain.equals(new ListingHrEffectMembership(jdbc).require(t.source().caseRef(),t.version(),t.binding(),key)))throw unknown();
    }
    private static boolean same(Target t,Closed c,Stage row,String prep){
        return t.binding().equals(row.target())&&c.item().opaqueRef().equals(row.item())
                &&c.item().versionDigest().equals(row.version())&&ListingHrEffectMembership.hash(prep)&&prep.equals(row.prepare());
    }
    private static AuthzException unknown(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
