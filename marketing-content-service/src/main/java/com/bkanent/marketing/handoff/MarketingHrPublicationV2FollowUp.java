package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.marketing.campaign.PublicationFollowUpEvidence;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.digest;

/** 同案只交站内跟进；发布申请、原部门与 MQ 台账不写、不重新领取。 */
final class MarketingHrPublicationV2FollowUp {
    private static final String KIND="V2_PUBLICATION";
    private final JdbcTemplate jdbc;
    private final PublicationFollowUpEvidence facts;
    private final MarketingHrDirectSourceEffect verifier;
    MarketingHrPublicationV2FollowUp(JdbcTemplate jdbc,com.fasterxml.jackson.databind.ObjectMapper json,MarketingHrDirectSourceEffect verifier){
        this.jdbc=jdbc;this.facts=new PublicationFollowUpEvidence(jdbc,json);this.verifier=verifier;
    }
    record Cut(List<String> applications,List<String> tasks,List<String> grants,List<Work> open){
        static final Cut NONE=new Cut(List.of(),List.of(),List.of(),List.of());
    }
    record Work(String id,Item item){}
    private record Row(MarketingHrSuccessorMember.Head head,long outgoing,String previous){}
    private record History(List<Row> edges){Row last(){return edges.isEmpty()?null:edges.get(edges.size()-1);}}
    Cut cut(Target t){
        long me=t.source().outgoing();
        var rows=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
              SELECT application_id,state,company_id FROM marketing_v2_publication_application
              WHERE applicant_user_id=? ORDER BY application_id /* HR_PAGE */
              """,(r,n)->List.of(r.getString(1),r.getString(2),Long.toString(r.getLong(3))),me);
        var roots=new TreeSet<String>();var tasks=new TreeSet<String>();var grants=new TreeSet<String>();
        var current=new TreeMap<String,Work>();var original=new HashSet<String>();
        for(var row:rows){
            var id=row.get(0);
            if(!Long.toString(t.source().company()).equals(row.get(2))||!original.add(id))throw unavailable();
            if("RETURNED_TO_DRAFT".equals(row.get(1))){
                roots.add(id);tasks.add(facts.returnedTask(id,me,t.source().company()));
                continue;
            }
            if(!"ACCEPTED".equals(row.get(1)))throw unavailable();
            var o=facts.origin(id);
            var h=history(o,null);
            var q=facts.queue(o);
            roots.add(id);tasks.add(o.task());grants.addAll(o.grants());
            if(o.store()!=t.originalStore()||holder(o,h)!=me)continue;
            if(q.open())current.put(id,work(t,o,q,h));
        }
        var inherited=com.bkanent.common.authz.HrHandoffJdbcPages.list(jdbc,"""
                SELECT DISTINCT application_id FROM marketing_hr_v2_publication_handler
                WHERE receiver_id=? ORDER BY application_id /* HR_PAGE */
                """,String.class,me);
        for(var id:inherited){
            if(original.contains(id))continue;
            var o=facts.origin(id);var h=history(o,null);
            if(h.last()==null||o.company()!=t.source().company())throw unavailable();
            if(holder(o,h)!=me)continue;
            if(o.store()!=t.originalStore())throw unavailable();
            var q=facts.queue(o);if(q.open())current.put(id,work(t,o,q,h));
        }
        return new Cut(List.copyOf(roots),List.copyOf(tasks),List.copyOf(grants),current.values().stream()
                .sorted(Comparator.comparing(x->x.item().opaqueRef())).toList());
    }
    Work currentPage(Target t,String id){
        var origin=facts.origin(id);var current=history(origin,null);var q=facts.queue(origin);
        if(holder(origin,current)!=t.source().outgoing()||origin.store()!=t.originalStore()
                ||origin.company()!=t.source().company()||!q.open())throw conflict();
        return work(t,origin,q,current);
    }
    String prepare(MarketingHrCaseWorkflow.WorkOrder order,UserSeal act,Work member){
        var t=order.target();var o=facts.origin(member.id());var h=history(o,null);var q=facts.queue(o);
        if(holder(o,h)!=t.source().outgoing()||o.store()!=t.originalStore()||o.company()!=t.source().company()
                ||act.recipientBroker()<1||!q.open()||!work(t,o,q,h).equals(member))throw conflict();
        return prepared(t,order.approvedDecision(),act.recipientBroker(),o,member.item().versionDigest(),h);
    }
    String prepareCommittedMember(MarketingHrNativeMemberOrder order,UserSeal act,MarketingHrBundleReceipt.Member m){
        if(!order.paged())throw conflict();
        var t=order.target();var o=facts.origin(m.id());var h=history(o,t);
        if(holder(o,h)!=t.source().outgoing()||o.store()!=t.originalStore()||o.company()!=t.source().company()||act.recipientBroker()<1)throw conflict();
        // 只恢复已经提交的原站内未结工作身份；真实队列后来正常落账不由此重发。
        return prepared(t,order.approvedDecision(),act.recipientBroker(),o,m.version(),h);
    }
    String effective(MarketingHrCaseWorkflow.WorkOrder order,UserSeal act,MarketingHrBundleReceipt.Member m,String p){
        return effectiveMember(MarketingHrNativeMemberOrder.legacy(order),act,m,p);
    }
    String effectiveMember(MarketingHrNativeMemberOrder order,UserSeal act,MarketingHrBundleReceipt.Member m,String p){
        var t=order.target();var o=facts.origin(m.id());var h=history(o,t);
        if(holder(o,h)!=t.source().outgoing()||o.store()!=t.originalStore()||o.company()!=t.source().company()
                ||act.recipientBroker()<1||!prepared(t,order.approvedDecision(),act.recipientBroker(),o,m.version(),h).equals(p))throw conflict();
        // 中央提交后只恢复真准备里的经办；部门原键允许继续真实落回执，不被生效重跑阻断，也不由此重发。
        var previous=h.last()==null?o.immutable():h.last().head().local();
        long generation=h.edges().size()+1L;
        String effect=digest("marketing-v2-hr-effective:v1\n"+p+"\n"+t.binding());
        var args=new Object[]{o.id(),generation,t.source().caseRef().toString(),t.version(),t.binding(),m.version(),o.company(),o.store(),
                o.author(),t.source().outgoing(),t.source().receiver(),act.recipientBroker(),o.immutable(),previous,p,effect};
        jdbc.update("""
                INSERT INTO marketing_hr_v2_publication_handler(application_id,generation,case_ref,case_version,target_digest,member_version,
                       company_id,original_store,author_id,outgoing_id,receiver_id,receiver_broker,origin_digest,predecessor,member_prepare,member_effect)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE application_id=application_id
                """,args);
        if(!jdbc.queryForList("""
                SELECT member_effect FROM marketing_hr_v2_publication_handler WHERE application_id=? AND generation=? AND case_ref=?
                  AND case_version=? AND target_digest=? AND member_version=? AND company_id=? AND original_store=? AND author_id=?
                  AND outgoing_id=? AND receiver_id=? AND receiver_broker=? AND origin_digest=? AND predecessor=? AND member_prepare=? AND member_effect=?
                """,String.class,args).equals(List.of(effect)))throw conflict();
        return effect;
    }
    List<MarketingHrCaseWorkflow.StationResource> links(Target t,long actor,long broker,List<MarketingHrCaseWorkflow.ManifestItem> archive){
        var ids=com.bkanent.common.authz.HrHandoffJdbcPages.list(jdbc,"""
                SELECT application_id FROM marketing_hr_v2_publication_handler WHERE case_ref=? AND case_version=? AND target_digest=?
                 ORDER BY application_id /* HR_PAGE */
                """,String.class,t.source().caseRef().toString(),t.version(),t.binding());
        var bundle=new MarketingHrBundleReceipt(jdbc);
        if(bundle.present(t)&&bundle.entries(t,false).stream().filter(e->e.member().kind()==
                MarketingHrBundleReceipt.Kind.V2_PUBLICATION).count()!=ids.size())throw conflict();
        var answer=new ArrayList<MarketingHrCaseWorkflow.StationResource>();
        for(var id:ids){
            var o=facts.origin(id);var cur=history(o,null).last();
            if(cur==null||o.company()!=t.source().company()||o.store()!=t.originalStore())throw conflict();
            var head=cur.head();
            if(!head.ref().equals(t.source().caseRef())||head.version()!=t.version())continue;
            if(!head.target().equals(t.binding())||head.holder()!=actor||head.broker()!=broker)throw conflict();
            var alias=alias(t,o);
            if(archive.stream().filter(i->i.family()==Family.MARKETING_CONFIRM&&i.itemRef().equals(alias)
                    &&i.versionDigest().equals(head.sourceVersion())).count()!=1)throw conflict();
            var q=facts.queue(o);
            if(!q.open())continue; // 确切 ACK 或已有新受理替代只读留历史；不凭 ACK 造一个展示待办。
            var input=queueSummary(q);input.put("currentHandlerIsCaller",true);
            answer.add(new MarketingHrCaseWorkflow.StationResource(alias,"V2_PUBLICATION_ORIGINAL_READ_ONLY",
                    "/marketing/handoff/cases/"+t.source().caseRef()+"/versions/"+t.version()+"/participant-list?handoff=hr&view=work",
                    Map.copyOf(input)));
        }
        return List.copyOf(answer);
    }
    Map<String,Object> siteQueue(Target t,String application){
        var o=facts.origin(application);
        if(o.store()!=t.originalStore()||o.company()!=t.source().company())throw conflict();
        // 调用方已核实此失权事项确切由当前本人经办；这里只附原队列的站内事实。
        return Map.copyOf(queueSummary(facts.queue(o)));
    }
    private static TreeMap<String,Object> queueSummary(PublicationFollowUpEvidence.Queue q){
        var input=new TreeMap<String,Object>();input.put("status",q.state());input.put("externalPublished",false);
        if(q.key()!=null){
            input.put("originalMessageKey",q.key());input.put("originalReceiptId",q.receipt());
            input.put("originalDeadline",Instant.ofEpochMilli(q.deadline()).toString());
        }
        return input;
    }
    private History history(PublicationFollowUpEvidence.Origin o,Target ignoreReplay){
        var rows=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
                SELECT h.case_ref,h.case_version,h.target_digest,h.member_effect,h.member_version,h.company_id,h.original_store,h.author_id,
                       h.receiver_id,h.receiver_broker,h.origin_digest,h.generation,h.outgoing_id,h.predecessor
                FROM marketing_hr_v2_publication_handler h JOIN marketing_hr_handoff_request r ON r.case_ref=h.case_ref
                  AND r.company_id=h.company_id AND r.outgoing_user_id=h.outgoing_id AND r.proposed_receiver_user_id=h.receiver_id
                JOIN %s m ON m.case_ref=h.case_ref AND m.version_no=h.case_version AND m.member_kind='V2_PUBLICATION'
                  AND m.member_id=h.application_id AND m.member_version=h.member_version AND m.member_prepare=h.member_prepare AND m.member_effect=h.member_effect
                WHERE h.application_id=? ORDER BY h.generation /* HR_PAGE */
                """.formatted(MarketingHrPagedReceipt.memberRelation(jdbc)),(r,n)->new Row(new MarketingHrSuccessorMember.Head(KIND,o.id(),UUID.fromString(r.getString(1)),r.getLong(2),r.getString(3),
                    r.getString(4),r.getString(5),r.getLong(6),r.getLong(7),r.getLong(8),r.getLong(9),r.getLong(10),r.getString(11),r.getLong(12)),
                    r.getLong(13),r.getString(14)),o.id());
        var count=jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_v2_publication_handler WHERE application_id=?",Integer.class,o.id());
        if(rows.size()>64||count==null||count!=rows.size())throw conflict();
        var previous=o.immutable();long who=o.author();long generation=0;var out=new ArrayList<Row>();
        for(var r:rows){
            var p=r.head();
            if(p.generation()!=++generation||r.outgoing()!=who||p.holder()==who||p.company()!=o.company()||p.store()!=o.store()
                    ||p.author()!=o.author()||!p.evidence().equals(o.immutable())||!previous.equals(r.previous()))throw conflict();
            if(ignoreReplay!=null&&p.ref().equals(ignoreReplay.source().caseRef())){
                if(p.version()!=ignoreReplay.version()||!p.target().equals(ignoreReplay.binding())||generation!=rows.size())throw conflict();
                break;
            }
            verifier.verifyPreviousMember(p);
            who=p.holder();previous=p.local();out.add(r);
        }
        return new History(List.copyOf(out));
    }
    private static Work work(Target t,PublicationFollowUpEvidence.Origin o,PublicationFollowUpEvidence.Queue q,History h){
        String alias=alias(t,o);
        return new Work(o.id(),new Item(alias,digest(String.join("\n","marketing-v2-hr-item:v1",alias,o.immutable(),q.immutable(),
                h.last()==null?"ORIGIN":MarketingHrSuccessorMember.witness(h.last().head())))));
    }
    private static String alias(Target t,PublicationFollowUpEvidence.Origin o){
        return digest("marketing-v2-hr-alias:v1\n"+HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore())+"\n"+o.id());
    }
    private static long holder(PublicationFollowUpEvidence.Origin o,History h){return h.last()==null?o.author():h.last().head().holder();}
    private static String prepared(Target t,String decision,long broker,PublicationFollowUpEvidence.Origin o,String v,History h){
        return digest(String.join("\n","marketing-v2-hr-prepare:v1",t.binding(),decision,Long.toString(broker),o.id(),v,o.immutable(),
                h.last()==null?"ORIGIN":MarketingHrSuccessorMember.witness(h.last().head())));
    }
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
