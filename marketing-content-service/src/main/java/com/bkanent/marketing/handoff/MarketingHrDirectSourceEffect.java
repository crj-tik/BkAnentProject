package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 同一直接源办理的本域准备及应用；不返回 Marketing 全域回执，不注册正式流程。 */
final class MarketingHrDirectSourceEffect {
    private final JdbcTemplate jdbc;
    private final MarketingHrCaseLedger ledger;
    private final Pin market,auth;
    private final Clock clock;
    private final TransactionTemplate tx;
    MarketingHrDirectSourceEffect(JdbcTemplate jdbc,long company,Pin market,Pin auth,Clock clock) {
        if(company<1||market==null||auth==null||market.key().equals(auth.key())||clock==null)throw denied();
        this.jdbc=Objects.requireNonNull(jdbc);this.ledger=new MarketingHrCaseLedger(jdbc,company);
        this.market=market;this.auth=auth;this.clock=clock;
        tx=new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);tx.setTimeout(4);
    }
    record Source(UUID image,String publication,String hash,Item item,String batch,long revision) {
        boolean original() { return batch!=null; }
        String kind() { return original()?"ORIGINAL":"DERIVATIVE"; }
        boolean draftOnly(){return publication==null;}
        String responsibilityKind(){return draftOnly()?kind()+"_DRAFT":kind();}
    }
    record Direct(Source source,String upstreamApplication) { }
    private record Existing(String publication,String target,String sourceVersion,long manager,long broker,String prepared,String effect,
                            String kind,long revision,String hash) { }

    Source inspect(Target t,UUID image) {
        outside();if(!t.source().equals(ledger.exact(t.source().caseRef())))throw denied();
        return Objects.requireNonNull(tx.execute(x->source(t,image)));
    }

    String step(MarketingHrCaseWorkflow.WorkOrder order,UserSeal act,UUID image,String localPrepare) {
        if(image==null)throw denied();
        var checked=check(order,act,localPrepare,false);
        return Objects.requireNonNull(tx.execute(x->stepDirectInVerifiedTransaction(order,act,image,localPrepare,checked)));
    }
    private String stepDirectInVerifiedTransaction(MarketingHrCaseWorkflow.WorkOrder order,UserSeal act,UUID image,String localPrepare,Checked checked) {
        var t=checked.target();var s=checked.source();
        var current=checked.current();var review=checked.review();boolean prepare=checked.prepare();
            // 与真正的审批、撤回共用最上游出版锁；读出候选不是准备或生效。
            lockWork(t,image);
            lockExact(checked);
            var before=read(image);
            if(prepare&&before!=null&&before.effect()==null&&!before.target().equals(t.binding())&&releaseEarlier(t,image,before))before=null;
            if(!prepare&&before!=null&&before.effect()!=null){
                if(!before.target().equals(t.binding())||!before.prepared().equals(localPrepare)
                        ||before.manager()!=s.receiver()||before.broker()!=act.recipientBroker())throw conflict();
                order.verify(market,clock);return before.effect(); // 生效后新审批合法改变业务；重放仍只读旧收据。
            }
            var observed=source(t,image);
            if(!listed(current.manifest(),observed.item(),observed.draftOnly()?Family.MARKETING_MATERIALS:Family.MARKETING_MATERIAL_RIGHTS))throw conflict();
            String prepared=digest("marketing-direct-source:prepared:v1\n"+t.binding()+"\n"+order.sourceDigest()+"\n"+review.digest()+"\n"
                    +observed.item().opaqueRef()+"\n"+observed.item().versionDigest()+"\n"+act.recipientBroker());
            if(before!=null&&(!Objects.equals(before.publication(),observed.publication())||!before.target().equals(t.binding())
                    ||!before.sourceVersion().equals(observed.item().versionDigest())||before.manager()!=s.receiver()
                    ||before.broker()!=act.recipientBroker()||!before.prepared().equals(prepared)))throw conflict();
            final String result;
            if(prepare){
                if(before==null&&jdbc.update("""
                    INSERT INTO marketing_hr_direct_source_responsibility(image_uuid,publication_id,case_ref,case_version,
                       target_digest,source_version,parent_hash,company_id,original_store,author_user,manager_user,manager_broker,
                       prepared_receipt,source_kind,source_revision)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,image.toString(),observed.publication(),s.caseRef().toString(),t.version(),t.binding(),
                        observed.item().versionDigest(),observed.hash(),s.company(),t.originalStore(),s.outgoing(),s.receiver(),
                        act.recipientBroker(),prepared,observed.responsibilityKind(),observed.revision())!=1)throw conflict();
                result=prepared;
            } else {
                if(current.phase()!=MarketingHrCaseLedger.Phase.APPLYING||before==null||!prepared.equals(localPrepare))throw conflict();
                result=digest("marketing-direct-source:effect:v1\n"+prepared+"\n"+act.request()+"\n"+order.fence());
                if(jdbc.update("""
                    UPDATE marketing_hr_direct_source_responsibility SET effect_receipt=?
                     WHERE image_uuid=? AND target_digest=? AND prepared_receipt=? AND effect_receipt IS NULL
                    """,result,image.toString(),t.binding(),prepared)!=1)throw conflict();
            }
            order.verify(market,clock);return result;
    }


    private record Checked(MarketingHrCaseLedger.Version current,MarketingHrCaseLedger.ActorAction review,
                           HrHandoffCustomerOriginRpc.CaseSource source,Target target,boolean prepare) { }
    private Checked check(MarketingHrCaseWorkflow.WorkOrder order,UserSeal act,String localPrepare,boolean soleLocalEffect){
        outside();if(order==null||act==null||order.effect()==null||order.domain()!=Domain.MARKETING)throw denied();
        order.verify(market,clock);var t=order.target();
        boolean prepare=order.effect()==Effect.PREPARED_NO_EFFECT;
        if(prepare?(localPrepare!=null):(!hash(localPrepare)))throw denied();
        var current=ledger.current(t);
        var accept=ledger.action(t,Action.RECIPIENT_ACCEPT);
        var review=ledger.action(t,Action.INDEPENDENT_REVIEW);
        if(accept==null||review==null||accept.actor()!=t.source().receiver()||review.actor()==accept.actor()
                ||review.actor()==t.source().outgoing()||!review.digest().equals(order.approvedDecision()))throw denied();
        var accepted=past(t,Action.RECIPIENT_ACCEPT,accept,t.manifestDigest());
        var approved=past(t,Action.INDEPENDENT_REVIEW,review,accept.digest());
        if(accepted.recipientBroker()!=approved.recipientBroker()||act.recipientBroker()!=approved.recipientBroker())throw denied();
        if(prepare) {
            if(current.phase()!=MarketingHrCaseLedger.Phase.APPROVED||!review.digest().equals(order.fence()))throw conflict();
            // Auth 逐次验原网关签名；同一逻辑审批重试不重用原网关随机号。
            act.verify(Action.INDEPENDENT_REVIEW,t,review.request(),review.actor(),act.originalRequestDigest(),accept.digest(),auth,clock.instant());
        } else {
            if(current.phase()!=MarketingHrCaseLedger.Phase.APPLYING&&current.phase()!=MarketingHrCaseLedger.Phase.COMPLETE)throw conflict();
            var all=ledger.receipts(t,Effect.PREPARED_NO_EFFECT);
            if(all.size()!=Domain.values().length||soleLocalEffect&&!Objects.equals(localPrepare,all.get(Domain.MARKETING)))throw conflict();
            var activate=ledger.action(t,Action.ACTIVATE);
            String previous=digest(review.digest()+"\n"+String.join("\n",Arrays.stream(Domain.values()).map(all::get).toList()));
            if(activate==null||activate.actor()!=review.actor()
                    ||!activate.request().equals(UUID.nameUUIDFromBytes(("activate:"+t.binding()+":"+review.request()).getBytes(StandardCharsets.US_ASCII)))
                    ||!act.equals(past(t,Action.ACTIVATE,activate,previous))
                    ||!order.fence().equals(digest(activate.digest()+"\n"+all.get(Domain.MARKETING))))throw denied();
        }
        if(!current.manifest().contains("\nMARKETING:"+order.sourceDigest()+"\n"))throw conflict();
        return new Checked(current,review,t.source(),t,prepare);
    }
    private void lockExact(Checked checked){
        var t=checked.target();var current=checked.current();
        var head=jdbc.queryForList("SELECT case_ref FROM marketing_hr_handoff_request WHERE case_ref=? FOR UPDATE",
                String.class,t.source().caseRef().toString());
        var phase=jdbc.queryForList("""
             SELECT phase FROM marketing_hr_case_version WHERE case_ref=? AND version_no=? AND manifest_digest=?
             AND original_store_id=? AND version_no=(SELECT MAX(v.version_no) FROM marketing_hr_case_version v WHERE v.case_ref=?)
             """,String.class,t.source().caseRef().toString(),t.version(),t.manifestDigest(),t.originalStore(),t.source().caseRef().toString());
        var s=t.source();
        var original=jdbc.queryForObject("""
             SELECT COUNT(*) FROM marketing_hr_handoff_request
              WHERE case_ref=? AND company_id=? AND outgoing_user_id=? AND proposed_receiver_user_id=?
                AND body_digest=? AND caller=? AND case_state='PENDING_SOURCE_VERIFICATION'
             """,Integer.class,s.caseRef().toString(),s.company(),s.outgoing(),s.receiver(),s.registeredDigest(),HrHandoffIngress.CALLER);
        if(head.size()!=1||!Integer.valueOf(1).equals(original)||!phase.equals(List.of(current.phase().name())))throw conflict();
    }

    record PrivateSource(UUID image,String hash,Item item) { }
    private record PrivatePreparation(String version,String target,long manager,long broker,String receipt,String effect) { }

    PrivateSource inspectPrivate(Target t,UUID image){
        outside();if(t==null||image==null||!t.source().equals(ledger.exact(t.source().caseRef())))throw denied();
        return Objects.requireNonNull(tx.execute(x->privateSource(t,image)));
    }

    void requireDraftProof(MarketingHrCaseWorkflow.WorkOrder order,UserSeal checked,String prepared){
        check(order,checked,prepared,true);
    }
    String stepPrivate(MarketingHrCaseWorkflow.WorkOrder order,UserSeal act,UUID image,String localPrepare) {
        return stepPrivate(order,act,image,localPrepare,()->{});
    }
    String stepPrivate(MarketingHrCaseWorkflow.WorkOrder order,UserSeal act,UUID image,String localPrepare,Runnable verifiedNativeFence) {
        if(image==null||verifiedNativeFence==null)throw denied();
        var checked=check(order,act,localPrepare,true);
        return Objects.requireNonNull(tx.execute(x->{
            verifiedNativeFence.run();
            return stepPrivateInVerifiedTransaction(order,act,image,localPrepare,checked,true);
        }));
    }
    private String stepPrivateInVerifiedTransaction(MarketingHrCaseWorkflow.WorkOrder order,UserSeal act,UUID image,
            String localPrepare,Checked checked,boolean sole){
        var t=checked.target();var s=checked.source();
            // 保持与导入同一物理主键锁；只改现经办映射，不复制、改写或转公开原图。
            if(!jdbc.queryForList("SELECT image_uuid FROM marketing_private_image_import WHERE image_uuid=? AND owner_user_id=? FOR UPDATE",
                    String.class,image.toString(),s.outgoing()).equals(List.of(image.toString())))throw conflict();
            lockExact(checked);
            var before=privatePreparation(image);
            if(checked.prepare()&&before!=null&&!before.target().equals(t.binding())&&before.effect()==null
                    &&releasePrivateEarlier(t,image,before))before=null;
            if(!checked.prepare()&&before!=null&&before.effect()!=null){
                if(!before.target().equals(t.binding())||!before.receipt().equals(localPrepare)||before.manager()!=s.receiver()
                        ||before.broker()!=act.recipientBroker()||!List.of(before.effect()).equals(jdbc.queryForList("""
                       SELECT domain_receipt FROM marketing_hr_private_import_manager WHERE image_uuid=? AND case_ref=? AND case_version=?
                          AND target_digest=? AND manager_user_id=? AND manager_broker_id=? AND original_store=?
                       """,String.class,image.toString(),s.caseRef().toString(),t.version(),t.binding(),s.receiver(),act.recipientBroker(),t.originalStore())))
                    throw conflict();
                order.verify(market,clock);return before.effect();
            }
            var item=privateSource(t,image); if(sole)requireSolePrivateCut(checked.current().manifest(),order,item.item());
            String prepared=digest("marketing-private-import:prepared:v1\n"+t.binding()+"\n"+order.sourceDigest()+"\n"+order.approvedDecision()
                    +"\n"+item.item().opaqueRef()+"\n"+item.item().versionDigest()+"\n"+act.recipientBroker());
            if(before!=null&&(!before.version().equals(item.item().versionDigest())||!before.target().equals(t.binding())
                    ||before.manager()!=s.receiver()||before.broker()!=act.recipientBroker()||!before.receipt().equals(prepared)))throw conflict();
            if(checked.prepare()){
                if(before==null&&jdbc.update("""
                    INSERT INTO marketing_hr_private_import_prepare(image_uuid,case_ref,case_version,target_digest,source_version,
                       manager_user_id,manager_broker_id,prepared_receipt) VALUES(?,?,?,?,?,?,?,?)
                    """,image.toString(),s.caseRef().toString(),t.version(),t.binding(),item.item().versionDigest(),s.receiver(),
                       act.recipientBroker(),prepared)!=1)throw conflict();
                order.verify(market,clock);return prepared;
            }
            if(before==null||!prepared.equals(localPrepare)||checked.current().phase()!=MarketingHrCaseLedger.Phase.APPLYING)throw conflict();
            String receipt=digest("marketing-private-import:effective:v1\n"+prepared+"\n"+act.request()+"\n"+order.fence());
            if(jdbc.update("""
                INSERT INTO marketing_hr_private_import_manager(image_uuid,case_ref,case_version,target_digest,domain_receipt,
                    manager_user_id,manager_broker_id,company_id,original_store,author_user_id,private_hash) VALUES(?,?,?,?,?,?,?,?,?,?,?)
                """,image.toString(),s.caseRef().toString(),t.version(),t.binding(),receipt,s.receiver(),act.recipientBroker(),
                    s.company(),t.originalStore(),s.outgoing(),item.hash())!=1)throw conflict();
            if(jdbc.update("""
                UPDATE marketing_hr_private_import_prepare SET effect_receipt=? WHERE image_uuid=? AND target_digest=?
                    AND prepared_receipt=? AND effect_receipt IS NULL
                """,receipt,image.toString(),t.binding(),prepared)!=1)throw conflict();
            // 只有中央确认四域回执后，既有私用 HTTP 才会比较本域收据并启用。
            order.verify(market,clock);return receipt;
    }

    private List<MarketingHrBundleReceipt.Member> bundleMembers(Target t,MarketingHrPrivateOnlyScope.Cut cut) {
        var members=new ArrayList<MarketingHrBundleReceipt.Member>();
        for(var id:cut.images())members.add(new MarketingHrBundleReceipt.Member(MarketingHrBundleReceipt.Kind.PRIVATE_PNG,
                id.toString(),privateSource(t,id).item().versionDigest()));
        for(var d:cut.directs())members.add(new MarketingHrBundleReceipt.Member(MarketingHrBundleReceipt.Kind.DIRECT_SOURCE,
                d.source().image().toString(),d.source().item().versionDigest()));
        for(var draft:cut.drafts())members.add(new MarketingHrBundleReceipt.Member(MarketingHrBundleReceipt.Kind.STORE_DRAFT,
                draft.content(),draft.item().versionDigest()));
        for(var draft:cut.tradeDrafts())members.add(new MarketingHrBundleReceipt.Member(MarketingHrBundleReceipt.Kind.TRADE_DRAFT,
                draft.id(),draft.item().versionDigest()));
        for(var loss:cut.site().losses())members.add(new MarketingHrBundleReceipt.Member(MarketingHrBundleReceipt.Kind.SITE_LOSS,
                loss.id(),loss.item().versionDigest()));
        return MarketingHrBundleReceipt.sorted(members);
    }
    private void lockBundleRoots(Target t,List<String> images){
        // 排序按真实上游根而非显示 UUID；未发布原图锁原始成功行，不能伪作已有出版。
        var ids=new TreeSet<String>();
        for(var image:images)ids.add(rootOf(UUID.fromString(image)));
        var nativeRoot=new MarketingHrNativeRootSource(jdbc);
        for(var id:ids) {
            var uuid=UUID.fromString(id);
            if(nativeRoot.hasPublication(uuid))lockRootPublication(id);
            else nativeRoot.privateSource(t,uuid,true);
        }
    }
    private void lockWork(Target t,UUID id){
        var nativeRoot=new MarketingHrNativeRootSource(jdbc);
        var root=rootOf(id);
        if(!nativeRoot.hasPublication(UUID.fromString(root))){
            if(!root.equals(id.toString()))throw conflict();
            nativeRoot.privateSource(t,id,true);return;
        }
        lockRootPublication(root);
        if(!root.equals(id.toString())&&!Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM marketing_root_derivative_publication WHERE image_uuid=?)",Boolean.class,id.toString())))
            new MarketingHrNativeLibraryCoverage(jdbc,t.source().company()).exactPrivateAuthored(t,id,"DERIVATIVE",true);
    }
    String prepareBundle(MarketingHrCaseWorkflow.WorkOrder order,UserSeal act,MarketingHrPrivateOnlyScope.Cut observed,
            MarketingHrPrivateOnlyScope scope,MarketingHrWorkflowSaveResponsibility drafts){
        if(order.effect()!=Effect.PREPARED_NO_EFFECT||!observed.bundle()||drafts==null)throw conflict();
        var checked=check(order,act,null,true);var t=order.target();
        return Objects.requireNonNull(tx.execute(st->{
            lockBundleRoots(t,observed.directs().stream().map(d->d.source().image().toString()).toList());
            scope.checkedBundle(order,observed);
            requireExactSegment(checked.current().manifest(),order.sourceDigest(),observed.families());
            lockExact(checked);
            var repo=new MarketingHrBundleReceipt(jdbc);
            var previous=repo.lock(t,order.sourceDigest(),order.approvedDecision(),null);
            var entries=new ArrayList<MarketingHrBundleReceipt.Entry>();
            for(var m:bundleMembers(t,observed)){
                String local=switch(m.kind()){
                    case PRIVATE_PNG -> stepPrivateInVerifiedTransaction(order,act,UUID.fromString(m.id()),null,checked,false);
                    case DIRECT_SOURCE -> stepDirectInVerifiedTransaction(order,act,UUID.fromString(m.id()),null,checked);
                    case STORE_DRAFT -> drafts.stepInVerifiedTransaction(order,act,selectDraft(observed.drafts(),m),null,!observed.tradeDrafts().isEmpty());
                    case TRADE_DRAFT -> scope.trade().verifyStage(order,act,selectTrade(observed.tradeDrafts(),m),null);
                    case SITE_LOSS -> scope.site().prepare(order,act,observed.site().losses().stream()
                        .filter(x->x.id().equals(m.id())&&x.item().versionDigest().equals(m.version())).findFirst().orElseThrow());
                };
                entries.add(new MarketingHrBundleReceipt.Entry(m,local,null));
            }
            var result=repo.prepare(t,order.sourceDigest(),order.approvedDecision(),entries,previous);
            order.verify(market,clock);return result;
        }));
    }
    String tryCommittedBundle(MarketingHrCaseWorkflow.WorkOrder order,UserSeal act,String aggregate,
            MarketingHrPrivateOnlyScope scope,MarketingHrWorkflowSaveResponsibility drafts) {
        if(drafts==null||order.effect()!=Effect.EFFECTIVE)return null;
        var t=order.target();var repo=new MarketingHrBundleReceipt(jdbc);
        if(!repo.present(t))return null;
        var checked=check(order,act,aggregate,true);var initial=repo.entries(t,false);
        return Objects.requireNonNull(tx.execute(st->{
            lockBundleRoots(t,directIds(initial));
            scope.requireCommittedFence(order);lockExact(checked);
            var prior=repo.lock(t,order.sourceDigest(),order.approvedDecision(),aggregate);
            if(prior==null||!prior.entries().equals(initial))throw conflict();
            var applied=new ArrayList<MarketingHrBundleReceipt.Entry>();
            var tradeDrafts=prior.entries().stream().anyMatch(e->e.member().kind()==MarketingHrBundleReceipt.Kind.TRADE_DRAFT)
                ?scope.trade().cut(t):List.<MarketingHrTradeCaseResponsibility.Draft>of();
            var originalDrafts=prior.entries().stream().anyMatch(e->e.member().kind()==MarketingHrBundleReceipt.Kind.STORE_DRAFT)
                ?drafts.observeCommitted(t,!tradeDrafts.isEmpty()):List.<MarketingHrWorkflowSaveResponsibility.Draft>of();
            for(var entry:prior.entries()){
                var m=entry.member();
                var local=switch(m.kind()){
                    case PRIVATE_PNG -> stepPrivateInVerifiedTransaction(order,act,UUID.fromString(m.id()),entry.prepared(),checked,false);
                    // 提交后如原用途即时撤销，只可恢复冻结经办和原准备收据，不能把撤回变回生效。
                    case DIRECT_SOURCE -> committedDirectMember(order,act,UUID.fromString(m.id()),entry.prepared());
                    case STORE_DRAFT -> drafts.stepInVerifiedTransaction(order,act,selectDraft(originalDrafts,m),entry.prepared(),!tradeDrafts.isEmpty());
                    case TRADE_DRAFT -> scope.trade().verifyStage(order,act,selectTrade(tradeDrafts,m),entry.prepared());
                    case SITE_LOSS -> scope.site().effective(order,act,m,entry.prepared());
                };
                applied.add(new MarketingHrBundleReceipt.Entry(m,entry.prepared(),local));
            }
            var result=repo.apply(t,prior,applied);
            for(var entry:applied)if(entry.member().kind()==MarketingHrBundleReceipt.Kind.TRADE_DRAFT)
                scope.trade().assign(order,act,selectTrade(tradeDrafts,entry.member()),result);
            order.verify(market,clock);return result;
        }));
    }
    private static MarketingHrTradeCaseResponsibility.Draft selectTrade(List<MarketingHrTradeCaseResponsibility.Draft> all,
            MarketingHrBundleReceipt.Member member){
        var one=all.stream().filter(x->x.id().equals(member.id())&&x.item().versionDigest().equals(member.version())).toList();
        if(one.size()!=1)throw conflict();
        return one.get(0);
    }
    private static MarketingHrWorkflowSaveResponsibility.Draft selectDraft(List<MarketingHrWorkflowSaveResponsibility.Draft> all,
            MarketingHrBundleReceipt.Member member){
        var one=all.stream().filter(x->x.content().equals(member.id())&&x.item().versionDigest().equals(member.version())).toList();
        if(one.size()!=1)throw conflict();
        return one.get(0);
    }
    private static List<String> directIds(List<MarketingHrBundleReceipt.Entry> entries){
        return entries.stream().filter(e->e.member().kind()==MarketingHrBundleReceipt.Kind.DIRECT_SOURCE)
            .map(e->e.member().id()).toList();
    }
    MarketingHrCaseWorkflow.ActivationFence bundleActivationFence(Target t,String manifest,String prepared,long broker,
            MarketingHrPrivateOnlyScope scope) {
        outside();
        var repo=new MarketingHrBundleReceipt(jdbc);
        if(!repo.present(t))return null;
        if(!hash(prepared)||broker<1||!digest(manifest).equals(t.manifestDigest()))throw denied();
        var lines=Arrays.asList(manifest.split("\\n",-1));
        var marketLines=lines.stream().filter(line->line.matches("MARKETING:[a-f0-9]{64}")).toList();
        if(marketLines.size()!=1)throw conflict();
        String source=marketLines.get(0).substring("MARKETING:".length());
        var initial=repo.entries(t,false);
        return new MarketingHrCaseWorkflow.ActivationFence(()->lockBundleRoots(t,directIds(initial)),()->{
            var record=repo.lock(t,source,null,prepared);
            if(record==null||!record.entries().equals(initial)||record.head().effective()!=null)throw conflict();
            var now=scope.requireBundleActivation(t,source);
            requireExactSegment(manifest,source,now.families());
            if(!bundleMembers(t,now).equals(initial.stream().map(MarketingHrBundleReceipt.Entry::member).toList()))throw conflict();
            for(var entry:initial){
                if(entry.member().kind()!=MarketingHrBundleReceipt.Kind.DIRECT_SOURCE)continue;
                var r=read(UUID.fromString(entry.member().id()));
                if(r==null||r.effect()!=null||!r.target().equals(t.binding())||!r.prepared().equals(entry.prepared())
                    ||!r.sourceVersion().equals(entry.member().version())||r.manager()!=t.source().receiver()||r.broker()!=broker)throw conflict();
            }
        });
    }
    private static void requireExactSegment(String manifest,String source,List<FamilyCut> families){
        var segment=new ArrayList<String>();segment.add("MARKETING:"+source);
        for(var family:families){
            segment.add(family.family().name()+":"+family.coverageRevision()+":"+family.items().size());
            for(var item:family.items())segment.add(item.opaqueRef()+":"+item.versionDigest());
        }
        var lines=Arrays.asList(manifest.split("\\n",-1));
        int offset=lines.indexOf(segment.get(0)),end=offset+segment.size();
        if(offset<=0||offset!=lines.lastIndexOf(segment.get(0))||end>=lines.size()
            ||!lines.subList(offset,end).equals(segment)||!lines.get(end).matches("AGENT:[0-9a-f]{64}"))throw conflict();
    }

    String stepMixed(MarketingHrCaseWorkflow.WorkOrder order,UserSeal act,MarketingHrPrivateOnlyScope.Cut observed,
            String aggregate,MarketingHrPrivateOnlyScope scope,MarketingHrWorkflowSaveResponsibility drafts) {
        if(observed.image()==null||observed.draft()==null)throw conflict();
        var checked=check(order,act,aggregate,true);
        var t=order.target();
        return Objects.requireNonNull(tx.execute(state->{
            // 始终先锁根出版，再锁同案和其准备成员，与原权利人真实撤回保持相同顺序。
            if(observed.direct()!=null)lockRoot(observed.direct().source().image());
            scope.checkedApply(order,observed.image(),observed.draft(),observed.direct());
            // 按冻结的完整域段核原图与原稿，不接受仅有某一项或同数量不同版。
            var segment=new ArrayList<String>();segment.add("MARKETING:"+order.sourceDigest());
            for(var f:observed.families()){
                segment.add(f.family().name()+":"+f.coverageRevision()+":"+f.items().size());
                for(var i:f.items())segment.add(i.opaqueRef()+":"+i.versionDigest());
            }
            var lines=Arrays.asList(checked.current().manifest().split("\n",-1));
            int offset=lines.indexOf(segment.get(0)),after=offset+segment.size();
            if(offset<=0||offset!=lines.lastIndexOf(segment.get(0))||after>=lines.size()
                    ||!lines.subList(offset,after).equals(segment)||!lines.get(after).matches("AGENT:[0-9a-f]{64}"))throw conflict();
            lockExact(checked);
            var m=new MarketingHrMixedReceipt(jdbc);
            var old=m.load(t,observed,order.sourceDigest());
            if(!checked.prepare()&&(old==null||!old.prepared().equals(aggregate)))throw conflict();
            String image=stepPrivateInVerifiedTransaction(order,act,observed.image(),old==null||checked.prepare()?null:old.imagePrep(),checked,false);
            String draft=drafts.stepInVerifiedTransaction(order,act,observed.draft(),old==null||checked.prepare()?null:old.draftPrep());
            String right=observed.direct()==null?null:stepDirectInVerifiedTransaction(order,act,observed.direct().source().image(),
                    checked.prepare()?null:old.directPrep(),checked);
            String result=m.record(t,observed,order.sourceDigest(),order.approvedDecision(),checked.prepare(),old,image,draft,right);
            order.verify(market,clock);return result;
        }));
    }


    String tryCommittedDirect(MarketingHrCaseWorkflow.WorkOrder order,UserSeal act,String aggregate,
            MarketingHrPrivateOnlyScope scope,MarketingHrWorkflowSaveResponsibility drafts){
        var t=order.target();var receipts=new MarketingHrMixedReceipt(jdbc);
        if(!receipts.hasSealedDirect(t))return null;
        var authorized=check(order,act,aggregate,true);
        var sealed=receipts.peekDirect(t,aggregate);
        try {return Objects.requireNonNull(tx.execute(state->{
            lockRoot(sealed);
            scope.requireCommittedFence(order);lockExact(authorized);
            var old=receipts.loadCommittedDirect(t,order.sourceDigest(),aggregate);
            UUID image=UUID.fromString(old.image()),direct=UUID.fromString(old.direct());
            if(!sealed.equals(direct))throw conflict();
            var draft=drafts.observe(t);
            if(draft==null||!draft.content().equals(old.draft()))throw conflict();
            var png=stepPrivateInVerifiedTransaction(order,act,image,old.imagePrep(),authorized,false);
            var draftEffect=drafts.stepInVerifiedTransaction(order,act,draft,old.draftPrep());
            String right=committedDirectMember(order,act,direct,old.directPrep());
            String result=receipts.recordCommitted(t,old,png,draftEffect,right);
            order.verify(market,clock);return result;
        }));}catch(org.springframework.dao.DataAccessException|org.springframework.transaction.TransactionException failed){
            for(Throwable c=failed;c!=null;c=c.getCause())if(c instanceof java.sql.SQLException sql){
                org.slf4j.LoggerFactory.getLogger(MarketingHrDirectSourceEffect.class)
                      .warn("隔离营销同案承诺成员未落账 sqlState={} errno={}",sql.getSQLState(),sql.getErrorCode());break;
            }
            throw unavailable();
        }
    }
    MarketingHrCaseWorkflow.ActivationFence directActivationFence(Target t,String manifest,String prepared,long broker,boolean allow){
        outside();
        if(!hash(prepared)||broker<=0||!digest(manifest).equals(t.manifestDigest()))throw denied();
        var lines=Arrays.asList(manifest.split("\n",-1));
        var families=lines.stream().filter(s->s.startsWith("MARKETING_MATERIAL_RIGHTS:")).toList();
        var domain=lines.stream().filter(s->s.matches("MARKETING:[a-f0-9]{64}")).toList();
        if(families.size()!=1||domain.size()!=1||!families.get(0).matches("MARKETING_MATERIAL_RIGHTS:[a-f0-9]{64}:[01]"))
            throw conflict();
        if(families.get(0).endsWith(":0"))return MarketingHrCaseWorkflow.ActivationFence.NONE;
        if(!allow)throw unavailable();
        String sourceDigest=domain.get(0).substring("MARKETING:".length());
        var receipts=new MarketingHrMixedReceipt(jdbc);
        var id=receipts.peekDirect(t,prepared);
        return new MarketingHrCaseWorkflow.ActivationFence(()->lockRoot(id),()->{
            if(!TransactionSynchronizationManager.isActualTransactionActive()
                    ||TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                    ||!Objects.equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel(),java.sql.Connection.TRANSACTION_SERIALIZABLE))
                throw denied();
            var m=receipts.loadCommittedDirect(t,sourceDigest,prepared);
            var saved=read(id);
            var current=boundedDirect(t); // 真原作者若先提交撤回，此处立即拒绝，无 ACTIVATE 写入。
            if(!m.direct().equals(id.toString())||m.effective()!=null||saved==null||saved.effect()!=null||current==null
                    ||!saved.target().equals(t.binding())||!saved.prepared().equals(m.directPrep())
                    ||saved.manager()!=t.source().receiver()||saved.broker()!=broker
                    ||!current.source().image().equals(id)||!current.source().publication().equals(saved.publication())
                    ||!current.source().item().versionDigest().equals(saved.sourceVersion())||!listed(manifest,current.source().item()))throw conflict();
        });
    }
    private String committedDirectMember(MarketingHrCaseWorkflow.WorkOrder o,UserSeal act,UUID image,String prep){
        var t=o.target();lockWork(t,image);var item=read(image);
        // 这里只接正式提交时冻结的本域同版责任，不复活权利或替别人下决定。上游即时撤回仍由真实业务判定。
        if(item==null||!Objects.equals(item.prepared(),prep)||!item.target().equals(t.binding())
                ||item.manager()!=t.source().receiver()||item.broker()!=act.recipientBroker()
                ||!matchesCommittedPublication(t,image,item))throw conflict();
        String effect=digest("marketing-direct-source:effect:v1\n"+prep+"\n"+act.request()+"\n"+o.fence());
        if(item.effect()!=null){if(!effect.equals(item.effect()))throw conflict();return effect;}
        if(jdbc.update("""
              UPDATE marketing_hr_direct_source_responsibility SET effect_receipt=?
               WHERE image_uuid=? AND case_ref=? AND case_version=? AND target_digest=? AND prepared_receipt=? AND effect_receipt IS NULL
              """,effect,image.toString(),t.source().caseRef().toString(),t.version(),t.binding(),prep)!=1)throw conflict();
        return effect;
    }
    private boolean matchesCommittedPublication(Target target,UUID image,Existing row) {
        if("ORIGINAL_DRAFT".equals(row.kind())||"DERIVATIVE_DRAFT".equals(row.kind())){
            var now=source(target,image);
            return now.draftOnly()&&now.responsibilityKind().equals(row.kind())&&now.revision()==row.revision()
                &&now.hash().equals(row.hash())&&now.item().versionDigest().equals(row.sourceVersion())&&row.publication()==null;
        }
        if("DERIVATIVE".equals(row.kind())) return row.revision()==1 &&
                jdbc.queryForList("""
                    SELECT publication_id FROM marketing_root_derivative_publication WHERE image_uuid=? AND content_hash=?
                    """,String.class,image.toString(),row.hash()).equals(List.of(row.publication()));
        if(!"ORIGINAL".equals(row.kind())||!image.toString().equals(row.publication()))return false;
        // 提交后只认不可变准备的发布版；不重查/恢复后来合法撤回的许可。
        return jdbc.queryForList("""
                SELECT image_uuid FROM marketing_draft_image_publication WHERE image_uuid=? AND owner_user_id=?
                  AND image_revision=? AND image_hash=?
                """,String.class,image.toString(),target.source().outgoing(),row.revision(),row.hash()).equals(List.of(row.publication()));
    }
    Direct boundedDirect(Target t) {
        var all=boundedDirects(t);
        if(all.size()>1)throw unavailable();
        return all.isEmpty()?null:all.get(0);
    }
    List<Direct> boundedDirects(Target t) {
        var exact=jdbc.queryForList("SELECT image_uuid FROM marketing_root_derivative_draft WHERE creator_id=? ORDER BY image_uuid LIMIT 65",
                String.class,t.source().outgoing());
        var rows=new ArrayList<>(new MarketingHrNativeRootSource(jdbc).bounded(t));
        if(exact.size()+rows.size()>64)throw unavailable();
        for(var raw:exact){
            UUID id=UUID.fromString(raw);
            if(!id.toString().equals(raw))throw unavailable();
            rows.add(directDerivative(t,id));
        }
        rows.sort(Comparator.comparing(x->x.source().image()));
        if(rows.stream().map(x->x.source().image()).distinct().count()!=rows.size())throw unavailable();
        return List.copyOf(rows);
    }
    private Direct directDerivative(Target t,UUID id){
        var observed=source(t,id);
        // 一级衍生的原件来源是创作当时的确切授权。私稿不取得原许可或发布权。
        var upstream=jdbc.queryForList("""
            SELECT a.application_id FROM marketing_root_derivative_draft d
             JOIN marketing_derivative_root_grant g ON g.grant_id=d.direct_grant_id
             JOIN marketing_derivative_decision k ON k.decision_id=g.decision_id AND k.outcome='APPROVE'
             JOIN marketing_derivative_application a ON a.application_id=k.application_id AND a.requester_id=d.creator_id
                    AND a.source_uuid=d.source_uuid AND a.source_hash=d.source_hash AND a.source_revision=d.source_revision
                    AND a.requested_use=d.requested_use
             JOIN marketing_derivative_application_origin z ON z.application_id=a.application_id AND z.requester_id=a.requester_id
             JOIN (
                 SELECT image_uuid,image_revision,image_hash,owner_user_id,published_at,1 AS current_version FROM marketing_draft_image_publication
                 UNION ALL
                 SELECT image_uuid,image_revision,image_hash,owner_user_id,published_at,0 AS current_version FROM marketing_draft_image_publication_history
             ) p ON p.image_uuid=d.source_uuid AND p.image_revision=d.source_revision
                    AND p.image_hash=d.source_hash AND p.owner_user_id=k.decided_by AND p.published_at<=d.created_at
             WHERE d.image_uuid=? AND z.company_id=? AND z.org_store_id=?
                AND NOT EXISTS(SELECT 1 FROM marketing_derivative_parent_binding b WHERE b.application_id=a.application_id)
                AND k.decided_at<=d.created_at
                AND NOT EXISTS(SELECT 1 FROM marketing_derivative_root_revocation v
                                  WHERE v.grant_id=g.grant_id AND v.revoked_at<=d.created_at)
                AND (?=1 OR (p.current_version=1 AND NOT EXISTS(
                    SELECT 1 FROM marketing_derivative_root_revocation u WHERE u.grant_id=g.grant_id)))
            """,String.class,id.toString(),t.source().company(),t.originalStore(),observed.draftOnly()?1:0);
        if(upstream.size()!=1||Boolean.TRUE.equals(jdbc.queryForObject("""
             SELECT EXISTS(SELECT 1 FROM marketing_derivative_application a LEFT JOIN marketing_derivative_application_origin o ON o.application_id=a.application_id
                        WHERE a.source_uuid=? AND (o.requester_id IS NULL OR o.requester_id<>a.requester_id OR o.company_id<>?))
             """,Boolean.class,id.toString(),t.source().company())))throw unavailable();
        return new Direct(observed,upstream.get(0));
    }

    PrivateSource requirePrivateSourceInSnapshot(Target t,UUID image){
        if(!TransactionSynchronizationManager.isActualTransactionActive()
                ||!Objects.equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel(),java.sql.Connection.TRANSACTION_SERIALIZABLE))throw denied();
        return privateSource(t,image);
    }
    private PrivateSource privateSource(Target t,UUID image){
        var rows=jdbc.query("""
           SELECT i.content_hash,o.ingress_digest,o.signed_scope_digest,o.submitted_digest,o.original_broker_id
             FROM marketing_private_image_import i JOIN marketing_hr_private_import_origin o ON o.image_uuid=i.image_uuid
              AND i.owner_user_id=o.original_author_id AND i.content_hash=o.sanitized_digest AND i.request_hash=o.submitted_digest
            WHERE i.image_uuid=? AND o.original_author_id=? AND o.company_id=? AND o.original_store_id=?
              AND NOT EXISTS(SELECT 1 FROM marketing_draft_image_success s WHERE s.image_uuid=i.image_uuid)
              AND NOT EXISTS(SELECT 1 FROM marketing_root_derivative_draft d WHERE d.image_uuid=i.image_uuid OR d.source_uuid=i.image_uuid)
              AND NOT EXISTS(SELECT 1 FROM marketing_draft_image_publication p WHERE p.image_uuid=i.image_uuid)
              AND NOT EXISTS(SELECT 1 FROM marketing_draft_image_share p WHERE p.image_uuid=i.image_uuid)
              AND NOT EXISTS(SELECT 1 FROM marketing_derivative_application a WHERE a.source_uuid=i.image_uuid)
           """,(r,n)->List.of(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5)),image.toString(),
              t.source().outgoing(),t.source().company(),t.originalStore());
        if(rows.size()!=1 || rows.get(0).subList(0,4).stream().anyMatch(v->!hash(v)) || !rows.get(0).get(4).matches("[1-9][0-9]{0,18}"))throw unavailable();
        var p=rows.get(0);
        // 与原生三类图库采集使用同一私图别名及提交值；不把内部 UUID 或图字节写进归档。
        var k=digest("marketing-hr-asset-item:v1\n"+HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore())+"\nEXTERNAL_UPLOAD:"+image);
        return new PrivateSource(image,p.get(0),new Item(k,digest("marketing-hr-asset-version:v1\n"+k+"\n1\n"+p.get(0)
                +"\n-\nOWNER\n-\n-\n"+p.get(0)+"\n"+p.get(1)+"\n"+p.get(2)+"\n"+p.get(3))));
    }

    private void requireSolePrivateCut(String manifest,MarketingHrCaseWorkflow.WorkOrder order,Item item){
        var lines=Arrays.asList(manifest.split("\n",-1));
        int start=lines.indexOf("MARKETING:"+order.sourceDigest());
        int end=lines.indexOf("MARKETING:"+order.sourceDigest())+1;
        var cuts=new ArrayList<FamilyCut>();
        if(start<1||start!=lines.lastIndexOf("MARKETING:"+order.sourceDigest()))throw conflict();
        for(var f:Family.values())if(f.domain()==Domain.MARKETING){
            if(end>=lines.size())throw conflict();
            var cols=lines.get(end++).split(":",-1);boolean material=f==Family.MARKETING_MATERIALS;
            if(cols.length!=3||!f.name().equals(cols[0])||!hash(cols[1])||!(material?"1":"0").equals(cols[2]))throw conflict();
            if(material&&(end>=lines.size()||!lines.get(end++).equals(item.opaqueRef()+":"+item.versionDigest())))throw conflict();
            cuts.add(new FamilyCut(f,cols[1],material?List.of(item):List.of()));
        }
        if(end>=lines.size()||!lines.get(end).matches("AGENT:[a-f0-9]{64}")||
                !order.sourceDigest().equals(HrHandoffCompletionEvidence.sourceDigest(Domain.MARKETING,
                  HrHandoffCompletionEvidence.caseKey(order.target().source(),order.target().originalStore()),cuts)))throw conflict();
    }

    private PrivatePreparation privatePreparation(UUID image){
        var rows=jdbc.query("""
               SELECT source_version,target_digest,manager_user_id,manager_broker_id,prepared_receipt,effect_receipt
                 FROM marketing_hr_private_import_prepare WHERE image_uuid=? FOR UPDATE
               """,(r,n)->new PrivatePreparation(r.getString(1),r.getString(2),r.getLong(3),r.getLong(4),r.getString(5),r.getString(6)),image.toString());
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }
    private boolean releasePrivateEarlier(Target t,UUID image,PrivatePreparation p){
        var rows=jdbc.queryForList("""
           SELECT a.image_uuid FROM marketing_hr_private_import_prepare a JOIN marketing_hr_case_version v
             ON v.case_ref=a.case_ref AND v.version_no=a.case_version
            WHERE a.image_uuid=? AND a.case_ref=? AND a.case_version<? AND a.target_digest=? AND a.prepared_receipt=?
              AND a.effect_receipt IS NULL AND v.phase NOT IN ('APPLYING','COMPLETE')
            """,String.class,image.toString(),t.source().caseRef().toString(),t.version(),p.target(),p.receipt());
        return rows.equals(List.of(image.toString()))&&jdbc.update("""
                 DELETE FROM marketing_hr_private_import_prepare WHERE image_uuid=? AND target_digest=? AND effect_receipt IS NULL
                 """,image.toString(),p.target())==1;
    }

    private boolean releaseEarlier(Target t,UUID image,Existing old){
        // 本案较早且未生效的准备可换版；保留中央旧版本与旧准备回执。绝不清别案或已提交项。
        var rows=jdbc.queryForList("""
            SELECT m.image_uuid FROM marketing_hr_direct_source_responsibility m
            JOIN marketing_hr_case_version v ON v.case_ref=m.case_ref AND v.version_no=m.case_version
            WHERE m.image_uuid=? AND m.case_ref=? AND m.case_version<? AND m.target_digest=? AND m.prepared_receipt=?
              AND m.effect_receipt IS NULL AND v.phase NOT IN ('APPLYING','COMPLETE')
            """,String.class,image.toString(),t.source().caseRef().toString(),t.version(),old.target(),old.prepared());
        if(!rows.equals(List.of(image.toString())))return false;
        if(jdbc.update("DELETE FROM marketing_hr_direct_source_responsibility WHERE image_uuid=? AND target_digest=? AND effect_receipt IS NULL",
                image.toString(),old.target())!=1)throw conflict();
        return true;
    }

    private Existing read(UUID image){
        var rows=jdbc.query("""
              SELECT publication_id,target_digest,source_version,manager_user,manager_broker,prepared_receipt,effect_receipt,
                     source_kind,source_revision,parent_hash
                FROM marketing_hr_direct_source_responsibility WHERE image_uuid=? FOR UPDATE
              """,(r,n)->new Existing(r.getString(1),r.getString(2),r.getString(3),r.getLong(4),r.getLong(5),r.getString(6),r.getString(7),
                  r.getString(8),r.getLong(9),r.getString(10)),image.toString());
        if(rows.size()>1)throw conflict();return rows.isEmpty()?null:rows.get(0);
    }

    private void lockRoot(UUID image){lockRootPublication(rootOf(image));}
    private void lockRootPublication(String id){
        if(!jdbc.queryForList("SELECT image_uuid FROM marketing_draft_image_publication WHERE image_uuid=? FOR UPDATE",
                String.class,id).equals(List.of(id)))throw conflict();
    }
    private String rootOf(UUID image){
        var id=image.toString();var seen=new HashSet<String>();
        for(int i=0;i<16&&seen.add(id);i++){
            var rows=jdbc.queryForList("SELECT source_uuid FROM marketing_root_derivative_draft WHERE image_uuid=?",String.class,id);
            if(rows.isEmpty())return id;
            if(rows.size()!=1)throw conflict();id=rows.get(0);
        }
        throw conflict();
    }
    private Source source(Target t,UUID image){
        if(t==null||image==null)throw denied();
        var origin=jdbc.queryForList("SELECT kind FROM marketing_hr_image_origin WHERE image_uuid=?",String.class,image.toString());
        if(origin.equals(List.of("ORIGINAL"))){
            var nativeRoot=new MarketingHrNativeRootSource(jdbc);
            return nativeRoot.hasPublication(image)?nativeRoot.cut(t,image):nativeRoot.privateSource(t,image,false);
        }
        if(!origin.equals(List.of("DERIVATIVE")))throw unavailable();
        if(Boolean.FALSE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM marketing_root_derivative_publication WHERE image_uuid=?)",
                Boolean.class,image.toString()))){
            var info=new MarketingHrNativeLibraryCoverage(jdbc,t.source().company()).exactPrivateAuthored(t,image,"DERIVATIVE",false);
            var head=info.nativeEntry().head();
            return new Source(image,null,head.hash(),info.item(),null,head.version());
        }
        var s=t.source();
        var nativeRows=jdbc.query("""
          SELECT p.publication_id,p.content_hash,d.source_uuid,d.source_revision,d.source_hash,d.direct_grant_id,
                 o.ingress_digest,o.scope_digest,o.source_digest
            FROM marketing_hr_image_origin o JOIN marketing_root_derivative_draft d ON d.image_uuid=o.image_uuid
              AND d.creator_id=o.author_user AND d.request_id=o.producer_ref AND d.content_hash=o.base_hash
            JOIN marketing_root_derivative_publication p ON p.image_uuid=d.image_uuid AND p.content_hash=d.content_hash
           WHERE o.kind='DERIVATIVE' AND o.image_uuid=? AND o.company_id=? AND o.original_store=? AND o.author_user=?
          """,(r,n)->List.of(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),
                    r.getString(7),r.getString(8),r.getString(9)),image.toString(),s.company(),t.originalStore(),s.outgoing());
        if(nativeRows.size()!=1)throw unavailable();
        var anchor=nativeRows.get(0);
        // 追溯原申请、原决定和授权/撤回；不从旧请求方门店倒推素材原属。
        var rights=jdbc.query("""
          SELECT a.application_id,a.requester_id,a.source_revision,a.source_hash,a.requested_use,a.prior_decision_id,a.request_id,a.requested_at,
                 b.source_publication_id,b.parent_grant_id,d.decision_id,d.decided_by,d.outcome,d.rejection_reason,d.decided_at,
                 g.grant_id,r.revocation_id,r.revoked_by,r.revoked_at
            FROM marketing_derivative_application a
            LEFT JOIN marketing_derivative_parent_binding b ON b.application_id=a.application_id
            LEFT JOIN marketing_derivative_decision d ON d.application_id=a.application_id
            LEFT JOIN marketing_derivative_root_grant g ON g.decision_id=d.decision_id
            LEFT JOIN marketing_derivative_root_revocation r ON r.grant_id=g.grant_id
           WHERE a.source_uuid=? ORDER BY a.application_id LIMIT 65
          """,(r,n)->{var fields=new ArrayList<String>();
                for(int i=1;i<=19;i++)fields.add(r.getString(i));return fields;},image.toString());
        if(rights.size()>64 || rights.stream().anyMatch(r->!"1".equals(r.get(2))||!anchor.get(1).equals(r.get(3))
                ||!anchor.get(0).equals(r.get(8))||!anchor.get(5).equals(r.get(9))))throw unavailable();
        String k=digest("marketing-direct-source:item:v1\n"+HrHandoffCompletionEvidence.caseKey(s,t.originalStore())+"\n"+image);
        var frame=new StringBuilder();anchor.forEach(x->append(frame,x));rights.forEach(row->row.forEach(x->append(frame,x)));
        return new Source(image,anchor.get(0),anchor.get(1),new Item(k,AuthzCanonicalHash.bodyHash(frame.toString().getBytes(StandardCharsets.UTF_8))),null,1);
    }
    private static void append(StringBuilder s,String x){ if(x==null)s.append("-1:");else s.append(x.length()).append(':').append(x); }
    private static boolean listed(String manifest,Item item){return listed(manifest,item,Family.MARKETING_MATERIAL_RIGHTS);}
    private static boolean listed(String manifest,Item item,Family family){
        var rows=manifest.split("\n",-1);
        for(int i=0;i<rows.length;i++)if(rows[i].matches(family.name()+":[0-9a-f]{64}:(0|[1-9][0-9]?)")){
            int size=Integer.parseInt(rows[i].substring(rows[i].lastIndexOf(':')+1));
            if(size>64 || i+size>=rows.length)return false;
            return Arrays.asList(rows).subList(i+1,i+1+size).contains(item.opaqueRef()+":"+item.versionDigest());
        }
        return false;
    }
    private UserSeal past(Target t,Action kind,MarketingHrCaseLedger.ActorAction stored,String prior){
        var a=ledger.storedAuthority(t,kind).split("\n",-1);
        if(a.length!=7)throw denied();
        try{
            var sig=new UserSeal(kind,t.binding(),stored.request(),stored.actor(),Long.parseLong(a[6]),a[0],a[3],
                    Long.parseLong(a[1]),Long.parseLong(a[2]),a[4],a[5]);
            if(sig.issued()>clock.instant().getEpochSecond() || !stored.digest().equals(digest(kind.name()+"\n"+t.binding()+"\n"+stored.actor()+"\n"+stored.request()+"\n"+prior)))throw denied();
            sig.verify(kind,t,stored.request(),stored.actor(),a[0],prior,auth,Instant.ofEpochSecond(sig.issued()));return sig;
        }catch(IllegalArgumentException invalid){throw denied();}
    }
    private static void outside(){if(TransactionSynchronizationManager.isActualTransactionActive())throw denied();}
    private static String digest(String s){return HrHandoffCompletionEvidence.digest(s);}
    private static boolean hash(String s){return s!=null&&s.matches("[0-9a-f]{64}");}
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
    private static AuthzException unavailable(){return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
