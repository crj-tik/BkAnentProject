package com.bkanent.listing.source;

import com.bkanent.common.a2a.JdbcA2aTaskAuthorizationStore;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzRpcOperation;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.CallerProof;
import com.bkanent.common.authz.ListingHandoffTransferReceipt;
import com.bkanent.common.authz.ListingHandoffTransferRequest;
import com.bkanent.common.authz.ListingHandoffTransferRpc;
import com.bkanent.common.authz.MarketingHandoffOperations;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Clock;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** 专用签发器，未注册为 Spring Bean、网关或 RPC 入口。 */
public final class ListingHandoffTransferIssuer implements ListingHandoffTransferRpc {
    private final ListingHandoffCompletedFacts facts;
    private final JdbcA2aTaskAuthorizationStore nonces;
    private final TransactionTemplate nonceWrites;
    private final Map<String, PublicKey> authKeys;
    private final Map<String, PublicKey> marketingKeys;
    private final Set<AuthzRpcOperation> acl;
    private final String keyId;
    private final PrivateKey receiptKey;
    private final Clock clock;

    public ListingHandoffTransferIssuer(JdbcTemplate factReader, JdbcTemplate nonceWriter, Map<String, PublicKey> authKeys,
            Map<String, PublicKey> marketingKeys, Set<AuthzRpcOperation> acl, String keyId, PrivateKey receiptKey,
            PublicKey receiptPublicKey, Clock clock) {
        this.facts = new ListingHandoffCompletedFacts(factReader);
        this.nonces = new JdbcA2aTaskAuthorizationStore(nonceWriter);
        this.nonceWrites = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(nonceWriter.getDataSource())));
        this.nonceWrites.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.authKeys = Map.copyOf(authKeys);
        this.marketingKeys = Map.copyOf(marketingKeys);
        this.acl = Set.copyOf(acl);
        this.keyId = Objects.requireNonNull(keyId);
        this.receiptKey = Objects.requireNonNull(receiptKey);
        this.clock = Objects.requireNonNull(clock);
        var check = "listing-handoff-transfer-key-check".getBytes(StandardCharsets.US_ASCII);
        var crypto = ServiceIdentityCrypto.sign("bkanent:listing:keycheck:v1",
                AuthzContract.ALGORITHM, check, receiptKey);
        if (this.authKeys.isEmpty() || this.marketingKeys.isEmpty()
                || this.authKeys.values().stream().anyMatch(this.marketingKeys::containsValue)
                || this.authKeys.containsValue(receiptPublicKey) || this.marketingKeys.containsValue(receiptPublicKey)
                || !ServiceIdentityCrypto.verify("bkanent:listing:keycheck:v1",
                        AuthzContract.ALGORITHM, check, crypto, receiptPublicKey)) throw denied();
    }

    @Override
    public ListingHandoffTransferReceipt check(ListingHandoffTransferRequest request, RequestBinding original,
            String credentialDigest, AuthzResponse ingress, CallerProof proof) {
        if (request == null || ingress == null || proof == null) throw denied();
        var now = clock.instant();
        var subject = request.subject();
        var context = ingress.context();
        AuthzSignature.verifyCallerProof(proof, ListingHandoffTransferRequest.MARKETING, ListingHandoffTransferRequest.LISTING,
                AuthzRpcOperation.CHECK_MARKETING_HANDOFF_TRANSFER, subject.requestNonce().toString(),
                request.callerHash(ingress), proof.nonce(), acl, marketingKeys, now);
        try (var ignored = AuthzRequestScope.verifyAndOpenForwarded(ingress, ListingHandoffTransferRequest.MARKETING, authKeys, now)) {
            requireScope(request, original, credentialDigest, ingress, now);
            if (proof.requestId().equals(original.requestId()) || proof.nonce().equals(original.nonce())
                    || proof.issuedAtEpochSecond() < context.issuedAtEpochSecond()
                    || proof.expiresAtEpochSecond() != request.expiresAt()
                    || proof.expiresAtEpochSecond() - proof.issuedAtEpochSecond() > 5) throw denied();
            // 消耗服务端签名的事项随机号，不用调用者可每次换的外层 nonce；分域后复用持久防重表。
            String hex = AuthzCanonicalHash.bodyHash(("listing-handoff-transfer:" + subject.requestNonce())
                    .getBytes(StandardCharsets.US_ASCII));
            String replayKey = Base64.getUrlEncoder().withoutPadding().encodeToString(HexFormat.of().parseHex(hex));
            if (!Boolean.TRUE.equals(nonceWrites.execute(status ->
                    nonces.consumeNonce(replayKey, request.expiresAt(), now.getEpochSecond())))) {
                throw new AuthzException(AuthzErrorCode.REPLAY_DETECTED);
            }
            if (!facts.matches(subject)) throw new AuthzException(AuthzErrorCode.CONTEXT_CONFLICT);
            var checkedAt = clock.instant();
            requireScope(request, original, credentialDigest, ingress, checkedAt);
            return ListingHandoffTransferReceipt.issue(subject, keyId, receiptKey, checkedAt, request.expiresAt());
        } catch (DataAccessException | TransactionException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }

    private static void requireScope(ListingHandoffTransferRequest request, RequestBinding original, String credentialDigest,
            AuthzResponse ingress, java.time.Instant now) {
        request.requireOriginal(original, credentialDigest, ingress, now);
        AuthzRequestScope.requireOperation(MarketingHandoffOperations.ASSIGN);
        var subject = request.subject();
        if (!Long.valueOf(subject.company()).equals(AuthzRequestScope.businessIdentity(AuthzContract.COMPANY_IDENTITY))
                || !Long.valueOf(subject.department()).equals(AuthzRequestScope.businessIdentity(AuthzContract.DEPARTMENT_IDENTITY))
                || AuthzRequestScope.actorId() == subject.receiver()) throw denied();
    }

    private static AuthzException denied() { return new AuthzException(AuthzErrorCode.PERMISSION_DENIED); }
}
