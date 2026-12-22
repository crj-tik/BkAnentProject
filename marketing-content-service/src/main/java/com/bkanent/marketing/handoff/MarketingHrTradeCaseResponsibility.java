package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 原来只保存、未送审的成交稿。已含审批或用权的另一族证据未齐，不能从全量里扣除。 */
final class MarketingHrTradeCaseResponsibility {
    private final JdbcTemplate jdbc;
    private final com.bkanent.marketing.campaign.MarketingHrInternalCaseMq mq;
    MarketingHrTradeCaseResponsibility(JdbcTemplate jdbc){this(jdbc,null);}
    MarketingHrTradeCaseResponsibility(JdbcTemplate jdbc,com.bkanent.marketing.campaign.MarketingHrInternalCaseMq mq){
        this.jdbc=Objects.requireNonNull(jdbc);this.mq=mq;
    }
    record Draft(String id,long revision,long listing,long listingVersion,String basis,Item item,HrHandoffStoreDraftJoin.Link link) { }
    private record Original(String id,long revision,String listing,String listingVersion,String basis,byte[] content,String system,String use,
                            Long store,Long broker,Long company,byte[] origin,String auth) { }

    List<Draft> cut(Target t){
        var rows=jdbc.query("""
          SELECT d.draft_id,d.current_revision,r.source_id,r.listing_version,r.basis_ref,r.content_digest,r.source_system,r.marketing_use,
                 o.store_id,o.author_broker_id,o.company_id,o.content_digest,o.auth_digest
            FROM marketing_trade_draft d
            LEFT JOIN marketing_trade_draft_revision r ON r.draft_id=d.draft_id AND r.revision=d.current_revision
                  AND r.actor_user_id=d.actor_user_id AND r.source_id=d.source_id AND r.source_system=d.source_system
                  AND r.marketing_use=d.marketing_use
            LEFT JOIN marketing_hr_trade_draft_store_origin o ON o.draft_id=d.draft_id AND o.revision_no=d.current_revision
                  AND o.author_user_id=d.actor_user_id
           WHERE d.actor_user_id=? ORDER BY d.draft_id LIMIT 65
          """,(r,n)->new Original(r.getString(1),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),r.getBytes(6),
                    r.getString(7),r.getString(8),r.getObject(9,Long.class),r.getObject(10,Long.class),r.getObject(11,Long.class),
                    r.getBytes(12),r.getString(13)),t.source().outgoing());
        if(rows.size()>64)throw unknown();
        var out=new ArrayList<Draft>();
        for(var r:rows){
            if(!Long.valueOf(t.source().company()).equals(r.company())||r.store()==null||r.store()<1||r.broker()==null||r.broker()<1
                    ||!hash(r.auth())||r.content()==null||r.content().length!=32||!Arrays.equals(r.content(),r.origin()))throw unknown();
            if(r.store()!=t.originalStore())continue;
            if(r.revision()<1||r.id()==null||!r.id().matches("mtd-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                    ||!"legacy-local".equals(r.system())||!"COMPLETED_CASE".equals(r.use())
                    ||r.listing()==null||!r.listing().matches("[1-9][0-9]{0,18}")
                    ||r.listingVersion()==null||!r.listingVersion().matches("listing-v(?:0|[1-9][0-9]{0,18})"))throw unknown();
            // 只有同原店正式原键可以作为此案只读型成交成员；任何未经证明的在审图文不当普通草稿。
            var accepted=mq==null?null:mq.coveredDraft(r.id(),r.revision(),t.source().outgoing(),t.source().company(),t.originalStore()).orElse(null);
            if(accepted==null)for(String table:List.of("marketing_trade_draft_review","marketing_trade_image_candidate","marketing_trade_image_review_packet"))
                if(Integer.valueOf(1).equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM "+table+" WHERE draft_id=?)",Integer.class,r.id())))throw unknown();
            if(!jdbc.queryForList("SELECT old_draft_id FROM marketing_hr_trade_draft_handler WHERE old_draft_id=? AND NOT (case_ref=? AND case_version=? AND target_digest=?)",
                       String.class,r.id(),t.source().caseRef().toString(),t.version(),t.binding()).isEmpty())throw unknown();
            final long listing,version;
            try{listing=Long.parseLong(r.listing());version=Long.parseLong(r.listingVersion().substring("listing-v".length()));}
            catch(NumberFormatException malformed){throw unknown();}
            String factual=HrHandoffStoreDraftJoin.completedListingPointer(t,listing,version,r.basis());
            String item=digest("hr-original-completed-trade-draft:v1\n"+HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore())+"\n"+r.id());
            String source=memberVersion(item,factual,r.revision(),r.broker(),HexFormat.of().formatHex(r.content()),r.auth(),accepted);
            out.add(new Draft(r.id(),r.revision(),listing,version,r.basis(),new Item(item,source),HrHandoffStoreDraftJoin.tradeDraftLink(item,factual)));
        }
        return List.copyOf(out);
    }

    static String memberVersion(String item,String factual,long revision,long broker,String content,String auth,
                                com.bkanent.marketing.campaign.MarketingHrInternalCaseMq.QueueState accepted){
        String exact=String.join("\n","hr-original-completed-trade-draft-source:v1",item,factual,Long.toString(revision),
            Long.toString(broker),content,auth);
        if(accepted==null)return digest(exact);
        return digest(exact+"\n"+com.bkanent.marketing.campaign.MarketingHrInternalCaseMq.handoffDigest(accepted));
    }

    String verifyStage(MarketingHrCaseWorkflow.WorkOrder o,UserSeal seal,Draft expected,String previous){
        if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly())throw unknown();
        var t=o.target();
        if(!jdbc.queryForList("""
            SELECT draft_id FROM marketing_trade_draft WHERE draft_id=? AND actor_user_id=? AND current_revision=? FOR UPDATE
            """,String.class,expected.id(),t.source().outgoing(),expected.revision()).equals(List.of(expected.id()))||!cut(t).contains(expected))throw unknown();
        String p=digest(String.join("\n","hr-trade-draft-prepared:v1",t.binding(),o.sourceDigest(),o.approvedDecision(),
                expected.item().versionDigest(),Long.toString(seal.recipientBroker())));
        if(o.effect()==Effect.PREPARED_NO_EFFECT){if(previous!=null)throw unknown();return p;}
        if(!p.equals(previous))throw unknown();
        return digest("hr-trade-draft-effective:v1\n"+p+"\n"+seal.request()+"\n"+o.fence());
    }
    void assign(MarketingHrCaseWorkflow.WorkOrder o,UserSeal seal,Draft item,String domain){
        // 必须在本域整版生效账写完仍在同一事务时才立当前经办指针；该指针不写旧稿或通过旧的人审。
        var t=o.target();
        if(!TransactionSynchronizationManager.isActualTransactionActive()||o.effect()!=Effect.EFFECTIVE||!hash(domain))throw unknown();
        var args=new Object[]{item.id(),item.revision(),t.source().caseRef().toString(),t.version(),t.manifestDigest(),t.binding(),
                t.source().company(),t.originalStore(),t.source().outgoing(),t.source().receiver(),seal.recipientBroker(),domain};
        if(jdbc.update("""
            INSERT INTO marketing_hr_trade_draft_handler(old_draft_id,old_revision,case_ref,case_version,manifest_digest,target_digest,
                company_id,original_store,outgoing_user_id,receiver_user_id,receiver_broker_id,domain_receipt)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
            ON DUPLICATE KEY UPDATE old_draft_id=old_draft_id
            """,args)<0||!jdbc.queryForList("""
            SELECT domain_receipt FROM marketing_hr_trade_draft_handler WHERE old_draft_id=? AND old_revision=? AND case_ref=? AND case_version=?
             AND manifest_digest=? AND target_digest=? AND company_id=? AND original_store=? AND outgoing_user_id=?
             AND receiver_user_id=? AND receiver_broker_id=? AND domain_receipt=?
            """,String.class,args).equals(List.of(domain)))throw unknown();
    }
    private static boolean hash(String x){return x!=null&&x.matches("[a-f0-9]{64}");}
    private static String digest(String value){return HrHandoffCompletionEvidence.digest(value);}
    private static AuthzException unknown(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
}
