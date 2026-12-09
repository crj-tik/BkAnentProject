package com.bkanent.marketing.draft;

import com.bkanent.common.rpc.AuthPermissionRpcService;
import com.bkanent.common.rpc.AuthorizedNotificationPermit;
import com.bkanent.common.rpc.AuthorizedNotificationPermitSignature;
import com.bkanent.common.rpc.NotificationRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.security.PrivateKey;
import java.time.Instant;

import static com.bkanent.common.rpc.AuthorizedNotificationPermit.*;

@Component
@ConditionalOnProperty(name = "marketing.derivative-withdrawal.notice-dispatch-enabled", havingValue = "true")
class DerivativeWithdrawalNoticeSender {
    @DubboReference(check = false, timeout = 3000, retries = 0)
    private AuthPermissionRpcService permissions;
    @DubboReference(check = false, timeout = 3000, retries = 0)
    private NotificationRpcService notifications;
    private final String keyId;
    private final PrivateKey key;

    DerivativeWithdrawalNoticeSender(
            @Value("${marketing.derivative-withdrawal.notice-key-id:marketing-content-service-current}") String keyId,
            @Value("${marketing.derivative-withdrawal.notice-private-key-file:}") String keyFile) {
        if (!keyId.matches("[A-Za-z0-9._-]{1,96}") || keyFile.isBlank()) {
            throw new IllegalArgumentException("Derivative notice signing key is not configured");
        }
        this.keyId = keyId;
        key = ServiceIdentityCrypto.loadPrivateKey(Path.of(keyFile));
    }

    boolean eligible(long recipient) {
        return permissions.hasPermission(recipient, DERIVATIVE_WITHDRAWAL_RECIPIENT_PERMISSION);
    }

    Long send(DerivativeWithdrawalNoticeDispatch.Attempt attempt, Instant now) {
        var permit = permit(attempt.publication(), attempt.candidate().recipient(), keyId, key, now);
        return notifications.sendAuthorizedDerivativeWithdrawal(permit);
    }

    static AuthorizedNotificationPermit permit(String publication, long recipient, String keyId, PrivateKey key, Instant now) {
        String text = derivativeWithdrawalContent(publication);
        long issued = now.getEpochSecond();
        return AuthorizedNotificationPermitSignature.sign(new AuthorizedNotificationPermit("marketing-content-service", keyId,
                DERIVATIVE_WITHDRAWAL_OPERATION, recipient, DERIVATIVE_WITHDRAWAL_SCENE, DERIVATIVE_WITHDRAWAL_TITLE, text,
                DERIVATIVE_WITHDRAWAL_IDEMPOTENCY_PREFIX + publication + ":" + recipient, issued, issued + 30,
                AuthorizedNotificationPermitSignature.payloadHash(DERIVATIVE_WITHDRAWAL_SCENE, DERIVATIVE_WITHDRAWAL_TITLE, text), null), key);
    }
}
