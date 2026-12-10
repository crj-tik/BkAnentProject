package com.bkanent.listing.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 服务端显式房源审核范围，默认空。只承接部署配置，不接受 HTTP 或模型自报范围。
 * 此切片不是 Auth 组织资源授权管理：范围需按房源的当前负责人绑定并单独配置。
 */
@Component
@ConfigurationProperties(prefix = "listing.application-review")
public class ListingApplicationReviewScopeProperties {
    private volatile List<ScopeGrant> grants = List.of();

    private volatile Set<Long> queueCompanyIds = Set.of();

    public Set<Long> getQueueCompanyIds() { return queueCompanyIds; }

    public void setQueueCompanyIds(Set<Long> ids) {
        queueCompanyIds = Set.of();
        if (ids == null) return;
        if (ids.stream().anyMatch(id -> id == null || id <= 0)) {
            throw new IllegalArgumentException("Invalid listing review queue company");
        }
        queueCompanyIds = Set.copyOf(ids);
    }

    public List<ScopeGrant> getGrants() { return grants; }

    public void setGrants(List<ScopeGrant> values) {
        // 直接配置替换验证失败时也不保留旧许可；成功替换发布不可变快照。
        grants = List.of();
        if (values == null) return;
        var identities = new HashSet<String>();
        for (ScopeGrant value : values) {
            if (value == null || value.reviewerUserId() <= 0 || value.listingId() <= 0
                    || (value.expectedOwnerUserId() == null) == (value.expectedLegacyBrokerId() == null)
                    || value.expectedOwnerUserId() != null && value.expectedOwnerUserId() <= 0
                    || value.expectedLegacyBrokerId() != null && value.expectedLegacyBrokerId() <= 0
                    || value.delegated() && (value.expectedOwnerUserId() == null
                            || value.expectedOwnerUserId() == value.reviewerUserId())
                    || !identities.add(value.reviewerUserId() + ":" + value.listingId())) {
                throw new IllegalArgumentException("Invalid explicit listing review scope");
            }
        }
        grants = List.copyOf(values);
    }

    public record ScopeGrant(long reviewerUserId, long listingId,
                             Long expectedOwnerUserId, Long expectedLegacyBrokerId, boolean delegated) {
        @ConstructorBinding
        public ScopeGrant { }

        public ScopeGrant(long reviewerUserId, long listingId, Long expectedOwnerUserId, Long expectedLegacyBrokerId) {
            this(reviewerUserId, listingId, expectedOwnerUserId, expectedLegacyBrokerId, false);
        }
    }
}
