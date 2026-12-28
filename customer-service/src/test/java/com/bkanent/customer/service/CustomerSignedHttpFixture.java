package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import org.springframework.http.MediaType;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

public final class CustomerSignedHttpFixture {
    private static final String SERVICE = "customer-service";
    private CustomerSignedHttpFixture() {}

    static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder signed(
            KeyPair keys, String method, String url, String body, long actor, long broker, String grant) {
        return signed(keys, method, url, body, actor, broker, List.of(grant));
    }

    static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder signed(
            KeyPair keys, String method, String url, String body, long actor, long broker, List<String> grants) {
        return signed(keys,method,url,body,actor,Map.of("BROKER",broker),grants);
    }

    public static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder signed(
            KeyPair keys,String method,String url,String body,long actor,Map<String,Long> identities,List<String> grants) {
        var uri = java.net.URI.create(url);
        String path = uri.getPath();
        String token = "customer-signed-fixture";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        byte[] noise = new byte[32];
        new java.security.SecureRandom().nextBytes(noise);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(noise);
        long now = Instant.now().getEpochSecond();
        String bodyHash = AuthzCanonicalHash.bodyHash(bytes);
        var binding = new RequestBinding("gateway", SERVICE, method, path, path, AuthzWireCodec.parseQuery(uri.getRawQuery()), UUID.randomUUID().toString(),
                null, null, bodyHash, bodyHash, nonce, now, now + 60);
        String u = Long.toString(actor);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(u, 1, 1, false,
                grants, null, identities, AuthzContract.ALGORITHM, "f", null), keys.getPrivate());
        String digest = AuthzCanonicalHash.snapshotHash(snapshot);
        var auth = AuthzSignature.sign(new AuthorizationContext(u, 1, 0, digest, AuthzOperationPolicy.contextOperations(grants),
                SERVICE, binding.requestId(), null, null, bodyHash, AuthzCanonicalHash.resolveRequestHash(token, binding), nonce,
                now, now + 60, now + 300, identities, AuthzContract.ALGORITHM, "f", null), keys.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(u, 1, 0, AuthorizationStatus.ACTIVE, digest, now, now + 30, nonce,
                AuthzContract.ALGORITHM, "f", null), keys.getPrivate());
        var builder = request(org.springframework.http.HttpMethod.valueOf(method),uri);
        if (bytes.length!=0) builder.contentType(MediaType.APPLICATION_JSON).content(bytes);
        return builder.header("Authorization", "Bearer " + token)
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER, AuthzWireCodec.encodeBinding(binding))
                .header(AuthzTransportHeaders.RESPONSE_HEADER, AuthzWireCodec.encodeResponse(new AuthzResponse(snapshot, auth, freshness)));
    }
}
