package com.bkanent.common.authz;

import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.security.PrivateKey;
import java.time.Clock;
import java.util.*;
import java.util.function.Supplier;

/** 三个既有非Customer域的盘点证据发布，原实际业务读取仍由该域专用源提供。没有接管或授权动作。 */
public final class HrHandoffLocalSourcePublication {
    public record LocalCut(List<FamilyCut> cuts,List<HrHandoffLocalSourceIndex.Member> members,List<Long> departments){
        public LocalCut{
            cuts=List.copyOf(cuts);
            members=members.stream().sorted(Comparator.comparing((HrHandoffLocalSourceIndex.Member m)->m.family().ordinal())
                    .thenComparing(m->m.item().opaqueRef())).toList();
            departments=List.copyOf(departments);
        }
    }
    public record Published(UUID capture,String root,int pages){}
    private final Domain domain;
    private final HrHandoffLocalSourceIndex index;
    private final Pin pin;
    private final PrivateKey signer;
    private final Clock clock;
    public HrHandoffLocalSourcePublication(Domain domain,HrHandoffLocalSourceIndex index,Pin pin,PrivateKey signer,Clock clock){
        if(domain==null||domain==Domain.CUSTOMER)throw conflict();
        this.domain=domain;this.index=Objects.requireNonNull(index);this.pin=Objects.requireNonNull(pin);
        this.signer=Objects.requireNonNull(signer);this.clock=Objects.requireNonNull(clock);
    }
    public Published publish(HrHandoffDomainSourceObservation current,Supplier<LocalCut> actualSnapshot){
        if(current==null||current.domain()!=domain||actualSnapshot==null
                ||org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())throw conflict();
        var target=current.target();
        current.requireCurrent();
        // 旧域rights要求实际再盘点同根。每次均由本域实际一致只读快照产生，不能从第一次缓存/历史根复原第二次。
        var first=Objects.requireNonNull(actualSnapshot.get());current.requireCurrent();
        var latest=Objects.requireNonNull(actualSnapshot.get());current.requireCurrent();
        if(!first.equals(latest))throw conflict();
        var now=clock.instant();long at=now.getEpochSecond();
        var source0=new SourceSeal(domain,caseKey(target.source(),target.originalStore()),current.capture(),latest.cuts(),at,at+8,pin.id(),null);
        var source=new SourceSeal(domain,source0.caseKey(),source0.nonce(),source0.cuts(),source0.issued(),source0.expires(),pin.id(),
                sign("bkanent:hr-handoff:completion:v1:source:"+purposeToken(domain),source0.bytes()));
        source.verify(domain,caseKey(target.source(),target.originalStore()),current.capture(),pin,now);
        var rights0=new HrHandoffAuthorityRpc.RightsSeal(domain,target.binding(),target.source().receiver(),source.stableDigest(),latest.departments(),
                current.capture(),at,source.expires(),pin.id(),null);
        var rights=new HrHandoffAuthorityRpc.RightsSeal(domain,target.binding(),target.source().receiver(),source.stableDigest(),rights0.departments(),
                rights0.nonce(),rights0.issued(),rights0.expires(),pin.id(),sign("bkanent:domain-to-auth:hr-case-rights:v1:"+purposeToken(domain),rights0.bytes()));
        var anchor=HrHandoffDomainAnchor.from(source,rights);
        var received=current.anchor(anchor);
        if(received.state()!=HrHandoffInventoryEvidenceRpc.State.COLLECTING)throw conflict();
        var archived=index.store(target,source,anchor,latest.members(),current::requireCurrent);
        if(!archived.equals(current.capture()))throw conflict();
        int pages=0;
        for(var f:source.cuts()){
            int from=0;
            do{
                current.requireCurrent();
                var page=index.provePage(target,archived,source.stableDigest(),f.family(),from,current::requireCurrent,signer);
                var ack=current.page(page);
                int expectedFamily=page.last()?f.family().ordinal()+1:f.family().ordinal();
                int expectedOffset=page.last()?0:Math.addExact(from,page.items().size());
                var expectedState=expectedFamily==Family.values().length?HrHandoffInventoryEvidenceRpc.State.READY:HrHandoffInventoryEvidenceRpc.State.COLLECTING;
                if(ack.nextFamily()!=expectedFamily||ack.nextOffset()!=expectedOffset||ack.state()!=expectedState)throw conflict();
                pages=Math.incrementExact(pages);
                if(page.last())break;
                from=expectedOffset;
            }while(true);
        }
        return new Published(archived,source.stableDigest(),pages);
    }
    private String sign(String purpose,byte[] payload){
        return ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(purpose,AuthzContract.ALGORITHM,payload,signer));
    }
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
