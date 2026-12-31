package com.bkanent.auth.rpc;

import com.bkanent.auth.authorization.AuthorizationRepository;
import com.bkanent.auth.authorization.EffectivePermissionService;
import com.bkanent.auth.authorization.ListingRegistrationStoreAdmission;
import com.bkanent.auth.authorization.ListingCommissionReviewStoreAdmission;
import com.bkanent.auth.authorization.ListingCommissionRateStoreAdmission;
import com.bkanent.auth.authorization.ListingCommissionRefundScopeAdmission;
import com.bkanent.auth.authorization.SalesReportScopeAdmission;
import com.bkanent.auth.authorization.ReviewAssigneeScopeAdmission;
import com.bkanent.auth.config.AuthAuthorizationProperties;
import com.bkanent.auth.service.AuthTokenService;
import com.bkanent.common.authz.*;
import com.bkanent.common.listing.StudioListingApplication;
import com.bkanent.common.security.ServiceIdentityCrypto;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@DubboService(version = "1.0", group = "authorization", serialization = "fastjson2ctor",
        preferSerialization = "fastjson2ctor")
@ConditionalOnProperty(prefix = "auth.authorization", name = "enabled", havingValue = "true")
public class AuthAuthorizationRpcServiceImpl implements AuthAuthorizationRpcService {
    private static final String AUTH_AUDIENCE = "auth-service";
    private boolean hrBuyerRegistration;
    @org.springframework.beans.factory.annotation.Value("${"+SigningWaitlistQualification.AUTH_SWITCH+":false}")
    private boolean signingWaitlistCurrentCheck;
    @Autowired
    void configureHrBuyerRegistration(org.springframework.core.env.Environment e){
        if(!e.getProperty("handoff.hr-rehearsal.listing-collaboration-buyer-registration-enabled",Boolean.class,false))return;
        if(!e.acceptsProfiles(org.springframework.core.env.Profiles.of(HrHandoffIngress.PROFILE)))
            throw new IllegalStateException("交接后首次双经纪登记仅限隔离环境");
        HandoffIsolatedAdminSupport.requireLoopback(e);
        hrBuyerRegistration=true;
    }
    private boolean hrScopeForInvite;
    @Autowired
    void configureHrScopeForInvite(org.springframework.core.env.Environment e){
        if(!e.getProperty("handoff.hr-rehearsal.listing-scope-admission-enabled",Boolean.class,false))return;
        if(!e.acceptsProfiles(org.springframework.core.env.Profiles.of(HrHandoffIngress.PROFILE)))
            throw new IllegalStateException("双经纪原店围栏仅在隔离运行");
        HandoffIsolatedAdminSupport.requireLoopback(e);
        hrScopeForInvite=true;
    }
    private final AuthTokenService tokens;
    private final AuthorizationRepository repository;
    private final AuthAuthorizationProperties properties;
    private final PrivateKey signingKey;
    private final Map<String, PublicKey> authorityKeys;
    private final Clock clock;
    private org.springframework.beans.factory.ObjectProvider<com.bkanent.auth.authorization.redis.AuthorizationOutboxPublisher> publisher;

    @Autowired
    public void setPublisher(org.springframework.beans.factory.ObjectProvider<com.bkanent.auth.authorization.redis.AuthorizationOutboxPublisher> publisher) {
        this.publisher = publisher;
    }

    @Autowired
    public AuthAuthorizationRpcServiceImpl(AuthTokenService tokens, AuthorizationRepository repository,
                                           AuthAuthorizationProperties properties) {
        this(tokens, repository, properties, Clock.systemUTC());
    }

    /** Clock injection keeps deadline and authority-race tests deterministic. */
    public AuthAuthorizationRpcServiceImpl(AuthTokenService tokens, AuthorizationRepository repository,
                                           AuthAuthorizationProperties properties, Clock clock) {
        this.clock = Objects.requireNonNull(clock);
        this.tokens = tokens;
        this.repository = repository;
        this.properties = properties;
        this.signingKey = properties.signingKey();
        this.authorityKeys = Map.of(properties.getResponseKeyId(),
                ServiceIdentityCrypto.decodePublicKey(properties.getResponsePublicKey()));
    }

    @Override
    public AuthzResponse resolveRequestAuthorization(String token, RequestBinding binding, CallerProof proof) {
        return resolveRequest(token,binding,proof,false);
    }

    @Override
    public AuthzResponse resolveRequestAuthorizationWithHrPolicy(String token,RequestBinding binding,CallerProof proof){
        require(binding!=null&&"gateway".equals(binding.callerService())&&java.util.Set.of("customer-service","listing-master-service","marketing-content-service","agent-service").contains(binding.audience()),
                AuthzErrorCode.PERMISSION_DENIED);
        return resolveRequest(token,binding,proof,true);
    }

    private AuthzResponse resolveRequest(String token,RequestBinding binding,CallerProof proof,boolean hrPolicyOptIn){
        try {
            Instant checkedAt = clock.instant();
            require(binding != null && proof != null, AuthzErrorCode.AUTHENTICATION_REQUIRED);
            require(binding.issuedAtEpochSecond() <= checkedAt.getEpochSecond()
                    && binding.expiresAtEpochSecond() > checkedAt.getEpochSecond(), AuthzErrorCode.EXPIRED);
            String requestHash = AuthzCanonicalHash.resolveRequestHash(token, binding);
            AuthAuthorizationProperties.TrustedCaller caller = verifyProof(proof, binding.callerService(),
                    AUTH_AUDIENCE, AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION, binding.requestId(),
                    requestHash, binding.nonce(), checkedAt);
            require(caller.getAudiences().contains(binding.audience()), AuthzErrorCode.PERMISSION_DENIED);
            AuthTokenService.TokenPrincipal principal = accessPrincipal(token, checkedAt);
            var facts = load(principal.userId(), checkedAt);
            long hardDeadline = AuthzDeadlines.entryRunHardDeadline(checkedAt.getEpochSecond(),
                    principal.expiresAt(), deadline(facts));
            requireCurrent(facts);
            consume(proof, checkedAt);
            var admitted=response(facts, AuthzOperationPolicy.contextOperations(facts.permissions()),
                    binding.audience(), binding.requestId(), binding.runId(),
                    binding.sessionId(), binding.policyDigest(), requestHash, binding.nonce(), checkedAt,
                    hardDeadline, hardDeadline);
            // 必须是本次真实权限计算所得的纯角色模式，默认入口和其他主体仍返回原三件事实。
            if(hrPolicyOptIn&&facts.businessAdmin()&&facts.roleOnlyMode()){
                var evidence=HrRolePolicyEvidence.sign(admitted,checkedAt,properties.getResponseKeyId(),signingKey);
                admitted=new AuthzResponse(admitted.snapshot(),admitted.context(),admitted.freshness(),evidence);
            }
            return registerActive(admitted);
        } catch (AuthzException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    @Override
    public AuthzResponse bindExecution(AuthzResponse ingress, ExecutionBinding binding, CallerProof proof) {
        try {
            Instant now = clock.instant();
            require(ingress != null && binding != null && proof != null, AuthzErrorCode.AUTHENTICATION_REQUIRED);
            AuthzSignature.verifyExecutionBinding(ingress, binding, authorityKeys, now);
            String requestHash = AuthzCanonicalHash.executionBindingRequestHash(ingress, binding);
            var caller = verifyProof(proof, binding.callerService(), AUTH_AUDIENCE, AuthzRpcOperation.BIND_EXECUTION,
                    binding.requestId(), requestHash, binding.nonce(), now);
            require(caller.getAudiences().contains(binding.callerService()), AuthzErrorCode.PERMISSION_DENIED);
            require(caller.getPermissionCodes().containsAll(
                    AuthzOperationPolicy.requiredPermissions(binding.operations())), AuthzErrorCode.PERMISSION_DENIED);
            // Nonce admission, immutable ingress fact, version recheck and signing join one writer transaction.
            // No token lookup, publication, network or business-resource operation occurs under this lock.
            AuthzResponse bound = repository.withWriterLock(() -> {
                Instant checkedAt = clock.instant();
                AuthzSignature.verifyExecutionBinding(ingress, binding, authorityKeys, checkedAt);
                AuthorizationContext original = ingress.context();
                var facts = load(Long.parseLong(original.actorId()), checkedAt);
                require(facts.permissionRevision() == original.permissionRevision()
                        && facts.credentialEpoch() == original.credentialEpoch()
                        && AuthzCanonicalHash.snapshotHash(snapshot(facts)).equals(original.permissionHash()),
                        AuthzErrorCode.CONTEXT_CONFLICT);
                require(facts.permissions().containsAll(
                        AuthzOperationPolicy.requiredPermissions(binding.operations())), AuthzErrorCode.PERMISSION_DENIED);
                requireCurrent(facts);
                long expiry = AuthzDeadlines.contextExpiresAt(checkedAt.getEpochSecond(),
                        original.expiresAtEpochSecond(), original.runHardDeadlineEpochSecond(), deadline(facts));
                require(expiry > checkedAt.getEpochSecond(), AuthzErrorCode.EXPIRED);
                AuthzResponse response = response(facts, binding.operations(), original.audience(), binding.requestId(),
                        binding.runId(), binding.sessionId(), original.policyDigest(), requestHash, binding.nonce(),
                        checkedAt, expiry, original.runHardDeadlineEpochSecond());
                Instant admittedAt = clock.instant();
                AuthzSignature.verifyExecutionBindingResponse(ingress, binding, response, authorityKeys, admittedAt);
                verifyProof(proof, binding.callerService(), AUTH_AUDIENCE, AuthzRpcOperation.BIND_EXECUTION,
                        binding.requestId(), requestHash, binding.nonce(), admittedAt);
                consume(proof, admittedAt);
                var result = repository.bindIngressExecution(binding.ingressRequestHash(),
                        AuthzCanonicalHash.executionBindingTupleHash(ingress, binding), facts.userId(),
                        binding.callerService(), binding.runId(), binding.sessionId(), binding.policyDigest(),
                        AuthzCanonicalHash.executionOperationsHash(binding.operations()), binding.executionHash(),
                        expiry, original.runHardDeadlineEpochSecond(), facts.permissionRevision(), facts.credentialEpoch());
                require(result == AuthorizationRepository.BindingResult.CREATED
                        || result == AuthorizationRepository.BindingResult.IDEMPOTENT, AuthzErrorCode.CONTEXT_CONFLICT);
                requireCurrent(facts);
                Instant completedAt = clock.instant();
                AuthzSignature.verifyExecutionBindingResponse(ingress, binding, response, authorityKeys, completedAt);
                verifyProof(proof, binding.callerService(), AUTH_AUDIENCE, AuthzRpcOperation.BIND_EXECUTION,
                        binding.requestId(), requestHash, binding.nonce(), completedAt);
                return response;
            });
            return registerActive(bound);
        } catch (AuthzException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    @Override
    public StudioListingApplication.SubmissionGrant bindStudioListingSubmission(StudioListingApplication.Command command,
            StudioListingApplication.Delegation parent, ExecutionBinding child, CallerProof proof) {
        return listingSubmission(command,parent,child,null,null,null,null,proof);
    }
    @Override
    public boolean admitStudioListingApproval(StudioListingApplication.Command command,StudioListingApplication.Delegation parent,ExecutionBinding child,RequestBinding request,String credentialDigest,StudioScopedAction.ApprovalAnchor approval,CallerProof proof){
        require(approval!=null,AuthzErrorCode.INVALID_ARGUMENT);listingSubmission(command,parent,child,request,credentialDigest,approval,null,proof);return true;
    }
    @Override
    public StudioListingApplication.SubmissionGrant bindStudioListingApprovedSubmission(StudioListingApplication.Command command,StudioListingApplication.Delegation parent,ExecutionBinding child,RequestBinding request,String credentialDigest,StudioScopedAction.ApprovalResume resume,CallerProof proof){
        require(resume!=null,AuthzErrorCode.INVALID_ARGUMENT);return listingSubmission(command,parent,child,request,credentialDigest,null,resume,proof);
    }
    private StudioListingApplication.SubmissionGrant listingSubmission(StudioListingApplication.Command command,StudioListingApplication.Delegation parent,
            ExecutionBinding child,RequestBinding request,String credentialDigest,StudioScopedAction.ApprovalAnchor admitted,StudioScopedAction.ApprovalResume resume,CallerProof proof){
        require(properties.isStudioListingSubmissionEnabled(), AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        require(command != null && parent != null && child != null && proof != null, AuthzErrorCode.AUTHENTICATION_REQUIRED);
        try {
            var rpc=admitted!=null?StudioScopedAction.ADMIT_RPC:resume!=null?StudioScopedAction.RESUME_RPC:StudioListingApplication.BIND_RPC;
            String callerHash=admitted==null&&resume==null?StudioListingApplication.submissionBindingHash(command,parent,child):
                StudioListingApplication.approvalBindingHash(command,parent,child,request,credentialDigest,admitted,resume);
            var gateway = parent.ingress();
            var original = parent.execution();
            var caller = verifyProof(proof, StudioListingApplication.AGENT, AUTH_AUDIENCE, rpc,
                    child.requestId(), callerHash, child.nonce(), clock.instant());
            require(caller.getAudiences().contains(StudioListingApplication.AGENT)
                    && caller.getPermissionCodes().contains(StudioListingApplication.OPERATION)
                    && !authorityKeys.containsValue(ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey())),
                    AuthzErrorCode.PERMISSION_DENIED);
            // 原显式安全回调只在已有原批次登记时有效，不能代替原办理指令。
            if(admitted!=null||resume!=null)require(request!=null&&"gateway".equals(request.callerService())&&StudioListingApplication.AGENT.equals(request.audience())
                    &&"POST".equals(request.method())&&request.query().isEmpty()&&request.runId()==null&&request.sessionId()==null
                    &&gateway.context().requestHash().equals(AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest,request))
                    &&(resume==null?request.targetPath().matches("/agent/studio/v3/conversations/[A-Za-z0-9._:-]{1,128}/messages"):
                    "/agent/supervisor/approvals/callback".equals(request.targetPath())&&resume.approvalExecutionHash().equals(original.executionHash())),AuthzErrorCode.PERMISSION_DENIED);
            // 专用操作、其他主体/作用域和待送审房源版本均不能替换。
            require(parent.issuerProof() == null && StudioListingApplication.AGENT.equals(original.callerService())
                    && original.callerService().equals(child.callerService()) && original.actorId().equals(child.actorId())
                    && original.runId().equals(child.runId()) && original.sessionId().equals(child.sessionId())
                    && command.runId().equals(original.runId())
                    && command.authHash().equals(AuthzCanonicalHash.signedResponseHash(gateway))
                    && !original.executionHash().equals(child.executionHash()) && command.digest().equals(child.executionHash())
                    && original.operations().equals(gateway.context().allowedOperations())
                    && original.operations().contains(StudioListingApplication.OPERATION)
                    && List.of(StudioListingApplication.OPERATION).equals(child.operations())
                    && !original.requestId().equals(child.requestId()) && !original.nonce().equals(child.nonce()),
                    AuthzErrorCode.PERMISSION_DENIED);
            return repository.withWriterLock(() -> {
                var checkedAt = clock.instant();
                AuthzSignature.verifyExecutionBindingResponse(gateway, original, parent.bound(), authorityKeys, checkedAt);
                AuthzSignature.verifyExecutionBinding(gateway, child, authorityKeys, checkedAt);
                var ctx = parent.bound().context(); long actor = Long.parseLong(ctx.actorId());
                var facts = load(actor, checkedAt);
                requireCurrent(facts);
                require(facts.roleOnlyMode() && facts.permissionRevision() == ctx.permissionRevision()
                        && facts.credentialEpoch() == ctx.credentialEpoch()
                        && AuthzCanonicalHash.snapshotHash(snapshot(facts)).equals(ctx.permissionHash())
                        && facts.hasPermission(StudioListingApplication.OPERATION, checkedAt)
                        && ctx.businessIdentities().getOrDefault("BROKER", 0L) > 0
                        && ctx.companyId() != null && ctx.orgStoreId() != null
                        && repository.hasUniqueCurrentStore(actor, ctx.companyId(), ctx.orgStoreId(), checkedAt),
                        AuthzErrorCode.PERMISSION_DENIED);
                if(admitted!=null||resume!=null)require(java.util.stream.Stream.of("customer.read","customer.read.all").anyMatch(x->original.operations().contains(x)&&facts.hasPermission(x,checkedAt)),AuthzErrorCode.PERMISSION_DENIED);
                long until = Math.min(parent.deadline(), Math.min(child.expiresAtEpochSecond(), proof.expiresAtEpochSecond()));
                if(request!=null)until=Math.min(until,request.expiresAtEpochSecond());
                if (deadline(facts) != null) until = Math.min(until, deadline(facts));
                require(checkedAt.getEpochSecond() < until, AuthzErrorCode.EXPIRED);
                if(admitted!=null){
                    require(repository.recordStudioApproval(actor,original.ingressRequestHash(),AuthzCanonicalHash.executionBindingTupleHash(gateway,original),
                        command.workId(),command.runId(),original.sessionId(),command.intentHash(original.sessionId()),admitted,request),AuthzErrorCode.CONTEXT_CONFLICT);
                    var done=clock.instant();verifyProof(proof,StudioListingApplication.AGENT,AUTH_AUDIENCE,rpc,child.requestId(),callerHash,child.nonce(),done);
                    consume(proof,done);return null;
                }
                if(resume!=null)repository.studioApprovalOriginal(actor,command.workId(),command.runId(),original.sessionId(),command.intentHash(original.sessionId()),resume.original());
                else require(!repository.hasStudioScopedApproval(actor,command.workId(),command.runId()),AuthzErrorCode.PERMISSION_DENIED);
                require(repository.recordStudioListingSubmission(actor, original.runId(), command.workId(),
                        original.ingressRequestHash(), AuthzCanonicalHash.executionBindingTupleHash(gateway, original),
                        command.digest()), AuthzErrorCode.CONTEXT_CONFLICT);
                // 子票仍关联最初入口与原硬截止，不续期，不覆盖通用绑定，不创建新入口。
                var bound = response(facts, child.operations(), child.callerService(), child.requestId(), child.runId(),
                        child.sessionId(), child.policyDigest(), AuthzCanonicalHash.executionBindingRequestHash(gateway, child),
                        child.nonce(), checkedAt, until, ctx.runHardDeadlineEpochSecond());
                var completed = clock.instant();
                verifyProof(proof, StudioListingApplication.AGENT, AUTH_AUDIENCE, rpc,
                        child.requestId(), callerHash, child.nonce(), completed);
                consume(proof, completed);
                var grant = StudioListingApplication.issue(command, gateway, child, bound, completed, until,
                        properties.getResponseKeyId(), signingKey);
                new StudioListingApplication.Delegation(gateway, child, bound, grant.issuerProof())
                        .verify(command, authorityKeys, clock.instant());
                return grant;
            });
        } catch (AuthzException failure) { throw failure; }
        catch (RuntimeException unavailable) { throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
    }

    @Override
    public StudioScopedAction.Grant bindStudioScopedAction(StudioScopedAction.Command c,StudioScopedAction.Delegation parent,
            ExecutionBinding child,RequestBinding ingress,String credentialDigest,CallerProof proof){
        return scopedIssue(c,parent,child,ingress,credentialDigest,null,null,proof);
    }
    @Override
    public boolean admitStudioScopedApproval(StudioScopedAction.Command c,StudioScopedAction.Delegation parent,
            ExecutionBinding child,RequestBinding ingress,String credentialDigest,StudioScopedAction.ApprovalAnchor approval,CallerProof proof){
        require(approval!=null,AuthzErrorCode.INVALID_ARGUMENT);
        scopedIssue(c,parent,child,ingress,credentialDigest,approval,null,proof);
        return true;
    }
    @Override
    public StudioScopedAction.Grant bindStudioScopedApprovedAction(StudioScopedAction.Command c,StudioScopedAction.Delegation parent,
            ExecutionBinding child,RequestBinding ingress,String credentialDigest,StudioScopedAction.ApprovalResume resume,CallerProof proof){
        require(resume!=null,AuthzErrorCode.INVALID_ARGUMENT);
        return scopedIssue(c,parent,child,ingress,credentialDigest,null,resume,proof);
    }
    private StudioScopedAction.Grant scopedIssue(StudioScopedAction.Command c,StudioScopedAction.Delegation parent,
            ExecutionBinding child,RequestBinding ingress,String credentialDigest,StudioScopedAction.ApprovalAnchor admitted,StudioScopedAction.ApprovalResume resume,CallerProof proof){
        require(properties.isStudioScopedActionEnabled(),AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        require(c!=null&&parent!=null&&child!=null&&ingress!=null&&credentialDigest!=null&&proof!=null,AuthzErrorCode.AUTHENTICATION_REQUIRED);
        try{
            var op=c.action();var gateway=parent.ingress();var original=parent.execution();
            var rpc=admitted!=null?StudioScopedAction.ADMIT_RPC:resume!=null?StudioScopedAction.RESUME_RPC:StudioScopedAction.BIND_RPC;
            String callerHash=admitted==null&&resume==null?StudioScopedAction.bindingHash(c,parent,child,ingress,credentialDigest):
                StudioScopedAction.approvalBindingHash(c,parent,child,ingress,credentialDigest,admitted,resume);
            var caller=verifyProof(proof,StudioScopedAction.AGENT,AUTH_AUDIENCE,rpc,child.requestId(),callerHash,child.nonce(),clock.instant());
            require(caller.getAudiences().contains(StudioScopedAction.AGENT)&&caller.getPermissionCodes().containsAll(op.permissions())
                &&!authorityKeys.containsValue(ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey())),AuthzErrorCode.PERMISSION_DENIED);
            // 仅允许首次原 V3 指令，或已登记原批次且与当前真实原批准回调绑定的执行。
            require(parent.issuerProof()==null&&StudioScopedAction.AGENT.equals(original.callerService())
                &&"gateway".equals(ingress.callerService())&&StudioScopedAction.AGENT.equals(ingress.audience())
                &&"POST".equals(ingress.method())&&(resume==null?ingress.targetPath().matches("/agent/studio/v3/conversations/[A-Za-z0-9._:-]{1,128}/messages"):
                    "/agent/supervisor/approvals/callback".equals(ingress.targetPath())&&resume.approvalExecutionHash().equals(original.executionHash()))
                &&ingress.query().isEmpty()&&ingress.runId()==null&&ingress.sessionId()==null
                &&gateway.context().requestHash().equals(AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest,ingress))
                &&original.callerService().equals(child.callerService())&&original.actorId().equals(child.actorId())
                &&original.runId().equals(child.runId())&&original.sessionId().equals(child.sessionId())
                &&c.runId().equals(original.runId())&&c.sessionId().equals(original.sessionId())
                &&c.authHash().equals(AuthzCanonicalHash.signedResponseHash(gateway))&&!original.executionHash().equals(child.executionHash())
                &&c.digest().equals(child.executionHash())&&original.operations().equals(gateway.context().allowedOperations())
                &&original.operations().containsAll(op.permissions())&&op.permissions().equals(child.operations())
                &&!original.requestId().equals(child.requestId())&&!original.nonce().equals(child.nonce()),AuthzErrorCode.PERMISSION_DENIED);
            return repository.withWriterLock(()->{
                var at=clock.instant();AuthzSignature.verifyExecutionBindingResponse(gateway,original,parent.bound(),authorityKeys,at);
                AuthzSignature.verifyExecutionBinding(gateway,child,authorityKeys,at);
                var ctx=parent.bound().context();long actor=Long.parseLong(ctx.actorId());var facts=load(actor,at);requireCurrent(facts);
                require(facts.roleOnlyMode()&&facts.permissionRevision()==ctx.permissionRevision()&&facts.credentialEpoch()==ctx.credentialEpoch()
                    &&AuthzCanonicalHash.snapshotHash(snapshot(facts)).equals(ctx.permissionHash())&&op.permissions().stream().allMatch(permission->facts.hasPermission(permission,at))
                    &&ctx.companyId()!=null&&ctx.companyId()>0,AuthzErrorCode.PERMISSION_DENIED);
                if(op.requiresBroker())require(ctx.businessIdentities().getOrDefault("BROKER",0L)>0&&ctx.orgStoreId()!=null
                    &&repository.hasUniqueCurrentStore(actor,ctx.companyId(),ctx.orgStoreId(),at),AuthzErrorCode.PERMISSION_DENIED);
                // 原读取前提照常核验，不转授给下游写入口。
                if(Set.of(StudioScopedAction.Action.SIGNING_PRECHECK,StudioScopedAction.Action.SIGNING_DRAFT,StudioScopedAction.Action.VIEWING_FORMAL_BOOK,StudioScopedAction.Action.VIEWING_TEMPORARY_BOOK).contains(op))
                    require(java.util.stream.Stream.of("customer.read","customer.read.all").anyMatch(x->original.operations().contains(x)&&facts.hasPermission(x,at)),AuthzErrorCode.PERMISSION_DENIED);
                if(op==StudioScopedAction.Action.VIEWING_FORMAL_BOOK||op==StudioScopedAction.Action.VIEWING_TEMPORARY_BOOK)
                    require(java.util.stream.Stream.of("listing.read","listing.read.all").anyMatch(x->original.operations().contains(x)&&facts.hasPermission(x,at))
                        &&original.operations().contains("listing.viewing.appointment.read.own")&&facts.hasPermission("listing.viewing.appointment.read.own",at),AuthzErrorCode.PERMISSION_DENIED);
                long until=Math.min(parent.deadline(),Math.min(child.expiresAtEpochSecond(),Math.min(proof.expiresAtEpochSecond(),ingress.expiresAtEpochSecond())));
                if(deadline(facts)!=null)until=Math.min(until,deadline(facts));
                var origin=resume==null?new AuthorizationRepository.StudioScopedOriginal(ingress.bodyHash(),ingress.issuedAtEpochSecond()):
                    repository.studioScopedApprovalOriginal(actor,c,resume.original());
                if(admitted==null&&resume==null)
                    require(!repository.hasStudioScopedApproval(actor,c.workId(),c.runId()),AuthzErrorCode.PERMISSION_DENIED);
                StudioScopedAction.DayStore dayStore=null;
                if(op.requiresDayStore()){
                    var d=repository.studioScopedDay(actor,ctx.companyId(),Instant.ofEpochSecond(origin.at()),at);
                    dayStore=d.proof();until=Math.min(until,Math.min(d.until(),at.plusSeconds(5).getEpochSecond()));
                    require(Long.valueOf(dayStore.current().business()).equals(ctx.businessIdentities().get("STORE"))&&Long.valueOf(dayStore.current().organization()).equals(ctx.orgStoreId()),AuthzErrorCode.PERMISSION_DENIED);
                }
                require(at.getEpochSecond()<until,AuthzErrorCode.EXPIRED);
                if(admitted!=null){
                    require(repository.recordStudioScopedApproval(actor,original.ingressRequestHash(),AuthzCanonicalHash.executionBindingTupleHash(gateway,original),c,admitted,ingress),AuthzErrorCode.CONTEXT_CONFLICT);
                    var done=clock.instant();verifyProof(proof,StudioScopedAction.AGENT,AUTH_AUDIENCE,rpc,child.requestId(),callerHash,child.nonce(),done);
                    consume(proof,done);return null; // 只登记原确认批次，不签发可执行子凭证。
                }
                require(repository.recordStudioScopedAction(actor,original.runId(),c.workId(),original.ingressRequestHash(),
                    AuthzCanonicalHash.executionBindingTupleHash(gateway,original),c.digest()),AuthzErrorCode.CONTEXT_CONFLICT);
                var bound=response(facts,child.operations(),child.callerService(),child.requestId(),child.runId(),child.sessionId(),child.policyDigest(),
                    AuthzCanonicalHash.executionBindingRequestHash(gateway,child),child.nonce(),at,until,ctx.runHardDeadlineEpochSecond());
                var done=clock.instant();verifyProof(proof,StudioScopedAction.AGENT,AUTH_AUDIENCE,rpc,child.requestId(),callerHash,child.nonce(),done);
                consume(proof,done);var grant=StudioScopedAction.issue(c,gateway,child,bound,done,until,properties.getResponseKeyId(),signingKey,dayStore,origin.bodyHash());
                new StudioScopedAction.Delegation(gateway,child,bound,grant.issuerProof()).verify(c,authorityKeys,clock.instant());return grant;
            });
        }catch(AuthzException failure){throw failure;}catch(RuntimeException unavailable){throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    }

    @Override
    public AuthzResponse refreshAuthorization(String token, AuthorizationContext original,
                                              RequestBinding binding, CallerProof proof) {
        try {
            Instant checkedAt = clock.instant();
            require(original != null && binding != null && proof != null, AuthzErrorCode.AUTHENTICATION_REQUIRED);
            AuthzSignature.verifyRefreshBinding(original, binding, authorityKeys, checkedAt);
            String requestHash = AuthzCanonicalHash.refreshRequestHash(token, original, binding);
            var caller = verifyProof(proof, binding.callerService(), AUTH_AUDIENCE,
                    AuthzRpcOperation.REFRESH_AUTHORIZATION, binding.requestId(), requestHash,
                    binding.nonce(), checkedAt);
            require(caller.getAudiences().contains(original.audience()), AuthzErrorCode.PERMISSION_DENIED);
            var principal = accessPrincipal(token, checkedAt);
            require(Long.toString(principal.userId()).equals(original.actorId()), AuthzErrorCode.CONTEXT_CONFLICT);
            // Start the freshness window before the authoritative read, not at response completion.
            checkedAt = clock.instant();
            var facts = load(principal.userId(), checkedAt);
            require(facts.credentialEpoch() == original.credentialEpoch()
                    && facts.permissionRevision() >= original.permissionRevision(), AuthzErrorCode.CONTEXT_CONFLICT);
            require(facts.businessIdentities().equals(original.businessIdentities()), AuthzErrorCode.CONTEXT_CONFLICT);
            require(facts.permissionRevision() != original.permissionRevision()
                    || AuthzCanonicalHash.snapshotHash(snapshot(facts)).equals(original.permissionHash()),
                    AuthzErrorCode.CONTEXT_CONFLICT);
            List<String> operations = original.allowedOperations().stream()
                    .filter(facts.permissions()::contains).toList();
            long expiry = Math.min(principal.expiresAt(), AuthzDeadlines.contextExpiresAt(checkedAt.getEpochSecond(),
                    original.expiresAtEpochSecond(), original.runHardDeadlineEpochSecond(), deadline(facts)));
            require(expiry > checkedAt.getEpochSecond(), AuthzErrorCode.EXPIRED);
            requireCurrent(facts);
            // Validate all deadlines before consuming the durable proof. No business work occurs here.
            AuthzResponse response = response(facts, operations, original.audience(), binding.requestId(),
                    original.runId(), original.sessionId(), original.policyDigest(), requestHash, binding.nonce(),
                    checkedAt, expiry, original.runHardDeadlineEpochSecond());
            requireCurrent(facts);
            Instant admittedAt = clock.instant();
            AuthzSignature.verifyRefreshBinding(original, binding, authorityKeys, admittedAt);
            verifyProof(proof, binding.callerService(), AUTH_AUDIENCE, AuthzRpcOperation.REFRESH_AUTHORIZATION,
                    binding.requestId(), requestHash, binding.nonce(), admittedAt);
            AuthzSignature.verifyResponse(response, original.audience(), binding.requestId(), requestHash,
                    binding.nonce(), authorityKeys, admittedAt);
            consume(proof, admittedAt);
            return registerActive(response);
        } catch (AuthzException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    @Override
    public AuthzResponse validateDelegation(AuthorizationContext parent, DelegationBinding binding,
                                           CallerProof originProof, CallerProof receiverProof) {
        try {
            Instant checkedAt = clock.instant();
            require(parent != null && binding != null, AuthzErrorCode.AUTHENTICATION_REQUIRED);
            AuthzSignature.verifyDelegationBinding(parent, binding, binding, authorityKeys, checkedAt);
            String requestHash = AuthzCanonicalHash.delegationRequestHash(parent, binding);
            var origin = verifyProof(originProof, binding.callerService(), binding.audience(),
                    AuthzRpcOperation.VALIDATE_DELEGATION, binding.requestId(), requestHash,
                    binding.nonce(), checkedAt);
            var receiver = verifyProof(receiverProof, binding.audience(), AUTH_AUDIENCE,
                    AuthzRpcOperation.VALIDATE_DELEGATION, binding.requestId(), requestHash,
                    receiverProof == null ? null : receiverProof.nonce(), checkedAt);
            require(origin.getAudiences().contains(binding.audience())
                    && receiver.getAudiences().contains(binding.audience()), AuthzErrorCode.PERMISSION_DENIED);
            List<String> requiredPermissions = AuthzOperationPolicy.requiredPermissions(binding.operations());
            require(origin.getPermissionCodes().containsAll(requiredPermissions)
                    && receiver.getPermissionCodes().containsAll(requiredPermissions), AuthzErrorCode.PERMISSION_DENIED);
            var facts = load(Long.parseLong(parent.actorId()), checkedAt);
            requireCurrent(facts);
            require(facts.permissionRevision() == parent.permissionRevision()
                    && facts.credentialEpoch() == parent.credentialEpoch(), AuthzErrorCode.CONTEXT_CONFLICT);
            AuthorizationSnapshot snapshot = snapshot(facts);
            require(AuthzCanonicalHash.snapshotHash(snapshot).equals(parent.permissionHash()),
                    AuthzErrorCode.CONTEXT_CONFLICT);
            require(facts.permissions().containsAll(requiredPermissions), AuthzErrorCode.PERMISSION_DENIED);
            consume(originProof, checkedAt);
            consume(receiverProof, checkedAt);
            long expiry = AuthzDeadlines.contextExpiresAt(checkedAt.getEpochSecond(),
                    parent.expiresAtEpochSecond(), parent.runHardDeadlineEpochSecond(), deadline(facts));
            return response(facts, binding.operations(), binding.audience(), binding.requestId(), parent.runId(),
                    parent.sessionId(), parent.policyDigest(), requestHash, binding.nonce(), checkedAt,
                    expiry, parent.runHardDeadlineEpochSecond());
        } catch (AuthzException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    @Override
    public ListingRegistrationDayStoreReceipt checkListingRegistrationDayStore(RequestBinding original,
            String credentialDigest, AuthzResponse ingress, CallerProof proof) {
        try {
            require(properties.isListingRegistrationDayStoreEnabled(), AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            require(proof != null, AuthzErrorCode.AUTHENTICATION_REQUIRED);
            var caller = properties.getTrustedCallers().get(proof.keyId());
            var operation = AuthzRpcOperation.CHECK_LISTING_REGISTRATION_DAY_STORE;
            // 网关、签约或旧即时门店的服务权限均不能借用于北京日归属。
            require(caller != null && ListingRegistrationStoreReceipt.CALLER.equals(caller.getService())
                    && caller.getAudiences().contains(ListingRegistrationStoreReceipt.CALLER)
                    && caller.getOperations().contains(operation.name()), AuthzErrorCode.PERMISSION_DENIED);
            PublicKey callerKey = ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey());
            require(!authorityKeys.containsValue(callerKey), AuthzErrorCode.PERMISSION_DENIED);
            return new ListingRegistrationStoreAdmission(repository, authorityKeys,
                    Map.of(proof.keyId(), callerKey), Set.of(operation), clock)
                    .checkAndIssueDaily(original, credentialDigest, ingress, proof, properties.getResponseKeyId(), signingKey);
        } catch (AuthzException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    @Override
    public ListingSigningDraftDayStoreReceipt checkListingSigningDraftDayStore(
            ListingSigningDraftDayStoreReceipt.Target target, RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof) {
        try {
            require(properties.isListingSigningDraftDayStoreEnabled(), AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            require(proof != null, AuthzErrorCode.AUTHENTICATION_REQUIRED);
            var caller = properties.getTrustedCallers().get(proof.keyId());
            var operation = AuthzRpcOperation.CHECK_LISTING_SIGNING_DRAFT_DAY_STORE;
            // 挂牌、正式签约和网关权限不能借用；只接受独立配置的草稿内部调用。
            require(caller != null && ListingRegistrationStoreReceipt.CALLER.equals(caller.getService())
                    && caller.getAudiences().contains(ListingRegistrationStoreReceipt.CALLER)
                    && caller.getOperations().contains(operation.name()), AuthzErrorCode.PERMISSION_DENIED);
            PublicKey callerKey = ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey());
            require(!authorityKeys.containsValue(callerKey), AuthzErrorCode.PERMISSION_DENIED);
            return new ListingRegistrationStoreAdmission(repository, authorityKeys,
                    Map.of(proof.keyId(), callerKey), Set.of(operation), clock)
                    .checkAndIssueSigningDraft(target, original, credentialDigest, ingress, proof, properties.getResponseKeyId(), signingKey);
        } catch (AuthzException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    @Override
    public ListingViewingAppointmentDayStoreReceipt checkListingViewingAppointmentDayStore(
            ListingViewingAppointmentDayStoreReceipt.Target target, RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof) {
        try {
            require(properties.isListingViewingAppointmentDayStoreEnabled(), AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            require(proof != null, AuthzErrorCode.AUTHENTICATION_REQUIRED);
            var caller = properties.getTrustedCallers().get(proof.keyId());
            var operation = AuthzRpcOperation.CHECK_LISTING_VIEWING_APPOINTMENT_DAY_STORE;
            // 签约、临客预约和网关权限不能借用；仅正式预约专用内部调用。
            require(caller != null && ListingRegistrationStoreReceipt.CALLER.equals(caller.getService())
                    && caller.getAudiences().contains(ListingRegistrationStoreReceipt.CALLER)
                    && caller.getOperations().contains(operation.name()), AuthzErrorCode.PERMISSION_DENIED);
            PublicKey callerKey = ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey());
            require(!authorityKeys.containsValue(callerKey), AuthzErrorCode.PERMISSION_DENIED);
            return new ListingRegistrationStoreAdmission(repository, authorityKeys,
                    Map.of(proof.keyId(), callerKey), Set.of(operation), clock)
                    .checkAndIssueViewingAppointment(target, original, credentialDigest, ingress, proof, properties.getResponseKeyId(), signingKey);
        } catch (AuthzException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    @Override
    public CustomerInquiryDayStoreReceipt checkCustomerInquiryDayStore(
            CustomerInquiryDayStoreReceipt.Target target, RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof) {
        try {
            require(properties.isCustomerInquiryDayStoreEnabled(), AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            require(proof != null, AuthzErrorCode.AUTHENTICATION_REQUIRED);
            var caller = properties.getTrustedCallers().get(proof.keyId());
            var operation = AuthzRpcOperation.CHECK_CUSTOMER_INQUIRY_DAY_STORE;
            // 挂牌、正式签约和网关权限不能借用；只接受独立配置的草稿内部调用。
            require(caller != null && CustomerInquiryDayStoreReceipt.CALLER.equals(caller.getService())
                    && caller.getAudiences().contains(CustomerInquiryDayStoreReceipt.CALLER)
                    && caller.getOperations().contains(operation.name()), AuthzErrorCode.PERMISSION_DENIED);
            PublicKey callerKey = ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey());
            require(!authorityKeys.containsValue(callerKey), AuthzErrorCode.PERMISSION_DENIED);
            return new com.bkanent.auth.authorization.CustomerInquiryStoreAdmission(repository, authorityKeys,
                    Map.of(proof.keyId(), callerKey), Set.of(operation), clock)
                    .checkAndIssueInquiry(target, original, credentialDigest, ingress, proof, properties.getResponseKeyId(), signingKey);
        } catch (AuthzException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    @Override
    public ListingSingleSigningSubmissionDayStoreReceipt checkListingSingleSigningSubmissionDayStore(
            ListingSingleSigningSubmissionDayStoreReceipt.Target target, RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof) {
        try {
            require(properties.isListingSingleSigningSubmissionDayStoreEnabled(), AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            require(proof != null, AuthzErrorCode.AUTHENTICATION_REQUIRED);
            var caller = properties.getTrustedCallers().get(proof.keyId());
            var operation = AuthzRpcOperation.CHECK_LISTING_SINGLE_SIGNING_SUBMISSION_DAY_STORE;
            // 挂牌、正式签约和网关权限不能借用；只接受独立配置的正式提交内部调用。
            require(caller != null && ListingRegistrationStoreReceipt.CALLER.equals(caller.getService())
                    && caller.getAudiences().contains(ListingRegistrationStoreReceipt.CALLER)
                    && caller.getOperations().contains(operation.name()), AuthzErrorCode.PERMISSION_DENIED);
            PublicKey callerKey = ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey());
            require(!authorityKeys.containsValue(callerKey), AuthzErrorCode.PERMISSION_DENIED);
            return new ListingRegistrationStoreAdmission(repository, authorityKeys,
                    Map.of(proof.keyId(), callerKey), Set.of(operation), clock)
                    .checkAndIssueSingleSigningSubmission(target, original, credentialDigest, ingress, proof, properties.getResponseKeyId(), signingKey);
        } catch (AuthzException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    @Override
    public ListingSingleSigningResubmissionDayStoreReceipt checkListingSingleSigningResubmissionDayStore(
            ListingSingleSigningResubmissionDayStoreReceipt.Target target, RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof) {
        try {
            require(properties.isListingSingleSigningResubmissionDayStoreEnabled(), AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            require(proof != null, AuthzErrorCode.AUTHENTICATION_REQUIRED);
            var caller = properties.getTrustedCallers().get(proof.keyId());
            var operation = AuthzRpcOperation.CHECK_LISTING_SINGLE_SIGNING_RESUBMISSION_DAY_STORE;
            // 挂牌、正式签约和网关权限不能借用；只接受独立配置的单经纪正式退回重提用途。
            require(caller != null && ListingRegistrationStoreReceipt.CALLER.equals(caller.getService())
                    && caller.getAudiences().contains(ListingRegistrationStoreReceipt.CALLER)
                    && caller.getOperations().contains(operation.name()), AuthzErrorCode.PERMISSION_DENIED);
            PublicKey callerKey = ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey());
            require(!authorityKeys.containsValue(callerKey), AuthzErrorCode.PERMISSION_DENIED);
            return new ListingRegistrationStoreAdmission(repository, authorityKeys,
                    Map.of(proof.keyId(), callerKey), Set.of(operation), clock)
                    .checkAndIssueSingleSigningResubmission(target, original, credentialDigest, ingress, proof, properties.getResponseKeyId(), signingKey);
        } catch (AuthzException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    @Override
    public ListingCollaborationResubmissionDayStoreReceipt checkListingCollaborationResubmissionDayStore(
            ListingCollaborationResubmissionDayStoreReceipt.Target target, RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof) {
        try {
            require(properties.isListingCollaborationResubmissionDayStoreEnabled(), AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            require(proof != null, AuthzErrorCode.AUTHENTICATION_REQUIRED);
            var caller = properties.getTrustedCallers().get(proof.keyId());
            var operation = AuthzRpcOperation.CHECK_LISTING_COLLABORATION_RESUBMISSION_DAY_STORE;
            // 挂牌、正式签约和网关权限不能借用；只接受独立配置的双经纪正式退回重提用途。
            require(caller != null && ListingRegistrationStoreReceipt.CALLER.equals(caller.getService())
                    && caller.getAudiences().contains(ListingRegistrationStoreReceipt.CALLER)
                    && caller.getOperations().contains(operation.name()), AuthzErrorCode.PERMISSION_DENIED);
            PublicKey callerKey = ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey());
            require(!authorityKeys.containsValue(callerKey), AuthzErrorCode.PERMISSION_DENIED);
            return new ListingRegistrationStoreAdmission(repository, authorityKeys,
                    Map.of(proof.keyId(), callerKey), Set.of(operation), clock)
                    .checkAndIssueCollaborationResubmission(target, original, credentialDigest, ingress, proof, properties.getResponseKeyId(), signingKey);
        } catch (AuthzException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    @Override
    public ListingCollaborationRegistrationDayStoreReceipt checkListingCollaborationRegistrationDayStore(
            ListingCollaborationRegistrationDayStoreReceipt.Target target, RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof) {
        try {
            require(properties.isListingCollaborationRegistrationDayStoreEnabled(), AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            require(proof != null, AuthzErrorCode.AUTHENTICATION_REQUIRED);
            var caller = properties.getTrustedCallers().get(proof.keyId());
            var operation = AuthzRpcOperation.CHECK_LISTING_COLLABORATION_REGISTRATION_DAY_STORE;
            // 单经纪、挂牌或过户签名均不能作本次双经纪登记用途。
            require(caller != null && ListingRegistrationStoreReceipt.CALLER.equals(caller.getService())
                    && caller.getAudiences().contains(ListingRegistrationStoreReceipt.CALLER)
                    && caller.getOperations().contains(operation.name()), AuthzErrorCode.PERMISSION_DENIED);
            PublicKey callerKey = ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey());
            require(!authorityKeys.containsValue(callerKey), AuthzErrorCode.PERMISSION_DENIED);
            return new ListingRegistrationStoreAdmission(repository, authorityKeys,
                    Map.of(proof.keyId(), callerKey), Set.of(operation), clock)
                    .checkAndIssueCollaborationRegistration(target, original, credentialDigest, ingress, proof, properties.getResponseKeyId(), signingKey);
        } catch (AuthzException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    @Override
    public SalesReportScopeReceipt checkSalesReportScope(SalesReportScopeReceipt.Target target,RequestBinding original,
            String credentialDigest,AuthzResponse ingress,CallerProof proof) {
        try {
            require(target!=null&&proof!=null,AuthzErrorCode.AUTHENTICATION_REQUIRED);
            var caller=properties.getTrustedCallers().get(proof.keyId());
            require(caller!=null&&!caller.getPublicKey().isBlank()&&SalesReportScopeReceipt.CALLER.equals(caller.getService())
                    &&caller.getAudiences().contains(SalesReportScopeReceipt.CALLER)
                    &&caller.getOperations().contains(SalesReportScopeReceipt.RPC.name())
                    &&caller.getPermissionCodes().contains(target.operation()),AuthzErrorCode.PERMISSION_DENIED);
            var callerKey=ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey());
            require(!authorityKeys.containsValue(callerKey),AuthzErrorCode.PERMISSION_DENIED);
            return new SalesReportScopeAdmission(repository,authorityKeys,Map.of(proof.keyId(),callerKey),clock)
                    .verify(target,original,credentialDigest,ingress,proof,properties.getResponseKeyId(),signingKey);
        } catch(AuthzException failure){throw failure;}
        catch(RuntimeException unavailable){throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    }

    @Override
    public ReviewListingSourceScope.Receipt checkReviewListingSourceScope(ReviewListingSourceScope.Target target,RequestBinding original,
            String credentialDigest,AuthzResponse ingress,CallerProof proof){
        try{
            require(properties.isReviewListingSourceEnabled(),AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            require(target!=null&&original!=null&&credentialDigest!=null&&ingress!=null&&proof!=null,AuthzErrorCode.AUTHENTICATION_REQUIRED);
            var caller=properties.getTrustedCallers().get(proof.keyId());
            require(caller!=null&&!caller.getPublicKey().isBlank()&&ReviewListingSourceScope.CALLER.equals(caller.getService())
                    &&caller.getAudiences().contains(ReviewListingSourceScope.CALLER)&&caller.getOperations().contains(ReviewListingSourceScope.ADMIT.name())
                    &&caller.getPermissionCodes().contains(ReviewListingSourceScope.OP),AuthzErrorCode.PERMISSION_DENIED);
            var callerKey=ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey());
            require(!authorityKeys.containsValue(callerKey),AuthzErrorCode.PERMISSION_DENIED);
            return new com.bkanent.auth.authorization.ReviewListingSourceAdmission(repository,authorityKeys,Map.of(proof.keyId(),callerKey),clock)
                    .verify(target,original,credentialDigest,ingress,proof,properties.getResponseKeyId(),signingKey);
        }catch(AuthzException failure){throw failure;}
        catch(RuntimeException failure){throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    }

    @Override
    public ReviewScopedDelegation.ScopeReceipt checkScopedReviewDelegation(ReviewScopedDelegation.Admission admission,CallerProof platformProof){
        try{
            require(properties.isScopedReviewDelegationEnabled(),AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            require(admission!=null&&platformProof!=null,AuthzErrorCode.AUTHENTICATION_REQUIRED);
            var now=clock.instant();var agentProof=admission.agentProof();
            var agent=verifyProof(agentProof,ReviewScopedDelegation.AGENT,ReviewScopedDelegation.TARGET,ReviewScopedDelegation.RPC,
                    agentProof.requestId(),admission.agentHash(),agentProof.nonce(),now);
            var platform=verifyProof(platformProof,ReviewScopedDelegation.TARGET,AUTH_AUDIENCE,ReviewScopedDelegation.RPC,
                    platformProof.requestId(),admission.platformHash(),platformProof.nonce(),now);
            String op=admission.intent().operation();
            require(agent.getAudiences().contains(ReviewScopedDelegation.TARGET)&&platform.getAudiences().contains(ReviewScopedDelegation.TARGET)
                    &&agent.getPermissionCodes().contains(op)&&platform.getPermissionCodes().contains(op),AuthzErrorCode.PERMISSION_DENIED);
            var agentKey=ServiceIdentityCrypto.decodePublicKey(agent.getPublicKey());
            var platformKey=ServiceIdentityCrypto.decodePublicKey(platform.getPublicKey());
            require(!authorityKeys.containsValue(agentKey)&&!authorityKeys.containsValue(platformKey)&&!agentKey.equals(platformKey),AuthzErrorCode.PERMISSION_DENIED);
            return new com.bkanent.auth.authorization.ReviewScopedDelegationAdmission(repository,authorityKeys,
                    Map.of(agentProof.keyId(),agentKey),Map.of(platformProof.keyId(),platformKey),clock)
                    .verify(admission,platformProof,properties.getResponseKeyId(),signingKey);
        }catch(AuthzException failure){throw failure;}
        catch(RuntimeException unavailable){throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    }

    @Override
    public ReviewAssigneeScopeReceipt checkReviewAssigneeScope(String operation,RequestBinding original,
            String credentialDigest,AuthzResponse ingress,CallerProof proof) {
        try {
            require(ReviewAssigneeScopeReceipt.validOperation(operation)&&proof!=null,AuthzErrorCode.AUTHENTICATION_REQUIRED);
            var caller=properties.getTrustedCallers().get(proof.keyId());
            require(caller!=null&&!caller.getPublicKey().isBlank()&&ReviewAssigneeScopeReceipt.CALLER.equals(caller.getService())
                    &&caller.getAudiences().contains(ReviewAssigneeScopeReceipt.CALLER)
                    &&caller.getOperations().contains(ReviewAssigneeScopeReceipt.RPC.name())
                    &&caller.getPermissionCodes().contains(operation),AuthzErrorCode.PERMISSION_DENIED);
            var callerKey=ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey());
            require(!authorityKeys.containsValue(callerKey),AuthzErrorCode.PERMISSION_DENIED);
            return new ReviewAssigneeScopeAdmission(repository,authorityKeys,Map.of(proof.keyId(),callerKey),clock)
                    .verify(operation,original,credentialDigest,ingress,proof,properties.getResponseKeyId(),signingKey);
        } catch(AuthzException failure){throw failure;}
        catch(RuntimeException unavailable){throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    }

    @Override
    public ListingCommissionRefundScopeReceipt checkListingCommissionRefundScope(ListingCommissionRefundScopeReceipt.Target target,
            RequestBinding original,String credentialDigest,AuthzResponse ingress,CallerProof proof){
        try{
            require(target!=null&&proof!=null,AuthzErrorCode.AUTHENTICATION_REQUIRED);
            var caller=properties.getTrustedCallers().get(proof.keyId());
            // 退款只接受独立可信Listing用途；费率/旧异议能力不能替代任何退款权。
            require(caller!=null&&!caller.getPublicKey().isBlank()&&ListingCommissionRefundScopeReceipt.CALLER.equals(caller.getService())
                    &&caller.getAudiences().contains(ListingCommissionRefundScopeReceipt.CALLER)
                    &&caller.getOperations().contains(ListingCommissionRefundScopeReceipt.RPC.name())
                    &&caller.getPermissionCodes().contains(target.operation()),AuthzErrorCode.PERMISSION_DENIED);
            var callerKey=ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey());
            require(!authorityKeys.containsValue(callerKey),AuthzErrorCode.PERMISSION_DENIED);
            return new ListingCommissionRefundScopeAdmission(repository,authorityKeys,Map.of(proof.keyId(),callerKey),clock)
                    .verify(target,original,credentialDigest,ingress,proof,properties.getResponseKeyId(),signingKey);
        }catch(AuthzException failure){throw failure;}
        catch(RuntimeException unavailable){throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    }

    @Override
    public ListingCommissionRateStoreReceipt checkListingCommissionRateStore(ListingCommissionRateStoreReceipt.Target target,
            RequestBinding original,String credentialDigest,AuthzResponse ingress,CallerProof proof){
        try{
            require(target!=null&&proof!=null,AuthzErrorCode.AUTHENTICATION_REQUIRED);
            var caller=properties.getTrustedCallers().get(proof.keyId());
            // 独立费率服务用途和实际业务权限白名单；不得用原佣金异议、其它Listing或Customer票据借权。
            require(caller!=null&&!caller.getPublicKey().isBlank()&&ListingCommissionRateStoreReceipt.CALLER.equals(caller.getService())
                    &&caller.getAudiences().contains(ListingCommissionRateStoreReceipt.CALLER)
                    &&caller.getOperations().contains(ListingCommissionRateStoreReceipt.RPC.name())
                    &&caller.getPermissionCodes().contains(target.operation()),AuthzErrorCode.PERMISSION_DENIED);
            var callerKey=ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey());
            require(!authorityKeys.containsValue(callerKey),AuthzErrorCode.PERMISSION_DENIED);
            return new ListingCommissionRateStoreAdmission(repository,authorityKeys,Map.of(proof.keyId(),callerKey),clock)
                    .verify(target,original,credentialDigest,ingress,proof,properties.getResponseKeyId(),signingKey);
        }catch(AuthzException failure){throw failure;}
        catch(RuntimeException unavailable){throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    }

    @Override
    public ListingCommissionReviewStoreReceipt checkListingCommissionReviewStore(ListingCommissionReviewStoreReceipt.Target target,
            RequestBinding original,String credentialDigest,AuthzResponse ingress,CallerProof proof) {
        try {
            require(proof!=null,AuthzErrorCode.AUTHENTICATION_REQUIRED);
            var caller=properties.getTrustedCallers().get(proof.keyId());
            var operation=ListingCommissionReviewStoreReceipt.RPC;
            // 佣金异议有独立服务用途和业务权限白名单；其它 Listing 或 Customer 票据不接受。
            require(caller!=null&&!caller.getPublicKey().isBlank()&&ListingCommissionReviewStoreReceipt.CALLER.equals(caller.getService())
                    &&caller.getAudiences().contains(ListingCommissionReviewStoreReceipt.CALLER)
                    &&caller.getOperations().contains(operation.name())
                    &&caller.getPermissionCodes().contains(ListingCommissionReviewStoreReceipt.OPERATION),AuthzErrorCode.PERMISSION_DENIED);
            var callerKey=ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey());
            require(!authorityKeys.containsValue(callerKey),AuthzErrorCode.PERMISSION_DENIED);
            return new ListingCommissionReviewStoreAdmission(repository,authorityKeys,Map.of(proof.keyId(),callerKey),clock)
                    .verify(target,original,credentialDigest,ingress,proof,properties.getResponseKeyId(),signingKey);
        } catch(AuthzException failure){throw failure;}
        catch(RuntimeException unavailable){throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    }

    @Override
    public ListingTransferFirstDayStoreReceipt checkListingTransferFirstDayStore(
            ListingTransferFirstDayStoreReceipt.Target target, RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof) {
        try {
            require(properties.isListingTransferFirstDayStoreEnabled(), AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            require(proof != null, AuthzErrorCode.AUTHENTICATION_REQUIRED);
            var caller = properties.getTrustedCallers().get(proof.keyId());
            var operation = AuthzRpcOperation.CHECK_LISTING_TRANSFER_FIRST_DAY_STORE;
            // 挂牌、正式签约和网关权限不能借用；只接受独立配置的首次过户材料内部调用。
            require(caller != null && ListingRegistrationStoreReceipt.CALLER.equals(caller.getService())
                    && caller.getAudiences().contains(ListingRegistrationStoreReceipt.CALLER)
                    && caller.getOperations().contains(operation.name()), AuthzErrorCode.PERMISSION_DENIED);
            PublicKey callerKey = ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey());
            require(!authorityKeys.containsValue(callerKey), AuthzErrorCode.PERMISSION_DENIED);
            return new ListingRegistrationStoreAdmission(repository, authorityKeys,
                    Map.of(proof.keyId(), callerKey), Set.of(operation), clock)
                    .checkAndIssueTransferFirst(target, original, credentialDigest, ingress, proof, properties.getResponseKeyId(), signingKey);
        } catch (AuthzException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    @Override
    public ListingTransferCorrectionDayStoreReceipt checkListingTransferCorrectionDayStore(
            ListingTransferCorrectionDayStoreReceipt.Target target, RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof) {
        try {
            require(properties.isListingTransferCorrectionDayStoreEnabled(), AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            require(proof != null, AuthzErrorCode.AUTHENTICATION_REQUIRED);
            var caller = properties.getTrustedCallers().get(proof.keyId());
            var operation = AuthzRpcOperation.CHECK_LISTING_TRANSFER_CORRECTION_DAY_STORE;
            // 挂牌、正式签约和网关权限不能借用；只接受独立配置的退回过户材料补正内部调用。
            require(caller != null && ListingRegistrationStoreReceipt.CALLER.equals(caller.getService())
                    && caller.getAudiences().contains(ListingRegistrationStoreReceipt.CALLER)
                    && caller.getOperations().contains(operation.name()), AuthzErrorCode.PERMISSION_DENIED);
            PublicKey callerKey = ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey());
            require(!authorityKeys.containsValue(callerKey), AuthzErrorCode.PERMISSION_DENIED);
            return new ListingRegistrationStoreAdmission(repository, authorityKeys,
                    Map.of(proof.keyId(), callerKey), Set.of(operation), clock)
                    .checkAndIssueTransferCorrection(target, original, credentialDigest, ingress, proof, properties.getResponseKeyId(), signingKey);
        } catch (AuthzException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    @Override
    public MarketingHandoffParticipantRead.Receipt checkMarketingHandoffParticipantRead(MarketingHandoffParticipantRead target,
            RequestBinding original,String credentialDigest,AuthzResponse ingress,CallerProof proof) {
        try {
            require(target!=null && original!=null && ingress!=null && proof!=null,AuthzErrorCode.AUTHENTICATION_REQUIRED);
            var at=clock.instant();
            var caller=verifyProof(proof,MarketingHandoffParticipantRead.CALLER,AUTH_AUDIENCE,
                    AuthzRpcOperation.CHECK_MARKETING_HANDOFF_PARTICIPANT_READ,proof.requestId(),target.callerHash(original,ingress),proof.nonce(),at);
            require(caller.getAudiences().contains(MarketingHandoffParticipantRead.CALLER)
                    && !authorityKeys.containsValue(ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey())),AuthzErrorCode.PERMISSION_DENIED);
            AuthzSignature.verifyResponse(ingress,MarketingHandoffParticipantRead.CALLER,original.requestId(),
                    AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest,original),original.nonce(),authorityKeys,at);
            long actor=target.requireOriginal(original,credentialDigest,ingress,at);
            return repository.withWriterLock(()->{
                var now=clock.instant();
                target.requireOriginal(original,credentialDigest,ingress,now);
                com.bkanent.auth.authorization.MarketingHandoffParticipantAdmission.requireCurrent(repository,target,ingress,actor,now);
                // 只签回本轮短挑战且返回同一安全判断；不消费业务回执，不恢复任何停用账号。
                return target.issue(original,ingress,proof,clock.instant(),properties.getResponseKeyId(),signingKey);
            });
        } catch (AuthzException failure) { throw failure; }
        catch (RuntimeException unavailable) { throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE); }
    }

    @Override
    public ViewingHistoryReviewProof.Receipt checkCustomerViewingHistory(ViewingHistoryReviewProof.Request request,CallerProof proof) {
        try {
            require(request!=null && proof!=null,AuthzErrorCode.PERMISSION_DENIED);
            var trusted=properties.getTrustedCallers().get(proof.keyId());
            require(trusted!=null && !trusted.getPublicKey().isBlank() && ViewingHistoryReviewProof.APP.equals(trusted.getService())
                    && trusted.getAudiences().contains(ViewingHistoryReviewProof.APP)
                    && trusted.getOperations().contains(request.target().rpcOperation().name())
                    && trusted.getPermissionCodes().contains(request.target().operation()),AuthzErrorCode.PERMISSION_DENIED);
            var key=ServiceIdentityCrypto.decodePublicKey(trusted.getPublicKey());
            require(!authorityKeys.containsValue(key),AuthzErrorCode.PERMISSION_DENIED);
            return com.bkanent.auth.authorization.ViewingHistoryIsolatedAuthConfiguration.checkCurrent(repository,clock,
                    Map.of(proof.keyId(),key),properties.getResponseKeyId(),authorityKeys.get(properties.getResponseKeyId()),signingKey,request,proof);
        } catch(AuthzException failure){throw failure;}
        catch(RuntimeException unavailable){throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    }

    @Override
    public CustomerBuyerProjectTransferTarget.Receipt checkCustomerBuyerProjectTransferTarget(CustomerBuyerProjectTransferTarget target,
            RequestBinding original,String credentialDigest,AuthzResponse ingress,CallerProof proof) {
        try {
            require(target!=null&&original!=null&&ingress!=null&&proof!=null,AuthzErrorCode.AUTHENTICATION_REQUIRED);
            var operation=AuthzRpcOperation.CHECK_CUSTOMER_BUYER_PROJECT_TRANSFER;
            var at=clock.instant();
            var caller=verifyProof(proof,CustomerBuyerProjectTransferTarget.CALLER,AUTH_AUDIENCE,operation,
                    proof.requestId(),target.callerHash(ingress,original),proof.nonce(),at);
            require(caller.getAudiences().contains(CustomerBuyerProjectTransferTarget.CALLER)
                    &&!authorityKeys.containsValue(ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey())),AuthzErrorCode.PERMISSION_DENIED);
            AuthzSignature.verifyResponse(ingress,CustomerBuyerProjectTransferTarget.CALLER,original.requestId(),
                    AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest,original),original.nonce(),authorityKeys,at);
            target.requireOriginal(ingress,original,credentialDigest,at);
            return repository.withWriterLock(()->{
                var now=clock.instant();var ctx=ingress.context();
                verifyProof(proof,CustomerBuyerProjectTransferTarget.CALLER,AUTH_AUDIENCE,operation,
                        proof.requestId(),target.callerHash(ingress,original),proof.nonce(),now);
                AuthzSignature.verifyResponse(ingress,CustomerBuyerProjectTransferTarget.CALLER,original.requestId(),
                        AuthzCanonicalHash.resolveRequestHashFromDigest(credentialDigest,original),original.nonce(),authorityKeys,now);
                target.requireOriginal(ingress,original,credentialDigest,now);
                var actor=load(Long.parseLong(ctx.actorId()),now);requireCurrent(actor);
                require(actor.permissionRevision()==ctx.permissionRevision()&&actor.credentialEpoch()==ctx.credentialEpoch()
                        &&actor.businessIdentities().equals(ctx.businessIdentities())
                        &&Long.valueOf(target.company()).equals(actor.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        &&actor.permissions().containsAll(List.of(CustomerBuyerProjectTransferTarget.TRANSFER,CustomerBuyerProjectTransferTarget.READ_ALL)),
                        AuthzErrorCode.PERMISSION_DENIED);
                var receiver=repository.snapshot(target.targetUserId(),now)
                        .orElseThrow(()->new AuthzException(AuthzErrorCode.PERMISSION_DENIED));
                requireCurrent(receiver);
                Long broker=receiver.businessIdentities().get("BROKER");
                // 只核目标现在的独立业务身份、原店与权限，历史首位及目标用户输入不充当权限。
                require("ACTIVE".equals(receiver.status())&&broker!=null&&broker>0
                        &&Long.valueOf(target.company()).equals(receiver.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        &&Long.valueOf(target.originalStore()).equals(receiver.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))
                        &&receiver.hasPermission(CustomerBuyerProjectTransferTarget.TARGET_OPERATION,now)
                        &&repository.hasUniqueCurrentStore(target.targetUserId(),target.company(),target.originalStore(),now),
                        AuthzErrorCode.PERMISSION_DENIED);
                long limit=CustomerBuyerProjectTransferTarget.deadline(ingress,original,proof);
                if(deadline(actor)!=null)limit=Math.min(limit,deadline(actor));
                if(deadline(receiver)!=null)limit=Math.min(limit,deadline(receiver));
                require(clock.instant().getEpochSecond()<limit,AuthzErrorCode.EXPIRED);
                consume(proof,now);
                return target.issue(broker,receiver.permissionRevision(),limit,ingress,original,proof,clock.instant(),
                        properties.getResponseKeyId(),signingKey);
            });
        }catch(AuthzException failure){throw failure;}
        catch(RuntimeException unavailable){throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    }

    @Override
    public SigningBrokerPair.Receipt checkSigningBrokerPair(SigningBrokerPair.Request request, AuthzResponse actor,
                                                            CallerProof proof) {
        require(request != null && actor != null && proof != null, AuthzErrorCode.AUTHENTICATION_REQUIRED);
        return qualifiedBrokerPair(request.otherUserId(), request.sellerSide(), actor, proof,
                AuthzRpcOperation.CHECK_SIGNING_BROKER_PAIR, SigningBrokerPair.hash(request, actor),
                List.of(request.sellerSide() ? SigningBrokerPair.INVITE : SigningBrokerPair.RECEIVE),
                List.of(request.sellerSide() ? SigningBrokerPair.RECEIVE : SigningBrokerPair.INVITE),null,request.storeForInvite());
    }

    @Override
    public SigningBrokerPair.Receipt checkSigningRegistrationPair(SigningRegistrationQualification.Request request,
                                                                  AuthzResponse actor, CallerProof proof) {
        require(request != null && actor != null && proof != null, AuthzErrorCode.AUTHENTICATION_REQUIRED);
        return qualifiedBrokerPair(request.buyerUserId(), true, actor, proof, AuthzRpcOperation.CHECK_SIGNING_REGISTRATION_PAIR,
                SigningRegistrationQualification.authHash(request, actor), SigningRegistrationQualification.SELLER_OPERATIONS,
                SigningRegistrationQualification.BUYER_OPERATIONS,request.hrBuyerScope(),false);
    }

    @Override
    public SigningBrokerPair.Receipt checkSigningCorrectionPair(SigningRegistrationQualification.CorrectionRequest request,
                                                                AuthzResponse actor, CallerProof proof) {
        require(request != null && actor != null && proof != null, AuthzErrorCode.AUTHENTICATION_REQUIRED);
        // 正式补正复核使用独立用途和两侧当前的补正权限，不能复用首次登记许可。
        return qualifiedBrokerPair(request.buyerUserId(), true, actor, proof, AuthzRpcOperation.CHECK_SIGNING_CORRECTION_PAIR,
                SigningRegistrationQualification.authHash(request, actor), SigningRegistrationQualification.CORRECTION_SELLER_OPERATIONS,
                SigningRegistrationQualification.CORRECTION_BUYER_OPERATIONS,null,false);
    }

    @Override
    public SigningWaitlistQualification.SignedResult checkSigningWaitlistBroker(SigningWaitlistQualification.Target target,CallerProof proof){
        if(!signingWaitlistCurrentCheck||target==null)throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        var op=AuthzRpcOperation.CHECK_SIGNING_WAITLIST_BROKER;
        try {
            var now=clock.instant();
            var caller=verifyProof(proof,SigningWaitlistQualification.LISTING,AUTH_AUDIENCE,op,
                    target.order().toString(),target.digest(),proof==null?null:proof.nonce(),now);
            require(caller.getAudiences().contains(SigningWaitlistQualification.LISTING),AuthzErrorCode.PERMISSION_DENIED);
            return repository.withWriterLock(()->{
                var checked=clock.instant();
                verifyProof(proof,SigningWaitlistQualification.LISTING,AUTH_AUDIENCE,op,target.order().toString(),target.digest(),proof.nonce(),checked);
                var found=repository.snapshot(target.handler(),checked);
                var result=SigningWaitlistQualification.Outcome.UNKNOWN;
                if(found.isPresent()){
                    var facts=found.orElseThrow();
                    var current=repository.currentVersion(facts.userId()).orElse(null);
                    if(facts.catalogVersion()>0&&current!=null&&current.permissionRevision()==facts.permissionRevision()
                            &&current.credentialEpoch()==facts.credentialEpoch()&&Objects.equals(current.status(),facts.status())){
                        Long company=facts.businessIdentities().get(AuthzContract.COMPANY_IDENTITY),broker=facts.businessIdentities().get("BROKER");
                        Long store=facts.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY);
                        if(!"ACTIVE".equals(facts.status()) || company!=null&&!company.equals(target.company())
                                ||broker!=null&&!broker.equals(target.handlerBroker())
                                || !facts.permissions().containsAll(SigningWaitlistQualification.buyerOperations(target.mode()))){
                            // 只从已确知的当前账户判断不再合格；不存在或部门证不全不是跳队理由。
                            result=SigningWaitlistQualification.Outcome.INELIGIBLE;
                        } else if(company!=null&&broker!=null&&Long.valueOf(target.originalStore()).equals(store)
                                &&repository.hasUniqueCurrentStore(target.handler(),target.company(),target.originalStore(),checked)){
                            result=SigningWaitlistQualification.Outcome.ELIGIBLE;
                        }
                    }
                }
                consume(proof,checked);
                return SigningWaitlistQualification.SignedResult.sign(AUTH_AUDIENCE,target,proof,result,clock.instant(),
                        properties.getResponseKeyId(),signingKey);
            });
        } catch(AuthzException failure){throw failure;}
        catch(RuntimeException failure){throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);}
    }

    private SigningBrokerPair.Receipt qualifiedBrokerPair(long counterparty, boolean sellerSide, AuthzResponse actor,
            CallerProof proof, AuthzRpcOperation operation, String hash, List<String> ownOperations, List<String> otherOperations,
            SigningRegistrationQualification.HrBuyerScope hrBuyer,boolean scopedInvite) {
        try {
            var now = clock.instant();
            var context = actor.context();
            var caller = verifyProof(proof, SigningBrokerPair.LISTING, AUTH_AUDIENCE,
                    operation, context.requestId(), hash, proof.nonce(), now);
            require(caller.getAudiences().contains(SigningBrokerPair.LISTING), AuthzErrorCode.PERMISSION_DENIED);
            require(context.runId() == null && context.sessionId() == null, AuthzErrorCode.PERMISSION_DENIED);
            AuthzSignature.verifyResponse(actor, SigningBrokerPair.LISTING, context.requestId(), context.requestHash(),
                    context.nonce(), authorityKeys, now);
            require(ownOperations.stream().allMatch(code -> AuthzOperationPolicy.allows(code,
                    context.allowedOperations(), actor.snapshot().permissions())), AuthzErrorCode.PERMISSION_DENIED);
            long actorId = Long.parseLong(context.actorId());
            require(actorId != counterparty, AuthzErrorCode.PERMISSION_DENIED);
            return repository.withWriterLock(() -> {
                // 组织、启用状态和精确权限由 Auth 现查；历史快照与客户端输入都不是组织证据。
                var checkedAt = clock.instant();
                verifyProof(proof, SigningBrokerPair.LISTING, AUTH_AUDIENCE, operation,
                        context.requestId(), hash, proof.nonce(), checkedAt);
                AuthzSignature.verifyResponse(actor, SigningBrokerPair.LISTING, context.requestId(), context.requestHash(),
                        context.nonce(), authorityKeys, checkedAt);
                var own = load(actorId, checkedAt);
                requireCurrent(own);
                require(own.permissionRevision() == context.permissionRevision() && own.credentialEpoch() == context.credentialEpoch()
                        && own.businessIdentities().equals(context.businessIdentities())
                        && own.permissions().containsAll(ownOperations), AuthzErrorCode.PERMISSION_DENIED);
                var other = repository.snapshot(counterparty, checkedAt)
                        .orElseThrow(() -> new AuthzException(AuthzErrorCode.PERMISSION_DENIED));
                require("ACTIVE".equals(other.status()) && other.catalogVersion() > 0
                        && other.permissions().containsAll(otherOperations), AuthzErrorCode.PERMISSION_DENIED);
                requireCurrent(other);
                var company = own.businessIdentities().get(AuthzContract.COMPANY_IDENTITY);
                var ownBroker = own.businessIdentities().get("BROKER");
                var otherBroker = other.businessIdentities().get("BROKER");
                require(company != null && company.equals(other.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        && ownBroker != null && otherBroker != null && !ownBroker.equals(otherBroker),
                        AuthzErrorCode.PERMISSION_DENIED);
                if(hrBuyer!=null){
                    // 在 Auth 同一把组织写锁下查在岗原店，不把昨天归因或原确认中的店作为当前店。
                    require(hrBuyerRegistration && sellerSide && operation==AuthzRpcOperation.CHECK_SIGNING_REGISTRATION_PAIR
                            && Long.valueOf(hrBuyer.originalStore()).equals(other.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY)),
                            AuthzErrorCode.PERMISSION_DENIED);
                    require(repository.hasUniqueCurrentStore(counterparty,company,hrBuyer.originalStore(),checkedAt),
                            AuthzErrorCode.PERMISSION_DENIED);
                }
                Long inviteBuyerStore=null;
                if(scopedInvite){
                    require(hrScopeForInvite&&sellerSide&&operation==AuthzRpcOperation.CHECK_SIGNING_BROKER_PAIR,AuthzErrorCode.PERMISSION_DENIED);
                    inviteBuyerStore=other.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY);
                    require(inviteBuyerStore!=null&&repository.hasUniqueCurrentStore(counterparty,company,inviteBuyerStore,checkedAt),
                            AuthzErrorCode.PERMISSION_DENIED);
                }
                long expiry = Math.min(proof.expiresAtEpochSecond(), AuthzDeadlines.effectiveDeadline(context,
                        actor.snapshot(), actor.freshness()));
                if (deadline(own) != null) expiry = Math.min(expiry, deadline(own));
                if (deadline(other) != null) expiry = Math.min(expiry, deadline(other));
                require(clock.instant().getEpochSecond() < expiry, AuthzErrorCode.EXPIRED);
                consume(proof, checkedAt);
                return SigningBrokerPair.sign(company, sellerSide ? ownBroker : otherBroker,
                        sellerSide ? otherBroker : ownBroker, expiry, properties.getResponseKeyId(), proof, signingKey,inviteBuyerStore);
            });
        } catch (AuthzException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    private AuthzResponse registerActive(AuthzResponse response) {
        if (publisher != null) {
            var service = publisher.getIfAvailable();
            if (service != null) {
                var context = response.context();
                service.registerActive(Long.parseLong(context.actorId()), Instant.ofEpochSecond(
                        Math.min(context.expiresAtEpochSecond(), context.runHardDeadlineEpochSecond())));
            }
        }
        return response;
    }

    private AuthAuthorizationProperties.TrustedCaller verifyProof(CallerProof proof, String callerService,
                                                                  String audience, AuthzRpcOperation operation,
                                                                  String requestId, String requestHash,
                                                                  String nonce, Instant now) {
        require(proof != null, AuthzErrorCode.AUTHENTICATION_REQUIRED);
        var caller = properties.getTrustedCallers().get(proof.keyId());
        require(caller != null && callerService.equals(caller.getService()), AuthzErrorCode.AUTHENTICATION_FAILED);
        Set<AuthzRpcOperation> operations = caller.getOperations().stream()
                .map(AuthzRpcOperation::valueOf).collect(Collectors.toUnmodifiableSet());
        PublicKey key = ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey());
        AuthzSignature.verifyCallerProof(proof, callerService, audience, operation, requestId, requestHash,
                nonce, operations, Map.of(proof.keyId(), key), now);
        return caller;
    }

    private AuthTokenService.TokenPrincipal accessPrincipal(String token, Instant now) {
        require(!repository.isLogoutRecorded(sha256Utf8(token)), AuthzErrorCode.AUTHENTICATION_FAILED);
        var principal = tokens.parse(token);
        require(principal != null && "access".equals(principal.tokenType()), AuthzErrorCode.AUTHENTICATION_FAILED);
        require(principal.expiresAt() > now.getEpochSecond(), AuthzErrorCode.EXPIRED);
        return principal;
    }

    private EffectivePermissionService.Snapshot load(long userId, Instant now) {
        var snapshot = repository.snapshot(userId, now)
                .orElseThrow(() -> new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED));
        require("ACTIVE".equals(snapshot.status()), AuthzErrorCode.AUTHENTICATION_FAILED);
        require(snapshot.catalogVersion() > 0, AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        return snapshot;
    }

    private void requireCurrent(EffectivePermissionService.Snapshot facts) {
        var version = repository.currentVersion(facts.userId())
                .orElseThrow(() -> new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE));
        require(version.permissionRevision() == facts.permissionRevision()
                && version.credentialEpoch() == facts.credentialEpoch()
                && "ACTIVE".equals(version.status()), AuthzErrorCode.CONTEXT_CONFLICT);
    }

    private AuthzResponse response(EffectivePermissionService.Snapshot facts, List<String> operations,
                                   String audience, String requestId, String runId, String sessionId,
                                   String policyDigest, String requestHash, String nonce, Instant checkedAt,
                                   long expiry, long hardDeadline) {
        long now = checkedAt.getEpochSecond();
        AuthorizationSnapshot snapshot = snapshot(facts);
        String hash = AuthzCanonicalHash.snapshotHash(snapshot);
        AuthorizationContext context = AuthzSignature.sign(new AuthorizationContext(Long.toString(facts.userId()),
                facts.permissionRevision(), facts.credentialEpoch(), hash, operations, audience, requestId,
                runId, sessionId, policyDigest, requestHash, nonce, now, expiry, hardDeadline,
                facts.businessIdentities(), AuthzContract.ALGORITHM, properties.getResponseKeyId(), null), signingKey);
        AuthzFreshness freshness = AuthzSignature.sign(new AuthzFreshness(Long.toString(facts.userId()),
                facts.permissionRevision(), facts.credentialEpoch(), AuthorizationStatus.ACTIVE, hash, now,
                AuthzDeadlines.freshnessNotAfter(now), nonce, AuthzContract.ALGORITHM,
                properties.getResponseKeyId(), null), signingKey);
        require(clock.instant().getEpochSecond() < Math.min(expiry, freshness.notAfterEpochSecond()), AuthzErrorCode.EXPIRED);
        return new AuthzResponse(snapshot, context, freshness);
    }

    private AuthorizationSnapshot snapshot(EffectivePermissionService.Snapshot facts) {
        return AuthzSignature.sign(new AuthorizationSnapshot(Long.toString(facts.userId()),
                facts.permissionRevision(), facts.catalogVersion(), facts.businessAdmin(),
                AuthzOperationPolicy.requiredPermissions(facts.permissions()),
                deadline(facts), facts.businessIdentities(), AuthzContract.ALGORITHM, properties.getResponseKeyId(), null), signingKey);
    }

    private static Long deadline(EffectivePermissionService.Snapshot facts) {
        return facts.grantDeadline() == null ? null : facts.grantDeadline().getEpochSecond();
    }

    private void consume(CallerProof proof, Instant now) {
        require(repository.consumeNonce(proof.callerService(), proof.keyId(), sha256Utf8(proof.nonce()), now,
                Instant.ofEpochSecond(proof.expiresAtEpochSecond())), AuthzErrorCode.REPLAY_DETECTED);
    }

    /** Raw SHA-256 UTF-8 storage digest; not the framed canonical credential/proof hash. */
    private static String sha256Utf8(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }

    private static void require(boolean valid, AuthzErrorCode code) {
        if (!valid) throw new AuthzException(code);
    }
}
