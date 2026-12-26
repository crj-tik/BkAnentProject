package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 内部业务记录；只有编排器能传验过的四域与 Auth 事实，不注册为 HTTP/RPC。 */
final class MarketingHrCaseLedger {
    private final JdbcTemplate jdbc;
    private final long company;
    private final TransactionTemplate tx;
    private final TransactionTemplate visibilityRead;
    private final com.bkanent.marketing.campaign.MarketingHrInternalCaseMq mq;
    private final boolean storeReview;
    private MarketingHrSuccessorResponsibility successor;
    private MarketingHrDirectSourceEffect predecessorVerifier;
    private MarketingHrPublicationV2FollowUp publications;
    void bindPublications(MarketingHrPublicationV2FollowUp actual){publications=Objects.requireNonNull(actual);}
    List<MarketingHrCaseWorkflow.StationResource> publicationFollowUps(Target t,long actor,long broker,
            List<MarketingHrCaseWorkflow.ManifestItem> archive){
        if(publications==null)return List.of();
        return locked(t.source(),()->publications.links(t,actor,broker,archive));
    }
    void bindSuccessor(MarketingHrSuccessorResponsibility s,MarketingHrDirectSourceEffect v){this.successor=Objects.requireNonNull(s);this.predecessorVerifier=Objects.requireNonNull(v);}
    MarketingHrCaseLedger(JdbcTemplate jdbc,long company){this(jdbc,company,null);}
    MarketingHrCaseLedger(JdbcTemplate jdbc,long company,com.bkanent.marketing.campaign.MarketingHrInternalCaseMq mq) {
        this(jdbc,company,mq,false);
    }
    MarketingHrCaseLedger(JdbcTemplate jdbc,long company,com.bkanent.marketing.campaign.MarketingHrInternalCaseMq mq,boolean storeReview) {
        if (company<=0) throw denied();
        this.mq=mq;
        this.storeReview=storeReview;
        this.jdbc=Objects.requireNonNull(jdbc); this.company=company;
        var manager=new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource()));
        tx=new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE); tx.setTimeout(4);
        visibilityRead=new TransactionTemplate(manager);
        visibilityRead.setReadOnly(true);
        visibilityRead.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        visibilityRead.setTimeout(4);
    }
    CaseSource exact(UUID ref) { return MarketingHrCustomerOriginLookup.loadPendingCase(jdbc,company,ref); }
    record Cut(String manifest,Map<Domain,String> sources) {
        Cut {
            if (manifest==null || manifest.isEmpty() || sources==null || sources.size()!=Domain.values().length)
                throw denied();
            for (var domain:Domain.values()) if (!valid(sources.get(domain))) throw denied();
            sources=Map.copyOf(sources);
        }
        String hash() { return HrHandoffCompletionEvidence.digest(manifest); }
    }
    enum Phase { FROZEN, ACCEPTED, APPROVED, REJECTED, STALE, APPLYING, COMPLETE }
    record Version(Target target,String manifest,Phase phase) { }
    record ActorAction(long actor,UUID request,String digest) { }
    Version archive(CaseSource source,long store,Cut cut) {
        return locked(source,()->archiveLocked(source,store,cut,head(source)));
    }
    private Version archiveLocked(CaseSource source,long store,Cut cut,Version before) {
        if (before!=null) {
            if (before.target().originalStore()!=store) throw conflict();
            if (before.phase()!=Phase.STALE && before.manifest().equals(cut.manifest())) return before;
            // 真正准备接管后不能偷偷换办结版本；同一旧原件不能开启第二次正式交接。
            if (before.phase()==Phase.APPLYING || before.phase()==Phase.COMPLETE) throw conflict();
        }
        long ver=before==null?1:Math.incrementExact(before.target().version());
        updateOne("INSERT INTO marketing_hr_case_version(case_ref,version_no,original_store_id,manifest_digest,manifest,phase) VALUES(?,?,?,?,?,'FROZEN')",
                source.caseRef().toString(),ver,store,cut.hash(),cut.manifest());
        return new Version(new Target(source,store,ver,cut.hash()),cut.manifest(),Phase.FROZEN);
    }
    record AutomaticScan(String after,UUID next) { }
    AutomaticScan nextAutomatic(String after) { return nextAutomatic(after,false); }
    AutomaticScan nextAutomatic(String after,boolean paged) {
        if(after==null || (!after.isEmpty() && !UUID.fromString(after).toString().equals(after))
                || TransactionSynchronizationManager.isActualTransactionActive()) throw denied();
        var rows=jdbc.query("""
                SELECT r.case_ref,v.phase
                FROM (SELECT case_ref FROM marketing_hr_handoff_request
                      WHERE caller=? AND company_id=? AND case_state='PENDING_SOURCE_VERIFICATION' AND case_ref>?
                      ORDER BY case_ref LIMIT 24) r
                LEFT JOIN marketing_hr_case_version v ON v.case_ref=r.case_ref AND v.version_no=(
                     SELECT MAX(p.version_no) FROM marketing_hr_case_version p WHERE p.case_ref=r.case_ref
                )
                ORDER BY r.case_ref
                """,(r,n)->new String[]{r.getString(1),r.getString(2)},HrHandoffIngress.CALLER,company,after);
        if(rows.isEmpty()) return new AutomaticScan("",null);
        for(var row:rows) {
            if(row[1]==null || Phase.STALE.name().equals(row[1]) || Phase.APPLYING.name().equals(row[1]))
                return new AutomaticScan(row[0],UUID.fromString(row[0]));
            if(paged&&(Phase.ACCEPTED.name().equals(row[1])||Phase.APPROVED.name().equals(row[1]))){
                var ref=UUID.fromString(row[0]);var v=automaticHead(ref);
                if(v!=null&&(v.phase()==Phase.ACCEPTED||v.phase()==Phase.APPROVED)){
                    var intent=pendingReview(v.target());
                    if(intent!=null&&(intent.status()==PendingStatus.PENDING||intent.status()==PendingStatus.VERIFIED))
                        return new AutomaticScan(row[0],ref);
                }
            }
        }
        return new AutomaticScan(rows.get(rows.size()-1)[0],null);
    }
    Version automaticHead(UUID ref) {
        var source=exact(ref);
        return locked(source,()->head(source));
    }
    Version archiveAutomatically(CaseSource source,long store,Cut cut,long expectedVersion) {
        return locked(source,()->{
            var current=head(source);
            if(expectedVersion==0 ? current!=null
                    : current==null || current.target().version()!=expectedVersion || current.phase()!=Phase.STALE) throw conflict();
            return archiveLocked(source,store,cut,current);
        });
    }
    void markSourceDrift(Target t) {
        locked(t.source(),()->{
            var stage=requireCurrent(t).phase();
            if(stage==Phase.FROZEN || stage==Phase.ACCEPTED || stage==Phase.APPROVED) advance(t,stage,Phase.STALE);
            return null;
        });
    }
    Target targetExactly(UUID ref,long version,String expectedManifest) {
        if (ref==null || version<1 || !valid(expectedManifest)) throw denied();
        var source=exact(ref);
        return locked(source,()->{
            var issued=head(source);
            if (issued==null || issued.target().version()!=version || !issued.target().manifestDigest().equals(expectedManifest)) throw conflict();
            return issued.target();
        });
    }
    Version current(Target target) { return locked(target.source(),()->requireCurrent(target)); }
    private record SiteWork(String loss,String member,String receipt,long cutoff) { }
    java.util.List<MarketingHrCaseWorkflow.StationResource> siteLossLinks(Target t,long actor,long broker,
            java.util.List<MarketingHrCaseWorkflow.ManifestItem> archived){
        return locked(t.source(),()->{
            if(requireCurrent(t).phase()!=Phase.COMPLETE||actor!=t.source().receiver()||broker<1)throw denied();
            var four=phaseReceipts(t,Effect.EFFECTIVE);
            if(four.size()!=Domain.values().length)throw denied();
            var work=new java.util.ArrayList<>(com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
                SELECT loss_id,member_version,member_effect,original_cutoff_ms FROM marketing_hr_site_loss_handler
                WHERE case_ref=? AND case_version=? AND target_digest=? AND outgoing_id=? AND receiver_id=?
                  AND receiver_broker=? AND original_store=? ORDER BY loss_id /* HR_PAGE */
                """,(r,n)->new SiteWork(r.getString(1),r.getString(2),r.getString(3),r.getLong(4)),
                    t.source().caseRef().toString(),t.version(),t.binding(),t.source().outgoing(),actor,broker,t.originalStore()));
            var next=successor==null?null:new MarketingHrSuccessorMember(jdbc);
            if(next!=null)for(var id:next.caseIds("SITE_LOSS",t)){
                var root=next.siteBase(id);var current=next.current(root);
                var historical=next.history(root).stream().filter(h->h.ref().equals(t.source().caseRef())&&h.version()==t.version()).toList();
                if(historical.size()!=1)throw conflict();
                var h=historical.get(0);
                if(h.holder()!=actor||h.broker()!=broker||h.company()!=t.source().company()||h.store()!=t.originalStore())throw conflict();
                var cutoffs=jdbc.queryForList("SELECT cutoff_ms FROM marketing_v2_publication_site_loss WHERE loss_id=?",Long.class,id);
                if(cutoffs.size()!=1)throw conflict();work.add(new SiteWork(id,h.sourceVersion(),h.local(),cutoffs.get(0)));
            }
            var refs=archived.stream().filter(x->x.family()==Family.MARKETING_RIGHTS_DISPOSITION).toList();
            if(work.size()!=refs.size())throw conflict();
            var source=new MarketingHrSiteLoss(jdbc);if(predecessorVerifier!=null)source.bindSuccessor(predecessorVerifier);
            var receipt=new MarketingHrBundleReceipt(jdbc);
            var res=new java.util.ArrayList<MarketingHrCaseWorkflow.StationResource>();
            for(var row:work){
                var current=source.historical(t,row.loss());
                boolean currentHandler=true;
                if(next!=null){var head=next.current(next.siteBase(row.loss()));
                    currentHandler=head.ref().equals(t.source().caseRef())&&head.version()==t.version()&&head.holder()==actor;}
                if(row.cutoff()!=current.cutoff()||!current.item().versionDigest().equals(row.member())
                     ||!refs.contains(new MarketingHrCaseWorkflow.ManifestItem(Family.MARKETING_RIGHTS_DISPOSITION,
                         current.item().opaqueRef(),row.member()))
                     ||!four.get(Domain.MARKETING).equals(receipt.aggregate(t.source().caseRef(),t.version(),t.binding(),
                         MarketingHrBundleReceipt.Kind.SITE_LOSS,row.loss(),row.receipt())))throw conflict();
                if(!currentHandler)continue;
                var inputs=new java.util.HashMap<String,Object>();
                inputs.put("state",current.withdrawn()==null?"PENDING":"WITHDRAWN");inputs.put("originalCutoffEpochMs",current.cutoff());
                inputs.put("lossEpochMs",current.lossAt());inputs.put("currentHandlerIsCaller",true);
                if(publications!=null&&current.withdrawn()==null){
                    var applications=jdbc.queryForList("SELECT application_id FROM marketing_v2_publication_site_display WHERE display_id=?",
                            String.class,current.display());
                    if(applications.size()!=1)throw conflict();
                    inputs.put("originalQueue",publications.siteQueue(t,applications.get(0)));
                }
                res.add(new MarketingHrCaseWorkflow.StationResource(current.item().opaqueRef(),"MARKETING_SITE_LOSS",
                    "/marketing/handoff/cases/"+t.source().caseRef()+"/versions/"+t.version()+"/participant-list?handoff=hr&view=work",Map.copyOf(inputs)));
            }
            return java.util.List.copyOf(res);
        });
    }

    private record PrivateResource(String image,String kind,String sourceVersion,String receipt) { }
    java.util.List<MarketingHrCaseWorkflow.StationResource> privateStationResources(Target t,long actor,long broker,
            java.util.List<MarketingHrCaseWorkflow.ManifestItem> archived){
        return locked(t.source(),()->{
            if(requireCurrent(t).phase()!=Phase.COMPLETE||actor!=t.source().receiver()||broker<1)throw denied();
            var receipts=phaseReceipts(t,Effect.EFFECTIVE);
            if(receipts.size()!=Domain.values().length)throw denied();
            String market=receipts.get(Domain.MARKETING),ref=t.source().caseRef().toString(),target=t.binding();
            Object[] parameters={ref,t.version(),target,actor,broker,t.source().company(),t.originalStore(),t.source().outgoing()};
            var imported=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
                SELECT m.image_uuid,p.source_version,m.domain_receipt
                 FROM marketing_hr_private_import_manager m JOIN marketing_hr_private_import_prepare p
                   ON p.image_uuid=m.image_uuid AND p.case_ref=m.case_ref AND p.case_version=m.case_version
                      AND p.target_digest=m.target_digest AND p.effect_receipt=m.domain_receipt
                 WHERE m.case_ref=? AND m.case_version=? AND m.target_digest=? AND m.manager_user_id=? AND m.manager_broker_id=?
                   AND m.company_id=? AND m.original_store=? AND m.author_user_id=?
                 ORDER BY m.image_uuid /* HR_PAGE */
                """,(r,n)->new PrivateResource(r.getString(1),"EXTERNAL_UPLOAD",r.getString(2),r.getString(3)),parameters);
            var authored=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
                SELECT image_uuid,source_kind,source_version,effect_receipt FROM marketing_hr_direct_source_responsibility
                 WHERE case_ref=? AND case_version=? AND target_digest=? AND manager_user=? AND manager_broker=?
                   AND company_id=? AND original_store=? AND author_user=? AND publication_id IS NULL
                   AND source_kind IN ('ORIGINAL_DRAFT','DERIVATIVE_DRAFT') AND effect_receipt IS NOT NULL
                 ORDER BY image_uuid /* HR_PAGE */
                """,(r,n)->new PrivateResource(r.getString(1),r.getString(2),r.getString(3),r.getString(4)),parameters);
            var all=new java.util.ArrayList<>(imported);all.addAll(authored);
            if(successor!=null){
                // 只返回当前办理链接；旧案清单与回执仍保留原历史，不能再次启用老经办。
                var generic=new MarketingHrSuccessorMember(jdbc);
                all.removeIf(item->{
                    if(item.kind().equals("EXTERNAL_UPLOAD")){
                        var current=successor.currentPrivate(UUID.fromString(item.image()));
                        return current==null||!current.ref().equals(t.source().caseRef())||current.version()!=t.version();
                    }
                    var head=generic.current(generic.directBase(item.image()));
                    return !head.ref().equals(t.source().caseRef())||head.version()!=t.version();
                });
                for(var id:generic.caseIds("DIRECT_SOURCE",t)){
                    var head=generic.current(generic.directBase(id));
                    if(!head.ref().equals(t.source().caseRef())||head.version()!=t.version())continue;
                    var fact=generic.directFact(head);
                    if(!fact.kind().endsWith("_DRAFT"))continue;
                    if(head.holder()!=actor||head.broker()!=broker||head.company()!=t.source().company()||head.store()!=t.originalStore())throw conflict();
                    all.add(new PrivateResource(id,fact.kind(),head.sourceVersion(),head.local()));
                }
                for(var h:successor.forCase(t)){
                    var current=successor.currentPrivate(h.image());
                    if(!h.equals(current))continue;
                    if(h.holder()!=actor||h.broker()!=broker||h.company()!=t.source().company()||h.store()!=t.originalStore())throw conflict();
                    all.add(new PrivateResource(h.image().toString(),"EXTERNAL_UPLOAD",h.sourceVersion(),h.local()));
                }
            }
            var mapped=new java.util.TreeMap<String,MarketingHrCaseWorkflow.StationResource>();
            var mixed=new MarketingHrMixedReceipt(jdbc);
            for(var item:all){
                UUID id;
                try{id=UUID.fromString(item.image());}catch(IllegalArgumentException malformed){throw conflict();}
                if(!id.toString().equals(item.image())||!valid(item.sourceVersion())||!valid(item.receipt()))throw conflict();
                boolean upload=item.kind().equals("EXTERNAL_UPLOAD");
                String originalKind=upload?item.kind():item.kind().replace("_DRAFT","");
                var alias=HrHandoffCompletionEvidence.digest("marketing-hr-asset-item:v1\n"+
                        HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore())+"\n"+originalKind+":"+id);
                if(archived.stream().filter(x->x.family()==Family.MARKETING_MATERIALS&&x.itemRef().equals(alias)
                        &&x.versionDigest().equals(item.sourceVersion())).count()!=1)throw conflict();
                String effective=upload?mixed.imageAggregate(t.source().caseRef(),t.version(),target,id,item.receipt())
                        :mixed.directAggregate(t.source().caseRef(),t.version(),target,id,item.receipt());
                if(!market.equals(effective))throw conflict();
                // 只给已经正式接手的私稿一个现有站内路由，不透出原人、材料原文、原权限、旧会话或渠道帐号。
                String path=switch(item.kind()){
                    case "EXTERNAL_UPLOAD" -> "/marketing/draft-images/library/imports/"+id;
                    case "ORIGINAL_DRAFT" -> "/marketing/draft-images/library/"+id+"/draft";
                    case "DERIVATIVE_DRAFT" -> "/marketing/draft-images/derivative-drafts/"+id+"/edit-head";
                    default -> throw conflict();
                };
                if(mapped.put(alias,new MarketingHrCaseWorkflow.StationResource(alias,item.kind(),path))!=null)throw conflict();
            }
            return java.util.List.copyOf(mapped.values());
        });
    }
    private record StoreRead(String content,long listing,String snapshot,String effect,String sourceVersion) { }
    private java.util.List<StoreRead> continuedStoreSources(Target t,long actor,long broker){
        var first=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
             SELECT h.content_id,o.listing_id,r.listing_snapshot_json,h.effective_receipt,h.source_version
               FROM marketing_hr_workflow_save_handler h
               JOIN marketing_hr_workflow_save_origin o ON o.content_id=h.content_id AND o.revision_no=h.revision_no
                   AND o.author_user_id=h.author_user_id AND o.store_org_id=h.original_store AND o.company_id=?
               JOIN marketing_workflow_draft_revision r ON r.content_id=h.content_id AND r.revision_no=h.revision_no
                   AND r.content_hash=o.content_hash
               JOIN marketing_workflow_draft d ON d.content_id=r.content_id AND d.owner_user_id=h.author_user_id
                  AND (d.current_revision=r.revision_no OR (? AND r.revision_no=1 AND d.current_revision=2))
              WHERE h.case_ref=? AND h.case_version=? AND h.target_digest=? AND h.original_store=?
                AND h.author_user_id=? AND h.receiver_user_id=? AND h.receiver_broker_id=? AND h.effective_receipt IS NOT NULL
              ORDER BY h.content_id /* HR_PAGE */
             """,(r,n)->new StoreRead(r.getString(1),r.getLong(2),r.getString(3),r.getString(4),r.getString(5)),
               t.source().company(),storeReview,t.source().caseRef().toString(),t.version(),t.binding(),t.originalStore(),t.source().outgoing(),actor,broker);
        if(successor==null)return first;
        var heads=new MarketingHrSuccessorMember(jdbc);
        var out=new java.util.ArrayList<StoreRead>(first);
        out.removeIf(x->{var base=heads.storeBase(x.content()); var current=heads.current(base);
            return !current.ref().equals(t.source().caseRef())||current.version()!=t.version();});
        for(var id:heads.caseIds("STORE_DRAFT",t)){
            var base=heads.storeBase(id);var h=heads.current(base);
            if(!h.ref().equals(t.source().caseRef())||h.version()!=t.version())continue;
            if(h.holder()!=actor||h.broker()!=broker||h.company()!=t.source().company()||h.store()!=t.originalStore())throw conflict();
            var values=jdbc.query("""
                SELECT o.content_id,o.listing_id,r.listing_snapshot_json FROM marketing_hr_workflow_save_origin o
                  JOIN marketing_workflow_draft_revision r ON r.content_id=o.content_id AND r.revision_no=o.revision_no AND r.content_hash=o.content_hash
                  JOIN marketing_workflow_draft d ON d.content_id=r.content_id AND d.owner_user_id=o.author_user_id
                  AND (d.current_revision=r.revision_no OR (? AND r.revision_no=1 AND d.current_revision=2))
                WHERE o.content_id=? AND o.author_user_id=? AND o.company_id=? AND o.store_org_id=? AND o.revision_no=1
                """,(r,n)->new StoreRead(r.getString(1),r.getLong(2),r.getString(3),h.local(),h.sourceVersion()),
                storeReview,id,h.author(),h.company(),h.store());
            if(values.size()!=1)throw conflict();out.add(values.get(0));
        }
        if(out.stream().map(StoreRead::content).distinct().count()!=out.size())throw conflict();
        return java.util.List.copyOf(out);
    }
    private static long originalListingVersion(StoreRead x){
        try {
            var source=new com.fasterxml.jackson.databind.ObjectMapper().readTree(x.snapshot());
            var wanted=source.path("listingVersion").textValue();
            if(wanted==null||!wanted.matches("listing-v(?:0|[1-9][0-9]{0,18})")
                ||!"ON_SALE".equals(source.path("listingStatus").textValue())
                ||!Long.toString(x.listing()).equals(source.path("listingId").textValue()))throw conflict();
            return Long.parseLong(wanted.substring("listing-v".length()));
        }catch(com.fasterxml.jackson.core.JsonProcessingException|NumberFormatException wrong){throw conflict();}
    }
    private void requireStoreMember(Target t,StoreRead item,String aggregate){
        // v2 必须绑定确切 content；存在 v2 时绝不回退到旧单件或 v1。
        if(!valid(item.effect())||aggregate==null)throw conflict();
        var b=new MarketingHrBundleReceipt(jdbc);
        if(b.present(t)){
            if(!aggregate.equals(b.aggregate(t.source().caseRef(),t.version(),t.binding(),
                    MarketingHrBundleReceipt.Kind.STORE_DRAFT,item.content(),item.effect())))throw conflict();
        }else if(!item.effect().equals(aggregate)&&!new MarketingHrMixedReceipt(jdbc).matchesDraft(t,item.effect(),aggregate))throw conflict();
    }
    Target requireStoreContinuation(HrHandoffEffectiveVisibilityRpc.StoreQuery q) {
        var key=HrHandoffStoreContinuation.parse(q.run());
        var request=q.base();var source=exact(request.caseRef());
        return locked(source,()->{
            var v=head(source);
            if(v==null||v.phase()!=Phase.COMPLETE||v.target().version()!=request.version()||!v.target().binding().equals(request.target())
                    ||source.receiver()!=q.actor()||source.company()!=q.company()||v.target().originalStore()!=q.store())throw denied();
            var t=v.target();
            var four=phaseReceipts(t,Effect.EFFECTIVE);
            if(four.size()!=Domain.values().length||!request.receipt().equals(four.get(Domain.LISTING)))throw denied();
            var all=continuedStoreSources(t,q.actor(),q.broker());
            var match=all.stream().filter(x->x.content().equals(key.originalContentId())&&x.listing()==key.listing()).toList();
            if(match.size()!=1||originalListingVersion(match.get(0))!=key.listingVersion())throw denied();
            requireStoreMember(t,match.get(0),four.get(Domain.MARKETING));
            return t;
        });
    }
    java.util.List<MarketingHrCaseWorkflow.StationResource> storeContinuationLinks(Target t,long actor,long broker,
            java.util.List<MarketingHrCaseWorkflow.ManifestItem> archived){
        return locked(t.source(),()->{
            if(requireCurrent(t).phase()!=Phase.COMPLETE||actor!=t.source().receiver()||broker<1)throw denied();
            var four=phaseReceipts(t,Effect.EFFECTIVE);
            if(four.size()!=Domain.values().length)throw denied();
            var matches=continuedStoreSources(t,actor,broker);
            var links=new java.util.TreeMap<String,MarketingHrCaseWorkflow.StationResource>();
            var reviewed=storeReview?verifiedStoreMembers(t,matches):java.util.Map.<String,MarketingHrWorkflowSaveResponsibility.Draft>of();
            for(var match:matches){
                requireStoreMember(t,match,four.get(Domain.MARKETING));
                var row=archived.stream().filter(i->i.family()==Family.MARKETING_DRAFTS&&i.versionDigest().equals(match.sourceVersion())).toList();
                if(row.size()!=1||!match.content().matches("mwd-[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"))throw conflict();
                String suffix=UUID.randomUUID().toString().replace("-","").substring(0,12);
                var run=new HrHandoffStoreContinuation(t.source().caseRef(),t.version(),match.listing(),originalListingVersion(match),
                        UUID.fromString(match.content().substring(4)),suffix);
                var alias=row.get(0).itemRef();
                var path="/agent/supervisor/marketing-draft-runs/"+run.run()+"/commands";
                var member=reviewed.get(match.content());
                var pending=member==null?null:member.pending();
                // 只给原已冻结还有效的类型化提示，原会话、挑战、正文和图片均不能沿此读口传递。
                var input=pending!=null&&pending.deadline().isAfter(java.time.Instant.now())?java.util.Map.<String,Object>of(
                        "originalReview",java.util.Map.of("status","WAITING_HUMAN","originalDeadline",pending.deadline().toString(),
                                "originalRevision",pending.revision(),"canDecide",false),
                        "listingRef",java.util.Map.of("sourceSystem","legacy-local","sourceId",Long.toString(match.listing()))):null;
                if(links.put(alias,new MarketingHrCaseWorkflow.StationResource(alias,"STORE_DRAFT_CONTINUE",path,input))!=null)throw conflict();
            }
            return java.util.List.copyOf(links.values());
        });
    }
    private java.util.Map<String,MarketingHrWorkflowSaveResponsibility.Draft> verifiedStoreMembers(Target t,java.util.List<StoreRead> matches){
        if(matches.isEmpty())return java.util.Map.of();
        var b=new MarketingHrBundleReceipt(jdbc);
        boolean withTrade=b.present(t)&&b.entries(t,false).stream().anyMatch(e->e.member().kind()==MarketingHrBundleReceipt.Kind.TRADE_DRAFT);
        // 复用原域同一份双链验据，不另发签名/授权；本 ledger 已持 SERIALIZABLE 锁。
        var reader=new MarketingHrWorkflowSaveResponsibility(jdbc,new com.fasterxml.jackson.databind.ObjectMapper(),null,
                java.time.Clock.systemUTC(),true);
        if(predecessorVerifier!=null)reader.bindSuccessor(predecessorVerifier);
        var checked=reader.observeCommitted(t,withTrade);
        if(checked.size()<matches.size())throw conflict();
        var byContent=new java.util.HashMap<String,MarketingHrWorkflowSaveResponsibility.Draft>();
        for(var member:checked)if(byContent.put(member.content(),member)!=null)throw conflict();
        for(var match:matches){
            var member=byContent.get(match.content());
            if(member==null||!member.item().versionDigest().equals(match.sourceVersion()))throw conflict();
        }
        return java.util.Map.copyOf(byContent);
    }
    private record TradeWork(String id,long revision,String source,String version,String basis,String digest,String domain,String memberVersion,
                             long originalBroker,String originalAuth,long originalAuthor,String predecessor) { }
    private java.util.List<TradeWork> ownedTrade(Target t,long actor,long broker){
        if(requireCurrent(t).phase()!=Phase.COMPLETE||actor!=t.source().receiver()||broker<1)throw denied();
        var four=phaseReceipts(t,Effect.EFFECTIVE);
        if(four.size()!=Domain.values().length)throw denied();
        String market=four.get(Domain.MARKETING);
        var list=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
            SELECT h.old_draft_id,h.old_revision,r.source_id,r.listing_version,r.basis_ref,LOWER(HEX(r.content_digest)),
                   h.domain_receipt,b.member_version,b.member_effect,o.author_broker_id,o.auth_digest,o.author_user_id
              FROM marketing_hr_trade_draft_handler h
              JOIN marketing_hr_trade_draft_store_origin o ON o.draft_id=h.old_draft_id AND o.revision_no=h.old_revision
                AND o.author_user_id=h.outgoing_user_id AND o.company_id=h.company_id AND o.store_id=h.original_store
              JOIN marketing_trade_draft d ON d.draft_id=o.draft_id AND d.current_revision=o.revision_no AND d.actor_user_id=o.author_user_id
              JOIN marketing_trade_draft_revision r ON r.draft_id=o.draft_id AND r.revision=o.revision_no AND r.content_digest=o.content_digest
              JOIN %s b ON b.case_ref=h.case_ref AND b.version_no=h.case_version AND b.member_kind='TRADE_DRAFT'
                 AND b.member_id=h.old_draft_id AND b.member_effect IS NOT NULL
             WHERE h.case_ref=? AND h.case_version=? AND h.manifest_digest=? AND h.target_digest=? AND h.company_id=?
               AND h.original_store=? AND h.outgoing_user_id=? AND h.receiver_user_id=? AND h.receiver_broker_id=?
               AND r.source_system='legacy-local' AND r.marketing_use='COMPLETED_CASE' ORDER BY h.old_draft_id /* HR_PAGE */
            """.formatted(MarketingHrPagedReceipt.memberRelation(jdbc)),(r,n)->{
                var key=r.getString(1);var actual=new MarketingHrBundleReceipt(jdbc).aggregate(t.source().caseRef(),t.version(),
                       t.binding(),MarketingHrBundleReceipt.Kind.TRADE_DRAFT,key,r.getString(9));
                if(!market.equals(actual)||!market.equals(r.getString(7)))throw conflict();
                return new TradeWork(key,r.getLong(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),actual,r.getString(8),
                    r.getLong(10),r.getString(11),r.getLong(12),null);
            },t.source().caseRef().toString(),t.version(),t.manifestDigest(),t.binding(),t.source().company(),t.originalStore(),t.source().outgoing(),actor,broker);
        var all=new java.util.ArrayList<>(list);
        if(successor!=null){
            var heads=new MarketingHrSuccessorMember(jdbc);
            for(var id:heads.caseIds("TRADE_DRAFT",t)){
                var base=heads.tradeBase(id);var historical=heads.history(base).stream().filter(h->h.ref().equals(t.source().caseRef())&&h.version()==t.version()).toList();
                if(historical.size()!=1)throw conflict();var h=historical.get(0);
                if(h.holder()!=actor||h.broker()!=broker||h.company()!=t.source().company()||h.store()!=t.originalStore())throw conflict();
                var prior=heads.previousOf(base,t);
                if(!market.equals(new MarketingHrBundleReceipt(jdbc).aggregate(t.source().caseRef(),t.version(),t.binding(),MarketingHrBundleReceipt.Kind.TRADE_DRAFT,id,h.local())))throw conflict();
                var rows=jdbc.query("""
                    SELECT o.draft_id,o.revision_no,r.source_id,r.listing_version,r.basis_ref,LOWER(HEX(r.content_digest)),o.author_broker_id,o.auth_digest,o.author_user_id
                    FROM marketing_hr_trade_draft_store_origin o JOIN marketing_trade_draft d ON d.draft_id=o.draft_id AND d.current_revision=o.revision_no AND d.actor_user_id=o.author_user_id
                    JOIN marketing_trade_draft_revision r ON r.draft_id=o.draft_id AND r.revision=o.revision_no AND r.content_digest=o.content_digest
                    WHERE o.draft_id=? AND o.author_user_id=? AND o.company_id=? AND o.store_id=? AND r.source_system='legacy-local' AND r.marketing_use='COMPLETED_CASE'
                    """,(r,n)->new TradeWork(r.getString(1),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),market,h.sourceVersion(),
                        r.getLong(7),r.getString(8),r.getLong(9),MarketingHrSuccessorMember.witness(prior)),id,h.author(),h.company(),h.store());
                if(rows.size()!=1)throw conflict();all.add(rows.get(0));
            }
            var members=new MarketingHrBundleReceipt(jdbc);
            if(members.present(t)&&members.entries(t,false).stream().filter(m->m.member().kind()==MarketingHrBundleReceipt.Kind.TRADE_DRAFT).count()!=all.size())throw conflict();
            all.removeIf(x->{var head=heads.current(heads.tradeBase(x.id()));return !head.ref().equals(t.source().caseRef())||head.version()!=t.version();});
        }else {
            var members=new MarketingHrBundleReceipt(jdbc);
            if(members.present(t)&&members.entries(t,false).stream().filter(m->m.member().kind()==MarketingHrBundleReceipt.Kind.TRADE_DRAFT).count()!=all.size())throw conflict();
        }
        return java.util.List.copyOf(all);
    }
    boolean tradeStationVisible(Target t,long actor,long broker){
        return locked(t.source(),()->!ownedTrade(t,actor,broker).isEmpty());
    }
    java.util.List<MarketingHrCaseWorkflow.StationResource> tradeContinuationLinks(Target t,long actor,long broker,
            java.util.List<MarketingHrCaseWorkflow.ManifestItem> archived){
        return locked(t.source(),()->{
            var links=new java.util.ArrayList<MarketingHrCaseWorkflow.StationResource>();
            for(var x:ownedTrade(t,actor,broker)){
                var alias=HrHandoffCompletionEvidence.digest("hr-original-completed-trade-draft:v1\n"+
                    HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore())+"\n"+x.id());
                if(archived.stream().filter(i->i.family()==Family.MARKETING_DRAFTS&&i.itemRef().equals(alias)
                        &&i.versionDigest().equals(x.memberVersion())).count()!=1)throw conflict();
                var accepted=mq==null?null:mq.coveredDraft(x.id(),x.revision(),x.originalAuthor(),t.source().company(),t.originalStore()).orElse(null);
                if(accepted!=null){
                    String fact;
                    try{fact=HrHandoffStoreDraftJoin.completedListingPointer(t,Long.parseLong(x.source()),
                            Long.parseLong(x.version().substring("listing-v".length())),x.basis());}
                    catch(RuntimeException malformed){throw conflict();}
                    // 这是原域带收据的同版只读事项；不把原草稿、部门目标/经办人、确认或任何写链接交给接手人。
                    String currentVersion=MarketingHrTradeCaseResponsibility.memberVersion(alias,fact,x.revision(),x.originalBroker(),x.digest(),x.originalAuth(),accepted);
                    if(x.predecessor()!=null)currentVersion=HrHandoffCompletionEvidence.digest(currentVersion+"\n"+x.predecessor());
                    if(!x.memberVersion().equals(currentVersion))throw conflict();
                    links.add(new MarketingHrCaseWorkflow.StationResource(alias,"CASE_MQ_ORIGINAL_READ_ONLY",
                            "/marketing/handoff/cases/"+t.source().caseRef()+"/versions/"+t.version()+"/participant-list?handoff=hr&view=work",
                            java.util.Map.of("originalMessageKey",accepted.messageKey(),"originalReceiptId",accepted.receiptId(),
                                     "originalDeadline",accepted.originalDeadline().toString(),"status",accepted.status(),"externalPublished",false)));
                    continue;
                }else {
                    String currentVersion=MarketingHrTradeCaseResponsibility.memberVersion(alias,
                        HrHandoffStoreDraftJoin.completedListingPointer(t,Long.parseLong(x.source()),
                             Long.parseLong(x.version().substring("listing-v".length())),x.basis()),x.revision(),x.originalBroker(),x.digest(),x.originalAuth(),null);
                    if(x.predecessor()!=null)currentVersion=HrHandoffCompletionEvidence.digest(currentVersion+"\n"+x.predecessor());
                    if(!x.memberVersion().equals(currentVersion))throw conflict();
                }
                var input=java.util.Map.<String,Object>of("expectedRevision",0,
                      "handoff",java.util.Map.of("caseRef",t.source().caseRef(),"caseVersion",t.version(),"manifestDigest",t.manifestDigest(),
                             "originalDraft",x.id(),"originalRevision",x.revision(),"originalContentDigest",x.digest()),
                      "candidate",java.util.Map.of("listingRef",java.util.Map.of("sourceSystem","legacy-local","sourceId",x.source()),
                             "marketingUse","COMPLETED_CASE","expectedListingVersion",x.version(),"expectedBasisRef",x.basis()));
                links.add(new MarketingHrCaseWorkflow.StationResource(alias,"TRADE_DRAFT_CONTINUE","/marketing/drafts/v2/trade",input));
            }
            return java.util.List.copyOf(links);
        });
    }
    boolean storeSaveStationVisible(Target t,long actor,long broker){
        return locked(t.source(),()->{
            if(requireCurrent(t).phase()!=Phase.COMPLETE||actor!=t.source().receiver()||broker<1)return false;
            var owned=successor==null?jdbc.queryForList("""
                 SELECT h.effective_receipt FROM marketing_hr_workflow_save_handler h
                 WHERE h.case_ref=? AND h.case_version=? AND h.target_digest=? AND h.original_store=?
                   AND h.receiver_user_id=? AND h.receiver_broker_id=? AND h.author_user_id=? AND h.effective_receipt IS NOT NULL
                 """,String.class,t.source().caseRef().toString(),t.version(),t.binding(),t.originalStore(),actor,broker,t.source().outgoing()):
                 continuedStoreSources(t,actor,broker).stream().map(StoreRead::effect).toList();
            var receipts=phaseReceipts(t,Effect.EFFECTIVE);
            if(receipts.size()!=Domain.values().length||owned.isEmpty())return false;
            String aggregate=receipts.get(Domain.MARKETING);
            var bundle=new MarketingHrBundleReceipt(jdbc);
            if(!bundle.present(t))return owned.size()==1&&(owned.get(0).equals(aggregate)||new MarketingHrMixedReceipt(jdbc).matchesDraft(t,owned.get(0),aggregate));
            if(bundle.entries(t,false).stream().filter(x->x.member().kind()==MarketingHrBundleReceipt.Kind.STORE_DRAFT).count()<owned.size())
                return false;
            return owned.stream().allMatch(local->aggregate.equals(bundle.aggregate(t.source().caseRef(),t.version(),t.binding(),
                MarketingHrBundleReceipt.Kind.STORE_DRAFT,null,local)));
        });
    }
    ActorAction action(Target target,Action action) { return locked(target.source(),()->{ requireCurrent(target); return lookupAction(target,action); }); }
    ActorAction recordUser(Target target,Action action,long actor,UUID request,String command) {
        // 仅包内 ledger 回归；实际编排必须通过带真实 Auth 证明的重载，恢复明确拒绝缺证明。
        return recordUser(target,action,actor,request,command,null);
    }
    ActorAction recordUser(Target target,Action action,long actor,UUID request,String command,String proof) {
        return recordUser(target,action,actor,request,command,proof,MarketingHrCaseWorkflow.ActivationFence.NONE,()->{});
    }
    ActorAction recordUser(Target target,Action action,long actor,UUID request,String command,String proof,
            MarketingHrCaseWorkflow.ActivationFence fence,Runnable requireLiveAuth) {
        Objects.requireNonNull(fence);Objects.requireNonNull(requireLiveAuth);
        return locked(target.source(),fence.lockRoot(),()->{
            var before=requireCurrent(target);
            if (actor<=0 || request==null || !valid(command) || action==null || action==Action.REVIEW_RECEIPT_READ || HrHandoffAuthorityRpc.manifestRead(action)||HrHandoffAuthorityRpc.statusRead(action)) throw denied();
            if (action==Action.RECIPIENT_ACCEPT ? actor!=target.source().receiver()
                    : actor==target.source().receiver() || actor==target.source().outgoing()) throw denied();
            var next=new ActorAction(actor,request,command);
            var previous=lookupAction(target,action);
            if (previous!=null) {
                if (!previous.equals(next)) throw conflict();
                return previous;
            }
            var accept=lookupAction(target,Action.RECIPIENT_ACCEPT);
            var review=lookupAction(target,Action.INDEPENDENT_REVIEW);
            var phase=switch(action) {
                case RECIPIENT_ACCEPT -> { if (before.phase()!=Phase.FROZEN) throw conflict(); yield Phase.ACCEPTED; }
                case INDEPENDENT_REVIEW -> { if (before.phase()!=Phase.ACCEPTED || accept==null || accept.actor()==actor) throw conflict(); yield Phase.APPROVED; }
                case INDEPENDENT_REJECT -> {
                    if (before.phase()!=Phase.ACCEPTED || accept==null || accept.actor()==actor) throw conflict();
                    yield Phase.REJECTED;
                }
                case REVIEW_REVOKE -> {
                    if (before.phase()!=Phase.APPROVED || review==null || review.actor()!=actor) throw conflict();
                    yield Phase.REJECTED;
                }
                case REVIEW_RECEIPT_READ, RECIPIENT_MANIFEST_READ, REVIEW_MANIFEST_READ, RECIPIENT_STATUS_READ, REVIEW_STATUS_READ -> throw denied(); // 所有只读短证都不入决议簿。
                case ACTIVATE -> {
                    if (before.phase()!=Phase.APPROVED || review==null || review.actor()!=actor
                            || phaseReceipts(target,Effect.PREPARED_NO_EFFECT).size()!=Domain.values().length) throw conflict();
                    // 实时许可核验与本案提交共享上游出版行锁，不能在远程审权和正式写入之间漏掉已提交的撤回。
                    fence.requireCurrent().run();
                    requireLiveAuth.run();
                    yield Phase.APPLYING;
                }
            };
            var existing=jdbc.queryForList("SELECT action_name FROM marketing_hr_case_user_action WHERE case_ref=? AND request_id=? LIMIT 2",
                    String.class,target.source().caseRef().toString(),request.toString());
            if (!existing.isEmpty()) throw conflict();
            updateOne("INSERT INTO marketing_hr_case_user_action(case_ref,version_no,action_name,actor_id,request_id,action_digest,auth_wire) VALUES(?,?,?,?,?,?,?)",
                    target.source().caseRef().toString(),target.version(),action.name(),actor,request.toString(),command,proof);
            advance(target,before.phase(),phase);
            return next;
        });
    }
    void markBrokerDrift(Target target) {
        locked(target.source(),()->{
            var stage=requireCurrent(target).phase();
            if (stage==Phase.ACCEPTED || stage==Phase.APPROVED) advance(target,stage,Phase.STALE);
            return null;
        });
    }
    String storedAuthority(Target target,Action action) {
        return locked(target.source(),()->{
            requireCurrent(target);
            var wire=jdbc.queryForList("SELECT auth_wire FROM marketing_hr_case_user_action WHERE case_ref=? AND version_no=? AND action_name=?",
                    String.class,target.source().caseRef().toString(),target.version(),action.name());
            if (wire.size()!=1 || wire.get(0)==null || wire.get(0).length()>1024) throw denied();
            return wire.get(0);
        });
    }
    Map<Domain,String> receipts(Target target,Effect effect) {
        return locked(target.source(),()->{ requireCurrent(target); return Map.copyOf(phaseReceipts(target,effect)); });
    }
    boolean releasePrepared(UUID ref,long version,String target,Domain domain,String preparedReceipt) {
        if (ref==null || version<1 || !valid(target) || domain==null || !valid(preparedReceipt)) throw denied();
        var source=exact(ref);
        return locked(source,()->{
            var versions=jdbc.query("SELECT original_store_id,manifest_digest,phase FROM marketing_hr_case_version WHERE case_ref=? AND version_no=?",
                    (r,n)->new Version(new Target(source,r.getLong(1),version,r.getString(2)),null,Phase.valueOf(r.getString(3))),ref.toString(),version);
            if (versions.size()!=1 || !target.equals(versions.get(0).target().binding())) return false;
            var selected=versions.get(0);
            var recorded=phaseReceipts(selected.target(),Effect.PREPARED_NO_EFFECT).get(domain);
            if (recorded!=null && !recorded.equals(preparedReceipt)) return false;
            var applied=phaseReceipts(selected.target(),Effect.EFFECTIVE);
            if (selected.phase()==Phase.COMPLETE) return recorded!=null && applied.containsKey(domain);
            if (selected.phase()==Phase.APPLYING || !applied.isEmpty()) return false;
            var current=head(source);
            // 原预备回包丢失也可释放，但只在这份原业务版本已被独审撤回或确信已被取代。
            return selected.phase()==Phase.REJECTED || selected.phase()==Phase.STALE || (current!=null && current.target().version()>version);
        });
    }
    record PredecessorAction(ActorAction action,String wire) { }
    record CompletedPredecessor(Target target,Map<Domain,String> prepared,Map<Domain,String> effective,
                                Map<Action,PredecessorAction> actions) { }
    CompletedPredecessor completedPredecessor(UUID ref,long version,String binding) {
        if(ref==null||version<1||!valid(binding)||!TransactionSynchronizationManager.isActualTransactionActive()
                ||!TransactionSynchronizationManager.hasResource(jdbc.getDataSource())
                ||!Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE)
                     .equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel()))throw denied();
        // 旧案 COMPLETE 不可反转；在本域同一可串行化快照核完整正本，不开新事务、不按倒序锁另一案。
        var v=head(exact(ref));
        if(v==null||v.phase()!=Phase.COMPLETE||v.target().version()!=version||!binding.equals(v.target().binding()))throw fail();
        var target=v.target();
        var prepared=phaseReceipts(target,Effect.PREPARED_NO_EFFECT);
        var effective=phaseReceipts(target,Effect.EFFECTIVE);
        if(prepared.size()!=Domain.values().length||effective.size()!=Domain.values().length)throw fail();
        var actions=new EnumMap<Action,PredecessorAction>(Action.class);
        for(var kind:java.util.List.of(Action.RECIPIENT_ACCEPT,Action.INDEPENDENT_REVIEW,Action.ACTIVATE)){
            var rows=jdbc.query("""
                 SELECT actor_id,request_id,action_digest,auth_wire FROM marketing_hr_case_user_action
                 WHERE case_ref=? AND version_no=? AND action_name=?
                 """,(rs,n)->new PredecessorAction(new ActorAction(rs.getLong(1),UUID.fromString(rs.getString(2)),rs.getString(3)),
                       rs.getString(4)),ref.toString(),version,kind.name());
            if(rows.size()!=1||rows.get(0).wire()==null||rows.get(0).wire().length()>1024)throw fail();
            actions.put(kind,rows.get(0));
        }
        return new CompletedPredecessor(target,Map.copyOf(prepared),Map.copyOf(effective),Map.copyOf(actions));
    }
    CompletedPredecessor completedVisibility(HrHandoffEffectiveVisibilityRpc.Query q) {
        if(q==null||q.use()!=HrHandoffEffectiveVisibilityRpc.Purpose.VISIBLE_AFTER_COMPLETE
                ||TransactionSynchronizationManager.isActualTransactionActive())throw denied();
        try {
            return Objects.requireNonNull(visibilityRead.execute(status->{
                // 只读固定同一库快照：COMPLETE 不再推进或改写，仍每次重新核最新案版、八收据和三份原签。
                var v=head(exact(q.caseRef()));
                if(v==null||v.phase()!=Phase.COMPLETE||v.target().version()!=q.version()||!q.target().equals(v.target().binding()))throw conflict();
                var t=v.target();
                var prepared=new EnumMap<Domain,String>(Domain.class);
                var effective=new EnumMap<Domain,String>(Domain.class);
                jdbc.query("""
                    SELECT domain_name,effect_name,receipt_id FROM marketing_hr_case_domain_receipt
                     WHERE case_ref=? AND version_no=?
                    """,r->{
                    var effect=Effect.valueOf(r.getString(2));
                    var rows=effect==Effect.PREPARED_NO_EFFECT?prepared:effective;
                    String value=r.getString(3);
                    if(!valid(value)||rows.put(Domain.valueOf(r.getString(1)),value)!=null)throw fail();
                },q.caseRef().toString(),q.version());
                if(effective.size()!=Domain.values().length||!q.receipt().equals(effective.get(q.domain()))
                        ||prepared.size()!=Domain.values().length)throw conflict();
                var actions=new EnumMap<Action,PredecessorAction>(Action.class);
                jdbc.query("""
                    SELECT action_name,actor_id,request_id,action_digest,auth_wire
                    FROM marketing_hr_case_user_action WHERE case_ref=? AND version_no=?
                       AND action_name IN ('RECIPIENT_ACCEPT','INDEPENDENT_REVIEW','ACTIVATE')
                    """,r->{
                    var a=Action.valueOf(r.getString(1));
                    String wire=r.getString(5);
                    if(wire==null||wire.length()>1024)throw denied();
                    if(actions.put(a,new PredecessorAction(new ActorAction(r.getLong(2),UUID.fromString(r.getString(3)),r.getString(4)),wire))!=null)
                        throw fail();
                },q.caseRef().toString(),q.version());
                if(actions.size()!=3)throw conflict();
                return new CompletedPredecessor(t,Map.copyOf(prepared),Map.copyOf(effective),Map.copyOf(actions));
            }));
        } catch(DataAccessException|TransactionException unavailable){throw fail();}
    }
    Target visibleTargetIfComplete(UUID ref,long version,String target) {
        if (ref==null || version<1 || !valid(target)) throw denied();
        var source=exact(ref);
        return locked(source,()->{
            var v=head(source);
            return v!=null && v.phase()==Phase.COMPLETE && version==v.target().version() && target.equals(v.target().binding()) ? v.target() : null;
        });
    }
    boolean effectiveForDomainReceipt(UUID ref,long version,String target,Domain domain,String exactReceipt) {
        if (ref==null || version<1 || !valid(target) || domain==null || !valid(exactReceipt)) throw denied();
        var source=exact(ref);
        return locked(source,()->{
            var v=head(source);
            return v!=null && v.target().version()==version && target.equals(v.target().binding()) && v.phase()==Phase.COMPLETE
                    && allEffectsMatch(v.target(),domain,exactReceipt);
        });
    }
    boolean effectiveFor(Target target,Domain domain,String exactReceipt) {
        if (domain==null || !valid(exactReceipt)) throw denied();
        return locked(target.source(),()->requireCurrent(target).phase()==Phase.COMPLETE
                && allEffectsMatch(target,domain,exactReceipt));
    }
    private boolean allEffectsMatch(Target target,Domain domain,String receipt){
        var found=phaseReceipts(target,Effect.EFFECTIVE);
        return found.size()==Domain.values().length&&receipt.equals(found.get(domain));
    }
    enum PendingStatus { PENDING, STALE, AUTH_INVALIDATED, CANCELLED, VERIFIED }
    record PendingReview(Target target,long actor,String accept,HrHandoffReviewCommandRpc.IntentReceipt receipt,PendingStatus status) { }
    private PendingReview lookupPendingReview(Target t){
        var rows=jdbc.query("""
                SELECT target_digest,request_id,actor_id,recipient_accept_digest,command_digest,command_recorded,command_deadline,
                 receipt_issued,receipt_expires,receipt_key_id,receipt_signature,status
                FROM marketing_hr_case_review_pending WHERE case_ref=? AND version_no=?
                """,(r,n)->{
                    if(!t.binding().equals(r.getString(1)))throw conflict();
                    var receipt=new HrHandoffReviewCommandRpc.IntentReceipt(r.getString(1),UUID.fromString(r.getString(2)),r.getLong(3),r.getString(4),r.getString(5),
                            r.getLong(6),r.getLong(7),r.getLong(8),r.getLong(9),r.getString(10),r.getString(11));
                    return new PendingReview(t,r.getLong(3),r.getString(4),receipt,PendingStatus.valueOf(r.getString(12)));
                },t.source().caseRef().toString(),t.version());
        if(rows.size()>1)throw conflict();
        return rows.isEmpty()?null:rows.get(0);
    }
    PendingReview pendingReview(Target t){
        return locked(t.source(),()->{requireCurrent(t);return lookupPendingReview(t);});
    }
    // 原真实独审请求只进入待核；实际APPROVED不得在这里创建。
    PendingReview recordPendingReview(Target t,long actor,UUID request,String accept,HrHandoffReviewCommandRpc.IntentReceipt receipt,Pin auth,
                                      java.time.Clock clock){
        if(t==null||request==null||receipt==null||auth==null||clock==null||!valid(accept)||actor<=0
                ||actor==t.source().outgoing()||actor==t.source().receiver())throw denied();
        receipt.verify(t,request,actor,accept,auth,clock.instant());
        return locked(t.source(),()->{
            var version=requireCurrent(t);var accepted=lookupAction(t,Action.RECIPIENT_ACCEPT);
            if(version.phase()!=Phase.ACCEPTED||accepted==null||accepted.actor()!=t.source().receiver()||!accept.equals(accepted.digest())
                    ||lookupAction(t,Action.INDEPENDENT_REVIEW)!=null)throw conflict();
            var recorded=lookupPendingReview(t);
            if(recorded!=null){
                if(recorded.status()!=PendingStatus.PENDING||recorded.actor()!=actor||!recorded.accept().equals(accept)
                        ||!recorded.receipt().request().equals(request)||!recorded.receipt().commandDigest().equals(receipt.commandDigest())
                        ||recorded.receipt().recorded()!=receipt.recorded()||recorded.receipt().deadline()!=receipt.deadline())throw conflict();
                // 重读原已验的历史待核回执不刷新原有效期或覆盖旧记录。
                recorded.receipt().verify(t,request,actor,accept,auth,java.time.Instant.ofEpochSecond(recorded.receipt().issued()));
                receipt.verify(t,request,actor,accept,auth,clock.instant());return recorded;
            }
            receipt.verify(t,request,actor,accept,auth,clock.instant());
            updateOne("""
                    INSERT INTO marketing_hr_case_review_pending(case_ref,version_no,target_digest,request_id,actor_id,recipient_accept_digest,command_digest,
                      command_recorded,command_deadline,receipt_issued,receipt_expires,receipt_key_id,receipt_signature,status)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,'PENDING')
                    """,t.source().caseRef().toString(),t.version(),t.binding(),request.toString(),actor,accept,receipt.commandDigest(),
                    receipt.recorded(),receipt.deadline(),receipt.issued(),receipt.expires(),receipt.keyId(),receipt.signature());
            receipt.verify(t,request,actor,accept,auth,clock.instant());
            return new PendingReview(t,actor,accept,receipt,PendingStatus.PENDING);
        });
    }
    /** 实际独审的短原动作证明与原待核状态、原确认、原账本审批一并提交；不产生准备或生效。 */
    ActorAction completePendingReview(HrHandoffBackgroundReviewRpc.Request request,HrHandoffBackgroundReviewRpc.Reply reply,
                                      Pin marketing,Pin auth,java.time.Clock clock){
        if(request==null||reply==null||clock==null)throw denied();
        var t=request.target();request.verify(marketing,clock.instant());
        return locked(t.source(),()->{
            var before=requireCurrent(t);var pending=lookupPendingReview(t);var accepted=lookupAction(t,Action.RECIPIENT_ACCEPT);
            if(before.phase()!=Phase.ACCEPTED||pending==null||pending.status()!=PendingStatus.PENDING||accepted==null
                    ||accepted.actor()!=t.source().receiver()||!pending.accept().equals(accepted.digest())
                    ||!pending.receipt().request().equals(request.userRequest())||!pending.receipt().commandDigest().equals(request.command())
                    ||lookupAction(t,Action.INDEPENDENT_REVIEW)!=null)throw conflict();
            var original=pending.receipt();
            original.verify(t,request.userRequest(),pending.actor(),pending.accept(),auth,java.time.Instant.ofEpochSecond(original.issued()));
            var now=clock.instant();request.verify(marketing,now);
            if(now.getEpochSecond()>=original.deadline())throw new AuthzException(AuthzErrorCode.EXPIRED);
            reply.verify(request,pending.actor(),pending.accept(),auth,now);
            // 原接手确认必须是真实历史Auth签名，且当前完成核的是同一原接手经纪。
            var wires=jdbc.queryForList("SELECT auth_wire FROM marketing_hr_case_user_action WHERE case_ref=? AND version_no=? AND action_name='RECIPIENT_ACCEPT'",
                    String.class,t.source().caseRef().toString(),t.version());
            if(wires.size()!=1||wires.get(0)==null)throw denied();
            try{
                var parts=wires.get(0).split("\n",-1);
                if(parts.length!=7)throw denied();
                long issued=Long.parseLong(parts[1]),expires=Long.parseLong(parts[2]),broker=Long.parseLong(parts[6]);
                if(issued>now.getEpochSecond()||broker!=reply.actual().recipientBroker()
                        ||!accepted.digest().equals(MarketingHrCaseWorkflow.actionDigest(Action.RECIPIENT_ACCEPT,t,accepted.actor(),accepted.request(),t.manifestDigest())))throw denied();
                var seal=new UserSeal(Action.RECIPIENT_ACCEPT,t.binding(),accepted.request(),accepted.actor(),broker,parts[0],parts[3],issued,expires,parts[4],parts[5]);
                seal.verify(Action.RECIPIENT_ACCEPT,t,accepted.request(),accepted.actor(),parts[0],t.manifestDigest(),auth,java.time.Instant.ofEpochSecond(issued));
            }catch(IllegalArgumentException bad){throw denied();}
            var same=jdbc.queryForList("SELECT action_name FROM marketing_hr_case_user_action WHERE case_ref=? AND request_id=? LIMIT 2",
                    String.class,t.source().caseRef().toString(),request.userRequest().toString());
            if(!same.isEmpty())throw conflict();
            var digest=MarketingHrCaseWorkflow.actionDigest(Action.INDEPENDENT_REVIEW,t,pending.actor(),request.userRequest(),pending.accept());
            updateOne("INSERT INTO marketing_hr_case_user_action(case_ref,version_no,action_name,actor_id,request_id,action_digest,auth_wire) VALUES(?,?,?,?,?,?,?)",
                    t.source().caseRef().toString(),t.version(),Action.INDEPENDENT_REVIEW.name(),pending.actor(),request.userRequest().toString(),digest,
                    MarketingHrCaseWorkflow.authorityWire(reply.actual()));
            updateOne("""
                    UPDATE marketing_hr_case_review_pending SET status='VERIFIED' WHERE case_ref=? AND version_no=? AND command_digest=? AND status='PENDING'
                    """,t.source().caseRef().toString(),t.version(),request.command());
            advance(t,Phase.ACCEPTED,Phase.APPROVED);
            var end=clock.instant();request.verify(marketing,end);reply.verify(request,pending.actor(),pending.accept(),auth,end);
            return new ActorAction(pending.actor(),request.userRequest(),digest);
        });
    }
    // 仅供实际工作进程在已证失配/失权/撤回后调用；不能凭此推进审批、准备或生效。
    void invalidatePendingReview(Target t,UUID request,String commandDigest,PendingStatus reason){
        if(reason!=PendingStatus.STALE&&reason!=PendingStatus.AUTH_INVALIDATED&&reason!=PendingStatus.CANCELLED)throw conflict();
        locked(t.source(),()->{
            var version=requireCurrent(t);var pending=lookupPendingReview(t);
            if(pending==null||!pending.receipt().request().equals(request)||!pending.receipt().commandDigest().equals(commandDigest))throw conflict();
            if(pending.status()==reason)return null;
            if(version.phase()!=Phase.ACCEPTED||pending.status()!=PendingStatus.PENDING||lookupAction(t,Action.INDEPENDENT_REVIEW)!=null)throw conflict();
            updateOne("UPDATE marketing_hr_case_review_pending SET status=? WHERE case_ref=? AND version_no=? AND status='PENDING'",
                    reason.name(),t.source().caseRef().toString(),t.version());
            advance(t,Phase.ACCEPTED,reason==PendingStatus.CANCELLED?Phase.REJECTED:Phase.STALE);
            return null;
        });
    }

    // 中央阶段真源：同一锁内取得原命令、历史原审批及真实提交/效果情况；不接受局部票冒充整域票。
    record CommandState(PendingReview pending,ActorAction accepted,ActorAction approval,String approvalWire,Phase phase,
                        ActorAction activation,String activationWire,Map<Domain,String> prepared) { }
    CommandState commandState(HrHandoffCommandStateRpc.Query query){
        var t=query.target();
        return locked(t.source(),()->{
            var versions=jdbc.query("SELECT original_store_id,manifest_digest,phase FROM marketing_hr_case_version WHERE case_ref=? AND version_no=?",
                    (r,n)->new Version(new Target(t.source(),r.getLong(1),t.version(),r.getString(2)),null,Phase.valueOf(r.getString(3))),
                    t.source().caseRef().toString(),t.version());
            if(versions.size()!=1||!t.equals(versions.get(0).target()))throw conflict();
            var phase=versions.get(0).phase();var pending=lookupPendingReview(t);var accepted=lookupAction(t,Action.RECIPIENT_ACCEPT);
            if(pending==null||accepted==null||!pending.receipt().request().equals(query.request())
                    ||!pending.receipt().commandDigest().equals(query.command())||!pending.accept().equals(accepted.digest())
                    ||accepted.actor()!=t.source().receiver())throw conflict();
            var approval=lookupAction(t,Action.INDEPENDENT_REVIEW);String wire=null,activationWire=null;ActorAction activation=null;Map<Domain,String> prepared=Map.of();
            if(query.purpose()==HrHandoffCommandStateRpc.Purpose.RELEASE_PARTIAL){
                if((phase!=Phase.STALE&&phase!=Phase.REJECTED)||lookupAction(t,Action.ACTIVATE)!=null
                        ||!phaseReceipts(t,Effect.EFFECTIVE).isEmpty())throw conflict();
            }else if(query.purpose()==HrHandoffCommandStateRpc.Purpose.COMMITTED_EFFECT){
                requireCurrent(t);
                if((phase!=Phase.APPLYING&&phase!=Phase.COMPLETE)||pending.status()!=PendingStatus.VERIFIED||approval==null
                        ||approval.actor()!=pending.actor()||!approval.request().equals(query.request()))throw conflict();
                activation=lookupAction(t,Action.ACTIVATE);prepared=phaseReceipts(t,Effect.PREPARED_NO_EFFECT);
                if(activation==null||activation.actor()!=approval.actor()||!activation.request().equals(HrHandoffAuthorityRpc.activationKey(t,approval.request()))
                        ||prepared.size()!=Domain.values().length)throw conflict();
                var expectedFence=HrHandoffCompletionEvidence.digest(approval.digest()+"\n"+String.join("\n",java.util.Arrays.stream(Domain.values()).map(prepared::get).toList()));
                if(!activation.digest().equals(MarketingHrCaseWorkflow.actionDigest(Action.ACTIVATE,t,activation.actor(),activation.request(),expectedFence)))throw conflict();
                for(var d:Domain.values()){
                    var last=finalRow(t,d,null);
                    if(last==null||last.prepared()==null||!last.prepared().equals(prepared.get(d))
                            ||d==query.domain()&&!last.partial().equals(query.partialRef()))throw conflict();
                }
                wire=exactActionWire(t,Action.INDEPENDENT_REVIEW);activationWire=exactActionWire(t,Action.ACTIVATE);
            }else{
                requireCurrent(t);
                if(query.purpose()==HrHandoffCommandStateRpc.Purpose.AUTH_PENDING){
                    if(phase!=Phase.ACCEPTED||pending.status()!=PendingStatus.PENDING||approval!=null)throw conflict();
                }else{
                    if(phase!=Phase.APPROVED||pending.status()!=PendingStatus.VERIFIED||approval==null
                            ||approval.actor()!=pending.actor()||!approval.request().equals(pending.receipt().request()))throw conflict();
                    var proof=jdbc.queryForList("SELECT auth_wire FROM marketing_hr_case_user_action WHERE case_ref=? AND version_no=? AND action_name='INDEPENDENT_REVIEW'",
                            String.class,t.source().caseRef().toString(),t.version());
                    if(proof.size()!=1||proof.get(0)==null)throw conflict();wire=proof.get(0);
                }
            }
            return new CommandState(pending,accepted,approval,wire,phase,activation,activationWire,prepared);
        });
    }

    /** 只消费Auth独立签的本原命令真实失效状态；不读取未知403为撤权、也不修改已提交历史。 */
    boolean recordCurrentInvalidation(HrHandoffInventoryEvidenceRpc.Request q,HrHandoffInventoryEvidenceRpc.CurrentView view,Pin market,Pin auth,java.time.Clock clock){
        if(q==null||view==null||q.step()!=HrHandoffInventoryEvidenceRpc.Step.BEGIN)throw conflict();
        q.verify(market,clock.instant());view.verify(q,auth,clock.instant());
        if(view.state()==HrHandoffInventoryEvidenceRpc.CurrentState.CURRENT)return false;
        var t=q.target();
        return locked(t.source(),()->{
            var version=requireCurrent(t);var pending=lookupPendingReview(t);var review=lookupAction(t,Action.INDEPENDENT_REVIEW);
            boolean accepted=version.phase()==Phase.ACCEPTED;
            if(pending==null||accepted!=(q.mode()==HrHandoffInventoryEvidenceRpc.Mode.SOURCE_RECHECK)
                    ||(accepted?(pending.status()!=PendingStatus.PENDING||review!=null)
                       :(version.phase()!=Phase.APPROVED||pending.status()!=PendingStatus.VERIFIED||review==null
                         ||review.actor()!=pending.actor()||!review.request().equals(q.userRequest())))
                    ||!pending.receipt().request().equals(q.userRequest())||!pending.receipt().commandDigest().equals(q.command())
                    ||lookupAction(t,Action.ACTIVATE)!=null||!phaseReceipts(t,Effect.EFFECTIVE).isEmpty())throw conflict();
            q.verify(market,clock.instant());view.verify(q,auth,clock.instant());
            updateOne("""
                 UPDATE marketing_hr_case_review_pending SET status='AUTH_INVALIDATED',invalidated_reason=?,withdrawn_permission=?,
                     invalidation_request=?,invalidation_evidence=?
                 WHERE case_ref=? AND version_no=? AND command_digest=? AND status=?
                 """,view.state().name(),view.withdrawnPermission(),evidence(q),evidence(view),
                 t.source().caseRef().toString(),t.version(),q.command(),pending.status().name());
            advance(t,version.phase(),Phase.STALE);return true;
        });
    }

    void invalidateApprovedExecution(Target t,UUID request,String command,PendingStatus reason){
        if(reason!=PendingStatus.STALE&&reason!=PendingStatus.AUTH_INVALIDATED)throw conflict();
        locked(t.source(),()->{
            var version=requireCurrent(t);var original=lookupPendingReview(t);
            var review=lookupAction(t,Action.INDEPENDENT_REVIEW);
            if(version.phase()!=Phase.APPROVED||original==null||original.status()!=PendingStatus.VERIFIED
                    ||!original.receipt().request().equals(request)||!original.receipt().commandDigest().equals(command)
                    ||review==null||!review.request().equals(request)||review.actor()!=original.actor()
                    ||lookupAction(t,Action.ACTIVATE)!=null||!phaseReceipts(t,Effect.EFFECTIVE).isEmpty())throw conflict();
            updateOne("UPDATE marketing_hr_case_review_pending SET status=? WHERE case_ref=? AND version_no=? AND command_digest=? AND status='VERIFIED'",
                    reason.name(),t.source().caseRef().toString(),t.version(),command);
            advance(t,Phase.APPROVED,Phase.STALE);return null;
        });
    }

    private String exactActionWire(Target t,Action action){
        var rows=jdbc.queryForList("SELECT auth_wire FROM marketing_hr_case_user_action WHERE case_ref=? AND version_no=? AND action_name=?",
                String.class,t.source().caseRef().toString(),t.version(),action.name());
        if(rows.size()!=1||rows.get(0)==null)throw conflict();return rows.get(0);
    }

    /** 仅内部已验分页回执的持久游标，不形成域准备、授权或任何业务生效。 */
    private record BatchRow(int sequence,Family family,int offset,String page,String approval,String receipt) { }
    private BatchRow latestBatch(Target t,Domain domain,Effect effect) {
        var rows=jdbc.query("""
                SELECT page_sequence,family_name,page_offset,page_digest,approval_digest,receipt_id
                FROM marketing_hr_case_batch_progress WHERE case_ref=? AND version_no=? AND domain_name=? AND effect_name=?
                ORDER BY page_sequence DESC LIMIT 1
                """,(r,n)->new BatchRow(r.getInt(1),Family.valueOf(r.getString(2)),r.getInt(3),r.getString(4),r.getString(5),r.getString(6)),
                t.source().caseRef().toString(),t.version(),domain.name(),effect.name());
        Long total=jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_hr_case_batch_progress
                WHERE case_ref=? AND version_no=? AND domain_name=? AND effect_name=?
                """,Long.class,t.source().caseRef().toString(),t.version(),domain.name(),effect.name());
        if(total==null||(rows.isEmpty()?total!=0:total!=1L+rows.get(0).sequence()))throw conflict();
        return rows.isEmpty()?null:rows.get(0);
    }
    private HrHandoffBatchPlan requireBatchPlan(Target t,Domain domain,Effect effect,String approval) {
        var version=requireCurrent(t);
        var decision=lookupAction(t,Action.INDEPENDENT_REVIEW);
        if(domain==null||effect==null||!valid(approval)||decision==null||!approval.equals(decision.digest())
                ||(effect==Effect.PREPARED_NO_EFFECT ? version.phase()!=Phase.APPROVED
                    : version.phase()!=Phase.APPLYING||!phaseReceipts(t,Effect.PREPARED_NO_EFFECT).containsKey(domain)))
            throw conflict();
        return HrHandoffBatchPlan.fromFrozenManifest(t,version.manifest());
    }
    private java.util.Optional<HrHandoffBatchPlan.Page> pendingBatch(Target t,Domain domain,Effect effect,String approval,HrHandoffBatchPlan plan){
        var last=latestBatch(t,domain,effect);
        if(last==null)return java.util.Optional.of(plan.first(domain));
        var page=plan.page(last.family(),last.offset());
        if(page.family().domain()!=domain||plan.sequence(page)!=last.sequence()||!page.digest().equals(last.page())
                ||!approval.equals(last.approval())||!valid(last.receipt()))throw conflict();
        return plan.next(domain,page);
    }
    java.util.Optional<HrHandoffBatchPlan.Page> nextBatch(Target t,Domain domain,Effect effect,String approval){
        return locked(t.source(),()->pendingBatch(t,domain,effect,approval,requireBatchPlan(t,domain,effect,approval)));
    }
    // 旧内部受控游标保留；新版只走下面独立签名和原证据持久化方法，不从无签记录推进。
    void recordVerifiedBatch(Target t,Domain domain,Effect effect,String approval,HrHandoffBatchPlan.Page page,String receipt) {
        locked(t.source(),()->{recordBatchLocked(t,domain,effect,approval,page,receipt,null,null,null,null);return null;});
    }
    private record SignedPage(HrHandoffDomainPreparePageRpc.Command command,HrHandoffDomainPreparePageRpc.View view,long verified){}
    java.util.Optional<HrHandoffBatchPlan.Page> nextSignedPrepareBatch(Target t,Domain d,String approval,UUID attempt,
            Pin market,Pin auth,Pin local){
        return locked(t.source(),()->{
            var plan=requireBatchPlan(t,d,Effect.PREPARED_NO_EFFECT,approval);
            requireSignedCursor(t,d,approval,attempt,plan,market,auth,local);
            return pendingBatch(t,d,Effect.PREPARED_NO_EFFECT,approval,plan);
        });
    }
    void recordSignedPrepareBatch(Target t,Domain d,String approval,UUID attempt,HrHandoffBatchPlan.Page page,
            HrHandoffDomainPreparePageRpc.Command command,HrHandoffDomainPreparePageRpc.View view,
            Pin market,Pin auth,Pin local,java.time.Clock clock){
        locked(t.source(),()->{
            var plan=requireBatchPlan(t,d,Effect.PREPARED_NO_EFFECT,approval);
            var previous=requireSignedCursor(t,d,approval,attempt,plan,market,auth,local);
            var sig=new SignedPage(command,view,clock.instant().getEpochSecond());
            verifySignedPage(t,d,approval,attempt,page,view.receipt(),sig,market,auth,local);
            if(previous!=null&&!previous.equals(view.partialRef()))throw conflict();
            recordBatchLocked(t,d,Effect.PREPARED_NO_EFFECT,approval,page,view.receipt(),sig,market,auth,local);
            // 落账前同一次原短技术证仍须有效；历史证仅按真实已见时刻校验, 不能用于新写。
            command.verify(command.action(),d,market,auth,clock.instant());view.verify(command,local,clock.instant());
            return null;
        });
    }
    private String requireSignedCursor(Target t,Domain d,String approval,UUID attempt,HrHandoffBatchPlan plan,Pin market,Pin auth,Pin local){
        var last=latestBatch(t,d,Effect.PREPARED_NO_EFFECT);
        if(last==null)return null;
        var p=plan.page(last.family(),last.offset());
        var s=storedSigned(t,d,last.sequence());
        if(s==null)throw conflict();
        verifySignedPage(t,d,approval,attempt,p,last.receipt(),s,market,auth,local);
        var count=jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_hr_case_batch_progress WHERE case_ref=? AND version_no=? AND domain_name=?
                 AND effect_name='PREPARED_NO_EFFECT' AND partial_ref=? AND request_evidence IS NOT NULL
                 AND domain_evidence IS NOT NULL AND verified_epoch IS NOT NULL
                """,Long.class,t.source().caseRef().toString(),t.version(),d.name(),s.view().partialRef());
        if(count==null||count!=last.sequence()+1L)throw conflict();
        return s.view().partialRef();
    }
    private SignedPage storedSigned(Target t,Domain d,int sequence){
        var rows=jdbc.query("""
                SELECT partial_ref,request_evidence,domain_evidence,verified_epoch FROM marketing_hr_case_batch_progress
                WHERE case_ref=? AND version_no=? AND domain_name=? AND effect_name='PREPARED_NO_EFFECT' AND page_sequence=?
                """,(r,n)->{
            if(r.getString(1)==null||r.getString(2)==null||r.getString(3)==null||r.getObject(4)==null)return (SignedPage)null;
            try{
                var json=pageJson();
                var q=json.readValue(r.getString(2),HrHandoffDomainPreparePageRpc.Command.class);
                var v=json.readValue(r.getString(3),HrHandoffDomainPreparePageRpc.View.class);
                if(!r.getString(1).equals(v.partialRef()))throw conflict();
                return new SignedPage(q,v,r.getLong(4));
            }catch(com.fasterxml.jackson.core.JsonProcessingException invalid){throw conflict();}
        },t.source().caseRef().toString(),t.version(),d.name(),sequence);
        if(rows.size()!=1)throw conflict();
        return rows.get(0);
    }
    private void verifySignedPage(Target t,Domain d,String approval,UUID attempt,HrHandoffBatchPlan.Page page,String receipt,SignedPage s,
                                  Pin market,Pin auth,Pin local){
        var q=s.command().request();var pending=lookupPendingReview(t);var v=s.view();
        if(pending==null||pending.status()!=PendingStatus.VERIFIED||!q.target().equals(t)||q.domain()!=d||!q.page().equals(page)
                ||!q.approval().equals(approval)||!q.attempt().equals(attempt)||!q.originalRequest().equals(pending.receipt().request())
                ||!q.command().equals(pending.receipt().commandDigest())||v.state()!=HrHandoffDomainPreparePageRpc.State.PREPARED_NO_EFFECT
                ||!receipt.equals(v.receipt()))throw conflict();
        var observed=java.time.Instant.ofEpochSecond(s.verified());
        s.command().verify(s.command().action(),d,market,auth,observed);v.verify(s.command(),local,observed);
    }
    private static com.fasterxml.jackson.databind.ObjectMapper pageJson(){
        return new com.fasterxml.jackson.databind.ObjectMapper().enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }
    private static String evidence(Object value){
        try{return pageJson().writeValueAsString(value);}
        catch(com.fasterxml.jackson.core.JsonProcessingException invalid){throw conflict();}
    }
    private void recordBatchLocked(Target t,Domain domain,Effect effect,String approval,HrHandoffBatchPlan.Page page,String receipt,
                                   SignedPage signed,Pin market,Pin auth,Pin local){
        var plan=requireBatchPlan(t,domain,effect,approval);
        if(!valid(receipt)||!plan.matches(page)||page.family().domain()!=domain)throw conflict();
        int seq=plan.sequence(page);
        var found=jdbc.query("""
                SELECT family_name,page_offset,page_digest,approval_digest,receipt_id
                FROM marketing_hr_case_batch_progress WHERE case_ref=? AND version_no=? AND domain_name=? AND effect_name=? AND page_sequence=?
                """,(r,n)->new BatchRow(seq,Family.valueOf(r.getString(1)),r.getInt(2),r.getString(3),r.getString(4),r.getString(5)),
                t.source().caseRef().toString(),t.version(),domain.name(),effect.name(),seq);
        var wanted=new BatchRow(seq,page.family(),page.from(),page.digest(),approval,receipt);
        if(!found.isEmpty()){
            if(!found.equals(List.of(wanted)))throw conflict();
            if(signed!=null){
                var old=storedSigned(t,domain,seq);if(old==null||!old.view().partialRef().equals(signed.view().partialRef()))throw conflict();
                verifySignedPage(t,domain,approval,signed.command().request().attempt(),page,receipt,old,market,auth,local);
            }
            pendingBatch(t,domain,effect,approval,plan);return;
        }
        if(!pendingBatch(t,domain,effect,approval,plan).equals(java.util.Optional.of(page)))throw conflict();
        updateOne("""
                INSERT INTO marketing_hr_case_batch_progress(case_ref,version_no,domain_name,effect_name,page_sequence,family_name,
                page_offset,page_digest,approval_digest,receipt_id,partial_ref,request_evidence,domain_evidence,verified_epoch) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,t.source().caseRef().toString(),t.version(),domain.name(),effect.name(),seq,page.family().name(),page.from(),page.digest(),approval,receipt,
                signed==null?null:signed.view().partialRef(),signed==null?null:evidence(signed.command()),
                signed==null?null:evidence(signed.view()),signed==null?null:signed.verified());
    }
    record PreparedContext(UUID attempt,UUID capture,String source,String partialRef){}
    PreparedContext completedLocalPages(Target t,Domain d,String approval,Pin market,Pin auth,Pin local){
        return locked(t.source(),()->completedLocalPagesLocked(t,d,approval,market,auth,local));
    }
    private PreparedContext completedLocalPagesLocked(Target t,Domain d,String approval,Pin market,Pin auth,Pin local){
        var plan=requireBatchPlan(t,d,Effect.PREPARED_NO_EFFECT,approval);
        var last=latestBatch(t,d,Effect.PREPARED_NO_EFFECT);
        if(last==null||pendingBatch(t,d,Effect.PREPARED_NO_EFFECT,approval,plan).isPresent())throw conflict();
        var signed=storedSigned(t,d,last.sequence());if(signed==null||!signed.view().pagesSealed())throw conflict();
        var attempt=signed.command().request().attempt();
        var scope=requireSignedCursor(t,d,approval,attempt,plan,market,auth,local);
        return new PreparedContext(attempt,signed.command().permit().capture(),signed.command().permit().source(),scope);
    }
    private record FinalRow(int sequence,Family family,int offset,String page,String partial,UUID original,UUID latest,String proof,String prepared,
                            HrHandoffDomainFinalPageRpc.Command command,HrHandoffDomainFinalPageRpc.View view,long observed){}
    private FinalRow finalRow(Target t,Domain d,Integer sequence){
        String where=sequence==null?" ORDER BY page_sequence DESC LIMIT 1":" AND page_sequence=?";
        var args=new java.util.ArrayList<Object>(List.of(t.source().caseRef().toString(),t.version(),d.name()));
        if(sequence!=null)args.add(sequence);
        var rows=jdbc.query("""
                SELECT page_sequence,family_name,page_offset,page_digest,partial_ref,prepared_attempt,final_attempt,final_page_proof,prepared_receipt,
                       request_evidence,domain_evidence,verified_epoch
                FROM marketing_hr_case_final_progress WHERE case_ref=? AND version_no=? AND domain_name=?
                """+where,(r,n)->{
            try{return new FinalRow(r.getInt(1),Family.valueOf(r.getString(2)),r.getInt(3),r.getString(4),r.getString(5),UUID.fromString(r.getString(6)),
                    UUID.fromString(r.getString(7)),r.getString(8),r.getString(9),pageJson().readValue(r.getString(10),HrHandoffDomainFinalPageRpc.Command.class),
                    pageJson().readValue(r.getString(11),HrHandoffDomainFinalPageRpc.View.class),r.getLong(12));}
            catch(com.fasterxml.jackson.core.JsonProcessingException invalid){throw conflict();}
        },args.toArray());
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    private void verifyFinalRow(Target t,Domain d,String approval,PreparedContext p,UUID attempt,HrHandoffBatchPlan.Page page,FinalRow row,
                                Pin market,Pin auth,Pin local){
        var q=row.command().request();var v=row.view();var pending=lookupPendingReview(t);
        if(pending==null||pending.status()!=PendingStatus.VERIFIED||!q.target().equals(t)||q.domain()!=d||!q.approval().equals(approval)
                ||!q.preparedAttempt().equals(p.attempt())||!q.finalAttempt().equals(attempt)||!q.partialRef().equals(p.partialRef())||!q.page().equals(page)
                ||!q.command().equals(pending.receipt().commandDigest())||!q.originalRequest().equals(pending.receipt().request())
                ||!row.command().permit().preparedCapture().equals(p.capture())||!row.command().permit().source().equals(p.source())
                ||!row.page().equals(page.digest())||row.family()!=page.family()||row.offset()!=page.from()
                ||!row.original().equals(p.attempt())||!row.latest().equals(attempt)||!row.partial().equals(p.partialRef())
                ||v.state()!=HrHandoffDomainFinalPageRpc.State.VERIFIED_NO_EFFECT||!row.proof().equals(v.finalPageProof())
                ||!Objects.equals(row.prepared(),v.preparedReceipt()))throw conflict();
        var at=java.time.Instant.ofEpochSecond(row.observed());
        row.command().verify(row.command().mode(),d,market,auth,at);v.verify(row.command(),local,at);
    }
    private FinalRow finalCursor(Target t,Domain d,String approval,PreparedContext p,UUID attempt,HrHandoffBatchPlan plan,Pin market,Pin auth,Pin local){
        var last=finalRow(t,d,null);
        var count=jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_hr_case_final_progress WHERE case_ref=? AND version_no=? AND domain_name=?
                """,Long.class,t.source().caseRef().toString(),t.version(),d.name());
        if(count==null||(last==null?count!=0:count!=last.sequence()+1L))throw conflict();
        if(last==null)return null;
        var same=jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_hr_case_final_progress WHERE case_ref=? AND version_no=? AND domain_name=?
                 AND partial_ref=? AND prepared_attempt=? AND final_attempt=?
                """,Long.class,t.source().caseRef().toString(),t.version(),d.name(),p.partialRef(),p.attempt().toString(),attempt.toString());
        if(!Objects.equals(count,same))throw conflict();
        var page=plan.page(last.family(),last.offset());if(plan.sequence(page)!=last.sequence())throw conflict();
        verifyFinalRow(t,d,approval,p,attempt,page,last,market,auth,local);return last;
    }
    private java.util.Optional<HrHandoffBatchPlan.Page> nextFinalLocked(HrHandoffBatchPlan plan,Domain d,FinalRow last){
        if(last==null)return java.util.Optional.of(plan.first(d));
        return plan.next(d,plan.page(last.family(),last.offset()));
    }
    java.util.Optional<HrHandoffBatchPlan.Page> nextFinalPage(Target t,Domain d,String approval,PreparedContext prior,UUID attempt,
                                                              Pin market,Pin auth,Pin local){
        return locked(t.source(),()->{
            if(!prior.equals(completedLocalPagesLocked(t,d,approval,market,auth,local))||prior.attempt().equals(attempt))throw conflict();
            var plan=requireBatchPlan(t,d,Effect.PREPARED_NO_EFFECT,approval);
            return nextFinalLocked(plan,d,finalCursor(t,d,approval,prior,attempt,plan,market,auth,local));
        });
    }
    void recordFinalPage(Target t,Domain d,String approval,PreparedContext prior,UUID attempt,HrHandoffBatchPlan.Page page,
                         HrHandoffDomainFinalPageRpc.Command q,HrHandoffDomainFinalPageRpc.View v,Pin market,Pin auth,Pin local,java.time.Clock clock){
        locked(t.source(),()->{
            if(!prior.equals(completedLocalPagesLocked(t,d,approval,market,auth,local))||prior.attempt().equals(attempt))throw conflict();
            var plan=requireBatchPlan(t,d,Effect.PREPARED_NO_EFFECT,approval);
            var last=finalCursor(t,d,approval,prior,attempt,plan,market,auth,local);
            int seq=plan.sequence(page);var current=new FinalRow(seq,page.family(),page.from(),page.digest(),prior.partialRef(),
                    prior.attempt(),attempt,v.finalPageProof(),v.preparedReceipt(),q,v,clock.instant().getEpochSecond());
            verifyFinalRow(t,d,approval,prior,attempt,page,current,market,auth,local);
            var known=finalRow(t,d,seq);
            if(known!=null){
                verifyFinalRow(t,d,approval,prior,attempt,page,known,market,auth,local);
                if(!known.proof().equals(current.proof())||!Objects.equals(known.prepared(),current.prepared()))throw conflict();
            }else{
                if(!nextFinalLocked(plan,d,last).equals(java.util.Optional.of(page)))throw conflict();
                updateOne("""
                    INSERT INTO marketing_hr_case_final_progress(case_ref,version_no,domain_name,prepared_effect,page_sequence,family_name,page_offset,
                      page_digest,partial_ref,prepared_attempt,final_attempt,final_page_proof,prepared_receipt,request_evidence,domain_evidence,verified_epoch)
                    VALUES(?,?,?,'PREPARED_NO_EFFECT',?,?,?,?,?,?,?,?,?,?,?,?)
                    """,t.source().caseRef().toString(),t.version(),d.name(),seq,page.family().name(),page.from(),page.digest(),prior.partialRef(),
                        prior.attempt().toString(),attempt.toString(),v.finalPageProof(),v.preparedReceipt(),evidence(q),evidence(v),current.observed());
            }
            q.verify(q.mode(),d,market,auth,clock.instant());v.verify(q,local,clock.instant());return null;
        });
    }
    String localFinalAggregate(Target t,Domain d,String approval,PreparedContext prior,UUID attempt,Pin market,Pin auth,Pin local){
        return locked(t.source(),()->{
            if(!prior.equals(completedLocalPagesLocked(t,d,approval,market,auth,local)))throw conflict();
            var plan=requireBatchPlan(t,d,Effect.PREPARED_NO_EFFECT,approval);var last=finalCursor(t,d,approval,prior,attempt,plan,market,auth,local);
            if(last==null||last.prepared()==null||nextFinalLocked(plan,d,last).isPresent())throw conflict();
            return last.prepared();
        });
    }
    record FinalActivationInput(UUID preparation,UUID finalAttempt,Map<Domain,HrHandoffFinalActivateRpc.DomainProof> domains){
        FinalActivationInput{domains=Map.copyOf(domains);}
    }
    FinalActivationInput finalActivationInput(Target t,String approval,Pin market,Pin auth,Map<Domain,Pin> domains){
        return locked(t.source(),()->finalActivationInputLocked(t,approval,market,auth,domains));
    }
    private FinalActivationInput finalActivationInputLocked(Target t,String approval,Pin market,Pin auth,Map<Domain,Pin> domains){
        if(domains==null||!domains.keySet().equals(java.util.EnumSet.allOf(Domain.class)))throw conflict();
        var plan=new EnumMap<Domain,HrHandoffFinalActivateRpc.DomainProof>(Domain.class);
        UUID original=null,latest=null;
        for(var d:Domain.values()){
            var prior=completedLocalPagesLocked(t,d,approval,market,auth,domains.get(d));
            var last=finalRow(t,d,null);if(last==null||last.prepared()==null)throw conflict();
            var frozen=requireBatchPlan(t,d,Effect.PREPARED_NO_EFFECT,approval);
            if(!last.equals(finalCursor(t,d,approval,prior,last.latest(),frozen,market,auth,domains.get(d)))
                    ||nextFinalLocked(frozen,d,last).isPresent())throw conflict();
            if(original==null){original=prior.attempt();latest=last.latest();}
            else if(!original.equals(prior.attempt())||!latest.equals(last.latest()))throw conflict();
            plan.put(d,new HrHandoffFinalActivateRpc.DomainProof(last.command(),last.view()));
        }
        return new FinalActivationInput(original,latest,plan);
    }
    // 本域最终真实并发围栏是必需参数；若无实际围栏，拒绝提交。只有四域末页真实聚合全部已核才写旧中央准备票。
    record LocalCommitted(Version version,ActorAction review){}
    LocalCommitted requireLocalCommitted(HrHandoffCommittedPageRpc.Command q){
        if(q==null||q.domain()!=Domain.MARKETING||q.mode()!=HrHandoffCommittedPageRpc.Mode.APPLY
                ||!TransactionSynchronizationManager.isActualTransactionActive()||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ||!Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE).equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                ||!TransactionSynchronizationManager.hasResource(jdbc.getDataSource()))throw conflict();
        var t=q.target();var ref=t.source().caseRef().toString();
        // 与既有域写入口相同的本案锁；无真实中央唯一提交、原动作或原四域准备收据时不进入成员写。
        if(!jdbc.queryForList("SELECT case_ref FROM marketing_hr_handoff_request WHERE case_ref=? FOR UPDATE",String.class,ref).equals(List.of(ref)))throw conflict();
        var version=requireCurrent(t);var original=lookupPendingReview(t);var review=lookupAction(t,Action.INDEPENDENT_REVIEW);
        var accept=lookupAction(t,Action.RECIPIENT_ACCEPT);var activation=lookupAction(t,Action.ACTIVATE);
        if(version.phase()!=Phase.APPLYING||original==null||original.status()!=PendingStatus.VERIFIED||review==null||accept==null||activation==null
                ||!review.request().equals(q.reviewed().request())||review.actor()!=q.reviewed().actor()||!review.digest().equals(q.approval())
                ||!original.receipt().commandDigest().equals(q.originalCommand())||!activation.request().equals(q.activation().request())
                ||activation.actor()!=q.activation().actor()||!phaseReceipts(t,Effect.PREPARED_NO_EFFECT).equals(q.prepared()))throw conflict();
        for(var seal:List.of(q.accepted(),q.reviewed(),q.activation())){
            var wire=jdbc.queryForList("""
                  SELECT auth_wire FROM marketing_hr_case_user_action WHERE case_ref=? AND version_no=? AND action_name=?
                  """,String.class,ref,t.version(),seal.action().name());
            if(!wire.equals(List.of(MarketingHrCaseWorkflow.authorityWire(seal))))throw conflict();
        }
        if(!version.manifest().contains("\nMARKETING:"+q.source()+"\n"))throw conflict();
        return new LocalCommitted(version,review);
    }
    ActorAction recordPagedActivation(HrHandoffFinalActivateRpc.Request q,HrHandoffFinalActivateRpc.Reply reply,UserSeal review,
                    Pin market,Pin auth,Map<Domain,Pin> domains,java.time.Clock clock,MarketingHrCaseWorkflow.ActivationFence fence){
        if(q==null||reply==null||review==null||fence==null||fence==MarketingHrCaseWorkflow.ActivationFence.NONE)throw conflict();
        q.verify(market,clock.instant());reply.verify(q,auth,review,clock.instant());
        var t=q.target();var activation=reply.activation();
        return locked(t.source(),fence.lockRoot(),()->{
            var version=requireCurrent(t);var old=lookupAction(t,Action.INDEPENDENT_REVIEW);var original=lookupPendingReview(t);
            if(version.phase()!=Phase.APPROVED||old==null||original==null||original.status()!=PendingStatus.VERIFIED
                    ||!old.request().equals(q.originalRequest())||old.actor()!=review.actor()||!old.digest().equals(q.approval())
                    ||!original.receipt().commandDigest().equals(q.command())||lookupAction(t,Action.ACTIVATE)!=null
                    ||!phaseReceipts(t,Effect.PREPARED_NO_EFFECT).isEmpty()||!phaseReceipts(t,Effect.EFFECTIVE).isEmpty())throw conflict();
            var wire=jdbc.queryForList("SELECT auth_wire FROM marketing_hr_case_user_action WHERE case_ref=? AND version_no=? AND action_name='INDEPENDENT_REVIEW'",
                    String.class,t.source().caseRef().toString(),t.version());
            if(!wire.equals(List.of(MarketingHrCaseWorkflow.authorityWire(review))))throw conflict();
            var actual=finalActivationInputLocked(t,q.approval(),market,auth,domains);
            if(!actual.preparation().equals(q.preparedAttempt())||!actual.finalAttempt().equals(q.finalAttempt())||!actual.domains().equals(q.domains()))throw conflict();
            fence.requireCurrent().run();
            q.verify(market,clock.instant());reply.verify(q,auth,review,clock.instant());
            for(var d:Domain.values()){
                var prepared=actual.domains().get(d).view().preparedReceipt();
                if(!valid(prepared))throw conflict();
                updateOne("INSERT INTO marketing_hr_case_domain_receipt(case_ref,version_no,domain_name,effect_name,receipt_id) VALUES(?,?,?,?,?)",
                        t.source().caseRef().toString(),t.version(),d.name(),Effect.PREPARED_NO_EFFECT.name(),prepared);
            }
            if(!jdbc.queryForList("SELECT action_name FROM marketing_hr_case_user_action WHERE case_ref=? AND request_id=? LIMIT 2",
                    String.class,t.source().caseRef().toString(),activation.request().toString()).isEmpty())throw conflict();
            var decision=new ActorAction(activation.actor(),activation.request(),MarketingHrCaseWorkflow.actionDigest(Action.ACTIVATE,t,
                    activation.actor(),activation.request(),activation.previousStep()));
            q.verify(market,clock.instant());reply.verify(q,auth,review,clock.instant());
            updateOne("INSERT INTO marketing_hr_case_user_action(case_ref,version_no,action_name,actor_id,request_id,action_digest,auth_wire) VALUES(?,?,?,?,?,?,?)",
                    t.source().caseRef().toString(),t.version(),Action.ACTIVATE.name(),activation.actor(),activation.request().toString(),decision.digest(),
                    MarketingHrCaseWorkflow.authorityWire(activation));
            advance(t,Phase.APPROVED,Phase.APPLYING);return decision;
        });
    }

    record CommittedContext(Target target,String command,String approval,UserSeal accepted,UserSeal reviewed,UserSeal activation,
                            Map<Domain,String> prepared,Domain domain,String source,String partial,UUID attempt,HrHandoffBatchPlan.Page page){}
    private record CommittedRow(int sequence,Family family,int offset,String page,String partial,UUID attempt,String local,String effect,
                                HrHandoffCommittedPageRpc.Command command,HrHandoffCommittedPageRpc.View view,long observed){}
    java.util.Optional<CommittedContext> nextCommitted(Target t,Domain d,Pin market,Pin auth,Pin local){
        return locked(t.source(),()->java.util.Optional.ofNullable(committedContextLocked(t,d,market,auth,local)));
    }
    private CommittedContext committedContextLocked(Target t,Domain d,Pin market,Pin auth,Pin local){
        var v=requireCurrent(t);var original=lookupPendingReview(t);var decision=lookupAction(t,Action.INDEPENDENT_REVIEW);
        if((v.phase()!=Phase.APPLYING&&v.phase()!=Phase.COMPLETE)||original==null||original.status()!=PendingStatus.VERIFIED||decision==null
                ||!original.receipt().request().equals(decision.request()))throw conflict();
        var prepared=Map.copyOf(phaseReceipts(t,Effect.PREPARED_NO_EFFECT));
        if(!prepared.keySet().equals(EnumSet.allOf(Domain.class)))throw conflict();
        var accepted=historicalSeal(t,Action.RECIPIENT_ACCEPT,t.manifestDigest(),auth);
        var acceptDigest=MarketingHrCaseWorkflow.actionDigest(Action.RECIPIENT_ACCEPT,t,accepted.actor(),accepted.request(),t.manifestDigest());
        var reviewed=historicalSeal(t,Action.INDEPENDENT_REVIEW,acceptDigest,auth);
        String approval=MarketingHrCaseWorkflow.actionDigest(Action.INDEPENDENT_REVIEW,t,reviewed.actor(),reviewed.request(),acceptDigest);
        if(!approval.equals(decision.digest())||reviewed.actor()!=decision.actor()||!reviewed.request().equals(decision.request())
                ||accepted.actor()!=t.source().receiver()||reviewed.actor()==accepted.actor()||reviewed.actor()==t.source().outgoing())throw conflict();
        var fence=HrHandoffCompletionEvidence.digest(approval+"\n"+String.join("\n",Arrays.stream(Domain.values()).map(prepared::get).toList()));
        var activate=historicalSeal(t,Action.ACTIVATE,fence,auth);
        if(!activate.request().equals(HrHandoffAuthorityRpc.activationKey(t,reviewed.request()))||activate.actor()!=reviewed.actor()
                ||accepted.recipientBroker()!=reviewed.recipientBroker()||reviewed.recipientBroker()!=activate.recipientBroker())throw conflict();
        var plan=HrHandoffBatchPlan.fromFrozenManifest(t,v.manifest());
        // 历史原准备只按真实原签收时点复核；没有退回APPROVED，也没有重新授权。
        var preparedTail=latestBatch(t,d,Effect.PREPARED_NO_EFFECT);
        if(preparedTail==null||pendingBatch(t,d,Effect.PREPARED_NO_EFFECT,approval,plan).isPresent())throw conflict();
        var signed=storedSigned(t,d,preparedTail.sequence());if(signed==null||!signed.view().pagesSealed())throw conflict();
        var originalAttempt=signed.command().request().attempt();
        var prior=new PreparedContext(originalAttempt,signed.command().permit().capture(),signed.command().permit().source(),
                requireSignedCursor(t,d,approval,originalAttempt,plan,market,auth,local));
        var finalTail=finalRow(t,d,null);
        if(finalTail==null||!prepared.get(d).equals(finalTail.prepared())||!finalTail.equals(finalCursor(t,d,approval,prior,finalTail.latest(),plan,market,auth,local))
                ||nextFinalLocked(plan,d,finalTail).isPresent())throw conflict();
        var context=new CommittedContext(t,original.receipt().commandDigest(),approval,accepted,reviewed,activate,prepared,d,
                prior.source(),prior.partialRef(),finalTail.latest(),null);
        var last=committedRow(t,d,null);
        var count=jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_committed_progress WHERE case_ref=? AND version_no=? AND domain_name=?",
                Long.class,t.source().caseRef().toString(),t.version(),d.name());
        if(count==null||(last==null?count!=0:count!=last.sequence()+1L))throw conflict();
        java.util.Optional<HrHandoffBatchPlan.Page> next;
        if(last==null)next=java.util.Optional.of(plan.first(d));
        else{
            var p=plan.page(last.family(),last.offset());if(plan.sequence(p)!=last.sequence())throw conflict();
            verifyCommittedRow(context,p,last,market,auth,local);next=plan.next(d,p);
            if(next.isEmpty()!= (last.effect()!=null))throw conflict();
        }
        var receipt=phaseReceipts(t,Effect.EFFECTIVE).get(d);
        if(next.isEmpty()){
            if(last==null||!Objects.equals(last.effect(),receipt))throw conflict();return null;
        }
        if(receipt!=null||v.phase()!=Phase.APPLYING)throw conflict();
        return new CommittedContext(t,context.command(),approval,accepted,reviewed,activate,prepared,d,prior.source(),prior.partialRef(),finalTail.latest(),next.orElseThrow());
    }
    record StatusBasis(Target target,long recipientBroker,Long reviewer,boolean approved,boolean activated,Phase phase,
                       long preparedPages,long finalPages,long committedPages,int preparedDomains,int effectiveDomains,
                       String failureStage,String failureReason,String withdrawnPermission){}
    // 只取指定原版本的签收/独审历史及汇总回执，不返回清单、资源引用或签名正文。
    StatusBasis statusBasis(UUID ref,long version,long actor,Pin auth){
        if(ref==null||version<1)throw denied();
        var source=exact(ref);
        return locked(source,()->{
            var rows=jdbc.query("SELECT original_store_id,manifest_digest,phase FROM marketing_hr_case_version WHERE case_ref=? AND version_no=?",
                    (r,n)->new Version(new Target(source,r.getLong(1),version,r.getString(2)),null,Phase.valueOf(r.getString(3))),ref.toString(),version);
            if(rows.size()!=1)throw denied();
            var v=rows.get(0);var t=v.target();var accepted=lookupAction(t,Action.RECIPIENT_ACCEPT);
            if(accepted==null||accepted.actor()!=source.receiver()||actor==source.outgoing())throw denied();
            var originalReview=lookupAction(t,Action.INDEPENDENT_REVIEW);
            var originalReject=lookupAction(t,Action.INDEPENDENT_REJECT);
            var originalIntent=lookupPendingReview(t);
            // 对方即使持通用角色，也先按原真实动作主体拒绝，不读取其它案的状态证据。
            if(actor!=source.receiver()&&(originalReview==null||originalReview.actor()!=actor)
                    &&(originalReject==null||originalReject.actor()!=actor)&&(originalIntent==null||originalIntent.actor()!=actor))throw denied();
            var accept=historicalSeal(t,Action.RECIPIENT_ACCEPT,t.manifestDigest(),auth);
            if(accept.recipientBroker()<=0)throw denied();
            var review=originalReview;var rejected=originalReject;var intent=originalIntent;
            Long reviewer=null;
            if(intent!=null){
                intent.receipt().verify(t,intent.receipt().request(),intent.actor(),accepted.digest(),auth,java.time.Instant.ofEpochSecond(intent.receipt().issued()));
                if(!intent.accept().equals(accepted.digest())||intent.actor()==source.receiver()||intent.actor()==source.outgoing())throw denied();
                reviewer=intent.actor();
            }
            if(review!=null){
                var seal=historicalSeal(t,Action.INDEPENDENT_REVIEW,accepted.digest(),auth);
                if(seal.recipientBroker()!=accept.recipientBroker()||reviewer!=null&&reviewer!=review.actor())throw denied();
                reviewer=review.actor();
            }
            if(rejected!=null){
                historicalSeal(t,Action.INDEPENDENT_REJECT,accepted.digest(),auth);
                if(reviewer!=null&&reviewer!=rejected.actor())throw denied();
                reviewer=rejected.actor();
            }
            if(reviewer!=null&&(reviewer==source.outgoing()||reviewer==source.receiver()))throw denied();
            var prepared=phaseReceipts(t,Effect.PREPARED_NO_EFFECT);var effective=phaseReceipts(t,Effect.EFFECTIVE);
            var activation=lookupAction(t,Action.ACTIVATE);
            if(activation!=null){
                if(review==null||prepared.size()!=Domain.values().length)throw denied();
                var fence=HrHandoffCompletionEvidence.digest(review.digest()+"\n"+String.join("\n",Arrays.stream(Domain.values()).map(prepared::get).toList()));
                var seal=historicalSeal(t,Action.ACTIVATE,fence,auth);
                if(seal.actor()!=review.actor()||seal.recipientBroker()!=accept.recipientBroker())throw denied();
            }
            if(v.phase()==Phase.FROZEN||(v.phase()==Phase.APPROVED&&review==null)
                    ||((v.phase()==Phase.APPLYING||v.phase()==Phase.COMPLETE)!=(activation!=null))
                    ||(v.phase()==Phase.COMPLETE&&effective.size()!=Domain.values().length))throw denied();
            long prep=pageCount(t,"marketing_hr_case_batch_progress"),end=pageCount(t,"marketing_hr_case_final_progress"),commit=pageCount(t,"marketing_hr_case_committed_progress");
            String failureStage=null,failureReason=null,withdrawn=null;
            if(v.phase()==Phase.STALE){
                failureStage=review==null?"REVIEW_RECHECK":end==0?"PREPARATION_OR_FINAL_RECHECK":"FINAL_RECHECK_OR_ACTIVATE";
                failureReason=intent!=null&&intent.status()==PendingStatus.AUTH_INVALIDATED?"AUTHORIZATION_INVALIDATED_UNSPECIFIED":"SOURCE_OR_CONTEXT_STALE";
                if(intent!=null&&intent.status()==PendingStatus.AUTH_INVALIDATED){
                    var reasons=jdbc.queryForList("SELECT invalidated_reason,withdrawn_permission,invalidation_request,invalidation_evidence FROM marketing_hr_case_review_pending WHERE case_ref=? AND version_no=?",ref.toString(),version);
                    if(reasons.size()!=1)throw denied();
                    var row=reasons.get(0);var reason=row.get("invalidated_reason");
                    if(reason!=null){
                        try{
                            var q=pageJson().readValue((String)row.get("invalidation_request"),HrHandoffInventoryEvidenceRpc.Request.class);
                            var result=pageJson().readValue((String)row.get("invalidation_evidence"),HrHandoffInventoryEvidenceRpc.CurrentView.class);
                            result.verify(q,auth,java.time.Instant.ofEpochSecond(result.issued()));
                            if(!q.target().equals(t)||!q.userRequest().equals(intent.receipt().request())||!q.command().equals(intent.receipt().commandDigest())
                                    ||result.state()==HrHandoffInventoryEvidenceRpc.CurrentState.CURRENT||!reason.equals(result.state().name())
                                    ||!Objects.equals(row.get("withdrawn_permission"),result.withdrawnPermission()))throw denied();
                            failureReason=result.state().name();withdrawn=result.withdrawnPermission();
                        }catch(com.fasterxml.jackson.core.JsonProcessingException|IllegalArgumentException invalid){throw denied();}
                    }
                }
            }else if(v.phase()==Phase.REJECTED){failureStage=review==null?"REVIEW":"PRE_ACTIVATE";failureReason="REJECTED";}
            return new StatusBasis(t,accept.recipientBroker(),reviewer,review!=null,activation!=null,v.phase(),prep,end,commit,
                    prepared.size(),effective.size(),failureStage,failureReason,withdrawn);
        });
    }
    private long pageCount(Target t,String table){
        var count=jdbc.queryForObject("SELECT COUNT(*) FROM "+table+" WHERE case_ref=? AND version_no=?",Long.class,t.source().caseRef().toString(),t.version());
        if(count==null||count<0)throw denied();return count;
    }

    private UserSeal historicalSeal(Target t,Action kind,String prior,Pin auth){
        var a=lookupAction(t,kind);if(a==null)throw conflict();
        var wires=jdbc.queryForList("SELECT auth_wire FROM marketing_hr_case_user_action WHERE case_ref=? AND version_no=? AND action_name=?",
                String.class,t.source().caseRef().toString(),t.version(),kind.name());
        if(wires.size()!=1||wires.get(0)==null)throw conflict();
        try{
            var x=wires.get(0).split("\n",-1);if(x.length!=7)throw conflict();
            var seal=new UserSeal(kind,t.binding(),a.request(),a.actor(),Long.parseLong(x[6]),x[0],x[3],Long.parseLong(x[1]),Long.parseLong(x[2]),x[4],x[5]);
            seal.verify(kind,t,a.request(),a.actor(),x[0],prior,auth,java.time.Instant.ofEpochSecond(seal.issued()));
            if(!a.digest().equals(MarketingHrCaseWorkflow.actionDigest(kind,t,a.actor(),a.request(),prior)))throw conflict();return seal;
        }catch(IllegalArgumentException invalid){throw conflict();}
    }
    private CommittedRow committedRow(Target t,Domain d,Integer sequence){
        String where=sequence==null?" ORDER BY page_sequence DESC LIMIT 1":" AND page_sequence=?";
        var args=new ArrayList<Object>(List.of(t.source().caseRef().toString(),t.version(),d.name()));if(sequence!=null)args.add(sequence);
        var rows=jdbc.query("""
            SELECT page_sequence,family_name,page_offset,page_digest,partial_ref,final_attempt,local_effect,domain_effect,request_evidence,domain_evidence,verified_epoch
              FROM marketing_hr_case_committed_progress WHERE case_ref=? AND version_no=? AND domain_name=?
            """+where,(r,n)->{
            try{return new CommittedRow(r.getInt(1),Family.valueOf(r.getString(2)),r.getInt(3),r.getString(4),r.getString(5),UUID.fromString(r.getString(6)),
                     r.getString(7),r.getString(8),pageJson().readValue(r.getString(9),HrHandoffCommittedPageRpc.Command.class),
                     pageJson().readValue(r.getString(10),HrHandoffCommittedPageRpc.View.class),r.getLong(11));}
            catch(com.fasterxml.jackson.core.JsonProcessingException invalid){throw conflict();}
        },args.toArray());
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    private void verifyCommittedRow(CommittedContext c,HrHandoffBatchPlan.Page p,CommittedRow row,Pin market,Pin auth,Pin local){
        var q=row.command();var v=row.view();
        if(!q.target().equals(c.target())||!q.originalCommand().equals(c.command())||!q.approval().equals(c.approval())
                ||!q.accepted().equals(c.accepted())||!q.reviewed().equals(c.reviewed())||!q.activation().equals(c.activation())||!q.prepared().equals(c.prepared())
                ||q.domain()!=c.domain()||!q.source().equals(c.source())||!q.partialRef().equals(c.partial())||!q.finalAttempt().equals(c.attempt())
                ||!q.page().equals(p)||row.family()!=p.family()||row.offset()!=p.from()||!row.page().equals(p.digest())||!row.partial().equals(c.partial())
                ||!row.attempt().equals(c.attempt())||v.state()!=HrHandoffCommittedPageRpc.State.EFFECT_RECORDED||!row.local().equals(v.localEffect())
                ||!Objects.equals(row.effect(),v.effectReceipt()))throw conflict();
        var at=java.time.Instant.ofEpochSecond(row.observed());
        q.verify(q.mode(),c.domain(),market,auth,at);v.verify(q,local,at);
    }
    void recordCommittedPage(CommittedContext expected,HrHandoffCommittedPageRpc.Command q,HrHandoffCommittedPageRpc.View view,
                             Pin market,Pin auth,Pin local,java.time.Clock clock){
        if(expected==null||q==null||view==null||view.state()!=HrHandoffCommittedPageRpc.State.EFFECT_RECORDED)throw conflict();
        var t=expected.target();var d=expected.domain();
        locked(t.source(),()->{
            var next=committedContextLocked(t,d,market,auth,local);
            var plan=HrHandoffBatchPlan.fromFrozenManifest(t,requireCurrent(t).manifest());var p=q.page();int seq=plan.sequence(p);
            var row=new CommittedRow(seq,p.family(),p.from(),p.digest(),expected.partial(),expected.attempt(),view.localEffect(),view.effectReceipt(),
                    q,view,clock.instant().getEpochSecond());
            verifyCommittedRow(expected,p,row,market,auth,local);
            var old=committedRow(t,d,seq);
            if(old!=null){
                verifyCommittedRow(expected,p,old,market,auth,local);
                if(!old.local().equals(row.local())||!Objects.equals(old.effect(),row.effect()))throw conflict();
                return null;
            }
            if(!expected.equals(next)||!p.equals(expected.page()))throw conflict();
            q.verify(q.mode(),d,market,auth,clock.instant());view.verify(q,local,clock.instant());
            updateOne("""
                INSERT INTO marketing_hr_case_committed_progress(case_ref,version_no,domain_name,page_sequence,family_name,page_offset,page_digest,
                   partial_ref,final_attempt,local_effect,domain_effect,request_evidence,domain_evidence,verified_epoch)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,t.source().caseRef().toString(),t.version(),d.name(),seq,p.family().name(),p.from(),p.digest(),expected.partial(),
                    expected.attempt().toString(),row.local(),row.effect(),evidence(q),evidence(view),row.observed());
            if(row.effect()!=null){
                if(plan.next(d,p).isPresent())throw conflict();
                var previous=phaseReceipts(t,Effect.EFFECTIVE);if(previous.containsKey(d))throw conflict();
                updateOne("INSERT INTO marketing_hr_case_domain_receipt(case_ref,version_no,domain_name,effect_name,receipt_id) VALUES(?,?,?,?,?)",
                        t.source().caseRef().toString(),t.version(),d.name(),Effect.EFFECTIVE.name(),row.effect());
                if(previous.size()+1==Domain.values().length)advance(t,Phase.APPLYING,Phase.COMPLETE);
            }
            q.verify(q.mode(),d,market,auth,clock.instant());view.verify(q,local,clock.instant());return null;
        });
    }
    void recordVerifiedReceipt(Target target,Domain domain,Effect effect,String receipt) {
        locked(target.source(),()->{
            var v=requireCurrent(target);
            if (domain==null || effect==null || !valid(receipt)) throw denied();
            var steps=phaseReceipts(target,effect);
            if (steps.containsKey(domain)) {
                if (!receipt.equals(steps.get(domain))) throw conflict();
                return null;
            }
            if (effect==Effect.PREPARED_NO_EFFECT ? v.phase()!=Phase.APPROVED
                    : v.phase()!=Phase.APPLYING || !phaseReceipts(target,Effect.PREPARED_NO_EFFECT).containsKey(domain)) throw conflict();
            updateOne("INSERT INTO marketing_hr_case_domain_receipt(case_ref,version_no,domain_name,effect_name,receipt_id) VALUES(?,?,?,?,?)",
                    target.source().caseRef().toString(),target.version(),domain.name(),effect.name(),receipt);
            // 只能由四个真实已验回执收敛，异常保留原阶段供同案幂等恢复。
            if (effect==Effect.EFFECTIVE && steps.size()+1==Domain.values().length) advance(target,v.phase(),Phase.COMPLETE);
            return null;
        });
    }
    private Version requireCurrent(Target target) {
        var v=head(target.source());
        if (v==null || !v.target().equals(target)) throw conflict();
        return v;
    }
    private Version head(CaseSource c) {
        var rows=jdbc.query("""
                SELECT version_no,original_store_id,manifest_digest,manifest,phase FROM marketing_hr_case_version
                WHERE case_ref=? ORDER BY version_no DESC LIMIT 1
                """,(r,n)->{
            var manifest=r.getString(4);
            var t=new Target(c,r.getLong(2),r.getLong(1),r.getString(3));
            if (manifest==null || !t.manifestDigest().equals(HrHandoffCompletionEvidence.digest(manifest))) throw fail();
            return new Version(t,manifest,Phase.valueOf(r.getString(5)));
        },c.caseRef().toString());
        return rows.isEmpty()?null:rows.get(0);
    }
    private ActorAction lookupAction(Target t,Action a) {
        var rows=jdbc.query("SELECT actor_id,request_id,action_digest FROM marketing_hr_case_user_action WHERE case_ref=? AND version_no=? AND action_name=?",
                (r,n)->new ActorAction(r.getLong(1),UUID.fromString(r.getString(2)),r.getString(3)),t.source().caseRef().toString(),t.version(),a.name());
        if (rows.size()>1) throw fail();
        return rows.isEmpty()?null:rows.get(0);
    }
    private EnumMap<Domain,String> phaseReceipts(Target t,Effect e) {
        var found=new EnumMap<Domain,String>(Domain.class);
        jdbc.query("SELECT domain_name,receipt_id FROM marketing_hr_case_domain_receipt WHERE case_ref=? AND version_no=? AND effect_name=?",
                r->{ if (found.put(Domain.valueOf(r.getString(1)),r.getString(2))!=null || !valid(r.getString(2))) throw fail(); },
                t.source().caseRef().toString(),t.version(),e.name());
        return found;
    }
    private void advance(Target t,Phase from,Phase next) {
        updateOne("UPDATE marketing_hr_case_version SET phase=? WHERE case_ref=? AND version_no=? AND phase=?",
                next.name(),t.source().caseRef().toString(),t.version(),from.name());
    }
    private void updateOne(String sql,Object... args) { if (jdbc.update(sql,args)!=1) throw conflict(); }
    private <T> T locked(CaseSource source,Supplier<T> body) {
        return locked(source,()->{},body);
    }
    private <T> T locked(CaseSource source,Runnable beforeCaseLock,Supplier<T> body) {
        if (source==null || TransactionSynchronizationManager.isActualTransactionActive()) throw denied();
        try {
            return tx.execute(status->{
                beforeCaseLock.run();
                var rows=jdbc.queryForList("SELECT case_ref FROM marketing_hr_handoff_request WHERE case_ref=? AND caller=? AND company_id=? FOR UPDATE",
                        String.class,source.caseRef().toString(),HrHandoffIngress.CALLER,company);
                if (rows.size()!=1 || !source.equals(exact(source.caseRef()))) throw conflict();
                return body.get();
            });
        } catch (DataAccessException|TransactionException unavailable) { throw fail(); }
    }
    private static boolean valid(String s) { return s!=null && s.matches("[0-9a-f]{64}"); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    private static AuthzException fail() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
}
