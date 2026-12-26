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
    private MarketingHrSuccessorResponsibility successor;
    private MarketingHrSuccessorMember directSuccessors;
    void bindSuccessor(MarketingHrSuccessorResponsibility s){this.successor=Objects.requireNonNull(s);this.directSuccessors=new MarketingHrSuccessorMember(jdbc);}
    boolean successivePrivateEnabled(){return successor!=null;}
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
            if(directSuccessors!=null&&before!=null&&!before.target().equals(t.binding())&&before.effect()!=null){
                var h=directHistory(t,image);if(h.isEmpty())throw conflict();var prior=h.get(h.size()-1);
                var observed=source(t,image);
                if(!listed(current.manifest(),observed.item(),observed.draftOnly()?Family.MARKETING_MATERIALS:Family.MARKETING_MATERIAL_RIGHTS))throw conflict();
                String p=digest("marketing-direct-source:prepared:v1\n"+t.binding()+"\n"+order.sourceDigest()+"\n"+review.digest()+"\n"
                    +observed.item().opaqueRef()+"\n"+observed.item().versionDigest()+"\n"+act.recipientBroker());
                if(!prepare)return committedDirectMember(order,act,image,localPrepare);
                directSuccessors.prepare(t,directSuccessors.directBase(image.toString()),prior,observed.item().versionDigest(),p,act.recipientBroker());
                directSuccessors.saveDirectFact(t,image.toString(),p,new MarketingHrSuccessorMember.DirectFact(observed.publication(),observed.responsibilityKind(),observed.revision(),observed.hash()));
                order.verify(market,clock);return p;
            }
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
    private void verifyPrevious(MarketingHrSuccessorResponsibility.PrivateHead p){
        var proof=ledger.completedPredecessor(p.ref(),p.version(),p.target());
        var t=proof.target();
        if(t.source().company()!=p.company()||t.originalStore()!=p.store()||t.source().receiver()!=p.holder())throw unavailable();
        var aggregate=new MarketingHrMixedReceipt(jdbc).imageAggregate(p.ref(),p.version(),p.target(),p.image(),p.local());
        if(!Objects.equals(aggregate,proof.effective().get(Domain.MARKETING)))throw unavailable();
        verifyPreviousAuthority(proof,p.holder(),p.broker());
    }
    void verifyPreviousMember(MarketingHrSuccessorMember.Head p){
        var proof=ledger.completedPredecessor(p.ref(),p.version(),p.target());
        var t=proof.target();
        if(t.source().company()!=p.company()||t.originalStore()!=p.store()||t.source().receiver()!=p.holder())throw unavailable();
        var bundle=new MarketingHrBundleReceipt(jdbc);
        var aggregate=proof.effective().get(Domain.MARKETING);
        if(aggregate==null)throw unavailable();
        if(bundle.present(t)){
            if(!aggregate.equals(bundle.aggregate(p.ref(),p.version(),p.target(),MarketingHrBundleReceipt.Kind.valueOf(p.kind()),p.id(),p.local())))throw unavailable();
        }else if("DIRECT_SOURCE".equals(p.kind())){
            if(!aggregate.equals(new MarketingHrMixedReceipt(jdbc).directAggregate(p.ref(),p.version(),p.target(),UUID.fromString(p.id()),p.local())))throw unavailable();
        }else if(!"STORE_DRAFT".equals(p.kind())||!p.local().equals(aggregate)&&!new MarketingHrMixedReceipt(jdbc).matchesDraft(t,p.local(),aggregate))throw unavailable();
        verifyPreviousAuthority(proof,p.holder(),p.broker());
    }
    private void verifyPreviousAuthority(MarketingHrCaseLedger.CompletedPredecessor proof,long holder,long broker){
        var t=proof.target();
        var a=proof.actions().get(Action.RECIPIENT_ACCEPT);var r=proof.actions().get(Action.INDEPENDENT_REVIEW);
        var x=proof.actions().get(Action.ACTIVATE);
        var accept=a.action();var review=r.action();var activation=x.action();
        if(accept.actor()!=holder||review.actor()==holder||review.actor()==t.source().outgoing()
                ||activation.actor()!=review.actor()
                ||!activation.request().equals(UUID.nameUUIDFromBytes(("activate:"+t.binding()+":"+review.request()).getBytes(StandardCharsets.US_ASCII))))throw unavailable();
        var prev=digest(review.digest()+"\n"+String.join("\n",Arrays.stream(Domain.values()).map(proof.prepared()::get).toList()));
        if(past(t,Action.RECIPIENT_ACCEPT,accept,t.manifestDigest(),a.wire()).recipientBroker()!=broker
                ||past(t,Action.INDEPENDENT_REVIEW,review,accept.digest(),r.wire()).recipientBroker()!=broker
                ||past(t,Action.ACTIVATE,activation,prev,x.wire()).recipientBroker()!=broker)throw unavailable();
    }
    List<PrivateSource> inheritedPrivate(Target t){
        if(successor==null)return List.of();
        var out=new ArrayList<PrivateSource>();
        for(var id:successor.candidates(t.source().outgoing())){
            var p=successor.currentPrivate(id);
            if(p==null||p.company()!=t.source().company())throw unavailable();
            verifyPrevious(p);
            if(p.holder()!=t.source().outgoing())continue; // 已经真实交出，不能再充作原人现资产。
            if(p.store()!=t.originalStore())throw unavailable();
            out.add(privateSource(t,id));
        }
        return List.copyOf(out);
    }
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
        return stepPrivateMember(MarketingHrNativeMemberOrder.legacy(order),act,image,localPrepare,checked,sole);
    }
    private String stepPrivateMember(MarketingHrNativeMemberOrder order,UserSeal act,UUID image,
            String localPrepare,Checked checked,boolean sole){
        var t=checked.target();var s=checked.source();
            // 保持与导入同一物理主键锁；只改现经办映射，不复制、改写或转公开原图。
            if(successor!=null){
                var previous=successor.currentPrivate(image);
                var exact=successor.localForCase(t,image);
                if(!checked.prepare()&&exact!=null){
                    if(!digest("marketing-private-import:effective:v1\n"+localPrepare+"\n"+act.request()+"\n"+order.fence()).equals(exact))throw conflict();
                    order.verify(market,clock);return exact;
                }
                var first=privatePreparation(image);
                if(previous!=null&&(first==null||!first.target().equals(t.binding()))&&!previous.ref().equals(s.caseRef())){
                    if(!jdbc.queryForList("SELECT image_uuid FROM marketing_private_image_import WHERE image_uuid=? AND owner_user_id=? FOR UPDATE",
                             String.class,image.toString(),previous.author()).equals(List.of(image.toString())))throw conflict();
                    lockExact(checked);
                    var item=privateSource(t,image);
                    if(sole)requireSolePrivateCut(checked.current().manifest(),order,item.item());
                    String prepared=digest("marketing-private-import:prepared:v1\n"+t.binding()+"\n"+order.sourceDigest()+"\n"+order.approvedDecision()
                         +"\n"+item.item().opaqueRef()+"\n"+item.item().versionDigest()+"\n"+act.recipientBroker());
                    if(checked.prepare()){
                        successor.prepare(t,previous,item.item().versionDigest(),prepared,act.recipientBroker());
                        order.verify(market,clock);return prepared;
                    }
                    if(!prepared.equals(localPrepare)||checked.current().phase()!=MarketingHrCaseLedger.Phase.APPLYING)throw conflict();
                    String effect=digest("marketing-private-import:effective:v1\n"+prepared+"\n"+act.request()+"\n"+order.fence());
                    successor.apply(t,previous,item.item().versionDigest(),prepared,effect,act.recipientBroker());
                    order.verify(market,clock);return effect;
                }
            }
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
        for(var p:cut.publications().open())members.add(new MarketingHrBundleReceipt.Member(MarketingHrBundleReceipt.Kind.V2_PUBLICATION,
                p.id(),p.item().versionDigest()));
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
            else {
                var h=directHistory(t,uuid);var last=h.isEmpty()?null:h.get(h.size()-1);
                nativeRoot.privateSource(t,uuid,true,last==null?t.source().outgoing():last.author(),last==null?null:MarketingHrSuccessorMember.witness(last));
            }
        }
    }
    private void lockWork(Target t,UUID id){
        var nativeRoot=new MarketingHrNativeRootSource(jdbc);
        var root=rootOf(id);
        if(!nativeRoot.hasPublication(UUID.fromString(root))){
            if(!root.equals(id.toString()))throw conflict();
            var h=directHistory(t,id);var last=h.isEmpty()?null:h.get(h.size()-1);
            nativeRoot.privateSource(t,id,true,last==null?t.source().outgoing():last.author(),last==null?null:MarketingHrSuccessorMember.witness(last));return;
        }
        lockRootPublication(root);
        if(!root.equals(id.toString())&&!Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM marketing_root_derivative_publication WHERE image_uuid=?)",Boolean.class,id.toString())))
            {
                var h=directHistory(t,id);var last=h.isEmpty()?null:h.get(h.size()-1);
                new MarketingHrNativeLibraryCoverage(jdbc,t.source().company()).exactPrivateAuthored(t,id,"DERIVATIVE",true,
                    last==null?t.source().outgoing():last.author(),last==null?null:MarketingHrSuccessorMember.witness(last));
            }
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
                    case V2_PUBLICATION -> scope.publications().prepare(order,act,observed.publications().open().stream()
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
                    case V2_PUBLICATION -> scope.publications().effective(order,act,m,entry.prepared());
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
    MarketingHrCaseWorkflow.ActivationFence pagedActivationFence(HrHandoffFinalActivateRpc.Request q,MarketingHrPrivateOnlyScope scope){
        outside();if(q==null||scope==null)throw denied();q.verify(market,clock.instant());
        var t=q.target();var local=q.domains().get(Domain.MARKETING);var command=local.command().request();var permit=local.command().permit();
        if(!t.equals(command.target())||command.domain()!=Domain.MARKETING||!q.approval().equals(command.approval())
                ||!q.originalRequest().equals(command.originalRequest())||!q.command().equals(command.command())
                ||!q.preparedAttempt().equals(command.preparedAttempt())||!q.finalAttempt().equals(command.finalAttempt())
                ||!hash(local.view().preparedReceipt())||!command.partialRef().equals(local.view().partialRef()))throw conflict();
        // 已封真实原件来自本库逐项准备的原存证，而非客户端ID清单；直接素材与权限两族共用实际根锁。
        var frozen=pagedFrozenMembers(t);var direct=frozen.stream().filter(m->m.kind().equals("DIRECT_IMAGE")||m.kind().equals("DIRECT_PRIVATE_RIGHT"))
                .map(m->m.locators().get(0)).distinct().sorted().toList();
        return new MarketingHrCaseWorkflow.ActivationFence(()->{
            lockBundleRoots(t,direct); // 与真实上游授予、撤回的原顺序和锁一致。
            scope.lockPartialScope(t);
        },()->{
            q.verify(market,clock.instant());
            var count=jdbc.queryForList("""
                 SELECT f.item_count FROM hr_final_prepare_scope f JOIN hr_local_partial_scope p
                   ON p.case_ref=f.case_ref AND p.version_no=f.version_no AND p.partial_ref=f.partial_ref
                 WHERE f.case_ref=? AND f.version_no=? AND f.domain_name='MARKETING' AND f.target_digest=?
                   AND f.partial_ref=? AND f.prepared_attempt=? AND f.final_attempt=? AND f.source_digest=? AND f.approved_digest=?
                   AND f.recipient_broker=? AND f.prepared_receipt=? AND p.target_digest=f.target_digest
                   AND p.user_request=? AND p.command_digest=? AND p.status='PAGES_SEALED' AND p.active_slot=1
                 FOR UPDATE
                 """,Long.class,t.source().caseRef().toString(),t.version(),t.binding(),command.partialRef(),q.preparedAttempt().toString(),
                        q.finalAttempt().toString(),permit.source(),q.approval(),permit.recipientBroker(),local.view().preparedReceipt(),
                        q.originalRequest().toString(),q.command());
            if(!count.equals(List.of((long)frozen.size()))||!frozen.equals(pagedFrozenMembers(t)))throw conflict();
            var current=scope.requirePagedActivationScope(t,permit.source());
            var exact=MarketingHrBackgroundSource.local(t,current).members();
            if(!frozen.equals(exact))throw conflict();
            q.verify(market,clock.instant());
        });
    }
    void lockCommittedPageRoots(Target t,HrHandoffLocalSourceIndex.Page page){
        var images=page.members().stream().filter(m->m.kind().equals("DIRECT_IMAGE")||m.kind().equals("DIRECT_PRIVATE_RIGHT"))
                .map(m->m.locators().get(0)).distinct().sorted().toList();
        lockBundleRoots(t,images);
        // 私图与原导入、后补真实管理权共用实际物理锁，再锁中央原案。
        for(var m:page.members())if(m.kind().equals("PRIVATE_IMAGE"))requirePrivatePage(t,UUID.fromString(m.locators().get(0)));
    }
    private String stageFrozenDirect(MarketingHrNativeMemberOrder order,UserSeal act,Source frozen,Checked checked){
        var t=checked.target();var s=t.source();UUID image=frozen.image();lockWork(t,image);lockExact(checked);
        String prepared=digest("marketing-direct-source:prepared:v1\n"+t.binding()+"\n"+order.sourceDigest()+"\n"+checked.review().digest()+"\n"
                +frozen.item().opaqueRef()+"\n"+frozen.item().versionDigest()+"\n"+act.recipientBroker());
        var before=read(image);
        if(directSuccessors!=null&&before!=null&&!before.target().equals(t.binding())&&before.effect()!=null){
            var history=directHistory(t,image);if(history.isEmpty())throw conflict();
            directSuccessors.prepare(t,directSuccessors.directBase(image.toString()),history.get(history.size()-1),frozen.item().versionDigest(),prepared,act.recipientBroker());
            directSuccessors.saveDirectFact(t,image.toString(),prepared,new MarketingHrSuccessorMember.DirectFact(frozen.publication(),frozen.responsibilityKind(),frozen.revision(),frozen.hash()));
        }else{
            if(before!=null&&!before.target().equals(t.binding())&&before.effect()==null&&releaseEarlier(t,image,before))before=null;
            // 原真实提交页没有效时才可立原冻结物理准备。发布许可可能已撤，仍只核原不可变出版事实，不复活许可。
            var exact=new Existing(frozen.publication(),t.binding(),frozen.item().versionDigest(),s.receiver(),act.recipientBroker(),prepared,null,
                    frozen.responsibilityKind(),frozen.revision(),frozen.hash());
            if(before!=null&&!before.equals(exact))throw conflict();
            if(!matchesCommittedPublication(t,image,exact))throw conflict();
            if(before==null&&jdbc.update("""
                INSERT INTO marketing_hr_direct_source_responsibility(image_uuid,publication_id,case_ref,case_version,target_digest,source_version,
                       parent_hash,company_id,original_store,author_user,manager_user,manager_broker,prepared_receipt,source_kind,source_revision)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,image.toString(),frozen.publication(),s.caseRef().toString(),t.version(),t.binding(),frozen.item().versionDigest(),frozen.hash(),
                    s.company(),t.originalStore(),s.outgoing(),s.receiver(),act.recipientBroker(),prepared,frozen.responsibilityKind(),frozen.revision())!=1)throw conflict();
        }
        order.verify(market,clock);return prepared;
    }
    List<HrHandoffCommittedPageJournal.ItemEffect> applyCommittedPage(HrHandoffCommittedPageRpc.Command q,HrHandoffLocalSourceIndex.Page page,
                MarketingHrPrivateOnlyScope scope){
        if(page.family()==Family.MARKETING_MATERIALS||page.family()==Family.MARKETING_MATERIAL_RIGHTS)return applyCommittedAssets(q,page);
        var t=q.target();var act=q.activation();ledger.requireLocalCommitted(q);
        var preparing=MarketingHrNativeMemberOrder.committed(q,true,market,auth,clock);
        var applying=MarketingHrNativeMemberOrder.committed(q,false,market,auth,clock);
        var repo=new MarketingHrPagedReceipt(jdbc);var out=new ArrayList<HrHandoffCommittedPageJournal.ItemEffect>();
        for(var m:page.members()){
            String id=m.locators().get(0);String p,result;Long revision=null;
            var kind=switch(m.kind()){
                case "STORE_SAVE_DRAFT" -> MarketingHrBundleReceipt.Kind.STORE_DRAFT;
                case "TRADE_DRAFT" -> MarketingHrBundleReceipt.Kind.TRADE_DRAFT;
                case "STATION_FOLLOWUP" -> MarketingHrBundleReceipt.Kind.V2_PUBLICATION;
                case "SITE_LOSS_FOLLOWUP" -> MarketingHrBundleReceipt.Kind.SITE_LOSS;
                default -> throw conflict();
            };
            var member=new MarketingHrBundleReceipt.Member(kind,id,m.item().versionDigest());
            if(repo.resource(t,member)!=null)throw conflict();
            switch(kind){
                case STORE_DRAFT -> {
                    if(page.family()!=Family.MARKETING_DRAFTS)throw conflict();
                    var row=only(scope.drafts().observeCommittedPage(t,List.of(id),page.total()));
                    if(!row.item().equals(m.item()))throw conflict();
                    p=scope.drafts().stepMember(preparing,act,row,null,page.total()>1);
                    result=scope.drafts().stepMember(applying,act,row,p,page.total()>1);
                }
                case TRADE_DRAFT -> {
                    if(page.family()!=Family.MARKETING_DRAFTS)throw conflict();
                    var row=only(scope.trade().cutPage(t,List.of(id)));revision=row.revision();
                    if(!row.item().equals(m.item()))throw conflict();
                    p=scope.trade().verifyMember(preparing,act,row,null);
                    result=scope.trade().verifyMember(applying,act,row,p);
                }
                case V2_PUBLICATION -> {
                    if(page.family()!=Family.MARKETING_CONFIRM)throw conflict();
                    // 原已入队/原未结事实不重发。当前合法队列回包不被原提交恢复倒退。
                    p=scope.publications().prepareCommittedMember(preparing,act,member);
                    result=scope.publications().effectiveMember(applying,act,member,p);
                }
                case SITE_LOSS -> {
                    if(page.family()!=Family.MARKETING_RIGHTS_DISPOSITION)throw conflict();
                    var row=scope.site().historical(t,id);
                    if(!row.item().equals(m.item()))throw conflict();
                    p=scope.site().prepareMember(preparing,act,row);
                    result=scope.site().effectiveMember(applying,act,member,p);
                }
                default -> throw conflict();
            }
            var actual=repo.record(t,m.item(),new MarketingHrBundleReceipt.Entry(member,p,result),revision);
            out.add(repo.member(t,m.item(),actual));
        }
        applying.verify(market,clock);return List.copyOf(out);
    }
    private static <T> T only(List<T> rows){if(rows.size()!=1)throw conflict();return rows.get(0);}
    void completeCommittedPage(HrHandoffCommittedPageRpc.Command q,String effect){
        ledger.requireLocalCommitted(q);new MarketingHrPagedReceipt(jdbc).complete(q,effect);
    }
    void requireCommittedComplete(Target t,String effect){
        var proof=ledger.completedPredecessor(t.source().caseRef(),t.version(),t.binding());
        if(!effect.equals(proof.effective().get(Domain.MARKETING)))throw conflict();
        var broker=jdbc.queryForList("SELECT recipient_broker FROM hr_committed_scope WHERE case_ref=? AND version_no=? AND target_digest=? AND effect_receipt=?",
                Long.class,t.source().caseRef().toString(),t.version(),t.binding(),effect);
        if(broker.size()!=1)throw conflict();verifyPreviousAuthority(proof,t.source().receiver(),broker.get(0));
    }
    List<HrHandoffCommittedPageJournal.ItemEffect> applyCommittedAssets(HrHandoffCommittedPageRpc.Command q,HrHandoffLocalSourceIndex.Page page){
        var t=q.target();var act=q.activation();
        var original=ledger.requireLocalCommitted(q);
        var preparing=MarketingHrNativeMemberOrder.committed(q,true,market,auth,clock);
        var applying=MarketingHrNativeMemberOrder.committed(q,false,market,auth,clock);
        var stage=new Checked(original.version(),original.review(),t.source(),t,true);
        var effective=new Checked(original.version(),original.review(),t.source(),t,false);
        var repo=new MarketingHrPagedReceipt(jdbc);var out=new ArrayList<HrHandoffCommittedPageJournal.ItemEffect>();
        for(var m:page.members()){
            var id=UUID.fromString(m.locators().get(0));
            MarketingHrBundleReceipt.Member member;MarketingHrPagedReceipt.Resource actual;
            if("PRIVATE_IMAGE".equals(m.kind())){
                if(!requirePrivatePage(t,id).item().equals(m.item()))throw conflict();
                member=new MarketingHrBundleReceipt.Member(MarketingHrBundleReceipt.Kind.PRIVATE_PNG,id.toString(),m.item().versionDigest());
                if(repo.resource(t,member)!=null)throw conflict();
                String p=stepPrivateMember(preparing,act,id,null,stage,false);
                String result=stepPrivateMember(applying,act,id,p,effective,false);
                actual=repo.record(t,m.item(),new MarketingHrBundleReceipt.Entry(member,p,result),null);
            }else if("DIRECT_IMAGE".equals(m.kind())||"DIRECT_PRIVATE_RIGHT".equals(m.kind())){
                var frozen=MarketingHrBackgroundSource.frozenDirect(m);
                if(!frozen.image().equals(id)||"DIRECT_PRIVATE_RIGHT".equals(m.kind())&&!m.item().equals(frozen.item()))throw conflict();
                member=new MarketingHrBundleReceipt.Member(MarketingHrBundleReceipt.Kind.DIRECT_SOURCE,id.toString(),frozen.item().versionDigest());
                actual=repo.resource(t,member);
                if(actual==null){
                    if(!"DIRECT_IMAGE".equals(m.kind()))throw conflict(); // 素材原成员先处分，原权利成员后核同一效果。
                    String p=stageFrozenDirect(preparing,act,frozen,stage);
                    String result=committedDirectNativeMember(applying,act,id,p);
                    actual=repo.record(t,m.item(),new MarketingHrBundleReceipt.Entry(member,p,result),null);
                }else if(!"DIRECT_PRIVATE_RIGHT".equals(m.kind())||frozen.draftOnly())throw conflict();
            }else throw conflict();
            out.add(repo.member(t,m.item(),actual));
        }
        applying.verify(market,clock);return List.copyOf(out);
    }
    private List<HrHandoffLocalSourceIndex.Member> pagedFrozenMembers(Target t){
        var json=new com.fasterxml.jackson.databind.ObjectMapper()
                .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        return HrHandoffJdbcPages.query(jdbc,"""
             SELECT member_evidence FROM hr_local_partial_member WHERE case_ref=? AND version_no=?
              ORDER BY family_no,item_ref /* HR_PAGE */
             """,(r,n)->{
                try{return json.readValue(r.getString(1),HrHandoffLocalSourceIndex.Member.class);}
                catch(com.fasterxml.jackson.core.JsonProcessingException invalid){throw conflict();}
             },t.source().caseRef().toString(),t.version());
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
                var id=UUID.fromString(entry.member().id());var r=read(id);
                if(r!=null&&r.effect()!=null&&!r.target().equals(t.binding())&&directSuccessors!=null){
                    var h=directHistory(t,id);if(h.isEmpty())throw conflict();
                    var p=directSuccessors.preparedDirect(t,id.toString(),entry.prepared());var observed=source(t,id);
                    if(!p.equals(new MarketingHrSuccessorMember.DirectFact(observed.publication(),observed.responsibilityKind(),observed.revision(),observed.hash()))
                         ||!observed.item().versionDigest().equals(entry.member().version()))throw conflict();
                    var check=jdbc.queryForList("""
                       SELECT member_prepare FROM marketing_hr_successor_transition WHERE resource_kind='DIRECT_SOURCE' AND resource_id=?
                         AND case_ref=? AND case_version=? AND target_digest=? AND source_version=? AND receiver_user=? AND receiver_broker=? AND member_effect IS NULL
                         """,String.class,id.toString(),t.source().caseRef().toString(),t.version(),t.binding(),entry.member().version(),t.source().receiver(),broker);
                    if(!check.equals(List.of(entry.prepared())))throw conflict();
                }else if(r==null||r.effect()!=null||!r.target().equals(t.binding())||!r.prepared().equals(entry.prepared())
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
        return committedDirectNativeMember(MarketingHrNativeMemberOrder.legacy(o),act,image,prep);
    }
    private String committedDirectNativeMember(MarketingHrNativeMemberOrder o,UserSeal act,UUID image,String prep){
        var t=o.target();lockWork(t,image);var item=read(image);
        if(directSuccessors!=null&&item!=null&&item.effect()!=null&&!item.target().equals(t.binding())){
            var prior=directHistory(t,image);if(prior.isEmpty())throw conflict();var last=prior.get(prior.size()-1);
            var local=directSuccessors.localForCase("DIRECT_SOURCE",image.toString(),t);
            String result=digest("marketing-direct-source:effect:v1\n"+prep+"\n"+act.request()+"\n"+o.fence());
            if(local!=null){if(!result.equals(local))throw conflict();return local;}
            var frozen=directSuccessors.preparedDirect(t,image.toString(),prep);
            var sourceVersion=jdbc.queryForList("""
               SELECT source_version FROM marketing_hr_successor_transition WHERE resource_kind='DIRECT_SOURCE' AND resource_id=?
                 AND case_ref=? AND case_version=? AND target_digest=? AND receiver_user=? AND receiver_broker=? AND member_prepare=? AND member_effect IS NULL
               """,String.class,image.toString(),t.source().caseRef().toString(),t.version(),t.binding(),t.source().receiver(),act.recipientBroker(),prep);
            if(sourceVersion.size()!=1)throw conflict();
            boolean valid;
            if(frozen.kind().endsWith("_DRAFT")){
                var now=new MarketingHrNativeLibraryCoverage(jdbc,t.source().company()).exactPrivateAuthored(t,image,
                    frozen.kind().replace("_DRAFT",""),true,last.author(),MarketingHrSuccessorMember.witness(last)).nativeEntry().head();
                valid=now.version()==frozen.revision()&&now.hash().equals(frozen.hash())&&frozen.publication()==null;
            }else if("ORIGINAL".equals(frozen.kind())){
                valid=jdbc.queryForList("SELECT image_uuid FROM marketing_draft_image_publication WHERE image_uuid=? AND owner_user_id=? AND image_revision=? AND image_hash=?",
                    String.class,image.toString(),last.author(),frozen.revision(),frozen.hash()).equals(List.of(frozen.publication()));
            }else valid="DERIVATIVE".equals(frozen.kind())&&frozen.revision()==1&&jdbc.queryForList(
                "SELECT publication_id FROM marketing_root_derivative_publication WHERE image_uuid=? AND content_hash=?",String.class,image.toString(),frozen.hash()).equals(List.of(frozen.publication()));
            if(!valid)throw conflict();
            directSuccessors.apply(t,directSuccessors.directBase(image.toString()),last,sourceVersion.get(0),prep,result,act.recipientBroker());
            return result;
        }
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
        var exact=com.bkanent.common.authz.HrHandoffJdbcPages.list(jdbc,"SELECT image_uuid FROM marketing_root_derivative_draft WHERE creator_id=? ORDER BY image_uuid /* HR_PAGE */",
                String.class,t.source().outgoing());
        var rows=new ArrayList<>(new MarketingHrNativeRootSource(jdbc).bounded(t));
        for(var raw:exact){
            UUID id=UUID.fromString(raw);
            if(!id.toString().equals(raw))throw unavailable();
            rows.add(directDerivative(t,id));
        }
        if(directSuccessors!=null)for(var raw:directSuccessors.candidates("DIRECT_SOURCE",t.source().outgoing(),
                "SELECT image_uuid AS member FROM marketing_hr_direct_source_responsibility WHERE manager_user=?")){
            var base=directSuccessors.directBase(raw);if(base==null)throw unavailable();var head=directSuccessors.current(base);
            verifyPreviousMember(head);
            if(head.holder()!=t.source().outgoing())continue;
            if(head.company()!=t.source().company()||head.store()!=t.originalStore())throw unavailable();
            var id=UUID.fromString(raw);var kind=jdbc.queryForList("SELECT kind FROM marketing_hr_image_origin WHERE image_uuid=?",String.class,raw);
            if(kind.equals(List.of("ORIGINAL")))rows.add(new Direct(source(t,id),null));
            else if(kind.equals(List.of("DERIVATIVE")))rows.add(directDerivative(t,id));else throw unavailable();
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

    // 本页实际原私图：现行原作者/接手链与原图库物理行须分别吻合，不读图字节或把旧授权当作当前许可。
    PrivateSource requirePrivatePage(Target t,UUID image){
        var actual=requirePrivateSourceInSnapshot(t,image);
        var prior=successor==null?null:successor.currentPrivate(image);
        long author=t.source().outgoing();String witness=null;
        if(prior!=null&&!prior.ref().equals(t.source().caseRef())){
            verifyPrevious(prior);author=prior.author();
            witness="CURRENT:"+prior.ref()+":"+prior.version()+":"+prior.target()+":"+prior.local()+":"+prior.sourceVersion()+":"+prior.generation();
        }
        var library=new MarketingHrNativeLibraryCoverage(jdbc,t.source().company()).exactPrivateAuthored(t,image,"EXTERNAL_UPLOAD",true,author,witness);
        if(!actual.item().equals(library.item()))throw unavailable();
        return actual;
    }
    Direct requireDirectPage(Target t,UUID image){
        if(!TransactionSynchronizationManager.isActualTransactionActive()
                ||!Integer.valueOf(java.sql.Connection.TRANSACTION_SERIALIZABLE).equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel()))throw denied();
        lockWork(t,image);
        var actual=source(t,image);
        return actual.original()?new Direct(actual,null):directDerivative(t,image);
    }
    Item directAssetPage(Target t,Direct actual){
        var h=directHistory(t,actual.source().image());var p=h.isEmpty()?null:h.get(h.size()-1);
        return new MarketingHrNativeLibraryCoverage(jdbc,t.source().company()).exactInheritedAsset(t,actual.source().image(),
                p==null?t.source().outgoing():p.author(),p==null?null:MarketingHrSuccessorMember.witness(p));
    }

    PrivateSource requirePrivateSourceInSnapshot(Target t,UUID image){
        if(!TransactionSynchronizationManager.isActualTransactionActive()
                ||(!Objects.equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel(),java.sql.Connection.TRANSACTION_SERIALIZABLE)
                    &&!HrHandoffReadSnapshot.isActiveReadOnly(jdbc)))throw denied();
        return privateSource(t,image);
    }
    private PrivateSource privateSource(Target t,UUID image){
        var prev=successor==null?null:successor.currentPrivate(image);
        boolean inherited=prev!=null&&!prev.ref().equals(t.source().caseRef());
        long author=t.source().outgoing();
        if(inherited){
            if(prev.company()!=t.source().company()||prev.store()!=t.originalStore()||prev.holder()!=t.source().outgoing())throw unavailable();
            verifyPrevious(prev);author=prev.author();
        }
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
              author,t.source().company(),t.originalStore());
        if(rows.size()!=1 || rows.get(0).subList(0,4).stream().anyMatch(v->!hash(v)) || !rows.get(0).get(4).matches("[1-9][0-9]{0,18}"))throw unavailable();
        var p=rows.get(0);
        // 与原生三类图库采集使用同一私图别名及提交值；不把内部 UUID 或图字节写进归档。
        var k=digest("marketing-hr-asset-item:v1\n"+HrHandoffCompletionEvidence.caseKey(t.source(),t.originalStore())+"\nEXTERNAL_UPLOAD:"+image);
        String witness="marketing-hr-asset-version:v1\n"+k+"\n1\n"+p.get(0)
                +"\n-\nOWNER\n-\n-\n"+p.get(0)+"\n"+p.get(1)+"\n"+p.get(2)+"\n"+p.get(3);
        if(inherited){
            if(!prev.hash().equals(p.get(0)))throw unavailable();
            witness+="\nCURRENT:"+prev.ref()+":"+prev.version()+":"+prev.target()+":"+prev.local()+":"+prev.sourceVersion()+":"+prev.generation();
        }
        return new PrivateSource(image,p.get(0),new Item(k,digest(witness)));
    }

    private void requireSolePrivateCut(String manifest,MarketingHrNativeMemberOrder order,Item item){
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
    private List<MarketingHrSuccessorMember.Head> directHistory(Target t,UUID id){
        if(directSuccessors==null)return List.of();
        var base=directSuccessors.directBase(id.toString());if(base==null||base.ref().equals(t.source().caseRef()))return List.of();
        var chain=directSuccessors.history(base);
        var prior=directSuccessors.localForCase("DIRECT_SOURCE",id.toString(),t)==null?chain.get(chain.size()-1):directSuccessors.previousOf(base,t);
        if(prior.holder()!=t.source().outgoing()||prior.store()!=t.originalStore()||prior.company()!=t.source().company())throw unavailable();
        var out=new ArrayList<MarketingHrSuccessorMember.Head>();
        for(var h:chain){verifyPreviousMember(h);out.add(h);if(h.equals(prior))return List.copyOf(out);}
        throw unavailable();
    }
    List<Item> inheritedDirectAssets(Target t,List<Direct> directs){
        var out=new ArrayList<Item>();
        if(directSuccessors!=null)for(var d:directs){
            var h=directHistory(t,d.source().image());if(!h.isEmpty()){
                var p=h.get(h.size()-1);
                out.add(new MarketingHrNativeLibraryCoverage(jdbc,t.source().company()).exactInheritedAsset(t,d.source().image(),
                    p.author(),MarketingHrSuccessorMember.witness(p)));
            }
        }
        return List.copyOf(out);
    }
    private Source source(Target t,UUID image){
        if(t==null||image==null)throw denied();
        var history=directHistory(t,image);
        var prior=history.isEmpty()?null:history.get(history.size()-1);
        long author=prior==null?t.source().outgoing():prior.author();
        String witness=prior==null?null:MarketingHrSuccessorMember.witness(prior);
        var origin=jdbc.queryForList("SELECT kind FROM marketing_hr_image_origin WHERE image_uuid=?",String.class,image.toString());
        if(origin.equals(List.of("ORIGINAL"))){
            var nativeRoot=new MarketingHrNativeRootSource(jdbc);
            return nativeRoot.hasPublication(image)?nativeRoot.cut(t,image,author,history):nativeRoot.privateSource(t,image,false,author,witness);
        }
        if(!origin.equals(List.of("DERIVATIVE")))throw unavailable();
        if(Boolean.FALSE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM marketing_root_derivative_publication WHERE image_uuid=?)",
                Boolean.class,image.toString()))){
            var info=new MarketingHrNativeLibraryCoverage(jdbc,t.source().company()).exactPrivateAuthored(t,image,"DERIVATIVE",false,author,witness);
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
                    r.getString(7),r.getString(8),r.getString(9)),image.toString(),s.company(),t.originalStore(),author);
        if(nativeRows.size()!=1)throw unavailable();
        var anchor=nativeRows.get(0);
        // 追溯原申请、原决定和授权/撤回；不从旧请求方门店倒推素材原属。
        var rights=com.bkanent.common.authz.HrHandoffJdbcPages.query(jdbc,"""
          SELECT a.application_id,a.requester_id,a.source_revision,a.source_hash,a.requested_use,a.prior_decision_id,a.request_id,a.requested_at,
                 b.source_publication_id,b.parent_grant_id,d.decision_id,d.decided_by,d.outcome,d.rejection_reason,d.decided_at,
                 g.grant_id,r.revocation_id,r.revoked_by,r.revoked_at
            FROM marketing_derivative_application a
            LEFT JOIN marketing_derivative_parent_binding b ON b.application_id=a.application_id
            LEFT JOIN marketing_derivative_decision d ON d.application_id=a.application_id
            LEFT JOIN marketing_derivative_root_grant g ON g.decision_id=d.decision_id
            LEFT JOIN marketing_derivative_root_revocation r ON r.grant_id=g.grant_id
           WHERE a.source_uuid=? ORDER BY a.application_id /* HR_PAGE */
          """,(r,n)->{var fields=new ArrayList<String>();
                for(int i=1;i<=19;i++)fields.add(r.getString(i));return fields;},image.toString());
        if(rights.size()>64 || rights.stream().anyMatch(r->!"1".equals(r.get(2))||!anchor.get(1).equals(r.get(3))
                ||!anchor.get(0).equals(r.get(8))||!anchor.get(5).equals(r.get(9))))throw unavailable();
        String k=digest("marketing-direct-source:item:v1\n"+HrHandoffCompletionEvidence.caseKey(s,t.originalStore())+"\n"+image);
        var frame=new StringBuilder();anchor.forEach(x->append(frame,x));
        for(var row:rights){
            if(row.get(10)!=null&&!Long.toString(author).equals(row.get(11))&&(history.isEmpty()||history.stream().noneMatch(h->
                 directSuccessors.decision(h,anchor.get(0),row.get(10),Long.parseLong(row.get(11))))))throw unavailable();
            row.forEach(x->append(frame,x));
        }
        if(witness!=null)append(frame,witness);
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
        return past(t,kind,stored,prior,ledger.storedAuthority(t,kind));
    }
    private UserSeal past(Target t,Action kind,MarketingHrCaseLedger.ActorAction stored,String prior,String authority){
        var a=authority.split("\n",-1);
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
