package com.bkanent.marketing.campaign;

import com.bkanent.common.rpc.AuthPermissionRpcService;
import com.bkanent.common.rpc.AuthorizedNotificationPermit;
import com.bkanent.common.rpc.AuthorizedNotificationPermitSignature;
import com.bkanent.common.rpc.NotificationRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.security.PrivateKey;
import java.time.Instant;

@Component
@ConditionalOnExpression("${marketing.publication-image-update.notices-enabled:false} or "
        + "${marketing.publication-image-update.share-withdrawal-notices-enabled:false}")
class PublicationImageNoticeSender implements PublicationImageNoticeWorker.Sender {
    private static final String TITLE = "已发布营销内容所用图片有新版";
    private final String keyId;
    private final PrivateKey key;

    @DubboReference(check = false, timeout = 3000, retries = 0)
    private NotificationRpcService notifications;
    @DubboReference(check = false, timeout = 3000, retries = 0)
    private AuthPermissionRpcService permissions;

    PublicationImageNoticeSender(@Value("${marketing.publication-image-update.notice-key-id:marketing-content-service-current}") String keyId,
                                 @Value("${marketing.publication-image-update.notice-private-key-file:}") String keyFile) {
        if (!keyId.matches("[A-Za-z0-9._-]{1,96}") || keyFile.isBlank()) {
            throw new IllegalArgumentException("Publication image update notice signing key is not configured");
        }
        this.keyId = keyId;
        this.key = ServiceIdentityCrypto.loadPrivateKey(Path.of(keyFile));
    }

    @Override
    public boolean eligible(PublicationImageNoticeScan.Notice notice) {
        // Reuse only the live actor + department + operation eligibility query, not the loss permit or scene.
        return permissions.mayReceiveMarketingRightsLoss(notice.recipient(), notice.department(), CampaignAuthorizationService.PLAN_CONFIRM);
    }

    @Override
    public void send(PublicationImageNoticeScan.Notice notice, Instant now) {
        boolean withdrawn = notice.withdrawalId() != null;
        var scene = withdrawn ? AuthorizedNotificationPermit.MARKETING_LIBRARY_SHARE_WITHDRAWAL_SCENE
                : AuthorizedNotificationPermit.MARKETING_IMAGE_UPDATE_SCENE;
        var operation = withdrawn ? AuthorizedNotificationPermit.MARKETING_LIBRARY_SHARE_WITHDRAWAL_OPERATION
                : AuthorizedNotificationPermit.MARKETING_IMAGE_UPDATE_OPERATION;
        var keyPrefix = withdrawn ? AuthorizedNotificationPermit.MARKETING_LIBRARY_SHARE_WITHDRAWAL_IDEMPOTENCY_PREFIX
                : AuthorizedNotificationPermit.MARKETING_IMAGE_UPDATE_IDEMPOTENCY_PREFIX;
        String title = withdrawn ? "已发布营销内容所用图片撤回图库共享" : TITLE;
        String message = "稿件 " + notice.contentId() + " r" + notice.revision() + "；目标 " + notice.platform() + "/"
                + notice.account() + "；图片 " + notice.imageUuid();
        message += withdrawn ? " v" + notice.oldVersion() + " 的图库共享已撤回。原帖的发布用权按该目标的许可另行核验。"
                : " 从 v" + notice.oldVersion() + " 更新至 v" + notice.currentVersion() + "。原帖和发布回执未修改，本提醒不触发重发。";
        var permit = new AuthorizedNotificationPermit("marketing-content-service", keyId,
                operation, notice.recipient(), scene, title, message, keyPrefix + notice.id() + ":" + notice.recipient(),
                now.getEpochSecond(), now.plusSeconds(30).getEpochSecond(),
                AuthorizedNotificationPermitSignature.payloadHash(scene, title, message), null);
        notifications.sendAuthorizedReminder(AuthorizedNotificationPermitSignature.sign(permit, key));
    }
}
