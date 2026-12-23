package com.bkanent.common.rpc;

/**
 * 通知消息 RPC 接口。
 */
public interface NotificationRpcService {

    /** Verifies a caller-signed, short-lived permit for one idempotent system reminder. */
    default void sendAuthorizedReminder(AuthorizedNotificationPermit permit) {
        throw new com.bkanent.common.authz.AuthzException(
                com.bkanent.common.authz.AuthzErrorCode.AUTHENTICATION_REQUIRED);
    }

    /** 真站内成交展示作废提醒，重放仅返回原本人通知编号。 */
    default Long sendAuthorizedTradeCaseVoid(AuthorizedNotificationPermit permit) {
        throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.AUTHENTICATION_REQUIRED);
    }

    /** 原发布人失权通知的站内持久回执，不代表站外已下架。 */
    default Long sendAuthorizedPublicationLossReceipt(AuthorizedNotificationPermit permit) {
        throw new com.bkanent.common.authz.AuthzException(
                com.bkanent.common.authz.AuthzErrorCode.AUTHENTICATION_REQUIRED);
    }

    /** Returns the durable inbox row ID for this exact signed derivative notice, including on replay. */
    default Long sendAuthorizedDerivativeWithdrawal(AuthorizedNotificationPermit permit) {
        throw new com.bkanent.common.authz.AuthzException(
                com.bkanent.common.authz.AuthzErrorCode.AUTHENTICATION_REQUIRED);
    }

    /** 仅原生证据里的候补递补和完成封存事件，固定文案，仅站内。 */
    default Long sendAuthorizedListingSigningWaitlist(AuthorizedNotificationPermit permit){
        throw new com.bkanent.common.authz.AuthzException(com.bkanent.common.authz.AuthzErrorCode.AUTHENTICATION_REQUIRED);
    }

    /** 原预约取消的确切签名回执；重放同键返回已有站内消息编号。 */
    default Long sendAuthorizedListingAppointmentCancellation(AuthorizedNotificationPermit permit) {
        throw new com.bkanent.common.authz.AuthzException(
                com.bkanent.common.authz.AuthzErrorCode.AUTHENTICATION_REQUIRED);
    }

    /**
     * 业务方法：sendStationMessage。
     */
    void sendStationMessage(Long userId, String title, String content);

    /**
     * 业务方法：sendEmailMessage。
     */
    void sendEmailMessage(String receiverAddress, String title, String content);

    /**
     * 业务方法：sendRobotMessage。
     */
    void sendRobotMessage(String channel, String webhookUrl, String title, String content);
}
