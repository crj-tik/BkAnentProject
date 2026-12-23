package com.bkanent.notification.security;

import com.bkanent.common.rpc.AuthorizedNotificationPermit;
import com.bkanent.common.rpc.AuthorizedNotificationPermitSignature;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.notification.config.NotificationAuthorizationProperties;
import org.springframework.stereotype.Component;

import java.security.PublicKey;
import java.time.Instant;

/** Verifies the narrow background notification capabilities locally, without Auth RPC. */
@Component
public class AuthorizedNotificationPermitVerifier {
    private static final long MAX_LIFETIME_SECONDS = 60;
    private static final long FUTURE_CLOCK_SKEW_SECONDS = 5;

    private final NotificationAuthorizationProperties properties;

    public AuthorizedNotificationPermitVerifier(NotificationAuthorizationProperties properties) {
        this.properties = properties;
    }

    public void verify(AuthorizedNotificationPermit permit, Instant now) {
        if (permit == null || now == null || !permit.hasAllowedScope()
                || (permit.matchesMarketingRightsLossScope() && !properties.isMarketingRightsLossEnabled())
                || (permit.matchesMarketingImageUpdateScope() && !properties.isMarketingImageUpdateEnabled())
                || (permit.matchesMarketingLibraryShareWithdrawalScope()
                        && !properties.isMarketingLibraryShareWithdrawalEnabled())
                || (permit.matchesTradeCaseVoidScope() && !properties.isTradeCaseVoidEnabled())
                || (permit.matchesSigningWaitlistScope() && !properties.isListingSigningWaitlistEnabled())
                || (permit.matchesDerivativeWithdrawalScope() && !properties.isDerivativeWithdrawalEnabled())
                || (permit.matchesListingAppointmentCancellationScope()
                        && !properties.isListingAppointmentCancellationEnabled())
                || permit.expiresAtEpochSecond() - permit.issuedAtEpochSecond() > MAX_LIFETIME_SECONDS
                || permit.issuedAtEpochSecond() > now.getEpochSecond() + FUTURE_CLOCK_SKEW_SECONDS
                || now.getEpochSecond() >= permit.expiresAtEpochSecond()) {
            throw new IllegalArgumentException("Notification permit is outside its allowed scope, disabled or expired");
        }
        var caller = properties.getTrustedSystemCallers().get(permit.keyId());
        if (caller == null || !permit.callerService().equals(caller.getCallerService())
                || caller.getPublicKey() == null || caller.getPublicKey().isBlank()) {
            throw new IllegalArgumentException("Notification caller key is not registered");
        }
        PublicKey key = ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey());
        AuthorizedNotificationPermitSignature.verify(permit, key);
    }
}
