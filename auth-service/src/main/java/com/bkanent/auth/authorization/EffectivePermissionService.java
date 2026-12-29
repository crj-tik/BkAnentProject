package com.bkanent.auth.authorization;

import com.bkanent.common.authz.AuthzOperationPolicy;
import com.bkanent.common.authz.SigningBrokerPair;
import com.bkanent.common.authz.SigningRegistrationQualification;
import com.bkanent.common.rag.ListingSigningBuyerRequest;
import com.bkanent.common.rag.ListingSigningSellerRequest;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/** Pure explicit-operation calculation. Business resource authorization remains in each domain. */
public final class EffectivePermissionService {
    private static final Set<String> EXPLICIT_GRANT_OPERATIONS = Set.of(
            "marketing.campaign.publish.manage", "marketing.campaign.channel.bind", "marketing.campaign.rights.review",
            com.bkanent.common.authz.MarketingHandoffOperations.ASSIGN,
            com.bkanent.common.authz.MarketingHandoffOperations.VERIFY_DUTY,
            com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_PRIVATE_RECEIPT,
            com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_PRIVATE_RECEIPT,
            com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT,
            com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_WORK_RECEIPT,
            com.bkanent.common.authz.MarketingHandoffOperations.READ_RECOVERY_SCOPE,
            // 交接授权配置、独立复核与办结必须明确授予，旧管理员不自动继承。
            HandoffFinalizeScopeMaintenance.CONFIG,
            HandoffFinalizeScopeMaintenance.REVIEW,
            com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE,
            SigningBrokerPair.INVITE, SigningBrokerPair.RECEIVE, ListingSigningBuyerRequest.OPERATION,
            ListingSigningSellerRequest.OPERATION, SigningRegistrationQualification.OPERATION,
            SigningRegistrationQualification.REGISTER, SigningRegistrationQualification.PREPARE_CORRECTION,
            SigningRegistrationQualification.READ_CORRECTION, SigningRegistrationQualification.CONFIRM_CORRECTION,
            SigningRegistrationQualification.RESUBMIT_CORRECTION,
            com.bkanent.common.authz.SalesReportScopeReceipt.OWN,
            com.bkanent.common.authz.SalesReportScopeReceipt.STORE,
            com.bkanent.common.authz.SalesReportScopeReceipt.ALL,
            com.bkanent.common.authz.SalesReportScopeReceipt.RANK,
            // 新签约费率申请、店审、直属主管审批及关系配置复核都必须显式授权。
            "listing.commission.rate.read.own","listing.commission.rate.request.own",
            "listing.commission.rate.read.store","listing.commission.rate.review.store",
            "listing.commission.rate.read.supervisor","listing.commission.rate.review.supervisor",
            "auth.commission.rate.supervisor.configure","auth.commission.rate.supervisor.review",
            // 退款五权仅按独立角色显式授予，自动外验不是用户操作权限。
            "listing.commission.refund.read.own","listing.commission.refund.request.own",
            "listing.commission.refund.register.own","listing.commission.refund.read.store",
            "listing.commission.refund.review.store");

    public static boolean requiresExplicitGrant(String operation) {
        return operation != null && (EXPLICIT_GRANT_OPERATIONS.contains(operation)
                || AuthzOperationPolicy.formerBaselineOperations().contains(operation));
    }

    public Snapshot calculate(AuthorizationFacts facts, Instant now) {
        Objects.requireNonNull(now, "now");
        AuthorizationFacts.User user = Objects.requireNonNull(facts.user(), "user");
        long catalogVersion = facts.catalog().stream().mapToLong(AuthorizationFacts.Permission::version)
                .max().orElse(0);
        TreeSet<String> registered = new TreeSet<>();
        facts.catalog().stream().filter(AuthorizationFacts.Permission::active)
                .map(AuthorizationFacts.Permission::code).forEach(registered::add);
        TreeSet<String> permissions = new TreeSet<>();
        Instant deadline = null;
        boolean eligible = user.active() && !user.deleted() && "ACTIVE".equals(user.status());
        boolean legacyAdminExpansion = eligible && user.businessAdmin() && !facts.roleOnlyMode();
        RoleProjection projection = eligible ? roleProjection(facts, now, legacyAdminExpansion)
                : new RoleProjection(List.of(), null, false);
        if (eligible) {
            if (legacyAdminExpansion) {
                registered.stream().filter(code -> !requiresExplicitGrant(code)).forEach(permissions::add);
            }
            permissions.addAll(projection.permissions());
            deadline = earlier(projection.grantDeadline(), facts.organizationIdentityDeadline());
        }
        return new Snapshot(user.userId(), user.permissionRevision(), user.credentialEpoch(),
                eligible ? "ACTIVE" : user.deleted() ? "DELETED" : "DISABLED",
                eligible && (legacyAdminExpansion || projection.platformAdministrator()), catalogVersion, List.copyOf(permissions), deadline,
                eligible ? facts.businessIdentities() : Map.of(),facts.roleOnlyMode());
    }

    /** Shadow calculation for migration; it never changes an issued authorization snapshot. */
    public RoleProjection roleProjection(AuthorizationFacts facts, Instant now) {
        return roleProjection(facts, now, false);
    }

    private RoleProjection roleProjection(AuthorizationFacts facts, Instant now, boolean explicitOnly) {
        Objects.requireNonNull(now, "now");
        AuthorizationFacts.User user = Objects.requireNonNull(facts.user(), "user");
        if (!user.active() || user.deleted() || !"ACTIVE".equals(user.status())) {
            return new RoleProjection(List.of(), null, false);
        }
        TreeSet<String> registered = new TreeSet<>();
        facts.catalog().stream().filter(AuthorizationFacts.Permission::active)
                .map(AuthorizationFacts.Permission::code).forEach(registered::add);
        TreeSet<String> permissions = new TreeSet<>();
        Instant deadline = null;
        boolean platformAdministrator = false;
        for (AuthorizationFacts.RoleGrant grant : facts.grants()) {
            if (!grant.grantActive() || !grant.roleActive() || grant.roleDeleted()) continue;
            var grantCodes = grant.permissionCodes().stream().filter(registered::contains)
                    .filter(code -> !explicitOnly || requiresExplicitGrant(code)).toList();
            // Do not change the legacy deadline for roles whose operations are already implied.
            if (explicitOnly && grantCodes.isEmpty()) continue;
            if (grant.validFrom() != null && grant.validFrom().isAfter(now)) {
                if (grant.validUntil() == null || grant.validFrom().isBefore(grant.validUntil())) {
                    deadline = earlier(deadline, grant.validFrom());
                }
                continue;
            }
            if (grant.validUntil() != null && !now.isBefore(grant.validUntil())) continue;
            deadline = earlier(deadline, grant.validUntil());
            permissions.addAll(grantCodes);
            // This reserved, non-assignable system role only projects the legacy compatibility
            // marker. Its permissions still come exclusively from its explicit role grants.
            if ("PLATFORM_ADMIN".equals(grant.roleCode())
                    && registered.contains("auth.users.manage")
                    && grant.permissionCodes().contains("auth.users.manage")) {
                platformAdministrator = true;
            }
        }
        return new RoleProjection(List.copyOf(permissions), deadline, platformAdministrator);
    }

    public record RoleProjection(List<String> permissions, Instant grantDeadline, boolean platformAdministrator) {
        public RoleProjection { permissions = List.copyOf(permissions); }

        public RoleProjection(List<String> permissions, Instant grantDeadline) {
            this(permissions, grantDeadline, false);
        }
    }

    private static Instant earlier(Instant first, Instant second) {
        return second == null ? first : first == null || second.isBefore(first) ? second : first;
    }

    public record Snapshot(long userId, long permissionRevision, long credentialEpoch, String status,
                           boolean businessAdmin, long catalogVersion, List<String> permissions,
                           Instant grantDeadline, Map<String, Long> businessIdentities, boolean roleOnlyMode) {
        public Snapshot {
            permissions = List.copyOf(new TreeSet<>(permissions));
            businessIdentities = com.bkanent.common.authz.AuthzContract.businessIdentities(businessIdentities);
        }

        // 原调用/合成旧证默认没有纯角色证明；只由实际仓库 facts 生成当前模式。
        public Snapshot(long userId,long permissionRevision,long credentialEpoch,String status,
                        boolean businessAdmin,long catalogVersion,List<String> permissions,
                        Instant grantDeadline,Map<String,Long> businessIdentities){
            this(userId,permissionRevision,credentialEpoch,status,businessAdmin,catalogVersion,permissions,grantDeadline,businessIdentities,false);
        }

        public Snapshot(long userId, long permissionRevision, long credentialEpoch, String status,
                        boolean businessAdmin, long catalogVersion, List<String> permissions,
                        Instant grantDeadline) {
            this(userId, permissionRevision, credentialEpoch, status, businessAdmin, catalogVersion,
                    permissions, grantDeadline, Map.of());
        }

        public boolean hasPermission(String exactCode, Instant now) {
            return exactCode != null && "ACTIVE".equals(status)
                    && (grantDeadline == null || now.isBefore(grantDeadline))
                    && Collections.binarySearch(permissions, exactCode) >= 0;
        }

        public Set<String> permissionSet() {
            return Collections.unmodifiableSet(new TreeSet<>(permissions));
        }
    }
}
