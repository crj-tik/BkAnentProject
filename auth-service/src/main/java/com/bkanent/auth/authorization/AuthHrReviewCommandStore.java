package com.bkanent.auth.authorization;

import com.bkanent.common.authz.*;
import static com.bkanent.common.authz.HrHandoffCompletionEvidence.*;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Auth自己的已核原请求事实；不是APPROVED、ACTIVATE或可独立用于业务调用的票。 */
final class AuthHrReviewCommandStore {
    record Command(Target target,UUID request,String original,String accept,long reviewer,long department,
                   long reviewerRevision,long reviewerEpoch,long reviewerCatalog,String reviewerScope,long recipientBroker,
                   long recipientRevision,long recipientEpoch,long recipientCatalog,long deadline,long recorded,boolean originalListingRead,String digest){}
    private final AuthorizationRepository repo;
    private final Pin auth;
    private final Clock clock;
    private final long company;
    AuthHrReviewCommandStore(AuthorizationRepository repo,Pin auth,Clock clock,long company){
        if(company<1)throw denied();
        this.repo=Objects.requireNonNull(repo);this.auth=Objects.requireNonNull(auth);this.clock=Objects.requireNonNull(clock);this.company=company;
    }

    // 仅内部调用；入口须先校验真实原请求及服务身份。这里仍需要当前 Auth 已验证的原人 ingress，
    // 不保存短票/凭证，不把另一个服务提供的actor、旧approve签名当作本次审批请求。
    Command rememberVerified(Target t,UUID request,String originalRequestDigest,UserSeal accepted) {
        if(t==null||request==null||accepted==null||t.source().company()!=company)throw denied();
        if(originalRequestDigest==null||!originalRequestDigest.matches("[0-9a-f]{64}"))throw denied();
        AuthzRequestScope.requireOperation(MarketingHandoffOperations.FINALIZE);
        long actor=AuthzRequestScope.actorId();
        return repo.withWriterLock(()->{
            var verified=verifiedIngress(t,actor,accepted);
            var now=verified.now();var reviewer=verified.reviewer();var receiver=verified.receiver();
            long broker=verified.broker(),dept=verified.department();var live=verified.live();long until=live.deadline();
            boolean originalListingRead=verified.originalListingRead();String previous=verified.accept();
            var existing=load(t);
            if(existing!=null){
                if(!existing.request().equals(request)||!existing.accept().equals(previous)
                        ||existing.reviewer()!=actor||existing.department()!=dept||until<existing.deadline()
                        ||existing.originalListingRead()!=originalListingRead||!existing.original().equals(originalRequestDigest))throw denied();
                requireSameCurrent(existing,reviewer,receiver,broker,live,now);
                AuthzRequestScope.requireCurrent();
                return existing;
            }
            long recorded=now.getEpochSecond();
            String command=digest("hr-case-review-command:v1\n"+t.binding()+"\n"+request+"\n"+originalRequestDigest+"\n"+previous+"\n"
                    +actor+"\n"+dept+"\n"+reviewer.permissionRevision()+"\n"+reviewer.credentialEpoch()+"\n"+reviewer.catalogVersion()+"\n"+live.scope()+"\n"
                    +t.source().receiver()+"\n"+broker+"\n"+receiver.permissionRevision()+"\n"+receiver.credentialEpoch()+"\n"+receiver.catalogVersion()+"\n"
                    +until+"\n"+recorded+"\n"+originalListingRead);
            if(repo.jdbc().update("""
                INSERT INTO auth_hr_review_command(case_ref,version_no,target_digest,request_id,original_request_digest,accept_digest,
                  reviewer_id,reviewer_department,reviewer_revision,reviewer_epoch,reviewer_catalog,reviewer_scope_digest,recipient_id,recipient_broker,
                  recipient_revision,recipient_epoch,recipient_catalog,original_deadline,recorded_epoch,original_listing_read,command_digest)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,t.source().caseRef().toString(),t.version(),t.binding(),request.toString(),originalRequestDigest,previous,
                    actor,dept,reviewer.permissionRevision(),reviewer.credentialEpoch(),reviewer.catalogVersion(),live.scope(),t.source().receiver(),
                    broker,receiver.permissionRevision(),receiver.credentialEpoch(),receiver.catalogVersion(),until,recorded,originalListingRead,command)!=1)throw denied();
            AuthzRequestScope.requireCurrent();
            return Objects.requireNonNull(load(t));
        });
    }

    // 当前合法原用户只读同键既有待核命令。新入站原摘要不能覆盖原命令，也不用于生成新事实。
    Command observeVerified(Target t,UUID request,UserSeal accepted){
        if(t==null||request==null||accepted==null||t.source().company()!=company)throw denied();
        AuthzRequestScope.requireOperation(MarketingHandoffOperations.FINALIZE);long actor=AuthzRequestScope.actorId();
        return repo.withWriterLock(()->{
            var verified=verifiedIngress(t,actor,accepted);var actual=load(t);
            if(actual!=null){
                if(!actual.request().equals(request)||!actual.accept().equals(verified.accept())||actual.reviewer()!=actor
                        ||actual.department()!=verified.department()||actual.originalListingRead()!=verified.originalListingRead())throw denied();
                requireSameCurrent(actual,verified.reviewer(),verified.receiver(),verified.broker(),verified.live(),verified.now());
            }
            AuthzRequestScope.requireCurrent();
            return actual;
        });
    }
    private record IngressFacts(Instant now,EffectivePermissionService.Snapshot reviewer,EffectivePermissionService.Snapshot receiver,
                                long broker,long department,LiveFacts live,String accept,boolean originalListingRead){}
    private IngressFacts verifiedIngress(Target t,long actor,UserSeal accepted){
        var now=clock.instant();var ingress=AuthzRequestScope.requireCurrent();
        var reviewer=repo.snapshot(actor,now).orElseThrow(AuthHrReviewCommandStore::denied);
        if(!Long.toString(actor).equals(ingress.context().actorId())
                ||reviewer.permissionRevision()!=ingress.context().permissionRevision()
                ||reviewer.credentialEpoch()!=ingress.context().credentialEpoch()
                ||reviewer.catalogVersion()!=ingress.snapshot().catalogVersion()
                ||reviewer.businessAdmin()!=ingress.snapshot().businessAdmin()
                ||(reviewer.businessAdmin()&&!HrRolePolicyEvidence.permitsVerified(ingress)))throw denied();
        var receiver=repo.snapshot(t.source().receiver(),now).orElseThrow(AuthHrReviewCommandStore::denied);
        var qualification=HrHandoffAuthorityConfiguration.requireRecipient(repo,t,now);
        var dept=reviewer.businessIdentities().get(AuthzContract.DEPARTMENT_IDENTITY);
        if(dept==null||!dept.equals(ingress.context().departmentId())
                ||!Long.valueOf(company).equals(ingress.context().companyId()))throw denied();
        var live=checkLive(t,reviewer,receiver,qualification.broker(),dept,now);
        boolean originalListingRead=AuthzRequestScope.hasOperation("listing.read");
        // 原确认仅核实际历史动作及原清单，永远不当作当前人的活授权。
        if(accepted.issued()>now.getEpochSecond()||accepted.recipientBroker()!=qualification.broker())throw denied();
        accepted.verify(Action.RECIPIENT_ACCEPT,t,accepted.request(),t.source().receiver(),accepted.originalRequestDigest(),
                t.manifestDigest(),auth,Instant.ofEpochSecond(accepted.issued()));
        String previous=digest(Action.RECIPIENT_ACCEPT.name()+"\n"+t.binding()+"\n"+t.source().receiver()+"\n"+accepted.request()+"\n"+t.manifestDigest());
        return new IngressFacts(now,reviewer,receiver,qualification.broker(),dept,live,previous,originalListingRead);
    }

    // 只重核Auth真事实并返回限定命令；后续正式调用还必须验当前中央原案阶段/撤回、实际源页及域操作，
    // 本方法自身不签发票、更不执行任何业务。
    Command currentFacts(Target t,UUID request,String commandDigest){
        if(t==null||request==null||t.source().company()!=company)throw denied();
        if(commandDigest==null||!commandDigest.matches("[0-9a-f]{64}"))throw denied();
        return repo.withWriterLock(()->{
            var command=load(t);var now=clock.instant();
            if(command==null||!command.request().equals(request)||!command.digest().equals(commandDigest))throw denied();
            var reviewer=repo.snapshot(command.reviewer(),now).orElseThrow(AuthHrReviewCommandStore::denied);
            var receiver=repo.snapshot(t.source().receiver(),now).orElseThrow(AuthHrReviewCommandStore::denied);
            var recipient=HrHandoffAuthorityConfiguration.requireRecipient(repo,t,now);
            var live=checkLive(t,reviewer,receiver,recipient.broker(),command.department(),now);
            requireSameCurrent(command,reviewer,receiver,recipient.broker(),live,now);
            return command;
        });
    }
    record CurrentObservation(HrHandoffInventoryEvidenceRpc.CurrentState state,String withdrawnPermission){}
    // 只有本库已经保存的确切原命令能得到当前的明确失效事实。未知、缺主体或传输异常不伪报撤权。
    CurrentObservation inspectCurrent(Target t,UUID request,String commandDigest){
        return repo.withWriterLock(()->{
            var original=load(t);var now=clock.instant();
            if(original==null||!original.request().equals(request)||!original.digest().equals(commandDigest))throw denied();
            var reviewer=repo.snapshot(original.reviewer(),now).orElseThrow(()->new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE));
            var receiver=repo.snapshot(t.source().receiver(),now).orElseThrow(()->new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE));
            if(original.deadline()<=now.getEpochSecond())
                return new CurrentObservation(HrHandoffInventoryEvidenceRpc.CurrentState.DEADLINE_EXPIRED,null);
            if("ACTIVE".equals(reviewer.status())&&(reviewer.grantDeadline()==null||now.isBefore(reviewer.grantDeadline()))
                    &&!reviewer.permissionSet().contains(MarketingHandoffOperations.FINALIZE))
                return new CurrentObservation(HrHandoffInventoryEvidenceRpc.CurrentState.PERMISSION_WITHDRAWN,MarketingHandoffOperations.FINALIZE);
            if(!"ACTIVE".equals(reviewer.status())||!"ACTIVE".equals(receiver.status())
                    ||original.reviewerRevision()!=reviewer.permissionRevision()||original.reviewerEpoch()!=reviewer.credentialEpoch()
                    ||original.reviewerCatalog()!=reviewer.catalogVersion()||original.recipientRevision()!=receiver.permissionRevision()
                    ||original.recipientEpoch()!=receiver.credentialEpoch()||original.recipientCatalog()!=receiver.catalogVersion())
                return new CurrentObservation(HrHandoffInventoryEvidenceRpc.CurrentState.AUTH_CONTEXT_CHANGED,null);
            if(!Long.valueOf(company).equals(reviewer.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                    ||!Long.valueOf(original.department()).equals(reviewer.businessIdentities().get(AuthzContract.DEPARTMENT_IDENTITY))
                    ||!Long.valueOf(company).equals(receiver.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                    ||!Long.valueOf(t.originalStore()).equals(receiver.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))
                    ||!Long.valueOf(original.recipientBroker()).equals(receiver.businessIdentities().get("BROKER")))
                return new CurrentObservation(HrHandoffInventoryEvidenceRpc.CurrentState.AUTH_CONTEXT_CHANGED,null);
            // 原独审明确有过专项范围。实际本库现范围缺失/改变是原上下文失效，不伪称通用权限已撤。
            try{
                var scope=HrHandoffAuthorityConfiguration.reviewerScopeEvidence(repo,original.reviewer(),company,original.department(),t.originalStore(),now);
                if(!original.reviewerScope().equals(scope.identity()))
                    return new CurrentObservation(HrHandoffInventoryEvidenceRpc.CurrentState.AUTH_CONTEXT_CHANGED,null);
            }catch(AuthzException blocked){
                if(blocked.code()!=AuthzErrorCode.PERMISSION_DENIED)throw blocked;
                return new CurrentObservation(HrHandoffInventoryEvidenceRpc.CurrentState.AUTH_CONTEXT_CHANGED,null);
            }
            // 当前两版本完全一致才可继续原核验；其它无法证实的范围问题仍拒绝、不猜被撤的权限码。
            var recipient=HrHandoffAuthorityConfiguration.requireRecipient(repo,t,now);
            var live=checkLive(t,reviewer,receiver,recipient.broker(),original.department(),now);
            requireSameCurrent(original,reviewer,receiver,recipient.broker(),live,now);
            return new CurrentObservation(HrHandoffInventoryEvidenceRpc.CurrentState.CURRENT,null);
        });
    }
    private record LiveFacts(long deadline,String scope) { }
    private LiveFacts checkLive(Target t,EffectivePermissionService.Snapshot reviewer,EffectivePermissionService.Snapshot receiver,long broker,long dept,Instant now){
        if(reviewer.userId()==t.source().outgoing()||reviewer.userId()==t.source().receiver()
                ||!"ACTIVE".equals(reviewer.status())||reviewer.businessAdmin()&&!reviewer.roleOnlyMode()
                ||!reviewer.hasPermission(MarketingHandoffOperations.FINALIZE,now)
                ||!Long.valueOf(company).equals(reviewer.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                ||!Long.valueOf(dept).equals(reviewer.businessIdentities().get(AuthzContract.DEPARTMENT_IDENTITY))
                ||receiver.userId()!=t.source().receiver()||broker<1)throw denied();
        HrHandoffAuthorityConfiguration.requireHistoricalStore(repo,t,now);
        var scope=HrHandoffAuthorityConfiguration.reviewerScopeEvidence(repo,reviewer.userId(),company,dept,t.originalStore(),now);
        long limit=scope.until();
        if(reviewer.grantDeadline()!=null)limit=Math.min(limit,reviewer.grantDeadline().getEpochSecond());
        if(receiver.grantDeadline()!=null)limit=Math.min(limit,receiver.grantDeadline().getEpochSecond());
        if(limit<=now.getEpochSecond())throw new AuthzException(AuthzErrorCode.EXPIRED);
        return new LiveFacts(limit,scope.identity());
    }
    private static void requireSameCurrent(Command cmd,EffectivePermissionService.Snapshot reviewer,
                                           EffectivePermissionService.Snapshot receiver,long broker,LiveFacts live,Instant now){
        if(cmd.deadline()<=now.getEpochSecond()||live.deadline()<cmd.deadline())throw new AuthzException(AuthzErrorCode.EXPIRED);
        if(cmd.reviewer()!=reviewer.userId()||cmd.reviewerRevision()!=reviewer.permissionRevision()
                ||cmd.reviewerEpoch()!=reviewer.credentialEpoch()||cmd.reviewerCatalog()!=reviewer.catalogVersion()||!cmd.reviewerScope().equals(live.scope())
                ||cmd.target().source().receiver()!=receiver.userId()||cmd.recipientBroker()!=broker
                ||cmd.recipientRevision()!=receiver.permissionRevision()||cmd.recipientEpoch()!=receiver.credentialEpoch()
                ||cmd.recipientCatalog()!=receiver.catalogVersion())throw denied();
    }
    private Command load(Target t){
        var rows=repo.jdbc().query("""
             SELECT target_digest,request_id,original_request_digest,accept_digest,reviewer_id,reviewer_department,
             reviewer_revision,reviewer_epoch,reviewer_catalog,reviewer_scope_digest,recipient_id,recipient_broker,recipient_revision,recipient_epoch,
             recipient_catalog,original_deadline,recorded_epoch,original_listing_read,command_digest FROM auth_hr_review_command
             WHERE case_ref=? AND version_no=? FOR UPDATE
             """,(r,n)->{
                if(!t.binding().equals(r.getString(1))||t.source().receiver()!=r.getLong(11))throw denied();
                var command=new Command(t,UUID.fromString(r.getString(2)),r.getString(3),r.getString(4),r.getLong(5),r.getLong(6),
                    r.getLong(7),r.getLong(8),r.getLong(9),r.getString(10),r.getLong(12),r.getLong(13),r.getLong(14),r.getLong(15),r.getLong(16),r.getLong(17),r.getBoolean(18),r.getString(19));
                if(!command.digest().equals(commandDigest(command)))throw denied();
                return command;
             },t.source().caseRef().toString(),t.version());
        if(rows.size()>1)throw denied();
        return rows.isEmpty()?null:rows.get(0);
    }
    private static String commandDigest(Command c){
        return digest("hr-case-review-command:v1\n"+c.target().binding()+"\n"+c.request()+"\n"+c.original()+"\n"+c.accept()+"\n"
                +c.reviewer()+"\n"+c.department()+"\n"+c.reviewerRevision()+"\n"+c.reviewerEpoch()+"\n"+c.reviewerCatalog()+"\n"+c.reviewerScope()+"\n"
                +c.target().source().receiver()+"\n"+c.recipientBroker()+"\n"+c.recipientRevision()+"\n"+c.recipientEpoch()+"\n"+c.recipientCatalog()+"\n"
                +c.deadline()+"\n"+c.recorded()+"\n"+c.originalListingRead());
    }
    private static AuthzException denied(){return new AuthzException(AuthzErrorCode.PERMISSION_DENIED);}
}
