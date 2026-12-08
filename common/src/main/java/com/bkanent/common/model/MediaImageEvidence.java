package com.bkanent.common.model;

import com.bkanent.common.security.ServiceIdentityCrypto;

import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.UUID;

/** Signed Media→Marketing provenance, not a permission to review, select or publish. */
public record MediaImageEvidence(String batchId, String actorId, long listingId, long admittedAtMillis,
                                 MediaImageFact image, String keyId, String signature) {
    private static final String DOMAIN = "media-to-marketing-image-evidence-v1";

    public MediaImageEvidence sign(PrivateKey key) {
        var encoded = ServiceIdentityCrypto.encodeSignature(ServiceIdentityCrypto.sign(DOMAIN,
                ServiceIdentityCrypto.ED25519, payload(), key));
        return new MediaImageEvidence(batchId, actorId, listingId, admittedAtMillis, image, keyId, encoded);
    }

    public boolean verify(PublicKey key) {
        try {
            return ServiceIdentityCrypto.verify(DOMAIN, ServiceIdentityCrypto.ED25519, payload(),
                    ServiceIdentityCrypto.decodeSignature(signature), key);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private byte[] payload() {
        if (!uuid(batchId) || actorId == null || !actorId.matches("[1-9][0-9]{0,18}") || listingId <= 0
                || admittedAtMillis <= 0 || image == null || !uuid(image.itemId()) || !uuid(image.imageUuid())
                || image.version() != 1 || image.sha256() == null || !image.sha256().matches("[a-f0-9]{64}")
                || keyId == null || !keyId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("Invalid image generation evidence");
        }
        return String.join("\n", batchId, actorId, Long.toString(listingId), Long.toString(admittedAtMillis),
                image.itemId(), image.imageUuid(), Long.toString(image.version()), image.sha256(), keyId)
                .getBytes(StandardCharsets.US_ASCII);
    }

    private static boolean uuid(String value) {
        return value != null && value.length() == 36 && UUID.fromString(value).toString().equals(value);
    }
}
