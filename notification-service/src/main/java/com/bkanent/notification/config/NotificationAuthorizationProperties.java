package com.bkanent.notification.config;

import com.bkanent.common.authz.AuthzIngressProperties;
import jakarta.annotation.PostConstruct;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

@Component
@ConfigurationProperties(prefix = "notification.authorization")
public class NotificationAuthorizationProperties extends AuthzIngressProperties {
    private Map<String, TrustedSystemCaller> trustedSystemCallers = new LinkedHashMap<>();
    private boolean marketingRightsLossEnabled;
    private boolean marketingImageUpdateEnabled;
    private boolean marketingLibraryShareWithdrawalEnabled;
    private boolean derivativeWithdrawalEnabled;
    private boolean tradeCaseVoidEnabled;
    public boolean isTradeCaseVoidEnabled(){return tradeCaseVoidEnabled;}
    public void setTradeCaseVoidEnabled(boolean enabled){tradeCaseVoidEnabled=enabled;}
    private boolean listingAppointmentCancellationEnabled;
    private boolean listingSigningWaitlistEnabled;
    public boolean isListingSigningWaitlistEnabled(){return listingSigningWaitlistEnabled;}
    public void setListingSigningWaitlistEnabled(boolean enabled){listingSigningWaitlistEnabled=enabled;}

    public NotificationAuthorizationProperties() {
        setAudience("notification-service");
    }

    @PostConstruct
    public void validateProperties() {
        validate("notification-service");
    }

    public boolean isMarketingRightsLossEnabled() { return marketingRightsLossEnabled; }
    public void setMarketingRightsLossEnabled(boolean enabled) { this.marketingRightsLossEnabled = enabled; }

    public boolean isMarketingImageUpdateEnabled() { return marketingImageUpdateEnabled; }
    public void setMarketingImageUpdateEnabled(boolean enabled) { this.marketingImageUpdateEnabled = enabled; }

    public boolean isMarketingLibraryShareWithdrawalEnabled() { return marketingLibraryShareWithdrawalEnabled; }
    public void setMarketingLibraryShareWithdrawalEnabled(boolean enabled) {
        this.marketingLibraryShareWithdrawalEnabled = enabled;
    }

    public boolean isDerivativeWithdrawalEnabled() { return derivativeWithdrawalEnabled; }
    public void setDerivativeWithdrawalEnabled(boolean enabled) { this.derivativeWithdrawalEnabled = enabled; }

    public boolean isListingAppointmentCancellationEnabled() { return listingAppointmentCancellationEnabled; }
    public void setListingAppointmentCancellationEnabled(boolean enabled) {
        this.listingAppointmentCancellationEnabled = enabled;
    }

    public Map<String, TrustedSystemCaller> getTrustedSystemCallers() { return trustedSystemCallers; }

    public void setTrustedSystemCallers(Map<String, TrustedSystemCaller> callers) {
        trustedSystemCallers = callers == null ? new LinkedHashMap<>() : new LinkedHashMap<>(callers);
    }

    public static class TrustedSystemCaller {
        private String callerService;
        private String publicKey;

        public String getCallerService() { return callerService; }
        public void setCallerService(String callerService) { this.callerService = callerService; }
        public String getPublicKey() { return publicKey; }
        public void setPublicKey(String publicKey) { this.publicKey = publicKey; }
    }
}
