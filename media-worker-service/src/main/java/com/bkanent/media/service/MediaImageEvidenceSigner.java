package com.bkanent.media.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.MediaImageEvidence;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.media.model.MediaTaskContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.security.PrivateKey;
import java.util.List;

/** Signs generation provenance only, using a dedicated deployment-provided key. */
@Component
public class MediaImageEvidenceSigner {
    private final String keyId;
    private final PrivateKey privateKey;

    public MediaImageEvidenceSigner(@Value("${media.image-evidence.key-id:}") String keyId,
                                    @Value("${media.image-evidence.private-key-file:}") String privateKeyFile) {
        this.keyId = keyId;
        if (keyId.isBlank() && privateKeyFile.isBlank()) {
            privateKey = null;
            return;
        }
        if (!keyId.matches("[A-Za-z0-9_-]{1,64}") || privateKeyFile.isBlank()) {
            throw new IllegalStateException("Invalid media image evidence signing configuration");
        }
        privateKey = ServiceIdentityCrypto.loadPrivateKey(Path.of(privateKeyFile));
    }

    public void requireEnabled() {
        if (privateKey == null) throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    public List<MediaImageEvidence> signSuccessfulImages(MediaTaskContext task) {
        requireEnabled();
        if (!task.isBoundBatch()) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        var permit = task.getPermit();
        return task.getSuccessfulImages().stream()
                .map(fact -> new MediaImageEvidence(permit.taskId(), permit.ownerActorId(), task.getRequest().listingId(),
                        task.getAdmittedAtMillis(), fact, keyId, null).sign(privateKey))
                .toList();
    }
}
