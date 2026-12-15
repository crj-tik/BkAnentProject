package com.bkanent.marketing.campaign;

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

import static com.bkanent.marketing.campaign.PublicationRightsDispositionLedger.Loss;

/** Only the exact loss episode can produce a stable in-app reminder key. */
@Component
@ConditionalOnProperty(prefix = "marketing.publication-loss", name = "notices-enabled", havingValue = "true")
class PublicationLossNoticeSender {
    private static final String CALLER = "marketing-content-service";
    private static final String TITLE = "营销图片发布授权已失效";
    private final String keyId;
    private final PrivateKey key;

    @DubboReference(check = false, timeout = 3000, retries = 0)
    private NotificationRpcService notifications;
    @DubboReference(check = false, timeout = 3000, retries = 0)
    private AuthPermissionRpcService permissions;

    PublicationLossNoticeSender(@Value("${marketing.publication-loss.notice-key-id:marketing-content-service-current}") String keyId,
                                @Value("${marketing.publication-loss.notice-private-key-file:}") String keyFile) {
        if (!keyId.matches("[A-Za-z0-9._-]{1,96}") || keyFile.isBlank()) {
            throw new IllegalArgumentException("Publication loss notice signing key is not configured");
        }
        this.keyId = keyId;
        this.key = ServiceIdentityCrypto.loadPrivateKey(Path.of(keyFile));
    }

    boolean eligible(long recipient, long department, String operation) {
        return recipient > 0 && department > 0 && permissions.mayReceiveMarketingRightsLoss(recipient, department, operation);
    }

    void send(Loss loss, long recipient, Instant now) {
        notifications.sendAuthorizedReminder(permit(loss, recipient, now));
    }

    Long sendForReceipt(Loss loss, long recipient, Instant now) {
        return notifications.sendAuthorizedPublicationLossReceipt(permit(loss, recipient, now));
    }

    private AuthorizedNotificationPermit permit(Loss loss, long recipient, Instant now) {
        var use = loss.use();
        // Sender and recipient are never inferred from the draft owner or channel account.
        String message = "许可 " + loss.lossRightId() + "；方案 " + use.planId() + " v" + use.planVersion()
                + "；稿件 " + use.contentId() + " r" + use.contentRevision()
                + "；图片 " + use.imageUuid() + " v" + use.imageVersion()
                + "；目标 " + use.platform() + "/" + use.accountId() + "；处理期限 " + loss.deadline()
                + "；处置记录 " + loss.lossId() + "。"
                + (PublicationRightsDispositionLedger.ON_SITE.equals(use.platform()) ? "请核对站内展示。" : "外部渠道须人工处理并核实；系统不会代为下架。");
        String scene = AuthorizedNotificationPermit.MARKETING_RIGHTS_LOSS_SCENE;
        var permit = new AuthorizedNotificationPermit(CALLER, keyId, AuthorizedNotificationPermit.MARKETING_RIGHTS_LOSS_OPERATION,
                recipient, scene, TITLE, message, "marketing-rights-loss:" + loss.lossId() + ":" + recipient,
                now.getEpochSecond(), now.plusSeconds(30).getEpochSecond(),
                AuthorizedNotificationPermitSignature.payloadHash(scene, TITLE, message), null);
        return AuthorizedNotificationPermitSignature.sign(permit, key);
    }
}
