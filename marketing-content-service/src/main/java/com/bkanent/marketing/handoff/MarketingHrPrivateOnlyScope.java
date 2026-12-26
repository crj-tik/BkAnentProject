package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.sql.Connection;
import java.util.*;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 单公司、隔离专用：只有私有原件及其余六族确实空的精确主体才可形成营销域全量票。 */
final class MarketingHrPrivateOnlyScope {
    record Root(Family family, String table, List<String> actors) { }
    record Guard(String name,String event,String object,String body) { }
    record Cut(List<UUID> images,List<MarketingHrWorkflowSaveResponsibility.Draft> drafts,List<MarketingHrDirectSourceEffect.Direct> directs,
            List<MarketingHrTradeCaseResponsibility.Draft> tradeDrafts,MarketingHrSiteLoss.Cut site,MarketingHrPublicationV2FollowUp.Cut publications,List<FamilyCut> families,String digest,boolean inheritedPrivate,boolean inheritedStore) {
        UUID image(){return images.size()==1?images.get(0):null;}
        MarketingHrWorkflowSaveResponsibility.Draft draft(){return drafts.size()==1?drafts.get(0):null;}
        MarketingHrDirectSourceEffect.Direct direct(){return directs.size()==1?directs.get(0):null;}
        boolean bundle(){return inheritedPrivate||inheritedStore||!site.losses().isEmpty()||!publications.open().isEmpty()||!tradeDrafts.isEmpty()||drafts.stream().anyMatch(x->x.reviewTask()!=null)||directs.stream().anyMatch(d->d.source().draftOnly())||images.size()>1||drafts.size()>1||directs.size()>1||!directs.isEmpty()&&(images.isEmpty()||drafts.isEmpty());}
    }
    record Holding(String ref,long version,String target) { }
    private static final String GATE="marketing_hr_private_scope_fence";
    // 这里的根是独立业务事务可创建的实际存储，不是展示列表。历史（包括终态）保守阻断，绝不忽略旧记录。
    static final List<Root> ROOTS=List.of(
        root(Family.MARKETING_MATERIALS,"marketing_draft_image_batch","owner_user_id"),
        root(Family.MARKETING_MATERIALS,"marketing_root_derivative_draft","creator_id"),
        root(Family.MARKETING_MATERIALS,"marketing_draft_image_publication","owner_user_id"),
        root(Family.MARKETING_MATERIAL_RIGHTS,"marketing_draft_image_selection","selected_by"),
        root(Family.MARKETING_MATERIAL_RIGHTS,"marketing_derivative_application","requester_id"),
        root(Family.MARKETING_MATERIAL_RIGHTS,"marketing_publication_work_grant","approver_user_id","grantee_user_id"),
        root(Family.MARKETING_MATERIAL_RIGHTS,"marketing_publication_pre_review_right","owner_user_id"),
        root(Family.MARKETING_MATERIAL_RIGHTS,"marketing_case_body_right","owner_user_id"),
        root(Family.MARKETING_DRAFTS,"marketing_content","owner_user_id"),
        root(Family.MARKETING_DRAFTS,"marketing_workflow_draft","owner_user_id"),
        root(Family.MARKETING_DRAFTS,"marketing_workflow_draft_task","owner_user_id"),
        root(Family.MARKETING_DRAFTS,"marketing_trade_draft","actor_user_id"),
        root(Family.MARKETING_DRAFTS,"marketing_hr_trade_draft_handler","receiver_user_id"),
        root(Family.MARKETING_MATERIAL_RIGHTS,"marketing_hr_direct_source_responsibility","manager_user"),
        root(Family.MARKETING_DRAFTS,"marketing_independent_text_draft","actor_user_id"),
        root(Family.MARKETING_CONFIRM,"marketing_publication_workflow","actor_user_id"),
        root(Family.MARKETING_CONFIRM,"marketing_v2_publication_application","applicant_user_id"),
        root(Family.MARKETING_CONFIRM,"marketing_independent_text_department_application","actor_user_id"),
        root(Family.MARKETING_CONFIRM,"marketing_case_final_approval","owner_user_id"),
        root(Family.MARKETING_CONFIRM,"marketing_trade_image_group_final_approval","owner_user_id"),
        root(Family.MARKETING_CONFIRM,"marketing_campaign_plan","owner_user_id"),
        root(Family.MARKETING_CONFIRM,"marketing_campaign_publish_request","owner_user_id"),
        root(Family.MARKETING_CONFIRM,"marketing_publication_plan_image_ref","actor_user_id"),
        root(Family.MARKETING_VERIFY,"marketing_publication_delivery_attempt","actor_user_id"),
        root(Family.MARKETING_VERIFY,"marketing_publication_delivery_verification","operator_user_id"),
        root(Family.MARKETING_VERIFY,"marketing_publication_delivery_correction","operator_user_id"),
        root(Family.MARKETING_VERIFY,"marketing_campaign_manual_review","operator_user_id"),
        root(Family.MARKETING_RESEND,"marketing_campaign_manual_resend","operator_user_id"),
        root(Family.MARKETING_RESEND,"marketing_case_first_send_simulation","owner_user_id"),
        root(Family.MARKETING_RESEND,"marketing_case_sim_resend","owner_user_id")
    );
    private static final Root ORIGINAL=root(Family.MARKETING_MATERIALS,"marketing_private_image_import","owner_user_id");
    private static final Root MANAGED=root(Family.MARKETING_MATERIALS,"marketing_hr_private_import_manager","manager_user_id");
    private static final String GATE_DDL="""
         CREATE TABLE marketing_hr_private_scope_fence(
           actor_id BIGINT NOT NULL PRIMARY KEY,
           case_ref CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
           version_no BIGINT NULL,
           target_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
           FOREIGN KEY(case_ref,version_no) REFERENCES marketing_hr_case_version(case_ref,version_no),
           CHECK ((case_ref IS NULL AND version_no IS NULL AND target_digest IS NULL) OR
                  (case_ref IS NOT NULL AND version_no>0 AND target_digest IS NOT NULL))
         ) ENGINE=InnoDB
         """;
    private final JdbcTemplate jdbc;
    private final long company;
    private final MarketingHrNativeLibraryCoverage library;
    private final MarketingHrDirectSourceEffect writers;
    private final TransactionTemplate reads;
    private final MarketingHrWorkflowSaveResponsibility draftSource;
    private final boolean directEnabled;
    private MarketingHrTradeCaseResponsibility trade;
    private MarketingHrSiteLoss site;
    private MarketingHrPublicationV2FollowUp publications;
    void bindPublications(MarketingHrPublicationV2FollowUp actual){publications=Objects.requireNonNull(actual);}
    MarketingHrPublicationV2FollowUp publications(){if(publications==null)throw unknown();return publications;}
    void bindSite(MarketingHrSiteLoss actual){site=Objects.requireNonNull(actual);}
    MarketingHrSiteLoss site(){if(site==null)throw unknown();return site;}
    void bindTrade(MarketingHrTradeCaseResponsibility actual){trade=Objects.requireNonNull(actual);}
    MarketingHrTradeCaseResponsibility trade(){if(trade==null)throw unknown();return trade;}
    MarketingHrPrivateOnlyScope(JdbcTemplate jdbc,long company,MarketingHrNativeLibraryCoverage library,MarketingHrDirectSourceEffect writers){
        this(jdbc,company,library,writers,null);
    }
    MarketingHrPrivateOnlyScope(JdbcTemplate jdbc,long company,MarketingHrNativeLibraryCoverage library,MarketingHrDirectSourceEffect writers,
            MarketingHrWorkflowSaveResponsibility draftSource){
        this(jdbc,company,library,writers,draftSource,false);
    }
    MarketingHrPrivateOnlyScope(JdbcTemplate jdbc,long company,MarketingHrNativeLibraryCoverage library,MarketingHrDirectSourceEffect writers,
            MarketingHrWorkflowSaveResponsibility draftSource,boolean directEnabled){
        this.directEnabled=directEnabled;this.draftSource=draftSource;this.jdbc=jdbc;this.company=company;this.library=library;this.writers=writers;
        reads=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        reads.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);reads.setReadOnly(true);reads.setTimeout(4);
    }
    boolean directEnabled(){return directEnabled;}
    Cut collect(Target t){
        if(TransactionSynchronizationManager.isActualTransactionActive())throw deny();
        try { return Objects.requireNonNull(reads.execute(ignored->inSnapshot(t))); }
        catch(org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException unavailable){throw unknown();}
    }
    // 同一实际只读快照同时核私人闲置图、既有授权/草稿和原业务关系，不接入普通营销写。
    Cut captureSnapshot(Target t,com.bkanent.common.authz.HrHandoffReadSnapshot snapshot,Runnable requireCurrent){
        if(snapshot==null||TransactionSynchronizationManager.isActualTransactionActive())throw deny();
        return snapshot.capture(requireCurrent,pages->{
            if(!com.bkanent.common.authz.HrHandoffReadSnapshot.isActiveReadOnly(jdbc))throw unknown();
            return inSnapshot(t);
        });
    }
    void checkedApply(MarketingHrCaseWorkflow.WorkOrder order,UUID image,MarketingHrWorkflowSaveResponsibility.Draft draft){
        checkedApply(order,image,draft,null);
    }
    void checkedApply(MarketingHrCaseWorkflow.WorkOrder order,UUID image,MarketingHrWorkflowSaveResponsibility.Draft draft,
            MarketingHrDirectSourceEffect.Direct direct){
        hold(order,image==null?List.of():List.of(image),draft==null?List.of():List.of(draft),direct==null?List.of():List.of(direct),false);
    }
    void checkedBundle(MarketingHrCaseWorkflow.WorkOrder order,Cut cut) {
        hold(order,cut.images(),cut.drafts(),cut.directs(),false);
    }
    void requireCommittedFence(MarketingHrCaseWorkflow.WorkOrder order) {
        hold(order,List.of(),List.of(),List.of(),true);
    }
    private void hold(MarketingHrCaseWorkflow.WorkOrder order,List<UUID> images,List<MarketingHrWorkflowSaveResponsibility.Draft> drafts,
            List<MarketingHrDirectSourceEffect.Direct> directs,boolean committed){
        var t=order.target();
        if(!TransactionSynchronizationManager.isActualTransactionActive()
            ||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
            ||!Objects.equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel(),Connection.TRANSACTION_SERIALIZABLE))throw deny();
        long who=t.source().outgoing();
        verifyGuards();
        lockActors(t);
        var x=jdbc.query("SELECT case_ref,version_no,target_digest FROM "+GATE+" WHERE actor_id=? FOR UPDATE",
            (r,n)->new Holding(r.getString(1),r.getLong(2),r.getString(3)),who);
        if(x.size()!=1)throw conflict();
        var own=new Holding(t.source().caseRef().toString(),t.version(),t.binding());
        var prior=x.get(0);
        boolean preparing=order.effect()==Effect.PREPARED_NO_EFFECT;
        if(!preparing&&!own.equals(prior))throw conflict();
        if(committed){if(preparing)throw conflict();return;}
        if(preparing&&prior.ref()!=null&&!own.equals(prior)){
            if(!own.ref().equals(prior.ref())||prior.version()>=own.version()||!terminal(prior))throw conflict();
        }
        var current=inSnapshot(t);
        if(!images.equals(current.images())||!drafts.equals(current.drafts())||!directs.equals(current.directs())||!order.sourceDigest().equals(current.digest()))throw conflict();
        if(preparing&&!own.equals(prior)&&jdbc.update("UPDATE "+GATE+
                " SET case_ref=?,version_no=?,target_digest=? WHERE actor_id=?",own.ref(),own.version(),own.target(),who)!=1)throw conflict();
    }
    // 只有真实获准准备页进入原 actor 事务围栏；FROZEN 时的只读盘点不持有它。
    private HrHandoffLocalPartialPreparation partial;
    void bindPartial(HrHandoffLocalPartialPreparation value){if(partial!=null)throw conflict();partial=Objects.requireNonNull(value);}
    private void lockActors(Target t){
        if(partial==null){
            jdbc.update("INSERT INTO "+GATE+"(actor_id) VALUES(?) ON DUPLICATE KEY UPDATE actor_id=actor_id",t.source().outgoing());
            return;
        }
        for(long actor:java.util.stream.LongStream.of(t.source().outgoing(),t.source().receiver()).distinct().sorted().toArray()){
            jdbc.update("INSERT INTO "+GATE+"(actor_id) VALUES(?) ON DUPLICATE KEY UPDATE actor_id=actor_id",actor);
            if(!jdbc.queryForList("SELECT actor_id FROM "+GATE+" WHERE actor_id=? FOR UPDATE",Long.class,actor).equals(List.of(actor)))throw conflict();
        }
        partial.allowIncomingHandoff(t.source().outgoing(),t.originalStore());partial.allowScope(t.source().receiver(),t.originalStore());
        var rows=jdbc.query("SELECT case_ref,version_no FROM "+GATE+" WHERE actor_id=?", (r,n)->new Object[]{r.getString(1),r.getLong(2)},t.source().receiver());
        if(rows.size()!=1)throw conflict();
        var prior=rows.get(0);
        if(prior[0]!=null&&!Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM marketing_hr_case_version WHERE case_ref=? AND version_no=? AND phase IN ('COMPLETE','STALE','REJECTED'))",
                Boolean.class,prior[0],prior[1])))throw conflict();
    }
    void lockPartialScope(Target t){
        if(!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ||!Integer.valueOf(Connection.TRANSACTION_SERIALIZABLE).equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                ||t.source().company()!=company||!t.source().equals(MarketingHrCustomerOriginLookup.loadPendingCase(jdbc,company,t.source().caseRef())))throw deny();
        verifyGuards();
        lockActors(t);
        partialHolding(t);
    }
    private Holding partialHolding(Target t){
        var rows=jdbc.query("SELECT case_ref,version_no,target_digest FROM "+GATE+" WHERE actor_id=? FOR UPDATE",
                (r,n)->new Holding(r.getString(1),r.getLong(2),r.getString(3)),t.source().outgoing());
        if(rows.size()!=1)throw conflict();
        return rows.get(0);
    }
    void requireOldScope(Target t){
        var prior=partialHolding(t);
        var own=new Holding(t.source().caseRef().toString(),t.version(),t.binding());
        // 旧同步路径的准备占位不能伪装成新协议首批；只有同案旧失败版可交还既有围栏。
        if(prior.ref()!=null&&(!own.ref().equals(prior.ref())||prior.version()>=own.version()||!terminal(prior)))throw conflict();
        if(jdbc.update("UPDATE "+GATE+" SET case_ref=?,version_no=?,target_digest=? WHERE actor_id=?",
                own.ref(),own.version(),own.target(),t.source().outgoing())!=1)throw conflict();
    }
    void validateSnapshotPage(Target t,HrHandoffLocalSourceIndex.Page page){
        if(!new Holding(t.source().caseRef().toString(),t.version(),t.binding()).equals(partialHolding(t)))throw conflict();
        var actual=new ArrayList<HrHandoffLocalSourceIndex.Member>();
        var saved=new ArrayList<String>();var trades=new ArrayList<String>();
        for(var m:page.members()){
            if(m.family()!=page.family())throw conflict();
            var ids=m.locators();String id=ids.get(0);
            switch(m.kind()){
                case "PRIVATE_IMAGE" -> {
                    var image=writers.requirePrivatePage(t,uuid(id));
                    actual.add(member(Family.MARKETING_MATERIALS,image.item(),null,m.kind(),image.image()));
                }
                case "DIRECT_IMAGE","DIRECT_PRIVATE_RIGHT" -> {
                    if(!directEnabled)throw unknown();
                    var direct=writers.requireDirectPage(t,uuid(id));
                    var d=direct.source();
                    if(m.kind().equals("DIRECT_IMAGE"))actual.add(new HrHandoffLocalSourceIndex.Member(Family.MARKETING_MATERIALS,writers.directAssetPage(t,direct),null,m.kind(),
                            MarketingHrBackgroundSource.directLocators(direct)));
                    else{
                        if(d.draftOnly())throw conflict();
                        actual.add(new HrHandoffLocalSourceIndex.Member(Family.MARKETING_MATERIAL_RIGHTS,d.item(),null,m.kind(),MarketingHrBackgroundSource.directLocators(direct)));
                    }
                }
                case "STORE_SAVE_DRAFT" -> saved.add(id);
                case "TRADE_DRAFT" -> trades.add(id);
                case "STATION_FOLLOWUP" -> {
                    var w=publications().currentPage(t,id);
                    actual.add(member(Family.MARKETING_CONFIRM,w.item(),null,m.kind(),w.id()));
                }
                case "SITE_LOSS_FOLLOWUP" -> {
                    var l=site().exact(t,id,true);
                    if(l.withdrawn()!=null)throw conflict();
                    actual.add(member(Family.MARKETING_RIGHTS_DISPOSITION,l.item(),null,m.kind(),l.id(),l.lossAt(),l.cutoff(),l.withdrawn()));
                }
                default -> throw conflict();
            }
        }
        if(!saved.isEmpty()){
            if(draftSource==null||!saved.stream().distinct().sorted().toList().equals(saved.stream().sorted().toList()))throw unknown();
            for(var d:draftSource.observePage(t,saved.stream().sorted().toList(),page.total()))actual.add(member(Family.MARKETING_DRAFTS,d.item(),
                    page.total()>1?d.link():null,"STORE_SAVE_DRAFT",d.content(),d.task(),d.reviewTask()));
        }
        if(!trades.isEmpty()){
            if(!trades.stream().distinct().sorted().toList().equals(trades.stream().sorted().toList()))throw conflict();
            for(var d:trade().cutPage(t,trades.stream().sorted().toList()))actual.add(member(Family.MARKETING_DRAFTS,d.item(),d.link(),
                    "TRADE_DRAFT",d.id(),d.revision(),d.listing(),d.listingVersion(),d.basis()));
        }
        actual.sort(Comparator.comparing(x->x.item().opaqueRef()));
        if(!actual.equals(page.members()))throw conflict();
    }
    void lockCommittedPage(Target t,HrHandoffLocalSourceIndex.Page page,Runnable actorLock){
        writers.lockCommittedPageRoots(t,page);actorLock.run();
        if(!new Holding(t.source().caseRef().toString(),t.version(),t.binding()).equals(partialHolding(t)))throw conflict();
    }
    List<HrHandoffCommittedPageJournal.ItemEffect> applyCommittedPage(HrHandoffCommittedPageRpc.Command q,HrHandoffLocalSourceIndex.Page page){
        return writers.applyCommittedPage(q,page,this);
    }
    void completeCommittedPage(HrHandoffCommittedPageRpc.Command q,String effect){writers.completeCommittedPage(q,effect);}
    void requireCommittedComplete(Target t,String effect){writers.requireCommittedComplete(t,effect);}
    MarketingHrWorkflowSaveResponsibility drafts(){if(draftSource==null)throw unknown();return draftSource;}
    void requireOldResource(HrHandoffLocalPartialPreparation.Resource r){
        String key=r.key();
        switch(r.kind()){
            case "IMAGE" -> {
                uuid(key);
                requireNoLiveOldResource("marketing_hr_private_import_prepare","image_uuid",key);
                if(directEnabled)requireNoLiveOldResource("marketing_hr_direct_source_responsibility","image_uuid",key);
                requireNoLiveSuccessor("PRIVATE_PNG",key);requireNoLiveSuccessor("DIRECT_SOURCE",key);
            }
            case "STORE_DRAFT" -> {
                requireNoLiveOldResource("marketing_hr_workflow_save_handler","content_id",key);
                requireNoLiveSuccessor("STORE_DRAFT",key);
            }
            case "TRADE_DRAFT" -> {
                requireNoLiveOldResource("marketing_hr_trade_draft_handler","old_draft_id",key);
                requireNoLiveSuccessor("TRADE_DRAFT",key);
            }
            case "STATION_FOLLOWUP" -> requireNoLiveOldResource("marketing_hr_v2_publication_handler","application_id",key);
            case "SITE_LOSS_FOLLOWUP" -> {
                requireNoLiveOldResource("marketing_hr_site_loss_handler","loss_id",key);requireNoLiveSuccessor("SITE_LOSS",key);
            }
            default -> throw conflict();
        }
    }
    private void requireNoLiveOldResource(String table,String locator,String key){
        // 表和字段仅来自上述固定现行业务映射；任何未完成或无法证实的旧领取继续拒绝。
        if(!jdbc.queryForList("SELECT h.case_ref FROM "+table+" h LEFT JOIN marketing_hr_case_version v"
                +" ON v.case_ref=h.case_ref AND v.version_no=h.case_version WHERE h."+locator+"=?"
                +" AND (v.phase IS NULL OR v.phase NOT IN ('STALE','REJECTED','COMPLETE')) FOR UPDATE",String.class,key).isEmpty())throw conflict();
    }
    private void requireNoLiveSuccessor(String kind,String key){
        if(!writers.successivePrivateEnabled())return;
        if(!jdbc.queryForList("SELECT h.case_ref FROM marketing_hr_successor_transition h LEFT JOIN marketing_hr_case_version v"
                +" ON v.case_ref=h.case_ref AND v.version_no=h.case_version WHERE h.resource_kind=? AND h.resource_id=?"
                +" AND (v.phase IS NULL OR v.phase NOT IN ('STALE','REJECTED','COMPLETE')) FOR UPDATE",String.class,kind,key).isEmpty())throw conflict();
    }
    private static HrHandoffLocalSourceIndex.Member member(Family family,Item item,HrHandoffStoreDraftJoin.Link link,String kind,Object... values){
        return new HrHandoffLocalSourceIndex.Member(family,item,link,kind,Arrays.stream(values).filter(Objects::nonNull).map(Object::toString).toList());
    }
    private static UUID uuid(String raw){
        try{var id=UUID.fromString(raw);if(!id.toString().equals(raw))throw conflict();return id;}
        catch(IllegalArgumentException e){throw conflict();}
    }
    Cut requirePagedActivationScope(Target t,String source){
        if(!TransactionSynchronizationManager.isActualTransactionActive()
                ||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ||!Integer.valueOf(Connection.TRANSACTION_SERIALIZABLE).equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                ||!new Holding(t.source().caseRef().toString(),t.version(),t.binding()).equals(partialHolding(t)))throw conflict();
        // 不能只用上一轮短证：在中央唯一提交的同一本库事务内重核真实原域根，原上游即时撤回仍有效。
        var cut=inSnapshot(t);if(!source.equals(cut.digest()))throw conflict();return cut;
    }
    Cut requireBundleActivation(Target t,String source) {
        if(!TransactionSynchronizationManager.isActualTransactionActive()
            ||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
            ||!Integer.valueOf(Connection.TRANSACTION_SERIALIZABLE).equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel()))throw deny();
        var cut=inSnapshot(t);
        if(!cut.bundle()||!cut.digest().equals(source))throw conflict();
        return cut;
    }
    private boolean terminal(Holding prior){
        return Integer.valueOf(1).equals(jdbc.queryForObject("""
            SELECT COUNT(*) FROM marketing_hr_case_version WHERE case_ref=? AND version_no=? AND phase IN ('STALE','REJECTED')
            """,Integer.class,prior.ref(),prior.version()));
    }
    private Cut inSnapshot(Target t){
        if(t==null||t.source().company()!=company||!t.source().equals(MarketingHrCustomerOriginLookup.loadPendingCase(jdbc,company,t.source().caseRef())))throw deny();
        verifyGuards();
        long who=t.source().outgoing();
        if(exists("marketing_content","owner_user_id IS NULL OR owner_user_id<=0")
                ||exists("marketing_owner_migration_ledger","candidate_user_id=? AND status<>'APPLIED'",who))throw unknown();
        if(publications==null&&exists("information_schema.TABLES","TABLE_SCHEMA=DATABASE() AND TABLE_NAME='marketing_hr_v2_publication_handler'")
                &&exists("marketing_hr_v2_publication_handler","receiver_id=?",who))throw unknown();
        var pub=publications==null?MarketingHrPublicationV2FollowUp.Cut.NONE:publications.cut(t);
        var siteCut=site==null?MarketingHrSiteLoss.Cut.NONE:site.cut(t,publications!=null);
        var coveredApplications=merged(siteCut.apps(),pub.applications());
        var coveredApplicationTasks=merged(siteCut.tasks(),pub.tasks());
        var coveredApplicationGrants=merged(siteCut.grants(),pub.grants());
        var tradeDrafts=trade==null?List.<MarketingHrTradeCaseResponsibility.Draft>of():trade.cut(t);
        var drafts=draftSource==null?List.<MarketingHrWorkflowSaveResponsibility.Draft>of():draftSource.observeAll(t,!tradeDrafts.isEmpty());
        var directs=directEnabled?writers.boundedDirects(t):List.<MarketingHrDirectSourceEffect.Direct>of();
        var original=directs.stream().filter(d->d.source().original()).map(d->d.source().image().toString()).toList();
        var batches=directs.stream().filter(d->d.source().original()).map(d->d.source().batch()).distinct().toList();
        var derivatives=directs.stream().filter(d->!d.source().original()).map(d->d.source().image().toString()).toList();
        var upstream=directs.stream().map(MarketingHrDirectSourceEffect.Direct::upstreamApplication).filter(Objects::nonNull).distinct().toList();
        for(var root:ROOTS)for(var actor:root.actors()){
            if(!drafts.isEmpty()&&root.table().equals("marketing_workflow_draft")){
                if(outside(root.table(),actor,"content_id",who,drafts.stream().map(MarketingHrWorkflowSaveResponsibility.Draft::content).toList()))throw unknown();
            }else if((!drafts.isEmpty()||!coveredApplicationTasks.isEmpty())&&root.table().equals("marketing_workflow_draft_task")){
                var tasks=java.util.stream.Stream.concat(coveredApplicationTasks.stream(),drafts.stream()
                        .flatMap(x->java.util.stream.Stream.of(x.task(),x.reviewTask())).filter(Objects::nonNull)).distinct().toList();
                if(outside(root.table(),actor,"task_id",who,tasks))throw unknown();
            }else if(root.table().equals("marketing_draft_image_selection")
                    &&drafts.stream().anyMatch(x->x.pending()!=null&&!x.pending().selected().isEmpty())){
                // 上述原稿双端证据已在同一事务逐件核完所有物理选择；只保留为原待审证据，不转移使用权。
            }else if(!coveredApplications.isEmpty()&&root.table().equals("marketing_v2_publication_application")){
                if(outside(root.table(),actor,"application_id",who,coveredApplications))throw unknown();
            }else if(!coveredApplicationGrants.isEmpty()&&root.table().equals("marketing_publication_work_grant")&&"grantee_user_id".equals(actor)){
                if(outside(root.table(),actor,"grant_id",who,coveredApplicationGrants)||exists(root.table(),actor+"=? AND company_id<>?",who,company))throw unknown();
            }else if(!tradeDrafts.isEmpty()&&root.table().equals("marketing_trade_draft")){
                if(outside(root.table(),actor,"draft_id",who,tradeDrafts.stream().map(MarketingHrTradeCaseResponsibility.Draft::id).toList()))throw unknown();
            }else if(trade!=null&&root.table().equals("marketing_hr_trade_draft_handler")){
                var known=trade.coveredHandlers(t,tradeDrafts);
                if(known.isEmpty()?exists(root.table(),actor+"=?",who):outside(root.table(),actor,"old_draft_id",who,known))throw unknown();
            }else if(!batches.isEmpty()&&root.table().equals("marketing_draft_image_batch")){
                if(outside(root.table(),actor,"batch_id",who,batches))throw unknown();
            }else if(!original.isEmpty()&&root.table().equals("marketing_draft_image_publication")){
                if(outside(root.table(),actor,"image_uuid",who,original))throw unknown();
            }else if(!original.isEmpty()&&root.table().equals("marketing_publication_work_grant")&&"approver_user_id".equals(actor)){
                if(outside(root.table(),actor,"work_uuid",who,original)||exists(root.table(),actor+"=? AND company_id<>?",who,company))throw unknown();
            }else if(!directs.isEmpty()&&root.table().equals("marketing_hr_direct_source_responsibility")){
                if(outside(root.table(),actor,"image_uuid",who,directs.stream().map(d->d.source().image().toString()).toList()))throw unknown();
            }else if(!derivatives.isEmpty()&&root.table().equals("marketing_root_derivative_draft")){
                if(outside(root.table(),actor,"image_uuid",who,derivatives))throw unknown();
            }else if(!upstream.isEmpty()&&root.table().equals("marketing_derivative_application")){
                // 仅保留全数真实上游依赖；不把接手人变成原用途许可的本人。
                if(outside(root.table(),actor,"application_id",who,upstream))throw unknown();
            }else if(exists(root.table(),actor+"=?",who))throw unknown();
        }
        // 未接现行站内失权责任端的配置，不得漏掉已经接收的原事项。
        if(writers.successivePrivateEnabled()&&site==null&&exists("marketing_hr_site_loss_handler","receiver_id=?",who))throw unknown();
        var inherited=writers.inheritedPrivate(t);
        if(!writers.successivePrivateEnabled()&&exists(MANAGED.table(),"manager_user_id=?",who))throw unknown();
        var ids=new ArrayList<>(com.bkanent.common.authz.HrHandoffJdbcPages.list(jdbc,"SELECT image_uuid FROM marketing_private_image_import WHERE owner_user_id=? ORDER BY image_uuid /* HR_PAGE */",String.class,who));
        for(var item:inherited)if(!ids.contains(item.image().toString()))ids.add(item.image().toString());else throw unknown();
        ids.sort(String::compareTo);
        if((ids.isEmpty()&&drafts.isEmpty()&&directs.isEmpty()&&tradeDrafts.isEmpty()&&siteCut.losses().isEmpty()&&pub.open().isEmpty()))throw unknown();
        if(draftSource==null&&ids.size()>1)throw unknown(); // 未安装成员库的旧隔离配置不签新整版。
        var images=new ArrayList<UUID>();
        for(var raw:ids){
            UUID image;
            try{image=UUID.fromString(raw);}catch(IllegalArgumentException malformed){throw unknown();}
            if(!image.toString().equals(raw))throw unknown();
            images.add(image);
            // 私图没有发布权，实际附生旧行不能遗漏或改写成空。
            for(var table:List.of("marketing_publication_right","marketing_publication_delivery_use","marketing_publication_right_loss"))
                if(exists(table,"image_uuid=?",raw))throw unknown();
        }
        // 旧 Campaign attempt 缺 FK，绝不能把断开的父件当正常空范围。
        if(exists("marketing_campaign_publish_attempt a",
                "NOT EXISTS(SELECT 1 FROM marketing_campaign_publish_request q JOIN marketing_campaign_plan p ON q.plan_id=p.plan_id"
                +" AND p.owner_user_id=q.owner_user_id WHERE q.receipt_id=a.receipt_id AND q.plan_id=a.plan_id)"))throw unknown();
        var inheritedAssets=new ArrayList<Item>();inheritedAssets.addAll(inherited.stream().map(MarketingHrDirectSourceEffect.PrivateSource::item).toList());
        inheritedAssets.addAll(writers.inheritedDirectAssets(t,directs));
        var observed=writers.successivePrivateEnabled()?library.observeInSnapshot(t,inheritedAssets):library.observeInSnapshot(t);
        var assets=new ArrayList<Item>();
        for(var image:images)assets.add(writers.requirePrivateSourceInSnapshot(t,image).item());
        for(var direct:directs){
            var alias=assetAlias(t,direct.source().kind(),direct.source().image());
            var nativeImage=observed.items().stream().filter(i->i.opaqueRef().equals(alias)).toList();
            if(nativeImage.size()!=1)throw unknown();
            assets.add(nativeImage.get(0));
        }
        assets.sort(Comparator.comparing(Item::opaqueRef));
        if(observed.unknown()!=0||observed.observed()!=assets.size()||!observed.items().equals(assets))throw unknown();
        var rows=new ArrayList<FamilyCut>();String key=HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore());
        for(var f:Family.values())if(f.domain()==Domain.MARKETING){
            var label=digest("marketing-private-scope:native-guards-v1\n"+key+"\n"+f.name());
            if(f==Family.MARKETING_DRAFTS&&(!drafts.isEmpty()||!tradeDrafts.isEmpty())){
                if(drafts.size()==1&&tradeDrafts.isEmpty())rows.add(new FamilyCut(f,drafts.get(0).pair(),List.of(drafts.get(0).item())));
                else {
                    var source=java.util.stream.Stream.concat(drafts.stream().map(MarketingHrWorkflowSaveResponsibility.Draft::link),
                              tradeDrafts.stream().map(MarketingHrTradeCaseResponsibility.Draft::link));
                    var links=HrHandoffStoreDraftJoin.ordered(source.toList());
                    var items=java.util.stream.Stream.concat(drafts.stream().map(MarketingHrWorkflowSaveResponsibility.Draft::item),
                             tradeDrafts.stream().map(MarketingHrTradeCaseResponsibility.Draft::item))
                             .sorted(Comparator.comparing(Item::opaqueRef)).toList();
                    rows.add(new FamilyCut(f,HrHandoffStoreDraftJoin.coverage(links),items,links));
                }
            }
            else if(f==Family.MARKETING_CONFIRM&&!pub.open().isEmpty()){
                var items=pub.open().stream().map(MarketingHrPublicationV2FollowUp.Work::item).toList();
                rows.add(new FamilyCut(f,HrHandoffCompletionEvidence.v2PublicationFollowUpCoverage(t,items),items));
            }
            else if(f==Family.MARKETING_RIGHTS_DISPOSITION&&!siteCut.losses().isEmpty())
                rows.add(new FamilyCut(f,digest("marketing-hr-site-loss:scope:v1\n"+key),
                    siteCut.losses().stream().map(MarketingHrSiteLoss.Episode::item).toList()));
            else rows.add(new FamilyCut(f,label,f==Family.MARKETING_MATERIALS?assets:
                    f==Family.MARKETING_MATERIAL_RIGHTS?directs.stream().filter(d->!d.source().draftOnly()).map(d->d.source().item()).sorted(Comparator.comparing(Item::opaqueRef)).toList():List.of()));
        }
        var result=new Cut(List.copyOf(images),drafts,directs,tradeDrafts,siteCut,pub,List.copyOf(rows),HrHandoffCompletionEvidence.sourceDigest(Domain.MARKETING,key,rows),!inheritedAssets.isEmpty(),draftSource!=null&&drafts.stream().anyMatch(d->draftSource.inherited(t,d)));
        if(result.bundle()&&draftSource==null)throw unknown();
        return result;
    }
    // 后台原物理定位使用和真实素材清单完全相同的已存在槽位编码。
    static String assetAlias(Target t,String kind,UUID image){
        return digest("marketing-hr-asset-item:v1\n"+HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore())+"\n"+kind+":"+image);
    }
    private static List<String> merged(List<String> one,List<String> two){
        return java.util.stream.Stream.concat(one.stream(),two.stream()).distinct().sorted().toList();
    }
    private boolean outside(String table,String actor,String id,long who,List<String> covered){
        var args=new ArrayList<Object>();args.add(who);args.addAll(covered);
        return exists(table,actor+"=? AND ("+id+" IS NULL OR "+id+" NOT IN ("+
                String.join(",",Collections.nCopies(covered.size(),"?"))+"))",args.toArray());
    }
    private boolean exists(String table,String scoped,Object... params){
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM "+table+" WHERE "+scoped+")",Boolean.class,params));
    }
    static List<String> isolatedDdl(){return isolatedDdl(false);}
    static List<String> isolatedDdl(boolean linked){return isolatedDdl(linked,false);}
    static List<String> isolatedDdl(boolean linked,boolean trade){
        var ddl=new ArrayList<String>();ddl.add(GATE_DDL);
        // MySQL 元数据视图按调用人隐藏 TRIGGER。固定无参过程以安装者身份只读本库指定守卫，
        // 运行账号仅可执行这一个过程，不获得 TRIGGER、DDL、动态 SQL 或安装身份。
        ddl.add("""
            CREATE PROCEDURE bk_marketing.marketing_hr_private_scope_guard_read()
            SQL SECURITY DEFINER READS SQL DATA
              SELECT TRIGGER_NAME,EVENT_MANIPULATION,EVENT_OBJECT_TABLE,ACTION_STATEMENT
              FROM information_schema.TRIGGERS
              WHERE DATABASE()='bk_marketing' AND TRIGGER_SCHEMA='bk_marketing'
                AND ACTION_TIMING='BEFORE' AND LEFT(TRIGGER_NAME,8)='hr_mpso_'
            """);
        for(var g:guards(linked,trade))ddl.add("CREATE TRIGGER "+g.name()+" BEFORE "+g.event()+" ON "+g.object()+" FOR EACH ROW "+g.body());
        return List.copyOf(ddl);
    }
    private void verifyGuards(){
        // 不给普通账号增权：仅隔离数据库中由安装者预置这些本案守卫，缺任一原生定义/可核权限都不签发。
        var actual=jdbc.query("CALL bk_marketing.marketing_hr_private_scope_guard_read()",
                (r,n)->new Guard(r.getString(1),r.getString(2),r.getString(3),normalize(r.getString(4))));
        boolean linked=draftSource!=null;
        var roots=new TreeSet<>(guards(linked,trade!=null).stream().map(Guard::object).toList());roots.add(GATE);
        if(linked)roots.addAll(List.of("marketing_hr_workflow_save_origin","marketing_hr_workflow_save_handler","marketing_hr_mixed_claim",
                "marketing_hr_bundle_claim","marketing_hr_bundle_member","marketing_hr_direct_source_responsibility"));
        if(publications!=null)roots.addAll(List.of("marketing_hr_v2_publication_handler","marketing_v2_publication_site_origin",
                "marketing_v2_publication_queue_attempt","marketing_v2_publication_queue_grant","marketing_workflow_draft_receipt"));
        roots.add("marketing_hr_case_version");roots.add("marketing_hr_handoff_request");
        var physical=jdbc.queryForList("""
            SELECT TABLE_NAME FROM information_schema.TABLES
              WHERE TABLE_SCHEMA=DATABASE() AND ENGINE='InnoDB'
            """,String.class);
        if(!physical.containsAll(roots))throw unknown();
        if(!Set.copyOf(actual).equals(Set.copyOf(guards(linked,trade!=null))))throw unknown();
        var transactional=jdbc.execute((ConnectionCallback<Boolean>) con->"MySQL".equals(con.getMetaData().getDatabaseProductName()));
        if(!Boolean.TRUE.equals(transactional))throw unknown();
    }
    private static List<Guard> guards(boolean linked,boolean trade){
        var all=new ArrayList<>(ROOTS);all.add(ORIGINAL);
        // 域实际应用给另一位接手人写投影，仍必须和其自身已预备的案互斥。
        all.add(MANAGED);
        var guards=new ArrayList<Guard>();
        for(int i=0;i<all.size();i++){
            var own=all.get(i);
            String newActor=own.actors().size()==1?"NEW."+own.actors().get(0):"LEAST(NEW."+own.actors().get(0)+",NEW."+own.actors().get(1)+")";
            var held=new StringBuilder(lock(newActor));
            if(own.actors().size()>1)held.append(lock("GREATEST(NEW."+own.actors().get(0)+",NEW."+own.actors().get(1)+")"));
            guards.add(new Guard("hr_mpso_i"+i,"INSERT",own.table(),normalize("BEGIN DECLARE busy INT DEFAULT 0;"+held+" END")));
            if(!own.equals(ORIGINAL)){
                // 不拦旧权限撤销、普通状态更新。真实受管根没有业务改作者入口；如果隔离库存在迁移工具则也须服从同一 actor 围栏。
                var changed=String.join(" OR ",own.actors().stream().map(a->"NOT (NEW."+a+" <=> OLD."+a+")").toList());
                var switching=new StringBuilder();
                for(var a:own.actors()){
                    switching.append(" IF OLD.").append(a).append(">0 THEN ").append(lock("OLD."+a)).append(" END IF;");
                    switching.append(lock("NEW."+a));
                }
                guards.add(new Guard("hr_mpso_u"+i,"UPDATE",own.table(),normalize("BEGIN DECLARE busy INT DEFAULT 0; IF "+changed
                    +" THEN "+switching+" END IF; END")));
            } else {
                guards.add(new Guard("hr_mpso_u"+i,"UPDATE",own.table(),normalize("BEGIN DECLARE busy INT DEFAULT 0;"+lock("OLD.owner_user_id")+" END")));
                guards.add(new Guard("hr_mpso_d"+i,"DELETE",own.table(),normalize("BEGIN DECLARE busy INT DEFAULT 0;"+lock("OLD.owner_user_id")+" END")));
            }
        }
        if(linked){
            // 与 SAVE、另改、复核和原证变更同一 MySQL 事务；旧稿只在正式交接后保持历史只读。
            guards.add(new Guard("hr_mpso_sdgu","UPDATE","marketing_workflow_draft",normalize(
                "BEGIN DECLARE busy INT DEFAULT 0;"+lock("OLD.owner_user_id")+oldDraft("OLD.content_id")+" END")));
            guards.add(new Guard("hr_mpso_sdgd","DELETE","marketing_workflow_draft",normalize(
                "BEGIN DECLARE busy INT DEFAULT 0;"+lock("OLD.owner_user_id")+oldDraft("OLD.content_id")+" END")));
            for(var event:List.of("INSERT","UPDATE","DELETE")){
                String side=event.equals("INSERT")?"NEW":"OLD";
                String owner="draft_owner";
                String content=side+".content_id";
                guards.add(new Guard("hr_mpso_sdgr"+event.charAt(0),event,"marketing_workflow_draft_revision",normalize(
                    "BEGIN DECLARE busy INT DEFAULT 0; DECLARE draft_owner BIGINT DEFAULT NULL; SELECT owner_user_id INTO draft_owner FROM marketing_workflow_draft WHERE content_id="
                    +content+";"+lock(owner)+oldDraft(content)+" END")));
            }
            guards.add(new Guard("hr_mpso_sdga","INSERT","marketing_workflow_draft_approval",normalize(
                "BEGIN DECLARE busy INT DEFAULT 0;"+lock("NEW.owner_user_id")+oldDraft("NEW.content_id")+" END")));
            // 截住受管当前素材的编辑，不触碰独立上游权利人的撤回；保留原作者历史。
            // 当前作品出版指针的替换和物理删除同样服从准备的事务围栏，原人仍可依法撤回授权。
            guards.add(new Guard("hr_mpso_srce","INSERT","marketing_draft_image_edit",normalize(
                "BEGIN DECLARE busy INT DEFAULT 0; DECLARE direct_author BIGINT DEFAULT NULL;"
                +" SELECT b.owner_user_id INTO direct_author FROM marketing_draft_image_success s JOIN marketing_draft_image_batch b"
                +" ON b.batch_id=s.batch_id WHERE s.image_uuid=NEW.image_uuid;"+lock("direct_author")+" END")));
            guards.add(new Guard("hr_mpso_srcu","UPDATE","marketing_draft_image_publication",normalize(
                "BEGIN DECLARE busy INT DEFAULT 0;"+lock("OLD.owner_user_id")+" END")));
            guards.add(new Guard("hr_mpso_srcd","DELETE","marketing_draft_image_publication",normalize(
                "BEGIN DECLARE busy INT DEFAULT 0;"+lock("OLD.owner_user_id")+" END")));
            // 已有批次的迟到生成回执也算新范围；只锁它的真实原作者，不把拖延的生成当已盘点。
            guards.add(new Guard("hr_mpso_gens","INSERT","marketing_draft_image_success",normalize(
                "BEGIN DECLARE busy INT DEFAULT 0; DECLARE direct_author BIGINT DEFAULT NULL;"
                +" SELECT owner_user_id INTO direct_author FROM marketing_draft_image_batch WHERE batch_id=NEW.batch_id;"
                +lock("direct_author")+" END")));
            guards.add(new Guard("hr_mpso_derp","INSERT","marketing_root_derivative_publication",normalize(
                "BEGIN DECLARE busy INT DEFAULT 0; DECLARE direct_author BIGINT DEFAULT NULL;"
                +" SELECT creator_id INTO direct_author FROM marketing_root_derivative_draft WHERE image_uuid=NEW.image_uuid;"
                +lock("direct_author")+" END")));
            guards.add(new Guard("hr_mpso_rde","INSERT","marketing_root_derivative_edit",normalize(
                "BEGIN DECLARE busy INT DEFAULT 0; DECLARE direct_author BIGINT DEFAULT NULL;"
                +" SELECT creator_id INTO direct_author FROM marketing_root_derivative_draft WHERE image_uuid=NEW.image_uuid;"
                +lock("direct_author")+" IF EXISTS(SELECT 1 FROM marketing_hr_direct_source_responsibility h JOIN marketing_hr_case_version v"
                +" ON v.case_ref=h.case_ref AND v.version_no=h.case_version WHERE h.image_uuid=NEW.image_uuid"
                +" AND h.effect_receipt IS NOT NULL AND v.phase='COMPLETE')"
                +" THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='HR original derivative is historical'; END IF; END")));
        }
        if(trade){
            int i=0;
            for(var table:List.of("marketing_trade_draft","marketing_trade_draft_revision","marketing_trade_draft_review",
                    "marketing_trade_image_candidate","marketing_trade_image_review_packet")){
                for(var event:List.of("INSERT","UPDATE","DELETE")){
                    if(event.equals("INSERT")&&table.equals("marketing_trade_draft"))continue; // 既有原生根守卫已覆盖创建
                    String side=event.equals("INSERT")?"NEW.":"OLD.";
                    var extra=" IF EXISTS(SELECT 1 FROM marketing_hr_trade_draft_handler h JOIN marketing_hr_case_version v"
                       +" ON v.case_ref=h.case_ref AND v.version_no=h.case_version WHERE h.old_draft_id="+side+"draft_id"
                       +" AND v.phase='COMPLETE') THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='HR original trade draft is historical'; END IF;";
                    guards.add(new Guard("hr_mpso_td"+i+event.charAt(0),event,table,normalize(
                         "BEGIN DECLARE busy INT DEFAULT 0;"+lock(side+"actor_user_id")+extra+" END")));
                }
                i++;
            }
        }
        return List.copyOf(guards);
    }
    private static String oldDraft(String exact){
        return " IF EXISTS (SELECT 1 FROM marketing_hr_workflow_save_handler h JOIN marketing_hr_case_version v ON v.case_ref=h.case_ref"
               +" AND v.version_no=h.case_version WHERE h.content_id="+exact+" AND h.effective_receipt IS NOT NULL AND v.phase='COMPLETE')"
               +" THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='HR original draft is historical'; END IF;";
    }
    private static String lock(String actor){
        // 同一 actor 行锁序列化：业务提交先落事实或看到准备后的围栏。临时安全停权不受影响。
        return " IF "+actor+" IS NULL OR "+actor+"<=0 THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='HR marketing identity unavailable'; END IF;"
             +" INSERT INTO "+GATE+"(actor_id) VALUES("+actor+") ON DUPLICATE KEY UPDATE actor_id=actor_id;"
             +" SELECT COUNT(*) INTO busy FROM "+GATE+" h LEFT JOIN marketing_hr_case_version v ON v.case_ref=h.case_ref"
             +" AND v.version_no=h.version_no WHERE h.actor_id="+actor+" AND h.case_ref IS NOT NULL"
             +" AND (v.phase IS NULL OR v.phase NOT IN ('STALE','REJECTED','COMPLETE')) FOR UPDATE;"
             +" IF busy<>0 THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='HR marketing item under handoff'; END IF;";
    }
    private static String normalize(String s){return s.strip().replaceAll("\\s+"," ");}
    private static Root root(Family f,String t,String... a){return new Root(f,t,List.of(a));}
    private static String digest(String s){return HrHandoffCompletionEvidence.digest(s);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
    private static AuthzException unknown(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    private static AuthzException deny(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
