package com.bkanent.auth.config;

import com.bkanent.common.security.ServiceIdentityCrypto;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.security.PrivateKey;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

@ConfigurationProperties(prefix = "auth.authorization")
public class AuthAuthorizationProperties {
    private boolean enabled;
    // 独立房源送审派生默认关闭；业务角色与服务调用 ACL 都必须另外配置。
    private boolean studioListingSubmissionEnabled;
    // 四类专项默认关闭，实际角色与签发ACL仍须单独配置。
    private boolean studioScopedActionEnabled;
    public boolean isStudioScopedActionEnabled(){return studioScopedActionEnabled;}
    public void setStudioScopedActionEnabled(boolean enabled){studioScopedActionEnabled=enabled;}
    public boolean isStudioListingSubmissionEnabled() { return studioListingSubmissionEnabled; }
    public void setStudioListingSubmissionEnabled(boolean enabled) { studioListingSubmissionEnabled = enabled; }
    // 独立复盘委托仅在隔离联验显式打开，原HTTP不受影响。
    private boolean reviewListingSourceEnabled;
    public boolean isReviewListingSourceEnabled(){return reviewListingSourceEnabled;}
    public void setReviewListingSourceEnabled(boolean enabled){this.reviewListingSourceEnabled=enabled;}
    private boolean scopedReviewDelegationEnabled;
    public boolean isScopedReviewDelegationEnabled(){return scopedReviewDelegationEnabled;}
    public void setScopedReviewDelegationEnabled(boolean enabled){this.scopedReviewDelegationEnabled=enabled;}

    private boolean libraryOrgIdentitiesEnabled;
    private boolean listingRegistrationDayStoreEnabled;
    private boolean customerInquiryDayStoreEnabled;
    public boolean isCustomerInquiryDayStoreEnabled() { return customerInquiryDayStoreEnabled; }
    public void setCustomerInquiryDayStoreEnabled(boolean enabled) { this.customerInquiryDayStoreEnabled=enabled; }
    private boolean listingSigningDraftDayStoreEnabled;
    private boolean listingViewingAppointmentDayStoreEnabled;
    private boolean listingSingleSigningSubmissionDayStoreEnabled;
    private boolean listingSingleSigningResubmissionDayStoreEnabled;

    public boolean isListingSingleSigningResubmissionDayStoreEnabled() { return listingSingleSigningResubmissionDayStoreEnabled; }
    public void setListingSingleSigningResubmissionDayStoreEnabled(boolean enabled) { this.listingSingleSigningResubmissionDayStoreEnabled = enabled; }
    private boolean listingCollaborationResubmissionDayStoreEnabled;

    public boolean isListingCollaborationResubmissionDayStoreEnabled() { return listingCollaborationResubmissionDayStoreEnabled; }
    public void setListingCollaborationResubmissionDayStoreEnabled(boolean enabled) { this.listingCollaborationResubmissionDayStoreEnabled = enabled; }
    private boolean listingCollaborationRegistrationDayStoreEnabled;

    public boolean isListingCollaborationRegistrationDayStoreEnabled() { return listingCollaborationRegistrationDayStoreEnabled; }
    public void setListingCollaborationRegistrationDayStoreEnabled(boolean enabled) { this.listingCollaborationRegistrationDayStoreEnabled = enabled; }

    public boolean isListingSingleSigningSubmissionDayStoreEnabled() { return listingSingleSigningSubmissionDayStoreEnabled; }
    public void setListingSingleSigningSubmissionDayStoreEnabled(boolean enabled) { this.listingSingleSigningSubmissionDayStoreEnabled = enabled; }
    private boolean listingTransferFirstDayStoreEnabled;
    private boolean listingTransferCorrectionDayStoreEnabled;

    public boolean isListingTransferCorrectionDayStoreEnabled() { return listingTransferCorrectionDayStoreEnabled; }
    public void setListingTransferCorrectionDayStoreEnabled(boolean enabled) { this.listingTransferCorrectionDayStoreEnabled = enabled; }

    public boolean isListingTransferFirstDayStoreEnabled() { return listingTransferFirstDayStoreEnabled; }
    public void setListingTransferFirstDayStoreEnabled(boolean enabled) { this.listingTransferFirstDayStoreEnabled = enabled; }
    private String responseKeyId = "auth-service-current";
    private String privateKeyFile = "";
    private String responsePublicKey = "";
    private Map<String, TrustedCaller> trustedCallers = new LinkedHashMap<>();

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public boolean isLibraryOrgIdentitiesEnabled() { return libraryOrgIdentitiesEnabled; }
    public void setLibraryOrgIdentitiesEnabled(boolean enabled) { this.libraryOrgIdentitiesEnabled = enabled; }
    public boolean isListingRegistrationDayStoreEnabled() { return listingRegistrationDayStoreEnabled; }
    public void setListingRegistrationDayStoreEnabled(boolean enabled) { this.listingRegistrationDayStoreEnabled = enabled; }
    public boolean isListingSigningDraftDayStoreEnabled() { return listingSigningDraftDayStoreEnabled; }
    public void setListingSigningDraftDayStoreEnabled(boolean enabled) { this.listingSigningDraftDayStoreEnabled = enabled; }
    public boolean isListingViewingAppointmentDayStoreEnabled() { return listingViewingAppointmentDayStoreEnabled; }
    public void setListingViewingAppointmentDayStoreEnabled(boolean enabled) { this.listingViewingAppointmentDayStoreEnabled = enabled; }
    public String getResponseKeyId() { return responseKeyId; }
    public void setResponseKeyId(String responseKeyId) { this.responseKeyId = responseKeyId; }
    public String getPrivateKeyFile() { return privateKeyFile; }
    public void setPrivateKeyFile(String privateKeyFile) { this.privateKeyFile = privateKeyFile; }
    public String getResponsePublicKey() { return responsePublicKey; }
    public void setResponsePublicKey(String responsePublicKey) { this.responsePublicKey = responsePublicKey; }
    public Map<String, TrustedCaller> getTrustedCallers() { return trustedCallers; }
    public void setTrustedCallers(Map<String, TrustedCaller> trustedCallers) {
        this.trustedCallers = trustedCallers == null ? new LinkedHashMap<>() : new LinkedHashMap<>(trustedCallers);
    }

    public PrivateKey signingKey() {
        if (privateKeyFile == null || privateKeyFile.isBlank()) {
            throw new IllegalStateException("Authorization signing identity is not configured");
        }
        return ServiceIdentityCrypto.loadPrivateKey(java.nio.file.Path.of(privateKeyFile));
    }

    public static class TrustedCaller {
        private String publicKey = "";
        private String service = "";
        private Set<String> operations = new LinkedHashSet<>();
        private Set<String> audiences = new LinkedHashSet<>();
        private Set<String> permissionCodes = new LinkedHashSet<>();

        public String getPublicKey() { return publicKey; }
        public void setPublicKey(String publicKey) { this.publicKey = publicKey; }
        public String getService() { return service; }
        public void setService(String service) { this.service = service; }
        public Set<String> getOperations() { return operations; }
        public void setOperations(Set<String> operations) { this.operations = copy(operations); }
        public Set<String> getAudiences() { return audiences; }
        public void setAudiences(Set<String> audiences) { this.audiences = copy(audiences); }
        public Set<String> getPermissionCodes() { return permissionCodes; }
        public void setPermissionCodes(Set<String> permissionCodes) { this.permissionCodes = copy(permissionCodes); }
        private static Set<String> copy(Set<String> values) {
            return values == null ? new LinkedHashSet<>() : new LinkedHashSet<>(values);
        }
    }
}
