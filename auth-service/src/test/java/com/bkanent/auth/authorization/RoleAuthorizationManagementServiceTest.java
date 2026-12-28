package com.bkanent.auth.authorization;

import com.bkanent.auth.config.AuthTokenProperties;
import com.bkanent.auth.entity.UserAccountEntity;
import com.bkanent.auth.service.AuthTokenService;
import com.bkanent.auth.service.InMemoryTokenRevocationStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RoleAuthorizationManagementServiceTest {
    private AuthorizationRepositoryTest fixture;
    private RoleAuthorizationManagementService service;
    private AuthTokenService tokens;
    private String admin;
    private String ordinary;
    private final Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);

    @BeforeEach
    void setup() throws Exception {
        fixture = new AuthorizationRepositoryTest(); fixture.setup();
        fixture.jdbc.update("INSERT INTO auth_permission VALUES ('auth.roles.manage','auth','roles.manage',1,4,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        fixture.jdbc.update("INSERT INTO auth_permission VALUES ('auth.business-identity.manage','auth','business-identity.manage',1,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        var properties = new AuthTokenProperties(); properties.setSecret("management-unit-test-secret");
        tokens = new AuthTokenService(properties,new InMemoryTokenRevocationStore()); tokens.initialize();
        service = new RoleAuthorizationManagementService(tokens,fixture.repository,Clock.fixed(now,ZoneOffset.UTC));
        admin = tokens.issueAccessToken(account(3)); ordinary = tokens.issueAccessToken(account(1));
    }

    @Test
    void signedTokenCurrentAccountAndExplicitPermissionAreRequired() {
        status(HttpStatus.UNAUTHORIZED, () -> service.roles("mock-3"));
        status(HttpStatus.UNAUTHORIZED, () -> service.roles(tokens.issueRefreshToken(account(3))));
        status(HttpStatus.FORBIDDEN, () -> service.createRole(ordinary,definition("USER",List.of("listing.read"))));
        assertEquals(4,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_role",Integer.class));
        tokens.revoke(admin);
        status(HttpStatus.UNAUTHORIZED, () -> service.roles(admin));
        assertEquals(0,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_audit",Integer.class));
    }

    @Test
    void managementPermissionAloneCannotGrantRolesOrReadAuthorizationAdministration() {
        fixture.jdbc.update("INSERT INTO auth_role_permission(role_id,permission_code) VALUES (20,'auth.roles.manage')");
        fixture.jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES (1,20,1)");

        status(HttpStatus.FORBIDDEN, () -> service.roles(ordinary));
        status(HttpStatus.FORBIDDEN, () -> service.replaceUserRoles(ordinary, 2, List.of()));
        assertEquals(0, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_user_role WHERE user_id=2", Integer.class));
        assertEquals(0, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_audit", Integer.class));
    }

    @Test
    void inactiveDeletedOrMissingStateAdminCannotManage() {
        fixture.jdbc.update("UPDATE user_account SET account_status='DISABLED' WHERE id=3");
        status(HttpStatus.UNAUTHORIZED, () -> service.catalog(admin));
        fixture.jdbc.update("UPDATE user_account SET account_status='ACTIVE',deleted=1 WHERE id=3");
        status(HttpStatus.UNAUTHORIZED, () -> service.roles(admin));
        fixture.jdbc.update("UPDATE user_account SET deleted=0 WHERE id=3");
        fixture.jdbc.update("DELETE FROM auth_user_authorization_state WHERE user_id=3");
        status(HttpStatus.UNAUTHORIZED, () -> service.roles(admin));
    }

    @Test
    void crudRoleUsesExactCatalogAndWritesAuditOutbox() {
        var created = service.createRole(admin,definition("NEW_ROLE",List.of("listing.read")));
        assertNotNull(created.eventId()); assertFalse(created.publicationConfirmed());
        long id = created.targetId();
        fixture.jdbc.update("INSERT INTO auth_user_role(user_id,role_id) VALUES (1,?)",id);
        var updated = service.updateRole(admin,id,definition("NEW_ROLE",List.of("auth.users.manage")));
        assertEquals(1,updated.versions().size());
        assertTrue(fixture.repository.snapshot(1,now).orElseThrow().hasPermission("auth.users.manage",now));
        service.deleteRole(admin,id);
        assertTrue(fixture.repository.snapshot(1,now).orElseThrow().permissions().isEmpty());
        assertEquals(3,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_audit",Integer.class));
        assertEquals(3,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_outbox",Integer.class));
        status(HttpStatus.NOT_FOUND, () -> service.updateRole(admin,id,definition("NEW_ROLE",List.of())));
    }

    @Test
    void classifyingRoleDoesNotGrantAdministratorOrAdditionalPermissions() {
        fixture.jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES (1,20,1)");
        var before = fixture.repository.snapshot(1, now).orElseThrow();
        var changed = service.setRoleType(admin, 20, "MANAGEMENT");
        var after = fixture.repository.snapshot(1, now).orElseThrow();
        assertEquals(before.permissions(), after.permissions());
        assertFalse(after.businessAdmin());
        assertEquals(before.permissionRevision() + 1, after.permissionRevision());
        assertEquals("MANAGEMENT", service.roles(admin).stream().filter(role -> role.id() == 20).findFirst().orElseThrow().roleType());
        assertNotNull(changed.eventId());
        assertEquals(1, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_audit WHERE action='ROLE_TYPE_CHANGED'", Integer.class));
        assertNull(service.setRoleType(admin, 20, "MANAGEMENT").eventId());
        status(HttpStatus.BAD_REQUEST, () -> service.setRoleType(admin, 20, null));
        status(HttpStatus.FORBIDDEN, () -> service.setRoleType(ordinary, 20, "JOB"));
    }

    @Test
    void preparedAdministratorRoleCannotBeModifiedOrAssignedViaGeneralApis() {
        fixture.jdbc.update("INSERT INTO auth_role(id,role_code,role_name,active,assignable,deleted,role_type) "
                + "VALUES (50,'PLATFORM_ADMIN','平台管理员',1,1,0,'MANAGEMENT')");
        status(HttpStatus.FORBIDDEN, () -> service.createRole(admin, definition("PLATFORM_ADMIN", List.of())));
        status(HttpStatus.FORBIDDEN, () -> service.updateRole(admin, 50, definition("PLATFORM_ADMIN", List.of())));
        status(HttpStatus.FORBIDDEN, () -> service.deleteRole(admin, 50));
        status(HttpStatus.FORBIDDEN, () -> service.setRoleType(admin, 50, "JOB"));
        status(HttpStatus.FORBIDDEN, () -> service.replaceUserRoles(admin, 1,
                List.of(new RoleAuthorizationManagementService.UserRoleGrant(50, null, null))));
        assertEquals(0, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_user_role WHERE role_id=50", Integer.class));
        assertEquals(1, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_role WHERE id=50 AND active=1 AND deleted=0", Integer.class));
    }

    @Test
    void unknownWildcardDisabledDuplicateAndImmutableRoleCodeRejectedBeforeWrites() {
        for (String code : List.of("invented.manage","agent.workflow.invoke.evil","listing.read ","disabled.read","LISTING.READ","*.read"))
            status(HttpStatus.BAD_REQUEST, () -> service.createRole(admin,definition("NEW",List.of(code))));
        status(HttpStatus.BAD_REQUEST, () -> service.createRole(admin,definition("NEW",List.of("listing.read","listing.read"))));
        status(HttpStatus.BAD_REQUEST, () -> service.updateRole(admin,10,definition("CHANGED",List.of("listing.read"))));
        status(HttpStatus.NOT_FOUND, () -> service.deleteRole(admin,999));
        assertEquals(0,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_outbox",Integer.class));
    }

    @Test
    void fullUserGrantReplaceValidatesAllBeforeMutationAndIndependentAdminFlag() {
        var result = service.replaceUserRoles(admin,1,List.of(new RoleAuthorizationManagementService.UserRoleGrant(20,now,now.plusSeconds(30))));
        assertEquals(2,result.versions().get(0).permissionRevision());
        assertEquals(1,service.userRoles(admin,1).size());
        assertTrue(fixture.repository.snapshot(1,now).orElseThrow().hasPermission("auth.users.manage",now));
        assertFalse(fixture.repository.snapshot(1,now).orElseThrow().businessAdmin());
        status(HttpStatus.BAD_REQUEST, () -> service.replaceUserRoles(admin,1,List.of(
                new RoleAuthorizationManagementService.UserRoleGrant(20,null,null),new RoleAuthorizationManagementService.UserRoleGrant(30,null,null))));
        status(HttpStatus.BAD_REQUEST, () -> service.replaceUserRoles(admin,1,List.of(new RoleAuthorizationManagementService.UserRoleGrant(20,now.plusSeconds(5),now))));
        status(HttpStatus.BAD_REQUEST, () -> service.replaceUserRoles(admin,1,List.of(new RoleAuthorizationManagementService.UserRoleGrant(20,null,now))));
        status(HttpStatus.NOT_FOUND, () -> service.replaceUserRoles(admin,1,List.of(new RoleAuthorizationManagementService.UserRoleGrant(999,null,null))));
        assertEquals(1,service.userRoles(admin,1).size());
        assertEquals(2,fixture.repository.currentVersion(1).orElseThrow().permissionRevision());
        service.replaceUserRoles(admin,1,List.of());
        assertTrue(fixture.repository.snapshot(1,now).orElseThrow().permissions().isEmpty());
    }

    @Test
    void legacyAdministratorCannotBeGrantedThroughCompatibilityApiAndLastRoleAdminRemains() {
        service.replaceUserRoles(admin,1,List.of(new RoleAuthorizationManagementService.UserRoleGrant(20,null,null)));
        status(HttpStatus.FORBIDDEN, () -> service.setBusinessAdmin(ordinary,1,true));
        status(HttpStatus.FORBIDDEN, () -> service.setBusinessAdmin(admin,3,false));
        status(HttpStatus.CONFLICT, () -> service.setBusinessAdmin(admin,2,true));

        prepareAdministratorRole();
        service.setPlatformAdministrator(admin,2,true);
        service.setPlatformAdministrator(admin,3,true);
        service.setPlatformAdministrator(admin,2,false);
        status(HttpStatus.CONFLICT, () -> service.setPlatformAdministrator(admin,3,false));
        assertEquals(0,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM user_account WHERE business_admin=1",Integer.class));
        assertTrue(fixture.repository.snapshot(3,now).orElseThrow().businessAdmin());
        assertFalse(fixture.repository.snapshot(2,now).orElseThrow().businessAdmin());
    }

    @Test
    void revokingLegacyAdministratorAlsoRevokesPreparedAdministratorRoleAtomically() {
        fixture.jdbc.update("INSERT INTO auth_role(id,role_code,role_name,active,assignable,deleted,role_type) "
                + "VALUES (50,'PLATFORM_ADMIN','平台管理员',1,0,0,'MANAGEMENT')");
        fixture.jdbc.update("INSERT INTO auth_role_permission(role_id,permission_code) VALUES (50,'auth.users.manage'),(50,'auth.roles.manage')");
        fixture.jdbc.update("UPDATE user_account SET business_admin=1 WHERE id=2");
        fixture.jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES (2,50,1)");
        assertTrue(fixture.repository.snapshot(2, now).orElseThrow().businessAdmin());
        var result = service.setBusinessAdmin(admin, 2, false);
        var after = fixture.repository.snapshot(2, now).orElseThrow();
        assertFalse(after.businessAdmin());
        assertFalse(after.hasPermission("auth.users.manage", now));
        assertFalse(after.hasPermission("auth.roles.manage", now));
        assertEquals(0, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_user_role WHERE user_id=2 AND role_id=50", Integer.class));
        assertEquals(1, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_audit WHERE action='BUSINESS_ADMIN_CHANGED' AND event_id=?", Integer.class, result.eventId()));
    }

    @Test
    void administratorRevocationRestoresFlagAndPreparedRoleWhenAuditFails() {
        fixture.jdbc.update("INSERT INTO auth_role(id,role_code,role_name,active,assignable,deleted,role_type) "
                + "VALUES (50,'PLATFORM_ADMIN','平台管理员',1,0,0,'MANAGEMENT')");
        fixture.jdbc.update("UPDATE user_account SET business_admin=1 WHERE id=2");
        fixture.jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES (2,50,1)");
        long revision = fixture.repository.currentVersion(2).orElseThrow().permissionRevision();
        fixture.jdbc.execute("DROP TABLE auth_authorization_audit");
        assertThrows(org.springframework.dao.DataAccessException.class, () -> service.setBusinessAdmin(admin, 2, false));
        assertEquals(1, fixture.jdbc.queryForObject("SELECT business_admin FROM user_account WHERE id=2", Integer.class));
        assertEquals(1, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_user_role WHERE user_id=2 AND role_id=50", Integer.class));
        assertEquals(revision, fixture.repository.currentVersion(2).orElseThrow().permissionRevision());
    }

    @Test
    void administratorMigrationIsPermissionEquivalentAndCannotRemoveTheLastAdministrator() {
        fixture.jdbc.update("INSERT INTO auth_role(id,role_code,role_name,active,assignable,deleted,role_type) "
                + "VALUES (50,'PLATFORM_ADMIN','平台管理员',1,0,0,'MANAGEMENT')");
        List<String> catalog = service.catalog(admin).stream().filter(AuthorizationFacts.Permission::active)
                .map(AuthorizationFacts.Permission::code)
                .filter(code -> !EffectivePermissionService.requiresExplicitGrant(code)).toList();
        service.updatePreparedAdministratorPermissions(admin, catalog);

        var migrated = service.setPlatformAdministrator(admin, 3, true);
        var snapshot = fixture.repository.snapshot(3, now).orElseThrow();
        assertEquals(0, fixture.jdbc.queryForObject("SELECT business_admin FROM user_account WHERE id=3", Integer.class));
        assertTrue(snapshot.businessAdmin());
        assertEquals(new java.util.TreeSet<>(catalog), new java.util.TreeSet<>(snapshot.permissions()));
        assertNotNull(migrated.eventId());
        status(HttpStatus.CONFLICT, () -> service.setPlatformAdministrator(admin, 3, false));

        service.setPlatformAdministrator(admin, 2, true);
        service.setPlatformAdministrator(admin, 3, false);
        assertFalse(fixture.repository.snapshot(3, now).orElseThrow().businessAdmin());
        String secondAdmin = tokens.issueAccessToken(account(2));
        status(HttpStatus.CONFLICT, () -> service.setPlatformAdministrator(secondAdmin, 2, false));
    }

    @Test
    void globalRoleOnlyCutoverWaitsForLegacyAdminsAndPermissionParity() {
        fixture.jdbc.update("INSERT INTO auth_role(id,role_code,role_name,active,assignable,deleted,role_type) "
                + "VALUES (50,'PLATFORM_ADMIN','平台管理员',1,0,0,'MANAGEMENT')");
        status(HttpStatus.CONFLICT, () -> service.enableRoleOnlyMode(admin));
        List<String> catalog = service.catalog(admin).stream().filter(AuthorizationFacts.Permission::active)
                .map(AuthorizationFacts.Permission::code)
                .filter(code -> !EffectivePermissionService.requiresExplicitGrant(code)).toList();
        service.updatePreparedAdministratorPermissions(admin, catalog);
        service.setPlatformAdministrator(admin, 3, true);
        var result = service.enableRoleOnlyMode(admin);
        assertNotNull(result.eventId());
        assertEquals(1, fixture.jdbc.queryForObject(
                "SELECT role_only_mode FROM auth_authorization_policy WHERE policy_id=1", Integer.class));
        assertTrue(fixture.repository.snapshot(3, now).orElseThrow().businessAdmin());
        assertEquals(0, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM user_account WHERE business_admin=1 "
                + "AND deleted=0 AND account_status='ACTIVE'", Integer.class));
        assertNull(service.enableRoleOnlyMode(admin).eventId());
    }

    @Test
    void offlineCutoverPreservesExactLegacyPermissionsAndNeverPromotesADedicatedTemporaryGrant() {
        String specialty = "marketing.campaign.rights.review";
        fixture.jdbc.update("INSERT INTO auth_permission VALUES (?,'marketing','campaign.rights.review',1,8,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)", specialty);
        fixture.jdbc.update("INSERT INTO auth_role(id,role_code,role_name,active,assignable,deleted,role_type) "
                + "VALUES (50,'PLATFORM_ADMIN','平台管理员',1,0,0,'MANAGEMENT')");
        fixture.jdbc.update("INSERT INTO auth_role_permission(role_id,permission_code) VALUES (20,?)", specialty);
        fixture.jdbc.update("INSERT INTO auth_user_role(user_id,role_id,valid_until,active) VALUES (3,20,?,1)",
                java.sql.Timestamp.from(now.plusSeconds(1000)));
        var before = fixture.repository.snapshot(3, now).orElseThrow();
        assertTrue(before.permissions().contains(specialty));
        var expectedShared = before.permissions().stream().filter(code -> !EffectivePermissionService.requiresExplicitGrant(code)).toList();
        var offline = new AuthRoleCutoverOffline(fixture.repository, service, new com.fasterxml.jackson.databind.ObjectMapper());
        var plan = offline.execute(new AuthRoleCutoverOffline.Command("plan",admin,null,null));
        assertEquals(java.util.Set.copyOf(expectedShared), plan.get("proposedStandingRolePermissions"));
        status(HttpStatus.FORBIDDEN, () -> offline.execute(new AuthRoleCutoverOffline.Command("plan",ordinary,null,null)));
        status(HttpStatus.CONFLICT, () -> offline.execute(
                new AuthRoleCutoverOffline.Command("apply",admin,List.of(3L),before.permissions())));
        assertEquals(0,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_role_permission WHERE role_id=50",Integer.class));
        var omitted = expectedShared.stream().filter(code -> !code.equals("auth.business-identity.manage")).toList();
        status(HttpStatus.CONFLICT, () -> offline.execute(
                new AuthRoleCutoverOffline.Command("apply",admin,List.of(3L),omitted)));
        assertFalse(fixture.repository.roleOnlyMode());
        assertEquals(before.permissions(), fixture.repository.snapshot(3, now).orElseThrow().permissions());
        assertEquals(0,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_outbox",Integer.class));

        var migrated = offline.execute(new AuthRoleCutoverOffline.Command("apply",admin,List.of(3L),expectedShared));
        assertEquals(true,migrated.get("roleOnly"));
        assertNotNull(migrated.get("eventId"));
        assertEquals(before.permissions(), fixture.repository.snapshot(3, now).orElseThrow().permissions());
        assertFalse(fixture.repository.snapshot(3, now.plusSeconds(1000)).orElseThrow().permissions().contains(specialty));
        assertEquals(0,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_role_permission WHERE role_id=50 AND permission_code=?",Integer.class,specialty));
        assertEquals(1,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_audit WHERE action='AUTHZ_ROLE_ONLY_MODE_ENABLED'",Integer.class));
        assertEquals(1,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_outbox WHERE reason='AUTHZ_ROLE_ONLY_MODE_ENABLED'",Integer.class));
    }

    @Test
    void pureRoleAdministratorsOnlyGainNewPermissionWhenTheirRoleIsExplicitlyChanged() {
        prepareAdministratorRole();
        service.setPlatformAdministrator(admin,3,true);
        service.enableRoleOnlyMode(admin);
        service.setPlatformAdministrator(admin,2,true);
        fixture.jdbc.update("UPDATE user_account SET business_admin=1 WHERE id=1");
        String newPermission = "authz-cutover-fixture.new-permission";
        fixture.repository.mutatePermission(newPermission, "TEST_WRITE_CATALOG", jdbc -> jdbc.update(
                "INSERT INTO auth_permission VALUES (?,'fixture','new-permission',1,10,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)", newPermission));
        assertFalse(fixture.repository.snapshot(1,now).orElseThrow().businessAdmin());
        assertFalse(fixture.repository.snapshot(2,now).orElseThrow().hasPermission(newPermission,now));
        assertFalse(fixture.repository.snapshot(3,now).orElseThrow().hasPermission(newPermission,now));
        status(HttpStatus.FORBIDDEN, () -> service.roles(ordinary));
        var current = service.roles(admin).stream().filter(r -> "PLATFORM_ADMIN".equals(r.code())).findFirst().orElseThrow();
        var codes = new java.util.ArrayList<>(current.permissionCodes());
        codes.add(newPermission);
        service.updatePreparedAdministratorPermissions(admin,codes);
        assertTrue(fixture.repository.snapshot(2,now).orElseThrow().hasPermission(newPermission,now));
        assertTrue(fixture.repository.snapshot(3,now).orElseThrow().hasPermission(newPermission,now));
        assertFalse(fixture.repository.snapshot(1,now).orElseThrow().hasPermission(newPermission,now));
        status(HttpStatus.CONFLICT, () -> service.setBusinessAdmin(admin,1,false));
        service.setPlatformAdministrator(admin,2,false);
        status(HttpStatus.CONFLICT, () -> service.setPlatformAdministrator(admin,3,false));
    }

    @Test
    void brokerIdentityIsExplicitUniqueAuditedAndVersionsAffectedUser() {
        var first = service.setBrokerIdentity(admin, 1, 8101L, "+12025550141");
        assertEquals(2, first.versions().get(0).permissionRevision());
        assertEquals(java.util.Map.of("BROKER", 8101L), fixture.repository.snapshot(1, now).orElseThrow().businessIdentities());
        assertEquals(List.of(new RoleAuthorizationManagementService.BusinessIdentity("BROKER", 8101L)),
                service.businessIdentities(admin, 1));
        assertEquals(first.eventId(), fixture.jdbc.queryForObject(
                "SELECT event_id FROM auth_authorization_audit WHERE action='BROKER_IDENTITY_ASSIGNED'", String.class));
        status(HttpStatus.CONFLICT, () -> service.setBrokerIdentity(admin, 2, 8101L, "+12025550142"));
        assertEquals(1, fixture.repository.currentVersion(2).orElseThrow().permissionRevision());
        assertEquals(0, service.setBrokerIdentity(admin, 1, 8101L).versions().size());
        var changed = service.setBrokerIdentity(admin, 1, 8102L);
        assertEquals(3, changed.versions().get(0).permissionRevision());
        assertEquals(2, fixture.jdbc.queryForObject(
                "SELECT COUNT(*) FROM auth_authorization_audit WHERE event_id=?", Integer.class, changed.eventId()));
        status(HttpStatus.FORBIDDEN, () -> service.setBrokerIdentity(ordinary, 2, 8103L));
    }

    @Test
    void brokerMobileRequiredOnNewBindingUniqueByNormalizedValueAndReleasedOnlyOnUnbind() throws Exception {
        fixture.jdbc.update("INSERT INTO auth_role_permission(role_id,permission_code) VALUES (20,'auth.business-identity.manage')");
        fixture.jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(3,20,1)");
        status(HttpStatus.BAD_REQUEST, () -> service.setBrokerIdentity(admin,1,8101L));
        status(HttpStatus.BAD_REQUEST, () -> service.setBrokerIdentity(admin,1,8101L,""));
        status(HttpStatus.FORBIDDEN, () -> service.setBrokerIdentity(ordinary,1,8101L,"+12025550141"));
        var first=service.setBrokerIdentity(admin,1,8101L,"+1 (202) 555-0141");
        assertEquals("+12025550141",service.brokerMobile(admin,1).mobile());
        assertNull(service.setBrokerIdentity(admin,1,8101L,"+12025550141").eventId());
        status(HttpStatus.CONFLICT, () -> service.setBrokerIdentity(admin,2,8102L,"+12025550141"));
        assertNull(service.brokerMobile(admin,2).brokerId());
        service.setBrokerIdentity(admin,1,8103L);
        assertEquals("+12025550141",service.brokerMobile(admin,1).mobile());
        var changed=service.setBrokerIdentity(admin,1,8103L,"+12025550142");
        assertNotNull(changed.eventId());
        service.setBrokerIdentity(admin,2,8102L,"+12025550141");
        service.setBrokerIdentity(admin,1,null);
        assertNull(service.brokerMobile(admin,1).mobile());
        assertNull(service.brokerMobile(admin,1).brokerId());
        service.setBrokerIdentity(admin,1,8104L,"+12025550142");
        assertEquals(5,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_broker_mobile_history",Integer.class));
        assertEquals(2,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_broker_mobile",Integer.class));
        assertEquals(1,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_broker_mobile_history WHERE event_id=? AND operator_user_id=3",Integer.class,first.eventId()));
        assertEquals(1,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_broker_mobile_history WHERE event_id=? AND mobile_before IS NOT NULL AND mobile_after IS NOT NULL",Integer.class,changed.eventId()));
        status(HttpStatus.FORBIDDEN, () -> service.brokerMobile(ordinary,1));
    }

    @Test
    void concurrentBrokerMobileBindingAndAuditFailureDoNotCreatePartialState() throws Exception {
        fixture.jdbc.update("INSERT INTO auth_role_permission(role_id,permission_code) VALUES (20,'auth.business-identity.manage')");
        fixture.jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(3,20,1)");
        var start=new java.util.concurrent.CyclicBarrier(2);
        var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<Integer> one=()->{start.await(5,java.util.concurrent.TimeUnit.SECONDS);
                try {service.setBrokerIdentity(admin,1,8101L,"+12025550143"); return 200;}
                catch(ResponseStatusException e){return e.getStatusCode().value();}};
            java.util.concurrent.Callable<Integer> two=()->{start.await(5,java.util.concurrent.TimeUnit.SECONDS);
                try {service.setBrokerIdentity(admin,2,8102L,"+1 202-555-0143"); return 200;}
                catch(ResponseStatusException e){return e.getStatusCode().value();}};
            var a=pool.submit(one);var b=pool.submit(two);
            assertEquals(List.of(200,409),java.util.stream.Stream.of(a.get(12,java.util.concurrent.TimeUnit.SECONDS),
                    b.get(12,java.util.concurrent.TimeUnit.SECONDS)).sorted().toList());
        } finally {pool.shutdownNow();}
        assertEquals(1,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_broker_mobile",Integer.class));
        long winner=fixture.jdbc.queryForObject("SELECT user_id FROM auth_broker_mobile",Long.class);
        Long broker=service.brokerMobile(admin,winner).brokerId();
        fixture.jdbc.execute("ALTER TABLE auth_broker_mobile_history ADD CONSTRAINT test_mobile_history_failure CHECK (mobile_after<> '+12025550144')");
        long revision=fixture.repository.currentVersion(winner).orElseThrow().permissionRevision();
        assertThrows(org.springframework.dao.DataAccessException.class,()->service.setBrokerIdentity(admin,winner,broker,"+12025550144"));
        assertEquals("+12025550143",service.brokerMobile(admin,winner).mobile());
        assertEquals(revision,fixture.repository.currentVersion(winner).orElseThrow().permissionRevision());
        assertEquals(1,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_broker_mobile_history",Integer.class));
    }

    @Test
    void brokerHistoryNeverBackfillsLegacyAndRollsBackTheWholeChange() {
        fixture.jdbc.update("INSERT INTO auth_user_business_identity VALUES (1,'BROKER',8111)");
        assertEquals(0, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_broker_identity_history", Integer.class));
        var replaced = service.setBrokerIdentity(admin, 1, 8112L);
        assertEquals("REPLACE",fixture.jdbc.queryForObject(
                "SELECT action_code FROM auth_broker_identity_history WHERE event_id=?", String.class,replaced.eventId()));
        assertNull(fixture.jdbc.queryForObject("SELECT subject_company_id FROM auth_broker_identity_history", Long.class));
        assertEquals(8111L,fixture.jdbc.queryForObject("SELECT broker_before FROM auth_broker_identity_history", Long.class));
        assertNull(service.setBrokerIdentity(admin, 1, 8112L).eventId());
        fixture.jdbc.execute("ALTER TABLE auth_broker_identity_history ADD CONSTRAINT test_history_failure CHECK (broker_after<>8113)");
        assertThrows(org.springframework.dao.DataAccessException.class, () -> service.setBrokerIdentity(admin,1,8113L));
        assertEquals(8112L,fixture.repository.snapshot(1,now).orElseThrow().businessIdentities().get("BROKER"));
        assertEquals(2L,fixture.repository.currentVersion(1).orElseThrow().permissionRevision());
        assertEquals(1,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_outbox", Integer.class));
        assertEquals(2,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_audit", Integer.class));
        var revoked = service.setBrokerIdentity(admin,1,null);
        assertEquals("REVOKE",fixture.jdbc.queryForObject(
                "SELECT action_code FROM auth_broker_identity_history WHERE event_id=?",String.class,revoked.eventId()));
        assertNull(fixture.repository.snapshot(1,now).orElseThrow().businessIdentities().get("BROKER"));
    }

    @Test
    void storeIdentitySupportsSharedStoreAndRevocationWithVersionedAudit() {
        var first = service.setStoreIdentity(admin, 1, 23L);
        var second = service.setStoreIdentity(admin, 2, 23L);
        assertEquals(2, first.versions().get(0).permissionRevision());
        assertEquals(2, second.versions().get(0).permissionRevision());
        assertEquals(java.util.Map.of("STORE", 23L), fixture.repository.snapshot(1, now).orElseThrow().businessIdentities());
        assertEquals(java.util.Map.of("STORE", 23L), fixture.repository.snapshot(2, now).orElseThrow().businessIdentities());
        assertEquals(List.of(new RoleAuthorizationManagementService.BusinessIdentity("STORE", 23L)), service.businessIdentities(admin, 1));
        assertTrue(service.setStoreIdentity(admin, 1, 23L).versions().isEmpty());
        var revoked = service.setStoreIdentity(admin, 1, null);
        assertEquals(3, revoked.versions().get(0).permissionRevision());
        assertTrue(fixture.repository.snapshot(1, now).orElseThrow().businessIdentities().isEmpty());
        assertEquals(java.util.Map.of("STORE", 23L), fixture.repository.snapshot(2, now).orElseThrow().businessIdentities());
        status(HttpStatus.FORBIDDEN, () -> service.setStoreIdentity(ordinary, 2, 24L));
        status(HttpStatus.BAD_REQUEST, () -> service.setStoreIdentity(admin, 2, 0L));
        assertEquals(3, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_audit WHERE target_type='STORE'", Integer.class));
    }

    @Test
    void storeIdentityMutationRollsBackIfAuditFails() {
        fixture.jdbc.execute("DROP TABLE auth_authorization_audit");
        assertThrows(org.springframework.dao.DataAccessException.class, () -> service.setStoreIdentity(admin, 1, 23L));
        assertEquals(0, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_user_store_identity", Integer.class));
        assertEquals(1, fixture.repository.currentVersion(1).orElseThrow().permissionRevision());
        assertEquals(0, fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_outbox", Integer.class));
    }

    @Test
    void secondTokenParseInsideWriterRejectsRevocationRace() {
        AuthTokenService checked = spy(tokens);
        var principal = tokens.parse(admin);
        doReturn(principal).doReturn(null).when(checked).parse(admin);
        var guarded = new RoleAuthorizationManagementService(checked,fixture.repository,Clock.fixed(now,ZoneOffset.UTC));
        status(HttpStatus.UNAUTHORIZED, () -> guarded.createRole(admin,definition("RACE",List.of())));
        assertEquals(0,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_outbox",Integer.class));
    }

    @Test
    void authorizationWritesRollbackIfAuditFails() {
        fixture.jdbc.execute("DROP TABLE auth_authorization_audit");
        assertThrows(org.springframework.dao.DataAccessException.class, () -> service.createRole(admin,definition("ROLLBACK",List.of("listing.read"))));
        assertEquals(0,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_role WHERE role_code='ROLLBACK'",Integer.class));
        assertEquals(0,fixture.jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_outbox",Integer.class));
    }

    private RoleAuthorizationManagementService.RoleDefinition definition(String code,List<String> permissions) {
        return new RoleAuthorizationManagementService.RoleDefinition(code,"test",null,true,true,permissions);
    }
    private void prepareAdministratorRole() {
        fixture.jdbc.update("INSERT INTO auth_role(id,role_code,role_name,active,assignable,deleted,role_type) "
                + "VALUES (50,'PLATFORM_ADMIN','平台管理员',1,0,0,'MANAGEMENT')");
        List<String> catalog = service.catalog(admin).stream().filter(AuthorizationFacts.Permission::active)
                .map(AuthorizationFacts.Permission::code)
                .filter(code -> !EffectivePermissionService.requiresExplicitGrant(code)).toList();
        service.updatePreparedAdministratorPermissions(admin, catalog);
    }
    private UserAccountEntity account(long id) { var account=new UserAccountEntity(); account.setId(id); return account; }
    private void status(HttpStatus status,Runnable call) {
        assertEquals(status,assertThrows(ResponseStatusException.class,call::run).getStatusCode());
    }
}
