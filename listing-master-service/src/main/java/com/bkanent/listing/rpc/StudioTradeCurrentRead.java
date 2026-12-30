package com.bkanent.listing.rpc;

import com.bkanent.common.authz.*;
import com.bkanent.common.rag.*;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.config.ListingRagProperties;
import com.bkanent.listing.service.ListingSigningCurrentVersionService;
import com.bkanent.listing.service.ListingTransferEvidenceService;
import com.bkanent.listing.service.ListingTransferCompletionService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Set;
import java.util.Objects;
import static com.bkanent.common.listing.StudioTradeCurrentRef.*;

/** 原 current 只读适配。原业务服务在原锁/原权限内核对确切单据；不从历史或空查推定状态。 */
@Component
@ConditionalOnProperty(name="listing.studio.v3.enabled",havingValue="true")
public final class StudioTradeCurrentRead {
    private final ListingSigningCurrentVersionService signing;
    private final ListingTransferEvidenceService transfer;
    private final ListingTransferCompletionService reviewer;
    private final ListingRagProperties transport;
    private final ListingAuthorizationProperties authority;
    public StudioTradeCurrentRead(ListingSigningCurrentVersionService signing,ListingTransferEvidenceService transfer,
            ListingTransferCompletionService reviewer,ListingRagProperties transport,ListingAuthorizationProperties authority){
        this.signing=signing;this.transfer=transfer;this.reviewer=reviewer;this.transport=transport;this.authority=authority;
    }
    public Reply read(Request req,RagAuthEnvelope caller,AuthzResponse auth){
        if(!authority.isEnabled()||req==null||caller==null||auth==null||!AGENT.equals(caller.callerService())
                ||caller.actorMode()!=RagActorMode.USER||!AGENT.equals(auth.context().audience())
                ||!auth.context().actorId().equals(caller.actorId())||!req.authHash().equals(AuthzCanonicalHash.signedResponseHash(auth)))throw forbidden();
        var trusted=transport.getTrustedCallers().get(caller.keyId());
        if(trusted==null||!AGENT.equals(trusted.getCallerService())||trusted.getSecret()==null
                ||trusted.getSecret().getBytes(StandardCharsets.UTF_8).length<32
                ||caller.expiresAtEpochSecond()>AuthzDeadlines.effectiveDeadline(auth.context(),auth.snapshot(),auth.freshness()))throw forbidden();
        var key=trusted.getSecret().getBytes(StandardCharsets.UTF_8);
        RagRequestSigner.verify(caller,req.digest(),LISTING,RagOperation.READ,req.requestId(),null,
                new RagSigningKey(caller.keyId(),AGENT,null,Set.of(RagOperation.READ),key),Instant.now());
        try(var scope=AuthzRequestScope.verifyAndOpenForwarded(auth,AGENT,authority.decodedAuthorityPublicKeys(),Instant.now())){
            Fact actual=SIGNING.equals(req.ref().type())?signing(req):transfer(req);
            if(!req.ref().equals(actual.ref())||req.expectedVersion()!=actual.sourceVersion())throw changed();
            AuthzRequestScope.requireCurrent();long now=Instant.now().getEpochSecond();
            if(now>=caller.expiresAtEpochSecond())throw forbidden();
            return new Reply(actual,RagRequestSigner.sign(new RagAuthEnvelope(1,caller.keyId(),AGENT,LISTING,RagOperation.READ,
                    req.requestId(),responseDigest(req,actual),RagActorMode.USER,caller.actorId(),now,caller.expiresAtEpochSecond(),null,null),key));
        }
    }
    private Fact signing(Request req){
        var ref=req.ref();
        // 原单本人及原专项审核岗位的关系判定均在 current 原域，直接复用、不复制或推断权限。
        var original=signing.current(ref.listingId(),ref.signingUuid());
        if(original==null||original.listingId()!=ref.listingId()||!ref.signingId().equals(original.signingId())
                ||req.expectedVersion()!=original.registrationRevision())throw changed();
        return new Fact(ref,original.registrationRevision(),original.registrationRevision(),original.status(),OriginalView.SIGNING_CURRENT);
    }
    private Fact transfer(Request req){
        var ref=req.ref();ListingTransferEvidenceService.Current original=null;
        OriginalView view=OriginalView.TRANSFER_OWN_CURRENT;
        if(AuthzRequestScope.hasOperation(TRANSFER_OWN)){
            try{original=transfer.current(ref.listingId(),ref.signingUuid());}
            catch(AuthzException denied){
                // 双角色只能经原专项入口单独按当前正式待审范围复核；冲突和未知绝不改查历史。
                if(denied.code()!=AuthzErrorCode.PERMISSION_DENIED||!AuthzRequestScope.hasOperation(TRANSFER_REVIEW))throw denied;
            }
        }
        if(original==null){
            AuthzRequestScope.requireOperation(TRANSFER_REVIEW);
            original=reviewer.review(ref.listingId(),ref.signingUuid());view=OriginalView.TRANSFER_REVIEW_CURRENT;
        }
        if(original==null||original.listingId()!=ref.listingId()||!ref.signingId().equals(original.signingId())
                ||req.expectedVersion()!=original.evidenceRevision())throw changed();
        // 唯一空回执是原已批准活动单 current 明确声明未提交；不能把未授权、没查到或过期当空。
        if(original.submissionId()==null){
            if(!"NOT_SUBMITTED".equals(original.status())||original.evidenceRevision()!=0||!NO_SUBMISSION.equals(ref.submissionId()))throw changed();
        }else if(!Objects.equals(ref.submissionId(),original.submissionId())||original.evidenceRevision()<=0||"NOT_SUBMITTED".equals(original.status()))throw changed();
        return new Fact(ref,original.evidenceRevision(),original.registrationRevision(),original.status(),view);
    }
    private static RagException forbidden(){return new RagException(RagErrorCode.AUTHENTICATION_FAILED);}
    private static RagException changed(){return new RagException(RagErrorCode.SOURCE_VERSION_CONFLICT);}
}
