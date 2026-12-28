package com.bkanent.auth.authorization;

import static com.bkanent.common.authz.ListingRegistrationStoreReceipt.CALLER;
import static com.bkanent.common.authz.ListingRegistrationStoreReceipt.OPERATION;

import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzDeadlines;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzOperationPolicy;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzRpcOperation;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.CallerProof;
import com.bkanent.common.authz.ListingRegistrationStoreReceipt;
import com.bkanent.common.authz.ListingRegistrationDayStoreReceipt;
import com.bkanent.common.authz.ListingSigningDraftDayStoreReceipt;
import com.bkanent.common.authz.ListingViewingAppointmentDayStoreReceipt;
import com.bkanent.common.authz.ListingSingleSigningSubmissionDayStoreReceipt;
import com.bkanent.common.authz.ListingSingleSigningResubmissionDayStoreReceipt;
import com.bkanent.common.authz.ListingCollaborationResubmissionDayStoreReceipt;
import com.bkanent.common.authz.ListingCollaborationRegistrationDayStoreReceipt;
import com.bkanent.common.authz.ListingTransferFirstDayStoreReceipt;
import com.bkanent.common.authz.ListingTransferCorrectionDayStoreReceipt;
import com.bkanent.common.authz.RequestBinding;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

/** 原挂牌作业门店的独立可信来源；本切片不安装正式传输、权限或默认服务密钥。 */
public final class ListingRegistrationStoreAdmission {
    private final AuthorizationRepository repository;
    private final Map<String, PublicKey> authorizationKeys;
    private final Map<String, PublicKey> listingKeys;
    private final Set<AuthzRpcOperation> listingAcl;
    private final Clock clock;

    public ListingRegistrationStoreAdmission(AuthorizationRepository repository, Map<String, PublicKey> authorizationKeys,
            Map<String, PublicKey> listingKeys, Set<AuthzRpcOperation> listingAcl, Clock clock) {
        this.repository = repository;
        this.authorizationKeys = Map.copyOf(authorizationKeys);
        this.listingKeys = Map.copyOf(listingKeys);
        this.listingAcl = Set.copyOf(listingAcl);
        this.clock = clock;
    }

    ListingRegistrationStoreReceipt checkAndIssue(RequestBinding original, String credentialDigest, AuthzResponse ingress,
            CallerProof proof, String keyId, PrivateKey key) {
        if (original == null || credentialDigest == null || ingress == null || proof == null) throw denied();
        Instant now = clock.instant();
        AuthzSignature.verifyCallerProof(proof, CALLER, "auth-service", AuthzRpcOperation.CHECK_LISTING_REGISTRATION_STORE,
                proof.requestId(), ListingRegistrationStoreReceipt.callerHash(ingress), proof.nonce(), listingAcl, listingKeys, now);
        try (var ignored = AuthzRequestScope.verifyAndOpenForwarded(ingress, CALLER, authorizationKeys, now)) {
            ListingRegistrationStoreReceipt.requireOriginal(ingress, original, credentialDigest, now);
            AuthzRequestScope.requireOperation(OPERATION);
            var context = ingress.context();
            long actor = AuthzRequestScope.actorId();
            long broker = AuthzRequestScope.requireBrokerIdentity();
            Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
            if (company == null || proof.requestId().equals(original.requestId()) || proof.nonce().equals(original.nonce())
                    || proof.issuedAtEpochSecond() < context.issuedAtEpochSecond()
                    || proof.expiresAtEpochSecond() > Math.min(original.expiresAtEpochSecond(),
                    AuthzDeadlines.effectiveDeadline(context, ingress.snapshot(), ingress.freshness()))) throw denied();
            if (!repository.consumeNonce(CALLER, proof.keyId(), AuthzCanonicalHash.bodyHash(
                    proof.nonce().getBytes(StandardCharsets.US_ASCII)), now, Instant.ofEpochSecond(proof.expiresAtEpochSecond()))) {
                throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
            }
            return repository.withWriterLock(() -> {
                Instant observed = clock.instant();
                var current = repository.snapshot(actor, observed).orElseThrow(ListingRegistrationStoreAdmission::denied);
                if (!"ACTIVE".equals(current.status()) || current.permissionRevision() != context.permissionRevision()
                        || current.credentialEpoch() != context.credentialEpoch()
                        || !AuthzOperationPolicy.allows(OPERATION, AuthzOperationPolicy.contextOperations(current.permissions()),
                        current.permissions())
                        || !company.equals(current.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        || !Long.valueOf(broker).equals(current.businessIdentities().get("BROKER"))) throw denied();
                var at = Timestamp.from(observed);
                // 先数所有生效门店成员，再核唯一记录的有效父级和映射；不能预先按公司或主店过滤错店。
                var stores = repository.jdbc().query("""
                        SELECT o.id,o.store_business_id,m.valid_until,
                               CASE WHEN p.org_type='COMPANY' AND p.status='ACTIVE' AND p.parent_id IS NULL
                                    THEN p.id END company_id
                        FROM auth_org_membership m JOIN auth_org_unit o ON o.id=m.org_id
                        LEFT JOIN auth_org_unit p ON p.id=o.parent_id
                        WHERE m.user_id=? AND m.status='ACTIVE' AND o.org_type='STORE' AND o.status='ACTIVE'
                          AND (m.valid_from IS NULL OR m.valid_from<=?) AND (m.valid_until IS NULL OR m.valid_until>?)
                        ORDER BY m.org_id LIMIT 2
                        """, (rs, row) -> new Store(rs.getLong("id"), rs.getObject("store_business_id", Long.class),
                        rs.getObject("company_id", Long.class), rs.getTimestamp("valid_until")), actor, at, at);
                if (stores.size() != 1) throw denied();
                var store = stores.get(0);
                if (!company.equals(store.company()) || store.business() == null || store.business() < 1) throw denied();
                var mapped = repository.jdbc().queryForObject("""
                        SELECT COUNT(*) FROM auth_org_unit WHERE org_type='STORE' AND status='ACTIVE' AND store_business_id=?
                        """, Long.class, store.business());
                if (!Long.valueOf(1).equals(mapped)) throw denied();
                var nextStore = repository.jdbc().queryForObject("""
                        SELECT MIN(m.valid_from)
                        FROM auth_org_membership m JOIN auth_org_unit o ON o.id=m.org_id
                        WHERE m.user_id=? AND m.status='ACTIVE' AND o.org_type='STORE' AND o.status='ACTIVE'
                          AND m.valid_from>?
                        """, Timestamp.class, actor, at);
                long deadline = Math.min(observed.plusSeconds(5).getEpochSecond(),
                        Math.min(epoch(store.until()), epoch(nextStore)));
                return ListingRegistrationStoreReceipt.issue(ingress, proof, actor, company, broker, store.org(),
                        store.business(), clock.instant(), deadline, keyId, key);
            });
        }
    }


    public ListingRegistrationDayStoreReceipt checkAndIssueDaily(RequestBinding original, String credentialDigest,
            AuthzResponse ingress, CallerProof proof, String keyId, PrivateKey key) {
        if (original == null || credentialDigest == null || ingress == null || proof == null) throw denied();
        Instant now = clock.instant();
        AuthzSignature.verifyCallerProof(proof, CALLER, "auth-service", AuthzRpcOperation.CHECK_LISTING_REGISTRATION_DAY_STORE,
                proof.requestId(), ListingRegistrationDayStoreReceipt.callerHash(ingress, original), proof.nonce(),
                listingAcl, listingKeys, now);
        try (var ignored = AuthzRequestScope.verifyAndOpenForwarded(ingress, CALLER, authorizationKeys, now)) {
            ListingRegistrationStoreReceipt.requireOriginal(ingress, original, credentialDigest, now);
            AuthzRequestScope.requireOperation(OPERATION);
            var context = ingress.context();
            long actor = AuthzRequestScope.actorId();
            long broker = AuthzRequestScope.requireBrokerIdentity();
            Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
            if (company == null || proof.requestId().equals(original.requestId()) || proof.nonce().equals(original.nonce())
                    || proof.issuedAtEpochSecond() < context.issuedAtEpochSecond()
                    || proof.expiresAtEpochSecond() > Math.min(original.expiresAtEpochSecond(),
                    AuthzDeadlines.effectiveDeadline(context, ingress.snapshot(), ingress.freshness()))) throw denied();
            if (!repository.consumeNonce(CALLER, proof.keyId(), AuthzCanonicalHash.bodyHash(
                    proof.nonce().getBytes(StandardCharsets.US_ASCII)), now, Instant.ofEpochSecond(proof.expiresAtEpochSecond()))) {
                throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
            }
            return repository.withWriterLock(() -> {
                Instant observed = clock.instant();
                var current = repository.snapshot(actor, observed).orElseThrow(ListingRegistrationStoreAdmission::denied);
                if (!"ACTIVE".equals(current.status()) || current.permissionRevision() != context.permissionRevision()
                        || current.credentialEpoch() != context.credentialEpoch()
                        || !AuthzOperationPolicy.allows(OPERATION, AuthzOperationPolicy.contextOperations(current.permissions()),
                        current.permissions())
                        || !company.equals(current.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        || !Long.valueOf(broker).equals(current.businessIdentities().get("BROKER"))) throw denied();
                var result = new WorkStoreDayAttribution(repository).read(actor, company,
                        Instant.ofEpochSecond(original.issuedAtEpochSecond()), observed);
                // 不从归属推定授权，也不能借当下 Auth 的不同门店范围为本次操作放行。
                Long activeStore = current.businessIdentities().get("STORE");
                if (activeStore != null && activeStore != result.current().business()) throw denied();
                return ListingRegistrationDayStoreReceipt.issue(ingress, original, proof, actor, company, broker,
                        result.day(), result.attributed(), result.current(), clock.instant(),
                        Math.min(result.until(), observed.plusSeconds(5).getEpochSecond()), keyId, key);
            });
        }
    }

    public ListingSigningDraftDayStoreReceipt checkAndIssueSigningDraft(ListingSigningDraftDayStoreReceipt.Target target,
            RequestBinding original, String credentialDigest,
            AuthzResponse ingress, CallerProof proof, String keyId, PrivateKey key) {
        if (target == null || original == null || credentialDigest == null || ingress == null || proof == null) throw denied();
        Instant now = clock.instant();
        AuthzSignature.verifyCallerProof(proof, CALLER, "auth-service", AuthzRpcOperation.CHECK_LISTING_SIGNING_DRAFT_DAY_STORE,
                proof.requestId(), ListingSigningDraftDayStoreReceipt.callerHash(target, ingress, original), proof.nonce(),
                listingAcl, listingKeys, now);
        try (var ignored = AuthzRequestScope.verifyAndOpenForwarded(ingress, CALLER, authorizationKeys, now)) {
            ListingSigningDraftDayStoreReceipt.requireOriginal(target, ingress, original, credentialDigest, now);
            AuthzRequestScope.requireOperation(ListingSigningDraftDayStoreReceipt.OPERATION);
            var context = ingress.context();
            long actor = AuthzRequestScope.actorId();
            long broker = AuthzRequestScope.requireBrokerIdentity();
            Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
            if (company == null || proof.requestId().equals(original.requestId()) || proof.nonce().equals(original.nonce())
                    || proof.issuedAtEpochSecond() < context.issuedAtEpochSecond()
                    || proof.expiresAtEpochSecond() > Math.min(original.expiresAtEpochSecond(),
                    AuthzDeadlines.effectiveDeadline(context, ingress.snapshot(), ingress.freshness()))) throw denied();
            if (!repository.consumeNonce(CALLER, proof.keyId(), AuthzCanonicalHash.bodyHash(
                    proof.nonce().getBytes(StandardCharsets.US_ASCII)), now, Instant.ofEpochSecond(proof.expiresAtEpochSecond()))) {
                throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
            }
            return repository.withWriterLock(() -> {
                Instant observed = clock.instant();
                var current = repository.snapshot(actor, observed).orElseThrow(ListingRegistrationStoreAdmission::denied);
                if (!"ACTIVE".equals(current.status()) || current.permissionRevision() != context.permissionRevision()
                        || current.credentialEpoch() != context.credentialEpoch()
                        || !current.permissions().containsAll(java.util.List.of(ListingSigningDraftDayStoreReceipt.OPERATION,
                        com.bkanent.common.rag.ListingSigningIdentityRequest.OPERATION,
                        com.bkanent.common.rag.ListingSigningIdentityRequest.CUSTOMER_OPERATION))
                        || !company.equals(current.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        || !Long.valueOf(broker).equals(current.businessIdentities().get("BROKER"))) throw denied();
                var result = new WorkStoreDayAttribution(repository).read(actor, company,
                        Instant.ofEpochSecond(original.issuedAtEpochSecond()), observed);
                // 不从归属推定授权，也不能借当下 Auth 的不同门店范围为本次操作放行。
                Long activeStore = current.businessIdentities().get("STORE");
                if (activeStore != null && activeStore != result.current().business()) throw denied();
                return ListingSigningDraftDayStoreReceipt.issue(target, ingress, original, proof, actor, company, broker,
                        result.day(), result.attributed(), result.current(), clock.instant(),
                        Math.min(result.until(), observed.plusSeconds(5).getEpochSecond()), keyId, key);
            });
        }
    }

    public ListingViewingAppointmentDayStoreReceipt checkAndIssueViewingAppointment(ListingViewingAppointmentDayStoreReceipt.Target target,
            RequestBinding original, String credentialDigest,
            AuthzResponse ingress, CallerProof proof, String keyId, PrivateKey key) {
        if (target == null || original == null || credentialDigest == null || ingress == null || proof == null) throw denied();
        Instant now = clock.instant();
        AuthzSignature.verifyCallerProof(proof, CALLER, "auth-service", AuthzRpcOperation.CHECK_LISTING_VIEWING_APPOINTMENT_DAY_STORE,
                proof.requestId(), ListingViewingAppointmentDayStoreReceipt.callerHash(target, ingress, original), proof.nonce(),
                listingAcl, listingKeys, now);
        try (var ignored = AuthzRequestScope.verifyAndOpenForwarded(ingress, CALLER, authorizationKeys, now)) {
            ListingViewingAppointmentDayStoreReceipt.requireOriginal(target, ingress, original, credentialDigest, now);
            AuthzRequestScope.requireOperation(ListingViewingAppointmentDayStoreReceipt.OPERATION);
            AuthzRequestScope.requireOperation(ListingViewingAppointmentDayStoreReceipt.CUSTOMER_OPERATION);
            var context = ingress.context();
            long actor = AuthzRequestScope.actorId();
            long broker = AuthzRequestScope.requireBrokerIdentity();
            Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
            if (company == null || proof.requestId().equals(original.requestId()) || proof.nonce().equals(original.nonce())
                    || proof.issuedAtEpochSecond() < context.issuedAtEpochSecond()
                    || proof.expiresAtEpochSecond() > Math.min(original.expiresAtEpochSecond(),
                    AuthzDeadlines.effectiveDeadline(context, ingress.snapshot(), ingress.freshness()))) throw denied();
            if (!repository.consumeNonce(CALLER, proof.keyId(), AuthzCanonicalHash.bodyHash(
                    proof.nonce().getBytes(StandardCharsets.US_ASCII)), now, Instant.ofEpochSecond(proof.expiresAtEpochSecond()))) {
                throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
            }
            return repository.withWriterLock(() -> {
                Instant observed = clock.instant();
                var current = repository.snapshot(actor, observed).orElseThrow(ListingRegistrationStoreAdmission::denied);
                if (!"ACTIVE".equals(current.status()) || current.permissionRevision() != context.permissionRevision()
                        || current.credentialEpoch() != context.credentialEpoch()
                        || !current.permissions().containsAll(java.util.List.of(ListingViewingAppointmentDayStoreReceipt.OPERATION,
                        ListingViewingAppointmentDayStoreReceipt.CUSTOMER_OPERATION))
                        || !company.equals(current.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        || !Long.valueOf(broker).equals(current.businessIdentities().get("BROKER"))) throw denied();
                var result = new WorkStoreDayAttribution(repository).read(actor, company,
                        Instant.ofEpochSecond(original.issuedAtEpochSecond()), observed);
                // 不从归属推定授权，也不能借当下 Auth 的不同门店范围为本次操作放行。
                Long activeStore = current.businessIdentities().get("STORE");
                if (!Long.valueOf(result.current().business()).equals(activeStore)
                        || !Long.valueOf(result.current().organization()).equals(current.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))) throw denied();
                return ListingViewingAppointmentDayStoreReceipt.issue(target, ingress, original, proof, actor, company, broker,
                        result.day(), result.attributed(), result.current(), clock.instant(),
                        Math.min(result.until(), observed.plusSeconds(5).getEpochSecond()), keyId, key);
            });
        }
    }

    public ListingSingleSigningSubmissionDayStoreReceipt checkAndIssueSingleSigningSubmission(ListingSingleSigningSubmissionDayStoreReceipt.Target target,
            RequestBinding original, String credentialDigest,
            AuthzResponse ingress, CallerProof proof, String keyId, PrivateKey key) {
        if (target == null || original == null || credentialDigest == null || ingress == null || proof == null) throw denied();
        Instant now = clock.instant();
        AuthzSignature.verifyCallerProof(proof, CALLER, "auth-service", AuthzRpcOperation.CHECK_LISTING_SINGLE_SIGNING_SUBMISSION_DAY_STORE,
                proof.requestId(), ListingSingleSigningSubmissionDayStoreReceipt.callerHash(target, ingress, original), proof.nonce(),
                listingAcl, listingKeys, now);
        try (var ignored = AuthzRequestScope.verifyAndOpenForwarded(ingress, CALLER, authorizationKeys, now)) {
            ListingSingleSigningSubmissionDayStoreReceipt.requireOriginal(target, ingress, original, credentialDigest, now);
            AuthzRequestScope.requireOperation(ListingSingleSigningSubmissionDayStoreReceipt.OPERATION);
            var context = ingress.context();
            long actor = AuthzRequestScope.actorId();
            long broker = AuthzRequestScope.requireBrokerIdentity();
            Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
            if (company == null || proof.requestId().equals(original.requestId()) || proof.nonce().equals(original.nonce())
                    || proof.issuedAtEpochSecond() < context.issuedAtEpochSecond()
                    || proof.expiresAtEpochSecond() > Math.min(original.expiresAtEpochSecond(),
                    AuthzDeadlines.effectiveDeadline(context, ingress.snapshot(), ingress.freshness()))) throw denied();
            if (!repository.consumeNonce(CALLER, proof.keyId(), AuthzCanonicalHash.bodyHash(
                    proof.nonce().getBytes(StandardCharsets.US_ASCII)), now, Instant.ofEpochSecond(proof.expiresAtEpochSecond()))) {
                throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
            }
            return repository.withWriterLock(() -> {
                Instant observed = clock.instant();
                var current = repository.snapshot(actor, observed).orElseThrow(ListingRegistrationStoreAdmission::denied);
                if (!"ACTIVE".equals(current.status()) || current.permissionRevision() != context.permissionRevision()
                        || current.credentialEpoch() != context.credentialEpoch()
                        || !current.permissions().containsAll(java.util.List.of(ListingSingleSigningSubmissionDayStoreReceipt.OPERATION,
                        com.bkanent.common.rag.ListingSigningIdentityRequest.OPERATION,
                        com.bkanent.common.rag.ListingSigningIdentityRequest.CUSTOMER_OPERATION))
                        || !company.equals(current.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        || !Long.valueOf(broker).equals(current.businessIdentities().get("BROKER"))) throw denied();
                var result = new WorkStoreDayAttribution(repository).read(actor, company,
                        Instant.ofEpochSecond(original.issuedAtEpochSecond()), observed);
                // 不从归属推定授权，也不能借当下 Auth 的不同门店范围为本次操作放行。
                Long activeStore = current.businessIdentities().get("STORE");
                if (activeStore != null && activeStore != result.current().business()) throw denied();
                return ListingSingleSigningSubmissionDayStoreReceipt.issue(target, ingress, original, proof, actor, company, broker,
                        result.day(), result.attributed(), result.current(), clock.instant(),
                        Math.min(result.until(), observed.plusSeconds(5).getEpochSecond()), keyId, key);
            });
        }
    }

    public ListingSingleSigningResubmissionDayStoreReceipt checkAndIssueSingleSigningResubmission(ListingSingleSigningResubmissionDayStoreReceipt.Target target,
            RequestBinding original, String credentialDigest,
            AuthzResponse ingress, CallerProof proof, String keyId, PrivateKey key) {
        if (target == null || original == null || credentialDigest == null || ingress == null || proof == null) throw denied();
        Instant now = clock.instant();
        AuthzSignature.verifyCallerProof(proof, CALLER, "auth-service", AuthzRpcOperation.CHECK_LISTING_SINGLE_SIGNING_RESUBMISSION_DAY_STORE,
                proof.requestId(), ListingSingleSigningResubmissionDayStoreReceipt.callerHash(target, ingress, original), proof.nonce(),
                listingAcl, listingKeys, now);
        try (var ignored = AuthzRequestScope.verifyAndOpenForwarded(ingress, CALLER, authorizationKeys, now)) {
            ListingSingleSigningResubmissionDayStoreReceipt.requireOriginal(target, ingress, original, credentialDigest, now);
            AuthzRequestScope.requireOperation(ListingSingleSigningResubmissionDayStoreReceipt.OPERATION);
            var context = ingress.context();
            long actor = AuthzRequestScope.actorId();
            long broker = AuthzRequestScope.requireBrokerIdentity();
            Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
            if (company == null || proof.requestId().equals(original.requestId()) || proof.nonce().equals(original.nonce())
                    || proof.issuedAtEpochSecond() < context.issuedAtEpochSecond()
                    || proof.expiresAtEpochSecond() > Math.min(original.expiresAtEpochSecond(),
                    AuthzDeadlines.effectiveDeadline(context, ingress.snapshot(), ingress.freshness()))) throw denied();
            if (!repository.consumeNonce(CALLER, proof.keyId(), AuthzCanonicalHash.bodyHash(
                    proof.nonce().getBytes(StandardCharsets.US_ASCII)), now, Instant.ofEpochSecond(proof.expiresAtEpochSecond()))) {
                throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
            }
            return repository.withWriterLock(() -> {
                Instant observed = clock.instant();
                var current = repository.snapshot(actor, observed).orElseThrow(ListingRegistrationStoreAdmission::denied);
                if (!"ACTIVE".equals(current.status()) || current.permissionRevision() != context.permissionRevision()
                        || current.credentialEpoch() != context.credentialEpoch()
                        || !current.permissions().containsAll(java.util.List.of(ListingSingleSigningResubmissionDayStoreReceipt.OPERATION,
                        com.bkanent.common.rag.ListingSigningIdentityRequest.OPERATION,
                        com.bkanent.common.rag.ListingSigningIdentityRequest.CUSTOMER_OPERATION))
                        || !company.equals(current.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        || !Long.valueOf(broker).equals(current.businessIdentities().get("BROKER"))) throw denied();
                var result = new WorkStoreDayAttribution(repository).read(actor, company,
                        Instant.ofEpochSecond(original.issuedAtEpochSecond()), observed);
                // 不从归属推定授权，也不能借当下 Auth 的不同门店范围为本次操作放行。
                Long activeStore = current.businessIdentities().get("STORE");
                if (activeStore != null && activeStore != result.current().business()) throw denied();
                return ListingSingleSigningResubmissionDayStoreReceipt.issue(target, ingress, original, proof, actor, company, broker,
                        result.day(), result.attributed(), result.current(), clock.instant(),
                        Math.min(result.until(), observed.plusSeconds(5).getEpochSecond()), keyId, key);
            });
        }
    }

    public ListingCollaborationResubmissionDayStoreReceipt checkAndIssueCollaborationResubmission(ListingCollaborationResubmissionDayStoreReceipt.Target target,
            RequestBinding original, String credentialDigest,
            AuthzResponse ingress, CallerProof proof, String keyId, PrivateKey key) {
        if (target == null || original == null || credentialDigest == null || ingress == null || proof == null) throw denied();
        Instant now = clock.instant();
        AuthzSignature.verifyCallerProof(proof, CALLER, "auth-service", AuthzRpcOperation.CHECK_LISTING_COLLABORATION_RESUBMISSION_DAY_STORE,
                proof.requestId(), ListingCollaborationResubmissionDayStoreReceipt.callerHash(target, ingress, original), proof.nonce(),
                listingAcl, listingKeys, now);
        try (var ignored = AuthzRequestScope.verifyAndOpenForwarded(ingress, CALLER, authorizationKeys, now)) {
            ListingCollaborationResubmissionDayStoreReceipt.requireOriginal(target, ingress, original, credentialDigest, now);
            AuthzRequestScope.requireOperation(ListingCollaborationResubmissionDayStoreReceipt.OPERATION);
            var context = ingress.context();
            long actor = AuthzRequestScope.actorId();
            long broker = AuthzRequestScope.requireBrokerIdentity();
            Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
            if (company == null || proof.requestId().equals(original.requestId()) || proof.nonce().equals(original.nonce())
                    || proof.issuedAtEpochSecond() < context.issuedAtEpochSecond()
                    || proof.expiresAtEpochSecond() > Math.min(original.expiresAtEpochSecond(),
                    AuthzDeadlines.effectiveDeadline(context, ingress.snapshot(), ingress.freshness()))) throw denied();
            if (!repository.consumeNonce(CALLER, proof.keyId(), AuthzCanonicalHash.bodyHash(
                    proof.nonce().getBytes(StandardCharsets.US_ASCII)), now, Instant.ofEpochSecond(proof.expiresAtEpochSecond()))) {
                throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
            }
            return repository.withWriterLock(() -> {
                Instant observed = clock.instant();
                var current = repository.snapshot(actor, observed).orElseThrow(ListingRegistrationStoreAdmission::denied);
                if (!"ACTIVE".equals(current.status()) || current.permissionRevision() != context.permissionRevision()
                        || current.credentialEpoch() != context.credentialEpoch()
                        || !current.permissions().containsAll(com.bkanent.common.authz.SigningRegistrationQualification.CORRECTION_SELLER_OPERATIONS)
                        || !company.equals(current.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        || !Long.valueOf(broker).equals(current.businessIdentities().get("BROKER"))) throw denied();
                var result = new WorkStoreDayAttribution(repository).read(actor, company,
                        Instant.ofEpochSecond(original.issuedAtEpochSecond()), observed);
                // 不从归属推定授权，也不能借当下 Auth 的不同门店范围为本次操作放行。
                Long activeStore = current.businessIdentities().get("STORE");
                if (activeStore != null && activeStore != result.current().business()) throw denied();
                return ListingCollaborationResubmissionDayStoreReceipt.issue(target, ingress, original, proof, actor, company, broker,
                        result.day(), result.attributed(), result.current(), clock.instant(),
                        Math.min(result.until(), observed.plusSeconds(5).getEpochSecond()), keyId, key);
            });
        }
    }

    public ListingCollaborationRegistrationDayStoreReceipt checkAndIssueCollaborationRegistration(ListingCollaborationRegistrationDayStoreReceipt.Target target,
            RequestBinding original, String credentialDigest,
            AuthzResponse ingress, CallerProof proof, String keyId, PrivateKey key) {
        if (target == null || original == null || credentialDigest == null || ingress == null || proof == null) throw denied();
        Instant now = clock.instant();
        AuthzSignature.verifyCallerProof(proof, CALLER, "auth-service", AuthzRpcOperation.CHECK_LISTING_COLLABORATION_REGISTRATION_DAY_STORE,
                proof.requestId(), ListingCollaborationRegistrationDayStoreReceipt.callerHash(target, ingress, original), proof.nonce(),
                listingAcl, listingKeys, now);
        try (var ignored = AuthzRequestScope.verifyAndOpenForwarded(ingress, CALLER, authorizationKeys, now)) {
            ListingCollaborationRegistrationDayStoreReceipt.requireOriginal(target, ingress, original, credentialDigest, now);
            AuthzRequestScope.requireOperation(ListingCollaborationRegistrationDayStoreReceipt.OPERATION);
            var context = ingress.context();
            long actor = AuthzRequestScope.actorId();
            long broker = AuthzRequestScope.requireBrokerIdentity();
            Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
            if (company == null || proof.requestId().equals(original.requestId()) || proof.nonce().equals(original.nonce())
                    || proof.issuedAtEpochSecond() < context.issuedAtEpochSecond()
                    || proof.expiresAtEpochSecond() > Math.min(original.expiresAtEpochSecond(),
                    AuthzDeadlines.effectiveDeadline(context, ingress.snapshot(), ingress.freshness()))) throw denied();
            if (!repository.consumeNonce(CALLER, proof.keyId(), AuthzCanonicalHash.bodyHash(
                    proof.nonce().getBytes(StandardCharsets.US_ASCII)), now, Instant.ofEpochSecond(proof.expiresAtEpochSecond()))) {
                throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
            }
            return repository.withWriterLock(() -> {
                Instant observed = clock.instant();
                var current = repository.snapshot(actor, observed).orElseThrow(ListingRegistrationStoreAdmission::denied);
                if (!"ACTIVE".equals(current.status()) || current.permissionRevision() != context.permissionRevision()
                        || current.credentialEpoch() != context.credentialEpoch()
                        || !current.permissions().containsAll(ListingCollaborationRegistrationDayStoreReceipt.REQUIRED_OPERATIONS)
                        || !company.equals(current.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        || !Long.valueOf(broker).equals(current.businessIdentities().get("BROKER"))) throw denied();
                var result = new WorkStoreDayAttribution(repository).read(actor, company,
                        Instant.ofEpochSecond(original.issuedAtEpochSecond()), observed);
                // 不从归属推定授权，也不能借当下 Auth 的不同门店范围为本次操作放行。
                Long activeStore = current.businessIdentities().get("STORE");
                if (activeStore != null && activeStore != result.current().business()) throw denied();
                WorkStoreDayAttribution.Result buyerResult=null;
                long deadline=Math.min(result.until(),observed.plusSeconds(5).getEpochSecond());
                if(target.hasBuyer()) {
                    // 买方取本次真实经办（Listing 已核双方事实），以相同的原签名登记日核独立身份和作业门店。
                    // 既非邀请时快照也非现时门店回推；调店当日的首个可信任职为业绩归属。
                    long buyerActor=target.buyerActor(), buyerBroker=target.buyerBroker();
                    if(buyerActor==actor || buyerBroker==broker
                            || !Long.valueOf(result.current().business()).equals(current.businessIdentities().get("STORE"))
                            || !Long.valueOf(result.current().organization()).equals(current.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))
                            || !repository.hasUniqueCurrentStore(actor,company,result.current().organization(),observed)) throw denied();
                    var buyer=repository.snapshot(buyerActor,observed).orElseThrow(ListingRegistrationStoreAdmission::denied);
                    if(!"ACTIVE".equals(buyer.status()) || !company.equals(buyer.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                            || !Long.valueOf(buyerBroker).equals(buyer.businessIdentities().get("BROKER"))
                            || !buyer.permissions().containsAll(com.bkanent.common.authz.SigningRegistrationQualification.BUYER_OPERATIONS)) throw denied();
                    buyerResult=new WorkStoreDayAttribution(repository).read(buyerActor,company,
                            Instant.ofEpochSecond(original.issuedAtEpochSecond()),observed);
                    if(!result.day().equals(buyerResult.day())
                            || !Long.valueOf(buyerResult.current().business()).equals(buyer.businessIdentities().get("STORE"))
                            || !Long.valueOf(buyerResult.current().organization()).equals(buyer.businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY))
                            || !repository.hasUniqueCurrentStore(buyerActor,company,buyerResult.current().organization(),observed)) throw denied();
                    deadline=Math.min(deadline,buyerResult.until());
                    if(buyer.grantDeadline()!=null)deadline=Math.min(deadline,buyer.grantDeadline().getEpochSecond());
                }
                return ListingCollaborationRegistrationDayStoreReceipt.issue(target, ingress, original, proof, actor, company, broker,
                        result.day(), result.attributed(), result.current(),buyerResult==null?null:buyerResult.attributed(),
                        buyerResult==null?null:buyerResult.current(),clock.instant(),deadline,keyId,key);
            });
        }
    }

    public ListingTransferFirstDayStoreReceipt checkAndIssueTransferFirst(ListingTransferFirstDayStoreReceipt.Target target,
            RequestBinding original, String credentialDigest,
            AuthzResponse ingress, CallerProof proof, String keyId, PrivateKey key) {
        if (target == null || original == null || credentialDigest == null || ingress == null || proof == null) throw denied();
        Instant now = clock.instant();
        AuthzSignature.verifyCallerProof(proof, CALLER, "auth-service", AuthzRpcOperation.CHECK_LISTING_TRANSFER_FIRST_DAY_STORE,
                proof.requestId(), ListingTransferFirstDayStoreReceipt.callerHash(target, ingress, original), proof.nonce(),
                listingAcl, listingKeys, now);
        try (var ignored = AuthzRequestScope.verifyAndOpenForwarded(ingress, CALLER, authorizationKeys, now)) {
            ListingTransferFirstDayStoreReceipt.requireOriginal(target, ingress, original, credentialDigest, now);
            AuthzRequestScope.requireOperation(ListingTransferFirstDayStoreReceipt.OPERATION);
            var context = ingress.context();
            long actor = AuthzRequestScope.actorId();
            long broker = AuthzRequestScope.requireBrokerIdentity();
            Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
            if (company == null || proof.requestId().equals(original.requestId()) || proof.nonce().equals(original.nonce())
                    || proof.issuedAtEpochSecond() < context.issuedAtEpochSecond()
                    || proof.expiresAtEpochSecond() > Math.min(original.expiresAtEpochSecond(),
                    AuthzDeadlines.effectiveDeadline(context, ingress.snapshot(), ingress.freshness()))) throw denied();
            if (!repository.consumeNonce(CALLER, proof.keyId(), AuthzCanonicalHash.bodyHash(
                    proof.nonce().getBytes(StandardCharsets.US_ASCII)), now, Instant.ofEpochSecond(proof.expiresAtEpochSecond()))) {
                throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
            }
            return repository.withWriterLock(() -> {
                Instant observed = clock.instant();
                var current = repository.snapshot(actor, observed).orElseThrow(ListingRegistrationStoreAdmission::denied);
                if (!"ACTIVE".equals(current.status()) || current.permissionRevision() != context.permissionRevision()
                        || current.credentialEpoch() != context.credentialEpoch()
                        || !current.permissions().contains(ListingTransferFirstDayStoreReceipt.OPERATION)
                        || !company.equals(current.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        || !Long.valueOf(broker).equals(current.businessIdentities().get("BROKER"))) throw denied();
                var result = new WorkStoreDayAttribution(repository).read(actor, company,
                        Instant.ofEpochSecond(original.issuedAtEpochSecond()), observed);
                // 不从归属推定授权，也不能借当下 Auth 的不同门店范围为本次操作放行。
                Long activeStore = current.businessIdentities().get("STORE");
                if (activeStore != null && activeStore != result.current().business()) throw denied();
                return ListingTransferFirstDayStoreReceipt.issue(target, ingress, original, proof, actor, company, broker,
                        result.day(), result.attributed(), result.current(), clock.instant(),
                        Math.min(result.until(), observed.plusSeconds(5).getEpochSecond()), keyId, key);
            });
        }
    }

    public ListingTransferCorrectionDayStoreReceipt checkAndIssueTransferCorrection(ListingTransferCorrectionDayStoreReceipt.Target target,
            RequestBinding original, String credentialDigest,
            AuthzResponse ingress, CallerProof proof, String keyId, PrivateKey key) {
        if (target == null || original == null || credentialDigest == null || ingress == null || proof == null) throw denied();
        Instant now = clock.instant();
        AuthzSignature.verifyCallerProof(proof, CALLER, "auth-service", AuthzRpcOperation.CHECK_LISTING_TRANSFER_CORRECTION_DAY_STORE,
                proof.requestId(), ListingTransferCorrectionDayStoreReceipt.callerHash(target, ingress, original), proof.nonce(),
                listingAcl, listingKeys, now);
        try (var ignored = AuthzRequestScope.verifyAndOpenForwarded(ingress, CALLER, authorizationKeys, now)) {
            ListingTransferCorrectionDayStoreReceipt.requireOriginal(target, ingress, original, credentialDigest, now);
            AuthzRequestScope.requireOperation(ListingTransferCorrectionDayStoreReceipt.OPERATION);
            var context = ingress.context();
            long actor = AuthzRequestScope.actorId();
            long broker = AuthzRequestScope.requireBrokerIdentity();
            Long company = AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY);
            if (company == null || proof.requestId().equals(original.requestId()) || proof.nonce().equals(original.nonce())
                    || proof.issuedAtEpochSecond() < context.issuedAtEpochSecond()
                    || proof.expiresAtEpochSecond() > Math.min(original.expiresAtEpochSecond(),
                    AuthzDeadlines.effectiveDeadline(context, ingress.snapshot(), ingress.freshness()))) throw denied();
            if (!repository.consumeNonce(CALLER, proof.keyId(), AuthzCanonicalHash.bodyHash(
                    proof.nonce().getBytes(StandardCharsets.US_ASCII)), now, Instant.ofEpochSecond(proof.expiresAtEpochSecond()))) {
                throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
            }
            return repository.withWriterLock(() -> {
                Instant observed = clock.instant();
                var current = repository.snapshot(actor, observed).orElseThrow(ListingRegistrationStoreAdmission::denied);
                if (!"ACTIVE".equals(current.status()) || current.permissionRevision() != context.permissionRevision()
                        || current.credentialEpoch() != context.credentialEpoch()
                        || !current.permissions().contains(ListingTransferCorrectionDayStoreReceipt.OPERATION)
                        || !company.equals(current.businessIdentities().get(AuthzContract.COMPANY_IDENTITY))
                        || !Long.valueOf(broker).equals(current.businessIdentities().get("BROKER"))) throw denied();
                var result = new WorkStoreDayAttribution(repository).read(actor, company,
                        Instant.ofEpochSecond(original.issuedAtEpochSecond()), observed);
                // 不从归属推定授权，也不能借当下 Auth 的不同门店范围为本次操作放行。
                Long activeStore = current.businessIdentities().get("STORE");
                if (activeStore != null && activeStore != result.current().business()) throw denied();
                return ListingTransferCorrectionDayStoreReceipt.issue(target, ingress, original, proof, actor, company, broker,
                        result.day(), result.attributed(), result.current(), clock.instant(),
                        Math.min(result.until(), observed.plusSeconds(5).getEpochSecond()), keyId, key);
            });
        }
    }

    private record Store(long org, Long business, Long company, Timestamp until) { }
    private static long epoch(Timestamp at) { return at == null ? Long.MAX_VALUE : at.toInstant().getEpochSecond(); }
    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
}
