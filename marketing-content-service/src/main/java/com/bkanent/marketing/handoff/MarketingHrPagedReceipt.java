package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 每个真实营销资源仅处分一次。原素材/权利两个清单成员只关联该同一真实效果。 */
final class MarketingHrPagedReceipt {
    private final JdbcTemplate jdbc;
    MarketingHrPagedReceipt(JdbcTemplate jdbc){this.jdbc=Objects.requireNonNull(jdbc);}
    record Resource(MarketingHrBundleReceipt.Entry entry,Long revision,String firstItem){}
    private record Scope(String target,long originalCount,String effect){}
    Resource resource(Target t,MarketingHrBundleReceipt.Member key){
        writable();var rows=jdbc.query("""
              SELECT member_version,member_prepare,member_effect,original_revision,first_item_ref
              FROM marketing_hr_paged_resource WHERE case_ref=? AND version_no=? AND resource_kind=? AND resource_id=? FOR UPDATE
              """,(r,n)->new Resource(new MarketingHrBundleReceipt.Entry(new MarketingHrBundleReceipt.Member(key.kind(),key.id(),r.getString(1)),
                    r.getString(2),r.getString(3)),r.getObject(4,Long.class),r.getString(5)),
                    ref(t),t.version(),key.kind().name(),key.id());
        if(rows.size()>1||!rows.isEmpty()&&!rows.get(0).entry().member().equals(key))throw conflict();
        return rows.isEmpty()?null:rows.get(0);
    }
    Resource record(Target t,Item original,MarketingHrBundleReceipt.Entry actual,Long revision){
        writable();if(original==null||actual==null||!hash(actual.prepared())||!hash(actual.effective()))throw conflict();
        var m=actual.member();
        one("INSERT INTO marketing_hr_paged_resource(case_ref,version_no,resource_kind,resource_id,member_version,member_prepare,member_effect,original_revision,first_item_ref) VALUES(?,?,?,?,?,?,?,?,?)",
                ref(t),t.version(),m.kind().name(),m.id(),m.version(),actual.prepared(),actual.effective(),revision,original.opaqueRef());
        return new Resource(actual,revision,original.opaqueRef());
    }
    HrHandoffCommittedPageJournal.ItemEffect member(Target t,Item item,Resource actual){
        writable();var m=actual.entry().member();
        String effect=pageEffect(t.binding(),item,m,actual.entry().effective());
        one("INSERT INTO marketing_hr_paged_member(case_ref,version_no,item_ref,item_version,resource_kind,resource_id,page_effect) VALUES(?,?,?,?,?,?,?)",
                ref(t),t.version(),item.opaqueRef(),item.versionDigest(),m.kind().name(),m.id(),effect);
        return new HrHandoffCommittedPageJournal.ItemEffect(item,effect);
    }
    void complete(HrHandoffCommittedPageRpc.Command q,String effect){
        writable();var t=q.target();var s=scope(t.source().caseRef(),t.version(),t.binding());
        if(s==null||!effect.equals(s.effect()))throw conflict();
        Long members=jdbc.queryForObject("""
              SELECT COUNT(*) FROM marketing_hr_paged_member p JOIN hr_committed_member i
                 ON i.case_ref=p.case_ref AND i.version_no=p.version_no AND i.item_ref=p.item_ref AND i.item_version=p.item_version AND i.effect_receipt=p.page_effect
              WHERE p.case_ref=? AND p.version_no=?
              """,Long.class,ref(t),t.version());
        Long resourceWithoutMember=jdbc.queryForObject("""
              SELECT COUNT(*) FROM marketing_hr_paged_resource r WHERE r.case_ref=? AND r.version_no=? AND NOT EXISTS(
                 SELECT 1 FROM marketing_hr_paged_member p WHERE p.case_ref=r.case_ref AND p.version_no=r.version_no
                    AND p.item_ref=r.first_item_ref AND p.resource_kind=r.resource_kind AND p.resource_id=r.resource_id)
              """,Long.class,ref(t),t.version());
        if(!Objects.equals(members,s.originalCount())||!Long.valueOf(0).equals(resourceWithoutMember))throw conflict();
        // 初次已成交素材旧稿指针需要真整域效果号；在末页同事务按先前实际逐件核验记录批量落旧域指针。
        Long trade=jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_paged_resource WHERE case_ref=? AND version_no=? AND resource_kind='TRADE_DRAFT'",Long.class,ref(t),t.version());
        if(trade!=null&&trade>0){
            jdbc.update("""
                INSERT INTO marketing_hr_trade_draft_handler(old_draft_id,old_revision,case_ref,case_version,manifest_digest,target_digest,
                    company_id,original_store,outgoing_user_id,receiver_user_id,receiver_broker_id,domain_receipt)
                SELECT r.resource_id,r.original_revision,r.case_ref,r.version_no,?,?,?,?,?,?,?,?
                   FROM marketing_hr_paged_resource r JOIN marketing_hr_trade_draft_store_origin o
                      ON o.draft_id=r.resource_id AND o.revision_no=r.original_revision AND o.company_id=? AND o.store_id=? AND o.author_user_id=?
                   JOIN marketing_trade_draft d ON d.draft_id=o.draft_id AND d.current_revision=o.revision_no AND d.actor_user_id=o.author_user_id
                  WHERE r.case_ref=? AND r.version_no=? AND r.resource_kind='TRADE_DRAFT'
                    AND NOT EXISTS(SELECT 1 FROM marketing_hr_successor_transition h WHERE h.case_ref=r.case_ref AND h.case_version=r.version_no
                       AND h.resource_kind='TRADE_DRAFT' AND h.resource_id=r.resource_id AND h.member_effect=r.member_effect)
                """,t.manifestDigest(),t.binding(),t.source().company(),t.originalStore(),t.source().outgoing(),t.source().receiver(),q.activation().recipientBroker(),effect,
                    t.source().company(),t.originalStore(),t.source().outgoing(),ref(t),t.version());
            var actual=jdbc.queryForObject("""
                 SELECT COUNT(*) FROM marketing_hr_paged_resource r WHERE r.case_ref=? AND r.version_no=? AND r.resource_kind='TRADE_DRAFT' AND
                 (EXISTS(SELECT 1 FROM marketing_hr_trade_draft_handler h WHERE h.old_draft_id=r.resource_id AND h.old_revision=r.original_revision
                    AND h.case_ref=r.case_ref AND h.case_version=r.version_no AND h.target_digest=? AND h.receiver_user_id=? AND h.receiver_broker_id=? AND h.domain_receipt=?)
                  OR EXISTS(SELECT 1 FROM marketing_hr_successor_transition h WHERE h.case_ref=r.case_ref AND h.case_version=r.version_no
                    AND h.resource_kind='TRADE_DRAFT' AND h.resource_id=r.resource_id AND h.target_digest=? AND h.receiver_user=? AND h.receiver_broker=? AND h.member_effect=r.member_effect))
                 """,Long.class,ref(t),t.version(),t.binding(),t.source().receiver(),q.activation().recipientBroker(),effect,
                    t.binding(),t.source().receiver(),q.activation().recipientBroker());
            if(!trade.equals(actual))throw conflict();
        }

    }
    boolean present(Target t){return scope(t.source().caseRef(),t.version(),t.binding())!=null;}
    List<MarketingHrBundleReceipt.Entry> entries(Target t){
        var s=scope(t.source().caseRef(),t.version(),t.binding());if(s==null||!hash(s.effect()))throw conflict();
        return entries(t.source().caseRef(),t.version());
    }
    private List<MarketingHrBundleReceipt.Entry> entries(UUID ref,long version){
        return HrHandoffJdbcPages.query(jdbc,"""
              SELECT resource_kind,resource_id,member_version,member_prepare,member_effect FROM marketing_hr_paged_resource
                WHERE case_ref=? AND version_no=? ORDER BY resource_kind,resource_id /* HR_PAGE */
              """,(r,n)->new MarketingHrBundleReceipt.Entry(new MarketingHrBundleReceipt.Member(MarketingHrBundleReceipt.Kind.valueOf(r.getString(1)),
                 r.getString(2),r.getString(3)),r.getString(4),r.getString(5)),ref.toString(),version);
    }
    String aggregate(UUID ref,long version,String target,MarketingHrBundleReceipt.Kind kind,String id,String local){
        var s=scope(ref,version,target);if(s==null)return null;if(!hash(s.effect()))throw conflict();
        var exact=jdbc.query("""
                SELECT resource_id,member_version,member_effect,first_item_ref FROM marketing_hr_paged_resource
                WHERE case_ref=? AND version_no=? AND resource_kind=? AND (? IS NULL OR resource_id=?) AND member_effect=?
                """,(r,n)->List.of(r.getString(1),r.getString(2),r.getString(3),r.getString(4)),ref.toString(),version,kind.name(),id,id,local);
        if(exact.size()!=1)throw conflict();var x=exact.get(0);var member=new MarketingHrBundleReceipt.Member(kind,x.get(0),x.get(1));
        var mappings=jdbc.query("""
               SELECT p.item_ref,p.item_version,p.page_effect FROM marketing_hr_paged_member p JOIN hr_committed_member i
                 ON i.case_ref=p.case_ref AND i.version_no=p.version_no AND i.item_ref=p.item_ref AND i.item_version=p.item_version AND i.effect_receipt=p.page_effect
               WHERE p.case_ref=? AND p.version_no=? AND p.resource_kind=? AND p.resource_id=? ORDER BY p.item_ref
               """,(r,n)->List.of(r.getString(1),r.getString(2),r.getString(3)),ref.toString(),version,kind.name(),member.id());
        if(mappings.isEmpty()||mappings.stream().noneMatch(a->a.get(0).equals(x.get(3)))
                ||mappings.stream().anyMatch(a->!pageEffect(target,new Item(a.get(0),a.get(1)),member,local).equals(a.get(2))))throw conflict();
        var actual=jdbc.queryForList("""
               SELECT d.receipt_id FROM marketing_hr_case_domain_receipt d JOIN marketing_hr_case_version v
                  ON v.case_ref=d.case_ref AND v.version_no=d.version_no AND v.phase='COMPLETE'
               WHERE d.case_ref=? AND d.version_no=? AND d.domain_name='MARKETING' AND d.effect_name='EFFECTIVE'
               """,String.class,ref.toString(),version);
        if(!actual.equals(List.of(s.effect())))throw conflict();
        return s.effect();
    }
    private Scope scope(UUID ref,long version,String target){
        if(!installed())return null; // 老制品已完成记录仍按旧真实表；新表存在时异常不得降级。
        var rows=jdbc.query("""
            SELECT target_digest,item_count,effect_receipt FROM hr_committed_scope WHERE case_ref=? AND version_no=? AND domain_name='MARKETING'
            """,(r,n)->new Scope(r.getString(1),r.getLong(2),r.getString(3)),ref.toString(),version);
        if(rows.size()>1||!rows.isEmpty()&&!rows.get(0).target().equals(target))throw conflict();
        return rows.isEmpty()?null:rows.get(0);
    }
    static String memberRelation(JdbcTemplate jdbc){
        if(!new MarketingHrPagedReceipt(jdbc).installed())return "marketing_hr_bundle_member";
        return "(SELECT case_ref,version_no,member_kind,member_id,member_version,member_prepare,member_effect FROM marketing_hr_bundle_member UNION ALL "
                +"SELECT case_ref,version_no,resource_kind,resource_id,member_version,member_prepare,member_effect FROM marketing_hr_paged_resource)";
    }
    private boolean installed(){
        return Boolean.TRUE.equals(jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>) c->{
            for(String name:List.of("marketing_hr_paged_resource","MARKETING_HR_PAGED_RESOURCE"))
                try(var r=c.getMetaData().getTables(c.getCatalog(),null,name,new String[]{"TABLE","BASE TABLE"})){
                    while(r.next())if("marketing_hr_paged_resource".equalsIgnoreCase(r.getString("TABLE_NAME")))return true;
                }
            return false;
        }));
    }
    private static String pageEffect(String target,Item item,MarketingHrBundleReceipt.Member member,String actual){
        return digest("marketing-hr-paged-resource-effect:v1\n"+target+"\n"+item.opaqueRef()+":"+item.versionDigest()
            +"\n"+member.key()+"\n"+member.version()+"\n"+actual);
    }
    private static String ref(Target t){return t.source().caseRef().toString();}
    private static boolean hash(String s){return s!=null&&s.matches("[0-9a-f]{64}");}
    private void one(String sql,Object... args){if(jdbc.update(sql,args)!=1)throw conflict();}
    private static void writable(){if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly())throw conflict();}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
