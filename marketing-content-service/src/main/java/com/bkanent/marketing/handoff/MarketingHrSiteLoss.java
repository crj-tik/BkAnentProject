package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.HrHandoffCompletionEvidence;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.digest;

/** 交接的是已生效的站内失权事项经办，不是作品、已有许可或真展示操作权。 */
final class MarketingHrSiteLoss {
    private final JdbcTemplate jdbc;
    private MarketingHrSuccessorMember successors;
    private MarketingHrDirectSourceEffect verifier;
    void bindSuccessor(MarketingHrDirectSourceEffect actual){this.successors=new MarketingHrSuccessorMember(jdbc);this.verifier=Objects.requireNonNull(actual);}
    private MarketingHrSuccessorMember.Head previous(Target t,String id,boolean historical){
        if(successors==null)return null;
        var base=successors.siteBase(id);if(base==null||base.ref().equals(t.source().caseRef())) return null;
        var p=historical&&successors.localForCase("SITE_LOSS",id,t)!=null?successors.previousOf(base,t):successors.current(base);
        if(p.holder()!=t.source().outgoing()||p.store()!=t.originalStore()||p.company()!=t.source().company())throw unavailable();
        verifier.verifyPreviousMember(p);return p;
    }
    MarketingHrSiteLoss(JdbcTemplate jdbc){this.jdbc=jdbc;}

    record Cut(List<String> apps,List<String> tasks,List<String> grants,List<Episode> losses){
        static final Cut NONE=new Cut(List.of(),List.of(),List.of(),List.of());
    }
    record Display(String application,String task,String display,long store) { }
    record Episode(String id,String display,long lossAt,long cutoff,Long withdrawn,Item item) { }

    Cut cut(Target t){return cut(t,false);}
    Cut cut(Target t,boolean verifiedQueueCoverage) {
        var rows=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
            SELECT o.application_id,o.application_task_id,d.display_id,o.original_store
            FROM marketing_v2_publication_site_origin o
            JOIN marketing_v2_publication_application a ON a.application_id=o.application_id
               AND a.company_id=o.company_id AND a.applicant_user_id=o.author_id AND a.state='ACCEPTED'
               AND BINARY SHA2(a.outcome_json,256)=BINARY o.accepted_sha256
            JOIN marketing_v2_publication_site_display d ON d.application_id=o.application_id
            JOIN marketing_workflow_draft_task w ON BINARY w.task_id=BINARY o.application_task_id
               AND w.action_name='marketing.publication.apply-v2' AND w.owner_user_id=o.author_id AND w.stage='DONE'
            WHERE o.author_id=? AND o.company_id=?
              AND (? OR NOT EXISTS (SELECT 1 FROM marketing_v2_publication_queue_attempt q WHERE q.application_id=o.application_id))
            ORDER BY o.application_id /* HR_PAGE */
            """,(r,n)->new Display(r.getString(1),r.getString(2),r.getString(3),r.getLong(4)),
                t.source().outgoing(),t.source().company(),verifiedQueueCoverage);
        if(rows.stream().anyMatch(x->x.store()!=t.originalStore()))throw unavailable();
        var grants=new TreeSet<String>();var items=new ArrayList<Episode>();
        for(var d:rows){
            com.bkanent.marketing.campaign.AcceptedPublicationSiteDisplay.requireKnownSiteLosses(jdbc,d.application(),t.source().company(),d.display());
            grants.addAll(jdbc.queryForList("""
                SELECT g.original_grant_id FROM marketing_v2_publication_site_material g
                WHERE g.display_id=? AND g.original_grant_id IS NOT NULL ORDER BY g.position_no
                """,String.class,d.display()));
            var open=jdbc.queryForList("""
                SELECT l.loss_id FROM marketing_v2_publication_site_loss l WHERE l.display_id=? AND l.withdrawn_ms IS NULL
                ORDER BY l.loss_id LIMIT 11
                """,String.class,d.display());
            for(var id:open)items.add(exact(t,id,false));
        }
        if(successors!=null)for(var id:successors.candidates("SITE_LOSS",t.source().outgoing(),"SELECT loss_id AS member FROM marketing_hr_site_loss_handler WHERE receiver_id=?")){
            var base=successors.siteBase(id);if(base==null)throw unavailable();
            var head=successors.current(base);verifier.verifyPreviousMember(head);
            if(head.holder()!=t.source().outgoing())continue;
            if(head.store()!=t.originalStore()||head.company()!=t.source().company())throw unavailable();
            var item=exact(t,id,false);if(item.withdrawn()==null){if(items.stream().anyMatch(x->x.id().equals(id)))throw conflict();items.add(item);}
        }
        if(items.stream().anyMatch(e->e.withdrawn()!=null))throw unavailable();
        return new Cut(rows.stream().map(Display::application).toList(),rows.stream().map(Display::task).toList(),
                List.copyOf(grants),items.stream().sorted(Comparator.comparing(e->e.item().opaqueRef())).toList());
    }

    Episode exact(Target t,String id,boolean lock) {return exact(t,id,lock,false);}
    Episode historical(Target t,String id) {return exact(t,id,false,true);}
    private Episode exact(Target t,String id,boolean lock,boolean historical) {
        var previous=previous(t,id,historical);
        long author=previous==null?t.source().outgoing():previous.author();
        var rows=jdbc.query("""
            SELECT l.display_id,l.loss_ms,l.cutoff_ms,l.withdrawn_ms,l.position_no,l.loss_grant_id,
              d.application_id,d.approval_id,d.publisher_id,d.shown_at_ms,o.author_id,o.original_broker,o.accepted_sha256,
              m.work_uuid,m.work_version,m.source_sha256,m.rendered_sha256
            FROM marketing_v2_publication_site_loss l
            JOIN marketing_v2_publication_site_material m ON m.display_id=l.display_id AND m.position_no=l.position_no
            JOIN marketing_v2_publication_site_display d ON d.display_id=l.display_id
            JOIN marketing_v2_publication_site_origin o ON o.application_id=d.application_id
            JOIN marketing_v2_publication_application a ON a.application_id=o.application_id AND a.state='ACCEPTED'
               AND a.company_id=o.company_id AND a.applicant_user_id=o.author_id
               AND BINARY SHA2(a.outcome_json,256)=BINARY o.accepted_sha256
            WHERE l.loss_id=? AND o.company_id=? AND o.author_id=? AND o.original_store=?
                 AND l.loss_ms>=d.shown_at_ms AND l.cutoff_ms=l.loss_ms
            """+(lock?" FOR UPDATE":""),(r,n)->{
                String alias=digest("marketing-hr-site-loss:item:v1\n"+HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore())+"\n"+id);
                var evidence=new StringJoiner("\n").add("marketing-hr-site-loss:version:v1").add(alias).add(id);
                for(int col:new int[]{1,2,3,5,6,7,8,9,10,11,12,13,14,15,16,17})
                    evidence.add(Objects.toString(r.getString(col),""));
                if(previous!=null)evidence.add(MarketingHrSuccessorMember.witness(previous));
                return new Episode(id,r.getString(1),r.getLong(2),r.getLong(3),r.getObject(4,Long.class),
                        new Item(alias,digest(evidence.toString())));
            },id,t.source().company(),author,t.originalStore());
        if(rows.size()!=1)throw unavailable();
        return rows.get(0);
    }

    String prepare(MarketingHrCaseWorkflow.WorkOrder order,UserSeal act,Episode expected){
        return prepareMember(MarketingHrNativeMemberOrder.legacy(order),act,expected);
    }
    String prepareMember(MarketingHrNativeMemberOrder order,UserSeal act,Episode expected){
        var t=order.target();var row=exact(t,expected.id(),true);
        // 已提交后上游真实撤回可以发生；只续原冻结项的经办事实，不把撤回改回生效。
        if(!(order.paged()?row.item().equals(expected.item()):row.equals(expected)&&row.withdrawn()==null)||act.recipientBroker()<=0)throw conflict();
        String p=prepared(t,act.recipientBroker(),order.approvedDecision(),row);
        var old=previous(t,row.id(),false);
        if(old!=null)successors.prepare(t,successors.siteBase(row.id()),old,row.item().versionDigest(),p,act.recipientBroker());
        return p;
    }

    String effective(MarketingHrCaseWorkflow.WorkOrder order,UserSeal act,MarketingHrBundleReceipt.Member member,String previous){
        return effectiveMember(MarketingHrNativeMemberOrder.legacy(order),act,member,previous);
    }
    String effectiveMember(MarketingHrNativeMemberOrder order,UserSeal act,MarketingHrBundleReceipt.Member member,String previous){
        var t=order.target();
        var known=successors==null?null:successors.localForCase("SITE_LOSS",member.id(),t);
        var row=exact(t,member.id(),true,known!=null);
        if(!row.item().versionDigest().equals(member.version())||!prepared(t,act.recipientBroker(),order.approvedDecision(),row).equals(previous)
                ||act.recipientBroker()<=0)throw conflict();
        String ref=t.source().caseRef().toString();
        String receipt=digest("marketing-hr-site-loss:effect:v1\n"+previous+"\n"+t.binding()+"\n"+row.cutoff());
        if(known!=null){if(!known.equals(receipt))throw conflict();return known;}
        var old=previous(t,row.id(),false);
        if(old!=null){
            successors.apply(t,successors.siteBase(row.id()),old,member.version(),previous,receipt,act.recipientBroker());
            return receipt;
        }
        jdbc.update("""
            INSERT INTO marketing_hr_site_loss_handler(loss_id,case_ref,case_version,target_digest,member_version,
                outgoing_id,receiver_id,receiver_broker,original_store,original_cutoff_ms,member_effect)
            VALUES(?,?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE loss_id=loss_id
            """,row.id(),ref,t.version(),t.binding(),member.version(),t.source().outgoing(),t.source().receiver(),
                act.recipientBroker(),t.originalStore(),row.cutoff(),receipt);
        var matched=jdbc.queryForList("""
            SELECT member_effect FROM marketing_hr_site_loss_handler
            WHERE loss_id=? AND case_ref=? AND case_version=? AND target_digest=? AND member_version=?
              AND outgoing_id=? AND receiver_id=? AND receiver_broker=? AND original_store=? AND original_cutoff_ms=?
            FOR UPDATE
            """,String.class,row.id(),ref,t.version(),t.binding(),member.version(),t.source().outgoing(),t.source().receiver(),
                act.recipientBroker(),t.originalStore(),row.cutoff());
        if(!matched.equals(List.of(receipt)))throw conflict();
        return receipt;
    }

    private static String prepared(Target t,long broker,String decision,Episode e){
        return digest("marketing-hr-site-loss:prepare:v1\n"+t.binding()+"\n"+decision+"\n"+broker+"\n"+e.item().versionDigest());
    }
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
