package com.bkanent.listing.rag;

import com.bkanent.common.rag.*;
import com.bkanent.common.rpc.RagPrincipalRpcService;
import com.bkanent.listing.config.ListingRagProperties;
import com.bkanent.listing.entity.ListingEntity;
import com.bkanent.listing.enums.ListingStatusEnum;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/** Resolves current account/role facts through independently authenticated auth RPC. */
@Service
public class ListingRagIdentity {
    public static final String SERVICE = "listing-master-service";
    private static final String A2A_PARENT_SERVICE = "agent-service";
    public static final String SPACE = "listing.knowledge";
    private final ListingRagProperties properties;
    private final ObjectProvider<RagPrincipalRpcService> auth;
    public ListingRagIdentity(ListingRagProperties properties,
                              @Qualifier("ragPrincipalRpcService") ObjectProvider<RagPrincipalRpcService> auth) {
        this.properties = properties;
        this.auth = auth;
    }
    public AuthRagPrincipal resolve(RagCredentialContext credentials) {
        if (com.bkanent.common.authz.AuthzRequestScope.present()) {
            return scopedPrincipal();
        }
        if (credentials == null) {
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        }
        RagPrincipalRpcService provider = auth.getIfAvailable();
        if (provider == null) { throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE); }
        String requestId = UUID.randomUUID().toString();
        String digest = RagCanonicalHash.credentialDigest(credentials);
        RagAuthEnvelope request = sign("auth-service", RagOperation.RESOLVE_PRINCIPAL, requestId, digest,
                RagActorMode.SERVICE, SERVICE, credentials);
        AuthRagPrincipal principal;
        try { principal = provider.resolveRagPrincipal(credentials, request); }
        catch (RagException e) { throw e; }
        catch (RuntimeException e) { throw new RagException(RagErrorCode.DEPENDENCY_UNAVAILABLE); }
        if (principal == null || principal.attestation() == null || principal.userId() == null || principal.userId() <= 0) {
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        }
        RagRequestSigner.verify(principal.attestation(), RagCanonicalHash.principalHash(principal), SERVICE,
                RagOperation.RESOLVE_PRINCIPAL_RESPONSE, requestId, credentials,
                new RagSigningKey(properties.getAuthResponseKeyId(), "auth-service", null,
                        Set.of(RagOperation.RESOLVE_PRINCIPAL_RESPONSE), bytes(properties.getAuthResponseSecret())), Instant.now());
        if (principal.attestation().actorMode() != RagActorMode.USER
                || !String.valueOf(principal.userId()).equals(principal.attestation().actorId())
                || !principal.accountActive() || !principal.versionedAuthorization() && !principal.roleActive()) {
            throw new RagException(RagErrorCode.FORBIDDEN);
        }
        if (principal.expiresAtEpochSecond() <= Instant.now().getEpochSecond()) {
            throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        }
        if (properties.isVersionedAuthorizationRequired() && !principal.versionedAuthorization()) {
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        }
        requireCurrent(principal);
        return principal;
    }
    public AuthRagPrincipal requireReader(RagCredentialContext credentials) {
        if (com.bkanent.common.authz.AuthzRequestScope.present()) {
            String operation = com.bkanent.common.authz.AuthzRequestScope.hasOperation("listing.read.all")
                    ? "listing.read.all" : "listing.read";
            com.bkanent.common.authz.AuthzRequestScope.requireOperation(operation);
            return scopedPrincipal();
        }
        AuthRagPrincipal p = resolve(credentials);
        if (p.versionedAuthorization() ? !p.hasPermission("listing.read")
                : !properties.getReadRoleCodes().contains(p.roleCode())) { throw new RagException(RagErrorCode.FORBIDDEN); }
        return p;
    }
    public AuthRagPrincipal requireAdmin(RagCredentialContext credentials) {
        if (com.bkanent.common.authz.AuthzRequestScope.present()) {
            com.bkanent.common.authz.AuthzRequestScope.requireOperation("listing.index.manage");
            return scopedPrincipal();
        }
        AuthRagPrincipal p = resolve(credentials);
        if (p.versionedAuthorization() ? !p.hasPermission("agent.vector-store.manage")
                : !"ADMIN".equals(p.roleCode()) || !properties.getAdminRoleCodes().contains(p.roleCode())) {
            throw new RagException(RagErrorCode.FORBIDDEN);
        }
        return p;
    }

    private AuthRagPrincipal scopedPrincipal() {
        var response = com.bkanent.common.authz.AuthzRequestScope.requireCurrent();
        var context = response.context();
        long expires = Math.min(context.expiresAtEpochSecond(),
                Math.min(context.runHardDeadlineEpochSecond(), response.freshness().notAfterEpochSecond()));
        if (response.snapshot().grantDeadlineEpochSecond() != null) {
            expires = Math.min(expires, response.snapshot().grantDeadlineEpochSecond());
        }
        return new AuthRagPrincipal(Long.parseLong(context.actorId()), "SIGNED", true, true, expires,
                AuthRagPrincipal.VERSIONED_AUTHORIZATION_VERSION, context.permissionRevision(),
                context.credentialEpoch(), response.snapshot().businessAdmin(),
                java.util.List.of(),
                response.snapshot().permissions(), null);
    }
    public static void requireCurrent(AuthRagPrincipal principal) {
        if (principal == null || principal.userId() == null || principal.userId() <= 0
                || !principal.accountActive() || !principal.versionedAuthorization() && !principal.roleActive()) {
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        }
        if (principal.expiresAtEpochSecond() <= Instant.now().getEpochSecond()) {
            throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        }
        if (!principal.versionedAuthorization() && !"ADMIN".equals(principal.roleCode()) && !"BROKER".equals(principal.roleCode())) {
            throw new RagException(RagErrorCode.FORBIDDEN);
        }
    }
    /** 保留现有签名范围的编码，全量读取身份与候选的在售条件相互独立。 */
    public static boolean activeOnly(AuthRagPrincipal principal) {
        requireCurrent(principal);
        return principal.versionedAuthorization() ? !principal.hasPermission("listing.read.all") : !"ADMIN".equals(principal.roleCode());
    }
    public static boolean canRead(AuthRagPrincipal principal, ListingEntity entity) {
        if (entity == null || !Integer.valueOf(0).equals(entity.getDeleted())) return false;
        requireCurrent(principal);
        return ListingStatusEnum.ON_SALE.name().equals(entity.getStatus());
    }
    public RagAuthEnvelope sign(String audience, RagOperation operation, String requestId, String hash,
                                RagActorMode mode, String actor, RagCredentialContext credentials) {
        long now = Instant.now().getEpochSecond();
        return RagRequestSigner.sign(new RagAuthEnvelope(1, properties.getKeyId(), audience, SERVICE, operation,
                requestId, hash, mode, actor, now, now + 60,
                credentials == null ? null : RagCanonicalHash.credentialDigest(credentials), null), bytes(properties.getSecret()));
    }
    public void verifyCaller(Object request, String requestId, RagOperation operation,
                             RagAuthEnvelope envelope, RagCredentialContext credentials) {
        if (envelope == null) { throw new RagException(RagErrorCode.AUTHENTICATION_FAILED); }
        ListingRagProperties.TrustedCaller caller = properties.getTrustedCallers().get(envelope.keyId());
        if (caller == null) { throw new RagException(RagErrorCode.AUTHENTICATION_FAILED); }
        RagRequestSigner.verify(envelope, RagCanonicalHash.requestHash(request), SERVICE, operation, requestId,
                credentials, new RagSigningKey(envelope.keyId(), caller.getCallerService(), null,
                        Set.of(RagOperation.SEARCH, RagOperation.READ, RagOperation.SUBMIT), bytes(caller.getSecret())), Instant.now());
    }

    /** Caller proof check against a precomputed canonical request hash (contracts outside RagCanonicalHash). */
    private void verifyCallerWithHash(String requestHash, String requestId, RagOperation operation,
                                      RagAuthEnvelope envelope, RagCredentialContext credentials) {
        if (envelope == null) { throw new RagException(RagErrorCode.AUTHENTICATION_FAILED); }
        ListingRagProperties.TrustedCaller caller = properties.getTrustedCallers().get(envelope.keyId());
        if (caller == null) { throw new RagException(RagErrorCode.AUTHENTICATION_FAILED); }
        RagRequestSigner.verify(envelope, requestHash, SERVICE, operation, requestId,
                credentials, new RagSigningKey(envelope.keyId(), caller.getCallerService(), null,
                        Set.of(RagOperation.SEARCH, RagOperation.READ, RagOperation.SUBMIT), bytes(caller.getSecret())), Instant.now());
    }

    public com.bkanent.common.authz.AuthzRequestScope.Scope openAuthorizedReadScope(
            com.bkanent.common.rag.RagAuthorizedListingReadRequest request, RagAuthEnvelope envelope,
            com.bkanent.common.authz.AuthzResponse authorization,
            java.util.Map<String, java.security.PublicKey> authorityKeys) {
        return openAuthorizedOperationScope(request, envelope, authorization, authorityKeys,
                "listing.read", "listing.read.all");
    }

    /** Verifies an internal stable-source RPC against the exact caller request and signed Auth response. */
    public com.bkanent.common.authz.AuthzRequestScope.Scope openAuthorizedBusinessSourceScope(
            Object signedRequest, String requestId, String authorizationEvidenceHash, RagAuthEnvelope envelope,
            com.bkanent.common.authz.AuthzResponse authorization,
            java.util.Map<String, java.security.PublicKey> authorityKeys) {
        return openAuthorizedOperationScope(signedRequest, requestId, authorizationEvidenceHash, envelope,
                authorization, authorityKeys, "listing.read", "listing.read.all");
    }

    public void verifyTradeCaseStatus(ListingTradeCaseStatusCheck request,RagAuthEnvelope envelope) {
        if(request==null||envelope==null||envelope.actorMode()!=RagActorMode.SERVICE
                ||!ListingAcceptedPublicationCheck.MARKETING.equals(envelope.callerService()))
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        var caller=properties.getTrustedCallers().get(envelope.keyId());
        if(caller==null||!ListingAcceptedPublicationCheck.MARKETING.equals(caller.getCallerService()))
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        // 仅此处准许 Marketing 系统精确核原成交状态；既不发送原凭证也不开房源读取权限。
        RagRequestSigner.verify(envelope,RagCanonicalHash.requestHash(request),SERVICE,RagOperation.GET_STATUS,
                request.requestId(),null,new RagSigningKey(envelope.keyId(),caller.getCallerService(),null,
                        Set.of(RagOperation.GET_STATUS),bytes(caller.getSecret())),Instant.now());
    }

    public com.bkanent.common.authz.AuthzRequestScope.Scope openAcceptedPublicationSource(
            ListingAcceptedPublicationCheck request,RagAuthEnvelope envelope,com.bkanent.common.authz.AuthzResponse authorization,
            com.bkanent.common.authz.RequestBinding ingress,java.util.Map<String,java.security.PublicKey> authorityKeys) {
        if(request==null||envelope==null||authorization==null||ingress==null
                ||!ListingAcceptedPublicationCheck.MARKETING.equals(envelope.callerService())
                ||!"gateway".equals(ingress.callerService())||!"PUT".equals(ingress.method())||!ingress.query().isEmpty())
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        var c=authorization.context();
        var path=ListingAcceptedPublicationCheck.path(request.applicationId(),request.commandId(),request.version());
        // 原具名操作的网关签名与服务签名均绑定同一申请及命令；不从旧申请重放原作者会话。
        if(!path.equals(ingress.originalPath())||!path.equals(ingress.targetPath())||ingress.runId()!=null||ingress.sessionId()!=null
                ||!ListingAcceptedPublicationCheck.MARKETING.equals(ingress.audience())
                ||!request.ingressHash().equals(com.bkanent.common.authz.AuthzCanonicalHash.requestBindingHash(ingress))
                ||!c.requestHash().equals(com.bkanent.common.authz.AuthzCanonicalHash.resolveRequestHashFromDigest(request.credentialDigest(),ingress))
                ||!c.requestId().equals(ingress.requestId())||!c.nonce().equals(ingress.nonce())
                ||!Long.valueOf(request.company()).equals(c.companyId())||!Long.valueOf(request.department()).equals(c.departmentId())
                ||!Long.toString(request.issuer()).equals(c.actorId()))
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        return openAuthorizedOperationScope(request,request.requestId(),request.authorizationEvidenceHash(),envelope,authorization,
                authorityKeys,ListingAcceptedPublicationCheck.OPERATION,ListingAcceptedPublicationCheck.OPERATION);
    }

    /** Only Customer may forward its ingress evidence for this time check; neither A2A nor sell-side ownership. */
    public com.bkanent.common.authz.AuthzRequestScope.Scope openActualViewingScope(
            ListingActualViewingCheckRequest request, RagAuthEnvelope envelope,
            com.bkanent.common.authz.AuthzResponse authorization,
            java.util.Map<String, java.security.PublicKey> authorityKeys) {
        if (request == null) throw new RagException(RagErrorCode.INVALID_ARGUMENT);
        if (envelope == null || !ListingActualViewingCheckRequest.CUSTOMER_SERVICE.equals(envelope.callerService())) {
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        }
        var scope = openAuthorizedOperationScope(request, request.requestId(), request.authorizationEvidenceHash(),
                envelope, authorization, authorityKeys, ListingActualViewingCheckRequest.CUSTOMER_OPERATION,
                ListingActualViewingCheckRequest.CUSTOMER_OPERATION);
        try {
            if (com.bkanent.common.authz.AuthzRequestScope.requireBrokerIdentity() <= 0) {
                throw new RagException(RagErrorCode.FORBIDDEN);
            }
            return scope;
        } catch (com.bkanent.common.authz.AuthzException failure) {
            scope.close();
            throw toRagException(failure);
        } catch (RuntimeException failure) {
            scope.close();
            throw failure;
        }
    }

    /** Unlike an inquiry-derived check, the direct path also requires actual Listing permission. */
    public com.bkanent.common.authz.AuthzRequestScope.Scope openDirectActualViewingScope(
            ListingDirectActualViewingCheckRequest request, RagAuthEnvelope envelope,
            com.bkanent.common.authz.AuthzResponse authorization,
            java.util.Map<String, java.security.PublicKey> authorityKeys) {
        if (request == null) throw new RagException(RagErrorCode.INVALID_ARGUMENT);
        if (envelope == null || !ListingActualViewingCheckRequest.CUSTOMER_SERVICE.equals(envelope.callerService())) {
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        }
        var scope = openAuthorizedOperationScope(request, request.requestId(), request.authorizationEvidenceHash(),
                envelope, authorization, authorityKeys, "listing.read", "listing.read.all");
        try {
            com.bkanent.common.authz.AuthzRequestScope.requireOperation(ListingActualViewingCheckRequest.CUSTOMER_OPERATION);
            if (com.bkanent.common.authz.AuthzRequestScope.requireBrokerIdentity() <= 0) {
                throw new RagException(RagErrorCode.FORBIDDEN);
            }
            return scope;
        } catch (com.bkanent.common.authz.AuthzException failure) {
            scope.close();
            throw toRagException(failure);
        } catch (RuntimeException failure) {
            scope.close();
            throw failure;
        }
    }

    public com.bkanent.common.authz.AuthzRequestScope.Scope openAppointmentHistoryScope(
            ListingAppointmentHistoryRequest request, RagAuthEnvelope envelope,
            com.bkanent.common.authz.AuthzResponse authorization,
            java.util.Map<String, java.security.PublicKey> authorityKeys) {
        if (request == null) throw new RagException(RagErrorCode.INVALID_ARGUMENT);
        if (envelope == null || !ListingAppointmentHistoryRequest.CUSTOMER.equals(envelope.callerService())
                || authorization == null
                || authorization.context().runId() != null || authorization.context().sessionId() != null) {
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        }
        var scope = openAuthorizedOperationScope(request, request.requestId(), request.authorizationEvidenceHash(),
                envelope, authorization, authorityKeys, "listing.read", "listing.read.all");
        try {
            com.bkanent.common.authz.AuthzRequestScope.requireOperation(ListingAppointmentHistoryRequest.APPOINTMENT_READ);
            com.bkanent.common.authz.AuthzRequestScope.requireOperation(ListingAppointmentHistoryRequest.TEMPORARY_READ);
            com.bkanent.common.authz.AuthzRequestScope.requireOperation(ListingAppointmentHistoryRequest.VIEWING_READ);
            if (com.bkanent.common.authz.AuthzRequestScope.requireBrokerIdentity() <= 0) throw new RagException(RagErrorCode.FORBIDDEN);
            return scope;
        } catch (com.bkanent.common.authz.AuthzException failure) {
            scope.close();
            throw toRagException(failure);
        } catch (RuntimeException failure) {
            scope.close();
            throw failure;
        }
    }

    /** 原访谈发起/历史只准 Interview 本次签入的原成交窄用途，不开放通用房源读取或写权。 */
    public com.bkanent.common.authz.AuthzRequestScope.Scope openOwnerTradeInterview(
            com.bkanent.common.interview.OwnerTradeInterview.TradeRequest request,RagAuthEnvelope envelope,
            com.bkanent.common.authz.AuthzResponse authorization,java.util.Map<String,java.security.PublicKey> keys){
        return openStudioOwnerTrade(request,envelope,authorization,keys,null);
    }
    public com.bkanent.common.authz.AuthzRequestScope.Scope openStudioOwnerTrade(
            com.bkanent.common.interview.OwnerTradeInterview.TradeRequest request,RagAuthEnvelope envelope,
            com.bkanent.common.authz.AuthzResponse authorization,java.util.Map<String,java.security.PublicKey> keys,com.bkanent.common.interview.StudioOwnerTrade.Access access){
        final String caller="interview-service";
        if(request==null||envelope==null||authorization==null||!caller.equals(envelope.callerService())
                ||envelope.actorMode()!=RagActorMode.USER||!"interview-owner-trade-current".equals(envelope.keyId()))
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        RagRequestSigner.verify(envelope,access==null?request.hash():access.hash("listing",request.hash()),SERVICE,RagOperation.READ,request.requestId(),null,
                new RagSigningKey("interview-owner-trade-current",caller,null,Set.of(RagOperation.READ),
                        bytes(properties.getOwnerTradeInterviewSecret())),Instant.now());
        var ctx=authorization.context();
        try{
            String audience=access==null?caller:"agent-service";
            if(access!=null){
                access.verify(authorization,keys,Instant.now());var t=access.target();
                if(request.purpose()!=com.bkanent.common.interview.OwnerTradeInterview.Purpose.OPEN||t.listingId()!=request.listingId()
                        ||!t.signingId().equals(request.signingId())||!t.completionId().equals(request.completionId())
                        ||access.write()&&envelope.expiresAtEpochSecond()>access.delegation().deadline())throw new RagException(RagErrorCode.FORBIDDEN);
            }
            if(!audience.equals(ctx.audience())||!ctx.actorId().equals(envelope.actorId())||access==null&&(ctx.runId()!=null||ctx.sessionId()!=null)
              ||!request.authorizationEvidenceHash().equals(com.bkanent.common.authz.AuthzCanonicalHash.signedResponseHash(authorization))
              ||envelope.expiresAtEpochSecond()>com.bkanent.common.authz.AuthzDeadlines.effectiveDeadline(ctx,authorization.snapshot(),authorization.freshness())
              ||envelope.issuedAtEpochSecond()<ctx.issuedAtEpochSecond())throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT);
            var scope=com.bkanent.common.authz.AuthzRequestScope.verifyAndOpenForwarded(authorization,audience,keys,Instant.now());
            try{
                com.bkanent.common.authz.AuthzRequestScope.requireOperation(request.purpose().operation());
                com.bkanent.common.authz.AuthzRequestScope.requireOperation(com.bkanent.common.interview.OwnerTradeInterview.MATERIAL);
                com.bkanent.common.authz.AuthzRequestScope.requireOperation(com.bkanent.common.interview.OwnerTradeInterview.CUSTOMER_READ);
                return scope;
            }catch(RuntimeException e){scope.close();throw e;}
        }catch(com.bkanent.common.authz.AuthzException e){throw toRagException(e);}
    }
    public RagAuthEnvelope signOwnerTradeInterview(RagAuthEnvelope original,com.bkanent.common.interview.OwnerTradeInterview.Facts facts){
        long now=Instant.now().getEpochSecond();
        if(!"interview-service".equals(original.callerService())||!"interview-owner-trade-current".equals(original.keyId()))
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        if(now>=original.expiresAtEpochSecond())throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        return RagRequestSigner.sign(new RagAuthEnvelope(1,original.keyId(),"interview-service",SERVICE,RagOperation.READ,
                original.requestId(),facts.proofHash(original.requestHash()),RagActorMode.USER,original.actorId(),now,
                original.expiresAtEpochSecond(),null,null),bytes(properties.getOwnerTradeInterviewSecret()));
    }

    /** Verifies an Auth-signed context carried by Marketing/MCP without forwarding a user bearer token. */
    public com.bkanent.listing.source.ListingAccessScope verifyAuthorizedBusinessSourceContext(
            com.bkanent.common.rag.RagContextAuthorizedListingBusinessBatchReadRequest request,
            RagAuthEnvelope envelope, java.util.Map<String, java.security.PublicKey> authorityKeys) {
        return verifyMarketingBusinessContext(request, request == null ? null : request.requestId(),
                request == null ? null : request.authorizationContext(), request == null ? null : request.freshness(),
                envelope, authorityKeys);
    }

    public com.bkanent.listing.source.ListingAccessScope verifyMarketingCandidateContext(
            com.bkanent.common.rag.RagContextAuthorizedMarketingCandidatesRequest request, RagAuthEnvelope envelope,
            java.util.Map<String, java.security.PublicKey> authorityKeys) {
        return verifyMarketingBusinessContext(request, request == null ? null : request.requestId(),
                request == null ? null : request.authorizationContext(), request == null ? null : request.freshness(),
                envelope, authorityKeys);
    }

    public com.bkanent.listing.source.ListingAccessScope verifyMarketingCandidateCheckContext(
            com.bkanent.common.rag.RagContextAuthorizedMarketingCandidateCheckRequest request, RagAuthEnvelope envelope,
            java.util.Map<String, java.security.PublicKey> authorityKeys) {
        var scope = verifyMarketingBusinessContext(request, request == null ? null : request.requestId(),
                request == null ? null : request.authorizationContext(), request == null ? null : request.freshness(),
                envelope, authorityKeys);
        if (!request.authorizationContext().allowedOperations().contains("marketing.draft.write.own")) {
            throw new RagException(RagErrorCode.FORBIDDEN);
        }
        return scope;
    }

    public com.bkanent.listing.source.ListingAccessScope verifyMarketingCaseAlternativesContext(
            com.bkanent.common.rag.RagContextAuthorizedMarketingCaseAlternativesRequest request, RagAuthEnvelope envelope,
            java.util.Map<String, java.security.PublicKey> authorityKeys) {
        var scope = verifyMarketingBusinessContext(request, request == null ? null : request.requestId(),
                request == null ? null : request.authorizationContext(), request == null ? null : request.freshness(),
                envelope, authorityKeys);
        if (!request.authorizationContext().allowedOperations().containsAll(
                java.util.Set.of("marketing.draft.write.own", "listing.read"))) {
            throw new RagException(RagErrorCode.FORBIDDEN);
        }
        return scope;
    }

    private com.bkanent.listing.source.ListingAccessScope verifyMarketingBusinessContext(Object request, String requestId,
            com.bkanent.common.authz.AuthorizationContext context, com.bkanent.common.authz.AuthzFreshness freshness,
            RagAuthEnvelope envelope, java.util.Map<String, java.security.PublicKey> authorityKeys) {
        try {
            if (request == null || envelope == null || authorityKeys == null || authorityKeys.isEmpty()) {
                throw new com.bkanent.common.authz.AuthzException(
                        com.bkanent.common.authz.AuthzErrorCode.AUTHENTICATION_REQUIRED);
            }
            String caller = "marketing-content-service";
            verifyCaller(request, requestId, RagOperation.READ, envelope, null);
            long now = Instant.now().getEpochSecond();
            if (envelope.actorMode() != RagActorMode.USER
                    || !caller.equals(envelope.callerService())
                    || !(caller.equals(context.audience()) || A2A_PARENT_SERVICE.equals(context.audience()))
                    || !context.actorId().equals(envelope.actorId())
                    || !context.actorId().equals(freshness.userId())
                    || context.permissionRevision() != freshness.permissionRevision()
                    || context.credentialEpoch() != freshness.credentialEpoch()
                    || !context.permissionHash().equals(freshness.permissionHash())
                    || freshness.status() != com.bkanent.common.authz.AuthorizationStatus.ACTIVE
                    || context.issuedAtEpochSecond() < freshness.checkedAtEpochSecond()
                    || envelope.expiresAtEpochSecond() > context.expiresAtEpochSecond()
                    || envelope.expiresAtEpochSecond() > context.runHardDeadlineEpochSecond()
                    || envelope.expiresAtEpochSecond() > freshness.notAfterEpochSecond()) {
                throw new com.bkanent.common.authz.AuthzException(
                        com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT);
            }
            com.bkanent.common.authz.AuthzSignature.verifyContext(context, context.audience(), authorityKeys,
                    Instant.ofEpochSecond(now));
            com.bkanent.common.authz.AuthzSignature.verifyFreshness(freshness, authorityKeys,
                    Instant.ofEpochSecond(now));
            boolean businessWide = context.allowedOperations().contains("listing.read.all");
            String operation = businessWide ? "listing.read.all" : "listing.read";
            if (!context.allowedOperations().contains(operation)) {
                throw new com.bkanent.common.authz.AuthzException(
                        com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
            }
            Long brokerId = context.businessIdentities().get("BROKER");
            return new com.bkanent.listing.source.ListingAccessScope(Long.parseLong(context.actorId()),
                    businessWide ? null : brokerId, businessWide);
        } catch (com.bkanent.common.authz.AuthzException failure) {
            throw toRagException(failure);
        }
    }

    /** Verifies one caller-signed Listing request for its exact user or explicitly-wide operation. */
    public com.bkanent.common.authz.AuthzRequestScope.Scope openAuthorizedOperationScope(
            com.bkanent.common.rag.RagAuthorizedListingReadRequest request, RagAuthEnvelope envelope,
            com.bkanent.common.authz.AuthzResponse authorization,
            java.util.Map<String, java.security.PublicKey> authorityKeys,
            String ownOperation, String businessWideOperation) {
        return openAuthorizedOperationScope(request, request == null ? null : request.request().requestId(),
                request == null ? null : request.authorizationEvidenceHash(), envelope, authorization,
                authorityKeys, ownOperation, businessWideOperation);
    }

    public com.bkanent.common.authz.AuthzRequestScope.Scope openAuthorizedAssetWriteScope(
            com.bkanent.common.rag.RagAuthorizedListingAssetWriteRequest request, RagAuthEnvelope envelope,
            com.bkanent.common.authz.AuthzResponse authorization,
            java.util.Map<String, java.security.PublicKey> authorityKeys) {
        return openAuthorizedOperationScope(request, request == null ? null : request.request().requestId(),
                request == null ? null : request.authorizationEvidenceHash(), envelope, authorization,
                authorityKeys, "listing.assets.bind.own", "listing.assets.bind.all");
    }

    private com.bkanent.common.authz.AuthzRequestScope.Scope openAuthorizedOperationScope(
            Object signedRequest, String requestId, String authorizationEvidenceHash, RagAuthEnvelope envelope,
            com.bkanent.common.authz.AuthzResponse authorization,
            java.util.Map<String, java.security.PublicKey> authorityKeys,
            String ownOperation, String businessWideOperation) {
        try {
            if (signedRequest == null || requestId == null || authorizationEvidenceHash == null
                    || authorization == null || authorityKeys == null || authorityKeys.isEmpty()) {
                throw new com.bkanent.common.authz.AuthzException(
                        com.bkanent.common.authz.AuthzErrorCode.AUTHENTICATION_REQUIRED);
            }
            verifyCaller(signedRequest, requestId, RagOperation.READ, envelope, null);
            var context = authorization.context();
            if (envelope.actorMode() != RagActorMode.USER
                    || !context.audience().equals(envelope.callerService())
                    || !context.actorId().equals(envelope.actorId())
                    || !authorizationEvidenceHash.equals(
                    com.bkanent.common.authz.AuthzCanonicalHash.signedResponseHash(authorization))) {
                throw new com.bkanent.common.authz.AuthzException(
                        com.bkanent.common.authz.AuthzErrorCode.AUTHENTICATION_FAILED);
            }
            var scope = com.bkanent.common.authz.AuthzRequestScope.verifyAndOpenForwarded(authorization,
                    envelope.callerService(), authorityKeys, Instant.now());
            try {
                String operationCode = context.allowedOperations().contains(businessWideOperation)
                        ? businessWideOperation : ownOperation;
                com.bkanent.common.authz.AuthzRequestScope.requireOperation(operationCode);
                return scope;
            } catch (RuntimeException failure) {
                scope.close();
                throw failure;
            }
        } catch (com.bkanent.common.authz.AuthzException failure) {
            throw toRagException(failure);
        }
    }

    /** Verifies an A2A run context and the exact caller proof for one private RPC read. */
    public AuthRagPrincipal verifyAuthorizedReadContext(
            com.bkanent.common.rag.RagContextAuthorizedListingReadRequest request,
            RagAuthEnvelope envelope, java.util.Map<String, java.security.PublicKey> authorityKeys) {
        return verifyAuthorizedOperationContext(request, envelope, authorityKeys,
                "listing.read", "listing.read.all");
    }

    public com.bkanent.common.authz.AuthzRequestScope.Scope openOwnerEntrustScope(
            com.bkanent.common.rag.ListingOwnerEntrustCheck check, RagAuthEnvelope envelope,
            com.bkanent.common.authz.AuthzResponse authorization, com.bkanent.common.authz.RequestBinding ingress,
            java.util.Map<String, java.security.PublicKey> authorityKeys) {
        var caller = com.bkanent.common.rag.ListingOwnerEntrustCheck.CUSTOMER;
        if (check == null || envelope == null || authorization == null || ingress == null
                || !caller.equals(envelope.callerService()) || !caller.equals(ingress.audience())
                || !"gateway".equals(ingress.callerService()) || !"POST".equals(ingress.method()) || !ingress.query().isEmpty())
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        var path = com.bkanent.common.rag.ListingOwnerEntrustCheck.path(check.customerId());
        var context = authorization.context();
        // 双向绑定实际网关入口及转发的四个确切业务编号，不把咨询权限或历史会话当委托权限。
        if (!path.equals(ingress.originalPath()) || !path.equals(ingress.targetPath())
                || ingress.runId() != null || ingress.sessionId() != null || context.runId() != null || context.sessionId() != null
                || !context.requestId().equals(ingress.requestId()) || !context.nonce().equals(ingress.nonce())
                || !check.ingressHash().equals(com.bkanent.common.authz.AuthzCanonicalHash.requestBindingHash(ingress))
                || !context.requestHash().equals(com.bkanent.common.authz.AuthzCanonicalHash.resolveRequestHashFromDigest(check.credentialDigest(), ingress))
                || envelope.expiresAtEpochSecond() > com.bkanent.common.authz.AuthzDeadlines.effectiveDeadline(
                    context, authorization.snapshot(), authorization.freshness()))
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        var scope = openAuthorizedOperationScope(check, check.requestId(), check.authorizationEvidenceHash(),
                envelope, authorization, authorityKeys, com.bkanent.common.rag.ListingOwnerEntrustCheck.OWN,
                com.bkanent.common.rag.ListingOwnerEntrustCheck.ALL);
        try {
            com.bkanent.common.authz.AuthzRequestScope.requireUserOrLegacyBrokerOwnership(check.ownerUserId(), null,
                    com.bkanent.common.rag.ListingOwnerEntrustCheck.OWN, com.bkanent.common.rag.ListingOwnerEntrustCheck.ALL);
            return scope;
        } catch (com.bkanent.common.authz.AuthzException failure) {
            scope.close();
            throw toRagException(failure);
        } catch (RuntimeException failure) {
            scope.close();
            throw failure;
        }
    }

    /** 绑定真实共享资料 HTTP 路径、用途与当前原签上下文，不把原档读权限或咨询权限转成写权。 */
    public com.bkanent.common.authz.AuthzRequestScope.Scope openOwnerContactScope(
            com.bkanent.common.rag.ListingOwnerContactReadRequest check,RagAuthEnvelope envelope,
            com.bkanent.common.authz.AuthzResponse authorization,com.bkanent.common.authz.RequestBinding ingress,
            java.util.Map<String,java.security.PublicKey> authorityKeys) {
        if(check==null||envelope==null||authorization==null||ingress==null||
                !"customer-service".equals(envelope.callerService())||!"customer-service".equals(ingress.audience())
                ||!"gateway".equals(ingress.callerService())||!(check.correction()?"PUT":"GET").equals(ingress.method())
                ||!ingress.query().isEmpty())throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        var context=authorization.context();
        var path=com.bkanent.common.rag.ListingOwnerContactReadRequest.path(check.listingId());
        if(!path.equals(ingress.originalPath())||!path.equals(ingress.targetPath())
                ||ingress.runId()!=null||ingress.sessionId()!=null||context.runId()!=null||context.sessionId()!=null
                ||!context.requestId().equals(ingress.requestId())||!context.nonce().equals(ingress.nonce())
                ||!check.ingressHash().equals(com.bkanent.common.authz.AuthzCanonicalHash.requestBindingHash(ingress))
                ||!context.requestHash().equals(com.bkanent.common.authz.AuthzCanonicalHash.resolveRequestHashFromDigest(check.credentialDigest(),ingress))
                ||envelope.expiresAtEpochSecond()>com.bkanent.common.authz.AuthzDeadlines.effectiveDeadline(context,authorization.snapshot(),authorization.freshness()))
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        var scope=openAuthorizedOperationScope(check,check.requestId(),check.authorizationEvidenceHash(),
                envelope,authorization,authorityKeys,"customer.read","customer.read.all");
        try {
            com.bkanent.common.authz.AuthzRequestScope.requireOperation(
                    com.bkanent.common.authz.AuthzRequestScope.hasOperation("listing.read.all")?"listing.read.all":"listing.read");
            if(check.correction())com.bkanent.common.authz.AuthzRequestScope.requireOperation(
                    com.bkanent.common.authz.AuthzRequestScope.hasOperation(com.bkanent.common.rag.ListingOwnerContactReadRequest.ALL)?
                    com.bkanent.common.rag.ListingOwnerContactReadRequest.ALL:com.bkanent.common.rag.ListingOwnerContactReadRequest.OWN);
            return scope;
        }catch(RuntimeException failure){scope.close();throw failure;}
    }

    public RagAuthEnvelope signOwnerContact(RagAuthEnvelope original,com.bkanent.common.rpc.ListingOwnerContactReadReply result) {
        var caller=properties.getTrustedCallers().get(original.keyId());long now=Instant.now().getEpochSecond();
        if(caller==null||!"customer-service".equals(caller.getCallerService())||!"customer-service".equals(original.callerService())
                ||original.actorMode()!=RagActorMode.USER||original.operation()!=RagOperation.READ)
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        if(now>=original.expiresAtEpochSecond())throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        return RagRequestSigner.sign(new RagAuthEnvelope(1,original.keyId(),"customer-service",SERVICE,RagOperation.READ,
                original.requestId(),com.bkanent.common.rag.RagCanonicalHash.listingOwnerContactProofHash(original.requestHash(),result),
                RagActorMode.USER,original.actorId(),now,original.expiresAtEpochSecond(),null,null),bytes(caller.getSecret()));
    }

    /** 校验普通咨询的原入口签名及两种用途权限，不把它降级为 Agent 或通用房源读取。 */
    public com.bkanent.common.authz.AuthzRequestScope.Scope openDirectInquiryScope(
            com.bkanent.common.rag.ListingDirectInquiryVerifyRequest request, RagAuthEnvelope envelope,
            com.bkanent.common.authz.AuthzResponse authorization, java.util.Map<String, java.security.PublicKey> authorityKeys) {
        if (request == null || envelope == null || authorization == null || !"customer-service".equals(envelope.callerService())
                || authorization.context().runId() != null || authorization.context().sessionId() != null) {
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        }
        var scope = openAuthorizedOperationScope(request, request.requestId(), request.authorizationEvidenceHash(),
                envelope, authorization, authorityKeys, "listing.read", "listing.read.all");
        try {
            com.bkanent.common.authz.AuthzRequestScope.requireOperation(
                    com.bkanent.common.authz.AuthzRequestScope.hasOperation("customer.inquiry.write.all")
                            ? "customer.inquiry.write.all" : "customer.inquiry.write.own");
            com.bkanent.common.authz.AuthzRequestScope.requireBrokerIdentity();
            if (envelope.expiresAtEpochSecond() > com.bkanent.common.authz.AuthzDeadlines.effectiveDeadline(
                    authorization.context(), authorization.snapshot(), authorization.freshness())) {
                throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
            }
            return scope;
        } catch (com.bkanent.common.authz.AuthzException failure) {
            scope.close();
            throw toRagException(failure);
        } catch (RuntimeException failure) {
            scope.close();
            throw failure;
        }
    }

    /** 仅签当前已核实咨询原请求的实际项目返回，使用原可信服务关系和原期限。 */
    public RagAuthEnvelope signInquiryProject(RagAuthEnvelope original,
            com.bkanent.common.rpc.ListingProjectEvidence project,long listingId,String version) {
        var caller=properties.getTrustedCallers().get(original.keyId());
        long now=Instant.now().getEpochSecond();
        if(caller==null || !"customer-service".equals(caller.getCallerService())
                || !"customer-service".equals(original.callerService()) || original.actorMode()!=RagActorMode.USER
                ||original.operation()!=RagOperation.READ) throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        if(original.expiresAtEpochSecond()<=now) throw new RagException(RagErrorCode.AUTHENTICATION_EXPIRED);
        return RagRequestSigner.sign(new RagAuthEnvelope(1,original.keyId(),"customer-service",SERVICE,RagOperation.READ,
                original.requestId(),project.proofHash(original.requestHash(),listingId,version),RagActorMode.USER,original.actorId(),
                now,original.expiresAtEpochSecond(),null,null),bytes(caller.getSecret()));
    }

    /** Verifies a Customer inquiry-verify caller bound to an Auth-signed execution context (listing.read range). */
    public AuthRagPrincipal verifyAuthorizedInquiryVerifyContext(
            com.bkanent.common.rag.RagContextAuthorizedListingInquiryVerifyRequest request,
            RagAuthEnvelope envelope, java.util.Map<String, java.security.PublicKey> authorityKeys) {
        try {
            if (request == null || envelope == null || authorityKeys == null || authorityKeys.isEmpty()) {
                throw new com.bkanent.common.authz.AuthzException(
                        com.bkanent.common.authz.AuthzErrorCode.AUTHENTICATION_REQUIRED);
            }
            verifyCallerWithHash(ListingVerifyContractHash.listingInquiryVerifyRequestHash(request),
                    request.request().requestId(), RagOperation.READ, envelope, null);
            ListingRagProperties.TrustedCaller caller = properties.getTrustedCallers().get(envelope.keyId());
            var context = request.authorizationContext();
            var freshness = request.freshness();
            long now = Instant.now().getEpochSecond();
            // 上下文受众双收：可信调用方服务名（customer-service 的网关入口绑定上下文）
            // 或 agent-service（A2A 运行上下文），与 Customer 侧验签模式一致（LR-177）。
            if (envelope.actorMode() != RagActorMode.USER
                    || caller == null
                    || !(caller.getCallerService().equals(context.audience())
                        || A2A_PARENT_SERVICE.equals(context.audience()))
                    || !context.actorId().equals(envelope.actorId())
                    || !context.actorId().equals(freshness.userId())
                    || context.permissionRevision() != freshness.permissionRevision()
                    || context.credentialEpoch() != freshness.credentialEpoch()
                    || !context.permissionHash().equals(freshness.permissionHash())
                    || context.runId() == null || context.sessionId() == null
                    || context.issuedAtEpochSecond() < freshness.checkedAtEpochSecond()
                    || envelope.expiresAtEpochSecond() > context.expiresAtEpochSecond()
                    || envelope.expiresAtEpochSecond() > context.runHardDeadlineEpochSecond()
                    || envelope.expiresAtEpochSecond() > freshness.notAfterEpochSecond()) {
                throw new com.bkanent.common.authz.AuthzException(
                        com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT);
            }
            com.bkanent.common.authz.AuthzSignature.verifyContext(context, context.audience(), authorityKeys,
                    Instant.ofEpochSecond(now));
            com.bkanent.common.authz.AuthzSignature.verifyFreshness(freshness, authorityKeys,
                    Instant.ofEpochSecond(now));
            boolean businessWide = context.allowedOperations().contains("listing.read.all");
            String operation = businessWide ? "listing.read.all" : "listing.read";
            if (!context.allowedOperations().contains(operation)) {
                throw new com.bkanent.common.authz.AuthzException(
                        com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
            }
            long expires = Math.min(context.expiresAtEpochSecond(), Math.min(context.runHardDeadlineEpochSecond(),
                    freshness.notAfterEpochSecond()));
            boolean platformAdministrator = context.allowedOperations().contains("auth.users.manage");
            return new AuthRagPrincipal(Long.parseLong(context.actorId()), "SIGNED", true, true, expires,
                    AuthRagPrincipal.VERSIONED_AUTHORIZATION_VERSION, context.permissionRevision(),
                    context.credentialEpoch(), platformAdministrator, java.util.List.of(),
                    context.allowedOperations(), null);
        } catch (com.bkanent.common.authz.AuthzException failure) {
            throw toRagException(failure);
        }
    }

    /** 仅原已验 Customer 读命令的当前候选回应，使用同一已配置服务身份绑定原命令与事实摘要。 */
    public com.bkanent.common.listing.ListingBuyerMatchRead.Reply signBuyerMatchReply(
            com.bkanent.common.listing.ListingBuyerMatchRead.Reply reply,RagAuthEnvelope original){
        var caller=properties.getTrustedCallers().get(original.keyId());
        long now=Instant.now().getEpochSecond();
        if(caller==null||!"customer-service".equals(caller.getCallerService())
                ||!"customer-service".equals(original.callerService())||original.operation()!=RagOperation.READ
                ||!reply.requestId().equals(original.requestId())||original.expiresAtEpochSecond()<=now)
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        var proof=RagRequestSigner.sign(new RagAuthEnvelope(1,original.keyId(),"customer-service",SERVICE,RagOperation.READ,
                reply.requestId(),RagCanonicalHash.buyerMatchReplyHash(original.requestHash(),reply),
                RagActorMode.USER,original.actorId(),now,original.expiresAtEpochSecond(),null,null),bytes(caller.getSecret()));
        return new com.bkanent.common.listing.ListingBuyerMatchRead.Reply(reply.requestId(),reply.items(),reply.nextCursor(),proof);
    }

    /** Customer 原匹配只可读取现行买方在售范围；复用当前 Auth 签名与既有服务身份，不借 Marketing 通用权。 */
    public AuthRagPrincipal verifyBuyerMatchReadContext(
            com.bkanent.common.rag.RagContextAuthorizedBuyerMatchReadRequest request,RagAuthEnvelope envelope,
            java.util.Map<String,java.security.PublicKey> authorityKeys){
        if(request==null||envelope==null||!"customer-service".equals(envelope.callerService()))
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        var context=request.authorizationContext();
        // 两个业务操作独立核对，管理员或 customer.read.all 不能代替任一项。
        var verified=verifyAuthorizedOperationContext(request,request.requestId(),context,request.freshness(),
                envelope,authorityKeys,"listing.read","listing.read.all");
        if(!context.allowedOperations().contains(request.matchOperation()))
            throw new RagException(RagErrorCode.FORBIDDEN);
        if(context.companyId()==null||context.companyId()<=0)
            throw new RagException(RagErrorCode.AUTHENTICATION_FAILED);
        return verified;
    }

    /** Validates an A2A/MCP signed execution context for a narrower Listing operation. */
    public AuthRagPrincipal verifyAuthorizedOperationContext(
            com.bkanent.common.rag.RagContextAuthorizedListingReadRequest request,
            RagAuthEnvelope envelope, java.util.Map<String, java.security.PublicKey> authorityKeys,
            String ownOperation, String businessWideOperation) {
        return verifyAuthorizedOperationContext(request,
                request == null ? null : request.request().requestId(),
                request == null ? null : request.authorizationContext(),
                request == null ? null : request.freshness(), envelope, authorityKeys,
                ownOperation, businessWideOperation);
    }

    /** Verifies a Customer comparison-report-verify caller bound to an Auth-signed execution context (compare.report.read.own). */
    public AuthRagPrincipal verifyAuthorizedComparisonReportVerifyContext(
            com.bkanent.common.rag.RagContextAuthorizedComparisonReportVerifyRequest request,
            RagAuthEnvelope envelope, java.util.Map<String, java.security.PublicKey> authorityKeys) {
        try {
            if (request == null || envelope == null || authorityKeys == null || authorityKeys.isEmpty()) {
                throw new com.bkanent.common.authz.AuthzException(
                        com.bkanent.common.authz.AuthzErrorCode.AUTHENTICATION_REQUIRED);
            }
            verifyCallerWithHash(ListingVerifyContractHash.comparisonReportVerifyRequestHash(request),
                    request.request().requestId(), RagOperation.READ, envelope, null);
            ListingRagProperties.TrustedCaller caller = properties.getTrustedCallers().get(envelope.keyId());
            var context = request.authorizationContext();
            var freshness = request.freshness();
            long now = Instant.now().getEpochSecond();
            // 上下文受众双收：可信调用方服务名（customer-service 的网关入口绑定上下文）
            // 或 agent-service（A2A 运行上下文），与 Customer 侧验签模式一致（LR-177）。
            if (envelope.actorMode() != RagActorMode.USER
                    || caller == null
                    || !(caller.getCallerService().equals(context.audience())
                        || A2A_PARENT_SERVICE.equals(context.audience()))
                    || !context.actorId().equals(envelope.actorId())
                    || !context.actorId().equals(freshness.userId())
                    || context.permissionRevision() != freshness.permissionRevision()
                    || context.credentialEpoch() != freshness.credentialEpoch()
                    || !context.permissionHash().equals(freshness.permissionHash())
                    || context.runId() == null || context.sessionId() == null
                    || context.issuedAtEpochSecond() < freshness.checkedAtEpochSecond()
                    || envelope.expiresAtEpochSecond() > context.expiresAtEpochSecond()
                    || envelope.expiresAtEpochSecond() > context.runHardDeadlineEpochSecond()
                    || envelope.expiresAtEpochSecond() > freshness.notAfterEpochSecond()) {
                throw new com.bkanent.common.authz.AuthzException(
                        com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT);
            }
            com.bkanent.common.authz.AuthzSignature.verifyContext(context, context.audience(), authorityKeys,
                    Instant.ofEpochSecond(now));
            com.bkanent.common.authz.AuthzSignature.verifyFreshness(freshness, authorityKeys,
                    Instant.ofEpochSecond(now));
            // 对比报告读取只有 own 一档（own=all=该操作），不存在业务宽域变体（LR 参见对比域迁移 460）。
            if (!context.allowedOperations().contains("compare.report.read.own")) {
                throw new com.bkanent.common.authz.AuthzException(
                        com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
            }
            long expires = Math.min(context.expiresAtEpochSecond(), Math.min(context.runHardDeadlineEpochSecond(),
                    freshness.notAfterEpochSecond()));
            return new AuthRagPrincipal(Long.parseLong(context.actorId()), "SIGNED", true, true, expires,
                    AuthRagPrincipal.VERSIONED_AUTHORIZATION_VERSION, context.permissionRevision(),
                    context.credentialEpoch(), false,
                    java.util.List.of("USER"),
                    context.allowedOperations(), null);
        } catch (com.bkanent.common.authz.AuthzException failure) {
            throw toRagException(failure);
        }
    }

    public AuthRagPrincipal verifyAuthorizedAssetWriteContext(
            com.bkanent.common.rag.RagContextAuthorizedListingAssetWriteRequest request,
            RagAuthEnvelope envelope, java.util.Map<String, java.security.PublicKey> authorityKeys) {
        return verifyAuthorizedOperationContext(request,
                request == null ? null : request.request().requestId(),
                request == null ? null : request.authorizationContext(),
                request == null ? null : request.freshness(), envelope, authorityKeys,
                "listing.assets.bind.own", "listing.assets.bind.all");
    }

    private AuthRagPrincipal verifyAuthorizedOperationContext(
            Object signedRequest, String requestId,
            com.bkanent.common.authz.AuthorizationContext context,
            com.bkanent.common.authz.AuthzFreshness freshness,
            RagAuthEnvelope envelope, java.util.Map<String, java.security.PublicKey> authorityKeys,
            String ownOperation, String businessWideOperation) {
        return verifyAuthorizedOperationContext(
                signedRequest == null ? null : RagCanonicalHash.requestHash(signedRequest), requestId,
                context, freshness, envelope, authorityKeys, ownOperation, businessWideOperation);
    }

    private AuthRagPrincipal verifyAuthorizedOperationContext(
            String requestHash, String requestId,
            com.bkanent.common.authz.AuthorizationContext context,
            com.bkanent.common.authz.AuthzFreshness freshness,
            RagAuthEnvelope envelope, java.util.Map<String, java.security.PublicKey> authorityKeys,
            String ownOperation, String businessWideOperation) {
        try {
            if (requestHash == null || requestId == null || context == null || freshness == null
                    || envelope == null || authorityKeys == null || authorityKeys.isEmpty()) {
                throw new com.bkanent.common.authz.AuthzException(
                        com.bkanent.common.authz.AuthzErrorCode.AUTHENTICATION_REQUIRED);
            }
            verifyCallerWithHash(requestHash, requestId, RagOperation.READ, envelope, null);
            long now = Instant.now().getEpochSecond();
            if (envelope.actorMode() != RagActorMode.USER
                    || !A2A_PARENT_SERVICE.equals(context.audience())
                    || !context.actorId().equals(envelope.actorId())
                    || !context.actorId().equals(freshness.userId())
                    || context.permissionRevision() != freshness.permissionRevision()
                    || context.credentialEpoch() != freshness.credentialEpoch()
                    || !context.permissionHash().equals(freshness.permissionHash())
                    || context.runId() == null || context.sessionId() == null
                    || context.issuedAtEpochSecond() < freshness.checkedAtEpochSecond()
                    || envelope.expiresAtEpochSecond() > context.expiresAtEpochSecond()
                    || envelope.expiresAtEpochSecond() > context.runHardDeadlineEpochSecond()
                    || envelope.expiresAtEpochSecond() > freshness.notAfterEpochSecond()) {
                throw new com.bkanent.common.authz.AuthzException(
                        com.bkanent.common.authz.AuthzErrorCode.CONTEXT_CONFLICT);
            }
            com.bkanent.common.authz.AuthzSignature.verifyContext(context, A2A_PARENT_SERVICE, authorityKeys,
                    Instant.ofEpochSecond(now));
            com.bkanent.common.authz.AuthzSignature.verifyFreshness(freshness, authorityKeys,
                    Instant.ofEpochSecond(now));
            boolean businessWide = context.allowedOperations().contains(businessWideOperation);
            String operation = businessWide ? businessWideOperation : ownOperation;
            if (!context.allowedOperations().contains(operation)) {
                throw new com.bkanent.common.authz.AuthzException(
                        com.bkanent.common.authz.AuthzErrorCode.PERMISSION_DENIED);
            }
            long expires = Math.min(context.expiresAtEpochSecond(), Math.min(context.runHardDeadlineEpochSecond(),
                    freshness.notAfterEpochSecond()));
            boolean platformAdministrator = context.allowedOperations().contains("auth.users.manage");
            return new AuthRagPrincipal(Long.parseLong(context.actorId()), "SIGNED", true, true, expires,
                    AuthRagPrincipal.VERSIONED_AUTHORIZATION_VERSION, context.permissionRevision(),
                    context.credentialEpoch(), platformAdministrator, java.util.List.of(),
                    context.allowedOperations(), null);
        } catch (com.bkanent.common.authz.AuthzException failure) {
            throw toRagException(failure);
        }
    }

    private static RagException toRagException(com.bkanent.common.authz.AuthzException failure) {
        RagErrorCode code = switch (failure.code()) {
            case PERMISSION_DENIED -> RagErrorCode.FORBIDDEN;
            case EXPIRED -> RagErrorCode.AUTHENTICATION_EXPIRED;
            case INVALID_ARGUMENT -> RagErrorCode.INVALID_ARGUMENT;
            case AUTHORIZATION_UNAVAILABLE -> RagErrorCode.DEPENDENCY_UNAVAILABLE;
            case CONTEXT_CONFLICT, REPLAY_DETECTED, AUTHENTICATION_REQUIRED, AUTHENTICATION_FAILED ->
                    RagErrorCode.AUTHENTICATION_FAILED;
        };
        return new RagException(code);
    }
    static byte[] bytes(String secret) {
        if (secret == null || secret.isBlank()) { throw new RagException(RagErrorCode.AUTHENTICATION_FAILED); }
        return secret.getBytes(StandardCharsets.UTF_8);
    }
}
