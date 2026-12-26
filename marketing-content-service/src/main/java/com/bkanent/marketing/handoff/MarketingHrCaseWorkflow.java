package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.authz.HrHandoffCustomerOriginRpc.CaseSource;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** HR 请求和业务动作分层；没有可信全量、真实业务端或专项实时资格时不签发、也不切经办。 */
final class MarketingHrCaseWorkflow {
    static final String SWITCH="handoff.hr-rehearsal.case-workflow-enabled";
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(MarketingHrCaseWorkflow.class);
    // 默认关闭；只在隔离验收记录阶段、错误分类和代码位置，不记录业务内容、人员、签名或请求。
    @org.springframework.beans.factory.annotation.Value("${handoff.hr-rehearsal.case-source-diagnostic:false}")
    private boolean sourceDiagnostic;
    private final MarketingHrCaseLedger ledger;
    private final MarketingHrCustomerOriginLookup customer;
    private final Bindings wired;
    private final Clock clock;
    private MarketingHrPagedCaseExecution paged;
    void bindPagedExecution(MarketingHrPagedCaseExecution execution){if(paged!=null)throw conflict();paged=execution;}
    boolean pagedExecution(){return paged!=null;}
    private final boolean showStoreSaveStation;
    private final boolean storeContinuation;
    private final boolean tradeContinuation;
    @org.springframework.beans.factory.annotation.Value("${handoff.hr-rehearsal.marketing-site-loss-enabled:false}")
    private boolean siteLossStation;
    MarketingHrCaseWorkflow(MarketingHrCaseLedger ledger,MarketingHrCustomerOriginLookup customer,Bindings bindings,Clock clock) {
        this(ledger,customer,bindings,clock,false);
    }
    MarketingHrCaseWorkflow(MarketingHrCaseLedger ledger,MarketingHrCustomerOriginLookup customer,Bindings bindings,Clock clock,boolean showStoreSaveStation){
        this(ledger,customer,bindings,clock,showStoreSaveStation,false);
    }
    MarketingHrCaseWorkflow(MarketingHrCaseLedger ledger,MarketingHrCustomerOriginLookup customer,Bindings bindings,Clock clock,
                            boolean showStoreSaveStation,boolean storeContinuation){
        this(ledger,customer,bindings,clock,showStoreSaveStation,storeContinuation,false);
    }
    MarketingHrCaseWorkflow(MarketingHrCaseLedger ledger,MarketingHrCustomerOriginLookup customer,Bindings bindings,Clock clock,
                            boolean showStoreSaveStation,boolean storeContinuation,boolean tradeContinuation){
        this.ledger=ledger;this.customer=customer;this.wired=bindings;this.clock=Objects.requireNonNull(clock);
        this.showStoreSaveStation=showStoreSaveStation;this.storeContinuation=storeContinuation;this.tradeContinuation=tradeContinuation;
    }
    record Inspection(String state,List<Domain> blockedDomains,boolean customerObserved) { }
    Inspection inspect(UUID ref) {
        outside(); ledger.exact(ref);
        boolean observed=false;
        try { observed=customer.observeAssets(ref).status()==HrHandoffCustomerOriginRpc.AssetStatus.OBSERVED_PROFILE_AND_OPEN_INQUIRY; }
        catch (AuthzException missing) { if (missing.code()!=AuthzErrorCode.AUTHORIZATION_UNAVAILABLE) throw missing; }
        // 观察成功只能说明该域切片可读，不能宣称完整或触发签收。
        return new Inspection("PENDING_SOURCE_VERIFICATION",List.of(Domain.values()),observed);
    }
    MarketingHrCaseLedger.Version archive(UUID ref) {
        outside(); var b=ready(); var source=ledger.exact(ref);
        // 仅独立目录历史或权威业务原属；Customer 空档时不向 HR、当前店或自然日归属索取原店。
        long store=b.auth().originalStore(source);
        if (store<=0) throw unavailable();
        var first=sealed(source,store,b); var latest=sealed(source,store,b);
        if (!first.equals(latest) || !source.equals(ledger.exact(ref))) throw conflict();
        return ledger.archive(source,store,latest);
    }
    /** 同一首版/过期清单重盘点，仅消费两次完整独立实际域证；不接受候选根自报，不改变审批。 */
    MarketingHrCaseLedger.Version archivePagedCandidate(UUID ref,long expectedVersion,
            HrHandoffManifestAccumulator.InitialCandidate first,HrHandoffManifestAccumulator.InitialCandidate latest){
        outside();var b=ready();
        if(first==null||latest==null||!first.independentlySame(latest)||expectedVersion<0)throw conflict();
        var source=ledger.exact(ref);var head=ledger.automaticHead(ref);
        if(expectedVersion==0?head!=null:head==null||head.target().version()!=expectedVersion||head.phase()!=MarketingHrCaseLedger.Phase.STALE)
            throw conflict();
        long store=head==null?b.auth().originalStore(source):head.target().originalStore();
        var pins=new EnumMap<Domain,Pin>(Domain.class);
        for(var domain:Domain.values())pins.put(domain,b.domains().get(domain).pin());
        if(store<=0||!first.matchesPins(pins)||!latest.matchesPins(pins)
                ||!source.equals(latest.target().source())||store!=latest.target().originalStore()
                ||Math.incrementExact(expectedVersion)!=latest.target().version()
                ||!source.equals(ledger.exact(ref)))throw conflict();
        // 仍由现有原账本锁住真实前一版本，候选绝无执行资格。
        var result=ledger.archiveAutomatically(source,store,new MarketingHrCaseLedger.Cut(latest.manifest(),latest.sources()),expectedVersion);
        if(!result.target().equals(latest.target())||result.phase()!=MarketingHrCaseLedger.Phase.FROZEN)throw conflict();
        return result;
    }
    boolean authoritativeRuntime() { return wired!=null; }
    void maintain(UUID ref) {
        outside();var b=ready();
        var head=ledger.automaticHead(ref);
        if(paged!=null&&head!=null&&(head.phase()==MarketingHrCaseLedger.Phase.ACCEPTED
                ||head.phase()==MarketingHrCaseLedger.Phase.APPROVED||head.phase()==MarketingHrCaseLedger.Phase.APPLYING)
                &&paged.advance(head.target(),head.phase(),()->storedSeal(head.target(),Action.INDEPENDENT_REVIEW)))return;
        if(head!=null && head.phase()==MarketingHrCaseLedger.Phase.APPLYING) {
            resumeCommitted(head.target()); // 继续已经签过的本版本，只认各域原回执。
            return;
        }
        if(head!=null && head.phase()!=MarketingHrCaseLedger.Phase.STALE) return;
        var source=ledger.exact(ref);
        // 同案旧店已由首份归档锁定。新版只重新核此店的权威范围，不因人去别店有新工作而换原店。
        long store;
        try {
            store=head==null?b.auth().originalStore(source):head.target().originalStore();
            if(store<=0)throw unavailable();
        } catch(RuntimeException blocked){sourceResult("ANCHOR",blocked);throw blocked;}
        sourceResult("ANCHOR",null);
        var a=sealed(source,store,b,sourceDiagnostic);var latest=sealed(source,store,b,sourceDiagnostic);
        if(!a.equals(latest) || !source.equals(ledger.exact(ref))) {var blocked=conflict();sourceResult("STABILITY",blocked);throw blocked;}
        sourceResult("STABILITY",null);
        // 只有同案全量两次稳定且本地旧阶段仍可替换才自动出版本，不覆盖并发人工拒绝或提交。
        ledger.archiveAutomatically(source,store,latest,head==null?0:head.target().version());
    }
    record ManifestItem(Family family,String itemRef,String versionDigest) { }
    record StationResource(String itemRef,String kind,String href,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            Map<String,Object> input) {
        StationResource(String itemRef,String kind,String href){this(itemRef,kind,href,null);}
    }
    record ManifestView(UUID caseRef,long archiveVersion,String listDigest,String state,boolean confirmable,
                        List<ManifestItem> items,List<Family> coveredFamilies,List<StationResource> stationResources) { }
    record StatusView(UUID caseRef,long version,String state,boolean accepted,boolean approved,boolean activated,
                      long preparedPages,long finalPages,long committedPages,int preparedDomains,int effectiveDomains,
                      String failureStage,String failureReason,String withdrawnPermission){}
    StatusView status(UUID ref,long version){
        outside();var b=ready();var original=AuthzRequestScope.requireOriginalIngress();var incoming=AuthzRequestScope.requireCurrent();
        var rb=original.binding();long actor=AuthzRequestScope.actorId();
        var path="/marketing/handoff/cases/"+ref+"/versions/"+version+"/status";
        if(ref==null||version<1||!"gateway".equals(rb.callerService())||!"marketing-content-service".equals(rb.audience())
                ||!"GET".equals(rb.method())||!path.equals(rb.originalPath())||!path.equals(rb.targetPath())
                ||!rb.query().equals(List.of(new RequestBinding.QueryParameter("handoff","hr")))||rb.runId()!=null||rb.sessionId()!=null
                ||incoming.context().runId()!=null||incoming.context().sessionId()!=null
                ||!HrRolePolicyEvidence.permitsVerified(incoming)||!HrHandoffCompletionEvidence.digest("").equals(rb.bodyHash()))throw denied();
        var source=ledger.exact(ref);
        if(!Long.valueOf(source.company()).equals(AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY))||actor==source.outgoing())throw denied();
        boolean recipient=actor==source.receiver();
        AuthzRequestScope.requireOperation(recipient?"marketing.draft.write.own":MarketingHandoffOperations.FINALIZE);
        var basis=ledger.statusBasis(ref,version,actor,b.authPin());var t=basis.target();
        if(!source.equals(t.source()))throw denied();
        if(recipient){
            AuthzRequestScope.requireOperation("marketing.draft.write.own");
            if(!Long.valueOf(t.originalStore()).equals(incoming.context().orgStoreId())||AuthzRequestScope.requireBrokerIdentity()!=basis.recipientBroker())throw denied();
        }else{
            if(basis.reviewer()==null||basis.reviewer()!=actor||actor==t.source().outgoing())throw denied();
            AuthzRequestScope.requireOperation(MarketingHandoffOperations.FINALIZE);
        }
        var action=recipient?Action.RECIPIENT_STATUS_READ:Action.REVIEW_STATUS_READ;
        var request=HrHandoffAuthorityRpc.manifestReadKey(rb,original.credentialDigest());
        var ingress=new Ingress(incoming,original,actor,request,HrHandoffCompletionEvidence.digest(AuthzCanonicalHash.requestBindingHash(rb)+"\n"+original.credentialDigest()));
        var permit=b.auth().authorize(action,t,ingress,request,t.manifestDigest());
        if(permit==null)throw unavailable();
        permit.verify(action,t,request,actor,ingress.bindingDigest(),t.manifestDigest(),b.authPin(),clock.instant());
        if(recipient&&permit.recipientBroker()!=basis.recipientBroker())throw denied();
        if(!basis.equals(ledger.statusBasis(ref,version,actor,b.authPin())))throw conflict();
        return new StatusView(ref,version,basis.phase().name(),true,basis.approved(),basis.activated(),basis.preparedPages(),basis.finalPages(),
                basis.committedPages(),basis.preparedDomains(),basis.effectiveDomains(),basis.failureStage(),basis.failureReason(),basis.withdrawnPermission());
    }

    ManifestView preview(UUID ref,long version) {
        outside();var b=ready();var original=AuthzRequestScope.requireOriginalIngress();var incoming=AuthzRequestScope.requireCurrent();
        long actor=AuthzRequestScope.actorId();var rb=original.binding();
        var path="/marketing/handoff/cases/"+ref+"/versions/"+version+"/participant-list";
        var standardQuery=List.of(new RequestBinding.QueryParameter("handoff","hr"));
        boolean privateStation=rb.query().equals(List.of(new RequestBinding.QueryParameter("handoff","hr"),new RequestBinding.QueryParameter("view","work")));
        if(ref==null||version<0||!"gateway".equals(rb.callerService())||!"marketing-content-service".equals(rb.audience())
                ||!"GET".equals(rb.method())||!path.equals(rb.originalPath())||!path.equals(rb.targetPath())||rb.runId()!=null
                ||rb.sessionId()!=null||incoming.context().runId()!=null||incoming.context().sessionId()!=null
                ||!com.bkanent.common.authz.HrRolePolicyEvidence.permitsVerified(incoming)||!(privateStation||rb.query().equals(standardQuery))
                ||!HrHandoffCompletionEvidence.digest("").equals(rb.bodyHash()))throw denied();
        var exact=ledger.exact(ref);
        if(!Long.valueOf(exact.company()).equals(AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY)))throw denied();
        boolean recipient=actor==exact.receiver();
        if(!recipient){
            if(actor==exact.outgoing())throw denied();
            AuthzRequestScope.requireOperation(MarketingHandoffOperations.FINALIZE);
        }
        var at=ledger.automaticHead(ref);
        if(at==null||version!=0&&at.target().version()!=version)throw denied();
        var t=at.target();
        boolean station=(showStoreSaveStation||tradeContinuation||siteLossStation)&&version>0&&recipient&&at.phase()==MarketingHrCaseLedger.Phase.COMPLETE;
        if(privateStation&&!station)throw denied();
        if(!station&&at.phase()!=MarketingHrCaseLedger.Phase.FROZEN&&at.phase()!=MarketingHrCaseLedger.Phase.ACCEPTED
                &&at.phase()!=MarketingHrCaseLedger.Phase.APPROVED)throw denied();
        if(recipient&&(!Long.valueOf(t.originalStore()).equals(incoming.context().orgStoreId())
                ||incoming.context().businessIdentities().get("BROKER")==null))throw denied();
        var action=recipient?Action.RECIPIENT_MANIFEST_READ:Action.REVIEW_MANIFEST_READ;
        var request=HrHandoffAuthorityRpc.manifestReadKey(rb,original.credentialDigest());
        var ingress=new Ingress(incoming,original,actor,request,HrHandoffCompletionEvidence.digest(AuthzCanonicalHash.requestBindingHash(rb)+"\n"+original.credentialDigest()));
        // 真 Auth 只为本 GET 核当前本人/独审及四域现版本；不调用 user()，不记签收、审核或回执。
        if(station){
            // 只在原有同案站内入口读负责指针；不读取私人会话、旧命令内容或原稿原文。
            AuthzRequestScope.requireOperation("marketing.draft.write.own");
            var broker=AuthzRequestScope.requireBrokerIdentity();
            if(!privateStation&&!ledger.storeSaveStationVisible(t,actor,broker)&&(!tradeContinuation||!ledger.tradeStationVisible(t,actor,broker)))throw denied();
            if(requireCommittedAuthority(t).recipientBroker()!=broker)throw denied();
            AuthzRequestScope.requireOperation("marketing.draft.write.own");
        }else{
            var shortRead=b.auth().authorize(action,t,ingress,request,t.manifestDigest());
            if(shortRead==null)throw unavailable();
            shortRead.verify(action,t,request,actor,ingress.bindingDigest(),t.manifestDigest(),b.authPin(),clock.instant());
        }
        var after=ledger.current(t);
        if(!at.equals(after))throw conflict();
        var items=new ArrayList<ManifestItem>();var families=new ArrayList<Family>();
        for(var family:HrHandoffAuthorityRpc.parseManifest(t,at.manifest())){
            families.add(family.family());
            for(var item:family.items())items.add(new ManifestItem(family.family(),item.opaqueRef(),item.versionDigest()));
        }
        var resources=new ArrayList<StationResource>();
        if(privateStation){
            var broker=AuthzRequestScope.requireBrokerIdentity();
            resources.addAll(ledger.privateStationResources(t,actor,broker,items));
            if(storeContinuation)resources.addAll(ledger.storeContinuationLinks(t,actor,broker,items));
            if(tradeContinuation)resources.addAll(ledger.tradeContinuationLinks(t,actor,broker,items));
            if(siteLossStation)resources.addAll(ledger.siteLossLinks(t,actor,broker,items));
            resources.addAll(ledger.publicationFollowUps(t,actor,broker,items));
            // 显示入口单独核当前权限，引用不携带许可，实际私图 GET 仍重新核完整交接及该图准确版本。
            AuthzRequestScope.requireOperation("marketing.draft.write.own");
            if(resources.isEmpty()&&!ledger.storeSaveStationVisible(t,actor,AuthzRequestScope.requireBrokerIdentity()))throw denied();
        }
        return new ManifestView(ref,t.version(),t.manifestDigest(),at.phase().name(),recipient&&at.phase()==MarketingHrCaseLedger.Phase.FROZEN,
                List.copyOf(items),List.copyOf(families),List.copyOf(resources));
    }
    MarketingHrCaseLedger.ActorAction accept(Target t,UUID request) {
        outside(); var b=ready(); var ingress=command(t,request,"accept",false);
        if (ingress.actor()!=t.source().receiver()) throw denied();
        if (ledger.action(t,Action.RECIPIENT_ACCEPT)==null) liveCut(t,b);
        return user(b,Action.RECIPIENT_ACCEPT,t,ingress,request,t.manifestDigest());
    }
    /** 现行原独审入口的后台用法：受理不是通过，不触发原同步全量准备。 */
    MarketingHrCaseLedger.PendingReview beginBackgroundReview(Target t,UUID request,MarketingHrReviewIntentClient intent){
        outside();var b=ready();var ingress=command(t,request,"approve",true);
        if(intent==null||ledger.current(t).phase()!=MarketingHrCaseLedger.Phase.ACCEPTED)throw conflict();
        var accepted=verifiedPast(t,Action.RECIPIENT_ACCEPT,t.manifestDigest(),b);
        if(accepted.actor()!=t.source().receiver())throw conflict();
        return intent.receive(t,ingress,accepted,storedSeal(t,Action.RECIPIENT_ACCEPT));
    }
    MarketingHrCaseLedger.Version review(Target t,UUID request,boolean approve) {
        outside(); var b=ready(); var ingress=command(t,request,approve?"approve":"reject",true);
        var accept=ledger.action(t,Action.RECIPIENT_ACCEPT);
        if (accept==null || accept.actor()!=t.source().receiver()) throw conflict();
        var step=ledger.current(t).phase();
        if(approve&&paged!=null){
            var pending=ledger.pendingReview(t);
            if(step==MarketingHrCaseLedger.Phase.ACCEPTED){
                beginBackgroundReview(t,request,paged.intent);return ledger.current(t);
            }
            if(pending!=null){
                if(!pending.receipt().request().equals(request)||pending.actor()!=ingress.actor()
                        ||pending.status()!=MarketingHrCaseLedger.PendingStatus.VERIFIED
                        ||(step!=MarketingHrCaseLedger.Phase.APPROVED&&step!=MarketingHrCaseLedger.Phase.APPLYING&&step!=MarketingHrCaseLedger.Phase.COMPLETE))throw conflict();
                // 重复点击只读取当前原批准/原执行事实；只读短证不触发旧同步分支或新业务。
                var original=verifiedPast(t,Action.INDEPENDENT_REVIEW,accept.digest(),b);
                var read=b.auth().authorize(Action.REVIEW_RECEIPT_READ,t,ingress,request,original.digest());
                if(read==null)throw unavailable();
                read.verify(Action.REVIEW_RECEIPT_READ,t,request,ingress.actor(),ingress.bindingDigest(),original.digest(),b.authPin(),clock.instant());
                return ledger.current(t);
            }
        }
        if(approve&&(step==MarketingHrCaseLedger.Phase.APPLYING||step==MarketingHrCaseLedger.Phase.COMPLETE)){
            // 此请求可能是上次事务提交后丢失响应；精确回读不要求已移交的旧经办仍有同一清单。
            var earlier=requireCommittedAuthority(t).decision();
            if(earlier.actor()!=ingress.actor()||!earlier.request().equals(request))throw conflict();
            var replay=b.auth().authorize(Action.REVIEW_RECEIPT_READ,t,ingress,request,earlier.digest());
            if(replay==null)throw unavailable();
            replay.verify(Action.REVIEW_RECEIPT_READ,t,request,ingress.actor(),ingress.bindingDigest(),earlier.digest(),b.authPin(),clock.instant());
            return step==MarketingHrCaseLedger.Phase.COMPLETE?ledger.current(t):resumeCommitted(t);
        }
        if(approve)liveCut(t,b);
        var op=approve?Action.INDEPENDENT_REVIEW:Action.INDEPENDENT_REJECT;
        var decision=user(b,op,t,ingress,request,accept.digest());
        if (approve && ledger.current(t).phase()!=MarketingHrCaseLedger.Phase.COMPLETE) activateApproved(t,ingress,decision,b);
        return ledger.current(t);
    }
    MarketingHrCaseLedger.ActorAction revokeReview(Target t,UUID request) {
        outside(); var b=ready(); var ingress=command(t,request,"revoke-review",true);
        var review=ledger.action(t,Action.INDEPENDENT_REVIEW);
        if (review==null || review.actor()!=ingress.actor()) throw denied();
        // 撤回的是原审决而不批准旧清单；已经提交的域不能被另一案或旧动作覆盖。
        return user(b,Action.REVIEW_REVOKE,t,ingress,request,review.digest());
    }
    private void activateApproved(Target t,Ingress reviewer,MarketingHrCaseLedger.ActorAction decision,Bindings b) {
        var phase=ledger.current(t).phase();
        if (phase==MarketingHrCaseLedger.Phase.APPROVED) {
            for (var domain:Domain.values()) {
                if (!ledger.receipts(t,Effect.PREPARED_NO_EFFECT).containsKey(domain)) {
                    var fresh=liveCut(t,b);
                    // 每个域准备前靠同一次用户独审请求刷新权限，不把上次过期短票延长；不添加人工第二动作。
                    var accept=ledger.action(t,Action.RECIPIENT_ACCEPT);
                    var live=b.auth().authorize(Action.INDEPENDENT_REVIEW,t,reviewer,decision.request(),accept.digest());
                    if(live==null) throw unavailable();
                    live.verify(Action.INDEPENDENT_REVIEW,t,decision.request(),reviewer.actor(),reviewer.bindingDigest(),accept.digest(),b.authPin(),clock.instant());
                    if(live.recipientBroker()!=pastBroker(t,Action.RECIPIENT_ACCEPT,t.manifestDigest(),b)) { ledger.markBrokerDrift(t); throw conflict(); }
                    applyStep(b,t,domain,Effect.PREPARED_NO_EFFECT,decision.digest(),fresh.sources().get(domain),decision.digest(),live,null,
                            new ExecutionEvidence(fresh.manifest(),storedSeal(t,Action.RECIPIENT_ACCEPT),live,null,Map.of()));
                }
            }
            liveCut(t,b);
            var prepared=ledger.receipts(t,Effect.PREPARED_NO_EFFECT);
            if (prepared.size()!=Domain.values().length) throw conflict();
            var prior=HrHandoffCompletionEvidence.digest(decision.digest()+"\n"+String.join("\n",Arrays.stream(Domain.values()).map(prepared::get).toList()));
            // 同一获准审核的内部实时核准，无第二次人工动作；不会凭本地状态自行授予签名。
            var internal=UUID.nameUUIDFromBytes(("activate:"+t.binding()+":"+decision.request()).getBytes(StandardCharsets.US_ASCII));
            user(b,Action.ACTIVATE,t,reviewer,internal,prior);
        }
        resumeCommitted(t);
    }
    MarketingHrCaseLedger.Version resumeCommitted(Target t) {
        outside(); var b=ready(); var frozen=ledger.current(t);
        if (frozen.phase()==MarketingHrCaseLedger.Phase.COMPLETE) { requireCommittedAuthority(t); return frozen; }
        if (frozen.phase()!=MarketingHrCaseLedger.Phase.APPLYING) throw conflict();
        var committed=requireCommittedAuthority(t);
        var checked=committed.prepared(); var decision=committed.decision(); var activation=committed.activation();
        var sourceDigests=archivedSourceDigests(frozen);
        for (var domain:Domain.values()) {
            if (!ledger.receipts(t,Effect.EFFECTIVE).containsKey(domain)) {
                // 提交后保持原批准和清单版本。不得因已提交域的原视图变化，拒绝另一个域的同案恢复。
                applyStep(b,t,domain,Effect.EFFECTIVE,decision.digest(),sourceDigests.get(domain),
                        HrHandoffCompletionEvidence.digest(activation.digest()+"\n"+checked.get(domain)),storedSeal(t,Action.ACTIVATE),checked.get(domain),
                        new ExecutionEvidence(frozen.manifest(),storedSeal(t,Action.RECIPIENT_ACCEPT),storedSeal(t,Action.INDEPENDENT_REVIEW),
                            storedSeal(t,Action.ACTIVATE),checked));
            }
        }
        return ledger.current(t);
    }
    record Committed(Map<Domain,String> prepared,MarketingHrCaseLedger.ActorAction decision,MarketingHrCaseLedger.ActorAction activation,long recipientBroker) { }
    Committed requireCommittedAuthority(Target t) {
        var b=ready(); var stage=ledger.current(t).phase();
        if (stage!=MarketingHrCaseLedger.Phase.APPLYING && stage!=MarketingHrCaseLedger.Phase.COMPLETE) throw conflict();
        var checked=ledger.receipts(t,Effect.PREPARED_NO_EFFECT);
        if (checked.size()!=Domain.values().length) throw conflict();
        var accept=verifiedPast(t,Action.RECIPIENT_ACCEPT,t.manifestDigest(),b);
        var decision=verifiedPast(t,Action.INDEPENDENT_REVIEW,accept.digest(),b);
        var prior=HrHandoffCompletionEvidence.digest(decision.digest()+"\n"+String.join("\n",Arrays.stream(Domain.values()).map(checked::get).toList()));
        var activation=verifiedPast(t,Action.ACTIVATE,prior,b);
        long broker=pastBroker(t,Action.RECIPIENT_ACCEPT,t.manifestDigest(),b);
        if (broker!=pastBroker(t,Action.INDEPENDENT_REVIEW,accept.digest(),b)
                || broker!=pastBroker(t,Action.ACTIVATE,prior,b)) throw denied();
        if (accept.actor()!=t.source().receiver() || decision.actor()==accept.actor() || decision.actor()==t.source().outgoing()
                || activation.actor()!=decision.actor()) throw denied();
        return new Committed(checked,decision,activation,broker);
    }
    void requireCompletedVisibilityAuthority(MarketingHrCaseLedger.CompletedPredecessor proof) {
        var b=ready();var t=proof.target();
        var a=proof.actions().get(Action.RECIPIENT_ACCEPT);
        var r=proof.actions().get(Action.INDEPENDENT_REVIEW);
        var x=proof.actions().get(Action.ACTIVATE);
        var accept=a.action();var review=r.action();var activation=x.action();
        if(accept.actor()!=t.source().receiver()||review.actor()==accept.actor()||review.actor()==t.source().outgoing()
                ||activation.actor()!=review.actor())throw denied();
        String prior=HrHandoffCompletionEvidence.digest(review.digest()+"\n"+
                String.join("\n",Arrays.stream(Domain.values()).map(proof.prepared()::get).toList()));
        // 三份历史短证均按原窗口、原请求和原链验一次；不缓存，不延长新操作权。
        long broker=verifyStored(t,Action.RECIPIENT_ACCEPT,t.manifestDigest(),b,accept,a.wire()).recipientBroker();
        if(broker!=verifyStored(t,Action.INDEPENDENT_REVIEW,accept.digest(),b,review,r.wire()).recipientBroker()
                ||broker!=verifyStored(t,Action.ACTIVATE,prior,b,activation,x.wire()).recipientBroker())throw denied();
    }
    static Map<Domain,String> archivedSourceDigests(MarketingHrCaseLedger.Version v) {
        var out=new EnumMap<Domain,String>(Domain.class);
        for (var d:Domain.values()) {
            var rows=Arrays.stream(v.manifest().split("\n",-1)).filter(row->row.matches(d.name()+":[0-9a-f]{64}")).toList();
            if (rows.size()!=1) throw conflict();
            out.put(d,rows.get(0).substring(d.name().length()+1));
        }
        return out;
    }
    private MarketingHrCaseLedger.ActorAction verifiedPast(Target t,Action a,String prior,Bindings b) {
        var action=ledger.action(t,a);
        if (action==null) throw conflict();
        verifyStored(t,a,prior,b,action,ledger.storedAuthority(t,a));
        return action;
    }
    private UserSeal verifyStored(Target t,Action a,String prior,Bindings b,MarketingHrCaseLedger.ActorAction action,String wire) {
        try {
            var x=wire.split("\n",-1);
            if (x.length!=7) throw denied();
            long issued=Long.parseLong(x[1]),expires=Long.parseLong(x[2]);
            if (issued>clock.instant().getEpochSecond()) throw denied();
            var seal=new UserSeal(a,t.binding(),action.request(),action.actor(),Long.parseLong(x[6]),x[0],x[3],issued,expires,x[4],x[5]);
            // 这里只验已提交历史决议的签名和当时有效窗，不把窗口延长为新动作授权。
            seal.verify(a,t,action.request(),action.actor(),x[0],prior,b.authPin(),java.time.Instant.ofEpochSecond(issued));
            if (!action.digest().equals(actionDigest(a,t,action.actor(),action.request(),prior))) throw denied();
            return seal;
        } catch (IllegalArgumentException malformed) { throw denied(); }
    }
    private UserSeal storedSeal(Target t,Action step) {
        var action=ledger.action(t,step); if(action==null) throw conflict();
        try {
            var w=ledger.storedAuthority(t,step).split("\n",-1);
            if(w.length!=7) throw denied();
            return new UserSeal(step,t.binding(),action.request(),action.actor(),Long.parseLong(w[6]),w[0],w[3],
                    Long.parseLong(w[1]),Long.parseLong(w[2]),w[4],w[5]);
        } catch(IllegalArgumentException invalid){throw denied();}
    }
    private void applyStep(Bindings b,Target t,Domain d,Effect step,String approved,String cutoff,String fence,UserSeal auth,String prepared,ExecutionEvidence evidence) {
        var bound=b.domains().get(d); var nonce=UUID.randomUUID(); long now=clock.instant().getEpochSecond();
        var unsigned=new WorkOrder(d,step,t,approved,cutoff,fence,nonce,now,now+8,b.marketingId(),null);
        var order=new WorkOrder(d,step,t,approved,cutoff,fence,nonce,now,now+8,b.marketingId(),
                ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(unsigned.purpose(),AuthzContract.ALGORITHM,unsigned.bytes(),b.marketingSigner())));
        var receipt=bound.port().executeVerified(order,auth,prepared,evidence);
        if (receipt==null) throw unavailable();
        receipt.verify(d,step,t,approved,cutoff,nonce,bound.pin(),clock.instant());
        ledger.recordVerifiedReceipt(t,d,step,receipt.receiptId());
    }
    private MarketingHrCaseLedger.ActorAction user(Bindings b,Action action,Target t,Ingress ingress,UUID request,String previous) {
        var signed=b.auth().authorize(action,t,ingress,request,previous);
        if (signed==null) throw unavailable();
        signed.verify(action,t,request,ingress.actor(),ingress.bindingDigest(),previous,b.authPin(),clock.instant());
        if (action==Action.INDEPENDENT_REVIEW || action==Action.ACTIVATE
                || (action==Action.RECIPIENT_ACCEPT && ledger.action(t,Action.RECIPIENT_ACCEPT)!=null)) {
            long originalBroker=pastBroker(t,Action.RECIPIENT_ACCEPT,t.manifestDigest(),b);
            if (signed.recipientBroker()!=originalBroker || (action==Action.ACTIVATE &&
                    pastBroker(t,Action.INDEPENDENT_REVIEW,ledger.action(t,Action.RECIPIENT_ACCEPT).digest(),b)!=originalBroker)) {
                ledger.markBrokerDrift(t); throw conflict();
            }
        }
        var stable=actionDigest(action,t,ingress.actor(),request,previous);
        var wire=authorityWire(signed);
        if(action!=Action.ACTIVATE)return ledger.recordUser(t,action,ingress.actor(),request,stable,wire);
        var marketing=b.domains().get(Domain.MARKETING).port();
        var fence=marketing.activationFence(t,ledger.current(t).manifest(),
                ledger.receipts(t,Effect.PREPARED_NO_EFFECT).get(Domain.MARKETING),signed.recipientBroker());
        return ledger.recordUser(t,action,ingress.actor(),request,stable,wire,fence,()->
                signed.verify(action,t,request,ingress.actor(),ingress.bindingDigest(),previous,b.authPin(),clock.instant()));
    }
    private long pastBroker(Target t,Action a,String prior,Bindings b) {
        verifiedPast(t,a,prior,b);
        try { return Long.parseLong(ledger.storedAuthority(t,a).split("\n",-1)[6]); }
        catch (IllegalArgumentException malformed) { throw denied(); }
    }
    static String authorityWire(UserSeal signed){
        return String.join("\n",signed.originalRequestDigest(),Long.toString(signed.issued()),Long.toString(signed.expires()),
                signed.previousStep(),signed.keyId(),signed.signature(),Long.toString(signed.recipientBroker()));
    }
    static String actionDigest(Action action,Target t,long actor,UUID request,String prior) {
        return HrHandoffCompletionEvidence.digest(action.name()+"\n"+t.binding()+"\n"+actor+"\n"+request+"\n"+prior);
    }
    private MarketingHrCaseLedger.Cut liveCut(Target t,Bindings b) {
        var v=ledger.current(t);
        // 原店在首份真实归档已固定；各域仍就该原店验当前清单，Auth 会再核真实原店历史及双方资格。
        // 冻结后复核必须使用本案实际版本；候选草图版本不能把本轮已准备成员误作旧案待释放。
        var current=sealed(t.source(),t.originalStore(),b,false,t);
        if (!v.manifest().equals(current.manifest()) || !t.manifestDigest().equals(current.hash())) {
            // 只有完整且验签的新实况证明发生变化；哪怕一个来源不可用都不以超时宣判漂移。
            ledger.markSourceDrift(t);
            throw conflict();
        }
        return current;
    }
    private MarketingHrCaseLedger.Cut sealed(CaseSource c,long store,Bindings b) {return sealed(c,store,b,false);}
    private MarketingHrCaseLedger.Cut sealed(CaseSource c,long store,Bindings b,boolean diagnostic) {return sealed(c,store,b,diagnostic,null);}
    private MarketingHrCaseLedger.Cut sealed(CaseSource c,long store,Bindings b,boolean diagnostic,Target frozen) {
        if(frozen!=null&&(!frozen.source().equals(c)||frozen.originalStore()!=store))throw conflict();
        var src=new EnumMap<Domain,String>(Domain.class); var bytes=new ArrayList<String>(); var seen=new HashSet<String>(); var paired=new ArrayList<SourceSeal>();
        var exact=HrHandoffCompletionEvidence.caseKey(c,store); bytes.add("HR_CASE_SET_V1:"+exact);
        RuntimeException firstFailure=null;
        for (var d:Domain.values()) {
            var endpoint=b.domains().get(d); var challenge=UUID.randomUUID();
            final SourceSeal proof;
            try {
                proof=frozen==null?endpoint.port().read(c,store,challenge):endpoint.port().readCurrent(frozen,challenge);
                if(proof==null)throw unavailable();
                proof.verify(d,exact,challenge,endpoint.pin(),clock.instant());
            } catch(RuntimeException blocked){
                if(!diagnostic)throw blocked;
                sourceResult(d.name(),blocked);
                if(firstFailure==null)firstFailure=blocked;
                continue; // 仅隔离诊断继续只读其余真域；未通过签源永远不能组成归档。
            }
            if(diagnostic)sourceResult(d.name(),null);
            paired.add(proof);var hash=proof.stableDigest(); src.put(d,hash); bytes.add(d.name()+":"+hash);
            for (var f:proof.cuts()) {
                bytes.add(f.family().name()+":"+f.coverageRevision()+":"+f.items().size());
                for (var item:f.items()) {
                    if (!seen.add(item.opaqueRef())) throw conflict();
                    bytes.add(item.opaqueRef()+":"+item.versionDigest());
                }
            }
        }
        if(firstFailure!=null)throw firstFailure;
        try {HrHandoffStoreDraftJoin.requirePaired(paired);}
        catch(RuntimeException blocked){if(diagnostic)sourceResult("PAIR",blocked);throw blocked;}
        if(diagnostic)sourceResult("PAIR",null);
        return new MarketingHrCaseLedger.Cut(String.join("\n",bytes),src);
    }
    private void sourceResult(String stage,RuntimeException failure){
        if(!sourceDiagnostic)return;
        String code="VERIFIED",frame="-";
        if(failure!=null){
            code="RUNTIME";
            Throwable cause=failure;
            for(int i=0;i<8&&cause!=null;i++,cause=cause.getCause()){
                if(cause instanceof AuthzException authz){code=authz.code().name();break;}
                if(cause instanceof org.apache.dubbo.rpc.RpcException rpc){code=rpc.isTimeout()?"RPC_TIMEOUT":"RPC_FAILURE";break;}
                if(cause instanceof org.springframework.dao.DataAccessException){code="DATA_ACCESS";break;}
            }
            for(var x:failure.getStackTrace()){
                var type=x.getClassName();
                if(type.startsWith("com.bkanent.marketing.handoff.")||type.startsWith("com.bkanent.listing.service.")
                        ||type.startsWith("com.bkanent.customer.service.")||type.startsWith("com.bkanent.agent.workflow.")){
                    frame=type.substring(type.lastIndexOf('.')+1)+"."+x.getMethodName()+":"+x.getLineNumber();
                    if(x.getLineNumber()>=0&&!x.getMethodName().matches("denied|fail|unknown|unavailable|missing|conflict"))break;
                }
            }
        }
        LOG.info("HR_ISOLATED_CASE_SOURCE stage={} outcome={} at={}",stage,code,frame);
    }
    private static Ingress command(Target t,UUID request,String verb,boolean reviewer) {
        if (t==null || request==null) throw denied();
        var original=AuthzRequestScope.requireOriginalIngress(); var signed=AuthzRequestScope.requireCurrent();
        var rb=original.binding(); var actor=AuthzRequestScope.actorId();
        var path="/marketing/handoff/cases/"+t.source().caseRef()+"/versions/"+t.version()+"/"+verb;
        if (!"POST".equals(rb.method()) || !path.equals(rb.targetPath()) || !rb.query().isEmpty()
                || !HrHandoffCompletionEvidence.digest(request+"\n"+t.manifestDigest()+"\n").equals(rb.bodyHash())
                || !"marketing-content-service".equals(rb.audience())
                || !Long.valueOf(t.source().company()).equals(AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY))) throw denied();
        if (reviewer) {
            AuthzRequestScope.requireOperation(MarketingHandoffOperations.FINALIZE);
            if (actor==t.source().receiver() || actor==t.source().outgoing()) throw denied();
        }
        return new Ingress(signed,original,actor,request,HrHandoffCompletionEvidence.digest(AuthzCanonicalHash.requestBindingHash(rb)+"\n"+original.credentialDigest()));
    }
    private Bindings ready() { if (wired==null) throw unavailable(); return wired; }
    private static void outside() { if (TransactionSynchronizationManager.isActualTransactionActive()) throw denied(); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
    private static AuthzException conflict() { return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT); }
    record Ingress(AuthzResponse signed,AuthzRequestScope.OriginalIngress original,long actor,UUID userCommand,String bindingDigest) { }
    interface AuthLive {
        long originalStore(CaseSource exact);
        UserSeal authorize(Action action,Target target,Ingress actual,UUID request,String prior);
    }
    record ExecutionEvidence(String manifest,UserSeal accept,UserSeal review,UserSeal activation,Map<Domain,String> prepared) {
        ExecutionEvidence {
            if(manifest==null||accept==null||review==null||prepared==null) throw denied();
            prepared=Map.copyOf(prepared);
        }
    }
    record ActivationFence(Runnable lockRoot,Runnable requireCurrent) {
        static final ActivationFence NONE=new ActivationFence(()->{},()->{});
        ActivationFence {Objects.requireNonNull(lockRoot);Objects.requireNonNull(requireCurrent);}
    }
    interface DomainPort {
        // 只给与中央账同库的敏感事项使用；没有非空证明成员时不替远端声明原子性。
        default ActivationFence activationFence(Target t,String manifest,String prepared,long broker){return ActivationFence.NONE;}
        // 实现只有核完整受管生命周期和本案真实写能力才可签发；未知无成功票。
        SourceSeal read(CaseSource exact,long store,UUID challenge);
        // 现版由协调器的真实冻结账确定；缺现版接线不能用候选草图冒充。
        default SourceSeal readCurrent(Target target,UUID challenge) { throw unavailable(); }
        default HrHandoffAuthorityRpc.RightsSeal verifyRecipient(Target target,SourceSeal source) { throw unavailable(); }
        DomainReceipt execute(WorkOrder order);
        default DomainReceipt executeVerified(WorkOrder order,UserSeal actual,String preparedReceipt) { return execute(order); }
        default DomainReceipt executeVerified(WorkOrder order,UserSeal actual,String preparedReceipt,ExecutionEvidence evidence) {
            return executeVerified(order,actual,preparedReceipt);
        }
    }
    record DomainBinding(Pin pin,DomainPort port) {
        DomainBinding { Objects.requireNonNull(pin); Objects.requireNonNull(port); }
    }
    record Bindings(Pin authPin,AuthLive auth,String marketingId,PrivateKey marketingSigner,Map<Domain,DomainBinding> domains) {
        Bindings {
            Objects.requireNonNull(auth); Objects.requireNonNull(authPin); Objects.requireNonNull(marketingSigner);
            if (marketingId==null || !marketingId.matches("[A-Za-z0-9._-]{1,96}")) throw denied();
            domains=Map.copyOf(domains);
            if (!domains.keySet().equals(EnumSet.allOf(Domain.class))) throw denied();
            var pins=new HashSet<String>(); pins.add(java.util.Base64.getEncoder().encodeToString(authPin.key().getEncoded()));
            for (var d:domains.values()) if (!pins.add(java.util.Base64.getEncoder().encodeToString(d.pin().key().getEncoded()))) throw denied();
        }
    }
    record WorkOrder(Domain domain,Effect effect,Target target,String approvedDecision,String sourceDigest,String fence,UUID nonce,
            long issued,long expires,String keyId,String signature) {
        String purpose() { return "bkanent:marketing-to-domain:hr-handoff:"+HrHandoffCompletionEvidence.purposeToken(domain)+":"+HrHandoffCompletionEvidence.purposeToken(effect)+":v1"; }
        byte[] bytes() { return (target.binding()+"\n"+approvedDecision+"\n"+sourceDigest+"\n"+fence+"\n"+nonce+"\n"+issued+"\n"+expires+"\n"+keyId).getBytes(StandardCharsets.US_ASCII); }
        void verify(Pin expected,Clock clock) {
            try {
                long now=clock.instant().getEpochSecond();
                if (expected==null || nonce==null || !expected.id().equals(keyId) || signature==null || issued>now || expires<=now || expires-issued>8
                        || !ServiceIdentityCrypto.verify(purpose(),AuthzContract.ALGORITHM,bytes(),ServiceIdentityCrypto.decodeSignature(signature),expected.key())) throw denied();
            } catch (IllegalArgumentException invalid) { throw denied(); }
        }
    }
}

@Configuration(proxyBeanMethods=false)
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,HrHandoffCustomerOriginRpc.SWITCH,MarketingHrCaseWorkflow.SWITCH},havingValue="true")
class MarketingHrCaseWorkflowConfiguration {
    @Bean
    MarketingHrCaseWorkflow marketingHrCaseWorkflow(JdbcTemplate jdbc,Environment env,MarketingHrCustomerOriginLookup customer,
            ObjectProvider<MarketingHrCaseWorkflow.Bindings> authoritativeBindings,
            ObjectProvider<com.bkanent.marketing.campaign.MarketingHrInternalCaseMq> internalMq,
            com.fasterxml.jackson.databind.ObjectMapper json,ObjectProvider<MarketingHrPagedCaseExecution> paged) {
        if (!"127.0.0.1".equals(env.getProperty("server.address"))) throw new IllegalStateException("正式交接候选只允许显式隔离回环");
        var ledger=new MarketingHrCaseLedger(jdbc,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class),internalMq.getIfAvailable(),
                        env.getProperty(HrHandoffStoreDraftJoin.REVIEW_SWITCH,Boolean.class,false));
        if(env.getProperty("handoff.hr-rehearsal.activate-four-domain-registry",Boolean.class,false)){
            var p="handoff.hr-rehearsal.case-authority.";
            var market=new Pin(env.getRequiredProperty(p+"marketing.key-id"),com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(p+"marketing.public-key")));
            var auth=new Pin(env.getRequiredProperty(p+"auth.key-id"),com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(env.getRequiredProperty(p+"auth.public-key")));
            var verifier=new MarketingHrDirectSourceEffect(jdbc,env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class),
                market,auth,Clock.systemUTC());
            ledger.bindSuccessor(new MarketingHrSuccessorResponsibility(jdbc),verifier);
            if(env.getProperty(com.bkanent.marketing.campaign.PublicationFollowUpEvidence.SWITCH,Boolean.class,false))
                ledger.bindPublications(new MarketingHrPublicationV2FollowUp(jdbc,json,verifier));
        }
        var workflow=new MarketingHrCaseWorkflow(ledger,customer,authoritativeBindings.getIfAvailable(),Clock.systemUTC(),env.getProperty(MarketingHrWorkflowSaveResponsibility.SWITCH,Boolean.class,false),
                env.getProperty(HrHandoffStoreContinuation.SWITCH,Boolean.class,false),
                env.getProperty("handoff.hr-rehearsal.marketing-completed-trade-case-enabled",Boolean.class,false));
        if(env.getProperty(MarketingHrPagedCaseExecution.SWITCH,Boolean.class,false)){
            var execution=paged.getIfAvailable();if(execution==null)throw new IllegalStateException("原正式交接后台执行配置不完整");
            workflow.bindPagedExecution(execution);
        }
        return workflow;
    }
}
