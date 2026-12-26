package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 原生资源与交接历史分账；未取得上笔真实生效证，不从历史角色猜测现经办。 */
public final class MarketingHrSuccessorResponsibility {
    public record PrivateHead(UUID image,UUID ref,long version,String target,String local,String sourceVersion,
                              long company,long store,long author,long holder,long broker,String hash,long generation) { }
    record Edge(PrivateHead before,PrivateHead after,String prepared) { }
    private final JdbcTemplate jdbc;
    public MarketingHrSuccessorResponsibility(JdbcTemplate jdbc){this.jdbc=Objects.requireNonNull(jdbc);}
    public PrivateHead currentPrivate(UUID id) {
        var base=firstPrivate(id);
        var rows=jdbc.query("""
            SELECT h.generation,h.case_ref,h.case_version,h.target_digest,h.member_effect,h.source_version,h.company_id,
                   h.original_store,h.original_actor,h.receiver_user,h.receiver_broker,h.resource_evidence
              FROM marketing_hr_successor_head p JOIN marketing_hr_successor_transition h
                ON h.resource_kind=p.resource_kind AND h.resource_id=p.resource_id
                AND h.case_ref=p.case_ref AND h.case_version=p.case_version AND h.generation=p.generation
              WHERE p.resource_kind='PRIVATE_PNG' AND p.resource_id=?
            """,(r,n)->new PrivateHead(id,UUID.fromString(r.getString(2)),r.getLong(3),r.getString(4),r.getString(5),r.getString(6),
                r.getLong(7),r.getLong(8),r.getLong(9),r.getLong(10),r.getLong(11),r.getString(12),r.getLong(1)),id.toString());
        if(rows.size()>1)throw conflict();
        if(rows.isEmpty()) {
            if(Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM marketing_hr_successor_transition WHERE resource_kind='PRIVATE_PNG' AND resource_id=? AND member_effect IS NOT NULL)
                """,Boolean.class,id.toString())))throw conflict();
            return base;
        }
        var cur=rows.get(0);
        if(base==null||cur.generation()<2||!hash(cur.local())||!base.hash().equals(cur.hash())||base.author()!=cur.author()
                ||base.store()!=cur.store()||base.company()!=cur.company())throw conflict();
        // 每本地实际生效的边都须有连续的唯一代次，不能从一个孤立末行直接签权。
        var applied=jdbc.query("""
            SELECT generation,prev_case_ref,prev_case_version,prev_target_digest,prev_member_effect,
                   case_ref,case_version,target_digest,member_effect,source_version,company_id,original_store,original_actor,
                   outgoing_user,receiver_user,receiver_broker,resource_evidence
              FROM marketing_hr_successor_transition WHERE resource_kind='PRIVATE_PNG' AND resource_id=? AND member_effect IS NOT NULL
             ORDER BY generation LIMIT 65
            """,(r,n)->List.of(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),
                r.getString(7),r.getString(8),r.getString(9),r.getString(10),r.getString(11),r.getString(12),r.getString(13),
                r.getString(14),r.getString(15),r.getString(16),r.getString(17)),id.toString());
        var at=base;
        for(var row:applied){
            long gen=Math.addExact(at.generation(),1);
            if(!row.subList(0,5).equals(List.of(Long.toString(gen),at.ref().toString(),Long.toString(at.version()),at.target(),at.local()))
                 ||!row.subList(10,14).equals(List.of(Long.toString(at.company()),Long.toString(at.store()),Long.toString(at.author()),Long.toString(at.holder())))
                 ||!hash(row.get(8))||!hash(row.get(9))||!at.hash().equals(row.get(16)))throw conflict();
            at=new PrivateHead(id,UUID.fromString(row.get(5)),Long.parseLong(row.get(6)),row.get(7),row.get(8),row.get(9),
                at.company(),at.store(),at.author(),Long.parseLong(row.get(14)),Long.parseLong(row.get(15)),at.hash(),gen);
        }
        if(!at.equals(cur)||applied.size()>64||Boolean.TRUE.equals(jdbc.queryForObject("""
             SELECT EXISTS(SELECT 1 FROM marketing_draft_image_publication WHERE image_uuid=?)
                 OR EXISTS(SELECT 1 FROM marketing_draft_image_share WHERE image_uuid=?)
             """,Boolean.class,id.toString(),id.toString())))throw conflict();
        return cur;
    }
    private PrivateHead firstPrivate(UUID id){
        var rows=jdbc.query("""
            SELECT m.case_ref,m.case_version,m.target_digest,m.domain_receipt,p.source_version,m.company_id,m.original_store,
                   m.author_user_id,m.manager_user_id,m.manager_broker_id,m.private_hash
              FROM marketing_hr_private_import_manager m
              JOIN marketing_hr_private_import_prepare p ON p.image_uuid=m.image_uuid AND p.case_ref=m.case_ref AND p.case_version=m.case_version
                  AND p.target_digest=m.target_digest AND p.effect_receipt=m.domain_receipt
              JOIN marketing_hr_private_import_origin o ON o.image_uuid=m.image_uuid AND o.company_id=m.company_id
                  AND o.original_store_id=m.original_store AND o.original_author_id=m.author_user_id AND o.sanitized_digest=m.private_hash
              JOIN marketing_private_image_import i ON i.image_uuid=m.image_uuid AND i.owner_user_id=m.author_user_id
                  AND i.content_hash=m.private_hash AND i.request_hash=o.submitted_digest
             WHERE m.image_uuid=?
            """,(r,n)->new PrivateHead(id,UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),
              r.getLong(6),r.getLong(7),r.getLong(8),r.getLong(9),r.getLong(10),r.getString(11),1),id.toString());
        if(rows.size()>1||rows.isEmpty()&&Boolean.TRUE.equals(jdbc.queryForObject(
             "SELECT EXISTS(SELECT 1 FROM marketing_hr_private_import_manager WHERE image_uuid=?)",Boolean.class,id.toString())))throw conflict();
        return rows.isEmpty()?null:rows.get(0);
    }
    List<UUID> candidates(long actor){
        var ids=com.bkanent.common.authz.HrHandoffJdbcPages.list(jdbc,"""
             SELECT image_uuid AS member FROM marketing_hr_private_import_manager WHERE manager_user_id=?
             UNION SELECT resource_id AS member FROM marketing_hr_successor_transition WHERE resource_kind='PRIVATE_PNG' AND receiver_user=?
             ORDER BY member /* HR_PAGE */
             """,String.class,actor,actor);
        return ids.stream().map(UUID::fromString).toList();
    }
    String localForCase(Target t,UUID id){
        return jdbc.queryForList("""
             SELECT member_effect FROM marketing_hr_successor_transition WHERE resource_kind='PRIVATE_PNG' AND resource_id=?
              AND case_ref=? AND case_version=? AND target_digest=? AND member_effect IS NOT NULL
             """,String.class,id.toString(),t.source().caseRef().toString(),t.version(),t.binding()).stream().findFirst().orElse(null);
    }
    List<PrivateHead> forCase(Target t){
        return com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
             SELECT resource_id,target_digest,member_effect,source_version,company_id,original_store,original_actor,receiver_user,
                    receiver_broker,resource_evidence,generation
               FROM marketing_hr_successor_transition WHERE resource_kind='PRIVATE_PNG' AND case_ref=? AND case_version=?
                AND target_digest=? AND member_effect IS NOT NULL ORDER BY resource_id /* HR_PAGE */
             """,(r,n)->new PrivateHead(UUID.fromString(r.getString(1)),t.source().caseRef(),t.version(),r.getString(2),r.getString(3),
                r.getString(4),r.getLong(5),r.getLong(6),r.getLong(7),r.getLong(8),r.getLong(9),r.getString(10),r.getLong(11)),
                t.source().caseRef().toString(),t.version(),t.binding());
    }
    void prepare(Target t,PrivateHead before,String source,String prepared,long broker){
        requireTx();
        if(!hash(source)||!hash(prepared)||broker<1||before.holder()!=t.source().outgoing()||before.company()!=t.source().company()
              ||before.store()!=t.originalStore()||!before.equals(currentPrivate(before.image())))throw conflict();
        var args=new Object[]{before.image().toString(),t.source().caseRef().toString(),t.version(),t.binding(),source,before.company(),before.store(),
             before.author(),before.holder(),t.source().receiver(),broker,before.hash(),Math.addExact(before.generation(),1),
             before.ref().toString(),before.version(),before.target(),before.local(),prepared};
        jdbc.update("""
             INSERT INTO marketing_hr_successor_transition(resource_kind,resource_id,case_ref,case_version,target_digest,source_version,company_id,
                original_store,original_actor,outgoing_user,receiver_user,receiver_broker,resource_evidence,generation,prev_case_ref,prev_case_version,
                prev_target_digest,prev_member_effect,member_prepare) VALUES('PRIVATE_PNG',?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
             ON DUPLICATE KEY UPDATE resource_id=resource_id
             """,args);
        if(!jdbc.queryForList("""
             SELECT member_prepare FROM marketing_hr_successor_transition WHERE resource_kind='PRIVATE_PNG' AND resource_id=? AND case_ref=?
               AND case_version=? AND target_digest=? AND source_version=? AND company_id=? AND original_store=? AND original_actor=? AND outgoing_user=?
               AND receiver_user=? AND receiver_broker=? AND resource_evidence=? AND generation=? AND prev_case_ref=? AND prev_case_version=? AND prev_target_digest=?
               AND prev_member_effect=? AND member_prepare=? AND member_effect IS NULL FOR UPDATE
             """,String.class,args).equals(List.of(prepared)))throw conflict();
    }
    void apply(Target t,PrivateHead before,String source,String prepared,String effect,long broker){
        requireTx();
        prepare(t,before,source,prepared,broker);
        if(!hash(effect)||jdbc.update("""
             UPDATE marketing_hr_successor_transition SET member_effect=? WHERE resource_kind='PRIVATE_PNG' AND resource_id=? AND case_ref=?
               AND case_version=? AND target_digest=? AND member_prepare=? AND member_effect IS NULL
             """,effect,before.image().toString(),t.source().caseRef().toString(),t.version(),t.binding(),prepared)!=1)throw conflict();
        int changed;
        if(before.generation()==1){
            changed=jdbc.update("""
                INSERT INTO marketing_hr_successor_head(resource_kind,resource_id,generation,case_ref,case_version)
                VALUES('PRIVATE_PNG',?,?,?,?)
                """,before.image().toString(),Math.addExact(before.generation(),1),t.source().caseRef().toString(),t.version());
        } else {
            changed=jdbc.update("""
                UPDATE marketing_hr_successor_head SET generation=?,case_ref=?,case_version=?
                 WHERE resource_kind='PRIVATE_PNG' AND resource_id=? AND generation=? AND case_ref=? AND case_version=?
                """,Math.addExact(before.generation(),1),t.source().caseRef().toString(),t.version(),before.image().toString(),
                  before.generation(),before.ref().toString(),before.version());
        }
        if(changed!=1)throw conflict();
    }
    private static void requireTx(){
        if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
           ||!Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE).equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel()))throw conflict();
    }
    private static boolean hash(String x){return x!=null&&x.matches("[0-9a-f]{64}");}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
