package com.bkanent.marketing.handoff;

import com.bkanent.common.a2a.workflow.MarketingReturnLineage;
import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 原稿确已保存才变站内责任指针；保存历史、私会话、原权限和发布动作不承继。 */
final class MarketingHrWorkflowSaveResponsibility {
    static final String SWITCH="handoff.hr-rehearsal.linked-store-save-enabled";
    record Draft(String content,String task,Item item,String pair,String listing,String reviewTask,PendingReview pending) {
        HrHandoffStoreDraftJoin.Link link(){return new HrHandoffStoreDraftJoin.Link(item.opaqueRef(),listing,pair);}
    }
    private record Facts(String content,String task,String run,String request,long listing,long broker,String continuation,
                         String originalDigest,String continuedDigest,String receipt,String contentHash,String admit,String finish,
                         String root,String result,String activeReview,java.time.Instant deadline,long currentVersion,
                         String currentHash,String currentDraft,long author) { }
    private record ReviewStep(String kind,String task,String request,String receipt,String receiptDigest,
                              java.time.Instant deadline,java.time.Instant recorded,String approval,String decisionApproval,
                              String stage,JsonNode root,JsonNode result,String action,long version,String hash) { }
    record PendingReview(long revision,java.time.Instant deadline,List<MarketingHrFirstImageSelections.Choice> selected) {
        PendingReview { selected=List.copyOf(selected); }
    }
    private record Review(String task,String pair,PendingReview pending) { }
    private record Stored(String target,String source,long actor,long broker,String prepared,String effect) { }
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Pin marketing;
    private final Clock clock;
    private final boolean reviewEnabled;
    private final TransactionTemplate tx;
    private MarketingHrSuccessorMember successors;
    private MarketingHrDirectSourceEffect previousVerifier;
    void bindSuccessor(MarketingHrDirectSourceEffect verifier){this.successors=new MarketingHrSuccessorMember(jdbc);this.previousVerifier=verifier;}
    private MarketingHrSuccessorMember.Head prior(Target t,String content,boolean live){
        if(successors==null)return null;
        var base=successors.storeBase(content);
        if(base==null)return null;
        if(base.ref().equals(t.source().caseRef()))return null;
        var prior=successors.current(base);
        if(!live&&!successors.caseIds("STORE_DRAFT",t).stream().filter(content::equals).toList().isEmpty())prior=successors.previousOf(base,t);
        previousVerifier.verifyPreviousMember(prior);
        if(prior.company()!=t.source().company()||prior.store()!=t.originalStore()||prior.holder()!=t.source().outgoing())throw unknown();
        return prior;
    }
    boolean inherited(Target t,Draft d){return prior(t,d.content(),true)!=null;}
    MarketingHrWorkflowSaveResponsibility(JdbcTemplate jdbc,ObjectMapper json,Pin marketing,Clock clock){
        this(jdbc,json,marketing,clock,false);
    }
    MarketingHrWorkflowSaveResponsibility(JdbcTemplate jdbc,ObjectMapper json,Pin marketing,Clock clock,boolean reviewEnabled){
        this.jdbc=jdbc;this.json=json;this.marketing=marketing;this.clock=clock;this.reviewEnabled=reviewEnabled;
        tx=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);tx.setTimeout(4);
    }
    Draft observe(Target t){
        var all=observeAll(t);
        if(all.size()>1)throw unknown();
        return all.isEmpty()?null:all.get(0);
    }
    List<Draft> observeAll(Target t){return observeAll(t,true,false);}
    List<Draft> observeAll(Target t,boolean withTrade){return observeAll(t,true,withTrade);}
    List<Draft> observeCommitted(Target t){return observeAll(t,false,false);}
    List<Draft> observeCommitted(Target t,boolean withTrade){return observeAll(t,false,withTrade);}
    private List<Draft> observeAll(Target t,boolean live,boolean withTrade){return observeAll(t,live,withTrade,null);}
    List<Draft> observePage(Target t,List<String> selected,int wholeFamilyTotal){
        if(selected==null||selected.isEmpty()||selected.size()>HrHandoffJdbcPages.PAGE_SIZE||!selected.equals(selected.stream().distinct().sorted().toList())
                ||wholeFamilyTotal<selected.size())throw unknown();
        return observeAll(t,true,wholeFamilyTotal>1,selected);
    }
    List<Draft> observeCommittedPage(Target t,List<String> selected,int wholeFamilyTotal){
        if(selected==null||selected.isEmpty()||selected.size()>HrHandoffJdbcPages.PAGE_SIZE||!selected.equals(selected.stream().distinct().sorted().toList())
                ||wholeFamilyTotal<selected.size())throw unknown();
        return observeAll(t,false,wholeFamilyTotal>1,selected);
    }
    private List<Draft> observeAll(Target t,boolean live,boolean withTrade,List<String> selected){
        if(!TransactionSynchronizationManager.isActualTransactionActive()
               ||(!Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE).equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                   &&!HrHandoffReadSnapshot.isActiveReadOnly(jdbc)))throw unknown();
        long a=t.source().outgoing();
        if(successors==null&&exists("SELECT 1 FROM marketing_hr_workflow_save_handler WHERE receiver_user_id=?",a))throw unknown();
        var inheritedIds=successors==null?List.<String>of():selected!=null?selected:successors.candidates("STORE_DRAFT",a,
            "SELECT content_id AS member FROM marketing_hr_workflow_save_handler WHERE receiver_user_id=?");
        var inherited=new HashMap<String,MarketingHrSuccessorMember.Head>();
        for(var id:inheritedIds){
            var base=successors.storeBase(id);
            if(base==null){if(selected!=null)continue;throw unknown();}
            if(!live&&base.ref().equals(t.source().caseRef()))continue;
            if(!live&&successors.caseIds("STORE_DRAFT",t).contains(id)){inherited.put(id,prior(t,id,false));continue;}
            var cur=successors.current(base);previousVerifier.verifyPreviousMember(cur);
            if(cur.holder()!=a)continue;
            inherited.put(id,prior(t,id,live));
        }
        var predicate=inherited.isEmpty()?"o.author_user_id=?":"(o.author_user_id=? OR o.content_id IN ("+String.join(",",Collections.nCopies(inherited.size(),"?"))+"))";
        var params=new ArrayList<Object>();params.add(a);params.addAll(inherited.keySet());
        if(selected!=null){predicate="("+predicate+") AND o.content_id IN ("+String.join(",",Collections.nCopies(selected.size(),"?"))+")";params.addAll(selected);}
        params.add(t.source().company());params.add(t.originalStore());
        // 不按原店丢弃原稿；没有当前版同事务回执证明者继续由外层整案根拦截。
        var all=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
             SELECT o.content_id,o.task_id,o.run_id,o.request_id,o.listing_id,o.author_broker_id,
                    o.continuation_id,o.initial_request_digest,o.continuation_digest,o.result_message_id,o.content_hash,
                    o.initial_authority_digest,o.finish_authority_digest,t.initial_request_json,r.result_json,
                    d.active_review_task_id,d.review_expires_at,d.current_revision,c.content_hash,c.draft_json,o.author_user_id
               FROM marketing_hr_workflow_save_origin o
               JOIN marketing_workflow_draft_task t ON t.task_id=o.task_id AND t.owner_user_id=o.author_user_id
                     AND t.run_id=o.run_id AND t.workflow_id=o.run_id AND t.action_name='marketing.draft.save' AND t.stage='DONE'
               JOIN marketing_workflow_draft_receipt r ON r.task_id=o.task_id AND r.request_message_id=o.continuation_id
                     AND r.request_hash=o.continuation_digest
               JOIN marketing_workflow_draft d ON d.content_id=o.content_id AND d.owner_user_id=o.author_user_id
               JOIN marketing_workflow_draft_revision v ON v.content_id=d.content_id AND v.revision_no=o.revision_no AND v.content_hash=o.content_hash
               JOIN marketing_workflow_draft_revision c ON c.content_id=d.content_id AND c.revision_no=d.current_revision
              WHERE %s AND o.company_id=? AND o.store_org_id=? AND o.revision_no=1
              ORDER BY o.task_id /* HR_PAGE */
              """.formatted(predicate),(r,n)->new Facts(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getLong(5),r.getLong(6),
                r.getString(7),r.getString(8),r.getString(9),r.getString(10),r.getString(11),r.getString(12),r.getString(13),r.getString(14),r.getString(15),
                r.getString(16),r.getTimestamp(17)==null?null:r.getTimestamp(17).toInstant(),r.getLong(18),r.getString(19),r.getString(20),r.getLong(21)),
                params.toArray());
        if((selected==null&&!com.bkanent.common.authz.HrHandoffJdbcPages.list(jdbc,"SELECT task_id FROM marketing_hr_workflow_save_origin WHERE author_user_id=? ORDER BY task_id /* HR_PAGE */",String.class,a)
            .equals(all.stream().filter(x->x.author()==a).map(Facts::task).toList()))
            ||!all.stream().map(Facts::content).collect(java.util.stream.Collectors.toSet()).containsAll(inherited.keySet()))throw unknown();
        if(selected!=null&&!all.stream().map(Facts::content).sorted().toList().equals(selected))throw unknown();
        var drafts=all.stream().map(x->{
            if(x.author()!=a&&!inherited.containsKey(x.content()))throw unknown();
            return exact(t,x,all.size()>1||withTrade,live,inherited.get(x.content()));
        }).sorted(Comparator.comparing(v->v.item().opaqueRef())).toList();
        if(drafts.stream().map(Draft::content).distinct().count()!=drafts.size()
            ||drafts.stream().map(Draft::pair).distinct().count()!=drafts.size())throw unknown();
        var byAuthor=new HashMap<Long,List<MarketingHrFirstImageSelections.Choice>>();
        for(var d:drafts)if(d.pending()!=null) {
            var owner=all.stream().filter(x->x.content().equals(d.content())).findFirst().orElseThrow().author();
            byAuthor.computeIfAbsent(owner,x->new ArrayList<>()).addAll(d.pending().selected());
        }
        for(var perAuthor:byAuthor.entrySet())if(!perAuthor.getValue().isEmpty()){
            if(selected==null)MarketingHrFirstImageSelections.requireExact(jdbc,perAuthor.getKey(),perAuthor.getValue());
            else MarketingHrFirstImageSelections.requireExactPage(jdbc,perAuthor.getKey(),perAuthor.getValue());
        }
        return drafts;
    }
    private Draft exact(Target t,Facts x,boolean multi,boolean live,MarketingHrSuccessorMember.Head previous) {
        var root=parse(x.root());var result=parse(x.result());var ref=result.at("/payload/ref");var assets=result.at("/payload/assetRefs");
        if(x.listing()<1||x.broker()<1||!hash(x.contentHash())||!hash(x.admit())||!hash(x.finish())
                ||!x.originalDigest().equals(MarketingReturnLineage.requestHash(root))
                ||!x.request().equals(root.path("idempotencyKey").textValue())||!x.task().equals(root.path("messageId").textValue())
                ||!x.run().equals(result.path("workflowId").textValue())||!x.run().equals(root.path("workflowId").textValue())
                ||!"marketing.draft.save".equals(root.path("action").textValue())||!"marketing.draft.save".equals(result.path("action").textValue())
                ||!"legacy-local".equals(root.at("/payload/listingRef/sourceSystem").textValue())
                ||!Long.toString(x.listing()).equals(root.at("/payload/listingRef/sourceId").textValue())
                ||!"SUCCEEDED".equals(result.path("status").textValue())||!x.receipt().equals(result.path("messageId").textValue())
                ||!x.continuation().equals(result.path("inReplyTo").textValue())||!x.content().equals(ref.path("contentId").textValue())
                ||ref.path("revision").longValue()!=1||!x.contentHash().equals(ref.path("contentHash").textValue())
                ||!assets.isArray()||!assets.isEmpty())throw unknown();
        var pair=HrHandoffStoreDraftJoin.bound(t,x.listing(),x.run(),x.request(),x.task(),x.continuation(),x.originalDigest(),x.continuedDigest());
        var review=review(t,x,result.path("payload"),pair,live);
        if(review!=null)pair=review.pair();
        else if(x.currentVersion()!=1||!x.contentHash().equals(x.currentHash()))throw unknown();
        var listing=HrHandoffStoreDraftJoin.listingPointer(t,x.listing());
        var pointer=multi?HrHandoffStoreDraftJoin.multiPointer(listing,pair):HrHandoffStoreDraftJoin.marketingPointer(listing);
        String witness=String.join("\n","store-workflow-current-version:v1",pointer,pair,x.content(),x.contentHash(),x.receipt(),x.admit(),x.finish());
        if(previous!=null){
            if(previous.author()!=x.author()||!previous.evidence().equals(x.contentHash()))throw unknown();
            witness+="\n"+MarketingHrSuccessorMember.witness(previous);
        }
        var revision=HrHandoffCompletionEvidence.digest(witness);
        return new Draft(x.content(),x.task(),new Item(pointer,revision),pair,listing,review==null?null:review.task(),
                review==null?null:review.pending());
    }
    private Review review(Target t,Facts x,JsonNode original,String savePair,boolean live){
        var approval=jdbc.queryForList("""
            SELECT approval_id FROM marketing_workflow_draft_approval
             WHERE content_id=? ORDER BY approval_id LIMIT 2
            """,String.class,x.content());
        if(!reviewEnabled){
            if(!approval.isEmpty()||x.activeReview()!=null||x.deadline()!=null)throw unknown();
            return null;
        }
        var rows=jdbc.query("""
            SELECT o.step_kind,o.review_task_id,o.request_message_id,o.receipt_message_id,o.receipt_digest,
                   o.original_deadline,o.recorded_at,o.approval_id,o.decision_approval_id,t.stage,t.initial_request_json,r.result_json,
                   t.action_name,o.revision_no,o.content_hash
              FROM marketing_hr_workflow_review_origin o
              JOIN marketing_workflow_draft_task t ON t.task_id=o.review_task_id AND t.owner_user_id=o.original_actor
                   AND t.run_id=? AND t.workflow_id=t.run_id
                   AND t.action_name IN ('marketing.draft.submit','marketing.draft.submit-with-images')
              JOIN marketing_workflow_draft_receipt r ON r.task_id=o.review_task_id AND r.request_message_id=o.request_message_id
                   AND r.request_hash=o.request_digest
             WHERE o.save_task_id=? AND o.content_id=? AND o.revision_no=? AND o.content_hash=?
                   AND o.original_actor=? AND o.company_id=? AND o.original_store=? AND o.original_broker=?
                   AND CHAR_LENGTH(o.authority_digest)=64
             ORDER BY CASE o.step_kind WHEN 'OPEN' THEN 1 WHEN 'DECISION' THEN 2 WHEN 'APPROVED' THEN 3 ELSE 4 END LIMIT 4
            """,(r,n)->new ReviewStep(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),
                    r.getTimestamp(6).toInstant(),r.getTimestamp(7).toInstant(),r.getString(8),r.getString(9),
                    r.getString(10),parse(r.getString(11)),parse(r.getString(12)),r.getString(13),r.getLong(14),r.getString(15)),
                    x.run(),x.task(),x.content(),x.currentVersion(),x.currentHash(),x.author(),t.source().company(),t.originalStore(),x.broker());
        var count=jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_workflow_review_origin WHERE save_task_id=? OR content_id=?",Integer.class,x.task(),x.content());
        if(count==null||count!=rows.size())throw unknown();
        if(rows.isEmpty()){
            if(!approval.isEmpty()||x.activeReview()!=null||x.deadline()!=null)throw unknown();
            return null;
        }
        var open=rows.get(0);var root=open.root();var response=open.result();var until=open.deadline();
        var frozen=response.at("/payload/view/draft");var ref=frozen.path("ref");
        if(open.version()!=ref.path("revision").longValue()||!open.hash().equals(ref.path("contentHash").textValue())
                ||!frozen.equals(parse(x.currentDraft()))
                ||!HrHandoffStoreDraftJoin.exactFirstReview(open.action(),original,root.path("payload"),frozen)
                ||!"OPEN".equals(open.kind())||!open.task().equals(open.request())||!open.task().equals(root.path("messageId").textValue())
                ||!x.run().equals(root.path("workflowId").textValue())||!"REQUEST".equals(root.path("kind").textValue())
                ||!open.action().equals(root.path("action").textValue())
                ||!"WAITING_HUMAN".equals(response.path("status").textValue())
                ||!"marketing.review-draft".equals(response.at("/payload/humanAction").textValue())
                ||!until.equals(readInstant(response.at("/payload/expiresAt").textValue())))throw unknown();
        var committed=new ArrayList<HrHandoffStoreDraftJoin.ReviewStep>();
        for(var s:rows){
            var result=s.result();
            if(!open.task().equals(s.task())||!until.equals(s.deadline())||s.recorded().isBefore(open.recorded())
                    ||!s.recorded().isBefore(until)||!s.request().equals(result.path("inReplyTo").textValue())
                    ||!x.run().equals(result.path("workflowId").textValue())||!s.receipt().equals(result.path("messageId").textValue())
                    ||!open.action().equals(result.path("action").textValue())
                    ||s.version()!=open.version()||!open.hash().equals(s.hash())||!open.action().equals(s.action())
                    ||!s.receiptDigest().equals(AuthzCanonicalHash.bodyHash(result.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8))))throw unknown();
            var hashes=jdbc.queryForList("""
                SELECT request_digest FROM marketing_hr_workflow_review_origin
                 WHERE review_task_id=? AND step_kind=? AND request_message_id=?
                """,String.class,s.task(),s.kind(),s.request());
            if(hashes.size()!=1)throw unknown();
            committed.add(new HrHandoffStoreDraftJoin.ReviewStep(s.kind(),hashes.get(0),MarketingReturnLineage.requestHash(result)));
        }
        if(!committed.get(0).request().equals(MarketingReturnLineage.requestHash(root)))throw unknown();
        if(rows.size()==1){
            if(!"REVIEW".equals(open.stage())||!open.task().equals(x.activeReview())||!until.equals(x.deadline())
                    ||!approval.isEmpty()||(live&&!until.isAfter(clock.instant())))throw unknown();
        }else if(rows.size()==3&&"marketing.draft.submit".equals(open.action())){
            var decide=rows.get(1);var finalStep=rows.get(2);
            if(!"DECISION".equals(decide.kind())||!"APPROVED".equals(finalStep.kind())||!"DONE".equals(open.stage())
                    ||finalStep.recorded().isBefore(decide.recorded())||x.activeReview()!=null||x.deadline()!=null
                    ||!"WAITING_DOMAIN".equals(decide.result().path("status").textValue())
                    ||!"SUCCEEDED".equals(finalStep.result().path("status").textValue())
                    ||finalStep.approval()==null||!finalStep.approval().equals(decide.decisionApproval())
                    ||!finalStep.approval().equals(finalStep.result().at("/payload/approvalId").textValue())
                    ||!ref.equals(finalStep.result().at("/payload/draft/ref"))||!approval.equals(List.of(finalStep.approval())))throw unknown();
        }else throw unknown();
        var selected=HrHandoffStoreDraftJoin.IMAGE_REVIEW.equals(open.action())
                ?MarketingHrFirstImageSelections.frozen(jdbc,open.root().at("/payload/draft/contentId").textValue(),frozen)
                :List.<MarketingHrFirstImageSelections.Choice>of();
        return new Review(open.task(),HrHandoffStoreDraftJoin.reviewPair(savePair,until.toEpochMilli(),committed),
                rows.size()==1?new PendingReview(open.version(),until,selected):null);
    }
    private static java.time.Instant readInstant(String raw){
        try{return java.time.Instant.parse(raw);}catch(RuntimeException malformed){throw unknown();}
    }
    String step(MarketingHrCaseWorkflow.WorkOrder o,UserSeal checked,Draft item,String parent,Runnable verifiedFence,
                MarketingHrDirectSourceEffect gate){
        gate.requireDraftProof(o,checked,parent);
        return Objects.requireNonNull(tx.execute(state->{
            verifiedFence.run();
            return stepInVerifiedTransaction(o,checked,item,parent);
        }));
    }
    // 混合案由同一营销事务先核总权，再逐项用本域原源和准备收据承接。
    String stepInVerifiedTransaction(MarketingHrCaseWorkflow.WorkOrder o,UserSeal checked,Draft item,String parent){
        return stepInVerifiedTransaction(o,checked,item,parent,false);
    }
    String stepInVerifiedTransaction(MarketingHrCaseWorkflow.WorkOrder o,UserSeal checked,Draft item,String parent,boolean withTrade){
        return stepMember(MarketingHrNativeMemberOrder.legacy(o),checked,item,parent,withTrade);
    }
    String stepMember(MarketingHrNativeMemberOrder o,UserSeal checked,Draft item,String parent,boolean withTrade){
        if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
            ||!Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE).equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel()))throw conflict();
        var t=o.target();var s=t.source();boolean prepare=o.effect()==Effect.PREPARED_NO_EFFECT;
            var prior=prior(t,item.content(),prepare&&!o.paged());
            long author=prior==null?s.outgoing():prior.author();
            if(!jdbc.queryForList("SELECT content_id FROM marketing_workflow_draft WHERE content_id=? AND owner_user_id=? FOR UPDATE",
                    String.class,item.content(),author).equals(List.of(item.content()))||!(o.paged()?observeAll(t,false,withTrade,List.of(item.content())):prepare?observeAll(t,withTrade):observeCommitted(t,withTrade)).contains(item))throw conflict();
            if(prior!=null){
                String expected=HrHandoffCompletionEvidence.digest("marketing-store-draft-prepare:v1\n"+t.binding()+"\n"+o.sourceDigest()+"\n"+o.approvedDecision()
                    +"\n"+item.item().versionDigest()+"\n"+checked.recipientBroker());
                var old=successors.localForCase("STORE_DRAFT",item.content(),t);
                if(prepare){
                    successors.prepare(t,successors.storeBase(item.content()),prior,item.item().versionDigest(),expected,checked.recipientBroker());
                    o.verify(marketing,clock);return expected;
                }
                if(!expected.equals(parent))throw conflict();
                String effective=HrHandoffCompletionEvidence.digest("marketing-store-draft-effective:v1\n"+expected+"\n"+checked.request()+"\n"+o.fence());
                if(old!=null){if(!old.equals(effective))throw conflict();return old;}
                successors.apply(t,successors.storeBase(item.content()),prior,item.item().versionDigest(),expected,effective,checked.recipientBroker());
                o.verify(marketing,clock);return effective;
            }
            o.verify(marketing,clock);
            var rows=jdbc.query("""
                SELECT target_digest,source_version,receiver_user_id,receiver_broker_id,prepared_receipt,effective_receipt
                   FROM marketing_hr_workflow_save_handler WHERE content_id=? AND revision_no=1 FOR UPDATE
                """,(r,n)->new Stored(r.getString(1),r.getString(2),r.getLong(3),r.getLong(4),r.getString(5),r.getString(6)),item.content());
            if(rows.size()>1)throw conflict();var before=rows.isEmpty()?null:rows.get(0);
            String expected=HrHandoffCompletionEvidence.digest("marketing-store-draft-prepare:v1\n"+t.binding()+"\n"+o.sourceDigest()+"\n"+o.approvedDecision()
                    +"\n"+item.item().versionDigest()+"\n"+checked.recipientBroker());
            if(before!=null&&!before.target().equals(t.binding())&&prepare&&before.effect()==null&&jdbc.update("""
                DELETE h FROM marketing_hr_workflow_save_handler h JOIN marketing_hr_case_version v ON v.case_ref=h.case_ref AND v.version_no=h.case_version
                 WHERE h.content_id=? AND h.revision_no=1 AND h.target_digest=? AND h.case_ref=? AND h.case_version<? AND v.phase IN ('STALE','REJECTED')
                """,item.content(),before.target(),s.caseRef().toString(),t.version())==1)before=null;
            if(before!=null&&(!before.target().equals(t.binding())||!before.source().equals(item.item().versionDigest())||before.actor()!=s.receiver()
                    ||before.broker()!=checked.recipientBroker()||!expected.equals(before.prepared())))throw conflict();
            if(prepare){
                if(before==null&&jdbc.update("""
                      INSERT INTO marketing_hr_workflow_save_handler(content_id,revision_no,case_ref,case_version,target_digest,source_version,
                           author_user_id,receiver_user_id,receiver_broker_id,original_store,prepared_receipt) VALUES(?,1,?,?,?,?,?,?,?,?,?)
                      """,item.content(),s.caseRef().toString(),t.version(),t.binding(),item.item().versionDigest(),s.outgoing(),
                      s.receiver(),checked.recipientBroker(),t.originalStore(),expected)!=1)throw conflict();
                o.verify(marketing,clock);return expected;
            }
            if(before==null||!expected.equals(parent))throw conflict();
            String effect=HrHandoffCompletionEvidence.digest("marketing-store-draft-effective:v1\n"+expected+"\n"+checked.request()+"\n"+o.fence());
            if(before.effect()!=null){if(!effect.equals(before.effect()))throw conflict();return effect;}
            if(jdbc.update("""
                 UPDATE marketing_hr_workflow_save_handler SET effective_receipt=? WHERE content_id=? AND revision_no=1
                  AND target_digest=? AND prepared_receipt=? AND effective_receipt IS NULL
                 """,effect,item.content(),t.binding(),expected)!=1)throw conflict();
            o.verify(marketing,clock);return effect;
    }
    private JsonNode parse(String data){
        try{return Objects.requireNonNull(json.readTree(data));}catch(com.fasterxml.jackson.core.JsonProcessingException|RuntimeException bad){throw unknown();}
    }
    private boolean exists(String q,Object...p){return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS("+q+")",Boolean.class,p));}
    private static boolean hash(String s){return s!=null&&s.matches("[a-f0-9]{64}");}
    private static AuthzException unknown(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
