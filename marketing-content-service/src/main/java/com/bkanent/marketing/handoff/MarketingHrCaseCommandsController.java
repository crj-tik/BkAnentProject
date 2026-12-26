package com.bkanent.marketing.handoff;

import com.bkanent.common.authz.*;
import com.bkanent.common.model.ApiResponse;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

/** 同一 HR 原案的接手/独审动作；HR 入口与旧 MOVE 正本均不是这里的用户凭据。 */
@RestController
@Profile(HrHandoffIngress.PROFILE)
@ConditionalOnProperty(name={HrHandoffIngress.SWITCH,MarketingHrCaseWorkflow.SWITCH,HrHandoffAuthorityRpc.SWITCH,MarketingHrCaseCommandsController.SWITCH,"handoff.hr-rehearsal.activate-four-domain-registry"},havingValue="true")
final class MarketingHrCaseCommandsController {
    static final String SWITCH="handoff.hr-rehearsal.case-human-commands-enabled";
    private static final String ROOT="/marketing/handoff/cases/";
    private static final Set<String> ACTIONS=Set.of("accept","approve","reject","revoke-review");
    private final MarketingHrCaseLedger ledger;
    private final MarketingHrCaseWorkflow workflow;
    private final long company;

    MarketingHrCaseCommandsController(JdbcTemplate jdbc,Environment env,MarketingHrCaseWorkflow workflow,MarketingHrCaseWorkflow.Bindings real) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        // 开启但没真四域接线就不能注册，不允许只开半成品供用户操作。
        if(real==null || real.domains().keySet().size()!=HrHandoffCompletionEvidence.Domain.values().length)
            throw new IllegalStateException("隔离交接操作必须具备全部真实域接线");
        this.company=env.getRequiredProperty("handoff.hr-rehearsal.company-id",Long.class);
        this.ledger=new MarketingHrCaseLedger(jdbc,company);this.workflow=workflow;
    }

    @GetMapping(path=ROOT+"{caseRef}/versions/{version}/participant-list",params="handoff=hr")
    ResponseEntity<ApiResponse<MarketingHrCaseWorkflow.ManifestView>> participantList(@PathVariable("caseRef") UUID ref,
            @PathVariable("version") long version){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(workflow.preview(ref,version)));
    }

    @GetMapping(path=ROOT+"{caseRef}/versions/{version}/status",params="handoff=hr")
    ResponseEntity<ApiResponse<MarketingHrCaseWorkflow.StatusView>> caseStatus(@PathVariable("caseRef") UUID ref,
            @PathVariable("version") long version){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(workflow.status(ref,version)));
    }

    @PostMapping(path=ROOT+"{caseRef}/versions/{version}/{action:accept|approve|reject|revoke-review}",consumes=MediaType.TEXT_PLAIN_VALUE)
    ResponseEntity<ApiResponse<Result>> act(@PathVariable("caseRef") UUID ref,@PathVariable("version") long version,
            @PathVariable("action") String verb,@RequestBody byte[] wire) {
        var original=AuthzRequestScope.requireOriginalIngress().binding();
        var current=AuthzRequestScope.requireCurrent(); long actor=AuthzRequestScope.actorId();
        var path=ROOT+ref+"/versions/"+version+"/"+verb;
        if (!ACTIONS.contains(verb) || version<1 || !"gateway".equals(original.callerService()) || !"marketing-content-service".equals(original.audience())
                || !"POST".equals(original.method()) || !path.equals(original.originalPath()) || !path.equals(original.targetPath())
                || !original.query().isEmpty() || original.runId()!=null || original.sessionId()!=null || current.context().runId()!=null
                || current.context().sessionId()!=null || !Long.valueOf(company).equals(current.context().companyId())
                || !com.bkanent.common.authz.HrRolePolicyEvidence.permitsVerified(current) || !AuthzCanonicalHash.bodyHash(wire).equals(original.bodyHash())) throw denied();
        if (wire.length!=102) throw invalid();
        String body=new String(wire,StandardCharsets.US_ASCII);
        if (!body.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\n[0-9a-f]{64}\\n")) throw invalid();
        UUID request=UUID.fromString(body.substring(0,36));
        if (request.equals(new UUID(0,0))) throw invalid();
        boolean recipient="accept".equals(verb);
        if (!recipient) AuthzRequestScope.requireOperation(MarketingHandoffOperations.FINALIZE);
        var source=ledger.exact(ref);
        // 在读取当前版本前拒无关主体；用户不能从异常码探查他人的版本。
        if (recipient?source.receiver()!=actor:source.receiver()==actor||source.outgoing()==actor) throw denied();
        var target=ledger.targetExactly(ref,version,body.substring(37,101));
        if (recipient && (!Long.valueOf(target.originalStore()).equals(current.context().orgStoreId())
                || current.context().businessIdentities().get("BROKER")==null)) throw denied();
        // Workflow 再把实际 Gateway 请求交真 Auth 复核；批准自动进入内部办理，不开二次人工按钮。
        switch(verb) {
            case "accept" -> workflow.accept(target,request);
            case "approve" -> workflow.review(target,request,true);
            case "reject" -> workflow.review(target,request,false);
            case "revoke-review" -> workflow.revokeReview(target,request);
            default -> throw invalid();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(new Result(ref,version,ledger.current(target).phase().name())));
    }
    record Result(UUID caseRef,long version,String state) { }
    private static AuthzException denied(){ return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
    private static AuthzException invalid(){ return new AuthzException(AuthzErrorCode.INVALID_ARGUMENT); }
}
