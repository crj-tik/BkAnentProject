package com.bkanent.notification.rpc;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.rpc.AuthPermissionRpcService;
import com.bkanent.common.rpc.AuthorizedNotificationPermit;
import com.bkanent.common.rpc.NotificationRpcService;
import com.bkanent.notification.security.AuthorizedNotificationPermitVerifier;
import com.bkanent.notification.service.NotificationManagementService;
import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.config.annotation.DubboService;

import java.time.Instant;

/**
 * 通知消息 RPC 实现。
 */
@DubboService
public class NotificationRpcServiceImpl implements NotificationRpcService {

    private final AuthorizedNotificationPermitVerifier permitVerifier;
    private final NotificationManagementService notificationManagementService;

    @DubboReference(check = false, init = false, timeout = 3000, retries = 0)
    private AuthPermissionRpcService authPermissionRpcService;

    public NotificationRpcServiceImpl(AuthorizedNotificationPermitVerifier permitVerifier,
                                      NotificationManagementService notificationManagementService) {
        this.permitVerifier = permitVerifier;
        this.notificationManagementService = notificationManagementService;
    }

    @Override
    public void sendAuthorizedReminder(AuthorizedNotificationPermit permit) {
        try {
            permitVerifier.verify(permit, Instant.now());
        } catch (IllegalArgumentException invalid) {
            throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        }
        if (permit.matchesMarketingRightsLossScope() || permit.matchesMarketingImageUpdateScope()
                || permit.matchesMarketingLibraryShareWithdrawalScope()) {
            requireActiveInbox(permit.recipientUserId());
        }
        notificationManagementService.sendAuthorizedReminder(permit);
    }

    private void requireActiveInbox(long recipientUserId) {
        if (authPermissionRpcService == null) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        boolean allowed;
        try {
            // Auth checks account status for this baseline inbox operation; Marketing owns business recipient scope.
            allowed = authPermissionRpcService.hasPermission(recipientUserId, "notification.message.read.own");
        } catch (RuntimeException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        if (!allowed) {
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        }
    }

    @Override
    public void sendStationMessage(Long userId, String title, String content) {
        throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
    }

    @Override
    public void sendEmailMessage(String receiverAddress, String title, String content) {
        throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
    }

    @Override
    public void sendRobotMessage(String channel, String webhookUrl, String title, String content) {
        throw new AuthzException(AuthzErrorCode.AUTHENTICATION_REQUIRED);
    }
}
