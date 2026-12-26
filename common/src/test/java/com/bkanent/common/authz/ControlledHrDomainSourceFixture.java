package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import static org.junit.jupiter.api.Assertions.*;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** 仅本地合成测试的Auth证据对手；域当前真实源/本库索引仍由各领域实际代码读取。 */
public final class ControlledHrDomainSourceFixture {
    public record Fixture(HrHandoffDomainSourceObservation observation,List<HrHandoffManifestPage> pages,
                          AtomicInteger currentChecks,AtomicInteger anchors,HrHandoffInventoryEvidenceRpc.Request request,
                          HrHandoffInventoryEvidenceRpc.Reply reply,HrHandoffInventoryEvidenceRpc backend) { }
    private ControlledHrDomainSourceFixture(){}
    public static Fixture create(Target target,Domain domain,Pin marketing,PrivateKey marketKey,Pin source,PrivateKey sourceKey,
                                 Pin auth,PrivateKey authKey,Clock clock,List<FamilyCut> expected){
        var mode=HrHandoffInventoryEvidenceRpc.Mode.SOURCE_RECHECK;var user=UUID.randomUUID();var attempt=UUID.randomUUID();
        var command=digest("controlled-original-command");var captures=new EnumMap<Domain,UUID>(Domain.class);
        for(var d:Domain.values())captures.put(d,UUID.randomUUID());
        var capture=captures.get(domain);
        var q=HrHandoffInventoryEvidenceRpc.Request.sign(target,user,command,mode,HrHandoffInventoryEvidenceRpc.Step.BEGIN,null,null,null,
                clock.instant(),marketing.id(),marketKey);
        int first=expected.get(0).family().ordinal(),last=expected.get(expected.size()-1).family().ordinal();
        var root=sourceDigest(domain,caseKey(target.source(),target.originalStore()),expected);
        var r=HrHandoffInventoryEvidenceRpc.Reply.sign(q,attempt,HrHandoffInventoryEvidenceRpc.State.COLLECTING,captures,clock.instant().getEpochSecond(),first,
                0,null,null,clock.instant(),auth.id(),authKey);
        var nextFamily=new AtomicInteger(first);var nextOffset=new AtomicInteger();var checks=new AtomicInteger();var anchors=new AtomicInteger();
        var actual=new ArrayList<HrHandoffManifestPage>();
        HrHandoffInventoryEvidenceRpc backend=new HrHandoffInventoryEvidenceRpc(){
            @Override public Reply evidence(Request ignored){throw new AssertionError("域源测试不能创建中央命令");}
            private void exact(DomainQuery input){
                input.verify(source,clock.instant());assertEquals(target,input.target());assertEquals(user,input.userRequest());
                assertEquals(command,input.command());assertEquals(attempt,input.attempt());assertEquals(domain,input.domain());
                assertEquals(capture,input.capture());assertEquals(mode,input.mode());
            }
            @Override public Observation observe(DomainQuery input){
                exact(input);assertTrue(nextFamily.get()<=last);checks.incrementAndGet();
                return Observation.sign(input,clock.instant(),auth.id(),authKey);
            }
            @Override public Recorded record(DomainRecord input){
                exact(input.query());input.verify(source,clock.instant());
                if(input.anchor()!=null){
                    input.anchor().verify(target,source,clock.instant());assertEquals(root,input.anchor().root());
                    assertEquals(List.of(),input.anchor().rights().departments());assertEquals(1,anchors.incrementAndGet());
                }else{
                    assertEquals(1,anchors.get());var page=input.page();page.verify(target,source,clock.instant());
                    assertEquals(root,page.sourceRoot());assertEquals(nextFamily.get(),page.family().ordinal());assertEquals(nextOffset.get(),page.from());
                    var f=expected.get(page.family().ordinal()-first);
                    assertEquals(f.items().size(),page.total());assertEquals(f.coverageRevision(),page.coverage());
                    assertEquals(f.items().subList(page.from(),page.from()+page.items().size()),page.items());
                    assertEquals(f.storeDraftLinks().stream().filter(l->page.items().stream().anyMatch(i->i.opaqueRef().equals(l.item()))).toList(),page.links());
                    actual.add(page);
                    if(page.last()){nextFamily.incrementAndGet();nextOffset.set(0);}else nextOffset.addAndGet(page.items().size());
                }
                var state=nextFamily.get()==Family.values().length?State.READY:State.COLLECTING;
                return Recorded.sign(input,nextFamily.get(),nextOffset.get(),state,clock.instant(),auth.id(),authKey);
            }
        };
        return new Fixture(new HrHandoffDomainSourceObservation(backend,q,r,domain,marketing,source,auth,sourceKey,clock),actual,checks,anchors,q,r,backend);
    }
}
