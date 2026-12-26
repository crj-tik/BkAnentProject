package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.HrHandoffCompletionEvidence;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.Target;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 多成员与原业务写入共用同一事务；签收已冻结全量，不用单件回执代替营销域整版。 */
final class MarketingHrBundleReceipt {
    enum Kind { PRIVATE_PNG, DIRECT_SOURCE, STORE_DRAFT, TRADE_DRAFT, SITE_LOSS, V2_PUBLICATION }
    record Member(Kind kind,String id,String version) {
        Member {
            if(kind==null||id==null||!id.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")||!hash(version))throw conflict();
        }
        String key(){return kind.name()+":"+id;}
    }
    record Entry(Member member,String prepared,String effective) { }
    record Head(String target,String source,String approved,String prepared,String effective) { }
    record Snapshot(Head head,List<Entry> entries) { }
    private final JdbcTemplate jdbc;
    MarketingHrBundleReceipt(JdbcTemplate jdbc) { this.jdbc=Objects.requireNonNull(jdbc); }

    static List<Member> sorted(Collection<Member> members) {
        if(members.isEmpty())throw conflict();
        var canonical=new TreeMap<String,Member>();
        for(var member:members)if(canonical.put(member.key(),member)!=null)throw conflict();
        return List.copyOf(canonical.values());
    }

    boolean present(Target t) {
        var rows=jdbc.queryForList("""
            SELECT target_digest FROM marketing_hr_bundle_claim WHERE case_ref=? AND version_no=?
            """,String.class,ref(t),t.version());
        if(rows.size()>1||!rows.isEmpty()&&!rows.get(0).equals(t.binding()))throw conflict();
        return !rows.isEmpty()||new MarketingHrPagedReceipt(jdbc).present(t);
    }

    Snapshot lock(Target t,String source,String approved,String exactPrepared) {
        requireTx();
        var heads=jdbc.query("""
            SELECT target_digest,source_digest,approved_digest,domain_prepare,domain_effect
              FROM marketing_hr_bundle_claim WHERE case_ref=? AND version_no=? FOR UPDATE
            """,(r,n)->new Head(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5)),ref(t),t.version());
        if(heads.isEmpty())return null;
        if(heads.size()!=1)throw conflict();
        var h=heads.get(0);
        if(!h.target().equals(t.binding())||!h.source().equals(source)
            ||approved!=null&&!h.approved().equals(approved)
            ||exactPrepared!=null&&!h.prepared().equals(exactPrepared))throw conflict();
        var e=entries(t,true);
        if(e.isEmpty()||!h.prepared().equals(prepared(t,source,h.approved(),e))
             ||h.effective()!=null&&!h.effective().equals(effect(h.prepared(),e))
             ||h.effective()==null&&e.stream().anyMatch(x->x.effective()!=null))throw conflict();
        return new Snapshot(h,e);
    }

    List<Entry> entries(Target t,boolean lock) {
        var old=entries(ref(t),t.version(),lock);
        if(!old.isEmpty())return old;
        var paged=new MarketingHrPagedReceipt(jdbc);
        return paged.present(t)?paged.entries(t):old;
    }

    private List<Entry> entries(String ref,long version,boolean lock) {
        return com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
            SELECT member_kind,member_id,member_version,member_prepare,member_effect
              FROM marketing_hr_bundle_member WHERE case_ref=? AND version_no=?
              ORDER BY member_kind,member_id /* HR_PAGE */
            """+(lock?" FOR UPDATE":""),(r,n)->new Entry(new Member(Kind.valueOf(r.getString(1)),r.getString(2),r.getString(3)),r.getString(4),r.getString(5)),ref,version);
    }

    String prepare(Target t,String source,String approval,List<Entry> fresh,Snapshot old) {
        requireTx();
        String receipt=prepared(t,source,approval,fresh);
        if(old!=null){
            if(old.head().effective()!=null||!old.head().prepared().equals(receipt)||!old.entries().equals(fresh))throw conflict();
            return receipt;
        }
        one(jdbc.update("""
            INSERT INTO marketing_hr_bundle_claim(case_ref,version_no,target_digest,source_digest,approved_digest,domain_prepare)
            VALUES(?,?,?,?,?,?)
            """,ref(t),t.version(),t.binding(),source,approval,receipt));
        for(var row:fresh){
            var m=row.member();
            one(jdbc.update("""
                INSERT INTO marketing_hr_bundle_member(case_ref,version_no,member_kind,member_id,member_version,member_prepare)
                VALUES(?,?,?,?,?,?)
                """,ref(t),t.version(),m.kind().name(),m.id(),m.version(),row.prepared()));
        }
        return receipt;
    }

    String apply(Target t,Snapshot old,List<Entry> fresh){
        requireTx();
        if(old==null||!Objects.equals(old.entries().stream().map(e->List.of(e.member(),e.prepared())).toList(),
                fresh.stream().map(e->List.of(e.member(),e.prepared())).toList()))throw conflict();
        String receipt=effect(old.head().prepared(),fresh);
        if(old.head().effective()!=null){
            if(!old.head().effective().equals(receipt)||!old.entries().equals(fresh))throw conflict();
            return receipt;
        }
        for(var row:fresh){
            var m=row.member();
            one(jdbc.update("""
                UPDATE marketing_hr_bundle_member SET member_effect=? WHERE case_ref=? AND version_no=?
                    AND member_kind=? AND member_id=? AND member_version=? AND member_prepare=? AND member_effect IS NULL
                """,row.effective(),ref(t),t.version(),m.kind().name(),m.id(),m.version(),row.prepared()));
        }
        one(jdbc.update("""
            UPDATE marketing_hr_bundle_claim SET domain_effect=? WHERE case_ref=? AND version_no=?
                AND target_digest=? AND domain_prepare=? AND domain_effect IS NULL
            """,receipt,ref(t),t.version(),t.binding(),old.head().prepared()));
        return receipt;
    }

    /** 有 v2 整版却不含此物理成员必须拒绝；只有完全没有 v2 才允许主调用者核 v1。 */
    String aggregate(UUID ref,long version,String target,Kind kind,String id,String local) {
        var head=jdbc.query("""
            SELECT target_digest,source_digest,approved_digest,domain_prepare,domain_effect
              FROM marketing_hr_bundle_claim WHERE case_ref=? AND version_no=?
            """,(r,n)->new Head(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5)),ref.toString(),version);
        if(head.isEmpty())return new MarketingHrPagedReceipt(jdbc).aggregate(ref,version,target,kind,id,local);
        if(head.size()!=1)throw conflict();
        var h=head.get(0);
        if(!target.equals(h.target())||!hash(h.source())||!hash(h.approved())||!hash(h.prepared())||!hash(h.effective()))throw conflict();
        var all=entries(ref.toString(),version,false);
        // 同一整版的任一物理成员缺失/篡改时，两人都不能凭一条本地效果或旧形状收据获得私图。
        if(!h.prepared().equals(prepared(target,h.source(),h.approved(),all))
                ||!h.effective().equals(effect(h.prepared(),all))
                ||all.stream().filter(e->e.member().kind()==kind&&(id==null||id.equals(e.member().id()))&&local.equals(e.effective())).count()!=1)
            throw conflict();
        var central=jdbc.queryForList("""
            SELECT receipt_id FROM marketing_hr_case_domain_receipt WHERE case_ref=? AND version_no=?
              AND domain_name='MARKETING' AND effect_name='EFFECTIVE'
            """,String.class,ref.toString(),version);
        if(!central.equals(List.of(h.effective())))throw conflict();
        return h.effective();
    }

    private static String prepared(Target t,String source,String approval,List<Entry> e){return prepared(t.binding(),source,approval,e);}

    private static String prepared(String binding,String source,String approval,List<Entry> e){
        requireUnique(e,false);
        return HrHandoffCompletionEvidence.digest(String.join("\n","marketing-hr-bundle-prepare:v2",binding,source,approval,
                String.join("\n",e.stream().map(r->r.member().key()+":"+r.member().version()+":"+r.prepared()).toList())));
    }
    private static String effect(String parent,List<Entry> e) {
        requireUnique(e,true);
        return HrHandoffCompletionEvidence.digest(String.join("\n","marketing-hr-bundle-effective:v2",parent,
                String.join("\n",e.stream().map(r->r.member().key()+":"+r.effective()).toList())));
    }
    private static void requireUnique(List<Entry> e,boolean effective){
        var members=e.stream().map(Entry::member).toList();
        if(!sorted(members).equals(members)||e.stream().anyMatch(x->!hash(x.prepared())||effective&&!hash(x.effective()))
             ||new HashSet<>(e.stream().map(Entry::prepared).toList()).size()!=e.size()
             ||effective&&new HashSet<>(e.stream().map(Entry::effective).toList()).size()!=e.size())throw conflict();
    }
    private static void requireTx(){
        if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
            ||!Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE).equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel()))throw conflict();
    }
    private static boolean hash(String x){return x!=null&&x.matches("[0-9a-f]{64}");}
    private static String ref(Target t){return t.source().caseRef().toString();}
    private static void one(int n){if(n!=1)throw conflict();}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
