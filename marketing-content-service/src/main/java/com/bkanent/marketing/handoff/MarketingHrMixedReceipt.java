package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Target;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 同库实际成员与唯一中央回执；接管不复制许可或继承旧决定。 */
public final class MarketingHrMixedReceipt {
    record Stored(String target,String source,String image,String draft,String direct,String imagePrep,String draftPrep,String directPrep,
                  String prepared,String imageEffect,String draftEffect,String directEffect,String effective) {}
    private final JdbcTemplate jdbc;
    public MarketingHrMixedReceipt(JdbcTemplate jdbc){this.jdbc=Objects.requireNonNull(jdbc);}
    private Stored lock(Target t){
        var all=jdbc.query("""
            SELECT target_digest,source_digest,image_uuid,content_id,direct_uuid,image_prepare,draft_prepare,direct_prepare,domain_prepare,
                   image_effect,draft_effect,direct_effect,domain_effect
              FROM marketing_hr_mixed_claim WHERE case_ref=? AND version_no=? FOR UPDATE
            """,(r,n)->new Stored(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),
                r.getString(7),r.getString(8),r.getString(9),r.getString(10),r.getString(11),r.getString(12),r.getString(13)),
                t.source().caseRef().toString(),t.version());
        if(all.size()>1)throw conflict();return all.isEmpty()?null:all.get(0);
    }
    private static String direct(MarketingHrPrivateOnlyScope.Cut cut){
        return cut.direct()==null?null:cut.direct().source().image().toString();
    }
    Stored load(Target t,MarketingHrPrivateOnlyScope.Cut cut,String source){
        var v=lock(t);if(v==null)return null;
        if(!v.target().equals(t.binding())||!v.source().equals(source)||!v.image().equals(cut.image().toString())
                ||!v.draft().equals(cut.draft().content())||!Objects.equals(v.direct(),direct(cut)))throw conflict();
        return v;
    }
    boolean hasSealedDirect(Target t){
        return Integer.valueOf(1).equals(jdbc.queryForObject("""
            SELECT COUNT(*) FROM marketing_hr_mixed_claim
             WHERE case_ref=? AND version_no=? AND target_digest=? AND direct_uuid IS NOT NULL
            """,Integer.class,t.source().caseRef().toString(),t.version(),t.binding()));
    }
    UUID peekDirect(Target t,String prepared){
        var rows=jdbc.queryForList("""
            SELECT direct_uuid FROM marketing_hr_mixed_claim WHERE case_ref=? AND version_no=? AND target_digest=?
              AND domain_prepare=? AND direct_uuid IS NOT NULL
            """,String.class,t.source().caseRef().toString(),t.version(),t.binding(),prepared);
        if(rows.size()!=1)throw conflict();
        return UUID.fromString(rows.get(0));
    }
    Stored loadCommittedDirect(Target t,String source,String prepared){
        var v=lock(t);
        if(v==null||v.direct()==null||v.directPrep()==null||!v.target().equals(t.binding())||!v.source().equals(source)
                ||!v.prepared().equals(prepared))throw conflict();
        return v;
    }
    String record(Target t,MarketingHrPrivateOnlyScope.Cut cut,String source,String approval,boolean prepare,Stored old,String image,String draft,String right){
        writable(image,draft,right);
        String direct=direct(cut);
        if((direct==null)!=(right==null))throw conflict();
        if(prepare){
            String payload=String.join("\n","marketing-hr-mixed-prepare:v1",t.binding(),source,approval,cut.image().toString(),image,cut.draft().content(),draft);
            String aggregate=HrHandoffCompletionEvidence.digest(payload+(right==null?"":"\n"+direct+"\n"+right));
            if(old!=null){
                if(!old.prepared().equals(aggregate)||!old.imagePrep().equals(image)||!old.draftPrep().equals(draft)
                        ||!Objects.equals(old.directPrep(),right))throw conflict();
                return aggregate;
            }
            if(jdbc.update("""
                INSERT INTO marketing_hr_mixed_claim(case_ref,version_no,target_digest,source_digest,image_uuid,content_id,direct_uuid,
                    image_prepare,draft_prepare,direct_prepare,domain_prepare) VALUES(?,?,?,?,?,?,?,?,?,?,?)
                """,t.source().caseRef().toString(),t.version(),t.binding(),source,cut.image().toString(),cut.draft().content(),
                direct,image,draft,right,aggregate)!=1)throw conflict();
            return aggregate;
        }
        return recordCommitted(t,old,image,draft,right);
    }
    String recordCommitted(Target t,Stored old,String image,String draft,String right){
        writable(image,draft,right);
        if(old==null||!old.target().equals(t.binding())||((old.direct()==null)!=(right==null)))throw conflict();
        String aggregate=HrHandoffCompletionEvidence.digest(String.join("\n","marketing-hr-mixed-effect:v1",old.prepared(),image,draft)
                +(right==null?"":"\n"+right));
        if(old.effective()!=null){
            if(!old.effective().equals(aggregate)||!image.equals(old.imageEffect())||!draft.equals(old.draftEffect())
                    ||!Objects.equals(old.directEffect(),right))throw conflict();
            return aggregate;
        }
        if(jdbc.update("""
            UPDATE marketing_hr_mixed_claim SET image_effect=?,draft_effect=?,direct_effect=?,domain_effect=?
              WHERE case_ref=? AND version_no=? AND target_digest=? AND domain_prepare=? AND domain_effect IS NULL
            """,image,draft,right,aggregate,t.source().caseRef().toString(),t.version(),t.binding(),old.prepared())!=1)throw conflict();
        return aggregate;
    }
    boolean matchesDraft(Target t,String local,String aggregate){
        var v2=new MarketingHrBundleReceipt(jdbc).aggregate(t.source().caseRef(),t.version(),t.binding(),
                MarketingHrBundleReceipt.Kind.STORE_DRAFT,null,local);
        if(v2!=null)return v2.equals(aggregate);
        return Integer.valueOf(1).equals(jdbc.queryForObject("""
            SELECT COUNT(*) FROM marketing_hr_mixed_claim m JOIN marketing_hr_workflow_save_handler h
              ON h.case_ref=m.case_ref AND h.case_version=m.version_no AND h.target_digest=m.target_digest AND h.content_id=m.content_id
                 AND h.revision_no=1 AND h.effective_receipt=m.draft_effect
            WHERE m.case_ref=? AND m.version_no=? AND m.target_digest=? AND m.draft_effect=? AND m.domain_effect=?
            """,Integer.class,t.source().caseRef().toString(),t.version(),t.binding(),local,aggregate));
    }
    public String tradeAggregate(UUID ref,long version,String target,String id,String local){
        String r=new MarketingHrBundleReceipt(jdbc).aggregate(ref,version,target,MarketingHrBundleReceipt.Kind.TRADE_DRAFT,id,local);
        if(r==null)throw conflict();return r;
    }
    public String imageAggregate(UUID ref,long version,String target,UUID image,String local){
        return assetAggregate(ref,version,target,image,local,false);
    }
    public String directAggregate(UUID ref,long version,String target,UUID image,String local){
        return assetAggregate(ref,version,target,image,local,true);
    }
    private String assetAggregate(UUID ref,long version,String target,UUID id,String local,boolean direct){
        var v2=new MarketingHrBundleReceipt(jdbc).aggregate(ref,version,target,
                direct?MarketingHrBundleReceipt.Kind.DIRECT_SOURCE:MarketingHrBundleReceipt.Kind.PRIVATE_PNG,id.toString(),local);
        if(v2!=null)return v2;
        var rows=jdbc.queryForList("""
            SELECT m.domain_effect FROM marketing_hr_mixed_claim m
              JOIN marketing_hr_case_domain_receipt d ON d.case_ref=m.case_ref AND d.version_no=m.version_no
                AND d.domain_name='MARKETING' AND d.effect_name='EFFECTIVE' AND d.receipt_id=m.domain_effect
            WHERE m.case_ref=? AND m.version_no=? AND m.target_digest=? AND %s=? AND %s=?
            """.formatted(direct?"m.direct_uuid":"m.image_uuid",direct?"m.direct_effect":"m.image_effect"),
                String.class,ref.toString(),version,target,id.toString(),local);
        if(rows.size()>1)throw conflict();return rows.isEmpty()?local:rows.get(0);
    }
    private static void writable(String image,String draft,String right){
        if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
            ||image==null||draft==null||image.equals(draft)||!image.matches("[a-f0-9]{64}")||!draft.matches("[a-f0-9]{64}")
            ||(right!=null&&(!right.matches("[a-f0-9]{64}")||right.equals(image)||right.equals(draft))))throw conflict();
    }
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
