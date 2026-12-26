package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.time.Clock;
import java.security.PrivateKey;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** 本域当前原案双独立只读盘点、原物理索引及证据页。完全不调用旧准备或业务接管入口。 */
final class CustomerHrBackgroundSource {
    private final HrHandoffCustomerOriginReader source;
    private final HrHandoffReadSnapshot snapshot;
    private final CustomerHrSnapshotArchive archive;
    private final Pin pin;
    private final PrivateKey signer;
    private final Clock clock;
    CustomerHrBackgroundSource(HrHandoffCustomerOriginReader source,HrHandoffReadSnapshot snapshot,CustomerHrSnapshotArchive archive,
                               Pin pin,PrivateKey signer,Clock clock){
        this.source=Objects.requireNonNull(source);this.snapshot=Objects.requireNonNull(snapshot);this.archive=Objects.requireNonNull(archive);
        this.pin=Objects.requireNonNull(pin);this.signer=Objects.requireNonNull(signer);this.clock=Objects.requireNonNull(clock);
    }
    record Captured(UUID capture,String source,int pages){}
    Captured captureAndPublish(HrHandoffDomainSourceObservation current){
        if(current==null||current.domain()!=Domain.CUSTOMER||org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw conflict();
        var target=current.target();var caseKey=caseKey(target.source(),target.originalStore());
        current.requireCurrent();
        // 旧rights要求原源与再盘点根相同；后台改为两次独立实际一致只读快照，绝不能复用第一次当第二次。
        var firstNonce=UUID.randomUUID();
        var first=source.captureSnapshot(target,firstNonce,snapshot,current::requireCurrent);
        first.source().verify(Domain.CUSTOMER,caseKey,firstNonce,pin,clock.instant());
        var latest=source.captureSnapshot(target,current.capture(),snapshot,current::requireCurrent);
        var original=latest.source();original.verify(Domain.CUSTOMER,caseKey,current.capture(),pin,clock.instant());
        if(!first.source().stableDigest().equals(original.stableDigest())||!first.members().equals(latest.members()))throw conflict();
        current.requireCurrent();
        var now=clock.instant();original.verify(Domain.CUSTOMER,caseKey,current.capture(),pin,now);
        // 仅该域确证两次实际同源范围；接手人当前原店/权限仍由真实Auth另核，不能用此锚执行业务。
        var u=new HrHandoffAuthorityRpc.RightsSeal(Domain.CUSTOMER,target.binding(),target.source().receiver(),original.stableDigest(),
                List.of(),current.capture(),now.getEpochSecond(),original.expires(),pin.id(),null);
        var rights=new HrHandoffAuthorityRpc.RightsSeal(u.domain(),u.target(),u.recipient(),u.sourceDigest(),u.departments(),u.nonce(),u.issued(),u.expires(),u.keyId(),
                com.bkanent.common.security.ServiceIdentityCrypto.encodeSignature(com.bkanent.common.security.ServiceIdentityCrypto.sign(
                        "bkanent:domain-to-auth:hr-case-rights:v1:customer",AuthzContract.ALGORITHM,u.bytes(),signer)));
        // 原短签锚先送实际Auth，单有锚从未代表整域完成。未封索引或断连时无源页或准备票。
        var accepted=current.anchor(HrHandoffDomainAnchor.from(original,rights));
        if(accepted.state()!=HrHandoffInventoryEvidenceRpc.State.COLLECTING)throw conflict();
        var archived=archive.store(target,latest,current::requireCurrent);
        if(!archived.equals(current.capture()))throw conflict();
        int pages=0;
        for(var family:original.cuts()){
            int from=0;
            do{
                current.requireCurrent();
                var page=archive.provePage(target,archived,original.stableDigest(),family.family(),from,current::requireCurrent,signer);
                var reply=current.page(page);
                int expectedFamily=page.last()?family.family().ordinal()+1:family.family().ordinal();
                int expectedOffset=page.last()?0:Math.addExact(from,page.items().size());
                if(reply.nextFamily()!=expectedFamily||reply.nextOffset()!=expectedOffset
                        ||reply.state()!=HrHandoffInventoryEvidenceRpc.State.COLLECTING)throw conflict();
                pages=Math.incrementExact(pages);
                if(page.last())break;
                from=expectedOffset;
            }while(true);
        }
        return new Captured(archived,original.stableDigest(),pages);
    }
    private static AuthzException conflict(){return new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);}
}
