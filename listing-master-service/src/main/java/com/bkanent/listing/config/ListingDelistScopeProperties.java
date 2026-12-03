package com.bkanent.listing.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;

/** 独立的下架授权范围，只接受服务端部署配置，默认无管理员范围。 */
@Component
@ConfigurationProperties(prefix = "listing.delist")
public class ListingDelistScopeProperties {
    private volatile List<ScopeGrant> grants = List.of();

    public List<ScopeGrant> getGrants() { return grants; }

    public void setGrants(List<ScopeGrant> values) {
        List<ScopeGrant> next = values == null ? List.of() : values;
        try {
            var identities = new HashSet<GrantKey>();
            for (ScopeGrant grant : next) {
                if (grant == null || grant.administratorUserId() <= 0 || grant.listingId() <= 0
                        || (grant.expectedOwnerUserId() == null) == (grant.expectedLegacyBrokerId() == null)
                        || grant.expectedOwnerUserId() != null && grant.expectedOwnerUserId() <= 0
                        || grant.expectedLegacyBrokerId() != null && grant.expectedLegacyBrokerId() <= 0
                        || !identities.add(new GrantKey(grant.administratorUserId(), grant.listingId()))) {
                    throw new IllegalArgumentException("Invalid explicit listing delist scope");
                }
            }
            grants = List.copyOf(next);
        } catch (IllegalArgumentException invalid) {
            grants = List.of();
            throw invalid;
        }
    }

    private record GrantKey(long administratorUserId, long listingId) { }

    public record ScopeGrant(long administratorUserId, long listingId,
                             Long expectedOwnerUserId, Long expectedLegacyBrokerId) {
        public boolean matches(long actor, long listing, Long ownerUserId, Long brokerId) {
            if (administratorUserId != actor || listingId != listing) return false;
            if (ownerUserId != null) return ownerUserId > 0 && ownerUserId.equals(expectedOwnerUserId);
            return brokerId != null && brokerId > 0 && brokerId.equals(expectedLegacyBrokerId);
        }
    }
}
