package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.security.*;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

/** H2真实私图来源/当前责任写入与真中央账本；本域MySQL守卫及其他三域明示受控，不作原生全域验收。 */
public final class MarketingHrPagedPrivateFixture {
    private final MarketingHrCaseLedger ledger;
    private final Target target;
    private final MarketingHrPagedCommittedDriver driver;
    private final JdbcTemplate jdbc;
    private final List<UUID> images;
    private final long receiver;
    private final KeyPair marketKey,authKey;
    private final EnumMap<Domain,KeyPair> domainKeys;
    private final java.time.Clock clock=Clock.fixed(Instant.now(),ZoneOffset.UTC);
    public MarketingHrPagedPrivateFixture(JdbcTemplate j,UUID image,long outgoing,long receiver,long broker) throws Exception{
        this(j,List.of(image),outgoing,receiver,broker,null);
    }
    public MarketingHrPagedPrivateFixture(JdbcTemplate j,List<UUID> images,long outgoing,long receiver,long broker,
            MarketingHrPagedPrivateFixture previous) throws Exception{
        this.jdbc=j;this.images=List.copyOf(images);this.receiver=receiver;ledger=new MarketingHrCaseLedger(j,11);
        assertFalse(images.isEmpty());assertEquals(images.size(),new HashSet<>(images).size());
        var keys=KeyPairGenerator.getInstance("Ed25519");marketKey=previous==null?keys.generateKeyPair():previous.marketKey;
        authKey=previous==null?keys.generateKeyPair():previous.authKey;
        var market=new Pin("paged-private-market",marketKey.getPublic());var auth=new Pin("paged-private-auth",authKey.getPublic());
        var pins=new EnumMap<Domain,Pin>(Domain.class);domainKeys=new EnumMap<>(Domain.class);
        for(var d:Domain.values()){var key=previous==null?keys.generateKeyPair():previous.domainKeys.get(d);domainKeys.put(d,key);pins.put(d,new Pin("paged-private-"+d.name(),key.getPublic()));}
        var writer=new MarketingHrDirectSourceEffect(j,11,market,auth,clock);
        writer.bindSuccessor(new MarketingHrSuccessorResponsibility(j));
        var original=MarketingHrNativeLibraryFixture.caseFixture(j,outgoing,receiver);var source=original.source();
        // 实际本域原图/继受来源，外部三域与MySQL守卫仍是受控边界，不冒称原生。
        var itemById=new HashMap<UUID,Item>();for(var image:images)itemById.put(image,writer.inspectPrivate(original,image).item());
        var privateItems=itemById.values().stream().sorted(Comparator.comparing(Item::opaqueRef)).toList();
        var previousRows=j.queryForList("SELECT * FROM marketing_hr_private_import_prepare ORDER BY image_uuid");
        var rootSeals=new ArrayList<SourceSeal>();var roots=new EnumMap<Domain,String>(Domain.class);
        List<FamilyCut> marketingCuts=null;
        for(var d:Domain.values()){
            var cuts=Arrays.stream(Family.values()).filter(f->f.domain()==d).map(f->new FamilyCut(f,digest("controlled-private-other-family:"+f),
                    f==Family.MARKETING_MATERIALS?privateItems:List.of())).toList();
            if(d==Domain.MARKETING)marketingCuts=cuts;
            var seal=new SourceSeal(d,caseKey(source,111),UUID.randomUUID(),cuts,clock.instant().getEpochSecond(),
                    clock.instant().getEpochSecond()+8,pins.get(d).id(),null);
            rootSeals.add(seal);roots.put(d,seal.stableDigest());
        }
        var manifest=HrHandoffAuthorityRpc.manifest(source,111,rootSeals);
        target=ledger.archive(source,111,new MarketingHrCaseLedger.Cut(manifest,roots)).target();
        var accepted=seal(Action.RECIPIENT_ACCEPT,target,UUID.randomUUID(),receiver,broker,target.manifestDigest(),auth,authKey.getPrivate());
        var acceptedAction=ledger.recordUser(target,Action.RECIPIENT_ACCEPT,receiver,accepted.request(),decision(target,accepted),MarketingHrCaseWorkflow.authorityWire(accepted));
        long reviewer=outgoing==103||receiver==103?104:103;var id=UUID.randomUUID();var command=digest("controlled-private-original-command:"+target.binding());long now=clock.instant().getEpochSecond();
        var intent=HrHandoffReviewCommandRpc.IntentReceipt.sign(target,id,reviewer,acceptedAction.digest(),command,now,now+30,clock.instant(),auth.id(),authKey.getPrivate());
        ledger.recordPendingReview(target,reviewer,id,acceptedAction.digest(),intent,auth,clock);
        var reviewed=seal(Action.INDEPENDENT_REVIEW,target,id,reviewer,broker,acceptedAction.digest(),auth,authKey.getPrivate());
        var request=HrHandoffBackgroundReviewRpc.Request.sign(target,id,command,UUID.randomUUID(),clock.instant(),market.id(),marketKey.getPrivate());
        var review=ledger.completePendingReview(request,HrHandoffBackgroundReviewRpc.Reply.sign(request,reviewed,clock.instant(),auth.id(),authKey.getPrivate()),market,auth,clock);
        var local=pins.get(Domain.MARKETING);var localKey=domainKeys.get(Domain.MARKETING).getPrivate();
        final var expectedCuts=List.copyOf(marketingCuts);
        var index=new HrHandoffLocalSourceIndex(j,Domain.MARKETING,local,clock);
        var pub=new HrHandoffLocalSourcePublication(Domain.MARKETING,index,local,localKey,clock);
        var sourceCut=(java.util.function.Supplier<HrHandoffLocalSourcePublication.LocalCut>)()->{
            var members=new ArrayList<HrHandoffLocalSourceIndex.Member>();
            for(var image:images){
                var actual=writer.inspectPrivate(target,image).item();assertEquals(itemById.get(image),actual);
                members.add(new HrHandoffLocalSourceIndex.Member(Family.MARKETING_MATERIALS,actual,null,"PRIVATE_IMAGE",List.of(image.toString())));
            }
            return new HrHandoffLocalSourcePublication.LocalCut(expectedCuts,members,List.of());
        };
        var prepSource=ControlledHrDomainSourceFixture.create(target,Domain.MARKETING,market,marketKey.getPrivate(),local,localKey,auth,authKey.getPrivate(),clock,expectedCuts);
        var capture=pub.publish(prepSource.observation(),sourceCut);
        var central=MarketingHrCommandStateConfiguration.provider(ledger,auth,pins,market.id(),marketKey.getPrivate(),clock);
        var partial=new HrHandoffLocalPartialPreparation(j,Domain.MARKETING,11,market,auth,local,localKey,central,index,
            new HrHandoffLocalPartialPreparation.NativePage(){
                public void lock(Target t){
                    // H2只锁实际中央原案；不伪造MySQL演员/根触发器。实际当前私图锁在逐页核验执行。
                    assertEquals(List.of(t.source().company(),t.source().outgoing(),t.source().receiver()),j.queryForObject(
                        "SELECT company_id,outgoing_user_id,proposed_receiver_user_id FROM marketing_hr_handoff_request WHERE case_ref=? FOR UPDATE",
                        (r,n)->List.of(r.getLong(1),r.getLong(2),r.getLong(3)),t.source().caseRef().toString()));
                }
                public void requireOldScope(Target t){assertEquals(previousRows,j.queryForList("SELECT * FROM marketing_hr_private_import_prepare ORDER BY image_uuid"));}
                public void validate(Target t,HrHandoffLocalSourceIndex.Page page){
                    if(page.family()==Family.MARKETING_MATERIALS)assertEquals(privateItems,page.members().stream().map(HrHandoffLocalSourceIndex.Member::item).toList());
                    else assertTrue(page.members().isEmpty());
                    for(var image:images)assertEquals(itemById.get(image),writer.requirePrivatePage(t,image).item());
                }
                public List<HrHandoffLocalPartialPreparation.Resource> resources(HrHandoffLocalSourceIndex.Member m){
                    assertEquals(1,m.locators().size());assertEquals(itemById.get(UUID.fromString(m.locators().get(0))),m.item());
                    return List.of(new HrHandoffLocalPartialPreparation.Resource("IMAGE",m.locators().get(0)));
                }
                public void requireOldResource(HrHandoffLocalPartialPreparation.Resource resource){
                    assertEquals(previousRows,j.queryForList("SELECT * FROM marketing_hr_private_import_prepare ORDER BY image_uuid"));
                }
            },clock);
        var actualCommitted=partial.bindCommitted(new HrHandoffLocalPartialPreparation.NativeCommitted(){
            public void lock(Target t,HrHandoffLocalSourceIndex.Page page,Runnable actorLock){writer.lockCommittedPageRoots(t,page);actorLock.run();}
            public List<HrHandoffCommittedPageJournal.ItemEffect> apply(HrHandoffCommittedPageRpc.Command q,HrHandoffLocalSourceIndex.Page p){return writer.applyCommittedAssets(q,p);}
            public void complete(HrHandoffCommittedPageRpc.Command q,String effect){writer.completeCommittedPage(q,effect);}
            public void requireComplete(Target t,String effect){writer.requireCommittedComplete(t,effect);}
        });
        var plan=HrHandoffBatchPlan.fromFrozenManifest(target,manifest);var prepAttempt=UUID.randomUUID();var finalAttempt=UUID.randomUUID();
        for(var d:Domain.values()){
            var captured=d==Domain.MARKETING?capture.capture():UUID.randomUUID();
            var first=plan.first(d);var page=first;
            while(true){
                var q=HrHandoffBatchPrepareRpc.Request.sign(target,id,command,review.digest(),prepAttempt,d,page,clock.instant(),market.id(),marketKey.getPrivate());
                var permit=HrHandoffBatchPrepareRpc.Reply.sign(q,captured,roots.get(d),broker,now+30,clock.instant(),auth.id(),authKey.getPrivate());
                var delivery=HrHandoffDomainPreparePageRpc.Command.sign(HrHandoffDomainPreparePageRpc.Action.PREPARE,q,permit,clock.instant(),market.id(),marketKey.getPrivate());
                HrHandoffDomainPreparePageHandler.LocalReceipt actual;
                if(d==Domain.MARKETING){var r=partial.prepare(q,permit);actual=new HrHandoffDomainPreparePageHandler.LocalReceipt(r.partialRef(),r.receipt(),r.count(),r.pagesSealed());}
                else actual=new HrHandoffDomainPreparePageHandler.LocalReceipt(digest("controlled-private-scope:"+target.binding()+":"+d),digest("controlled-private-prep:"+page.digest()),page.items().size(),plan.next(d,page).isEmpty());
                var view=HrHandoffDomainPreparePageRpc.View.sign(delivery,HrHandoffDomainPreparePageRpc.State.PREPARED_NO_EFFECT,actual.partialRef(),actual.receipt(),actual.count(),actual.sealed(),clock.instant(),pins.get(d).id(),domainKeys.get(d).getPrivate());
                ledger.recordSignedPrepareBatch(target,d,review.digest(),prepAttempt,page,delivery,view,market,auth,pins.get(d),clock);
                var next=plan.next(d,page);if(next.isEmpty())break;page=next.orElseThrow();
            }
        }
        assertEquals(previousRows,j.queryForList("SELECT * FROM marketing_hr_private_import_prepare ORDER BY image_uuid"));
        var recheckSource=ControlledHrDomainSourceFixture.create(target,Domain.MARKETING,market,marketKey.getPrivate(),local,localKey,auth,authKey.getPrivate(),clock,expectedCuts);
        var recheck=pub.publish(recheckSource.observation(),sourceCut);assertEquals(capture.root(),recheck.root());
        for(var d:Domain.values()){
            var prior=ledger.completedLocalPages(target,d,review.digest(),market,auth,pins.get(d));
            var captured=d==Domain.MARKETING?recheck.capture():UUID.randomUUID();
            var page=plan.first(d);
            while(true){
                var q=HrHandoffFinalPreparePageRpc.Request.sign(target,id,command,review.digest(),prepAttempt,finalAttempt,d,page,prior.partialRef(),clock.instant(),market.id(),marketKey.getPrivate());
                var permit=HrHandoffFinalPreparePageRpc.Reply.sign(q,prior.capture(),captured,roots.get(d),broker,now+30,clock.instant(),auth.id(),authKey.getPrivate());
                var delivery=HrHandoffDomainFinalPageRpc.Command.sign(HrHandoffDomainFinalPageRpc.Mode.FINALIZE,q,permit,clock.instant(),market.id(),marketKey.getPrivate());
                var actual=d==Domain.MARKETING?partial.finalizePage(q,permit):new HrHandoffFinalPageJournal.Result(prior.partialRef(),page.digest(),digest("controlled-private-final:"+page.digest()),
                            page.items().size(),plan.next(d,page).isEmpty()?digest("controlled-private-final-domain:"+target.binding()+":"+d):null);
                var view=HrHandoffDomainFinalPageRpc.View.sign(delivery,actual,clock.instant(),pins.get(d).id(),domainKeys.get(d).getPrivate());
                ledger.recordFinalPage(target,d,review.digest(),prior,finalAttempt,page,delivery,view,market,auth,pins.get(d),clock);
                var next=plan.next(d,page);if(next.isEmpty())break;page=next.orElseThrow();
            }
        }
        assertEquals(previousRows,j.queryForList("SELECT * FROM marketing_hr_private_import_prepare ORDER BY image_uuid"));
        HrHandoffFinalActivateRpc authorize=q->HrHandoffFinalActivateRpc.Reply.sign(q,
                seal(Action.ACTIVATE,target,HrHandoffAuthorityRpc.activationKey(target,id),reviewer,broker,q.fence(),auth,authKey.getPrivate()),clock.instant(),auth.id(),authKey.getPrivate());
        var activation=new MarketingHrPagedActivationClient(ledger,authorize,market,auth,pins,marketKey.getPrivate(),clock);
        var granted=activation.authorize(target,reviewed,UUID.randomUUID());
        activation.commit(granted,new MarketingHrCaseWorkflow.ActivationFence(()->images.forEach(image->writer.requirePrivatePage(target,image)),
                ()->images.forEach(image->assertEquals(itemById.get(image),writer.requirePrivatePage(target,image).item()))));
        var ports=new EnumMap<Domain,HrHandoffCommittedPageRpc>(Domain.class);ports.put(Domain.MARKETING,actualCommitted);
        for(var d:Domain.values())if(d!=Domain.MARKETING){
            var stored=new HashMap<String,HrHandoffCommittedPageHandler.LocalResult>();
            ports.put(d,new HrHandoffCommittedPageHandler(d,market,auth,pins.get(d),domainKeys.get(d).getPrivate(),clock,central,
                (q,c)->stored.get(q.page().digest()),(q,c)->{
                    var p=q.page();var result=new HrHandoffCommittedPageHandler.LocalResult(digest("controlled-private-other-effect:"+p.digest()),p.items().size(),
                            plan.next(d,p).isEmpty()?digest("controlled-private-other-domain:"+target.binding()+":"+d):null);
                    assertNull(stored.put(p.digest(),result));return result;
                }));
        }
        driver=new MarketingHrPagedCommittedDriver(ledger,ports,pins,market,auth,marketKey.getPrivate(),clock);
    }
    public UUID caseRef(){return target.source().caseRef();}
    public String targetDigest(){return target.binding();}
    public boolean visible(UUID ref,long version,String binding,String receipt){return ledger.effectiveForDomainReceipt(ref,version,binding,Domain.MARKETING,receipt);}
    public void commit(Runnable beforeComplete){
        boolean checked=false;
        while(true){
            var state=driver.advance(target);
            if(state.stage()==MarketingHrPagedCommittedDriver.Stage.COMPLETE)break;
            if(!checked&&ledger.receipts(target,Effect.EFFECTIVE).containsKey(Domain.MARKETING)){
                assertEquals(MarketingHrCaseLedger.Phase.APPLYING,ledger.current(target).phase());
                for(var image:images){var current=new MarketingHrSuccessorResponsibility(jdbc).currentPrivate(image);
                    assertNotNull(current);assertEquals(receiver,current.holder());assertEquals(target.source().caseRef(),current.ref());}
                checked=true;beforeComplete.run();
            }
        }
        assertTrue(checked);assertEquals(MarketingHrPagedCommittedDriver.Stage.COMPLETE,driver.advance(target).stage());
        assertEquals(images.size(),jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_paged_resource WHERE case_ref=?",Integer.class,target.source().caseRef().toString()));
        for(var image:images)assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM marketing_hr_private_import_manager WHERE image_uuid=?",Integer.class,image.toString()));
        System.out.println("HR_MARKETING_REAL_PRIVATE_COMMITTED_PAGE_OWNER_RECEIPT_CURRENT_AFTER_CENTRAL_COMPLETE_NO_REPLAY_OK");
    }
    private static String decision(Target t,UserSeal s){return MarketingHrCaseWorkflow.actionDigest(s.action(),t,s.actor(),s.request(),s.previousStep());}
    private UserSeal seal(Action a,Target t,UUID request,long actor,long broker,String prior,Pin pin,PrivateKey key){
        long at=clock.instant().getEpochSecond();String ingress=digest("controlled-private-signed-original-ingress");
        var u=new UserSeal(a,t.binding(),request,actor,broker,ingress,prior,at,at+8,pin.id(),null);
        return new UserSeal(a,t.binding(),request,actor,broker,ingress,prior,at,at+8,pin.id(),ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(
             "bkanent:hr-handoff:completion:v1:auth:"+purposeToken(a),AuthzContract.ALGORITHM,u.bytes(),key)));
    }
}
