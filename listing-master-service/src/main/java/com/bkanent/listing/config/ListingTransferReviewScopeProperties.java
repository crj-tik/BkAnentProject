package com.bkanent.listing.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.UUID;

@Component
@ConfigurationProperties(prefix = "listing.transfer-review")
public class ListingTransferReviewScopeProperties {
    private volatile boolean completionEnabled;
    private volatile boolean returnEnabled;
    private volatile boolean terminationEnabled;
    private volatile List<Grant> grants = List.of();

    public boolean isCompletionEnabled() { return completionEnabled; }
    public void setCompletionEnabled(boolean enabled) { completionEnabled = enabled; }
    public boolean isReturnEnabled() { return returnEnabled; }
    public void setReturnEnabled(boolean enabled) { returnEnabled = enabled; }
    public boolean isTerminationEnabled() { return terminationEnabled; }
    public void setTerminationEnabled(boolean enabled) { terminationEnabled = enabled; }
    public List<Grant> getGrants() { return grants; }

    public void setGrants(List<Grant> values) {
        grants = List.of();
        if (values == null) return;
        var keys = new HashSet<String>();
        for (var grant : values) {
            if (grant == null || grant.reviewerUserId() <= 0 || grant.listingId() <= 0 || grant.signingId() == null
                    || (grant.expectedOwnerUserId() == null) == (grant.expectedLegacyBrokerId() == null)
                    || grant.expectedOwnerUserId() != null && grant.expectedOwnerUserId() <= 0
                    || grant.expectedLegacyBrokerId() != null && grant.expectedLegacyBrokerId() <= 0
                    || !keys.add(grant.reviewerUserId() + ":" + grant.listingId() + ":" + grant.signingId())) {
                throw new IllegalArgumentException("Invalid explicit transfer review scope");
            }
        }
        grants = List.copyOf(values);
    }

    public record Grant(long reviewerUserId, long listingId, UUID signingId, Long expectedOwnerUserId, Long expectedLegacyBrokerId) { }
}
