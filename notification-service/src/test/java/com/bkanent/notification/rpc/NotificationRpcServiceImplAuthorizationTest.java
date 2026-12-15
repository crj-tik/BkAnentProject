package com.bkanent.notification.rpc;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.rpc.AuthPermissionRpcService;
import com.bkanent.common.rpc.AuthorizedNotificationPermit;
import com.bkanent.common.rpc.AuthorizedNotificationPermitSignature;
import com.bkanent.notification.security.AuthorizedNotificationPermitVerifier;
import com.bkanent.notification.service.NotificationManagementService;
import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class NotificationRpcServiceImplAuthorizationTest {
    private final AuthorizedNotificationPermitVerifier verifier = mock(AuthorizedNotificationPermitVerifier.class);
    private final NotificationManagementService management = mock(NotificationManagementService.class);
    private final AuthPermissionRpcService auth = mock(AuthPermissionRpcService.class);
    private final NotificationRpcServiceImpl service = new NotificationRpcServiceImpl(verifier, management);

    @Test
    void legacyRpcMethodsWithoutRequestBoundRecipientProofAreRejected() {
        assertThatThrownBy(() -> service.sendStationMessage(73L, "title", "body"))
                .isInstanceOf(AuthzException.class)
                .extracting(error -> ((AuthzException) error).code())
                .isEqualTo(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        assertThatThrownBy(() -> service.sendEmailMessage("user@example.test", "title", "body"))
                .isInstanceOf(AuthzException.class)
                .extracting(error -> ((AuthzException) error).code())
                .isEqualTo(AuthzErrorCode.AUTHENTICATION_REQUIRED);
        assertThatThrownBy(() -> service.sendRobotMessage("WECOM", "https://example.test/hook", "title", "body"))
                .isInstanceOf(AuthzException.class)
                .extracting(error -> ((AuthzException) error).code())
                .isEqualTo(AuthzErrorCode.AUTHENTICATION_REQUIRED);
    }

    @ParameterizedTest
    @EnumSource(MarketingCapability.class)
    void verifiedMarketingPermitRequiresCurrentRecipientInboxPermissionBeforePersistence(MarketingCapability capability) {
        var permit = marketingPermit(capability);
        ReflectionTestUtils.setField(service, "authPermissionRpcService", auth);
        when(auth.hasPermission(73L, "notification.message.read.own")).thenReturn(true);

        service.sendAuthorizedReminder(permit);

        var order = inOrder(verifier, auth, management);
        order.verify(verifier).verify(eq(permit), any(Instant.class));
        order.verify(auth).hasPermission(73L, "notification.message.read.own");
        order.verify(management).sendAuthorizedReminder(permit);
    }

    @ParameterizedTest
    @EnumSource(MarketingCapability.class)
    void rejectsInactiveRecipientAndAuthOutageWithoutPersisting(MarketingCapability capability) {
        var permit = marketingPermit(capability);
        assertRejected(permit, AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        ReflectionTestUtils.setField(service, "authPermissionRpcService", auth);
        when(auth.hasPermission(73L, "notification.message.read.own"))
                .thenReturn(false).thenThrow(new RpcException("Auth not available"));

        assertRejected(permit, AuthzErrorCode.PERMISSION_DENIED);
        assertRejected(permit, AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        verifyNoInteractions(management);
    }

    @ParameterizedTest
    @EnumSource(MarketingCapability.class)
    void invalidMarketingPermitNeverQueriesAuth(MarketingCapability capability) {
        var invalid = marketingPermit(capability);
        ReflectionTestUtils.setField(service, "authPermissionRpcService", auth);
        doThrow(new IllegalArgumentException()).when(verifier).verify(eq(invalid), any(Instant.class));
        assertRejected(invalid, AuthzErrorCode.AUTHENTICATION_FAILED);
        verifyNoInteractions(auth, management);
    }

    @Test
    void customerReminderDoesNotDependOnAuth() {
        ReflectionTestUtils.setField(service, "authPermissionRpcService", auth);
        var customer = permit("customer-service", AuthorizedNotificationPermit.CUSTOMER_ENTRUST_REMINDER_OPERATION,
                AuthorizedNotificationPermit.CUSTOMER_ENTRUST_EXPIRING_SCENE, "customer-entrust-expiring:1");
        service.sendAuthorizedReminder(customer);
        verifyNoInteractions(auth);
        verify(management).sendAuthorizedReminder(customer);
    }

    @Test
    void onlyExactRightsLossPermitReturnsDurableInboxReceipt() {
        ReflectionTestUtils.setField(service, "authPermissionRpcService", auth);
        var exact = permit("marketing-content-service", AuthorizedNotificationPermit.MARKETING_RIGHTS_LOSS_OPERATION,
                AuthorizedNotificationPermit.MARKETING_RIGHTS_LOSS_SCENE,
                "marketing-rights-loss:3a4c7871-927c-4b50-a91e-123456789abc:73");
        when(auth.hasPermission(73L, "notification.message.read.own")).thenReturn(true, true, false);
        when(management.sendAuthorizedReminder(exact)).thenReturn(82L);
        org.assertj.core.api.Assertions.assertThat(service.sendAuthorizedPublicationLossReceipt(exact)).isEqualTo(82L);
        org.assertj.core.api.Assertions.assertThat(service.sendAuthorizedPublicationLossReceipt(exact)).isEqualTo(82L);
        assertThatThrownBy(() -> service.sendAuthorizedPublicationLossReceipt(exact)).isInstanceOf(AuthzException.class);
        assertThatThrownBy(() -> service.sendAuthorizedPublicationLossReceipt(marketingPermit(MarketingCapability.IMAGE_UPDATE)))
                .isInstanceOf(AuthzException.class);
        assertThatThrownBy(() -> service.sendAuthorizedPublicationLossReceipt(marketingPermit(MarketingCapability.RIGHTS_LOSS)))
                .isInstanceOf(AuthzException.class);
        verify(management, times(2)).sendAuthorizedReminder(exact);
        verifyNoMoreInteractions(management);
    }

    private void assertRejected(AuthorizedNotificationPermit permit, AuthzErrorCode expected) {
        assertThatThrownBy(() -> service.sendAuthorizedReminder(permit))
                .isInstanceOf(AuthzException.class)
                .extracting(error -> ((AuthzException) error).code())
                .isEqualTo(expected);
    }

    private static AuthorizedNotificationPermit marketingPermit(MarketingCapability capability) {
        String caller = "marketing-content-service";
        return switch (capability) {
            case RIGHTS_LOSS -> permit(caller, AuthorizedNotificationPermit.MARKETING_RIGHTS_LOSS_OPERATION,
                    AuthorizedNotificationPermit.MARKETING_RIGHTS_LOSS_SCENE, "marketing-rights-loss:use-1:73");
            case IMAGE_UPDATE -> permit(caller, AuthorizedNotificationPermit.MARKETING_IMAGE_UPDATE_OPERATION,
                    AuthorizedNotificationPermit.MARKETING_IMAGE_UPDATE_SCENE,
                    "marketing-image-update:3a4c7871-927c-4b50-a91e-123456789abc:73");
            case LIBRARY_SHARE_WITHDRAWAL -> permit(caller,
                    AuthorizedNotificationPermit.MARKETING_LIBRARY_SHARE_WITHDRAWAL_OPERATION,
                    AuthorizedNotificationPermit.MARKETING_LIBRARY_SHARE_WITHDRAWAL_SCENE,
                    "marketing-library-share-withdrawal:3a4c7871-927c-4b50-a91e-123456789abc:73");
        };
    }

    private static AuthorizedNotificationPermit permit(String caller, String operation, String scene, String key) {
        long now = Instant.now().getEpochSecond();
        return new AuthorizedNotificationPermit(caller, caller + "-current", operation, 73L, scene, "title", "body",
                key, now, now + 30, AuthorizedNotificationPermitSignature.payloadHash(scene, "title", "body"), null);
    }

    private enum MarketingCapability { RIGHTS_LOSS, IMAGE_UPDATE, LIBRARY_SHARE_WITHDRAWAL }
}
