package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzRpcOperation;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.CallerProof;
import com.bkanent.common.authz.MarketingHandoffParticipantRead;
import com.bkanent.common.authz.ListingDraftItemsEvidence;
import com.bkanent.common.model.ApiResponse;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** 本案只读入口：没有签收、完成或正式交接行为。 */
@RestController
@ConditionalOnProperty(prefix="marketing.handoff.participants",name="enabled",havingValue="true")
public final class MarketingHandoffParticipantController {
    private static final SecureRandom RANDOM=new SecureRandom();
    private final MarketingHandoffParticipantCut cuts;
    private final MarketingHandoffParticipantConfiguration.LiveAuth auth;
    private final Clock clock;

    MarketingHandoffParticipantController(MarketingHandoffParticipantCut cuts,MarketingHandoffParticipantConfiguration.LiveAuth auth) {
        this(cuts,auth,Clock.systemUTC());
    }
    // Spring 只选择含真实 Auth 专用配置的公开入站构造器。
    @org.springframework.beans.factory.annotation.Autowired
    public MarketingHandoffParticipantController(MarketingHandoffParticipantCut cuts,MarketingHandoffParticipantConfiguration.LiveAuth auth,
            org.springframework.core.env.Environment ignored) {
        this(cuts,auth,Clock.systemUTC());
    }
    MarketingHandoffParticipantController(MarketingHandoffParticipantCut cuts,MarketingHandoffParticipantConfiguration.LiveAuth auth,Clock clock) {
        this.cuts=cuts; this.auth=auth; this.clock=clock;
    }

    @GetMapping(MarketingHandoffParticipantRead.PREFIX+"{caseRef}/versions/{archiveVersion}/participant-list")
    public ResponseEntity<ApiResponse<View>> read(@PathVariable("caseRef") UUID caseRef,@PathVariable("archiveVersion") long version) {
        var original=AuthzRequestScope.requireOriginalIngress();
        var ingress=AuthzRequestScope.requireCurrent();
        long actor=AuthzRequestScope.actorId();
        Long company=AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
        if (company==null || company<=0 || version<=0 || !original.binding().query().isEmpty()) throw denied();
        var frozen=cuts.readForMember(caseRef,version,company,actor);
        var target=new MarketingHandoffParticipantRead(caseRef,version,frozen.assignmentVersion(),frozen.dutyVersion(),company,
                frozen.outgoing(),frozen.receiver(),frozen.store(),frozen.membership(),frozen.archiveDigest(),frozen.projectionDigest());
        var now=clock.instant();
        target.requireOriginal(original.binding(),original.credentialDigest(),ingress,now);
        long issued=now.getEpochSecond(), until=Math.min(issued+5,original.binding().expiresAtEpochSecond());
        if (until<=issued) throw new AuthzException(AuthzErrorCode.EXPIRED);
        byte[] random=new byte[32]; RANDOM.nextBytes(random);
        var proof=AuthzSignature.sign(new CallerProof(MarketingHandoffParticipantRead.CALLER,"auth-service",
                AuthzRpcOperation.CHECK_MARKETING_HANDOFF_PARTICIPANT_READ,UUID.randomUUID().toString(),target.callerHash(original.binding(),ingress),
                Base64.getUrlEncoder().withoutPadding().encodeToString(random),issued,until,AuthzContract.ALGORITHM,auth.callerKeyId(),null),auth.callerKey());
        final MarketingHandoffParticipantRead.Receipt receipt;
        try { receipt=auth.invoke().read(target,original.binding(),original.credentialDigest(),ingress,proof); }
        catch (AuthzException rejected) { throw rejected; }
        catch (RuntimeException failed) { throw unavailable(); }
        // 取回 Auth 同案短证后，再读同一份不可变版本和当前证据；响应不带人员、店号或任何原档字段。
        target.verify(receipt,original.binding(),ingress,proof,clock.instant(),auth.authKeyId(),auth.authKey());
        if (!frozen.equals(cuts.readForMember(caseRef,version,company,actor))) throw denied();
        target.verify(receipt,original.binding(),ingress,proof,clock.instant(),auth.authKeyId(),auth.authKey());
        var rows=new ArrayList<ListingDraftItemsEvidence.Item>();
        String prior="";
        for (String line:frozen.items().split("\n",-1)) {
            if (line.length()!=129 || line.charAt(64)!=':') throw unavailable();
            var row=new ListingDraftItemsEvidence.Item(line.substring(0,64),line.substring(65));
            if (prior.compareTo(row.opaqueRef())>=0 || rows.size()==64) throw unavailable();
            rows.add(row); prior=row.opaqueRef();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(new View(caseRef,version,
                frozen.projectionDigest(),"INCOMPLETE_INVENTORY",false,List.copyOf(rows),List.of("CUSTOMER_FULL_INVENTORY", "OTHER_DOMAINS"))));
    }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException unavailable() { return new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
    public record View(UUID caseRef,long archiveVersion,String listDigest,String state,boolean confirmable,
                       List<ListingDraftItemsEvidence.Item> items,List<String> unprovenSources) { }
}
