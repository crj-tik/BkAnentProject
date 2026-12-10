package com.bkanent.listing.authorization;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;

@Component
public class ListingSigningBrokerPairClient {
    @DubboReference(check = false, version = "1.0", group = "authorization", retries = 0, timeout = 2000,
                    parameters = {"serialization=fastjson2ctor"})
    private AuthAuthorizationRpcService signingBrokerPairAuthRpc;
    private final ListingAuthorizationProperties ingress;
    private final String keyId;
    private final PrivateKey key;
    private final SecureRandom random = new SecureRandom();

    public ListingSigningBrokerPairClient(ListingAuthorizationProperties ingress,
            @Value("${listing.signing-collaboration.auth-key-id:listing-signing-collaboration}") String keyId,
            @Value("${listing.signing-collaboration.auth-private-key-file:}") String keyFile) {
        this.ingress = ingress;
        this.keyId = keyId;
        this.key = keyFile.isBlank() ? null : ServiceIdentityCrypto.loadPrivateKey(Path.of(keyFile));
    }

    public SigningBrokerPair.Receipt check(SigningBrokerPair.Request request) {
        if (signingBrokerPairAuthRpc == null || key == null || !ingress.isEnabled()) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        var actor = AuthzRequestScope.requireCurrent();
        var context = actor.context();
        long now = Instant.now().getEpochSecond();
        long expiry = Math.min(now + 10, AuthzDeadlines.effectiveDeadline(context, actor.snapshot(), actor.freshness()));
        if (expiry <= now) throw new AuthzException(AuthzErrorCode.EXPIRED);
        var nonce = new byte[32];
        random.nextBytes(nonce);
        var proof = AuthzSignature.sign(new CallerProof(SigningBrokerPair.LISTING, SigningBrokerPair.AUTH,
                AuthzRpcOperation.CHECK_SIGNING_BROKER_PAIR, context.requestId(), SigningBrokerPair.hash(request, actor),
                Base64.getUrlEncoder().withoutPadding().encodeToString(nonce), now, expiry,
                AuthzContract.ALGORITHM, keyId, null), key);
        try {
            // 只接受 Auth 针对本次完整请求与随机数签名的短期证明。
            return SigningBrokerPair.verify(signingBrokerPairAuthRpc.checkSigningBrokerPair(request, actor, proof), proof,
                    ingress.decodedAuthorityPublicKeys(), Instant.now());
        } catch (AuthzException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
    }
}
