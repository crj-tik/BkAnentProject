package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource;
import java.util.EnumMap;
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
            if (manifest==null || manifest.isEmpty() || manifest.length()>80_000 || sources==null || sources.size()!=Domain.values().length)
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
    AutomaticScan nextAutomatic(String after) {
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
            var work=new java.util.ArrayList<>(jdbc.query("""
                SELECT loss_id,member_version,member_effect,original_cutoff_ms FROM marketing_hr_site_loss_handler
                WHERE case_ref=? AND case_version=? AND target_digest=? AND outgoing_id=? AND receiver_id=?
                  AND receiver_broker=? AND original_store=? ORDER BY loss_id LIMIT 65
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
            if(work.size()!=refs.size()||work.size()>64)throw conflict();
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
            var imported=jdbc.query("""
                SELECT m.image_uuid,p.source_version,m.domain_receipt
                 FROM marketing_hr_private_import_manager m JOIN marketing_hr_private_import_prepare p
                   ON p.image_uuid=m.image_uuid AND p.case_ref=m.case_ref AND p.case_version=m.case_version
                      AND p.target_digest=m.target_digest AND p.effect_receipt=m.domain_receipt
                 WHERE m.case_ref=? AND m.case_version=? AND m.target_digest=? AND m.manager_user_id=? AND m.manager_broker_id=?
                   AND m.company_id=? AND m.original_store=? AND m.author_user_id=?
                 ORDER BY m.image_uuid LIMIT 65
                """,(r,n)->new PrivateResource(r.getString(1),"EXTERNAL_UPLOAD",r.getString(2),r.getString(3)),parameters);
            var authored=jdbc.query("""
                SELECT image_uuid,source_kind,source_version,effect_receipt FROM marketing_hr_direct_source_responsibility
                 WHERE case_ref=? AND case_version=? AND target_digest=? AND manager_user=? AND manager_broker=?
                   AND company_id=? AND original_store=? AND author_user=? AND publication_id IS NULL
                   AND source_kind IN ('ORIGINAL_DRAFT','DERIVATIVE_DRAFT') AND effect_receipt IS NOT NULL
                 ORDER BY image_uuid LIMIT 65
                """,(r,n)->new PrivateResource(r.getString(1),r.getString(2),r.getString(3),r.getString(4)),parameters);
            if(imported.size()+authored.size()>64)throw conflict();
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
            if(all.size()>64)throw conflict();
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
        var first=jdbc.query("""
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
              ORDER BY h.content_id LIMIT 65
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
            if(all.size()>64)throw conflict();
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
            if(matches.size()>64)throw conflict();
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
        var list=jdbc.query("""
            SELECT h.old_draft_id,h.old_revision,r.source_id,r.listing_version,r.basis_ref,LOWER(HEX(r.content_digest)),
                   h.domain_receipt,b.member_version,b.member_effect,o.author_broker_id,o.auth_digest,o.author_user_id
              FROM marketing_hr_trade_draft_handler h
              JOIN marketing_hr_trade_draft_store_origin o ON o.draft_id=h.old_draft_id AND o.revision_no=h.old_revision
                AND o.author_user_id=h.outgoing_user_id AND o.company_id=h.company_id AND o.store_id=h.original_store
              JOIN marketing_trade_draft d ON d.draft_id=o.draft_id AND d.current_revision=o.revision_no AND d.actor_user_id=o.author_user_id
              JOIN marketing_trade_draft_revision r ON r.draft_id=o.draft_id AND r.revision=o.revision_no AND r.content_digest=o.content_digest
              JOIN marketing_hr_bundle_member b ON b.case_ref=h.case_ref AND b.version_no=h.case_version AND b.member_kind='TRADE_DRAFT'
                 AND b.member_id=h.old_draft_id AND b.member_effect IS NOT NULL
             WHERE h.case_ref=? AND h.case_version=? AND h.manifest_digest=? AND h.target_digest=? AND h.company_id=?
               AND h.original_store=? AND h.outgoing_user_id=? AND h.receiver_user_id=? AND h.receiver_broker_id=?
               AND r.source_system='legacy-local' AND r.marketing_use='COMPLETED_CASE' ORDER BY h.old_draft_id LIMIT 65
            """,(r,n)->{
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
        if(all.size()>64)throw conflict();return java.util.List.copyOf(all);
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
            if (actor<=0 || request==null || !valid(command) || action==null || action==Action.REVIEW_RECEIPT_READ || HrHandoffAuthorityRpc.manifestRead(action)) throw denied();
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
                case REVIEW_RECEIPT_READ, RECIPIENT_MANIFEST_READ, REVIEW_MANIFEST_READ -> throw denied(); // 所有只读短证都不入决议簿。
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
