package com.bkanent.auth.authorization;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class EffectivePermissionServiceTest {
    private final Instant now = Instant.parse("2026-10-23T10:00:00Z");
    private final EffectivePermissionService service = new EffectivePermissionService();
    private final List<AuthorizationFacts.Permission> catalog = List.of(
            new AuthorizationFacts.Permission("listing.read", "listing", "read", true, 1),
            new AuthorizationFacts.Permission("listing.read.all", "listing", "read.all", true, 4),
            new AuthorizationFacts.Permission("auth.users.manage", "auth", "users.manage", true, 2),
            new AuthorizationFacts.Permission("disabled.read", "disabled", "read", false, 3));

    @Test
    void activeMultiRoleUnionIsExactSortedAndDeduplicated() {
        var result = calculate(user(false), List.of(grant(1, true, false, true, null, now.plusSeconds(90),
                Set.of("listing.read", "listing.read.all", "invented.read")), grant(2, true, false, true, null, null,
                Set.of("listing.read", "listing.read.all", "auth.users.manage", "disabled.read"))));
        assertEquals(List.of("auth.users.manage", "listing.read", "listing.read.all"), result.permissions());
        assertTrue(result.hasPermission("listing.read", now));
        assertTrue(result.hasPermission("listing.read.all", now));
        assertEquals(now.plusSeconds(90), result.grantDeadline());
        assertThrows(UnsupportedOperationException.class, () -> result.permissions().add("new.read"));
    }

    @Test
    void inactiveDeletedExpiredAndInvalidWindowGrantsDoNotGrant() {
        assertTrue(calculate(user(false), List.of(
                grant(1, false, false, true, null, null, Set.of("listing.read")),
                grant(2, true, true, true, null, null, Set.of("listing.read")),
                grant(3, true, false, false, null, null, Set.of("listing.read")),
                grant(4, true, false, true, null, now, Set.of("listing.read")),
                grant(5, true, false, true, now.plusSeconds(10), now.plusSeconds(5), Set.of("listing.read"))
        )).permissions().isEmpty());
    }

    @Test
    void administratorNeedsNoRolesAndStillDeniesUnknownOrDisabledCodes() {
        var result = calculate(user(true), List.of());
        assertTrue(result.hasPermission("auth.users.manage", now));
        for (String code : List.of("disabled.read", "invented.manage", "agent.workflow.invoke.evil",
                "agent.mcp.server.evil.read", "listing.read ", "LISTING.READ", "*.read", "auth.users.manage.admin")) {
            assertFalse(result.hasPermission(code, now), code);
        }
        assertFalse(result.hasPermission(null, now));
        assertNull(result.grantDeadline());
    }

    @Test
    void departmentOperationsRequireExplicitTimedRoleGrantsEvenForLegacyAdministrators() {
        var departmentOperations = Set.of("marketing.campaign.publish.manage", "marketing.campaign.channel.bind",
                "marketing.campaign.rights.review");
        var registered = new java.util.ArrayList<>(catalog);
        departmentOperations.forEach(code -> registered.add(new AuthorizationFacts.Permission(code, "marketing",
                code.substring("marketing.".length()), true, 1)));
        var noRoles = service.calculate(new AuthorizationFacts(user(true), registered, List.of()), now);
        assertTrue(noRoles.permissions().contains("auth.users.manage"));
        assertTrue(java.util.Collections.disjoint(noRoles.permissions(), departmentOperations));
        assertNull(noRoles.grantDeadline());

        Instant starts = now.plusSeconds(10);
        Instant ends = now.plusSeconds(20);
        var explicit = new AuthorizationFacts(user(true), registered,
                List.of(grant(1, true, false, true, starts, ends, departmentOperations)));
        assertEquals(starts, service.calculate(explicit, now).grantDeadline());
        var granted = service.calculate(explicit, starts);
        assertTrue(granted.permissions().containsAll(departmentOperations));
        assertEquals(ends, granted.grantDeadline());
        assertTrue(java.util.Collections.disjoint(service.calculate(explicit, ends).permissions(), departmentOperations));
    }

    @Test
    void privateReceiptAuthorizationAndAcceptanceAreIndependentExplicitOperations() {
        String authorize = com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_PRIVATE_RECEIPT;
        String accept = com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_PRIVATE_RECEIPT;
        var registered = List.of(authorize, accept).stream().map(code ->
                new AuthorizationFacts.Permission(code, "marketing", code.substring("marketing.".length()), true, 1)).toList();
        // 旧管理员展开权限也不能同时拿到发起或接手资格。
        var noRoles = service.calculate(new AuthorizationFacts(user(true), registered, List.of()), now);
        assertFalse(noRoles.hasPermission(authorize, now));
        assertFalse(noRoles.hasPermission(accept, now));
        var authorizer = service.calculate(new AuthorizationFacts(user(true), registered,
                List.of(grant(1, true, false, true, null, null, Set.of(authorize)))), now);
        assertTrue(authorizer.hasPermission(authorize, now));
        assertFalse(authorizer.hasPermission(accept, now));
        var recipient = service.calculate(new AuthorizationFacts(user(false), registered,
                List.of(grant(2, true, false, true, null, now.plusSeconds(1), Set.of(accept)))), now);
        assertFalse(recipient.hasPermission(authorize, now));
        assertTrue(recipient.hasPermission(accept, now));
        assertFalse(recipient.hasPermission(accept, now.plusSeconds(1)));
    }

    @Test
    void originalRecoveryScopeReadIsNotAnImplicitAdministratorOperation() {
        String operation = com.bkanent.common.authz.MarketingHandoffOperations.READ_RECOVERY_SCOPE;
        var registered = List.of(new AuthorizationFacts.Permission(operation, "marketing", "handoff.recovery.read-scope",
                true, 1));
        assertFalse(service.calculate(new AuthorizationFacts(user(true), registered, List.of()), now)
                .hasPermission(operation, now));
        var assigned = service.calculate(new AuthorizationFacts(user(true), registered,
                List.of(grant(1, true, false, true, null, now.plusSeconds(10), Set.of(operation)))), now);
        assertTrue(assigned.hasPermission(operation, now));
        assertFalse(assigned.hasPermission(operation, now.plusSeconds(10)));
    }

    @Test
    void workReceiptPermissionsDoNotFollowPrivateReceiptOrLegacyAdmin() {
        String authorize = com.bkanent.common.authz.MarketingHandoffOperations.AUTHORIZE_WORK_RECEIPT;
        String accept = com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_WORK_RECEIPT;
        String privateAccept = com.bkanent.common.authz.MarketingHandoffOperations.ACCEPT_PRIVATE_RECEIPT;
        var registered = List.of(authorize, accept, privateAccept).stream().map(code ->
                new AuthorizationFacts.Permission(code, "marketing", code.substring("marketing.".length()), true, 1)).toList();
        var legacy = service.calculate(new AuthorizationFacts(user(true), registered,
                List.of(grant(1, true, false, true, null, null, Set.of(privateAccept)))), now);
        assertTrue(legacy.hasPermission(privateAccept, now));
        assertFalse(legacy.hasPermission(authorize, now));
        assertFalse(legacy.hasPermission(accept, now));
        var workReceiver = service.calculate(new AuthorizationFacts(user(false), registered,
                List.of(grant(2, true, false, true, null, null, Set.of(accept)))), now);
        assertTrue(workReceiver.hasPermission(accept, now));
        assertFalse(workReceiver.hasPermission(authorize, now));
        assertFalse(workReceiver.hasPermission(privateAccept, now));
    }

    @Test
    void signingCollaborationNeverUsesImplicitAdminExpansionOrSiblingOperation() {
        String invite = com.bkanent.common.authz.SigningBrokerPair.INVITE;
        String receive = com.bkanent.common.authz.SigningBrokerPair.RECEIVE;
        String confirm = com.bkanent.common.rag.ListingSigningBuyerRequest.OPERATION;
        String seller = com.bkanent.common.rag.ListingSigningSellerRequest.OPERATION;
        String qualification = com.bkanent.common.authz.SigningRegistrationQualification.OPERATION;
        String registration = com.bkanent.common.authz.SigningRegistrationQualification.REGISTER;
        var registered = List.of(invite, receive, confirm, seller, qualification, registration).stream().map(code ->
                new AuthorizationFacts.Permission(code, "listing", code.substring("listing.".length()), true, 1)).toList();
        var noRoles = service.calculate(new AuthorizationFacts(user(true), registered, List.of()), now);
        assertFalse(noRoles.hasPermission(invite, now));
        assertFalse(noRoles.hasPermission(receive, now));
        assertFalse(noRoles.hasPermission(confirm, now));
        assertFalse(noRoles.hasPermission(seller, now));
        assertFalse(noRoles.hasPermission(qualification, now));
        assertFalse(noRoles.hasPermission(registration, now));
        var granted = service.calculate(new AuthorizationFacts(user(true), registered,
                List.of(grant(1, true, false, true, null, null, Set.of(invite)))), now);
        assertTrue(granted.hasPermission(invite, now));
        assertFalse(granted.hasPermission(receive, now));
        assertFalse(granted.hasPermission(confirm, now));
        assertFalse(granted.hasPermission(seller, now));
        assertFalse(granted.hasPermission(qualification, now));
        assertFalse(granted.hasPermission(registration, now));
    }

    @Test
    void shadowRoleProjectionShowsAdministratorMigrationGapWithoutChangingLiveSnapshot() {
        var facts = new AuthorizationFacts(user(true), catalog,
                List.of(grant(1, true, false, true, null, now.plusSeconds(30), Set.of("listing.read.all"))));
        var live = service.calculate(facts, now);
        var shadow = service.roleProjection(facts, now);
        assertEquals(List.of("auth.users.manage", "listing.read.all"), live.permissions());
        assertEquals(List.of("listing.read.all"), shadow.permissions());
        assertEquals(now.plusSeconds(30), shadow.grantDeadline());
        assertFalse(shadow.permissions().contains("auth.users.manage"));
        assertEquals(List.of(), service.roleProjection(new AuthorizationFacts(user(true), catalog, List.of()), now).permissions());
        assertTrue(service.calculate(facts, now).businessAdmin());
    }

    @Test
    void shadowProjectionHonorsFutureStartsAndRejectsInactiveUsers() {
        var facts = new AuthorizationFacts(user(true), catalog,
                List.of(grant(1, true, false, true, now.plusSeconds(10), null, Set.of("auth.users.manage"))));
        assertEquals(now.plusSeconds(10), service.roleProjection(facts, now).grantDeadline());
        assertTrue(service.roleProjection(facts, now).permissions().isEmpty());
        assertEquals(List.of("auth.users.manage"), service.roleProjection(facts, now.plusSeconds(10)).permissions());
        var disabled = new AuthorizationFacts.User(7, false, false, true, 1, 1, "DISABLED");
        assertTrue(service.roleProjection(new AuthorizationFacts(disabled, catalog, facts.grants()), now).permissions().isEmpty());
    }

    @Test
    void roleNamedAdminDoesNotSetBusinessAdministratorOrSelfElevate() {
        var result = calculate(user(false), List.of(new AuthorizationFacts.RoleGrant(1, "ADMIN", true,
                false, true, null, null, Set.of("listing.read", "invented.manage"))));
        assertFalse(result.businessAdmin());
        assertFalse(result.hasPermission("auth.users.manage", now));
        assertEquals(List.of("listing.read"), result.permissions());
        assertTrue(result.hasPermission("listing.read", now));
    }

    @Test
    void roleOnlyListingReviewerHasExactActionsButIsNotAPlatformAdministrator() {
        String read = "listing.transfer.evidence.review.read";
        String complete = "listing.transfer.complete";
        var registry = List.of(new AuthorizationFacts.Permission(read, "listing", "transfer.evidence.review.read", true, 1),
                new AuthorizationFacts.Permission(complete, "listing", "transfer.complete", true, 1),
                new AuthorizationFacts.Permission("auth.users.manage", "auth", "users.manage", true, 1));
        var scopedRole = new AuthorizationFacts.RoleGrant(1, "PILOT_TRANSFER_REVIEWER", true,
                false, true, null, now.plusSeconds(60), Set.of(read, complete));
        var result = service.calculate(new AuthorizationFacts(user(false), registry, List.of(scopedRole),
                java.util.Map.of(), true), now);
        assertTrue(result.hasPermission(read, now));
        assertTrue(result.hasPermission(complete, now));
        assertFalse(result.hasPermission("auth.users.manage", now));
        assertFalse(result.businessAdmin(), "Listing's current admin gate is not conferred by a scoped reviewer role");
        assertFalse(result.hasPermission(complete, now.plusSeconds(60)));
    }

    @Test
    void inactiveDeletedOrUnverifiedStateUsersHaveNoPermissionEvenAsAdmin() {
        for (var user : List.of(new AuthorizationFacts.User(7, false, false, true, 1, 1, "DISABLED"),
                new AuthorizationFacts.User(7, true, true, true, 1, 1, "ACTIVE"),
                new AuthorizationFacts.User(7, true, false, true, 1, 1, "UNKNOWN"))) {
            var result = calculate(user, List.of());
            assertFalse(result.businessAdmin());
            assertTrue(result.permissions().isEmpty());
        }
    }

    @Test
    void deadlineFailsClosedAtBoundaryAndFutureStartIsAChangePoint() {
        var result = calculate(user(false), List.of(grant(1, true, false, true, now, now.plusSeconds(30),
                Set.of("listing.read.all")), grant(2, true, false, true, now.plusSeconds(10), null,
                Set.of("auth.users.manage"))));
        assertEquals(now.plusSeconds(10), result.grantDeadline());
        assertTrue(result.hasPermission("listing.read.all", now.plusSeconds(9)));
        assertFalse(result.hasPermission("listing.read.all", now.plusSeconds(10)));
        assertFalse(result.hasPermission("auth.users.manage", now));
    }

    @Test
    void rebuildSameVersionBeforeChangePointHasStableContent() {
        var facts = new AuthorizationFacts(user(false), catalog,
                List.of(grant(1, true, false, true, null, now.plusSeconds(90), Set.of("listing.read.all"))));
        assertEquals(service.calculate(facts, now), service.calculate(facts, now.plusSeconds(10)));
        assertEquals(4, service.calculate(facts, now).catalogVersion());
    }

    @Test
    void handoffConfigReviewAndFinalizeRequireSeparateExplicitGrantsInBothAdminModes() {
        var operations = List.of(HandoffFinalizeScopeMaintenance.CONFIG, HandoffFinalizeScopeMaintenance.REVIEW,
                com.bkanent.common.authz.MarketingHandoffOperations.FINALIZE);
        var registered = new java.util.ArrayList<>(catalog);
        for (String operation : operations) {
            int split = operation.indexOf('.');
            registered.add(new AuthorizationFacts.Permission(operation, operation.substring(0, split),
                    operation.substring(split + 1), true, 9));
        }
        var ordinaryAdmin = new AuthorizationFacts.RoleGrant(101, "PLATFORM_ADMIN", true, false, true,
                null, null, Set.of("auth.users.manage"));

        for (boolean roleOnly : List.of(false, true)) {
            // 仅登记权限点不能赋权，普通管理员不自动获得交接专项权限。
            var withoutSpecialGrant = service.calculate(new AuthorizationFacts(user(true), registered,
                    List.of(ordinaryAdmin), java.util.Map.of(), roleOnly), now);
            assertTrue(withoutSpecialGrant.businessAdmin());
            assertTrue(withoutSpecialGrant.hasPermission("auth.users.manage", now));
            for (String operation : operations) {
                assertFalse(withoutSpecialGrant.hasPermission(operation, now), operation);
                assertTrue(EffectivePermissionService.requiresExplicitGrant(operation), operation);
            }

            // 显式授权只覆盖当前动作；到期或按新权限版本重算后不可沿用。
            for (String operation : operations) {
                var explicit = grant(102, true, false, true, null, now.plusSeconds(10), Set.of(operation));
                var active = service.calculate(new AuthorizationFacts(user(true), registered,
                        List.of(ordinaryAdmin, explicit), java.util.Map.of(), roleOnly), now);
                for (String candidate : operations) {
                    assertEquals(operation.equals(candidate), active.hasPermission(candidate, now), candidate);
                }
                assertFalse(active.hasPermission(operation, now.plusSeconds(10)));
                var revisedUser = new AuthorizationFacts.User(7, true, false, true, 2, 1, "ACTIVE");
                var revoked = service.calculate(new AuthorizationFacts(revisedUser, registered,
                        List.of(ordinaryAdmin), java.util.Map.of(), roleOnly), now.plusSeconds(1));
                assertEquals(2L, revoked.permissionRevision());
                assertFalse(revoked.hasPermission(operation, now.plusSeconds(1)), operation);
                assertTrue(revoked.hasPermission("auth.users.manage", now.plusSeconds(1)));
            }
        }
    }

    private EffectivePermissionService.Snapshot calculate(AuthorizationFacts.User user,
                                                         List<AuthorizationFacts.RoleGrant> grants) {
        return service.calculate(new AuthorizationFacts(user, catalog, grants), now);
    }

    private AuthorizationFacts.User user(boolean admin) {
        return new AuthorizationFacts.User(7, true, false, admin, 1, 1, "ACTIVE");
    }

    private AuthorizationFacts.RoleGrant grant(long role, boolean active, boolean deleted, boolean grantActive,
                                               Instant from, Instant until, Set<String> codes) {
        return new AuthorizationFacts.RoleGrant(role, "ROLE" + role, active, deleted, grantActive, from, until, codes);
    }
}
