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
        verifyPermit(permit);
        if (permit.matchesDerivativeWithdrawalScope() || permit.matchesListingAppointmentCancellationScope()||permit.matchesSigningWaitlistScope()
                || permit.matchesTradeCaseVoidScope()) {
            throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        }
        if (permit.matchesMarketingRightsLossScope() || permit.matchesMarketingImageUpdateScope()
                || permit.matchesMarketingLibraryShareWithdrawalScope()) {
            requireActiveInbox(permit.recipientUserId());
        }
        notificationManagementService.sendAuthorizedReminder(permit);
    }

    @Override
    public Long sendAuthorizedPublicationLossReceipt(AuthorizedNotificationPermit permit) {
        verifyPermit(permit);
        if (!permit.matchesMarketingRightsLossScope()
                || !permit.idempotencyKey().matches("marketing-rights-loss:[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}:"
                        + permit.recipientUserId())) {
            throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        }
        requireActiveInbox(permit.recipientUserId());
        return notificationManagementService.sendAuthorizedReminder(permit);
    }

    @Override
    public Long sendAuthorizedDerivativeWithdrawal(AuthorizedNotificationPermit permit) {
        verifyPermit(permit);
        if (!permit.matchesDerivativeWithdrawalScope()) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        requirePermission(permit.recipientUserId(), AuthorizedNotificationPermit.DERIVATIVE_WITHDRAWAL_RECIPIENT_PERMISSION);
        requireActiveInbox(permit.recipientUserId());
        return notificationManagementService.sendAuthorizedReminder(permit);
    }

    @Override
    public Long sendAuthorizedListingAppointmentCancellation(AuthorizedNotificationPermit permit) {
        verifyPermit(permit);
        if (!permit.matchesListingAppointmentCancellationScope()) throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        // 首发和重放都核当前收件箱权限；只写站内，不走邮件、机器人或通用发送接口。
        requireActiveInbox(permit.recipientUserId());
        return notificationManagementService.sendAuthorizedReminder(permit);
    }

    @Override
    public Long sendAuthorizedListingSigningWaitlist(AuthorizedNotificationPermit permit){
        verifyPermit(permit);
        if(!permit.matchesSigningWaitlistScope())throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        requireActiveInbox(permit.recipientUserId());
        return notificationManagementService.sendAuthorizedReminder(permit);
    }

    @Override
    public Long sendAuthorizedTradeCaseVoid(AuthorizedNotificationPermit permit) {
        verifyPermit(permit);
        if(!permit.matchesTradeCaseVoidScope())throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        requireActiveInbox(permit.recipientUserId());
        boolean current;
        try {
            current=authPermissionRpcService.mayReceiveMarketingRightsLoss(permit.recipientUserId(),
                    permit.tradeCaseVoidDepartment(),"marketing.campaign.publish");
        } catch (RuntimeException unavailable) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        if(!current)throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        return notificationManagementService.sendAuthorizedReminder(permit);
    }

    private void verifyPermit(AuthorizedNotificationPermit permit) {
        try {
            permitVerifier.verify(permit, Instant.now());
        } catch (IllegalArgumentException invalid) {
            throw new AuthzException(AuthzErrorCode.AUTHENTICATION_FAILED);
        }
    }

    private void requireActiveInbox(long recipientUserId) {
        requirePermission(recipientUserId, "notification.message.read.own");
    }

    private void requirePermission(long recipientUserId, String operation) {
        if (authPermissionRpcService == null) {
            throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        boolean allowed;
        try {
            allowed = authPermissionRpcService.hasPermission(recipientUserId, operation);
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
