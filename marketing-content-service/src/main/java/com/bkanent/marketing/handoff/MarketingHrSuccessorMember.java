package com.bkanent.marketing.handoff;
import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 现经办头只从真实原件的首份域回执和后续不可变成员账读取。 */
public final class MarketingHrSuccessorMember {
    public record Head(String kind,String id,UUID ref,long version,String target,String local,String sourceVersion,long company,long store,
                long author,long holder,long broker,String evidence,long generation) {}
    private final JdbcTemplate jdbc;
    public MarketingHrSuccessorMember(JdbcTemplate jdbc){this.jdbc=jdbc;}
    Head storeBase(String id){
        var rows=jdbc.query("""
             SELECT h.case_ref,h.case_version,h.target_digest,h.effective_receipt,h.source_version,o.company_id,h.original_store,
                    h.author_user_id,h.receiver_user_id,h.receiver_broker_id,o.content_hash
               FROM marketing_hr_workflow_save_handler h JOIN marketing_hr_workflow_save_origin o
                ON o.content_id=h.content_id AND o.revision_no=h.revision_no AND o.author_user_id=h.author_user_id AND o.store_org_id=h.original_store
               JOIN marketing_workflow_draft d ON d.content_id=h.content_id AND d.owner_user_id=h.author_user_id
              WHERE h.content_id=? AND h.revision_no=1 AND h.effective_receipt IS NOT NULL
             """,(r,n)->new Head("STORE_DRAFT",id,UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),r.getLong(6),
                 r.getLong(7),r.getLong(8),r.getLong(9),r.getLong(10),r.getString(11),1),id);
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    Head siteBase(String id){
        var rows=jdbc.query("""
             SELECT h.case_ref,h.case_version,h.target_digest,h.member_effect,h.member_version,o.company_id,h.original_store,
                    o.author_id,h.receiver_id,h.receiver_broker,h.original_cutoff_ms,l.loss_ms
               FROM marketing_hr_site_loss_handler h JOIN marketing_v2_publication_site_loss l ON l.loss_id=h.loss_id
               JOIN marketing_v2_publication_site_display d ON d.display_id=l.display_id
               JOIN marketing_v2_publication_site_origin o ON o.application_id=d.application_id AND o.original_store=h.original_store
              WHERE h.loss_id=? AND h.outgoing_id=o.author_id AND h.original_cutoff_ms=l.cutoff_ms AND l.cutoff_ms=l.loss_ms
             """,(r,n)->new Head("SITE_LOSS",id,UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),r.getLong(6),
               r.getLong(7),r.getLong(8),r.getLong(9),r.getLong(10),digest("site-loss-origin:v1\n"+id+"\n"+r.getLong(11)+"\n"+r.getLong(12)),1),id);
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    public Head tradeBase(String id){
        var rows=jdbc.query("""
             SELECT h.case_ref,h.case_version,h.target_digest,b.member_effect,b.member_version,h.company_id,h.original_store,
                    h.outgoing_user_id,h.receiver_user_id,h.receiver_broker_id,LOWER(HEX(o.content_digest))
               FROM marketing_hr_trade_draft_handler h JOIN marketing_hr_trade_draft_store_origin o ON o.draft_id=h.old_draft_id
                 AND o.revision_no=h.old_revision AND o.author_user_id=h.outgoing_user_id AND o.company_id=h.company_id AND o.store_id=h.original_store
               JOIN %s b ON b.case_ref=h.case_ref AND b.version_no=h.case_version
                 AND b.member_kind='TRADE_DRAFT' AND b.member_id=h.old_draft_id AND b.member_effect IS NOT NULL
               JOIN marketing_trade_draft d ON d.draft_id=h.old_draft_id AND d.actor_user_id=o.author_user_id AND d.current_revision=h.old_revision
              WHERE h.old_draft_id=?
             """.formatted(MarketingHrPagedReceipt.memberRelation(jdbc)),(r,n)->new Head("TRADE_DRAFT",id,UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),r.getLong(6),
                 r.getLong(7),r.getLong(8),r.getLong(9),r.getLong(10),r.getString(11),1),id);
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    public Head directBase(String id){
        var rows=jdbc.query("""
             SELECT case_ref,case_version,target_digest,effect_receipt,source_version,company_id,original_store,
                    author_user,manager_user,manager_broker,source_kind
               FROM marketing_hr_direct_source_responsibility WHERE image_uuid=? AND effect_receipt IS NOT NULL
             """,(r,n)->new Head("DIRECT_SOURCE",id,UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),r.getLong(6),
                 r.getLong(7),r.getLong(8),r.getLong(9),r.getLong(10),digest("direct-original:v1\n"+id+"\n"+r.getLong(8)+"\n"+r.getString(11)),1),id);
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    public record DirectFact(String publication,String kind,long revision,String hash){}
    public DirectFact directFact(Head at){
        var rows=jdbc.query(at.generation()==1?"""
            SELECT publication_id,source_kind,source_revision,parent_hash FROM marketing_hr_direct_source_responsibility
             WHERE image_uuid=? AND case_ref=? AND case_version=? AND target_digest=?
            """:"""
            SELECT f.publication_id,f.source_kind,f.source_revision,f.parent_hash FROM marketing_hr_successor_direct_fact f
            JOIN marketing_hr_successor_transition h ON h.resource_kind='DIRECT_SOURCE' AND h.resource_id=f.image_uuid AND h.case_ref=f.case_ref AND h.case_version=f.case_version
            WHERE f.image_uuid=? AND f.case_ref=? AND f.case_version=? AND h.target_digest=?
            """,(r,n)->new DirectFact(r.getString(1),r.getString(2),r.getLong(3),r.getString(4)),at.id(),at.ref().toString(),at.version(),at.target());
        if(rows.size()!=1)throw conflict();return rows.get(0);
    }
    DirectFact preparedDirect(Target t,String id,String prepared){
        var rows=jdbc.query("""
            SELECT f.publication_id,f.source_kind,f.source_revision,f.parent_hash FROM marketing_hr_successor_direct_fact f
              JOIN marketing_hr_successor_transition h ON h.resource_kind='DIRECT_SOURCE' AND h.resource_id=f.image_uuid AND h.case_ref=f.case_ref AND h.case_version=f.case_version
            WHERE f.image_uuid=? AND f.case_ref=? AND f.case_version=? AND h.target_digest=? AND h.member_prepare=?
            """,(r,n)->new DirectFact(r.getString(1),r.getString(2),r.getLong(3),r.getString(4)),id,t.source().caseRef().toString(),t.version(),t.binding(),prepared);
        if(rows.size()!=1)throw conflict();return rows.get(0);
    }
    void saveDirectFact(Target t,String id,String prepared,DirectFact observed){
        requireTx();
        jdbc.update("""
            INSERT INTO marketing_hr_successor_direct_fact(resource_kind,image_uuid,case_ref,case_version,publication_id,source_kind,source_revision,parent_hash)
            VALUES('DIRECT_SOURCE',?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE image_uuid=image_uuid
            """,id,t.source().caseRef().toString(),t.version(),observed.publication(),observed.kind(),observed.revision(),observed.hash());
        if(!observed.equals(preparedDirect(t,id,prepared)))throw conflict();
    }
    public boolean decision(Head h,String publication,String decision,long actor){
        if(h.holder()!=actor)return false;
        return jdbc.queryForList("""
              SELECT decision_id FROM marketing_hr_direct_source_decision WHERE decision_id=? AND image_uuid=? AND publication_id=? AND effect_receipt=? AND decided_by=?
            """,String.class,decision,h.id(),publication,h.local(),actor).equals(List.of(decision));
    }
    public long authorityVersion(Head at){
        var base=directBase(at.id());if(base==null)throw conflict();
        return Math.addExact(base.version(),at.generation());
    }
    String proofRef(Head h){return h.ref()+"/"+h.version();}
    private static String digest(String x){return HrHandoffCompletionEvidence.digest(x);}
    public Head current(Head base){var h=history(base);return h.get(h.size()-1);}
    public List<Head> history(Head base){
        if(base==null||base.generation()!=1)throw conflict();
        var rows=jdbc.query("""
             SELECT generation,prev_case_ref,prev_case_version,prev_target_digest,prev_member_effect,case_ref,case_version,target_digest,
                    member_effect,source_version,company_id,original_store,original_actor,outgoing_user,receiver_user,receiver_broker,resource_evidence
              FROM marketing_hr_successor_transition WHERE resource_kind=? AND resource_id=? AND member_effect IS NOT NULL ORDER BY generation LIMIT 65
            """,(r,n)->List.of(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),r.getString(7),r.getString(8),
                r.getString(9),r.getString(10),r.getString(11),r.getString(12),r.getString(13),r.getString(14),r.getString(15),r.getString(16),r.getString(17)),base.kind(),base.id());
        if(rows.size()>64)throw conflict();
        Head at=base;var chain=new ArrayList<Head>();chain.add(base);
        for(var r:rows){
            long gen=Math.addExact(at.generation(),1);
            if(!r.subList(0,5).equals(List.of(Long.toString(gen),at.ref().toString(),Long.toString(at.version()),at.target(),at.local()))
               ||!r.subList(10,14).equals(List.of(Long.toString(at.company()),Long.toString(at.store()),Long.toString(at.author()),Long.toString(at.holder())))
               ||!hash(r.get(8))||!hash(r.get(9))||!base.evidence().equals(r.get(16)))throw conflict();
            at=new Head(base.kind(),base.id(),UUID.fromString(r.get(5)),Long.parseLong(r.get(6)),r.get(7),r.get(8),r.get(9),base.company(),
                base.store(),base.author(),Long.parseLong(r.get(14)),Long.parseLong(r.get(15)),base.evidence(),gen);
            chain.add(at);
        }
        var latest=jdbc.query("SELECT generation,case_ref,case_version FROM marketing_hr_successor_head WHERE resource_kind=? AND resource_id=?",
             (r,n)->List.of(r.getString(1),r.getString(2),r.getString(3)),base.kind(),base.id());
        if(at.generation()==1?!latest.isEmpty():!latest.equals(List.of(List.of(Long.toString(at.generation()),at.ref().toString(),Long.toString(at.version())))))throw conflict();
        return List.copyOf(chain);
    }
    Head previousOf(Head base,Target t){
        var all=history(base); for(int i=1;i<all.size();i++){var h=all.get(i);if(h.ref().equals(t.source().caseRef())&&h.version()==t.version()&&h.target().equals(t.binding()))return all.get(i-1);}
        throw conflict();
    }
    List<String> candidates(String kind,long actor,String firstSql){
        var ids=com.bkanent.common.authz.HrHandoffJdbcPages.list(jdbc,firstSql+" UNION SELECT resource_id AS member FROM marketing_hr_successor_transition WHERE resource_kind=? AND receiver_user=? ORDER BY member /* HR_PAGE */",
            String.class,actor,kind,actor);
        return ids;
    }
    List<String> caseIds(String kind,Target t){
        return com.bkanent.common.authz.HrHandoffJdbcPages.list(jdbc,"""
            SELECT resource_id FROM marketing_hr_successor_transition WHERE resource_kind=? AND case_ref=? AND case_version=?
                 AND target_digest=? AND member_effect IS NOT NULL ORDER BY resource_id /* HR_PAGE */
            """,String.class,kind,t.source().caseRef().toString(),t.version(),t.binding());
    }
    String localForCase(String kind,String id,Target t){
        var rows=jdbc.queryForList("""
            SELECT member_effect FROM marketing_hr_successor_transition WHERE resource_kind=? AND resource_id=? AND case_ref=? AND case_version=?
               AND target_digest=? AND member_effect IS NOT NULL
            """,String.class,kind,id,t.source().caseRef().toString(),t.version(),t.binding());
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    void prepare(Target t,Head base,Head before,String source,String prepared,long broker){
        requireTx();
        if(!hash(source)||!hash(prepared)||broker<1||before.holder()!=t.source().outgoing()||before.company()!=t.source().company()
              ||before.store()!=t.originalStore()||!before.equals(current(base)))throw conflict();
        var args=new Object[]{before.kind(),before.id(),t.source().caseRef().toString(),t.version(),t.binding(),source,before.company(),before.store(),
             before.author(),before.holder(),t.source().receiver(),broker,before.evidence(),Math.addExact(before.generation(),1),
             before.ref().toString(),before.version(),before.target(),before.local(),prepared};
        jdbc.update("""
             INSERT INTO marketing_hr_successor_transition(resource_kind,resource_id,case_ref,case_version,target_digest,source_version,company_id,
                original_store,original_actor,outgoing_user,receiver_user,receiver_broker,resource_evidence,generation,prev_case_ref,prev_case_version,
                prev_target_digest,prev_member_effect,member_prepare) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
             ON DUPLICATE KEY UPDATE resource_id=resource_id
             """,args);
        if(!jdbc.queryForList("""
             SELECT member_prepare FROM marketing_hr_successor_transition WHERE resource_kind=? AND resource_id=? AND case_ref=?
               AND case_version=? AND target_digest=? AND source_version=? AND company_id=? AND original_store=? AND original_actor=? AND outgoing_user=?
               AND receiver_user=? AND receiver_broker=? AND resource_evidence=? AND generation=? AND prev_case_ref=? AND prev_case_version=? AND prev_target_digest=?
               AND prev_member_effect=? AND member_prepare=? AND member_effect IS NULL FOR UPDATE
             """,String.class,args).equals(List.of(prepared)))throw conflict();
    }
    void apply(Target t,Head base,Head before,String source,String prepared,String effect,long broker){
        prepare(t,base,before,source,prepared,broker);
        if(!hash(effect)||jdbc.update("""
             UPDATE marketing_hr_successor_transition SET member_effect=? WHERE resource_kind=? AND resource_id=? AND case_ref=?
               AND case_version=? AND target_digest=? AND member_prepare=? AND member_effect IS NULL
             """,effect,before.kind(),before.id(),t.source().caseRef().toString(),t.version(),t.binding(),prepared)!=1)throw conflict();
        int changed;
        if(before.generation()==1)changed=jdbc.update("""
            INSERT INTO marketing_hr_successor_head(resource_kind,resource_id,generation,case_ref,case_version) VALUES(?,?,?,?,?)
            """,before.kind(),before.id(),Math.addExact(before.generation(),1),t.source().caseRef().toString(),t.version());
        else changed=jdbc.update("""
            UPDATE marketing_hr_successor_head SET generation=?,case_ref=?,case_version=? WHERE resource_kind=? AND resource_id=?
               AND generation=? AND case_ref=? AND case_version=?
            """,Math.addExact(before.generation(),1),t.source().caseRef().toString(),t.version(),before.kind(),before.id(),before.generation(),before.ref().toString(),before.version());
        if(changed!=1)throw conflict();
    }
    private static void requireTx(){
        if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
           ||!Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE).equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel()))throw conflict();
    }
    static String witness(Head p){
        return "CURRENT:"+p.ref()+":"+p.version()+":"+p.target()+":"+p.local()+":"+p.sourceVersion()+":"+p.generation();
    }
    private static boolean hash(String s){return s!=null&&s.matches("[0-9a-f]{64}");}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
