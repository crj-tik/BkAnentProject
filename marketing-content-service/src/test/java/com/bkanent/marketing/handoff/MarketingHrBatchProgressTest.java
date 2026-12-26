package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class MarketingHrBatchProgressTest {
    @Test void durableSameApprovalPageJournalIsOrderedIdempotentAndDoesNotCompleteDomain() throws Exception {
        var jdbc=new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa",""));
        for(var path:List.of("../scripts/verification/fixtures/marketing-hr-handoff-ingress.sql",
                "../scripts/verification/fixtures/marketing-hr-handoff-case-workflow.sql",
                "../sql/migrations/20261225_marketing_hr_case_batch_progress.sql",
                "../sql/migrations/20261225_marketing_hr_final_page_progress.sql",
                "../sql/migrations/20261225_marketing_hr_review_pending.sql",
                "../sql/migrations/20261225_marketing_hr_committed_progress.sql")){
            var sql=Files.readString(Path.of(path)).replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                    .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4","").replace(" ENGINE=InnoDB","");
            for(var statement:sql.split(";\\s*\\n"))if(!statement.isBlank())jdbc.execute(statement);
        }
        var ledger=new MarketingHrCaseLedger(jdbc,11);
        var source=MarketingHrNativeLibraryFixture.caseFixture(jdbc,101,102).source();
        var seals=new ArrayList<SourceSeal>();
        var cuts=new EnumMap<Domain,String>(Domain.class);
        for(var d:Domain.values()){
            var families=new ArrayList<FamilyCut>();
            for(var family:Family.values())if(family.domain()==d){
                var items=new ArrayList<Item>();
                if(family==Family.CUSTOMER_PROFILES)for(int i=1;i<=257;i++)items.add(new Item(String.format("%064x",i),digest("profile:"+i)));
                families.add(new FamilyCut(family,digest("coverage:"+family.name()),items));
            }
            var seal=new SourceSeal(d,caseKey(source,111),UUID.randomUUID(),families,100,108,"test",null);
            seals.add(seal);cuts.put(d,seal.stableDigest());
        }
        var manifest=HrHandoffAuthorityRpc.manifest(source,111,seals);
        // 257项初始真实签名格式的受控来源，经两次独立完整盘点再由原账本冻结；不把测试替身当真实服务。
        var sourceKeys=new EnumMap<Domain,java.security.KeyPair>(Domain.class);
        var sourcePins=new EnumMap<Domain,Pin>(Domain.class);
        var bindings=new EnumMap<Domain,MarketingHrCaseWorkflow.DomainBinding>(Domain.class);
        for(var domain:Domain.values()){
            var pair=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            sourceKeys.put(domain,pair);
            var pin=new Pin("fixture-"+domain.name(),pair.getPublic());sourcePins.put(domain,pin);
            bindings.put(domain,new MarketingHrCaseWorkflow.DomainBinding(pin,new MarketingHrCaseWorkflow.DomainPort(){
                public SourceSeal read(HrHandoffCustomerOriginRpc.CaseSource c,long store,UUID nonce){throw new AssertionError("旧同步读取不应发生");}
                public DomainReceipt execute(MarketingHrCaseWorkflow.WorkOrder order){throw new AssertionError("冻结不能执行业务");}
            }));
        }
        var storeProof=new MarketingHrCaseWorkflow.AuthLive(){
            public long originalStore(HrHandoffCustomerOriginRpc.CaseSource actual){assertEquals(source,actual);return 111;}
            public UserSeal authorize(Action action,Target target,MarketingHrCaseWorkflow.Ingress actor,UUID request,String prior){
                throw new AssertionError("冻结不应签发业务授权");
            }
        };
        var fixtureAuth=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var fixtureMarketing=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var archiveClock=java.time.Clock.systemUTC();
        var workflow=new MarketingHrCaseWorkflow(ledger,null,new MarketingHrCaseWorkflow.Bindings(
                new Pin("fixture-auth",fixtureAuth.getPublic()),storeProof,"fixture-marketing",fixtureMarketing.getPrivate(),bindings),archiveClock);
        java.util.function.Supplier<HrHandoffManifestAccumulator.InitialCandidate> captured=()->{
            var now=archiveClock.instant();var captures=new EnumMap<Domain,UUID>(Domain.class);
            for(var domain:Domain.values())captures.put(domain,UUID.randomUUID());
            var initial=new HrHandoffManifestAccumulator.InitialCapture(source,111,1,sourcePins,captures,now);
            for(var sealed:seals)for(var family:sealed.cuts()){
                int from=0,total=family.items().size();
                do{
                    int end=from+Math.min(HrHandoffJdbcPages.PAGE_SIZE,total-from);
                    initial.accept(HrHandoffManifestPage.sign(initial.challenge(),captures.get(sealed.domain()),family.family(),
                            sealed.stableDigest(),family.coverageRevision(),from,total,family.items().subList(from,end),List.of(),
                            now.getEpochSecond(),now,sourcePins.get(sealed.domain()).id(),sourceKeys.get(sealed.domain()).getPrivate()),now);
                    from=end;
                }while(from<total);
            }
            return initial.finish();
        };
        var initialFirst=captured.get();var initialSecond=captured.get();
        assertThrows(AuthzException.class,()->workflow.archivePagedCandidate(source.caseRef(),0,initialFirst,initialFirst));
        assertNull(ledger.automaticHead(source.caseRef()));
        var archived=workflow.archivePagedCandidate(source.caseRef(),0,initialFirst,initialSecond);
        assertEquals(MarketingHrCaseLedger.Phase.FROZEN,archived.phase());assertEquals(manifest,archived.manifest());
        assertThrows(AuthzException.class,()->workflow.archivePagedCandidate(source.caseRef(),0,initialFirst,initialSecond));
        var t=archived.target();
        System.out.println("HR_INITIAL_PAGED_TWO_SIGNED_SOURCES_REAL_LEDGER_EXACT_FROZEN_NO_WRITE_OK");
        var a=digest("actual-test-approval");
        var d=Domain.CUSTOMER;var e=Effect.PREPARED_NO_EFFECT;
        var plan=HrHandoffBatchPlan.fromFrozenManifest(t,manifest);
        var first=plan.first(d); var second=plan.next(d,first).orElseThrow();
        // 仅内部账本持久性回归；本测试不冒称网络授权或真实域签名。
        assertThrows(AuthzException.class,()->ledger.recordVerifiedBatch(t,d,e,a,first,digest("receipt-0")));
        ledger.recordUser(t,Action.RECIPIENT_ACCEPT,102,UUID.randomUUID(),digest("accepted"));
        ledger.recordUser(t,Action.INDEPENDENT_REVIEW,103,UUID.randomUUID(),a);
        assertEquals(first,ledger.nextBatch(t,d,e,a).orElseThrow());
        assertThrows(AuthzException.class,()->ledger.recordVerifiedBatch(t,d,e,a,second,digest("receipt-1")));
        assertThrows(AuthzException.class,()->ledger.recordVerifiedBatch(t,d,e,digest("different"),first,digest("receipt-0")));
        ledger.recordVerifiedBatch(t,d,e,a,first,digest("receipt-0"));
        ledger.recordVerifiedBatch(t,d,e,a,first,digest("receipt-0"));
        assertThrows(AuthzException.class,()->ledger.recordVerifiedBatch(t,d,e,a,first,digest("another")));
        var recovered=new MarketingHrCaseLedger(jdbc,11);
        int actual=1;
        while(recovered.nextBatch(t,d,e,a).isPresent()){
            var page=recovered.nextBatch(t,d,e,a).orElseThrow();
            assertEquals(actual,plan.sequence(page));
            recovered.recordVerifiedBatch(t,d,e,a,page,digest("receipt-"+actual++));
        }
        assertEquals(7,actual);
        assertEquals(7,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_batch_progress",Integer.class));
        assertTrue(recovered.receipts(t,e).isEmpty());
        assertEquals(MarketingHrCaseLedger.Phase.APPROVED,recovered.current(t).phase());
        assertThrows(AuthzException.class,()->recovered.nextBatch(t,d,Effect.EFFECTIVE,a));
        recovered.recordUser(t,Action.REVIEW_REVOKE,103,UUID.randomUUID(),digest("revoked"));
        assertThrows(AuthzException.class,()->recovered.nextBatch(t,d,e,a));
        assertThrows(AuthzException.class,()->recovered.recordVerifiedBatch(t,d,e,a,first,digest("receipt-0")));
        assertEquals(7,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_batch_progress",Integer.class));
        // 原独审请求待核由实际Auth型签名样本精确绑定，这里只验账本，不冒称已生产审批。
        var separate=MarketingHrNativeLibraryFixture.caseFixture(jdbc,201,202).source();
        var empty=new ArrayList<SourceSeal>();var emptyRoots=new EnumMap<Domain,String>(Domain.class);
        for(var domain:Domain.values()){
            var families=Arrays.stream(Family.values()).filter(f->f.domain()==domain)
                    .map(f->new FamilyCut(f,digest("empty:"+f.name()),List.of())).toList();
            var proof=new SourceSeal(domain,caseKey(separate,111),UUID.randomUUID(),families,100,108,"test",null);
            empty.add(proof);emptyRoots.put(domain,proof.stableDigest());
        }
        var separateCut=new MarketingHrCaseLedger.Cut(HrHandoffAuthorityRpc.manifest(separate,111,empty),emptyRoots);
        var pendingTarget=recovered.archive(separate,111,separateCut).target();
        var accept=recovered.recordUser(pendingTarget,Action.RECIPIENT_ACCEPT,202,UUID.randomUUID(),digest("separate-accepted"));
        var authKey=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var authPin=new Pin("pending-auth",authKey.getPublic());var clock=java.time.Clock.systemUTC();
        var now=clock.instant();var userKey=UUID.randomUUID();
        var receipt=HrHandoffReviewCommandRpc.IntentReceipt.sign(pendingTarget,userKey,203,accept.digest(),digest("auth-command"),
                now.getEpochSecond(),now.plusSeconds(30).getEpochSecond(),now,authPin.id(),authKey.getPrivate());
        assertThrows(AuthzException.class,()->recovered.recordPendingReview(pendingTarget,204,userKey,accept.digest(),receipt,authPin,clock));
        var pending=recovered.recordPendingReview(pendingTarget,203,userKey,accept.digest(),receipt,authPin,clock);
        assertEquals(MarketingHrCaseLedger.PendingStatus.PENDING,pending.status());
        assertEquals(pending,recovered.recordPendingReview(pendingTarget,203,userKey,accept.digest(),receipt,authPin,clock));
        assertTrue(scanned(recovered,pendingTarget.source().caseRef(),true));
        assertFalse(scanned(recovered,pendingTarget.source().caseRef(),false));
        assertThrows(AuthzException.class,()->recovered.invalidateApprovedExecution(pendingTarget,userKey,receipt.commandDigest(),MarketingHrCaseLedger.PendingStatus.AUTH_INVALIDATED));
        assertEquals(MarketingHrCaseLedger.Phase.ACCEPTED,recovered.current(pendingTarget).phase());
        assertNull(recovered.action(pendingTarget,Action.INDEPENDENT_REVIEW));
        assertTrue(recovered.receipts(pendingTarget,e).isEmpty());
        var marketKey=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var marketPin=new Pin("market-state",marketKey.getPublic());
        var domains=new EnumMap<Domain,Pin>(Domain.class);
        var domainKeys=new EnumMap<Domain,java.security.KeyPair>(Domain.class);
        for(var domain:Domain.values()){
            var pair=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            domainKeys.put(domain,pair);domains.put(domain,new Pin("domain-"+domain.name().toLowerCase(Locale.ROOT),pair.getPublic()));
        }
        var stateProvider=MarketingHrCommandStateConfiguration.provider(recovered,authPin,domains,marketPin.id(),marketKey.getPrivate(),clock);
        var pendingQuery=HrHandoffCommandStateRpc.Query.sign(pendingTarget,userKey,receipt.commandDigest(),
                HrHandoffCommandStateRpc.Purpose.AUTH_PENDING,null,null,clock.instant(),authPin.id(),authKey.getPrivate());
        stateProvider.state(pendingQuery).verify(pendingQuery,marketPin,clock.instant());        // 证据客户端只读取真实中央原命令；受控Auth回执不代表真实网络或新业务批准。
        var invAttempt=UUID.randomUUID();var invCaptures=new EnumMap<Domain,UUID>(Domain.class);
        for(var d0:Domain.values())invCaptures.put(d0,UUID.randomUUID());
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        HrHandoffInventoryEvidenceRpc controlled=new HrHandoffInventoryEvidenceRpc(){
        @Override public Reply evidence(Request q){
            q.verify(marketPin,clock.instant());
            assertEquals(pendingTarget,q.target());assertEquals(userKey,q.userRequest());assertEquals(receipt.commandDigest(),q.command());
            assertEquals(HrHandoffInventoryEvidenceRpc.Mode.SOURCE_RECHECK,q.mode());
            if(q.step()==HrHandoffInventoryEvidenceRpc.Step.STATUS)assertEquals(invAttempt,q.attempt());
            else assertEquals(HrHandoffInventoryEvidenceRpc.Step.BEGIN,q.step());
            var current=HrHandoffCommandStateRpc.Query.sign(q.target(),q.userRequest(),q.command(),HrHandoffCommandStateRpc.Purpose.AUTH_PENDING,
                    null,null,clock.instant(),authPin.id(),authKey.getPrivate());
            stateProvider.state(current).verify(current,marketPin,clock.instant());
            calls.incrementAndGet();
            return HrHandoffInventoryEvidenceRpc.Reply.sign(q,invAttempt,HrHandoffInventoryEvidenceRpc.State.COLLECTING,invCaptures,
                    now.getEpochSecond(),0,0,null,null,clock.instant(),authPin.id(),authKey.getPrivate());
        }
        @Override public Observation observe(DomainQuery ignored){throw new AssertionError("中央客户端不是请求域观察者");}
        @Override public Recorded record(DomainRecord ignored){throw new AssertionError("中央客户端不是请求域签名者");}
        };
        var evidenceClient=new MarketingHrInventoryEvidenceClient(recovered,controlled,marketPin,authPin,marketKey.getPrivate(),clock);
        var reply=evidenceClient.begin(pendingTarget,HrHandoffInventoryEvidenceRpc.Mode.SOURCE_RECHECK);
        assertEquals(invAttempt,reply.attempt());
        assertEquals(invCaptures,evidenceClient.status(pendingTarget,HrHandoffInventoryEvidenceRpc.Mode.SOURCE_RECHECK,invAttempt).captures());
        assertThrows(AuthzException.class,()->evidenceClient.begin(pendingTarget,HrHandoffInventoryEvidenceRpc.Mode.PREPARE_RECHECK));
        assertEquals(2,calls.get());
        // 真中央原账本+四端受控状态：首次响应丢失只观察原capture，前一域实际完成方可下一域。
        var sourceCursor=new java.util.concurrent.atomic.AtomicInteger(0);
        var completeProof=new java.util.concurrent.atomic.AtomicBoolean(false);
        HrHandoffInventoryEvidenceRpc controlledProgress=new HrHandoffInventoryEvidenceRpc(){
            @Override public Reply evidence(Request q){
                q.verify(marketPin,clock.instant());
                assertEquals(pendingTarget,q.target());assertEquals(userKey,q.userRequest());assertEquals(receipt.commandDigest(),q.command());
                var check=HrHandoffCommandStateRpc.Query.sign(q.target(),q.userRequest(),q.command(),HrHandoffCommandStateRpc.Purpose.AUTH_PENDING,null,null,
                        clock.instant(),authPin.id(),authKey.getPrivate());
                stateProvider.state(check).verify(check,marketPin,clock.instant());
                int f=sourceCursor.get();
                var stage=completeProof.get()?State.VERIFIED:f==Family.values().length?State.READY:State.COLLECTING;
                return Reply.sign(q,invAttempt,stage,invCaptures,now.getEpochSecond(),f,0,stage==State.VERIFIED?pendingTarget.manifestDigest():null,
                        null,clock.instant(),authPin.id(),authKey.getPrivate());
            }
            @Override public Observation observe(DomainQuery ignored){throw new AssertionError("受控源不替域直接提交");}
            @Override public Recorded record(DomainRecord ignored){throw new AssertionError("受控源不替域直接提交");}
        };
        var originalClient=new MarketingHrInventoryEvidenceClient(recovered,controlledProgress,marketPin,authPin,marketKey.getPrivate(),clock);
        var taskStates=new EnumMap<Domain,HrHandoffDomainSnapshotTaskRpc.State>(Domain.class);
        var taskStarts=new EnumMap<Domain,Integer>(Domain.class);var taskRoots=new EnumMap<Domain,String>(emptyRoots);
        var taskPorts=new EnumMap<Domain,HrHandoffDomainSnapshotTaskRpc>(Domain.class);
        for(var sourceDomain:Domain.values()){
            taskStates.put(sourceDomain,HrHandoffDomainSnapshotTaskRpc.State.NOT_ACCEPTED);taskStarts.put(sourceDomain,0);
            taskPorts.put(sourceDomain,new HrHandoffDomainSnapshotTaskRpc(){
                @Override public View start(Start q){
                    q.verify(sourceDomain,marketPin,authPin,clock.instant());assertEquals(invCaptures.get(sourceDomain),q.key().capture());
                    assertEquals(HrHandoffDomainSnapshotTaskRpc.State.NOT_ACCEPTED,taskStates.get(sourceDomain));
                    taskStarts.put(sourceDomain,taskStarts.get(sourceDomain)+1);
                    taskStates.put(sourceDomain,HrHandoffDomainSnapshotTaskRpc.State.RUNNING);
                    if(sourceDomain==Domain.CUSTOMER)return null; // 受控确实受理、原响应丢失
                    return View.sign(q,HrHandoffDomainSnapshotTaskRpc.State.RUNNING,null,0,null,clock.instant(),domains.get(sourceDomain).id(),domainKeys.get(sourceDomain).getPrivate());
                }
                @Override public View status(Query q){
                    q.verify(sourceDomain,marketPin,clock.instant());assertEquals(invAttempt,q.key().attempt());assertEquals(invCaptures.get(sourceDomain),q.key().capture());
                    var stage=taskStates.get(sourceDomain);
                    return View.sign(q,stage,stage==HrHandoffDomainSnapshotTaskRpc.State.CAPTURED?taskRoots.get(sourceDomain):null,
                            stage==HrHandoffDomainSnapshotTaskRpc.State.CAPTURED?1:0,null,clock.instant(),domains.get(sourceDomain).id(),domainKeys.get(sourceDomain).getPrivate());
                }
            });
        }
        var sourceCoordinator=new MarketingHrBackgroundSourceCoordinator(recovered,originalClient,
                new MarketingHrDomainSnapshotClient(taskPorts,domains,marketPin,authPin,marketKey.getPrivate(),clock));
        var mode=HrHandoffInventoryEvidenceRpc.Mode.SOURCE_RECHECK;
        assertThrows(AuthzException.class,()->sourceCoordinator.advanceSource(pendingTarget,mode));
        assertEquals(1,taskStarts.get(Domain.CUSTOMER));
        for(var sourceDomain:Domain.values()){
            var working=sourceCoordinator.advanceSource(pendingTarget,mode);
            assertEquals(MarketingHrBackgroundSourceCoordinator.Stage.SOURCE_IN_PROGRESS,working.stage());
            assertEquals(sourceDomain,working.active());assertEquals(1,taskStarts.get(sourceDomain));
            taskStates.put(sourceDomain,HrHandoffDomainSnapshotTaskRpc.State.CAPTURED);
            sourceCursor.set(Arrays.stream(Family.values()).filter(f->f.domain()==sourceDomain).mapToInt(Family::ordinal).max().orElseThrow()+1);
        }
        assertEquals(MarketingHrBackgroundSourceCoordinator.Stage.SOURCE_IN_PROGRESS,sourceCoordinator.advanceSource(pendingTarget,mode).stage());
        completeProof.set(true);
        var checkedSources=sourceCoordinator.advanceSource(pendingTarget,mode);
        assertEquals(MarketingHrBackgroundSourceCoordinator.Stage.SOURCE_VERIFIED,checkedSources.stage());
        assertEquals(pendingTarget.manifestDigest(),checkedSources.verifiedRoot());
        assertEquals(4,taskStarts.values().stream().mapToInt(Integer::intValue).sum());
        assertEquals(MarketingHrCaseLedger.Phase.ACCEPTED,recovered.current(pendingTarget).phase());
        assertNull(recovered.action(pendingTarget,Action.INDEPENDENT_REVIEW));assertTrue(recovered.receipts(pendingTarget,e).isEmpty());
        taskRoots.put(Domain.AGENT,digest("controlled-changed-root"));
        assertEquals(MarketingHrBackgroundSourceCoordinator.Stage.SOURCE_STALE,sourceCoordinator.advanceSource(pendingTarget,mode).stage());
        System.out.println("HR_CENTRAL_FOUR_SOURCE_TASKS_EXACT_CURSOR_UNKNOWN_STATUS_NO_REPLAY_NO_APPROVAL_OK");
        var approvedQuery=HrHandoffCommandStateRpc.Query.sign(pendingTarget,userKey,receipt.commandDigest(),
                HrHandoffCommandStateRpc.Purpose.AUTH_APPROVED,null,null,clock.instant(),authPin.id(),authKey.getPrivate());
        assertThrows(AuthzException.class,()->stateProvider.state(approvedQuery));
        var partial=digest("controlled-original-partial-reference");
        var earlyRelease=HrHandoffCommandStateRpc.Query.sign(pendingTarget,userKey,receipt.commandDigest(),
                HrHandoffCommandStateRpc.Purpose.RELEASE_PARTIAL,Domain.CUSTOMER,partial,clock.instant(),domains.get(Domain.CUSTOMER).id(),domainKeys.get(Domain.CUSTOMER).getPrivate());
        assertThrows(AuthzException.class,()->stateProvider.state(earlyRelease));
        var currentQ=HrHandoffInventoryEvidenceRpc.Request.sign(pendingTarget,userKey,receipt.commandDigest(),HrHandoffInventoryEvidenceRpc.Mode.SOURCE_RECHECK,
                HrHandoffInventoryEvidenceRpc.Step.BEGIN,null,null,null,clock.instant(),marketPin.id(),marketKey.getPrivate());
        var currentOk=HrHandoffInventoryEvidenceRpc.CurrentView.sign(currentQ,HrHandoffInventoryEvidenceRpc.CurrentState.CURRENT,null,clock.instant(),authPin.id(),authKey.getPrivate());
        assertFalse(recovered.recordCurrentInvalidation(currentQ,currentOk,marketPin,authPin,clock));
        var revoked=HrHandoffInventoryEvidenceRpc.CurrentView.sign(currentQ,HrHandoffInventoryEvidenceRpc.CurrentState.PERMISSION_WITHDRAWN,
                MarketingHandoffOperations.FINALIZE,clock.instant(),authPin.id(),authKey.getPrivate());
        var wrongCurrentQ=HrHandoffInventoryEvidenceRpc.Request.sign(pendingTarget,UUID.randomUUID(),receipt.commandDigest(),HrHandoffInventoryEvidenceRpc.Mode.SOURCE_RECHECK,
                HrHandoffInventoryEvidenceRpc.Step.BEGIN,null,null,null,clock.instant(),marketPin.id(),marketKey.getPrivate());
        assertThrows(AuthzException.class,()->recovered.recordCurrentInvalidation(wrongCurrentQ,revoked,marketPin,authPin,clock));
        assertTrue(recovered.recordCurrentInvalidation(currentQ,revoked,marketPin,authPin,clock));
        assertEquals(MarketingHandoffOperations.FINALIZE,jdbc.queryForObject("SELECT withdrawn_permission FROM marketing_hr_case_review_pending WHERE case_ref=?",
                String.class,pendingTarget.source().caseRef().toString()));
        assertEquals("PERMISSION_WITHDRAWN",jdbc.queryForObject("SELECT invalidated_reason FROM marketing_hr_case_review_pending WHERE case_ref=?",
                String.class,pendingTarget.source().caseRef().toString()));
        assertEquals(MarketingHrCaseLedger.Phase.STALE,recovered.current(pendingTarget).phase());
        assertEquals(MarketingHrCaseLedger.PendingStatus.AUTH_INVALIDATED,recovered.pendingReview(pendingTarget).status());
        assertThrows(AuthzException.class,()->stateProvider.state(pendingQuery));
        var trueRelease=HrHandoffCommandStateRpc.Query.sign(pendingTarget,userKey,receipt.commandDigest(),
                HrHandoffCommandStateRpc.Purpose.RELEASE_PARTIAL,Domain.CUSTOMER,partial,clock.instant(),domains.get(Domain.CUSTOMER).id(),domainKeys.get(Domain.CUSTOMER).getPrivate());
        var released=stateProvider.state(trueRelease);released.verify(trueRelease,marketPin,clock.instant());
        var unrelated=HrHandoffCommandStateRpc.Query.sign(pendingTarget,userKey,receipt.commandDigest(),
                HrHandoffCommandStateRpc.Purpose.RELEASE_PARTIAL,Domain.CUSTOMER,digest("different-partial"),clock.instant(),domains.get(Domain.CUSTOMER).id(),domainKeys.get(Domain.CUSTOMER).getPrivate());
        assertThrows(AuthzException.class,()->released.verify(unrelated,marketPin,clock.instant()));
        assertThrows(AuthzException.class,()->evidenceClient.status(pendingTarget,HrHandoffInventoryEvidenceRpc.Mode.SOURCE_RECHECK,invAttempt));
        assertEquals(2,calls.get());
        System.out.println("HR_EVIDENCE_CLIENT_ORIGINAL_LEDGER_PENDING_ONLY_NO_NEW_APPROVAL_OK");
        System.out.println("HR_PENDING_STATE_REAL_LEDGER_EXACT_AUTH_QUERY_AND_ONLY_STALE_PARTIAL_RELEASE_OK");
        assertNull(recovered.action(pendingTarget,Action.INDEPENDENT_REVIEW));
        assertThrows(AuthzException.class,()->recovered.recordPendingReview(pendingTarget,203,userKey,accept.digest(),receipt,authPin,clock));
        var refreshed=recovered.archive(separate,111,separateCut);
        assertEquals(2,refreshed.target().version());
        assertEquals(MarketingHrCaseLedger.Phase.FROZEN,refreshed.phase());
        assertNull(recovered.pendingReview(refreshed.target()));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_review_pending",Integer.class));
        System.out.println("HR_PENDING_REVIEW_CENTRAL_EXACT_AUTH_RECEIPT_NO_APPROVED_NO_EFFECT_INVALIDATION_NEW_VERSION_OK");
        // 新原案的真实中央账本：受控Auth签原实际独审短证，真实原接手历史签名不可被另一个经纪的证明替代。
        var third=MarketingHrNativeLibraryFixture.caseFixture(jdbc,301,302).source();
        var thirdCuts=new ArrayList<SourceSeal>();
        var thirdRoots=new EnumMap<Domain,String>(Domain.class);
        for(var d0:Domain.values()){
            var families=Arrays.stream(Family.values()).filter(f->f.domain()==d0)
                    .map(f->{
                        // 受控权威来源分属四域；中央同一案真实贯通329项、含两个超过64项的族。
                        int count=switch(f){case CUSTOMER_PROFILES->262;case MARKETING_MATERIALS->65;
                            case LISTING_APPOINTMENTS_AND_OTHER_WORK,AGENT_RECOVERY_AND_OTHER_WORK->1;default->0;};
                        var members=new ArrayList<Item>();
                        for(int i=1;i<=count;i++)members.add(new Item(String.format("%064x",10000*f.ordinal()+i),digest("third-member:"+f+":"+i)));
                        return new FamilyCut(f,digest("third:"+f.name()),members);
                    }).toList();
            var seal=new SourceSeal(d0,caseKey(third,111),UUID.randomUUID(),families,now.getEpochSecond(),now.plusSeconds(8).getEpochSecond(),domains.get(d0).id(),null);
            thirdCuts.add(seal);thirdRoots.put(d0,seal.stableDigest());
        }
        var thirdTarget=recovered.archive(third,111,new MarketingHrCaseLedger.Cut(HrHandoffAuthorityRpc.manifest(third,111,thirdCuts),thirdRoots)).target();
        var thirdFamilies=thirdCuts.stream().flatMap(c->c.cuts().stream()).toList();
        assertEquals(329,thirdFamilies.stream().mapToInt(f->f.items().size()).sum());
        assertEquals(2,thirdFamilies.stream().filter(f->f.items().size()>64).count());
        var domainPages=new EnumMap<Domain,Integer>(Domain.class);
        for(var namedDomain:Domain.values())domainPages.put(namedDomain,thirdFamilies.stream().filter(f->f.family().domain()==namedDomain)
                .mapToInt(f->Math.max(1,(f.items().size()+HrHandoffJdbcPages.PAGE_SIZE-1)/HrHandoffJdbcPages.PAGE_SIZE)).sum());
        int thirdPageCount=domainPages.values().stream().mapToInt(Integer::intValue).sum();
        assertEquals(24,thirdPageCount);
        long broker=901;long stamp=clock.instant().getEpochSecond();
        java.util.function.Function<UserSeal,UserSeal> signed=u->new UserSeal(u.action(),u.target(),u.request(),u.actor(),u.recipientBroker(),u.originalRequestDigest(),
                u.previousStep(),u.issued(),u.expires(),authPin.id(),com.bkanent.common.security.ServiceIdentityCrypto.encodeSignature(
                com.bkanent.common.security.ServiceIdentityCrypto.sign("bkanent:hr-handoff:completion:v1:auth:"+purposeToken(u.action()),AuthzContract.ALGORITHM,u.bytes(),authKey.getPrivate())));
        var receiveKey=UUID.randomUUID();
        var received=signed.apply(new UserSeal(Action.RECIPIENT_ACCEPT,thirdTarget.binding(),receiveKey,302,broker,digest("actual-accept-ingress"),
                thirdTarget.manifestDigest(),stamp,stamp+8,authPin.id(),null));
        var actualAccept=recovered.recordUser(thirdTarget,Action.RECIPIENT_ACCEPT,302,receiveKey,
                MarketingHrCaseWorkflow.actionDigest(Action.RECIPIENT_ACCEPT,thirdTarget,302,receiveKey,thirdTarget.manifestDigest()),
                MarketingHrCaseWorkflow.authorityWire(received));
        var actualReviewKey=UUID.randomUUID();var actualCommand=digest("third-actual-command");var verifiedAttempt=UUID.randomUUID();
        var pendingReceipt=HrHandoffReviewCommandRpc.IntentReceipt.sign(thirdTarget,actualReviewKey,303,actualAccept.digest(),actualCommand,
                stamp,stamp+30,clock.instant(),authPin.id(),authKey.getPrivate());
        recovered.recordPendingReview(thirdTarget,303,actualReviewKey,actualAccept.digest(),pendingReceipt,authPin,clock);
        var asked=HrHandoffBackgroundReviewRpc.Request.sign(thirdTarget,actualReviewKey,actualCommand,verifiedAttempt,clock.instant(),marketPin.id(),marketKey.getPrivate());
        var wrongBroker=signed.apply(new UserSeal(Action.INDEPENDENT_REVIEW,thirdTarget.binding(),actualReviewKey,303,broker+1,digest("actual-review-ingress"),
                actualAccept.digest(),stamp,stamp+8,authPin.id(),null));
        var wrongReply=HrHandoffBackgroundReviewRpc.Reply.sign(asked,wrongBroker,clock.instant(),authPin.id(),authKey.getPrivate());
        assertThrows(AuthzException.class,()->recovered.completePendingReview(asked,wrongReply,marketPin,authPin,clock));
        assertEquals(MarketingHrCaseLedger.Phase.ACCEPTED,recovered.current(thirdTarget).phase());
        var actualSeal=signed.apply(new UserSeal(Action.INDEPENDENT_REVIEW,thirdTarget.binding(),actualReviewKey,303,broker,digest("actual-review-ingress"),
                actualAccept.digest(),stamp,stamp+8,authPin.id(),null));
        var validReply=HrHandoffBackgroundReviewRpc.Reply.sign(asked,actualSeal,clock.instant(),authPin.id(),authKey.getPrivate());
        assertThrows(AuthzException.class,()->recovered.completePendingReview(asked,validReply,marketPin,authPin,java.time.Clock.fixed(java.time.Instant.ofEpochSecond(stamp+8),java.time.ZoneOffset.UTC)));
        // 实际中央单步任务只在当前真实四域游标、原根和Auth独立原动作证明全部吻合时落原审批。
        var thirdCaptures=new EnumMap<Domain,UUID>(Domain.class);
        for(var domain:Domain.values())thirdCaptures.put(domain,UUID.randomUUID());
        final var sourceStage=new java.util.concurrent.atomic.AtomicReference<>(HrHandoffInventoryEvidenceRpc.State.READY);
        final var activeReadAttempt=new java.util.concurrent.atomic.AtomicReference<>(verifiedAttempt);
        HrHandoffInventoryEvidenceRpc thirdAuthority=new HrHandoffInventoryEvidenceRpc(){
            @Override public Reply evidence(Request q){
                q.verify(marketPin,clock.instant());
                assertEquals(thirdTarget,q.target());assertEquals(actualReviewKey,q.userRequest());assertEquals(actualCommand,q.command());
                var stage=sourceStage.get();
                return Reply.sign(q,activeReadAttempt.get(),stage,thirdCaptures,stamp,Family.values().length,0,
                        stage==State.VERIFIED?thirdTarget.manifestDigest():null,null,clock.instant(),authPin.id(),authKey.getPrivate());
            }
            @Override public Observation observe(DomainQuery ignored){throw new AssertionError("不以中央替业务域盘点");}
            @Override public Recorded record(DomainRecord ignored){throw new AssertionError("不以中央替业务域写页");}
        };
        var thirdPorts=new EnumMap<Domain,HrHandoffDomainSnapshotTaskRpc>(Domain.class);
        for(var domain:Domain.values())thirdPorts.put(domain,new HrHandoffDomainSnapshotTaskRpc(){
            @Override public View start(Start q){throw new AssertionError("已完成原源不可再次开始");}
            @Override public View status(Query q){
                q.verify(domain,marketPin,clock.instant());
                assertEquals(activeReadAttempt.get(),q.key().attempt());assertEquals(thirdCaptures.get(domain),q.key().capture());
                return View.sign(q,HrHandoffDomainSnapshotTaskRpc.State.CAPTURED,thirdRoots.get(domain),domainPages.get(domain),null,clock.instant(),
                        domains.get(domain).id(),domainKeys.get(domain).getPrivate());
            }
        });
        var thirdCoordinator=new MarketingHrBackgroundSourceCoordinator(recovered,
                new MarketingHrInventoryEvidenceClient(recovered,thirdAuthority,marketPin,authPin,marketKey.getPrivate(),clock),
                new MarketingHrDomainSnapshotClient(thirdPorts,domains,marketPin,authPin,marketKey.getPrivate(),clock));
        final var reviewChecks=new java.util.concurrent.atomic.AtomicInteger();
        HrHandoffBackgroundReviewRpc controlledReview=new HrHandoffBackgroundReviewRpc(){
            @Override public Reply reviewed(Request q){
                q.verify(marketPin,clock.instant());assertEquals(thirdTarget,q.target());assertEquals(actualReviewKey,q.userRequest());
                assertEquals(actualCommand,q.command());assertEquals(activeReadAttempt.get(),q.sourceAttempt());
                if(reviewChecks.incrementAndGet()==1){assertEquals(verifiedAttempt,q.sourceAttempt());throw new AuthzException(AuthzErrorCode.EXPIRED);}
                assertNotEquals(verifiedAttempt,q.sourceAttempt());
                return Reply.sign(q,actualSeal,clock.instant(),authPin.id(),authKey.getPrivate());
            }
        };
        var driver=new MarketingHrPendingReviewDriver(recovered,thirdCoordinator,
                new MarketingHrBackgroundReviewClient(recovered,controlledReview,marketPin,authPin,marketKey.getPrivate(),clock),clock);
        assertEquals(MarketingHrPendingReviewDriver.State.SOURCE_IN_PROGRESS,driver.advance(thirdTarget).state());
        assertEquals(0,reviewChecks.get());assertNull(recovered.action(thirdTarget,Action.INDEPENDENT_REVIEW));
        sourceStage.set(HrHandoffInventoryEvidenceRpc.State.VERIFIED);
        var lostWindow=driver.advance(thirdTarget);
        assertEquals(MarketingHrPendingReviewDriver.State.SOURCE_IN_PROGRESS,lostWindow.state());
        assertEquals(AuthzErrorCode.EXPIRED,lostWindow.reason());assertNull(lostWindow.approval());
        assertEquals(MarketingHrCaseLedger.Phase.ACCEPTED,recovered.current(thirdTarget).phase());
        // 此处只模拟Auth真正启动并收齐一个不同的读快照；旧VERIFIED短证不得重签完成。
        activeReadAttempt.set(UUID.randomUUID());
        for(var domain:Domain.values())thirdCaptures.put(domain,UUID.randomUUID());
        sourceStage.set(HrHandoffInventoryEvidenceRpc.State.READY);
        assertEquals(MarketingHrPendingReviewDriver.State.SOURCE_IN_PROGRESS,driver.advance(thirdTarget).state());
        assertEquals(1,reviewChecks.get());assertNull(recovered.action(thirdTarget,Action.INDEPENDENT_REVIEW));
        sourceStage.set(HrHandoffInventoryEvidenceRpc.State.VERIFIED);
        var actualProgress=driver.advance(thirdTarget);
        assertEquals(MarketingHrPendingReviewDriver.State.APPROVED,actualProgress.state());
        var actualDecision=actualProgress.approval();
        assertEquals(2,reviewChecks.get());
        assertThrows(AuthzException.class,()->driver.advance(thirdTarget));
        assertEquals(2,reviewChecks.get());
        System.out.println("HR_PENDING_REVIEW_DRIVER_FOUR_CURRENT_SOURCE_STATUS_STALE_SHORT_WINDOW_NO_WRITE_AND_ORIGINAL_APPROVAL_OK");
        assertEquals(actualReviewKey,actualDecision.request());assertEquals(303,actualDecision.actor());
        assertEquals(MarketingHrCaseLedger.Phase.APPROVED,recovered.current(thirdTarget).phase());
        assertEquals(MarketingHrCaseLedger.PendingStatus.VERIFIED,recovered.pendingReview(thirdTarget).status());
        assertTrue(scanned(recovered,thirdTarget.source().caseRef(),true));
        assertFalse(scanned(recovered,thirdTarget.source().caseRef(),false));
        assertThrows(AuthzException.class,()->recovered.invalidateApprovedExecution(thirdTarget,UUID.randomUUID(),actualCommand,MarketingHrCaseLedger.PendingStatus.AUTH_INVALIDATED));
        assertThrows(AuthzException.class,()->recovered.invalidateApprovedExecution(thirdTarget,actualReviewKey,digest("wrong"),MarketingHrCaseLedger.PendingStatus.STALE));
        assertEquals(MarketingHrCaseWorkflow.authorityWire(actualSeal),recovered.storedAuthority(thirdTarget,Action.INDEPENDENT_REVIEW));
        assertEquals(actualAccept,recovered.action(thirdTarget,Action.RECIPIENT_ACCEPT));
        assertTrue(recovered.receipts(thirdTarget,Effect.PREPARED_NO_EFFECT).isEmpty());
        assertTrue(recovered.receipts(thirdTarget,Effect.EFFECTIVE).isEmpty());
        assertThrows(AuthzException.class,()->recovered.completePendingReview(asked,validReply,marketPin,authPin,clock));
        var exactApproved=HrHandoffCommandStateRpc.Query.sign(thirdTarget,actualReviewKey,actualCommand,HrHandoffCommandStateRpc.Purpose.AUTH_APPROVED,
                null,null,clock.instant(),authPin.id(),authKey.getPrivate());
        var state=stateProvider.state(exactApproved);state.verify(exactApproved,marketPin,clock.instant());
        assertEquals(actualDecision.digest(),state.approval());
        System.out.println("HR_ORIGINAL_BACKGROUND_REVIEW_ACTUAL_LEDGER_ATOMIC_APPROVED_NO_PREPARE_NO_EFFECT_OK");
        // 真中央账本，四个域的局部效果为明示受控对手：丢失首次受理响应后只回查同原页，历史签名持久化不续旧票。
        activeReadAttempt.set(UUID.randomUUID());
        for(var domain:Domain.values())thirdCaptures.put(domain,UUID.randomUUID());
        var originalWrites=new java.util.concurrent.atomic.AtomicInteger();
        var heldPages=new java.util.HashMap<String,HrHandoffDomainPreparePageHandler.LocalReceipt>();
        var domainPorts=new EnumMap<Domain,HrHandoffDomainPreparePageRpc>(Domain.class);
        var allowed=new java.util.concurrent.atomic.AtomicBoolean(true);
        HrHandoffBatchPrepareRpc prepareAuthority=q->{
            q.verify(marketPin,clock.instant());
            var check=HrHandoffCommandStateRpc.Query.sign(q.target(),q.originalRequest(),q.command(),HrHandoffCommandStateRpc.Purpose.AUTH_APPROVED,
                    null,null,clock.instant(),authPin.id(),authKey.getPrivate());
            var original=stateProvider.state(check);original.verify(check,marketPin,clock.instant());
            assertEquals(thirdTarget,q.target());assertEquals(actualDecision.digest(),q.approval());assertEquals(activeReadAttempt.get(),q.attempt());
            if(!allowed.get())throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            return HrHandoffBatchPrepareRpc.Reply.sign(q,thirdCaptures.get(q.domain()),thirdRoots.get(q.domain()),broker,
                    stamp+30,clock.instant(),authPin.id(),authKey.getPrivate());
        };
        for(var d0:Domain.values()){
            var local=new HrHandoffDomainPreparePageHandler(d0,marketPin,authPin,domains.get(d0),domainKeys.get(d0).getPrivate(),clock,
                    (q,p)->heldPages.get(q.page().digest()),(q,p)->{
                assertFalse(heldPages.containsKey(q.page().digest()));originalWrites.incrementAndGet();
                var page=q.page();boolean last=page.last()&&(page.family().ordinal()+1==Family.values().length||Family.values()[page.family().ordinal()+1].domain()!=d0);
                var localReceipt=new HrHandoffDomainPreparePageHandler.LocalReceipt(digest("actual-local-scope:"+d0),
                        digest("actual-local-receipt:"+page.digest()),page.items().size(),last);
                heldPages.put(page.digest(),localReceipt);return localReceipt;
            });
            domainPorts.put(d0,new HrHandoffDomainPreparePageRpc(){
                public HrHandoffDomainPreparePageRpc.View observe(HrHandoffDomainPreparePageRpc.Command q){return local.observe(q);}
                public HrHandoffDomainPreparePageRpc.View prepare(HrHandoffDomainPreparePageRpc.Command q){
                    var v=local.prepare(q);return originalWrites.get()==1?null:v;
                }
            });
        }
        var pageClient=new MarketingHrDomainPreparePageClient(prepareAuthority,domainPorts,domains,marketPin,authPin,marketKey.getPrivate(),clock);
        var paged=new MarketingHrPagedPreparationDriver(recovered,thirdCoordinator,pageClient);
        assertThrows(AuthzException.class,()->paged.advance(thirdTarget));
        assertEquals(1,originalWrites.get());
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_batch_progress WHERE case_ref=?",Integer.class,thirdTarget.source().caseRef().toString()));
        var coldLedger=new MarketingHrCaseLedger(jdbc,thirdTarget.source().company());
        var coldPages=new MarketingHrPagedPreparationDriver(coldLedger,thirdCoordinator,pageClient);
        assertEquals(MarketingHrPagedPreparationDriver.Stage.PAGE_RECORDED,coldPages.advance(thirdTarget).stage());
        assertEquals(1,originalWrites.get()); // 权威域已持久原键，未再次办理
        allowed.set(false);
        assertThrows(AuthzException.class,()->coldPages.advance(thirdTarget)); // 当前授权撤回不能借旧页继续
        assertEquals(1,originalWrites.get());
        allowed.set(true);
        for(int i=1;i<thirdPageCount;i++)assertEquals(MarketingHrPagedPreparationDriver.Stage.PAGE_RECORDED,coldPages.advance(thirdTarget).stage());
        assertEquals(MarketingHrPagedPreparationDriver.Stage.ALL_LOCAL_PAGES_RECORDED,coldPages.advance(thirdTarget).stage());
        assertEquals(thirdPageCount,originalWrites.get());
        assertEquals(329,heldPages.values().stream().mapToInt(HrHandoffDomainPreparePageHandler.LocalReceipt::count).sum());
        assertEquals(thirdPageCount,jdbc.queryForObject("""
                SELECT COUNT(*) FROM marketing_hr_case_batch_progress WHERE case_ref=? AND partial_ref IS NOT NULL
                  AND request_evidence IS NOT NULL AND domain_evidence IS NOT NULL AND verified_epoch IS NOT NULL
                """,Integer.class,thirdTarget.source().caseRef().toString()));
        assertTrue(coldLedger.receipts(thirdTarget,Effect.PREPARED_NO_EFFECT).isEmpty());
        assertTrue(coldLedger.receipts(thirdTarget,Effect.EFFECTIVE).isEmpty());
        assertEquals(MarketingHrCaseLedger.Phase.APPROVED,coldLedger.current(thirdTarget).phase());
        System.out.println("HR_REAL_CENTRAL_SIGNED_LOCAL_PAGE_RECEIPTS_READBACK_NO_REPLAY_CURRENT_AUTH_NO_PARENT_OK");
        var originalPreparationAttempt=activeReadAttempt.get();
        var originalPreparationCaptures=Map.copyOf(thirdCaptures);
        activeReadAttempt.set(UUID.randomUUID());
        for(var domain:Domain.values())thirdCaptures.put(domain,UUID.randomUUID());
        var finalWrites=new java.util.concurrent.atomic.AtomicInteger();
        var finalRows=new java.util.HashMap<String,HrHandoffFinalPageJournal.Result>();
        var finalPorts=new EnumMap<Domain,HrHandoffDomainFinalPageRpc>(Domain.class);
        HrHandoffFinalPreparePageRpc finalAuthority=q->{
            q.verify(marketPin,clock.instant());
            assertEquals(originalPreparationAttempt,q.preparedAttempt());assertEquals(activeReadAttempt.get(),q.finalAttempt());
            var check=HrHandoffCommandStateRpc.Query.sign(q.target(),q.originalRequest(),q.command(),HrHandoffCommandStateRpc.Purpose.AUTH_APPROVED,
                    null,null,clock.instant(),authPin.id(),authKey.getPrivate());
            var original=stateProvider.state(check);original.verify(check,marketPin,clock.instant());
            if(!allowed.get())throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            return HrHandoffFinalPreparePageRpc.Reply.sign(q,originalPreparationCaptures.get(q.domain()),thirdCaptures.get(q.domain()),
                    thirdRoots.get(q.domain()),broker,stamp+30,clock.instant(),authPin.id(),authKey.getPrivate());
        };
        for(var d0:Domain.values()){
            var local=new HrHandoffDomainFinalPageHandler(d0,marketPin,authPin,domains.get(d0),domainKeys.get(d0).getPrivate(),clock,
                    (q,p)->finalRows.get(q.page().digest()),(q,p)->{
                assertFalse(finalRows.containsKey(q.page().digest()));finalWrites.incrementAndGet();
                var page=q.page();var original=heldPages.get(page.digest());assertNotNull(original);assertEquals(original.partialRef(),q.partialRef());
                boolean last=page.last()&&(page.family().ordinal()+1==Family.values().length||Family.values()[page.family().ordinal()+1].domain()!=d0);
                var recordedFinal=new HrHandoffFinalPageJournal.Result(q.partialRef(),page.digest(),digest("controlled-final:"+page.digest()),page.items().size(),
                        last?digest("controlled-final-domain:"+d0):null);
                finalRows.put(page.digest(),recordedFinal);return recordedFinal;
            });
            finalPorts.put(d0,new HrHandoffDomainFinalPageRpc(){
                public HrHandoffDomainFinalPageRpc.View observe(HrHandoffDomainFinalPageRpc.Command q){return local.observe(q);}
                public HrHandoffDomainFinalPageRpc.View finalizePage(HrHandoffDomainFinalPageRpc.Command q){
                    var v=local.finalizePage(q);return finalWrites.get()==1?null:v;
                }
            });
        }
        var finalClient=new MarketingHrDomainFinalPageClient(finalAuthority,finalPorts,domains,marketPin,authPin,marketKey.getPrivate(),clock);
        var finalDriver=new MarketingHrPagedFinalDriver(coldLedger,thirdCoordinator,finalClient);
        assertThrows(AuthzException.class,()->finalDriver.advance(thirdTarget));
        assertEquals(1,finalWrites.get());
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_final_progress",Integer.class));
        var coldFinalLedger=new MarketingHrCaseLedger(jdbc,thirdTarget.source().company());
        var coldFinalDriver=new MarketingHrPagedFinalDriver(coldFinalLedger,thirdCoordinator,finalClient);
        var firstFinalProgress=coldFinalDriver.advance(thirdTarget);
        assertEquals(MarketingHrPagedFinalDriver.Stage.FINAL_PAGE_RECORDED,firstFinalProgress.stage());
        assertEquals(1,finalWrites.get());assertTrue(firstFinalProgress.actualAggregates().isEmpty());
        allowed.set(false);
        assertThrows(AuthzException.class,()->coldFinalDriver.advance(thirdTarget));assertEquals(1,finalWrites.get());
        allowed.set(true);
        for(int i=1;i<thirdPageCount;i++)assertEquals(MarketingHrPagedFinalDriver.Stage.FINAL_PAGE_RECORDED,coldFinalDriver.advance(thirdTarget).stage());
        var finalReady=coldFinalDriver.advance(thirdTarget);
        assertEquals(MarketingHrPagedFinalDriver.Stage.ALL_DOMAINS_FINAL_NO_EFFECT,finalReady.stage());
        assertEquals(4,finalReady.actualAggregates().size());assertEquals(thirdPageCount,finalWrites.get());
        assertEquals(thirdPageCount,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_final_progress",Integer.class));
        for(var d0:Domain.values())assertEquals(digest("controlled-final-domain:"+d0),finalReady.actualAggregates().get(d0));
        assertTrue(coldFinalLedger.receipts(thirdTarget,Effect.PREPARED_NO_EFFECT).isEmpty());
        assertTrue(coldFinalLedger.receipts(thirdTarget,Effect.EFFECTIVE).isEmpty());
        assertEquals(MarketingHrCaseLedger.Phase.APPROVED,coldFinalLedger.current(thirdTarget).phase());
        System.out.println("HR_REAL_CENTRAL_FOUR_DOMAIN_FINAL_SIGNED_RECEIPTS_SAME_PAGE_READBACK_CURRENT_AUTH_NO_ACTIVATE_OK");
        // 真中央同案锁事务：独立Auth和本域并发围栏是受控对手，不能宣称真实业务生效。
        UUID commitAttempt=UUID.randomUUID();
        HrHandoffFinalActivateRpc controlledActivation=q->{
            q.verify(marketPin,clock.instant());
            assertEquals(thirdTarget,q.target());assertEquals(actualDecision.digest(),q.approval());assertEquals(actualReviewKey,q.originalRequest());
            assertEquals(originalPreparationAttempt,q.preparedAttempt());assertEquals(activeReadAttempt.get(),q.finalAttempt());assertEquals(commitAttempt,q.commitAttempt());
            for(var d0:Domain.values())assertEquals(finalReady.actualAggregates().get(d0),q.domains().get(d0).view().preparedReceipt());
            // 受控Auth在正式提交时签本次短证，不续用原审批时点；仍是同原命令、原截止与8秒窗口。
            long activateAt=clock.instant().getEpochSecond();
            assertTrue(activateAt<stamp+30);
            var u=signed.apply(new UserSeal(Action.ACTIVATE,thirdTarget.binding(),HrHandoffAuthorityRpc.activationKey(thirdTarget,actualReviewKey),
                    actualDecision.actor(),broker,actualSeal.originalRequestDigest(),q.fence(),activateAt,Math.min(activateAt+8,stamp+30),authPin.id(),null));
            return HrHandoffFinalActivateRpc.Reply.sign(q,u,clock.instant(),authPin.id(),authKey.getPrivate());
        };
        var activationClient=new MarketingHrPagedActivationClient(coldFinalLedger,controlledActivation,marketPin,authPin,domains,marketKey.getPrivate(),clock);
        var granted=activationClient.authorize(thirdTarget,actualSeal,commitAttempt);
        assertThrows(AuthzException.class,()->activationClient.commit(granted,MarketingHrCaseWorkflow.ActivationFence.NONE));
        var lockObserved=new java.util.concurrent.atomic.AtomicInteger();
        var verifiedFence=new java.util.concurrent.atomic.AtomicBoolean(false);
        var exactFence=new MarketingHrCaseWorkflow.ActivationFence(()->{
            assertTrue(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());lockObserved.incrementAndGet();
        },()->{
            assertTrue(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            if(!verifiedFence.get())throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
        });
        assertThrows(AuthzException.class,()->activationClient.commit(granted,exactFence));
        assertEquals(1,lockObserved.get());assertTrue(coldFinalLedger.receipts(thirdTarget,Effect.PREPARED_NO_EFFECT).isEmpty());
        assertNull(coldFinalLedger.action(thirdTarget,Action.ACTIVATE));assertEquals(MarketingHrCaseLedger.Phase.APPROVED,coldFinalLedger.current(thirdTarget).phase());
        var committedDomain=Domain.CUSTOMER;
        String actualPartial=granted.request().domains().get(committedDomain).view().partialRef();
        var premature=HrHandoffCommandStateRpc.Query.sign(thirdTarget,actualReviewKey,actualCommand,HrHandoffCommandStateRpc.Purpose.COMMITTED_EFFECT,
                committedDomain,actualPartial,clock.instant(),domains.get(committedDomain).id(),domainKeys.get(committedDomain).getPrivate());
        assertThrows(AuthzException.class,()->stateProvider.state(premature));
        verifiedFence.set(true);
        var activated=activationClient.commit(granted,exactFence);
        assertEquals(2,lockObserved.get());assertEquals(HrHandoffAuthorityRpc.activationKey(thirdTarget,actualReviewKey),activated.request());
        assertEquals(MarketingHrCaseLedger.Phase.APPLYING,coldFinalLedger.current(thirdTarget).phase());
        assertEquals(finalReady.actualAggregates(),coldFinalLedger.receipts(thirdTarget,Effect.PREPARED_NO_EFFECT));
        assertTrue(coldFinalLedger.receipts(thirdTarget,Effect.EFFECTIVE).isEmpty());
        assertEquals(MarketingHrCaseWorkflow.authorityWire(granted.reply().activation()),coldFinalLedger.storedAuthority(thirdTarget,Action.ACTIVATE));
        assertEquals(activated,coldFinalLedger.action(thirdTarget,Action.ACTIVATE));
        assertThrows(AuthzException.class,()->activationClient.commit(granted,exactFence));
        assertThrows(AuthzException.class,()->stateProvider.state(HrHandoffCommandStateRpc.Query.sign(thirdTarget,actualReviewKey,actualCommand,
                HrHandoffCommandStateRpc.Purpose.RELEASE_PARTIAL,Domain.CUSTOMER,digest("controlled-partial-scope"),clock.instant(),
                domains.get(Domain.CUSTOMER).id(),domainKeys.get(Domain.CUSTOMER).getPrivate())));
        System.out.println("HR_REAL_CENTRAL_ATOMIC_ACTIVATE_WITH_REQUIRED_CONTROLLED_FENCE_NO_EFFECT_NO_RELEASE_NO_DUPLICATE_OK");
        // 实际已提交原案的历史人短票已过期；只让域观察已提交事实，不重新授人权限。
        var lateClock=java.time.Clock.fixed(java.time.Instant.ofEpochSecond(stamp+31),java.time.ZoneOffset.UTC);
        var lateState=MarketingHrCommandStateConfiguration.provider(coldFinalLedger,authPin,domains,marketPin.id(),marketKey.getPrivate(),lateClock);
        var committedQuery=HrHandoffCommandStateRpc.Query.sign(thirdTarget,actualReviewKey,actualCommand,HrHandoffCommandStateRpc.Purpose.COMMITTED_EFFECT,
                committedDomain,actualPartial,lateClock.instant(),domains.get(committedDomain).id(),domainKeys.get(committedDomain).getPrivate());
        var committedTruth=lateState.state(committedQuery);committedTruth.verify(committedQuery,marketPin,lateClock.instant());
        assertEquals(actualDecision.digest(),committedTruth.approval());
        var wrongPartial=HrHandoffCommandStateRpc.Query.sign(thirdTarget,actualReviewKey,actualCommand,HrHandoffCommandStateRpc.Purpose.COMMITTED_EFFECT,
                committedDomain,digest("wrong-partial"),lateClock.instant(),domains.get(committedDomain).id(),domainKeys.get(committedDomain).getPrivate());
        assertThrows(AuthzException.class,()->lateState.state(wrongPartial));
        var page=HrHandoffBatchPlan.fromFrozenManifest(thirdTarget,coldFinalLedger.current(thirdTarget).manifest()).first(committedDomain);
        var committedPage=HrHandoffCommittedPageRpc.Command.sign(HrHandoffCommittedPageRpc.Mode.APPLY,thirdTarget,actualCommand,actualDecision.digest(),
                received,actualSeal,granted.reply().activation(),finalReady.actualAggregates(),committedDomain,thirdRoots.get(committedDomain),actualPartial,
                activeReadAttempt.get(),page,lateClock.instant(),marketPin.id(),marketKey.getPrivate());
        committedPage.verify(HrHandoffCommittedPageRpc.Mode.APPLY,committedDomain,marketPin,authPin,lateClock.instant());
        assertThrows(AuthzException.class,()->committedPage.verify(HrHandoffCommittedPageRpc.Mode.OBSERVE,committedDomain,marketPin,authPin,lateClock.instant()));
        assertEquals(MarketingHrCaseLedger.Phase.APPLYING,coldFinalLedger.current(thirdTarget).phase());
        assertTrue(coldFinalLedger.receipts(thirdTarget,Effect.EFFECTIVE).isEmpty());
        System.out.println("HR_REAL_CENTRAL_COMMITTED_DOMAIN_EXACT_SCOPE_AFTER_ORIGINAL_EXPIRY_NO_NEW_AUTH_OR_EFFECT_OK");
        var localResults=new HashMap<String,HrHandoffCommittedPageHandler.LocalResult>();var effectWrites=new java.util.concurrent.atomic.AtomicInteger();
        var effectPorts=new EnumMap<Domain,HrHandoffCommittedPageRpc>(Domain.class);
        var listingAvailable=new java.util.concurrent.atomic.AtomicBoolean(true);
        for(var d0:Domain.values()){
            var domainHandler=new HrHandoffCommittedPageHandler(d0,marketPin,authPin,domains.get(d0),domainKeys.get(d0).getPrivate(),lateClock,lateState,
                    (q,current)->localResults.get(q.page().digest()),(q,current)->{
                current.run();assertFalse(localResults.containsKey(q.page().digest()));
                var p0=q.page();boolean end=p0.last()&&(p0.family().ordinal()+1==Family.values().length||Family.values()[p0.family().ordinal()+1].domain()!=d0);
                var result=new HrHandoffCommittedPageHandler.LocalResult(digest("controlled-original-effective:"+p0.digest()),p0.items().size(),
                        end?digest("controlled-real-domain-effect-receipt:"+d0):null);
                localResults.put(p0.digest(),result);effectWrites.incrementAndGet();return result;
            });
            effectPorts.put(d0,new HrHandoffCommittedPageRpc(){
                public View observe(Command q){
                    if(d0==Domain.LISTING&&!listingAvailable.get())throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                    return domainHandler.observe(q);
                }
                public View apply(Command q){
                    // 域不可用时连观察都未获确认，不允许把未知认作空项或重发原操作。
                    assertTrue(d0!=Domain.LISTING||listingAvailable.get());
                    var v=domainHandler.apply(q);return effectWrites.get()==1?null:v;
                }
            });
        }
        int actionCount=jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_user_action WHERE case_ref=?",Integer.class,thirdTarget.source().caseRef().toString());
        var committedDriver=new MarketingHrPagedCommittedDriver(coldFinalLedger,effectPorts,domains,marketPin,authPin,marketKey.getPrivate(),lateClock);
        assertThrows(AuthzException.class,()->committedDriver.advance(thirdTarget));assertEquals(1,effectWrites.get());
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_committed_progress",Integer.class));
        var committedCold=new MarketingHrPagedCommittedDriver(new MarketingHrCaseLedger(jdbc,thirdTarget.source().company()),effectPorts,domains,marketPin,authPin,marketKey.getPrivate(),lateClock);
        assertEquals(MarketingHrPagedCommittedDriver.Stage.PAGE_RECORDED,committedCold.advance(thirdTarget).stage());assertEquals(1,effectWrites.get());
        // Customer真实中央回执已入账后，下一域暂不可用；原已完成域、原审批及回执不得重做或当作全案办结。
        int pagesRecorded=1;
        while(!coldFinalLedger.receipts(thirdTarget,Effect.EFFECTIVE).containsKey(Domain.CUSTOMER)){
            assertTrue(pagesRecorded<thirdPageCount);
            assertEquals(Domain.CUSTOMER,committedCold.advance(thirdTarget).active());
            pagesRecorded++;
        }
        var completedCustomer=Map.copyOf(coldFinalLedger.receipts(thirdTarget,Effect.EFFECTIVE));
        assertEquals(Set.of(Domain.CUSTOMER),completedCustomer.keySet());
        int beforeUnavailable=effectWrites.get();
        int beforeJournal=jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_committed_progress",Integer.class);
        var beforeActions=jdbc.queryForList("SELECT * FROM marketing_hr_case_user_action WHERE case_ref=? ORDER BY action_name",thirdTarget.source().caseRef().toString());
        listingAvailable.set(false);
        assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,assertThrows(AuthzException.class,()->committedCold.advance(thirdTarget)).code());
        var interruptedLedger=new MarketingHrCaseLedger(jdbc,thirdTarget.source().company());
        assertEquals(MarketingHrCaseLedger.Phase.APPLYING,interruptedLedger.current(thirdTarget).phase());
        assertEquals(completedCustomer,interruptedLedger.receipts(thirdTarget,Effect.EFFECTIVE));
        assertEquals(beforeUnavailable,effectWrites.get());
        assertEquals(beforeJournal,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_committed_progress",Integer.class));
        assertTrue(beforeActions.equals(jdbc.queryForList("SELECT * FROM marketing_hr_case_user_action WHERE case_ref=? ORDER BY action_name",thirdTarget.source().caseRef().toString())), "原人动作记录所有字段必须不变");
        assertFalse(interruptedLedger.effectiveFor(thirdTarget,Domain.CUSTOMER,completedCustomer.get(Domain.CUSTOMER)));
        assertTrue(scanned(interruptedLedger,thirdTarget.source().caseRef(),true));
        var resumed=new MarketingHrPagedCommittedDriver(interruptedLedger,effectPorts,domains,marketPin,authPin,marketKey.getPrivate(),lateClock);
        listingAvailable.set(true);
        assertEquals(Domain.LISTING,resumed.advance(thirdTarget).active());
        pagesRecorded++;
        assertEquals(beforeUnavailable+1,effectWrites.get());
        assertEquals(completedCustomer.get(Domain.CUSTOMER),interruptedLedger.receipts(thirdTarget,Effect.EFFECTIVE).get(Domain.CUSTOMER));
        for(int i=pagesRecorded;i<thirdPageCount;i++){
            assertEquals(MarketingHrPagedCommittedDriver.Stage.PAGE_RECORDED,resumed.advance(thirdTarget).stage());
            if(i+1<thirdPageCount)assertEquals(MarketingHrCaseLedger.Phase.APPLYING,coldFinalLedger.current(thirdTarget).phase());
        }
        assertTrue(beforeActions.equals(jdbc.queryForList("SELECT * FROM marketing_hr_case_user_action WHERE case_ref=? ORDER BY action_name",thirdTarget.source().caseRef().toString())), "原人动作记录所有字段必须不变");
        System.out.println("HR112_CENTRAL_REAL_RECEIPT_DOMAIN_UNAVAILABLE_COLD_RESUME_ORIGINAL_ONLY_NO_DUPLICATE_OK");
        assertEquals(MarketingHrPagedCommittedDriver.Stage.COMPLETE,committedCold.advance(thirdTarget).stage());
        assertEquals(MarketingHrPagedCommittedDriver.Stage.COMPLETE,committedCold.advance(thirdTarget).stage());
        assertEquals(thirdPageCount,effectWrites.get());
        assertEquals(329,localResults.values().stream().mapToInt(HrHandoffCommittedPageHandler.LocalResult::count).sum());
        assertEquals(thirdPageCount,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_committed_progress",Integer.class));
        assertEquals(actionCount,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_case_user_action WHERE case_ref=?",Integer.class,thirdTarget.source().caseRef().toString()));
        assertFalse(scanned(coldFinalLedger,thirdTarget.source().caseRef(),true));
        assertThrows(AuthzException.class,()->coldFinalLedger.invalidateApprovedExecution(thirdTarget,actualReviewKey,actualCommand,MarketingHrCaseLedger.PendingStatus.AUTH_INVALIDATED));
        for(var d0:Domain.values())assertEquals(digest("controlled-real-domain-effect-receipt:"+d0),coldFinalLedger.receipts(thirdTarget,Effect.EFFECTIVE).get(d0));
        System.out.println("HR_REAL_CENTRAL_COMMITTED_PAGES_ORIGINAL_LOST_RESPONSE_COLD_READBACK_FOUR_CONTROLLED_EFFECTS_COMPLETE_NO_NEW_USER_ACTION_OK");
        System.out.println("HR_REAL_CENTRAL_ONE_CASE_329_ITEMS_24_PAGES_4_CONTROLLED_DOMAIN_RECEIPTS_NO_DUPLICATE_OK");






    }

    private static boolean scanned(MarketingHrCaseLedger ledger,UUID id,boolean paged){
        String cursor="";
        for(int n=0;n<12;n++){
            var next=ledger.nextAutomatic(cursor,paged);
            if(id.equals(next.next()))return true;
            if(next.after().isEmpty())return false;
            cursor=next.after();
        }
        throw new AssertionError("受控数据库扫描不应超过样本数");
    }
}
