package com.bkanent.auth.authorization;

import static org.junit.jupiter.api.Assertions.*;

import com.bkanent.auth.config.AuthTokenProperties;
import com.bkanent.common.authz.*;
import com.bkanent.auth.entity.UserAccountEntity;
import com.bkanent.auth.service.AuthTokenService;
import com.bkanent.auth.service.InMemoryTokenRevocationStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

class WorkStoreMembershipHistoryTest {
    @org.junit.jupiter.api.Test
    void privateHandoffRequiresRealRecipientOperationNotJustMembershipOrReviewer() {
        var f=com.bkanent.common.authz.HrHandoffCompletionEvidence.Family.MARKETING_MATERIALS;
        assertThrows(com.bkanent.common.authz.AuthzException.class,
            ()->HrHandoffAuthorityConfiguration.requireHandledFamilies(java.util.Set.of(f),op->op.equals("marketing.handoff.finalize")));
        assertDoesNotThrow(()->HrHandoffAuthorityConfiguration.requireHandledFamilies(
            java.util.Set.of(f),"marketing.draft.write.own"::equals));
        var unknown=com.bkanent.common.authz.HrHandoffCompletionEvidence.Family.AGENT_UNKNOWN_RESULT;
        assertThrows(com.bkanent.common.authz.AuthzException.class,
            ()->HrHandoffAuthorityConfiguration.requireHandledFamilies(java.util.Set.of(f,unknown),op->true));
    }
    @Test
    void appointmentHandoffUsesOnlyExistingTwoPersonalGrants() {
        var family=HrHandoffCompletionEvidence.Family.LISTING_APPOINTMENTS_AND_OTHER_WORK;
        var covered=java.util.Set.of(family);
        var read="listing.viewing.appointment.read.own";
        var cancel="listing.viewing.appointment.cancel.own";
        assertFalse(AuthzOperationPolicy.allows("listing.read", java.util.List.of("listing.read"), java.util.List.of()));
        assertDoesNotThrow(()->HrHandoffAuthorityConfiguration.requireHandledFamilies(covered,java.util.Set.of(read,cancel)::contains));
        assertThrows(AuthzException.class,()->HrHandoffAuthorityConfiguration.requireHandledFamilies(covered,java.util.Set.of(read,"listing.read.all")::contains));
        assertThrows(AuthzException.class,()->HrHandoffAuthorityConfiguration.requireHandledFamilies(covered,java.util.Set.of(cancel,"listing.read.all")::contains));
    }
    @Test
    void sharedRecipientRuleRequiresOriginalListingReadAndBothAppointmentOperations() {
        // 仅核已知现行预约能力，不从角色名称或完整来源推导写权。
        var family=HrHandoffCompletionEvidence.Family.LISTING_APPOINTMENTS_AND_OTHER_WORK;
        var cut=new HrHandoffCompletionEvidence.FamilyCut(family,HrHandoffCompletionEvidence.digest("fixture-coverage"),
                java.util.List.of(new HrHandoffCompletionEvidence.Item(HrHandoffCompletionEvidence.digest("fixture-item"),HrHandoffCompletionEvidence.digest("fixture-revision"))));
        var actual=java.util.Set.of("listing.viewing.appointment.read.own","listing.viewing.appointment.cancel.own");
        assertDoesNotThrow(()->HrHandoffAuthorityConfiguration.requireRecipientOperations(null,java.util.List.of(cut),actual::contains,true));
        assertThrows(AuthzException.class,()->HrHandoffAuthorityConfiguration.requireRecipientOperations(null,java.util.List.of(cut),actual::contains,false));
        assertThrows(AuthzException.class,()->HrHandoffAuthorityConfiguration.requireRecipientOperations(null,java.util.List.of(cut),"listing.viewing.appointment.read.own"::equals,true));
    }
    private JdbcTemplate jdbc;
    private AuthorizationRepository repository;
    private OrganizationManagementService org;
    private ManualClock clock;
    private String admin;

    @BeforeEach void setup() throws Exception {
        var fixture = new AuthorizationRepositoryTest();
        fixture.setup();
        jdbc = fixture.jdbc;
        repository = new AuthorizationRepository(jdbc, new DataSourceTransactionManager(jdbc.getDataSource()), true);
        String migration = Files.readString(Path.of("../sql/migrations/20261215_auth_work_store_membership_event.sql"));
        jdbc.execute(migration.replace(" CHARACTER SET ascii COLLATE ascii_bin", "")
                .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", ""));
        jdbc.update("""
                INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id)
                VALUES (100,'CO','公司','COMPANY',NULL,NULL),(101,'A','甲店','STORE',100,501),
                   (102,'B','乙店','STORE',100,502),(103,'C','丙店','STORE',100,503),
                   (104,'D','未映射店','STORE',100,NULL)
                """);
        var properties = new AuthTokenProperties();
        properties.setSecret("isolated-organization-provenance-test-secret");
        var tokens = new AuthTokenService(properties, new InMemoryTokenRevocationStore());
        tokens.initialize();
        var account = new UserAccountEntity();
        account.setId(3L);
        admin = tokens.issueAccessToken(account);
        clock = new ManualClock(at("2026-12-15T09:00:00+08:00"));
        org = new OrganizationManagementService(tokens, repository, clock, true);
    }

    @Test void realMiddayAndSecondMoveFreezeBothSidesUnderTheActualSharedAuthEvent() {
        var start = clock.instant();
        var first = org.addPrimaryMember(admin, 101, 1);
        assertEquals(start, point(first.eventId(), "ADD_EFFECTIVE"));
        assertEquals(501L, repository.snapshot(1, start).orElseThrow().businessIdentities().get("STORE"));

        clock.set(at("2026-12-15T12:00:00+08:00"));
        var noon = org.movePrimaryMember(admin, 101, 1, 102);
        assertEquals(clock.instant(), point(noon.eventId(), "MOVE_OUT"));
        assertEquals(clock.instant(), point(noon.eventId(), "MOVE_IN"));
        assertEquals(List.of(501L, 502L), eventStoreIds(noon.eventId()));
        assertEquals(502L, repository.snapshot(1, clock.instant()).orElseThrow().businessIdentities().get("STORE"),
                "原任职留痕不会保留旧门店的实时权限");

        clock.set(at("2026-12-15T17:00:00+08:00"));
        var evening = org.movePrimaryMember(admin, 102, 1, 103);
        assertEquals(List.of(502L, 503L), eventStoreIds(evening.eventId()));
        assertEquals(clock.instant(), point(evening.eventId(), "MOVE_OUT"));

        clock.set(at("2026-12-16T00:00:00+08:00"));
        var end = org.endPrimaryMember(admin, 103, 1);
        assertEquals(clock.instant(), point(end.eventId(), "END"));
        assertNull(repository.snapshot(1, clock.instant()).orElseThrow().businessIdentities().get("STORE"));
        assertEquals(6, total());
        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM auth_work_store_membership_event x
                WHERE NOT EXISTS (SELECT 1 FROM auth_authorization_audit a
                    WHERE a.event_id=x.auth_event_id AND a.actor_id=x.operator_user_id AND a.target_id=x.user_id)
                """, Integer.class));
    }

    @Test void canceledFuturePlanHasNoEffectiveEndAndMappingChangesNeverReinterpretHistoricalCode() {
        var opening = org.addPrimaryMember(admin, 101, 1);
        var plannedFrom = at("2026-12-16T00:00:00+08:00");
        var scheduled = org.addMembership(admin, 102, new OrganizationManagementService.MembershipRequest(
                2L, true, plannedFrom, plannedFrom.plusSeconds(3600)));
        assertEquals(plannedFrom, jdbc.queryForObject("""
                SELECT valid_from FROM auth_work_store_membership_event WHERE auth_event_id=?
                """, Timestamp.class, scheduled.eventId()).toInstant());
        assertEquals(clock.instant(), point(scheduled.eventId(), "ADD_SCHEDULED"));
        clock.set(at("2026-12-15T18:00:00+08:00"));
        var cancel = org.endPrimaryMember(admin, 102, 2);
        assertEquals(clock.instant(), point(cancel.eventId(), "CANCEL"));
        assertNull(repository.snapshot(2, plannedFrom).orElseThrow().businessIdentities().get("STORE"));
        org.setStoreBusinessId(admin, 101, 601L);
        assertEquals(List.of(501L), eventStoreIds(opening.eventId()));
        var end = org.endPrimaryMember(admin, 101, 1);
        assertEquals(List.of(501L), eventStoreIds(end.eventId()));
        assertEquals(1L, jdbc.queryForObject("SELECT store_org_revision FROM auth_work_store_membership_event WHERE auth_event_id=?",
                Long.class, end.eventId()));
        assertEquals(2L, jdbc.queryForObject("SELECT revision FROM auth_org_unit WHERE id=101", Long.class));
    }

    @Test void missingOrLegacyMappingDoesNotBecomeHistoricalEvidenceAndInsertFailureRollsBack() {
        var now = clock.instant();
        jdbc.update("INSERT INTO auth_org_membership(user_id,org_id,is_primary,valid_from) VALUES (1,101,1,?)",
                Timestamp.from(now.minusSeconds(60)));
        var move = org.movePrimaryMember(admin, 101, 1, 102);
        assertEquals(List.of(502L), eventStoreIds(move.eventId()), "旧移出关系不得从现在店号补写");
        var unmapped = org.addPrimaryMember(admin, 104, 2);
        assertTrue(eventStoreIds(unmapped.eventId()).isEmpty());
        org.setStoreBusinessId(admin, 104, 504L);
        clock.set(now.plusSeconds(30));
        assertTrue(eventStoreIds(org.endPrimaryMember(admin, 104, 2).eventId()).isEmpty());
        jdbc.execute("ALTER TABLE auth_work_store_membership_event ADD CONSTRAINT fixture_history_fail CHECK (store_org_id<>103)");
        assertThrows(DataIntegrityViolationException.class, () -> org.addPrimaryMember(admin, 103, 2));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_org_membership WHERE user_id=2 AND org_id=103", Integer.class));
        assertEquals(1, total());
    }

    @Test void middayAndRepeatedMovesKeepFirstStoreButMidnightStartsTheNewDayInNewStore() {
        org.addPrimaryMember(admin, 101, 1);
        clock.set(at("2026-12-15T12:00:00+08:00"));
        org.movePrimaryMember(admin, 101, 1, 102);
        var noon = attribution(1, clock.instant());
        assertEquals(501L, noon.attributed().business());
        assertEquals(502L, noon.current().business());
        clock.set(at("2026-12-15T17:00:00+08:00"));
        org.movePrimaryMember(admin, 102, 1, 103);
        var evening = attribution(1, clock.instant());
        assertEquals(501L, evening.attributed().business());
        assertEquals(503L, evening.current().business());
        clock.set(at("2026-12-16T00:00:00+08:00"));
        org.movePrimaryMember(admin, 103, 1, 102);
        var midnight = attribution(1, clock.instant());
        assertEquals("2026-12-16", midnight.day().toString());
        assertEquals(502L, midnight.attributed().business());
        assertEquals(502L, midnight.current().business());
        var wrongDay = assertThrows(AuthzException.class,
                () -> attribution(1, clock.instant().minusSeconds(1)));
        assertEquals(AuthzErrorCode.EXPIRED, wrongDay.code());
    }

    @Test void historicalOccurrenceKeepsEarliestStoreButRequiresActualMembershipAtTheTime() {
        var first = org.addPrimaryMember(admin, 101, 1);
        clock.set(at("2026-12-15T12:00:00+08:00"));
        org.movePrimaryMember(admin, 101, 1, 102);
        clock.set(at("2026-12-16T00:00:00+08:00"));
        org.movePrimaryMember(admin, 102, 1, 103);
        clock.set(at("2026-12-16T18:00:00+08:00"));
        org.endPrimaryMember(admin, 103, 1);
        clock.set(at("2027-01-01T00:00:00+08:00"));

        var afterNoon = historical(at("2026-12-15T14:00:00+08:00"), 100);
        assertEquals("2026-12-15", afterNoon.day().toString());
        assertEquals(501, afterNoon.attributed().business());
        assertEquals(502, afterNoon.workingAtOccurrence().business());
        var midnight = historical(at("2026-12-16T00:00:00+08:00"), 100);
        assertEquals(503, midnight.attributed().business());
        assertEquals(503, midnight.workingAtOccurrence().business());
        assertNull(repository.snapshot(1, clock.instant()).orElseThrow().businessIdentities().get("STORE"));

        for (var invalid : List.of(at("2026-12-15T08:59:59+08:00"), at("2026-12-16T18:00:00+08:00"), clock.instant())) {
            assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,
                    assertThrows(AuthzException.class, () -> historical(invalid, 100)).code());
        }
        assertThrows(AuthzException.class, () -> historical(at("2026-12-15T14:00:00+08:00"), 200));
        jdbc.update("DELETE FROM auth_authorization_audit WHERE event_id=?", first.eventId());
        assertThrows(AuthzException.class, () -> historical(at("2026-12-15T14:00:00+08:00"), 100));
    }

    @Test void viewingHistoryReviewSeparatesCurrentAppointedStoreFromOldNaturalDayAndRejectsMovedOrUnscopedManager() throws Exception {
        var actual=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var date=java.time.YearMonth.from(actual.atZone(ZoneId.of("Asia/Shanghai"))).minusMonths(1).atDay(13);
        var day=ListingRegistrationDayStoreReceipt.dayStart(date);
        clock.set(day.plusSeconds(3600));
        org.addPrimaryMember(admin,101,1);
        for(String permission:List.of(ViewingHistoryReviewProof.SUBMIT,ViewingHistoryReviewProof.REVIEW,"auth.business-identity.manage")) {
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'fixture','fixture',1,8)",permission);
        }
        jdbc.update("INSERT INTO auth_role_permission VALUES(20,?),(10,?),(20,'auth.business-identity.manage')",ViewingHistoryReviewProof.SUBMIT,ViewingHistoryReviewProof.REVIEW);
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(1,20,1),(2,10,1),(3,20,1)");
        var props=new AuthTokenProperties();props.setSecret("isolated-organization-provenance-test-secret");
        var tokens=new AuthTokenService(props,new InMemoryTokenRevocationStore());tokens.initialize();
        var identities=new RoleAuthorizationManagementService(tokens,repository,clock);
        identities.setBrokerIdentity(admin,1,901L,"+12025550145");
        clock.set(day.plusSeconds(12*3600));org.movePrimaryMember(admin,101,1,102);
        clock.set(actual.minusSeconds(7));org.addPrimaryMember(admin,102,2);org.addPrimaryMember(admin,102,3);
        clock.set(actual);
        var kpg=java.security.KeyPairGenerator.getInstance("Ed25519");var auth=kpg.generateKeyPair();var customer=kpg.generateKeyPair();
        var rpc=new ViewingHistoryIsolatedAuthConfiguration.Provider(repository,clock,2,102L,java.util.Map.of("history-customer",customer.getPublic()),
                "history-authority",auth.getPublic(),auth.getPrivate());
        var occurred=day.plusSeconds(16*3600).toEpochMilli();
        var recordId=java.util.UUID.randomUUID();
        var target=new ViewingHistoryReviewProof.Target(ViewingHistoryReviewProof.Phase.REVIEW,1,901,recordId,2,List.of(occurred),"a".repeat(64));
        var local=historyRequest(target,2,auth);var proof=historyCaller(local,customer);
        var signed=rpc.verify(local,proof);
        signed.require(local,proof,java.util.Map.of("history-authority",auth.getPublic()),actual);
        assertEquals(102,signed.currentBrokerStoreOrg());
        assertEquals(101,signed.days().get(0).attributed().organization());
        assertEquals(102,signed.days().get(0).workingAtEvent().organization());
        assertEquals(AuthzErrorCode.REPLAY_DETECTED,assertThrows(AuthzException.class,()->rpc.verify(local,proof)).code());
        var another=new ViewingHistoryReviewProof.Target(ViewingHistoryReviewProof.Phase.REVIEW,1,901,recordId,3,List.of(occurred),"b".repeat(64));
        var wrong=historyRequest(another,2,auth);
        assertThrows(AuthzException.class,()->signed.require(wrong,historyCaller(wrong,customer),java.util.Map.of("history-authority",auth.getPublic()),actual));
        // 同店管理员没有本案独立任命；也不能使用复核职权冒充原经纪。
        var adminInput=historyRequest(target,3,auth);
        assertThrows(AuthzException.class,()->rpc.verify(adminInput,historyCaller(adminInput,customer)));
        var own=new ViewingHistoryReviewProof.Target(ViewingHistoryReviewProof.Phase.SUBMIT,1,901,null,1,List.of(occurred),"d".repeat(64));
        var byBroker=historyRequest(own,1,auth);
        assertEquals(101,rpc.verify(byBroker,historyCaller(byBroker,customer)).days().get(0).attributed().organization());
        // 正式入口不再要求指定单人，显式审核权限和当前在店范围共同判定。
        jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=1 WHERE policy_id=1");
        var liveConfig=new com.bkanent.auth.config.AuthAuthorizationProperties() {
            @Override public java.security.PrivateKey signingKey(){return auth.getPrivate();}
        };
        liveConfig.setResponseKeyId("history-authority");
        liveConfig.setResponsePublicKey(com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(auth.getPublic()));
        var registered=new com.bkanent.auth.config.AuthAuthorizationProperties.TrustedCaller();
        registered.setService("customer-service");
        registered.setPublicKey(com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(customer.getPublic()));
        registered.setAudiences(java.util.Set.of("customer-service"));
        registered.setOperations(java.util.Set.of("CHECK_CUSTOMER_VIEWING_HISTORY"));
        registered.setPermissionCodes(java.util.Set.of(ViewingHistoryReviewProof.SUBMIT,ViewingHistoryReviewProof.REVIEW));
        liveConfig.setTrustedCallers(java.util.Map.of("history-customer",registered));
        var provider=new com.bkanent.auth.rpc.AuthAuthorizationRpcServiceImpl(tokens,repository,liveConfig,clock);
        ViewingHistoryReviewProof.Rpc live=provider::checkCustomerViewingHistory;
        var exact=historyRequest(target,2,auth);
        registered.setPermissionCodes(java.util.Set.of(ViewingHistoryReviewProof.SUBMIT));
        assertThrows(AuthzException.class,()->live.verify(exact,historyCaller(exact,customer)));
        registered.setPermissionCodes(java.util.Set.of(ViewingHistoryReviewProof.SUBMIT,ViewingHistoryReviewProof.REVIEW));
        var queue=historyRequest(ViewingHistoryReviewProof.Target.reviewQueue(),2,auth);
        var scope=live.verify(queue,historyCaller(queue,customer));
        assertEquals(List.of(new ViewingHistoryReviewProof.BrokerRef(1,901)),scope.managerBrokers());
        jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'fixture','fixture',1,8)",ViewingHistoryReviewProof.ANOMALY_READ);
        jdbc.update("INSERT INTO auth_role_permission VALUES(10,?)",ViewingHistoryReviewProof.ANOMALY_READ);
        registered.setOperations(java.util.Set.of("CHECK_CUSTOMER_VIEWING_HISTORY","CHECK_CUSTOMER_VIEWING_ANOMALY"));
        registered.setPermissionCodes(java.util.Set.of(ViewingHistoryReviewProof.SUBMIT,ViewingHistoryReviewProof.REVIEW,ViewingHistoryReviewProof.ANOMALY_READ));
        var anomalyQueue=historyRequest(ViewingHistoryReviewProof.Target.anomalyQueue(),2,auth);
        assertEquals(List.of(new ViewingHistoryReviewProof.BrokerRef(1,901)),live.verify(anomalyQueue,historyCaller(anomalyQueue,customer)).managerBrokers());
        var anomalyTarget=new ViewingHistoryReviewProof.Target(ViewingHistoryReviewProof.Phase.READ_ANOMALY,1,901,recordId,1,List.of(occurred),"a".repeat(64),"FORMAL",78L);
        var anomaly=historyRequest(anomalyTarget,2,auth);
        var anomalyReceipt=live.verify(anomaly,historyCaller(anomaly,customer));
        assertEquals(102,anomalyReceipt.currentBrokerStoreOrg());
        assertEquals(101,anomalyReceipt.days().get(0).attributed().organization());
        var anomalyDenied=historyRequest(anomalyTarget,3,auth);
        assertThrows(AuthzException.class,()->live.verify(anomalyDenied,historyCaller(anomalyDenied,customer)));
        var material=new ViewingHistoryReviewProof.Target(ViewingHistoryReviewProof.Phase.READ_REVIEW,1,901,recordId,2,List.of(occurred),"a".repeat(64));
        var materialRequest=historyRequest(material,2,auth);
        assertEquals(101,live.verify(materialRequest,historyCaller(materialRequest,customer)).days().get(0).attributed().organization());
        var noRole=historyRequest(target,3,auth);
        assertThrows(AuthzException.class,()->live.verify(noRole,historyCaller(noRole,customer)));
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(3,10,1)");
        var otherManager=historyRequest(target,3,auth);
        assertEquals(102,live.verify(otherManager,historyCaller(otherManager,customer)).currentBrokerStoreOrg());
        var ownQueue=historyRequest(ViewingHistoryReviewProof.Target.reviewQueue(),1,auth);
        assertThrows(AuthzException.class,()->live.verify(ownQueue,historyCaller(ownQueue,customer)));
        var staleAnomaly=historyRequest(anomalyTarget,2,auth);
        jdbc.update("UPDATE auth_user_role SET active=0 WHERE user_id=2 AND role_id=10");
        assertThrows(AuthzException.class,()->live.verify(staleAnomaly,historyCaller(staleAnomaly,customer)));
        var revoked=historyRequest(target,2,auth);
        assertThrows(AuthzException.class,()->live.verify(revoked,historyCaller(revoked,customer)));
        assertThrows(AuthzException.class,()->rpc.verify(revoked,historyCaller(revoked,customer)));
        jdbc.update("UPDATE auth_user_role SET active=1 WHERE user_id=2 AND role_id=10");
        // 原组织夹具的旧管理员只用于合成调店写入；真实审核始终在纯角色模式执行。
        jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=0 WHERE policy_id=1");
        clock.set(actual.plusSeconds(1));org.movePrimaryMember(admin,102,2,103);
        jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=1 WHERE policy_id=1");
        var movedAnomaly=historyRequest(anomalyTarget,2,auth);
        assertThrows(AuthzException.class,()->live.verify(movedAnomaly,historyCaller(movedAnomaly,customer)));
        var movedAnomalyQueue=historyRequest(ViewingHistoryReviewProof.Target.anomalyQueue(),2,auth);
        assertFalse(live.verify(movedAnomalyQueue,historyCaller(movedAnomalyQueue,customer)).managerBrokers().contains(new ViewingHistoryReviewProof.BrokerRef(1,901)));
        var moved=historyRequest(target,2,auth);
        assertThrows(AuthzException.class,()->live.verify(moved,historyCaller(moved,customer)));
        assertThrows(AuthzException.class,()->rpc.verify(moved,historyCaller(moved,customer)));
        jdbc.update("DELETE FROM auth_authorization_audit WHERE action='BROKER_IDENTITY_ASSIGNED' AND target_id=901");
        var unknown=historyRequest(own,1,auth);
        assertThrows(AuthzException.class,()->rpc.verify(unknown,historyCaller(unknown,customer)));
    }

    @Test void exactAnomalyReadUsesNamedManagerAndOccurrenceDayNotBrokersCurrentStore() throws Exception {
        var now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var day=ListingRegistrationDayStoreReceipt.dayStart(now.atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate().minusDays(1));
        clock.set(day.plusSeconds(3600));
        org.addPrimaryMember(admin,101,1);
        for(String permission:List.of(ViewingHistoryReviewProof.ANOMALY_READ,"auth.business-identity.manage"))
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'fixture','fixture',1,8)",permission);
        jdbc.update("INSERT INTO auth_role_permission VALUES(10,?),(20,'auth.business-identity.manage')",ViewingHistoryReviewProof.ANOMALY_READ);
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(2,10,1),(3,20,1)");
        var props=new AuthTokenProperties();props.setSecret("isolated-organization-provenance-test-secret");
        var tokens=new AuthTokenService(props,new InMemoryTokenRevocationStore());tokens.initialize();
        new RoleAuthorizationManagementService(tokens,repository,clock).setBrokerIdentity(admin,1,901L,"+12025550145");
        clock.set(day.plusSeconds(12*3600));org.movePrimaryMember(admin,101,1,102);
        clock.set(day.plusSeconds(17*3600));org.addPrimaryMember(admin,101,2);org.addPrimaryMember(admin,102,3);
        assertEquals(101,repository.withWriterLock(()->new WorkStoreDayAttribution(repository).readRecordedViewing(1,100,day.plusSeconds(16*3600),clock.instant())).attributed().organization());
        clock.set(now);
        var gen=java.security.KeyPairGenerator.getInstance("Ed25519");var key=gen.generateKeyPair();var service=gen.generateKeyPair();
        var callerKeys=java.util.Map.of("history-customer",service.getPublic());
        var provider=new ViewingHistoryIsolatedAuthConfiguration.Provider(repository,clock,2,102,callerKeys,"history-authority",key.getPublic(),key.getPrivate(),2,101);
        var disabled=new ViewingHistoryIsolatedAuthConfiguration.Provider(repository,clock,2,102,callerKeys,"history-authority",key.getPublic(),key.getPrivate());
        long occurrence=day.plusSeconds(16*3600).toEpochMilli();
        var id=java.util.UUID.randomUUID();
        var target=new ViewingHistoryReviewProof.Target(ViewingHistoryReviewProof.Phase.READ_ANOMALY,1,901,id,1,List.of(occurrence),"a".repeat(64),"FORMAL",78L);
        var input=historyRequest(target,2,key);var proof=historyCaller(input,service);
        assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,()->disabled.verify(input,proof)).code());
        var receipt=provider.verify(input,proof);
        receipt.require(input,proof,java.util.Map.of("history-authority",key.getPublic()),clock.instant());
        assertEquals(101,receipt.days().get(0).attributed().organization());
        assertEquals(102,receipt.days().get(0).workingAtEvent().organization());
        assertEquals(AuthzErrorCode.REPLAY_DETECTED,assertThrows(AuthzException.class,()->provider.verify(input,proof)).code());
        var different=new ViewingHistoryReviewProof.Target(ViewingHistoryReviewProof.Phase.READ_ANOMALY,1,901,id,1,List.of(occurrence),"a".repeat(64),"TEMPORARY",78L);
        var wrong=historyRequest(different,2,key);
        assertThrows(AuthzException.class,()->receipt.require(wrong,historyCaller(wrong,service),java.util.Map.of("history-authority",key.getPublic()),clock.instant()));
        var wrongUser=historyRequest(target,3,key);
        assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,()->provider.verify(wrongUser,historyCaller(wrongUser,service))).code());
        jdbc.update("UPDATE auth_user_role SET active=0 WHERE user_id=2 AND role_id=10");
        assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,()->provider.verify(input,historyCaller(input,service))).code());
        jdbc.update("UPDATE auth_user_role SET active=1 WHERE user_id=2 AND role_id=10");
        clock.set(now.plusSeconds(1));org.movePrimaryMember(admin,101,2,102);
        var moved=historyRequest(target,2,key);
        assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,()->provider.verify(moved,historyCaller(moved,service))).code());
        System.out.println("EXACT_VIEWING_ANOMALY_AUTH_SAME_DAY_MOVE_NAMED_MANAGER_REVOKED_OK");
    }

    private ViewingHistoryReviewProof.Request historyRequest(ViewingHistoryReviewProof.Target t,long actor,java.security.KeyPair key) {
        var facts=repository.snapshot(actor,clock.instant()).orElseThrow();
        long now=clock.instant().getEpochSecond();String body="a".repeat(64),id=java.util.UUID.randomUUID().toString(),u=Long.toString(actor);
        var bind=new RequestBinding("gateway","customer-service",t.read()?"GET":"POST",t.path(),t.path(),List.of(),id,null,null,
                t.read()?AuthzCanonicalHash.bodyHash(new byte[0]):body,body,nonce(),now,now+30);
        String credential=AuthzCanonicalHash.credentialDigest("history-isolated-fixture");
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot(u,facts.permissionRevision(),facts.catalogVersion(),facts.businessAdmin(),
                facts.permissions(),null,facts.businessIdentities(),AuthzContract.ALGORITHM,"history-authority",null),key.getPrivate());
        var digest=AuthzCanonicalHash.snapshotHash(snapshot);
        var context=AuthzSignature.sign(new AuthorizationContext(u,facts.permissionRevision(),facts.credentialEpoch(),digest,
                AuthzOperationPolicy.contextOperations(facts.permissions()),"customer-service",bind.requestId(),null,null,body,
                AuthzCanonicalHash.resolveRequestHashFromDigest(credential,bind),bind.nonce(),now,now+30,now+40,
                facts.businessIdentities(),AuthzContract.ALGORITHM,"history-authority",null),key.getPrivate());
        var live=AuthzSignature.sign(new AuthzFreshness(u,facts.permissionRevision(),facts.credentialEpoch(),AuthorizationStatus.ACTIVE,
                digest,now,now+25,bind.nonce(),AuthzContract.ALGORITHM,"history-authority",null),key.getPrivate());
        return new ViewingHistoryReviewProof.Request(t,new AuthzResponse(snapshot,context,live),bind,credential);
    }

    private CallerProof historyCaller(ViewingHistoryReviewProof.Request request,java.security.KeyPair key) {
        long now=clock.instant().getEpochSecond();return AuthzSignature.sign(new CallerProof("customer-service","auth-service",
              request.target().rpcOperation(),java.util.UUID.randomUUID().toString(), request.hash(),nonce(),
              now,now+5,AuthzContract.ALGORITHM,"history-customer",null),key.getPrivate());
    }

    private WorkStoreDayAttribution.HistoricalDay historical(Instant occurred, long company) {
        return repository.withWriterLock(() -> new WorkStoreDayAttribution(repository).readHistorical(1, company, occurred, clock.instant()));
    }

    @Test void firstNewMembershipCountsAndOnlyConfirmedCancellationCanBeIgnored() {
        var planned = at("2026-12-15T10:00:00+08:00");
        org.addMembership(admin, 102, new OrganizationManagementService.MembershipRequest(
                1L, true, planned, planned.plusSeconds(7200)));
        org.endPrimaryMember(admin, 102, 1);
        clock.set(at("2026-12-15T11:30:00+08:00"));
        org.addPrimaryMember(admin, 101, 1);
        assertEquals(501L, attribution(1, clock.instant()).attributed().business());
        // 未确认取消不能因状态为 ENDED 被直接滤掉；此处保留与今日相交的计划区间。
        jdbc.update("""
                DELETE FROM auth_work_store_membership_event
                WHERE user_id=1 AND action_code='CANCEL'
                """);
        unavailable(1);
    }

    @Test void activeOverlapLegacyBeforeMoveCrossCompanyAndMappingDriftDoNotProduceAttribution() {
        org.addPrimaryMember(admin, 101, 1);
        org.addMembership(admin, 102, new OrganizationManagementService.MembershipRequest(1L, false, null, null));
        unavailable(1);
        jdbc.update("UPDATE auth_org_membership SET status='ENDED' WHERE user_id=1 AND org_id=102");
        unavailable(1);

        jdbc.update("INSERT INTO auth_org_membership(user_id,org_id,is_primary,valid_from) VALUES (2,101,1,?)",
                Timestamp.from(clock.instant().minusSeconds(30)));
        clock.set(at("2026-12-15T12:00:00+08:00"));
        org.movePrimaryMember(admin, 101, 2, 103);
        unavailable(2);
        clock.set(at("2026-12-16T00:00:00+08:00"));
        assertEquals(503L, attribution(2, clock.instant()).attributed().business());
        org.setStoreBusinessId(admin, 103, 603L);
        unavailable(2);

        jdbc.update("INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id) VALUES "
                + "(200,'FOREIGN','外司','COMPANY',NULL,NULL),(201,'OUT','外店','STORE',200,701)");
        org.addMembership(admin, 201, new OrganizationManagementService.MembershipRequest(1L, false, null, null));
        unavailable(1);
        unavailable(3);
    }

    @Test void realSignedGatewayCommandGetsDistinctStoresAndRejectsOldPurposeOrChangedBody() throws Exception {
        Instant actual = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        // 避开时钟正好在测试转店秒内，确保两段均落在真实请求所属北京时间日。
        var localStart = ListingRegistrationDayStoreReceipt.dayStart(ListingRegistrationDayStoreReceipt.businessDate(actual));
        Assumptions.assumeTrue(actual.isAfter(localStart.plusSeconds(1)));
        orgClockForSignedFixture(localStart);
        jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES ('listing.create','listing','create',1,1)");
        jdbc.update("INSERT INTO auth_role(id,role_code,role_name) VALUES (990,'FIXTURE_LISTING','房源登记测试')");
        jdbc.update("INSERT INTO auth_role_permission VALUES (990,'listing.create')");
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id) VALUES (1,990)");
        jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES (1,'BROKER',901)");
        clock.set(actual);
        var state = repository.snapshot(1, actual).orElseThrow();
        var identities = state.businessIdentities();
        var generator = java.security.KeyPairGenerator.getInstance("Ed25519");
        var gatewayAuthority = generator.generateKeyPair();
        var listing = generator.generateKeyPair();
        var receipts = generator.generateKeyPair();
        long now = actual.getEpochSecond();
        var operation = AuthzRpcOperation.CHECK_LISTING_REGISTRATION_DAY_STORE;
        var audience = ListingRegistrationStoreReceipt.CALLER;
        var digest = AuthzCanonicalHash.credentialDigest("isolated-day-command");
        var body = AuthzCanonicalHash.bodyHash("fixture-day-body".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        var binding = new RequestBinding("gateway", audience, "POST", "/listings", "/listings", List.of(),
                "fixture-day-command", null, null, body, body, nonce(), now, now + 30);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("1", state.permissionRevision(), 5, true,
                state.permissions(), null, identities, AuthzContract.ALGORITHM, "auth", null), gatewayAuthority.getPrivate());
        var hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext("1", state.permissionRevision(), state.credentialEpoch(),
                hash, List.of("listing.create"), audience, binding.requestId(), null, null, body,
                AuthzCanonicalHash.resolveRequestHashFromDigest(digest, binding), binding.nonce(), now, now + 30, now + 30,
                identities, AuthzContract.ALGORITHM, "auth", null), gatewayAuthority.getPrivate());
        var fresh = AuthzSignature.sign(new AuthzFreshness("1", state.permissionRevision(), state.credentialEpoch(),
                AuthorizationStatus.ACTIVE, hash, now, now+25, binding.nonce(), AuthzContract.ALGORITHM, "auth", null),
                gatewayAuthority.getPrivate());
        var ingress = new AuthzResponse(snapshot, context, fresh);
        var holder = serviceProof(ingress, binding, operation, listing);
        var source = new ListingRegistrationStoreAdmission(repository, java.util.Map.of("auth", gatewayAuthority.getPublic()),
                java.util.Map.of("listing", listing.getPublic()), java.util.Set.of(operation), clock);
        var receipt = source.checkAndIssueDaily(binding, digest, ingress, holder, "receipt", receipts.getPrivate());
        receipt.verify(ingress, binding, digest, holder, java.util.Map.of("receipt", receipts.getPublic()), actual);
        assertEquals(501L, receipt.attributed().business());
        assertEquals(502L, receipt.current().business());
        assertEquals(1L, receipt.attributed().mappingVersion());
        var oldPurpose = serviceProof(ingress, binding, AuthzRpcOperation.CHECK_LISTING_REGISTRATION_STORE, listing);
        assertThrows(AuthzException.class, () -> source.checkAndIssueDaily(binding, digest, ingress, oldPurpose,
                "receipt", receipts.getPrivate()));
        var changed = new RequestBinding("gateway", audience, "POST", "/listings", "/listings", List.of(),
                binding.requestId(), null, null, "0".repeat(64), body, binding.nonce(), now, now+30);
        assertThrows(AuthzException.class, () -> receipt.verify(ingress, changed, digest, holder,
                java.util.Map.of("receipt", receipts.getPublic()), actual));
        assertEquals(AuthzErrorCode.REPLAY_DETECTED, assertThrows(AuthzException.class,
                () -> source.checkAndIssueDaily(binding, digest, ingress, holder, "receipt", receipts.getPrivate())).code());
    }

    @Test void signedSingleBrokerDraftTicketRejectsListingCreatePurposeAndDriftedListingVersion() throws Exception {
        Instant actual = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        // 避开时钟正好在测试转店秒内，确保两段均落在真实请求所属北京时间日。
        var localStart = ListingRegistrationDayStoreReceipt.dayStart(ListingRegistrationDayStoreReceipt.businessDate(actual));
        Assumptions.assumeTrue(actual.isAfter(localStart.plusSeconds(1)));
        orgClockForSignedFixture(localStart);
        jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES (1,'BROKER',901)");
        clock.set(actual);
        var permissions = List.of(ListingSigningDraftDayStoreReceipt.OPERATION,
                com.bkanent.common.rag.ListingSigningIdentityRequest.OPERATION,
                com.bkanent.common.rag.ListingSigningIdentityRequest.CUSTOMER_OPERATION);
        for (String permission : permissions) {
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'fixture','fixture',1,5)", permission);
            jdbc.update("INSERT INTO auth_role_permission VALUES(20,?)", permission);
        }
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(1,20,1)");
        var state = repository.snapshot(1, actual).orElseThrow();
        var identities = state.businessIdentities();
        var generator = java.security.KeyPairGenerator.getInstance("Ed25519");
        var gatewayAuthority = generator.generateKeyPair();
        var listing = generator.generateKeyPair();
        var receipts = generator.generateKeyPair();
        long now = actual.getEpochSecond();
        var operation = AuthzRpcOperation.CHECK_LISTING_SIGNING_DRAFT_DAY_STORE;
        var target = new ListingSigningDraftDayStoreReceipt.Target(11,5);
        var audience = ListingRegistrationStoreReceipt.CALLER;
        var digest = AuthzCanonicalHash.credentialDigest("isolated-day-command");
        var body = AuthzCanonicalHash.bodyHash("fixture-day-body".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        var binding = new RequestBinding("gateway", audience, "POST", "/listings/11/signing/drafts", "/listings/11/signing/drafts", List.of(),
                "fixture-day-command", null, null, body, body, nonce(), now, now + 30);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("1", state.permissionRevision(), 5, true,
                state.permissions(), null, identities, AuthzContract.ALGORITHM, "auth", null), gatewayAuthority.getPrivate());
        var hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext("1", state.permissionRevision(), state.credentialEpoch(),
                hash, permissions, audience, binding.requestId(), null, null, body,
                AuthzCanonicalHash.resolveRequestHashFromDigest(digest, binding), binding.nonce(), now, now + 30, now + 30,
                identities, AuthzContract.ALGORITHM, "auth", null), gatewayAuthority.getPrivate());
        var fresh = AuthzSignature.sign(new AuthzFreshness("1", state.permissionRevision(), state.credentialEpoch(),
                AuthorizationStatus.ACTIVE, hash, now, now+25, binding.nonce(), AuthzContract.ALGORITHM, "auth", null),
                gatewayAuthority.getPrivate());
        var ingress = new AuthzResponse(snapshot, context, fresh);
        var holder = draftServiceProof(target, ingress, binding, operation, listing);
        var source = new ListingRegistrationStoreAdmission(repository, java.util.Map.of("auth", gatewayAuthority.getPublic()),
                java.util.Map.of("listing", listing.getPublic()), java.util.Set.of(operation), clock);
        var receipt = source.checkAndIssueSigningDraft(target, binding, digest, ingress, holder, "receipt", receipts.getPrivate());
        receipt.verify(target, ingress, binding, digest, holder, java.util.Map.of("receipt", receipts.getPublic()), actual);
        assertEquals(501L, receipt.attributed().business());
        assertEquals(502L, receipt.current().business());
        assertEquals(1L, receipt.attributed().mappingVersion());
        var drifted = new ListingSigningDraftDayStoreReceipt.Target(11,6);
        assertThrows(AuthzException.class, () -> receipt.verify(drifted, ingress, binding, digest, holder,
                java.util.Map.of("receipt", receipts.getPublic()), actual));
        var oldPurpose = draftServiceProof(target, ingress, binding, AuthzRpcOperation.CHECK_LISTING_REGISTRATION_DAY_STORE, listing);
        assertThrows(AuthzException.class, () -> source.checkAndIssueSigningDraft(target, binding, digest, ingress, oldPurpose,
                "receipt", receipts.getPrivate()));
        var changed = new RequestBinding("gateway", audience, "POST", "/listings/11/signing/drafts", "/listings/11/signing/drafts", List.of(),
                binding.requestId(), null, null, "0".repeat(64), body, binding.nonce(), now, now+30);
        assertThrows(AuthzException.class, () -> receipt.verify(target, ingress, changed, digest, holder,
                java.util.Map.of("receipt", receipts.getPublic()), actual));
        assertEquals(AuthzErrorCode.REPLAY_DETECTED, assertThrows(AuthzException.class,
                () -> source.checkAndIssueSigningDraft(target, binding, digest, ingress, holder, "receipt", receipts.getPrivate())).code());
    }

    private CallerProof draftServiceProof(ListingSigningDraftDayStoreReceipt.Target target, AuthzResponse ingress,
            RequestBinding binding, AuthzRpcOperation op, java.security.KeyPair listing) {
        long now = clock.instant().getEpochSecond();
        return AuthzSignature.sign(new CallerProof(ListingRegistrationStoreReceipt.CALLER, "auth-service", op,
                java.util.UUID.randomUUID().toString(), ListingSigningDraftDayStoreReceipt.callerHash(target, ingress, binding),
                nonce(), now, now + 15, AuthzContract.ALGORITHM, "listing", null), listing.getPrivate());
    }

    @Test void signedCustomerInquiryTicketRejectsListingPurposeAndDriftedVersion() throws Exception {
        Instant actual = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        // 避开时钟正好在测试转店秒内，确保两段均落在真实请求所属北京时间日。
        var localStart = ListingRegistrationDayStoreReceipt.dayStart(ListingRegistrationDayStoreReceipt.businessDate(actual));
        Assumptions.assumeTrue(actual.isAfter(localStart.plusSeconds(1)));
        orgClockForSignedFixture(localStart);
        jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES (1,'BROKER',901)");
        clock.set(actual);
        var permissions = List.of(CustomerInquiryDayStoreReceipt.OPERATION);
        for (String permission : permissions) {
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'fixture','fixture',1,5)", permission);
            jdbc.update("INSERT INTO auth_role_permission VALUES(20,?)", permission);
        }
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(1,20,1)");
        var state = repository.snapshot(1, actual).orElseThrow();
        var identities = state.businessIdentities();
        var generator = java.security.KeyPairGenerator.getInstance("Ed25519");
        var gatewayAuthority = generator.generateKeyPair();
        var listing = generator.generateKeyPair();
        var receipts = generator.generateKeyPair();
        long now = actual.getEpochSecond();
        var operation = AuthzRpcOperation.CHECK_CUSTOMER_INQUIRY_DAY_STORE;
        var target = new CustomerInquiryDayStoreReceipt.Target(9,11,"5","1".repeat(64));
        var audience = CustomerInquiryDayStoreReceipt.CALLER;
        var digest = AuthzCanonicalHash.credentialDigest("isolated-day-command");
        var body = AuthzCanonicalHash.bodyHash("fixture-day-body".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        var binding = new RequestBinding("gateway", audience, "POST", "/customers/9/inquiries", "/customers/9/inquiries", List.of(),
                "fixture-day-command", null, null, body, body, nonce(), now, now + 30);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("1", state.permissionRevision(), 5, true,
                state.permissions(), null, identities, AuthzContract.ALGORITHM, "auth", null), gatewayAuthority.getPrivate());
        var hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext("1", state.permissionRevision(), state.credentialEpoch(),
                hash, permissions, audience, binding.requestId(), null, null, body,
                AuthzCanonicalHash.resolveRequestHashFromDigest(digest, binding), binding.nonce(), now, now + 30, now + 30,
                identities, AuthzContract.ALGORITHM, "auth", null), gatewayAuthority.getPrivate());
        var fresh = AuthzSignature.sign(new AuthzFreshness("1", state.permissionRevision(), state.credentialEpoch(),
                AuthorizationStatus.ACTIVE, hash, now, now+25, binding.nonce(), AuthzContract.ALGORITHM, "auth", null),
                gatewayAuthority.getPrivate());
        var ingress = new AuthzResponse(snapshot, context, fresh);
        var holder = customerInquiryServiceProof(target, ingress, binding, operation, listing);
        var source = new CustomerInquiryStoreAdmission(repository, java.util.Map.of("auth", gatewayAuthority.getPublic()),
                java.util.Map.of("listing", listing.getPublic()), java.util.Set.of(operation), clock);
        var receipt = source.checkAndIssueInquiry(target, binding, digest, ingress, holder, "receipt", receipts.getPrivate());
        receipt.verify(target, ingress, binding, digest, holder, java.util.Map.of("receipt", receipts.getPublic()), actual);
        assertEquals(501L, receipt.attributed().business());
        assertEquals(502L, receipt.current().business());
        assertEquals(1L, receipt.attributed().mappingVersion());
        var drifted = new CustomerInquiryDayStoreReceipt.Target(9,11,"6","1".repeat(64));
        assertThrows(AuthzException.class, () -> receipt.verify(drifted, ingress, binding, digest, holder,
                java.util.Map.of("receipt", receipts.getPublic()), actual));
        var oldPurpose = customerInquiryServiceProof(target, ingress, binding, AuthzRpcOperation.CHECK_LISTING_SIGNING_DRAFT_DAY_STORE, listing);
        assertThrows(AuthzException.class, () -> source.checkAndIssueInquiry(target, binding, digest, ingress, oldPurpose,
                "receipt", receipts.getPrivate()));
        var changed = new RequestBinding("gateway", audience, "POST", "/customers/9/inquiries", "/customers/9/inquiries", List.of(),
                binding.requestId(), null, null, "0".repeat(64), body, binding.nonce(), now, now+30);
        assertThrows(AuthzException.class, () -> receipt.verify(target, ingress, changed, digest, holder,
                java.util.Map.of("receipt", receipts.getPublic()), actual));
        assertEquals(AuthzErrorCode.REPLAY_DETECTED, assertThrows(AuthzException.class,
                () -> source.checkAndIssueInquiry(target, binding, digest, ingress, holder, "receipt", receipts.getPrivate())).code());
    }

    private CallerProof customerInquiryServiceProof(CustomerInquiryDayStoreReceipt.Target target, AuthzResponse ingress,
            RequestBinding binding, AuthzRpcOperation op, java.security.KeyPair listing) {
        long now = clock.instant().getEpochSecond();
        return AuthzSignature.sign(new CallerProof(CustomerInquiryDayStoreReceipt.CALLER, "auth-service", op,
                java.util.UUID.randomUUID().toString(), CustomerInquiryDayStoreReceipt.callerHash(target, ingress, binding),
                nonce(), now, now + 15, AuthzContract.ALGORITHM, "listing", null), listing.getPrivate());
    }

    @Test void signedFormalViewingAppointmentBindsOwnOperationsAndOriginalPlan() throws Exception {
        Instant actual = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        // 避开时钟正好在测试转店秒内，确保两段均落在真实请求所属北京时间日。
        var localStart = ListingRegistrationDayStoreReceipt.dayStart(ListingRegistrationDayStoreReceipt.businessDate(actual));
        Assumptions.assumeTrue(actual.isAfter(localStart.plusSeconds(1)));
        orgClockForSignedFixture(localStart);
        jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES (1,'BROKER',901)");
        clock.set(actual);
        var permissions = List.of(ListingViewingAppointmentDayStoreReceipt.OPERATION,ListingViewingAppointmentDayStoreReceipt.CUSTOMER_OPERATION);
        for (String permission : permissions) {
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'fixture','fixture',1,5)", permission);
            jdbc.update("INSERT INTO auth_role_permission VALUES(20,?)", permission);
        }
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(1,20,1)");
        var state = repository.snapshot(1, actual).orElseThrow();
        var identities = state.businessIdentities();
        var generator = java.security.KeyPairGenerator.getInstance("Ed25519");
        var gatewayAuthority = generator.generateKeyPair();
        var listing = generator.generateKeyPair();
        var receipts = generator.generateKeyPair();
        long now = actual.getEpochSecond();
        var operation = AuthzRpcOperation.CHECK_LISTING_VIEWING_APPOINTMENT_DAY_STORE;
        var target = new ListingViewingAppointmentDayStoreReceipt.Target(11,5,9,actual.plusSeconds(3600).toEpochMilli(),"booking","1".repeat(64),"2".repeat(64));
        var audience = ListingRegistrationStoreReceipt.CALLER;
        var digest = AuthzCanonicalHash.credentialDigest("isolated-day-command");
        var body = AuthzCanonicalHash.bodyHash("fixture-day-body".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        var binding = new RequestBinding("gateway", audience, "POST", "/listings/11/viewing-appointments", "/listings/11/viewing-appointments", List.of(),
                "fixture-day-command", null, null, body, body, nonce(), now, now + 30);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("1", state.permissionRevision(), 5, true,
                state.permissions(), null, identities, AuthzContract.ALGORITHM, "auth", null), gatewayAuthority.getPrivate());
        var hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext("1", state.permissionRevision(), state.credentialEpoch(),
                hash, permissions, audience, binding.requestId(), null, null, body,
                AuthzCanonicalHash.resolveRequestHashFromDigest(digest, binding), binding.nonce(), now, now + 30, now + 30,
                identities, AuthzContract.ALGORITHM, "auth", null), gatewayAuthority.getPrivate());
        var fresh = AuthzSignature.sign(new AuthzFreshness("1", state.permissionRevision(), state.credentialEpoch(),
                AuthorizationStatus.ACTIVE, hash, now, now+25, binding.nonce(), AuthzContract.ALGORITHM, "auth", null),
                gatewayAuthority.getPrivate());
        var ingress = new AuthzResponse(snapshot, context, fresh);
        var holder = viewingAppointmentServiceProof(target, ingress, binding, operation, listing);
        var source = new ListingRegistrationStoreAdmission(repository, java.util.Map.of("auth", gatewayAuthority.getPublic()),
                java.util.Map.of("listing", listing.getPublic()), java.util.Set.of(operation), clock);
        var receipt = source.checkAndIssueViewingAppointment(target, binding, digest, ingress, holder, "receipt", receipts.getPrivate());
        receipt.verify(target, ingress, binding, digest, holder, java.util.Map.of("receipt", receipts.getPublic()), actual);
        assertEquals(501L, receipt.attributed().business());
        assertEquals(502L, receipt.current().business());
        assertEquals(1L, receipt.attributed().mappingVersion());
        var drifted = new ListingViewingAppointmentDayStoreReceipt.Target(11,6,9,actual.plusSeconds(3600).toEpochMilli(),"booking","1".repeat(64),"2".repeat(64));
        assertThrows(AuthzException.class, () -> receipt.verify(drifted, ingress, binding, digest, holder,
                java.util.Map.of("receipt", receipts.getPublic()), actual));
        var changedCustomerDigest=new ListingViewingAppointmentDayStoreReceipt.Target(11,5,9,actual.plusSeconds(3600).toEpochMilli(),
                "booking","1".repeat(64),"3".repeat(64));
        assertThrows(AuthzException.class,()->receipt.verify(changedCustomerDigest,ingress,binding,digest,holder,
                java.util.Map.of("receipt",receipts.getPublic()),actual));
        var changedPlannedAt=new ListingViewingAppointmentDayStoreReceipt.Target(11,5,9,actual.plusSeconds(5400).toEpochMilli(),
                "booking","1".repeat(64),"2".repeat(64));
        assertThrows(AuthzException.class,()->receipt.verify(changedPlannedAt,ingress,binding,digest,holder,
                java.util.Map.of("receipt",receipts.getPublic()),actual));
        var oldPurpose = viewingAppointmentServiceProof(target, ingress, binding, AuthzRpcOperation.CHECK_LISTING_SIGNING_DRAFT_DAY_STORE, listing);
        assertThrows(AuthzException.class, () -> source.checkAndIssueViewingAppointment(target, binding, digest, ingress, oldPurpose,
                "receipt", receipts.getPrivate()));
        var changed = new RequestBinding("gateway", audience, "POST", "/listings/11/viewing-appointments", "/listings/11/viewing-appointments", List.of(),
                binding.requestId(), null, null, "0".repeat(64), body, binding.nonce(), now, now+30);
        assertThrows(AuthzException.class, () -> receipt.verify(target, ingress, changed, digest, holder,
                java.util.Map.of("receipt", receipts.getPublic()), actual));
        assertEquals(AuthzErrorCode.REPLAY_DETECTED, assertThrows(AuthzException.class,
                () -> source.checkAndIssueViewingAppointment(target, binding, digest, ingress, holder, "receipt", receipts.getPrivate())).code());
    }

    private CallerProof viewingAppointmentServiceProof(ListingViewingAppointmentDayStoreReceipt.Target target, AuthzResponse ingress,
            RequestBinding binding, AuthzRpcOperation op, java.security.KeyPair listing) {
        long now = clock.instant().getEpochSecond();
        return AuthzSignature.sign(new CallerProof(ListingRegistrationStoreReceipt.CALLER, "auth-service", op,
                java.util.UUID.randomUUID().toString(), ListingViewingAppointmentDayStoreReceipt.callerHash(target, ingress, binding),
                nonce(), now, now + 15, AuthzContract.ALGORITHM, "listing", null), listing.getPrivate());
    }

    @Test void signedSingleSubmissionTicketRejectsDraftPurposeAndDriftedBinding() throws Exception {
        Instant actual = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        // 避开时钟正好在测试转店秒内，确保两段均落在真实请求所属北京时间日。
        var localStart = ListingRegistrationDayStoreReceipt.dayStart(ListingRegistrationDayStoreReceipt.businessDate(actual));
        Assumptions.assumeTrue(actual.isAfter(localStart.plusSeconds(1)));
        orgClockForSignedFixture(localStart);
        jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES (1,'BROKER',901)");
        clock.set(actual);
        var permissions = List.of(ListingSingleSigningSubmissionDayStoreReceipt.OPERATION,
                com.bkanent.common.rag.ListingSigningIdentityRequest.OPERATION,
                com.bkanent.common.rag.ListingSigningIdentityRequest.CUSTOMER_OPERATION);
        for (String permission : permissions) {
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'fixture','fixture',1,5)", permission);
            jdbc.update("INSERT INTO auth_role_permission VALUES(20,?)", permission);
        }
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(1,20,1)");
        var state = repository.snapshot(1, actual).orElseThrow();
        var identities = state.businessIdentities();
        var generator = java.security.KeyPairGenerator.getInstance("Ed25519");
        var gatewayAuthority = generator.generateKeyPair();
        var listing = generator.generateKeyPair();
        var receipts = generator.generateKeyPair();
        long now = actual.getEpochSecond();
        var operation = AuthzRpcOperation.CHECK_LISTING_SINGLE_SIGNING_SUBMISSION_DAY_STORE;
        var target = new ListingSingleSigningSubmissionDayStoreReceipt.Target(11,5, new java.util.UUID(0, 1), new java.util.UUID(0, 2), new java.util.UUID(0, 3), "a".repeat(64), "b".repeat(64), "c".repeat(64));
        var audience = ListingRegistrationStoreReceipt.CALLER;
        var digest = AuthzCanonicalHash.credentialDigest("isolated-day-command");
        var body = AuthzCanonicalHash.bodyHash("fixture-day-body".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        var binding = new RequestBinding("gateway", audience, "POST", "/listings/11/signing/drafts/" + target.draft() + "/submit", "/listings/11/signing/drafts/" + target.draft() + "/submit", List.of(),
                "fixture-day-command", null, null, body, body, nonce(), now, now + 30);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("1", state.permissionRevision(), 5, true,
                state.permissions(), null, identities, AuthzContract.ALGORITHM, "auth", null), gatewayAuthority.getPrivate());
        var hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext("1", state.permissionRevision(), state.credentialEpoch(),
                hash, permissions, audience, binding.requestId(), null, null, body,
                AuthzCanonicalHash.resolveRequestHashFromDigest(digest, binding), binding.nonce(), now, now + 30, now + 30,
                identities, AuthzContract.ALGORITHM, "auth", null), gatewayAuthority.getPrivate());
        var fresh = AuthzSignature.sign(new AuthzFreshness("1", state.permissionRevision(), state.credentialEpoch(),
                AuthorizationStatus.ACTIVE, hash, now, now+25, binding.nonce(), AuthzContract.ALGORITHM, "auth", null),
                gatewayAuthority.getPrivate());
        var ingress = new AuthzResponse(snapshot, context, fresh);
        var holder = singleSubmissionServiceProof(target, ingress, binding, operation, listing);
        var source = new ListingRegistrationStoreAdmission(repository, java.util.Map.of("auth", gatewayAuthority.getPublic()),
                java.util.Map.of("listing", listing.getPublic()), java.util.Set.of(operation), clock);
        var receipt = source.checkAndIssueSingleSigningSubmission(target, binding, digest, ingress, holder, "receipt", receipts.getPrivate());
        receipt.verify(target, ingress, binding, digest, holder, java.util.Map.of("receipt", receipts.getPublic()), actual);
        assertEquals(501L, receipt.attributed().business());
        assertEquals(502L, receipt.current().business());
        assertEquals(1L, receipt.attributed().mappingVersion());
        var drifted = new ListingSingleSigningSubmissionDayStoreReceipt.Target(11,5, new java.util.UUID(0, 1), new java.util.UUID(0, 2), new java.util.UUID(0, 3), "a".repeat(64), "b".repeat(64), "d".repeat(64));
        assertThrows(AuthzException.class, () -> receipt.verify(drifted, ingress, binding, digest, holder,
                java.util.Map.of("receipt", receipts.getPublic()), actual));
        var oldPurpose = singleSubmissionServiceProof(target, ingress, binding, AuthzRpcOperation.CHECK_LISTING_SIGNING_DRAFT_DAY_STORE, listing);
        assertThrows(AuthzException.class, () -> source.checkAndIssueSingleSigningSubmission(target, binding, digest, ingress, oldPurpose,
                "receipt", receipts.getPrivate()));
        assertEquals(AuthzErrorCode.EXPIRED, assertThrows(AuthzException.class,
                () -> receipt.verify(target, ingress, binding, digest, holder, java.util.Map.of("receipt", receipts.getPublic()),
                        Instant.ofEpochSecond(receipt.expiresAt()))).code());
        var changed = new RequestBinding("gateway", audience, "POST", "/listings/11/signing/drafts/" + target.draft() + "/submit", "/listings/11/signing/drafts/" + target.draft() + "/submit", List.of(),
                binding.requestId(), null, null, "0".repeat(64), body, binding.nonce(), now, now+30);
        assertThrows(AuthzException.class, () -> receipt.verify(target, ingress, changed, digest, holder,
                java.util.Map.of("receipt", receipts.getPublic()), actual));
        assertEquals(AuthzErrorCode.REPLAY_DETECTED, assertThrows(AuthzException.class,
                () -> source.checkAndIssueSingleSigningSubmission(target, binding, digest, ingress, holder, "receipt", receipts.getPrivate())).code());
    }

    private CallerProof singleSubmissionServiceProof(ListingSingleSigningSubmissionDayStoreReceipt.Target target, AuthzResponse ingress,
            RequestBinding binding, AuthzRpcOperation op, java.security.KeyPair listing) {
        long now = clock.instant().getEpochSecond();
        return AuthzSignature.sign(new CallerProof(ListingRegistrationStoreReceipt.CALLER, "auth-service", op,
                java.util.UUID.randomUUID().toString(), ListingSingleSigningSubmissionDayStoreReceipt.callerHash(target, ingress, binding),
                nonce(), now, now + 15, AuthzContract.ALGORITHM, "listing", null), listing.getPrivate());
    }

    @Test void signedSingleResubmissionTicketRejectsInitialPurposeAndWrongReturn() throws Exception {
        Instant actual = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        // 避开时钟正好在测试转店秒内，确保两段均落在真实请求所属北京时间日。
        var localStart = ListingRegistrationDayStoreReceipt.dayStart(ListingRegistrationDayStoreReceipt.businessDate(actual));
        Assumptions.assumeTrue(actual.isAfter(localStart.plusSeconds(1)));
        orgClockForSignedFixture(localStart);
        jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES (1,'BROKER',901)");
        clock.set(actual);
        var permissions = List.of(ListingSingleSigningResubmissionDayStoreReceipt.OPERATION,
                com.bkanent.common.rag.ListingSigningIdentityRequest.OPERATION,
                com.bkanent.common.rag.ListingSigningIdentityRequest.CUSTOMER_OPERATION);
        for (String permission : permissions) {
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'fixture','fixture',1,5)", permission);
            jdbc.update("INSERT INTO auth_role_permission VALUES(20,?)", permission);
        }
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(1,20,1)");
        var state = repository.snapshot(1, actual).orElseThrow();
        var identities = state.businessIdentities();
        var generator = java.security.KeyPairGenerator.getInstance("Ed25519");
        var gatewayAuthority = generator.generateKeyPair();
        var listing = generator.generateKeyPair();
        var receipts = generator.generateKeyPair();
        long now = actual.getEpochSecond();
        var operation = AuthzRpcOperation.CHECK_LISTING_SINGLE_SIGNING_RESUBMISSION_DAY_STORE;
        var target = new ListingSingleSigningResubmissionDayStoreReceipt.Target(11,5, new java.util.UUID(0, 2), new java.util.UUID(0, 3), new java.util.UUID(0, 4), 3, new java.util.UUID(0, 5), 2, "a".repeat(64), 1, 5, "b".repeat(64), "d".repeat(64), "c".repeat(64));
        var audience = ListingRegistrationStoreReceipt.CALLER;
        var digest = AuthzCanonicalHash.credentialDigest("isolated-day-command");
        var body = AuthzCanonicalHash.bodyHash("fixture-day-body".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        var binding = new RequestBinding("gateway", audience, "POST", "/listings/11/signing/registrations/" + target.signing() + "/resubmit", "/listings/11/signing/registrations/" + target.signing() + "/resubmit", List.of(),
                "fixture-day-command", null, null, body, body, nonce(), now, now + 30);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("1", state.permissionRevision(), 5, true,
                state.permissions(), null, identities, AuthzContract.ALGORITHM, "auth", null), gatewayAuthority.getPrivate());
        var hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext("1", state.permissionRevision(), state.credentialEpoch(),
                hash, permissions, audience, binding.requestId(), null, null, body,
                AuthzCanonicalHash.resolveRequestHashFromDigest(digest, binding), binding.nonce(), now, now + 30, now + 30,
                identities, AuthzContract.ALGORITHM, "auth", null), gatewayAuthority.getPrivate());
        var fresh = AuthzSignature.sign(new AuthzFreshness("1", state.permissionRevision(), state.credentialEpoch(),
                AuthorizationStatus.ACTIVE, hash, now, now+25, binding.nonce(), AuthzContract.ALGORITHM, "auth", null),
                gatewayAuthority.getPrivate());
        var ingress = new AuthzResponse(snapshot, context, fresh);
        var holder = singleResubmissionServiceProof(target, ingress, binding, operation, listing);
        var source = new ListingRegistrationStoreAdmission(repository, java.util.Map.of("auth", gatewayAuthority.getPublic()),
                java.util.Map.of("listing", listing.getPublic()), java.util.Set.of(operation), clock);
        var receipt = source.checkAndIssueSingleSigningResubmission(target, binding, digest, ingress, holder, "receipt", receipts.getPrivate());
        receipt.verify(target, ingress, binding, digest, holder, java.util.Map.of("receipt", receipts.getPublic()), actual);
        assertEquals(501L, receipt.attributed().business());
        assertEquals(502L, receipt.current().business());
        assertEquals(1L, receipt.attributed().mappingVersion());
        var drifted = new ListingSingleSigningResubmissionDayStoreReceipt.Target(11,5, new java.util.UUID(0, 2), new java.util.UUID(0, 3), new java.util.UUID(0, 4), 3, new java.util.UUID(0, 9), 2, "a".repeat(64), 1, 5, "b".repeat(64), "d".repeat(64), "c".repeat(64));
        assertThrows(AuthzException.class, () -> receipt.verify(drifted, ingress, binding, digest, holder,
                java.util.Map.of("receipt", receipts.getPublic()), actual));
        var oldPurpose = singleResubmissionServiceProof(target, ingress, binding, AuthzRpcOperation.CHECK_LISTING_SINGLE_SIGNING_SUBMISSION_DAY_STORE, listing);
        assertThrows(AuthzException.class, () -> source.checkAndIssueSingleSigningResubmission(target, binding, digest, ingress, oldPurpose,
                "receipt", receipts.getPrivate()));
        assertEquals(AuthzErrorCode.EXPIRED, assertThrows(AuthzException.class,
                () -> receipt.verify(target, ingress, binding, digest, holder, java.util.Map.of("receipt", receipts.getPublic()),
                        Instant.ofEpochSecond(receipt.expiresAt()))).code());
        var changed = new RequestBinding("gateway", audience, "POST", "/listings/11/signing/registrations/" + target.signing() + "/resubmit", "/listings/11/signing/registrations/" + target.signing() + "/resubmit", List.of(),
                binding.requestId(), null, null, "0".repeat(64), body, binding.nonce(), now, now+30);
        assertThrows(AuthzException.class, () -> receipt.verify(target, ingress, changed, digest, holder,
                java.util.Map.of("receipt", receipts.getPublic()), actual));
        assertEquals(AuthzErrorCode.REPLAY_DETECTED, assertThrows(AuthzException.class,
                () -> source.checkAndIssueSingleSigningResubmission(target, binding, digest, ingress, holder, "receipt", receipts.getPrivate())).code());
    }

    private CallerProof singleResubmissionServiceProof(ListingSingleSigningResubmissionDayStoreReceipt.Target target, AuthzResponse ingress,
            RequestBinding binding, AuthzRpcOperation op, java.security.KeyPair listing) {
        long now = clock.instant().getEpochSecond();
        return AuthzSignature.sign(new CallerProof(ListingRegistrationStoreReceipt.CALLER, "auth-service", op,
                java.util.UUID.randomUUID().toString(), ListingSingleSigningResubmissionDayStoreReceipt.callerHash(target, ingress, binding),
                nonce(), now, now + 15, AuthzContract.ALGORITHM, "listing", null), listing.getPrivate());
    }

    @Test void signedCollaborationResubmissionTicketRejectsInitialPurposeAndWrongReturn() throws Exception {
        Instant actual = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        // 避开时钟正好在测试转店秒内，确保两段均落在真实请求所属北京时间日。
        var localStart = ListingRegistrationDayStoreReceipt.dayStart(ListingRegistrationDayStoreReceipt.businessDate(actual));
        Assumptions.assumeTrue(actual.isAfter(localStart.plusSeconds(1)));
        orgClockForSignedFixture(localStart);
        jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES (1,'BROKER',901)");
        clock.set(actual);
        var permissions = SigningRegistrationQualification.CORRECTION_SELLER_OPERATIONS;
        for (String permission : permissions) {
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'fixture','fixture',1,5)", permission);
            jdbc.update("INSERT INTO auth_role_permission VALUES(20,?)", permission);
        }
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(1,20,1)");
        var state = repository.snapshot(1, actual).orElseThrow();
        var identities = state.businessIdentities();
        var generator = java.security.KeyPairGenerator.getInstance("Ed25519");
        var gatewayAuthority = generator.generateKeyPair();
        var listing = generator.generateKeyPair();
        var receipts = generator.generateKeyPair();
        long now = actual.getEpochSecond();
        var operation = AuthzRpcOperation.CHECK_LISTING_COLLABORATION_RESUBMISSION_DAY_STORE;
        var target = new ListingCollaborationResubmissionDayStoreReceipt.Target(11,5, new java.util.UUID(0, 2), new java.util.UUID(0, 3), new java.util.UUID(0, 4), 3, new java.util.UUID(0, 7), new java.util.UUID(0, 8), 1, "e".repeat(64), new java.util.UUID(0, 5), 2, "a".repeat(64), 1, 5, "b".repeat(64), "d".repeat(64), "c".repeat(64));
        var audience = ListingRegistrationStoreReceipt.CALLER;
        var digest = AuthzCanonicalHash.credentialDigest("isolated-day-command");
        var body = AuthzCanonicalHash.bodyHash("fixture-day-body".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        var binding = new RequestBinding("gateway", audience, "POST", "/listings/11/signing/registrations/" + target.signing() + "/collaboration-corrections/" + target.proposal() + "/resubmit", "/listings/11/signing/registrations/" + target.signing() + "/collaboration-corrections/" + target.proposal() + "/resubmit", List.of(),
                "fixture-day-command", null, null, body, body, nonce(), now, now + 30);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("1", state.permissionRevision(), 5, true,
                state.permissions(), null, identities, AuthzContract.ALGORITHM, "auth", null), gatewayAuthority.getPrivate());
        var hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext("1", state.permissionRevision(), state.credentialEpoch(),
                hash, permissions, audience, binding.requestId(), null, null, body,
                AuthzCanonicalHash.resolveRequestHashFromDigest(digest, binding), binding.nonce(), now, now + 30, now + 30,
                identities, AuthzContract.ALGORITHM, "auth", null), gatewayAuthority.getPrivate());
        var fresh = AuthzSignature.sign(new AuthzFreshness("1", state.permissionRevision(), state.credentialEpoch(),
                AuthorizationStatus.ACTIVE, hash, now, now+25, binding.nonce(), AuthzContract.ALGORITHM, "auth", null),
                gatewayAuthority.getPrivate());
        var ingress = new AuthzResponse(snapshot, context, fresh);
        var holder = collaborationResubmissionServiceProof(target, ingress, binding, operation, listing);
        var source = new ListingRegistrationStoreAdmission(repository, java.util.Map.of("auth", gatewayAuthority.getPublic()),
                java.util.Map.of("listing", listing.getPublic()), java.util.Set.of(operation), clock);
        var receipt = source.checkAndIssueCollaborationResubmission(target, binding, digest, ingress, holder, "receipt", receipts.getPrivate());
        receipt.verify(target, ingress, binding, digest, holder, java.util.Map.of("receipt", receipts.getPublic()), actual);
        assertEquals(501L, receipt.attributed().business());
        assertEquals(502L, receipt.current().business());
        assertEquals(1L, receipt.attributed().mappingVersion());
        var drifted = new ListingCollaborationResubmissionDayStoreReceipt.Target(11,5, new java.util.UUID(0, 2), new java.util.UUID(0, 3), new java.util.UUID(0, 4), 3, new java.util.UUID(0, 7), new java.util.UUID(0, 8), 1, "e".repeat(64), new java.util.UUID(0, 9), 2, "a".repeat(64), 1, 5, "b".repeat(64), "d".repeat(64), "c".repeat(64));
        assertThrows(AuthzException.class, () -> receipt.verify(drifted, ingress, binding, digest, holder,
                java.util.Map.of("receipt", receipts.getPublic()), actual));
        var oldPurpose = collaborationResubmissionServiceProof(target, ingress, binding, AuthzRpcOperation.CHECK_LISTING_SINGLE_SIGNING_RESUBMISSION_DAY_STORE, listing);
        assertThrows(AuthzException.class, () -> source.checkAndIssueCollaborationResubmission(target, binding, digest, ingress, oldPurpose,
                "receipt", receipts.getPrivate()));
        assertEquals(AuthzErrorCode.EXPIRED, assertThrows(AuthzException.class,
                () -> receipt.verify(target, ingress, binding, digest, holder, java.util.Map.of("receipt", receipts.getPublic()),
                        Instant.ofEpochSecond(receipt.expiresAt()))).code());
        var changed = new RequestBinding("gateway", audience, "POST", "/listings/11/signing/registrations/" + target.signing() + "/collaboration-corrections/" + target.proposal() + "/resubmit", "/listings/11/signing/registrations/" + target.signing() + "/collaboration-corrections/" + target.proposal() + "/resubmit", List.of(),
                binding.requestId(), null, null, "0".repeat(64), body, binding.nonce(), now, now+30);
        assertThrows(AuthzException.class, () -> receipt.verify(target, ingress, changed, digest, holder,
                java.util.Map.of("receipt", receipts.getPublic()), actual));
        assertEquals(AuthzErrorCode.REPLAY_DETECTED, assertThrows(AuthzException.class,
                () -> source.checkAndIssueCollaborationResubmission(target, binding, digest, ingress, holder, "receipt", receipts.getPrivate())).code());
    }

    private CallerProof collaborationResubmissionServiceProof(ListingCollaborationResubmissionDayStoreReceipt.Target target, AuthzResponse ingress,
            RequestBinding binding, AuthzRpcOperation op, java.security.KeyPair listing) {
        long now = clock.instant().getEpochSecond();
        return AuthzSignature.sign(new CallerProof(ListingRegistrationStoreReceipt.CALLER, "auth-service", op,
                java.util.UUID.randomUUID().toString(), ListingCollaborationResubmissionDayStoreReceipt.callerHash(target, ingress, binding),
                nonce(), now, now + 15, AuthzContract.ALGORITHM, "listing", null), listing.getPrivate());
    }

    @Test void signedCollaborationRegistrationUsesSubmittingSellerDayWithoutBorrowingSinglePurpose() throws Exception {
        Instant actual = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        // 避开时钟正好在测试转店秒内，确保两段均落在真实请求所属北京时间日。
        var localStart = ListingRegistrationDayStoreReceipt.dayStart(ListingRegistrationDayStoreReceipt.businessDate(actual));
        Assumptions.assumeTrue(actual.isAfter(localStart.plusSeconds(1)));
        orgClockForSignedFixture(localStart);
        clock.set(localStart.minusSeconds(110));
        org.addPrimaryMember(admin,103,2);
        clock.set(localStart.plusSeconds(1));
        org.movePrimaryMember(admin,103,2,101);
        jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES (1,'BROKER',901),(2,'BROKER',902)");
        clock.set(actual);
        var permissions = ListingCollaborationRegistrationDayStoreReceipt.REQUIRED_OPERATIONS;
        for (String permission : permissions) {
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'fixture','fixture',1,5)", permission);
            jdbc.update("INSERT INTO auth_role_permission VALUES(20,?)", permission);
        }
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(1,20,1)");
        for(String permission:SigningRegistrationQualification.BUYER_OPERATIONS) {
            if(jdbc.queryForObject("SELECT COUNT(*) FROM auth_permission WHERE permission_code=?",Integer.class,permission)==0)
                jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'fixture','fixture',1,5)",permission);
            jdbc.update("INSERT INTO auth_role_permission VALUES(10,?)",permission);
        }
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(2,10,1)");
        jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=1");
        var state = repository.snapshot(1, actual).orElseThrow();
        var identities = state.businessIdentities();
        var generator = java.security.KeyPairGenerator.getInstance("Ed25519");
        var gatewayAuthority = generator.generateKeyPair();
        var listing = generator.generateKeyPair();
        var receipts = generator.generateKeyPair();
        long now = actual.getEpochSecond();
        var operation = AuthzRpcOperation.CHECK_LISTING_COLLABORATION_REGISTRATION_DAY_STORE;
        var target = new ListingCollaborationRegistrationDayStoreReceipt.Target(11,5, new java.util.UUID(0, 9), 1, new java.util.UUID(0, 1), new java.util.UUID(0, 2), new java.util.UUID(0, 3), "a".repeat(64), "b".repeat(64), "c".repeat(64));
        var audience = ListingRegistrationStoreReceipt.CALLER;
        var digest = AuthzCanonicalHash.credentialDigest("isolated-day-command");
        var body = AuthzCanonicalHash.bodyHash("fixture-day-body".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        var binding = new RequestBinding("gateway", audience, "POST", "/listings/11/signing/collaborations/" + target.collaboration() + "/registration", "/listings/11/signing/collaborations/" + target.collaboration() + "/registration", List.of(),
                "fixture-day-command", null, null, body, body, nonce(), now, now + 30);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("1", state.permissionRevision(), 5, true,
                state.permissions(), null, identities, AuthzContract.ALGORITHM, "auth", null), gatewayAuthority.getPrivate());
        var hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext("1", state.permissionRevision(), state.credentialEpoch(),
                hash, permissions, audience, binding.requestId(), null, null, body,
                AuthzCanonicalHash.resolveRequestHashFromDigest(digest, binding), binding.nonce(), now, now + 30, now + 30,
                identities, AuthzContract.ALGORITHM, "auth", null), gatewayAuthority.getPrivate());
        var fresh = AuthzSignature.sign(new AuthzFreshness("1", state.permissionRevision(), state.credentialEpoch(),
                AuthorizationStatus.ACTIVE, hash, now, now+25, binding.nonce(), AuthzContract.ALGORITHM, "auth", null),
                gatewayAuthority.getPrivate());
        var ingress = new AuthzResponse(snapshot, context, fresh);
        var holder = collaborationRegistrationServiceProof(target, ingress, binding, operation, listing);
        var source = new ListingRegistrationStoreAdmission(repository, java.util.Map.of("auth", gatewayAuthority.getPublic()),
                java.util.Map.of("listing", listing.getPublic()), java.util.Set.of(operation), clock);
        var receipt = source.checkAndIssueCollaborationRegistration(target, binding, digest, ingress, holder, "receipt", receipts.getPrivate());
        receipt.verify(target, ingress, binding, digest, holder, java.util.Map.of("receipt", receipts.getPublic()), actual);
        assertEquals(501L, receipt.attributed().business());
        assertEquals(502L, receipt.current().business());
        assertEquals(1L, receipt.attributed().mappingVersion());
        var drifted = new ListingCollaborationRegistrationDayStoreReceipt.Target(11,5, new java.util.UUID(0, 9), 1, new java.util.UUID(0, 1), new java.util.UUID(0, 2), new java.util.UUID(0, 3), "a".repeat(64), "b".repeat(64), "d".repeat(64));
        assertThrows(AuthzException.class, () -> receipt.verify(drifted, ingress, binding, digest, holder,
                java.util.Map.of("receipt", receipts.getPublic()), actual));
        var oldPurpose = collaborationRegistrationServiceProof(target, ingress, binding, AuthzRpcOperation.CHECK_LISTING_SINGLE_SIGNING_SUBMISSION_DAY_STORE, listing);
        assertThrows(AuthzException.class, () -> source.checkAndIssueCollaborationRegistration(target, binding, digest, ingress, oldPurpose,
                "receipt", receipts.getPrivate()));
        assertEquals(AuthzErrorCode.EXPIRED, assertThrows(AuthzException.class,
                () -> receipt.verify(target, ingress, binding, digest, holder, java.util.Map.of("receipt", receipts.getPublic()),
                        Instant.ofEpochSecond(receipt.expiresAt()))).code());
        var changed = new RequestBinding("gateway", audience, "POST", "/listings/11/signing/collaborations/" + target.collaboration() + "/registration", "/listings/11/signing/collaborations/" + target.collaboration() + "/registration", List.of(),
                binding.requestId(), null, null, "0".repeat(64), body, binding.nonce(), now, now+30);
        assertThrows(AuthzException.class, () -> receipt.verify(target, ingress, changed, digest, holder,
                java.util.Map.of("receipt", receipts.getPublic()), actual));
        assertEquals(AuthzErrorCode.REPLAY_DETECTED, assertThrows(AuthzException.class,
                () -> source.checkAndIssueCollaborationRegistration(target, binding, digest, ingress, holder, "receipt", receipts.getPrivate())).code());
        // 双方登记日各自使用日首真实门店，同日两位经纪均调店，不让现店或邀请日代替。
        assertFalse(target.hasBuyer());assertNull(receipt.buyerAttributed());assertNull(receipt.buyerCurrent());
        var both=new ListingCollaborationRegistrationDayStoreReceipt.Target(target.listing(),target.version(),target.collaboration(),
                target.collaborationVersion(),target.draft(),target.signing(),target.hold(),target.invitationDigest(),target.declarationsDigest(),
                target.partyProofDigest(),2L,902L);
        var bothProof=collaborationRegistrationServiceProof(both,ingress,binding,operation,listing);
        var dual=source.checkAndIssueCollaborationRegistration(both,binding,digest,ingress,bothProof,"receipt",receipts.getPrivate());
        dual.verify(both,ingress,binding,digest,bothProof,Map.of("receipt",receipts.getPublic()),actual);
        assertEquals(501,dual.attributed().business());assertEquals(502,dual.current().business());
        assertEquals(503,dual.buyerAttributed().business());assertEquals(501,dual.buyerCurrent().business());
        assertNotEquals(receipt.requestHash(),dual.requestHash());
        assertThrows(AuthzException.class,()->receipt.verify(both,ingress,binding,digest,bothProof,Map.of("receipt",receipts.getPublic()),actual));
        var altered=new ListingCollaborationRegistrationDayStoreReceipt(dual.actor(),dual.company(),dual.broker(),dual.day(),dual.target(),
                dual.attributed(),dual.current(),dual.requestHash(),dual.proofHash(),dual.keyId(),dual.issuedAt(),dual.expiresAt(),dual.signature(),
                dual.buyerCurrent(),dual.buyerAttributed());
        assertThrows(AuthzException.class,()->altered.verify(both,ingress,binding,digest,bothProof,Map.of("receipt",receipts.getPublic()),actual));
        var changedBuyer=new ListingCollaborationRegistrationDayStoreReceipt.Target(target.listing(),target.version(),target.collaboration(),
                target.collaborationVersion(),target.draft(),target.signing(),target.hold(),target.invitationDigest(),target.declarationsDigest(),
                target.partyProofDigest(),2L,999L);
        assertThrows(AuthzException.class,()->dual.verify(changedBuyer,ingress,binding,digest,bothProof,Map.of("receipt",receipts.getPublic()),actual));
        var unknownBuyerProof=collaborationRegistrationServiceProof(changedBuyer,ingress,binding,operation,listing);
        assertThrows(AuthzException.class,()->source.checkAndIssueCollaborationRegistration(changedBuyer,binding,digest,ingress,unknownBuyerProof,"receipt",receipts.getPrivate()));
        var sameBuyer=new ListingCollaborationRegistrationDayStoreReceipt.Target(target.listing(),target.version(),target.collaboration(),
                target.collaborationVersion(),target.draft(),target.signing(),target.hold(),target.invitationDigest(),target.declarationsDigest(),
                target.partyProofDigest(),1L,901L);
        var sameProof=collaborationRegistrationServiceProof(sameBuyer,ingress,binding,operation,listing);
        assertThrows(AuthzException.class,()->source.checkAndIssueCollaborationRegistration(sameBuyer,binding,digest,ingress,sameProof,"receipt",receipts.getPrivate()));
        // 买方角色的实际授权有效期更短时，双侧证明不得持有更久。
        jdbc.update("UPDATE auth_user_role SET valid_until=? WHERE user_id=2 AND role_id=10",java.sql.Timestamp.from(actual.plusSeconds(2)));
        var shortProof=collaborationRegistrationServiceProof(both,ingress,binding,operation,listing);
        var shorter=source.checkAndIssueCollaborationRegistration(both,binding,digest,ingress,shortProof,"receipt",receipts.getPrivate());
        assertTrue(shorter.expiresAt()<=actual.plusSeconds(2).getEpochSecond());
        jdbc.update("UPDATE auth_user_role SET valid_until=NULL WHERE user_id=2 AND role_id=10");
        jdbc.update("UPDATE user_account SET business_admin=1 WHERE id=2");
        jdbc.update("UPDATE auth_user_role SET active=0 WHERE user_id=2 AND role_id=10");
        var removedProof=collaborationRegistrationServiceProof(both,ingress,binding,operation,listing);
        assertThrows(AuthzException.class,()->source.checkAndIssueCollaborationRegistration(both,binding,digest,ingress,removedProof,"receipt",receipts.getPrivate()));
        System.out.println("SIGNED_DUAL_COLLABORATION_REGISTRATION_DISTINCT_DAY_STORE_ROLE_AND_DEADLINE_OK");
    }

    private CallerProof collaborationRegistrationServiceProof(ListingCollaborationRegistrationDayStoreReceipt.Target target, AuthzResponse ingress,
            RequestBinding binding, AuthzRpcOperation op, java.security.KeyPair listing) {
        long now = clock.instant().getEpochSecond();
        return AuthzSignature.sign(new CallerProof(ListingRegistrationStoreReceipt.CALLER, "auth-service", op,
                java.util.UUID.randomUUID().toString(), ListingCollaborationRegistrationDayStoreReceipt.callerHash(target, ingress, binding),
                nonce(), now, now + 15, AuthzContract.ALGORITHM, "listing", null), listing.getPrivate());
    }

    @Test void salesReportScopeUsesCurrentPureRoleRosterStableIdentityAndExactOrigin() throws Exception {
        var actual=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        clock.set(actual.minusSeconds(2));
        jdbc.update("INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id) VALUES(105,'FIN','职能部','DEPARTMENT',100,NULL)");
        jdbc.update("INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) VALUES(4,'sales-support-fixture','test-only','支持人员','UNKNOWN','test',0)");
        jdbc.update("INSERT INTO auth_user_authorization_state(user_id,permission_revision,credential_epoch,status) VALUES(4,1,1,'ACTIVE')");
        org.addPrimaryMember(admin,101,1);org.addPrimaryMember(admin,101,2);org.addPrimaryMember(admin,101,4);
        org.addPrimaryMember(admin,105,3);
        jdbc.update("UPDATE user_account SET display_name='同名经纪人' WHERE id IN (1,2)");
        jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES(1,'BROKER',901),(2,'BROKER',902)");
        for(String permission:List.of(SalesReportScopeReceipt.OWN,SalesReportScopeReceipt.STORE,SalesReportScopeReceipt.ALL,SalesReportScopeReceipt.RANK))
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'business','fixture',1,5)",permission);
        jdbc.update("INSERT INTO auth_role(id,role_code,role_name,active,assignable,deleted) VALUES (51,'TEST_STORE','fixture',1,1,0),(52,'TEST_RANK','fixture',1,1,0)");
        jdbc.update("INSERT INTO auth_role_permission VALUES(10,?),(10,?),(20,?),(51,?),(52,?),(52,?)",
                SalesReportScopeReceipt.OWN,SalesReportScopeReceipt.RANK,SalesReportScopeReceipt.ALL,
                SalesReportScopeReceipt.STORE,SalesReportScopeReceipt.RANK,SalesReportScopeReceipt.OWN);
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(1,10,1),(2,10,1),(2,51,1),(3,20,1),(4,52,1)");
        jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=1");
        clock.set(actual);
        var issuer=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var platform=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var tokenProps=new AuthTokenProperties();tokenProps.setSecret("isolated-sales-scope-test-secret");
        var tokens=new AuthTokenService(tokenProps,new InMemoryTokenRevocationStore());tokens.initialize();
        var config=new com.bkanent.auth.config.AuthAuthorizationProperties(){@Override public java.security.PrivateKey signingKey(){return issuer.getPrivate();}};
        config.setResponseKeyId("sales-authority");config.setResponsePublicKey(com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(issuer.getPublic()));
        var trusted=new com.bkanent.auth.config.AuthAuthorizationProperties.TrustedCaller();
        trusted.setService(SalesReportScopeReceipt.CALLER);
        trusted.setPublicKey(com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(platform.getPublic()));
        trusted.setAudiences(java.util.Set.of(SalesReportScopeReceipt.CALLER));trusted.setOperations(java.util.Set.of(SalesReportScopeReceipt.RPC.name()));
        trusted.setPermissionCodes(java.util.Set.of(SalesReportScopeReceipt.OWN,SalesReportScopeReceipt.STORE,SalesReportScopeReceipt.ALL,SalesReportScopeReceipt.RANK));
        config.setTrustedCallers(Map.of("sales-platform",trusted));
        var provider=new com.bkanent.auth.rpc.AuthAuthorizationRpcServiceImpl(tokens,repository,config,clock);
        var keys=Map.of("sales-authority",issuer.getPublic());
        String base="/platform-operations/analytics/sales-reports/v1",month="2026-11",monthPath=base+"/months/"+month;
        var own=new SalesReportScopeReceipt.Target(month,SalesReportScopeReceipt.Scope.PERSONAL);
        var store=new SalesReportScopeReceipt.Target(month,SalesReportScopeReceipt.Scope.STORE);
        var all=new SalesReportScopeReceipt.Target(month,SalesReportScopeReceipt.Scope.COMPANY);
        var rank=new SalesReportScopeReceipt.Target(month,SalesReportScopeReceipt.Scope.RANKING_STORE);
        var ownRequest=salesRequest(1,own,"GET",monthPath,List.of(new RequestBinding.QueryParameter("scope","PERSONAL")),issuer,platform);
        var personal=provider.checkSalesReportScope(own,ownRequest.binding(),ownRequest.credential(),ownRequest.ingress(),ownRequest.proof());
        personal.verify(own,ownRequest.ingress(),ownRequest.binding(),ownRequest.credential(),ownRequest.proof(),keys,actual);
        personal.verifyScope(own,keys,actual);
        assertEquals(1,personal.actor());assertEquals(901L,personal.broker());assertEquals(101L,personal.storeOrg());assertEquals(501L,personal.storeBusiness());
        assertEquals(100,personal.company());assertTrue(personal.members().isEmpty());
        var storeRequest=salesRequest(2,store,"GET",monthPath+"/versions/3",List.of(new RequestBinding.QueryParameter("scope","STORE")),issuer,platform);
        var scoped=provider.checkSalesReportScope(store,storeRequest.binding(),storeRequest.credential(),storeRequest.ingress(),storeRequest.proof());
        assertEquals(101L,scoped.storeOrg());assertNull(scoped.broker());assertTrue(scoped.members().isEmpty());
        var companyRequest=salesRequest(3,all,"POST",monthPath+"/refresh",List.of(new RequestBinding.QueryParameter("scope","COMPANY")),issuer,platform);
        var company=provider.checkSalesReportScope(all,companyRequest.binding(),companyRequest.credential(),companyRequest.ingress(),companyRequest.proof());
        assertEquals(100,company.company());assertNull(company.storeOrg());assertNull(company.broker());
        var rankQuery=List.of(new RequestBinding.QueryParameter("month",month),new RequestBinding.QueryParameter("metric","SIGNED_COUNT"));
        var rankRequest=salesRequest(1,rank,"GET",base+"/rankings",rankQuery,issuer,platform);
        var roster=provider.checkSalesReportScope(rank,rankRequest.binding(),rankRequest.credential(),rankRequest.ingress(),rankRequest.proof());
        assertEquals(List.of(new SalesReportScopeReceipt.Member(1,901L,"同名经纪人"),
                new SalesReportScopeReceipt.Member(2,902L,"同名经纪人"),new SalesReportScopeReceipt.Member(4,null,"支持人员")),roster.members());
        roster.verifyScope(rank,keys,actual);
        assertNotEquals(personal.digest(),roster.digest());
        var badRoster=new SalesReportScopeReceipt(roster.target(),roster.actor(),roster.company(),roster.broker(),roster.storeOrg(),roster.storeBusiness(),
                List.of(new SalesReportScopeReceipt.Member(1,901L,"篡改姓名")),roster.permissionRevision(),roster.credentialEpoch(),
                roster.requestHash(),roster.proofHash(),roster.keyId(),roster.issuedAtEpochSecond(),roster.expiresAtEpochSecond(),roster.signature());
        assertThrows(AuthzException.class,()->badRoster.verifyScope(rank,keys,actual));
        assertThrows(AuthzException.class,()->roster.verifyScope(own,keys,actual));
        assertEquals(AuthzErrorCode.EXPIRED,assertThrows(AuthzException.class,()->roster.verifyScope(rank,keys,Instant.ofEpochSecond(roster.expiresAtEpochSecond()))).code());
        assertThrows(AuthzException.class,()->provider.checkSalesReportScope(rank,rankRequest.binding(),rankRequest.credential(),rankRequest.ingress(),rankRequest.proof()));
        // 普通排行权不产生报告范围；明细/部门/本人范围均按现行真实角色检查。
        for(var attempt:List.of(
                salesRequest(1,all,"GET",monthPath,List.of(new RequestBinding.QueryParameter("scope","COMPANY")),issuer,platform),
                salesRequest(1,store,"GET",monthPath,List.of(new RequestBinding.QueryParameter("scope","STORE")),issuer,platform),
                salesRequest(4,own,"GET",monthPath,List.of(new RequestBinding.QueryParameter("scope","PERSONAL")),issuer,platform),
                salesRequest(2,store,"GET",monthPath,List.of(new RequestBinding.QueryParameter("scope","STORE"),new RequestBinding.QueryParameter("store","102")),issuer,platform),
                salesRequest(2,store,"GET",monthPath,List.of(new RequestBinding.QueryParameter("scope","STORE"),new RequestBinding.QueryParameter("scope","COMPANY")),issuer,platform),
                salesRequest(2,store,"GET",base+"/months/2026-10",List.of(new RequestBinding.QueryParameter("scope","STORE")),issuer,platform),
                salesRequest(1,rank,"GET",base+"/rankings",List.of(new RequestBinding.QueryParameter("month",month),new RequestBinding.QueryParameter("employeeId","2")),issuer,platform)))
            assertThrows(AuthzException.class,()->provider.checkSalesReportScope(attempt.target(),attempt.binding(),attempt.credential(),attempt.ingress(),attempt.proof()));
        jdbc.update("UPDATE auth_user_role SET active=0 WHERE user_id=1 AND role_id=10");
        var revoked=salesRequest(1,rank,"GET",base+"/rankings",rankQuery,issuer,platform);
        assertThrows(AuthzException.class,()->provider.checkSalesReportScope(rank,revoked.binding(),revoked.credential(),revoked.ingress(),revoked.proof()));
        jdbc.update("UPDATE auth_user_role SET active=1 WHERE user_id=1 AND role_id=10");
        var stale=salesRequest(1,rank,"GET",base+"/rankings",rankQuery,issuer,platform);
        jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=0");
        clock.set(actual.plusSeconds(1));org.movePrimaryMember(admin,101,1,102);jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=1");
        assertThrows(AuthzException.class,()->provider.checkSalesReportScope(rank,stale.binding(),stale.credential(),stale.ingress(),stale.proof()));
        var moved=salesRequest(1,rank,"GET",base+"/rankings",rankQuery,issuer,platform);
        var newRoster=provider.checkSalesReportScope(rank,moved.binding(),moved.credential(),moved.ingress(),moved.proof());
        assertEquals(102L,newRoster.storeOrg());assertEquals(List.of(new SalesReportScopeReceipt.Member(1,901L,"同名经纪人")),newRoster.members());
        System.out.println("SALES_SCOPE_REAL_AUTH_EXACT_ORIGIN_CURRENT_ROLE_AND_ROSTER_OK");
    }

    private record SalesRequest(SalesReportScopeReceipt.Target target,RequestBinding binding,String credential,AuthzResponse ingress,CallerProof proof){}
    private SalesRequest salesRequest(long actor,SalesReportScopeReceipt.Target target,String method,String path,
            List<RequestBinding.QueryParameter> query,java.security.KeyPair issuer,java.security.KeyPair platform){
        var facts=repository.snapshot(actor,clock.instant()).orElseThrow();long now=clock.instant().getEpochSecond();
        String body="GET".equals(method)?AuthzCanonicalHash.bodyHash(new byte[0]):"b".repeat(64),request=java.util.UUID.randomUUID().toString(),user=Long.toString(actor);
        var binding=new RequestBinding("gateway",SalesReportScopeReceipt.CALLER,method,path,path,query,request,null,null,body,body,nonce(),now,now+30);
        String credential=AuthzCanonicalHash.credentialDigest("isolated-sales-scope-fixture");
        var snap=AuthzSignature.sign(new AuthorizationSnapshot(user,facts.permissionRevision(),facts.catalogVersion(),facts.businessAdmin(),
                facts.permissions(),null,facts.businessIdentities(),AuthzContract.ALGORITHM,"sales-authority",null),issuer.getPrivate());
        String digest=AuthzCanonicalHash.snapshotHash(snap);
        var context=AuthzSignature.sign(new AuthorizationContext(user,facts.permissionRevision(),facts.credentialEpoch(),digest,
                AuthzOperationPolicy.contextOperations(facts.permissions()),SalesReportScopeReceipt.CALLER,request,null,null,body,
                AuthzCanonicalHash.resolveRequestHashFromDigest(credential,binding),binding.nonce(),now,now+30,now+30,
                facts.businessIdentities(),AuthzContract.ALGORITHM,"sales-authority",null),issuer.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness(user,facts.permissionRevision(),facts.credentialEpoch(),AuthorizationStatus.ACTIVE,
                digest,now,now+25,binding.nonce(),AuthzContract.ALGORITHM,"sales-authority",null),issuer.getPrivate());
        var ingress=new AuthzResponse(snap,context,fresh);
        var proof=AuthzSignature.sign(new CallerProof(SalesReportScopeReceipt.CALLER,"auth-service",SalesReportScopeReceipt.RPC,
                java.util.UUID.randomUUID().toString(),SalesReportScopeReceipt.callerHash(target,ingress,binding),nonce(),now,now+5,
                AuthzContract.ALGORITHM,"sales-platform",null),platform.getPrivate());
        return new SalesRequest(target,binding,credential,ingress,proof);
    }

    @Test void reviewAssigneesUseRealCurrentMembershipAndExactReviewPermission() throws Exception {
        Instant actual=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var day=ListingRegistrationDayStoreReceipt.dayStart(ListingRegistrationDayStoreReceipt.businessDate(actual));
        Assumptions.assumeTrue(actual.isAfter(day.plusSeconds(3)));
        clock.set(day.minusSeconds(60));
        jdbc.update("INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) VALUES(4,'review-support-fixture','test-only','支持人员','UNKNOWN','test',0),(5,'review-stale-fixture','test-only','禁用人员','UNKNOWN','test',0)");
        jdbc.update("INSERT INTO auth_user_authorization_state(user_id,permission_revision,credential_epoch,status) VALUES(4,1,1,'ACTIVE'),(5,1,1,'ACTIVE')");
        org.addPrimaryMember(admin,101,1);org.addPrimaryMember(admin,102,2);org.addPrimaryMember(admin,101,4);org.addPrimaryMember(admin,101,5);
        jdbc.update("UPDATE user_account SET account_status='DISABLED' WHERE id=5");
        jdbc.update("UPDATE user_account SET display_name='同名员工' WHERE id IN (1,4)");
        String write=ReviewAssigneeScopeReceipt.WRITE,confirm=ReviewAssigneeScopeReceipt.CONFIRM;
        for(String permission:List.of(write,confirm,ReviewAssigneeScopeReceipt.ACTION_READ,ReviewAssigneeScopeReceipt.ACTION_FEEDBACK))
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'business','fixture',1,5)",permission);
        jdbc.update("INSERT INTO auth_role_permission VALUES(10,?),(10,?)",write,confirm);
        jdbc.update("INSERT INTO auth_role(id,role_code,role_name) VALUES(61,'REVIEW_OWNER_TEST','本人行动')");
        jdbc.update("INSERT INTO auth_role_permission VALUES(61,?),(61,?)",ReviewAssigneeScopeReceipt.ACTION_READ,ReviewAssigneeScopeReceipt.ACTION_FEEDBACK);
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(1,10,1),(2,10,1),(1,61,1),(4,61,1)");
        jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=1");
        clock.set(actual);
        var issuer=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var platform=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var tokenProps=new AuthTokenProperties();tokenProps.setSecret("isolated-review-assignee-test-secret");
        var tokens=new AuthTokenService(tokenProps,new InMemoryTokenRevocationStore());tokens.initialize();
        var config=new com.bkanent.auth.config.AuthAuthorizationProperties(){@Override public java.security.PrivateKey signingKey(){return issuer.getPrivate();}};
        config.setResponseKeyId("review-authority");config.setResponsePublicKey(com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(issuer.getPublic()));
        var trusted=new com.bkanent.auth.config.AuthAuthorizationProperties.TrustedCaller();
        trusted.setService(ReviewAssigneeScopeReceipt.CALLER);
        trusted.setPublicKey(com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(platform.getPublic()));
        trusted.setAudiences(java.util.Set.of(ReviewAssigneeScopeReceipt.CALLER));trusted.setOperations(java.util.Set.of(ReviewAssigneeScopeReceipt.RPC.name()));
        trusted.setPermissionCodes(java.util.Set.of(write,confirm));
        config.setTrustedCallers(Map.of("review-platform",trusted));
        var provider=new com.bkanent.auth.rpc.AuthAuthorizationRpcServiceImpl(tokens,repository,config,clock);
        var keys=Map.of("review-authority",issuer.getPublic());
        String root="/platform-operations/reviews",id="07baf138-5643-4d8c-8fdf-67b9b7b74653";
        var attempt=reviewRequest(1,write,"GET",root+"/assignees",List.of(),issuer,platform);
        var roster=provider.checkReviewAssigneeScope(write,attempt.binding(),attempt.credential(),attempt.ingress(),attempt.proof());
        roster.verify(write,attempt.ingress(),attempt.binding(),attempt.credential(),attempt.proof(),keys,actual);
        assertEquals(101L,roster.storeOrg());assertEquals(501L,roster.storeBusiness());assertEquals(100L,roster.company());
        assertEquals(List.of(new ReviewAssigneeScopeReceipt.Member(1,"同名员工"),new ReviewAssigneeScopeReceipt.Member(4,"同名员工")),roster.members());
        assertThrows(AuthzException.class,()->provider.checkReviewAssigneeScope(write,attempt.binding(),attempt.credential(),attempt.ingress(),attempt.proof()));
        assertEquals(AuthzErrorCode.EXPIRED,assertThrows(AuthzException.class,()->roster.verify(write,attempt.ingress(),attempt.binding(),attempt.credential(),attempt.proof(),keys,Instant.ofEpochSecond(roster.expiresAtEpochSecond()))).code());
        var other=reviewRequest(2,write,"POST",root+"/"+id+"/plans",List.of(),issuer,platform);
        var otherStore=provider.checkReviewAssigneeScope(write,other.binding(),other.credential(),other.ingress(),other.proof());
        assertEquals(102L,otherStore.storeOrg());assertTrue(otherStore.members().isEmpty());
        var approved=reviewRequest(1,confirm,"POST",root+"/"+id+"/plans/confirm",List.of(),issuer,platform);
        var confirming=provider.checkReviewAssigneeScope(confirm,approved.binding(),approved.credential(),approved.ingress(),approved.proof());
        confirming.verify(confirm,approved.ingress(),approved.binding(),approved.credential(),approved.proof(),keys,actual);
        assertThrows(AuthzException.class,()->confirming.verify(write,approved.ingress(),approved.binding(),approved.credential(),approved.proof(),keys,actual));
        var queryAttack=reviewRequest(1,write,"GET",root+"/assignees",List.of(new RequestBinding.QueryParameter("storeId","502")),issuer,platform);
        assertThrows(AuthzException.class,()->provider.checkReviewAssigneeScope(write,queryAttack.binding(),queryAttack.credential(),queryAttack.ingress(),queryAttack.proof()));
        var wrongRoute=reviewRequest(1,write,"GET","/platform-operations/analytics/sales-reports/v1/rankings",List.of(),issuer,platform);
        assertThrows(AuthzException.class,()->provider.checkReviewAssigneeScope(write,wrongRoute.binding(),wrongRoute.credential(),wrongRoute.ingress(),wrongRoute.proof()));
        var stolen=reviewRequest(1,confirm,"POST",root+"/"+id+"/plans",List.of(),issuer,platform);
        assertThrows(AuthzException.class,()->provider.checkReviewAssigneeScope(confirm,stolen.binding(),stolen.credential(),stolen.ingress(),stolen.proof()));
        var denied=reviewRequest(4,write,"GET",root+"/assignees",List.of(),issuer,platform);
        assertThrows(AuthzException.class,()->provider.checkReviewAssigneeScope(write,denied.binding(),denied.credential(),denied.ingress(),denied.proof()));
        var stale=reviewRequest(1,write,"POST",root+"/"+id+"/plans",List.of(),issuer,platform);
        jdbc.update("UPDATE auth_user_role SET active=0 WHERE user_id=1 AND role_id=10");
        assertThrows(AuthzException.class,()->provider.checkReviewAssigneeScope(write,stale.binding(),stale.credential(),stale.ingress(),stale.proof()));
        jdbc.update("UPDATE auth_user_role SET active=1 WHERE user_id=1 AND role_id=10");
        jdbc.update("UPDATE auth_user_role SET active=0 WHERE user_id=1 AND role_id=61");
        var managerOnly=reviewRequest(1,write,"GET",root+"/assignees",List.of(),issuer,platform);
        assertEquals(List.of(4L),provider.checkReviewAssigneeScope(write,managerOnly.binding(),managerOnly.credential(),managerOnly.ingress(),managerOnly.proof())
                .members().stream().map(ReviewAssigneeScopeReceipt.Member::actorId).toList());
        jdbc.update("UPDATE auth_user_role SET active=1 WHERE user_id=1 AND role_id=61");
        jdbc.update("DELETE FROM auth_role_permission WHERE role_id=61 AND permission_code=?",ReviewAssigneeScopeReceipt.ACTION_FEEDBACK);
        var lacksFeedback=reviewRequest(1,write,"GET",root+"/assignees",List.of(),issuer,platform);
        assertTrue(provider.checkReviewAssigneeScope(write,lacksFeedback.binding(),lacksFeedback.credential(),lacksFeedback.ingress(),lacksFeedback.proof()).members().isEmpty());
        jdbc.update("INSERT INTO auth_role_permission VALUES(61,?)",ReviewAssigneeScopeReceipt.ACTION_FEEDBACK);
        // 负责人调离后复用原计划确认入口重新取名单，旧名单不能凭角色或原店延续。
        jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=0");
        clock.set(actual.plusSeconds(1));org.movePrimaryMember(admin,101,4,102);
        jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=1");
        var afterMove=reviewRequest(1,confirm,"POST",root+"/"+id+"/plans/confirm",List.of(),issuer,platform);
        assertEquals(List.of(1L),provider.checkReviewAssigneeScope(confirm,afterMove.binding(),afterMove.credential(),afterMove.ingress(),afterMove.proof())
                .members().stream().map(ReviewAssigneeScopeReceipt.Member::actorId).toList());
        System.out.println("SALES33_REVIEW_ASSIGNEE_REAL_CURRENT_AUTH_SCOPE_OK");
    }

    @Test void scopedReviewDelegationUsesSignedOriginalWorkCurrentRoleAndSameStoreOnly() throws Exception {
        // 真实Gateway验签及执行绑定依赖的原Auth受管账；仅适配H2的MySQL DDL语法。
        for(String migration:List.of("20261025_authorization_account_events.sql","20261026_authorization_execution_binding.sql")){
            var ddl=Files.readString(Path.of("../sql/migrations/"+migration));
            var tables=java.util.regex.Pattern.compile("CREATE TABLE IF NOT EXISTS [\\s\\S]+?;").matcher(ddl);
            while(tables.find())jdbc.execute(tables.group().replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                    .replace(" CHARACTER SET utf8mb4 COLLATE utf8mb4_bin","").replace(" ON UPDATE CURRENT_TIMESTAMP(6)","")
                    .replace(" ENGINE=InnoDB",""));
        }
        var actual=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        clock.set(actual.minusSeconds(60));
        org.addPrimaryMember(admin,101,1);org.addPrimaryMember(admin,102,2);
        String write=ReviewScopedDelegation.WRITE,confirm=ReviewScopedDelegation.CONFIRM;
        var grants=new java.util.HashSet<String>(ReviewScopedDelegation.requiredPermissions(write));grants.add(confirm);
        grants.add(ReviewAssigneeScopeReceipt.ACTION_READ);grants.add(ReviewAssigneeScopeReceipt.ACTION_FEEDBACK);
        for(String permission:grants){
            if(jdbc.queryForObject("SELECT COUNT(*) FROM auth_permission WHERE permission_code=?",Integer.class,permission)==0)
                jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'business','fixture',1,5)",permission);
            if(jdbc.queryForObject("SELECT COUNT(*) FROM auth_role_permission WHERE role_id=10 AND permission_code=?",Integer.class,permission)==0)
                jdbc.update("INSERT INTO auth_role_permission VALUES(10,?)",permission);
        }
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(1,10,1),(2,10,1)");
        jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=1");clock.set(actual);
        var generator=java.security.KeyPairGenerator.getInstance("Ed25519");
        var issuer=generator.generateKeyPair();var gateway=generator.generateKeyPair();var agent=generator.generateKeyPair();var platform=generator.generateKeyPair();
        var tokenProps=new AuthTokenProperties();tokenProps.setSecret("isolated-scoped-review-real-authority");
        var tokens=new AuthTokenService(tokenProps,new InMemoryTokenRevocationStore());tokens.initialize();
        var account=new UserAccountEntity();account.setId(1L);String token=tokens.issueAccessToken(account);
        var config=new com.bkanent.auth.config.AuthAuthorizationProperties(){@Override public java.security.PrivateKey signingKey(){return issuer.getPrivate();}};
        config.setResponseKeyId("review-authority");config.setResponsePublicKey(com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(issuer.getPublic()));
        config.setTrustedCallers(Map.of(
                "review-gateway",scopedCaller("gateway",gateway,java.util.Set.of("RESOLVE_REQUEST_AUTHORIZATION"),java.util.Set.of("agent-service"),java.util.Set.of()),
                "review-agent",scopedCaller(ReviewScopedDelegation.AGENT,agent,java.util.Set.of("BIND_EXECUTION",ReviewScopedDelegation.RPC.name()),
                        java.util.Set.of(ReviewScopedDelegation.AGENT,ReviewScopedDelegation.TARGET),java.util.Set.of(write,confirm)),
                "review-platform",scopedCaller(ReviewScopedDelegation.TARGET,platform,java.util.Set.of(ReviewScopedDelegation.RPC.name()),
                        java.util.Set.of(ReviewScopedDelegation.TARGET),java.util.Set.of(write,confirm))));
        var provider=new com.bkanent.auth.rpc.AuthAuthorizationRpcServiceImpl(tokens,repository,config,clock);
        var keys=Map.of("review-authority",issuer.getPublic());
        var prepare=scopedReviewRequest(provider,token,write,gateway,agent,platform,actual,
                "{\"requestId\":\"original-prepare\",\"expectedContextRevision\":1}".getBytes(java.nio.charset.StandardCharsets.UTF_8),"original-prepare");
        assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,assertThrows(AuthzException.class,()->provider.checkScopedReviewDelegation(prepare.admission(),prepare.platform())).code());
        config.setScopedReviewDelegationEnabled(true);
        var receipt=provider.checkScopedReviewDelegation(prepare.admission(),prepare.platform());
        receipt.verify(prepare.admission(),prepare.platform(),keys,actual);
        assertEquals(1L,receipt.actor());assertEquals(501L,receipt.storeBusiness());assertEquals(101L,receipt.storeOrg());
        assertEquals(List.of(1L),receipt.members().stream().map(ReviewAssigneeScopeReceipt.Member::actorId).toList());
        assertEquals(List.of(write),prepare.admission().bound().context().allowedOperations());
        // 同业务原键、同一秒、新入口及新执行nonce：旧平台成功签名不能替代本次独立验权。
        var fresh=scopedReviewRequest(provider,token,write,gateway,agent,platform,actual,
                "{\"requestId\":\"original-prepare\",\"expectedContextRevision\":1}".getBytes(java.nio.charset.StandardCharsets.UTF_8),"original-prepare");
        assertEquals(prepare.admission().intent(),fresh.admission().intent());
        assertEquals(prepare.admission().bound().context().issuedAtEpochSecond(),fresh.admission().bound().context().issuedAtEpochSecond());
        assertNotEquals(prepare.admission().platformHash(),fresh.admission().platformHash());
        var reply=com.bkanent.common.rpc.ReviewScopedDelegationRpcService.Reply.issue(prepare.admission(),"{}","review-platform",platform.getPrivate(),actual);
        reply.verify(prepare.admission(),Map.of("review-platform",platform.getPublic()),actual);
        assertEquals(AuthzErrorCode.CONTEXT_CONFLICT,assertThrows(AuthzException.class,
                ()->reply.verify(fresh.admission(),Map.of("review-platform",platform.getPublic()),actual)).code());
        assertThrows(AuthzException.class,()->prepare.admission().intent().requireBody("changed".getBytes()));
        assertEquals(AuthzErrorCode.REPLAY_DETECTED,assertThrows(AuthzException.class,()->provider.checkScopedReviewDelegation(prepare.admission(),prepare.platform())).code());
        assertEquals(AuthzErrorCode.EXPIRED,assertThrows(AuthzException.class,()->receipt.requireLive(Instant.ofEpochSecond(receipt.expiresAtEpochSecond()))).code());
        var approval=scopedReviewRequest(provider,token,confirm,gateway,agent,platform,actual,
                "{\"requestId\":\"original-confirm\",\"approved\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8),"original-confirm");
        var confirmed=provider.checkScopedReviewDelegation(approval.admission(),approval.platform());
        confirmed.verify(approval.admission(),approval.platform(),keys,actual);
        assertEquals(List.of(confirm),approval.admission().bound().context().allowedOperations());
        assertThrows(AuthzException.class,()->confirmed.verify(prepare.admission(),prepare.platform(),keys,actual));
        var incoming=approval.admission();var i=incoming.intent();
        var otherStore=new ReviewScopedDelegation.Intent(i.operation(),i.actor(),i.company(),102,502,i.workId(),i.runId(),i.sessionId(),i.reviewId(),i.requestId(),i.bodyHash());
        var changed=new ReviewScopedDelegation.Admission(otherStore,incoming.original(),incoming.credentialDigest(),incoming.ingress(),incoming.execution(),incoming.bound(),incoming.agentProof());
        assertThrows(AuthzException.class,()->provider.checkScopedReviewDelegation(changed,approval.platform()));
        // 旧直达名册接口仍明确拒绝新Agent原HTTP，不能伪造平台Gateway入口。
        assertThrows(AuthzException.class,()->ReviewAssigneeScopeReceipt.requireOriginal(write,prepare.admission().ingress(),
                prepare.admission().original(),prepare.admission().credentialDigest(),actual));
        var revoked=scopedReviewRequest(provider,token,confirm,gateway,agent,platform,actual,
                "{\"requestId\":\"revoke-confirm\",\"approved\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8),"revoke-confirm");
        jdbc.update("DELETE FROM auth_role_permission WHERE role_id=10 AND permission_code=?",ReviewScopedDelegation.REPORT);
        assertThrows(AuthzException.class,()->provider.checkScopedReviewDelegation(revoked.admission(),revoked.platform()));
        jdbc.update("INSERT INTO auth_role_permission VALUES(10,?)",ReviewScopedDelegation.REPORT);
        jdbc.update("DELETE FROM auth_role_permission WHERE role_id=10 AND permission_code=?",confirm);
        assertThrows(AuthzException.class,()->provider.checkScopedReviewDelegation(revoked.admission(),revoked.platform()));
        System.out.println("REVIEW_SCOPE11_REAL_GATEWAY_AUTH_BIND_SINGLE_COMMAND_ROLE_STORE_ROSTER_REVOKE_AND_ORIGINAL_CLOSED_OK");
    }
    private static com.bkanent.auth.config.AuthAuthorizationProperties.TrustedCaller scopedCaller(String service,java.security.KeyPair key,
            java.util.Set<String> operations,java.util.Set<String> audiences,java.util.Set<String> permissions){
        var caller=new com.bkanent.auth.config.AuthAuthorizationProperties.TrustedCaller();
        caller.setService(service);caller.setPublicKey(com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(key.getPublic()));
        caller.setOperations(operations);caller.setAudiences(audiences);caller.setPermissionCodes(permissions);return caller;
    }
    private record ScopedReviewAttempt(ReviewScopedDelegation.Admission admission,CallerProof platform){}
    private ScopedReviewAttempt scopedReviewRequest(com.bkanent.auth.rpc.AuthAuthorizationRpcServiceImpl provider,String token,String operation,
            java.security.KeyPair gateway,java.security.KeyPair agent,java.security.KeyPair platform,Instant at,byte[] body,String commandId){
        long now=at.getEpochSecond();
        var intent=new ReviewScopedDelegation.Intent(operation,"1",100,101,501,"ac04601e-f070-492b-b5bf-3d09d549ccb9",
                "82d558c3-94c8-4342-9370-001c73fedbd2","f5d55a8a-2b15-4380-b1c7-46f042e09b00","07baf138-5643-4d8c-8fdf-67b9b7b74653",
                commandId,AuthzCanonicalHash.bodyHash(body));
        var original=new RequestBinding("gateway","agent-service","POST",intent.path(),intent.path(),List.of(),java.util.UUID.randomUUID().toString(),
                null,null,intent.bodyHash(),"c".repeat(64),nonce(),now,now+20);
        var originProof=AuthzSignature.sign(new CallerProof("gateway","auth-service",AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION,
                original.requestId(),AuthzCanonicalHash.resolveRequestHash(token,original),original.nonce(),now,now+20,
                AuthzContract.ALGORITHM,"review-gateway",null),gateway.getPrivate());
        var ingress=provider.resolveRequestAuthorization(token,original,originProof);
        var execution=new ExecutionBinding("agent-service",intent.actor(),intent.runId(),intent.sessionId(),List.of(operation),
                ingress.context().requestHash(),intent.executionHash(),ingress.context().policyDigest(),java.util.UUID.randomUUID().toString(),
                nonce(),now,now+20,AuthzContract.ALGORITHM);
        var execProof=AuthzSignature.sign(new CallerProof("agent-service","auth-service",AuthzRpcOperation.BIND_EXECUTION,execution.requestId(),
                AuthzCanonicalHash.executionBindingRequestHash(ingress,execution),execution.nonce(),now,now+20,AuthzContract.ALGORITHM,"review-agent",null),agent.getPrivate());
        var bound=provider.bindExecution(ingress,execution,execProof);
        var proof=ReviewScopedDelegation.sign("agent-service","platform-operations-service",
                ReviewScopedDelegation.requestDigest(intent,original,ingress,execution,bound),now+10,"review-agent",agent.getPrivate(),at);
        var admission=new ReviewScopedDelegation.Admission(intent,original,AuthzCanonicalHash.credentialDigest(token),ingress,execution,bound,proof);
        return new ScopedReviewAttempt(admission,ReviewScopedDelegation.sign("platform-operations-service","auth-service",
                admission.platformHash(),now+10,"review-platform",platform.getPrivate(),at));
    }

    private record ReviewRequest(RequestBinding binding,String credential,AuthzResponse ingress,CallerProof proof){}
    private ReviewRequest reviewRequest(long actor,String operation,String method,String path,List<RequestBinding.QueryParameter> query,
            java.security.KeyPair issuer,java.security.KeyPair platform){
        var facts=repository.snapshot(actor,clock.instant()).orElseThrow();long now=clock.instant().getEpochSecond();
        String body="GET".equals(method)?AuthzCanonicalHash.bodyHash(new byte[0]):"b".repeat(64),request=java.util.UUID.randomUUID().toString(),user=Long.toString(actor);
        var binding=new RequestBinding("gateway",ReviewAssigneeScopeReceipt.CALLER,method,path,path,query,request,null,null,body,body,nonce(),now,now+30);
        String credential=AuthzCanonicalHash.credentialDigest("isolated-review-scope-fixture");
        var snap=AuthzSignature.sign(new AuthorizationSnapshot(user,facts.permissionRevision(),facts.catalogVersion(),facts.businessAdmin(),
                facts.permissions(),null,facts.businessIdentities(),AuthzContract.ALGORITHM,"review-authority",null),issuer.getPrivate());
        String digest=AuthzCanonicalHash.snapshotHash(snap);
        var context=AuthzSignature.sign(new AuthorizationContext(user,facts.permissionRevision(),facts.credentialEpoch(),digest,
                AuthzOperationPolicy.contextOperations(facts.permissions()),ReviewAssigneeScopeReceipt.CALLER,request,null,null,body,
                AuthzCanonicalHash.resolveRequestHashFromDigest(credential,binding),binding.nonce(),now,now+30,now+30,
                facts.businessIdentities(),AuthzContract.ALGORITHM,"review-authority",null),issuer.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness(user,facts.permissionRevision(),facts.credentialEpoch(),AuthorizationStatus.ACTIVE,
                digest,now,now+25,binding.nonce(),AuthzContract.ALGORITHM,"review-authority",null),issuer.getPrivate());
        var ingress=new AuthzResponse(snap,context,fresh);
        var proof=AuthzSignature.sign(new CallerProof(ReviewAssigneeScopeReceipt.CALLER,"auth-service",ReviewAssigneeScopeReceipt.RPC,
                java.util.UUID.randomUUID().toString(),ReviewAssigneeScopeReceipt.callerHash(operation,ingress,binding),nonce(),now,now+5,
                AuthzContract.ALGORITHM,"review-platform",null),platform.getPrivate());
        return new ReviewRequest(binding,credential,ingress,proof);
    }

    @Test void commissionManagerProofUsesExplicitRoleAndCurrentNotOriginalStore() throws Exception {
        Instant actual=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var day=ListingRegistrationDayStoreReceipt.dayStart(ListingRegistrationDayStoreReceipt.businessDate(actual));
        Assumptions.assumeTrue(actual.isAfter(day.plusSeconds(3)));
        clock.set(day.minusSeconds(60));
        org.addPrimaryMember(admin,101,1);
        org.addPrimaryMember(admin,102,2);
        clock.set(day.plusSeconds(1));
        org.movePrimaryMember(admin,101,1,102);
        jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES(1,'BROKER',901)");
        String op=ListingCommissionReviewStoreReceipt.OPERATION;
        jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'listing','fixture',1,5)",op);
        jdbc.update("INSERT INTO auth_role_permission VALUES (10,?)",op);
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(2,10,1)");
        jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=1");
        clock.set(actual);
        var manager=repository.snapshot(2,actual).orElseThrow();
        var generator=java.security.KeyPairGenerator.getInstance("Ed25519");
        var issuer=generator.generateKeyPair();var listing=generator.generateKeyPair();
        var tokenProps=new AuthTokenProperties();tokenProps.setSecret("isolated-commission-manager-test-secret");
        var tokens=new AuthTokenService(tokenProps,new InMemoryTokenRevocationStore());tokens.initialize();
        var authConfig=new com.bkanent.auth.config.AuthAuthorizationProperties(){
            @Override public java.security.PrivateKey signingKey(){return issuer.getPrivate();}
        };
        authConfig.setResponseKeyId("commission-authority");
        authConfig.setResponsePublicKey(com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(issuer.getPublic()));
        var trusted=new com.bkanent.auth.config.AuthAuthorizationProperties.TrustedCaller();
        trusted.setService(ListingCommissionReviewStoreReceipt.CALLER);
        trusted.setPublicKey(com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(listing.getPublic()));
        trusted.setAudiences(java.util.Set.of(ListingCommissionReviewStoreReceipt.CALLER));
        trusted.setOperations(java.util.Set.of(ListingCommissionReviewStoreReceipt.RPC.name()));
        trusted.setPermissionCodes(java.util.Set.of(op));
        authConfig.setTrustedCallers(Map.of("commission-listing",trusted));
        var provider=new com.bkanent.auth.rpc.AuthAuthorizationRpcServiceImpl(tokens,repository,authConfig,clock);
        String commissionId=java.util.UUID.randomUUID().toString(), audience=ListingCommissionReviewStoreReceipt.CALLER;
        var target=new ListingCommissionReviewStoreReceipt.Target(commissionId,3,"a".repeat(64),1,901,100);
        String path="/listings/commissions/"+commissionId+"/review-issue/v1";
        long now=actual.getEpochSecond();
        String credential=AuthzCanonicalHash.credentialDigest("isolated-commission-review"),body="b".repeat(64);
        var original=new RequestBinding("gateway",audience,"POST",path,path,List.of(),"commission-command",null,null,body,body,nonce(),now,now+30);
        var snap=AuthzSignature.sign(new AuthorizationSnapshot("2",manager.permissionRevision(),manager.catalogVersion(),manager.businessAdmin(),
                manager.permissions(),null,manager.businessIdentities(),AuthzContract.ALGORITHM,"commission-authority",null),issuer.getPrivate());
        String digest=AuthzCanonicalHash.snapshotHash(snap);
        var context=AuthzSignature.sign(new AuthorizationContext("2",manager.permissionRevision(),manager.credentialEpoch(),digest,
                AuthzOperationPolicy.contextOperations(manager.permissions()),audience,original.requestId(),null,null,body,
                AuthzCanonicalHash.resolveRequestHashFromDigest(credential,original),original.nonce(),now,now+30,now+30,
                manager.businessIdentities(),AuthzContract.ALGORITHM,"commission-authority",null),issuer.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness("2",manager.permissionRevision(),manager.credentialEpoch(),AuthorizationStatus.ACTIVE,
                digest,now,now+25,original.nonce(),AuthzContract.ALGORITHM,"commission-authority",null),issuer.getPrivate());
        var ingress=new AuthzResponse(snap,context,fresh);
        var proof=commissionProof(target,ingress,original,ListingCommissionReviewStoreReceipt.RPC,listing);
        var receipt=provider.checkListingCommissionReviewStore(target,original,credential,ingress,proof);
        receipt.verify(target,ingress,original,credential,proof,Map.of("commission-authority",issuer.getPublic()),actual);
        assertEquals(102,receipt.storeOrg());assertEquals(502,receipt.storeBusiness()); // 原冻结归属101不用于管理
        assertEquals(2,receipt.manager());assertEquals(100,receipt.company());
        assertThrows(AuthzException.class,()->provider.checkListingCommissionReviewStore(target,original,credential,ingress,proof));
        var wrongVersion=new ListingCommissionReviewStoreReceipt.Target(commissionId,4,target.commissionDataHash(),1,901,100);
        assertThrows(AuthzException.class,()->receipt.verify(wrongVersion,ingress,original,credential,proof,Map.of("commission-authority",issuer.getPublic()),actual));
        var changedId=new ListingCommissionReviewStoreReceipt.Target(java.util.UUID.randomUUID().toString(),3,target.commissionDataHash(),1,901,100);
        var changedIdProof=commissionProof(changedId,ingress,original,ListingCommissionReviewStoreReceipt.RPC,listing);
        assertThrows(AuthzException.class,()->provider.checkListingCommissionReviewStore(changedId,original,credential,ingress,changedIdProof));
        var wrongBroker=new ListingCommissionReviewStoreReceipt.Target(commissionId,3,target.commissionDataHash(),1,999,100);
        assertThrows(AuthzException.class,()->provider.checkListingCommissionReviewStore(wrongBroker,original,credential,ingress,
                commissionProof(wrongBroker,ingress,original,ListingCommissionReviewStoreReceipt.RPC,listing)));
        var wrongCompany=new ListingCommissionReviewStoreReceipt.Target(commissionId,3,target.commissionDataHash(),1,901,200);
        assertThrows(AuthzException.class,()->provider.checkListingCommissionReviewStore(wrongCompany,original,credential,ingress,
                commissionProof(wrongCompany,ingress,original,ListingCommissionReviewStoreReceipt.RPC,listing)));
        var self=new ListingCommissionReviewStoreReceipt.Target(commissionId,3,target.commissionDataHash(),2,902,100);
        assertThrows(AuthzException.class,()->provider.checkListingCommissionReviewStore(self,original,credential,ingress,
                commissionProof(self,ingress,original,ListingCommissionReviewStoreReceipt.RPC,listing)));
        var borrowed=commissionProof(target,ingress,original,AuthzRpcOperation.CHECK_CUSTOMER_VIEWING_ANOMALY,listing);
        assertThrows(AuthzException.class,()->provider.checkListingCommissionReviewStore(target,original,credential,ingress,borrowed));
        trusted.setPermissionCodes(java.util.Set.of("customer.viewing.anomaly.read.exact"));
        assertThrows(AuthzException.class,()->provider.checkListingCommissionReviewStore(target,original,credential,ingress,
                commissionProof(target,ingress,original,ListingCommissionReviewStoreReceipt.RPC,listing)));
        trusted.setPermissionCodes(java.util.Set.of(op));
        jdbc.update("UPDATE auth_user_role SET valid_until=? WHERE user_id=2 AND role_id=10",Timestamp.from(actual.plusSeconds(2)));
        var shortReceipt=provider.checkListingCommissionReviewStore(target,original,credential,ingress,
                commissionProof(target,ingress,original,ListingCommissionReviewStoreReceipt.RPC,listing));
        assertTrue(shortReceipt.expiresAt()<=now+2);
        jdbc.update("UPDATE auth_user_role SET valid_until=NULL WHERE user_id=2 AND role_id=10");
        jdbc.update("UPDATE user_account SET business_admin=1 WHERE id=2");
        jdbc.update("UPDATE auth_user_role SET active=0 WHERE user_id=2 AND role_id=10");
        assertThrows(AuthzException.class,()->provider.checkListingCommissionReviewStore(target,original,credential,ingress,
                commissionProof(target,ingress,original,ListingCommissionReviewStoreReceipt.RPC,listing)));
        jdbc.update("UPDATE auth_user_role SET active=1 WHERE user_id=2 AND role_id=10");
        jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=0");
        clock.set(actual.plusSeconds(1));
        org.movePrimaryMember(admin,102,1,103);
        jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=1");
        assertThrows(AuthzException.class,()->provider.checkListingCommissionReviewStore(target,original,credential,ingress,
                commissionProof(target,ingress,original,ListingCommissionReviewStoreReceipt.RPC,listing)));
        System.out.println("SIGNED_COMMISSION_MANAGER_CURRENT_STORE_EXACT_ROLE_REVOKE_AND_DUBBO_POLICY_OK");
    }

    private CallerProof commissionProof(ListingCommissionReviewStoreReceipt.Target target,AuthzResponse ingress,
            RequestBinding original,AuthzRpcOperation operation,java.security.KeyPair key) {
        long now=clock.instant().getEpochSecond();
        return AuthzSignature.sign(new CallerProof(ListingCommissionReviewStoreReceipt.CALLER,"auth-service",operation,
                java.util.UUID.randomUUID().toString(),ListingCommissionReviewStoreReceipt.callerHash(target,ingress,original),
                nonce(),now,now+5,AuthzContract.ALGORITHM,"commission-listing",null),key.getPrivate());
    }

    @Test void signedFirstTransferUsesMorningStoreAndRejectsBorrowedCommand() throws Exception {
        Instant actual = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        // 避开时钟正好在测试转店秒内，确保两段均落在真实请求所属北京时间日。
        var localStart = ListingRegistrationDayStoreReceipt.dayStart(ListingRegistrationDayStoreReceipt.businessDate(actual));
        Assumptions.assumeTrue(actual.isAfter(localStart.plusSeconds(1)));
        orgClockForSignedFixture(localStart);
        jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES (1,'BROKER',901)");
        clock.set(actual);
        var permissions = List.of(ListingTransferFirstDayStoreReceipt.OPERATION);
        for (String permission : permissions) {
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'fixture','fixture',1,5)", permission);
            jdbc.update("INSERT INTO auth_role_permission VALUES(20,?)", permission);
        }
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(1,20,1)");
        var state = repository.snapshot(1, actual).orElseThrow();
        var identities = state.businessIdentities();
        var generator = java.security.KeyPairGenerator.getInstance("Ed25519");
        var gatewayAuthority = generator.generateKeyPair();
        var listing = generator.generateKeyPair();
        var receipts = generator.generateKeyPair();
        long now = actual.getEpochSecond();
        var operation = AuthzRpcOperation.CHECK_LISTING_TRANSFER_FIRST_DAY_STORE;
        var target = new ListingTransferFirstDayStoreReceipt.Target(11, new java.util.UUID(0, 1), new java.util.UUID(0, 2), new java.util.UUID(0, 3), 5, new java.util.UUID(0, 4), 1, "b".repeat(64));
        var audience = ListingRegistrationStoreReceipt.CALLER;
        var digest = AuthzCanonicalHash.credentialDigest("isolated-day-command");
        var body = AuthzCanonicalHash.bodyHash("fixture-day-body".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        var binding = new RequestBinding("gateway", audience, "POST", "/listings/11/signing/registrations/" + target.signing() + "/transfer-submissions", "/listings/11/signing/registrations/" + target.signing() + "/transfer-submissions", List.of(),
                "fixture-day-command", null, null, body, body, nonce(), now, now + 30);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("1", state.permissionRevision(), 5, true,
                state.permissions(), null, identities, AuthzContract.ALGORITHM, "auth", null), gatewayAuthority.getPrivate());
        var hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext("1", state.permissionRevision(), state.credentialEpoch(),
                hash, permissions, audience, binding.requestId(), null, null, body,
                AuthzCanonicalHash.resolveRequestHashFromDigest(digest, binding), binding.nonce(), now, now + 30, now + 30,
                identities, AuthzContract.ALGORITHM, "auth", null), gatewayAuthority.getPrivate());
        var fresh = AuthzSignature.sign(new AuthzFreshness("1", state.permissionRevision(), state.credentialEpoch(),
                AuthorizationStatus.ACTIVE, hash, now, now+25, binding.nonce(), AuthzContract.ALGORITHM, "auth", null),
                gatewayAuthority.getPrivate());
        var ingress = new AuthzResponse(snapshot, context, fresh);
        var holder = transferFirstServiceProof(target, ingress, binding, operation, listing);
        var source = new ListingRegistrationStoreAdmission(repository, java.util.Map.of("auth", gatewayAuthority.getPublic()),
                java.util.Map.of("listing", listing.getPublic()), java.util.Set.of(operation), clock);
        var receipt = source.checkAndIssueTransferFirst(target, binding, digest, ingress, holder, "receipt", receipts.getPrivate());
        receipt.verify(target, ingress, binding, digest, holder, java.util.Map.of("receipt", receipts.getPublic()), actual);
        assertEquals(501L, receipt.attributed().business());
        assertEquals(502L, receipt.current().business());
        assertEquals(1L, receipt.attributed().mappingVersion());
        var drifted = new ListingTransferFirstDayStoreReceipt.Target(11, new java.util.UUID(0, 1), new java.util.UUID(0, 2), new java.util.UUID(0, 3), 6, new java.util.UUID(0, 4), 1, "b".repeat(64));
        assertThrows(AuthzException.class, () -> receipt.verify(drifted, ingress, binding, digest, holder,
                java.util.Map.of("receipt", receipts.getPublic()), actual));
        var oldPurpose = transferFirstServiceProof(target, ingress, binding, AuthzRpcOperation.CHECK_LISTING_REGISTRATION_DAY_STORE, listing);
        assertThrows(AuthzException.class, () -> source.checkAndIssueTransferFirst(target, binding, digest, ingress, oldPurpose,
                "receipt", receipts.getPrivate()));
        var changed = new RequestBinding("gateway", audience, "POST", "/listings/11/signing/registrations/" + target.signing() + "/transfer-submissions", "/listings/11/signing/registrations/" + target.signing() + "/transfer-submissions", List.of(),
                binding.requestId(), null, null, "0".repeat(64), body, binding.nonce(), now, now+30);
        assertThrows(AuthzException.class, () -> receipt.verify(target, ingress, changed, digest, holder,
                java.util.Map.of("receipt", receipts.getPublic()), actual));
        assertEquals(AuthzErrorCode.REPLAY_DETECTED, assertThrows(AuthzException.class,
                () -> source.checkAndIssueTransferFirst(target, binding, digest, ingress, holder, "receipt", receipts.getPrivate())).code());
    }

    private CallerProof transferFirstServiceProof(ListingTransferFirstDayStoreReceipt.Target target, AuthzResponse ingress,
            RequestBinding binding, AuthzRpcOperation op, java.security.KeyPair listing) {
        long now = clock.instant().getEpochSecond();
        return AuthzSignature.sign(new CallerProof(ListingRegistrationStoreReceipt.CALLER, "auth-service", op,
                java.util.UUID.randomUUID().toString(), ListingTransferFirstDayStoreReceipt.callerHash(target, ingress, binding),
                nonce(), now, now + 15, AuthzContract.ALGORITHM, "listing", null), listing.getPrivate());
    }

    @Test void signedReturnedCorrectionUsesExactPriorFactsAndItsOwnDate() throws Exception {
        Instant actual = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        // 避开时钟正好在测试转店秒内，确保两段均落在真实请求所属北京时间日。
        var localStart = ListingRegistrationDayStoreReceipt.dayStart(ListingRegistrationDayStoreReceipt.businessDate(actual));
        Assumptions.assumeTrue(actual.isAfter(localStart.plusSeconds(1)));
        orgClockForSignedFixture(localStart);
        jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES (1,'BROKER',901)");
        clock.set(actual);
        var permissions = List.of(ListingTransferCorrectionDayStoreReceipt.OPERATION);
        for (String permission : permissions) {
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'fixture','fixture',1,5)", permission);
            jdbc.update("INSERT INTO auth_role_permission VALUES(20,?)", permission);
        }
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(1,20,1)");
        var state = repository.snapshot(1, actual).orElseThrow();
        var identities = state.businessIdentities();
        var generator = java.security.KeyPairGenerator.getInstance("Ed25519");
        var gatewayAuthority = generator.generateKeyPair();
        var listing = generator.generateKeyPair();
        var receipts = generator.generateKeyPair();
        long now = actual.getEpochSecond();
        var operation = AuthzRpcOperation.CHECK_LISTING_TRANSFER_CORRECTION_DAY_STORE;
        var target = new ListingTransferCorrectionDayStoreReceipt.Target(11, new java.util.UUID(0, 1), new java.util.UUID(0, 2), new java.util.UUID(0, 3), 5, new java.util.UUID(0, 4), 2, "b".repeat(64), new java.util.UUID(0, 5), new java.util.UUID(0, 6), 1, "c".repeat(64));
        var audience = ListingRegistrationStoreReceipt.CALLER;
        var digest = AuthzCanonicalHash.credentialDigest("isolated-day-command");
        var body = AuthzCanonicalHash.bodyHash("fixture-day-body".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        var binding = new RequestBinding("gateway", audience, "POST", "/listings/11/signing/registrations/" + target.signing() + "/transfer-submissions/correct-returned", "/listings/11/signing/registrations/" + target.signing() + "/transfer-submissions/correct-returned", List.of(),
                "fixture-day-command", null, null, body, body, nonce(), now, now + 30);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("1", state.permissionRevision(), 5, true,
                state.permissions(), null, identities, AuthzContract.ALGORITHM, "auth", null), gatewayAuthority.getPrivate());
        var hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext("1", state.permissionRevision(), state.credentialEpoch(),
                hash, permissions, audience, binding.requestId(), null, null, body,
                AuthzCanonicalHash.resolveRequestHashFromDigest(digest, binding), binding.nonce(), now, now + 30, now + 30,
                identities, AuthzContract.ALGORITHM, "auth", null), gatewayAuthority.getPrivate());
        var fresh = AuthzSignature.sign(new AuthzFreshness("1", state.permissionRevision(), state.credentialEpoch(),
                AuthorizationStatus.ACTIVE, hash, now, now+25, binding.nonce(), AuthzContract.ALGORITHM, "auth", null),
                gatewayAuthority.getPrivate());
        var ingress = new AuthzResponse(snapshot, context, fresh);
        var holder = transferCorrectionServiceProof(target, ingress, binding, operation, listing);
        var source = new ListingRegistrationStoreAdmission(repository, java.util.Map.of("auth", gatewayAuthority.getPublic()),
                java.util.Map.of("listing", listing.getPublic()), java.util.Set.of(operation), clock);
        var receipt = source.checkAndIssueTransferCorrection(target, binding, digest, ingress, holder, "receipt", receipts.getPrivate());
        receipt.verify(target, ingress, binding, digest, holder, java.util.Map.of("receipt", receipts.getPublic()), actual);
        assertEquals(501L, receipt.attributed().business());
        assertEquals(502L, receipt.current().business());
        assertEquals(1L, receipt.attributed().mappingVersion());
        var drifted = new ListingTransferCorrectionDayStoreReceipt.Target(11, target.signing(), target.approval(),
                target.hold(), 5, target.submission(), 2, target.materialDigest(), new java.util.UUID(0, 99),
                target.returnedSubmission(), 1, target.returnedMaterialDigest());
        assertThrows(AuthzException.class, () -> receipt.verify(drifted, ingress, binding, digest, holder,
                java.util.Map.of("receipt", receipts.getPublic()), actual));
        var oldPurpose = transferCorrectionServiceProof(target, ingress, binding, AuthzRpcOperation.CHECK_LISTING_TRANSFER_FIRST_DAY_STORE, listing);
        assertThrows(AuthzException.class, () -> source.checkAndIssueTransferCorrection(target, binding, digest, ingress, oldPurpose,
                "receipt", receipts.getPrivate()));
        assertEquals(AuthzErrorCode.EXPIRED, assertThrows(AuthzException.class,
                () -> receipt.verify(target, ingress, binding, digest, holder, java.util.Map.of("receipt", receipts.getPublic()),
                        Instant.ofEpochSecond(receipt.expiresAt()))).code());
        var changed = new RequestBinding("gateway", audience, "POST", "/listings/11/signing/registrations/" + target.signing() + "/transfer-submissions/correct-returned", "/listings/11/signing/registrations/" + target.signing() + "/transfer-submissions/correct-returned", List.of(),
                binding.requestId(), null, null, "0".repeat(64), body, binding.nonce(), now, now+30);
        assertThrows(AuthzException.class, () -> receipt.verify(target, ingress, changed, digest, holder,
                java.util.Map.of("receipt", receipts.getPublic()), actual));
        assertEquals(AuthzErrorCode.REPLAY_DETECTED, assertThrows(AuthzException.class,
                () -> source.checkAndIssueTransferCorrection(target, binding, digest, ingress, holder, "receipt", receipts.getPrivate())).code());
    }

    private CallerProof transferCorrectionServiceProof(ListingTransferCorrectionDayStoreReceipt.Target target, AuthzResponse ingress,
            RequestBinding binding, AuthzRpcOperation op, java.security.KeyPair listing) {
        long now = clock.instant().getEpochSecond();
        return AuthzSignature.sign(new CallerProof(ListingRegistrationStoreReceipt.CALLER, "auth-service", op,
                java.util.UUID.randomUUID().toString(), ListingTransferCorrectionDayStoreReceipt.callerHash(target, ingress, binding),
                nonce(), now, now + 15, AuthzContract.ALGORITHM, "listing", null), listing.getPrivate());
    }

    @Test void hrUniqueHistoryAnchorDoesNotRequirePersonStillInStoreOrGuessMoves() throws Exception {
        org.addPrimaryMember(admin,101,1);
        var keys=java.security.KeyPairGenerator.getInstance("Ed25519");
        var m=keys.generateKeyPair(); var a=keys.generateKeyPair(); var wrong=keys.generateKeyPair();
        var mp=new HrHandoffCompletionEvidence.Pin("hr-market-test",m.getPublic());
        var ap=new HrHandoffCompletionEvidence.Pin("hr-auth-test",a.getPublic());
        var domains=new java.util.EnumMap<HrHandoffCompletionEvidence.Domain,HrHandoffCompletionEvidence.Pin>(HrHandoffCompletionEvidence.Domain.class);
        for (var d:HrHandoffCompletionEvidence.Domain.values()) domains.put(d,new HrHandoffCompletionEvidence.Pin(d.name(),keys.generateKeyPair().getPublic()));
        var rp=HrHandoffAuthorityConfiguration.provider(repository,100,mp,ap,a.getPrivate(),domains,clock);
        var c=new HrHandoffCustomerOriginRpc.CaseSource(java.util.UUID.randomUUID(),100,1,2,"8".repeat(64));
        var other=new HrHandoffCustomerOriginRpc.CaseSource(java.util.UUID.randomUUID(),100,1,2,"8".repeat(64));
        var q=HrHandoffAuthorityRpc.HistoryProbe.sign(c,clock.instant(),mp.id(),m.getPrivate());
        var observed=rp.historicalOriginalStore(q); observed.verify(q,ap,clock.instant()); assertEquals(101L,observed.store());
        var x=HrHandoffAuthorityRpc.HistoryProbe.sign(other,clock.instant(),mp.id(),m.getPrivate());
        assertThrows(AuthzException.class,()->observed.verify(x,ap,clock.instant()));
        assertThrows(AuthzException.class,()->rp.historicalOriginalStore(HrHandoffAuthorityRpc.HistoryProbe.sign(c,clock.instant(),mp.id(),wrong.getPrivate())));
        clock.set(clock.instant().plusSeconds(15));
        org.endPrimaryMember(admin,101,1);
        var ended=HrHandoffAuthorityRpc.HistoryProbe.sign(c,clock.instant(),mp.id(),m.getPrivate());
        assertNull(repository.snapshot(1,clock.instant()).orElseThrow().businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY));
        assertEquals(101L,rp.historicalOriginalStore(ended).store());
        clock.set(clock.instant().plusSeconds(15));
        org.addPrimaryMember(admin,102,1);
        assertEquals(0L,rp.historicalOriginalStore(HrHandoffAuthorityRpc.HistoryProbe.sign(c,clock.instant(),mp.id(),m.getPrivate())).store());
        System.out.println("HR_ACTUAL_UNIQUE_HISTORICAL_ANCHOR_AFTER_END_MULTIPLE_STORES_UNKNOWN_OK");
    }

    @Test void finalizeScopeUsesAnExactAuditedGrantAndNeverBorrowsAnOldCase() throws Exception {
        verifyFinalizeScopeFixture(false);
    }
    @Test void currentPendingReviewAndPagedAuthorityUseTheirOwnOriginalScopeFixture() throws Exception {
        Assumptions.assumeTrue(System.getenv("BK_HANDOFF_REAL_CASE_BRIDGE")==null);
        verifyFinalizeScopeFixture(true);
    }
    private void verifyFinalizeScopeFixture(boolean reviewOnly) throws Exception {
        jdbc.execute(Files.readString(Path.of("../sql/migrations/20261215_auth_handoff_finalize_scope_grant.sql"))
                .replace(" CHARACTER SET ascii COLLATE ascii_bin", "").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", ""));
        jdbc.update("INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id) VALUES (105,'D105','合成部门','DEPARTMENT',100)");
        String bridgeDir=System.getenv("BK_HANDOFF_REAL_CASE_BRIDGE");
        java.nio.file.Path bridge=bridgeDir==null?null:java.nio.file.Path.of(bridgeDir);
        if (bridge!=null) {
            waitCaseFile(bridge.resolve("marketing-case-public"),240);
            waitCaseFile(bridge.resolve("1".equals(System.getenv("BK_HANDOFF_CUSTOMER_CASE"))
                    ? "customer-case-mysql-ready" : "listing-case-public"),240);
        }
        var actual = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var day = ListingRegistrationDayStoreReceipt.businessDate(actual);
        var start = ListingRegistrationDayStoreReceipt.dayStart(day);
        Assumptions.assumeTrue(actual.isAfter(start.plusSeconds(1)));
        orgClockForSignedFixture(start);
        clock.set(actual);
        org.addPrimaryMember(admin, 105, 2);
        jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,?,?,1,5)",
                MarketingHandoffOperations.FINALIZE,"marketing","handoff.finalize");
        jdbc.update("UPDATE user_account SET business_admin=1 WHERE id=2");
        jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,?,?,1,5)",
                MarketingHandoffOperations.ASSIGN,"marketing","handoff.assign");
        jdbc.update("INSERT INTO auth_role_permission VALUES (20,?)", MarketingHandoffOperations.ASSIGN);
        jdbc.update("INSERT INTO auth_role_permission VALUES (20,?)", MarketingHandoffOperations.FINALIZE);
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(2,20,1)");
        for (String operation : List.of(HandoffFinalizeScopeMaintenance.CONFIG,HandoffFinalizeScopeMaintenance.REVIEW)) {
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'auth','fixture',1,5)",operation);
        }
        if (jdbc.queryForObject("SELECT COUNT(*) FROM user_account WHERE id=4",Integer.class)==0) {
            jdbc.update("INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) VALUES (4,'scope-review-fixture','test-only','test','UNKNOWN','test',0)");
            jdbc.update("INSERT INTO auth_user_authorization_state(user_id,permission_revision,credential_epoch,status) VALUES (4,1,1,'ACTIVE')");
        }
        jdbc.update("INSERT INTO auth_role(id,role_code,role_name,active,assignable,deleted) VALUES (61,'SCOPE_CONFIG','fixture',1,1,0),(62,'SCOPE_REVIEW','fixture',1,1,0)");
        jdbc.update("INSERT INTO auth_role_permission VALUES (61,?),(61,?),(62,?)",
                HandoffFinalizeScopeMaintenance.CONFIG,HandoffFinalizeScopeMaintenance.REVIEW,HandoffFinalizeScopeMaintenance.REVIEW);
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(3,61,1),(4,62,1)");
        org.addPrimaryMember(admin,105,3);
        org.addPrimaryMember(admin,105,4);
        if (bridge!=null) {
            jdbc.update("INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) VALUES (6,'scope-receiver-fixture','test-only','test','UNKNOWN','test',0)");
            jdbc.update("INSERT INTO auth_user_authorization_state(user_id,permission_revision,credential_epoch,status) VALUES (6,1,1,'ACTIVE')");
            if ("1".equals(System.getenv("BK_HANDOFF_CUSTOMER_ASSET_MOVE"))) {
                org.addPrimaryMember(admin,101,6);
                jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES ('customer.inquiry.read.own','customer','fixture',1,5)");
                jdbc.update("INSERT INTO auth_role(id,role_code,role_name,active,assignable,deleted) VALUES (63,'CUSTOMER_CASE_FIXTURE','fixture',1,1,0)");
                jdbc.update("INSERT INTO auth_role_permission VALUES (63,'customer.inquiry.read.own')");
                jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(6,63,1)");
                assertEquals(102L,repository.snapshot(1,actual).orElseThrow().businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY));
                assertEquals(101L,repository.snapshot(6,actual).orElseThrow().businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY));
            } else {
                org.addPrimaryMember(admin,102,6);
                org.endPrimaryMember(admin,102,1);
                assertNull(repository.snapshot(1,actual).orElseThrow().businessIdentities().get(AuthzContract.ORG_STORE_IDENTITY));
            }

        }
        long membership = jdbc.queryForObject("SELECT membership_id FROM auth_work_store_membership_event WHERE user_id=1 AND store_org_id=101 AND event_slot='OPEN'",Long.class);
        var id = java.util.UUID.randomUUID();
        var nonce = java.util.UUID.randomUUID();
        var subject = new HandoffFinalizeScopeSelection.Subject(100,105,101,501,1,membership,day,1,6,2,3,
                id,2,3,4,"1".repeat(64),actual.plusSeconds(30).getEpochSecond(),1,nonce);
        var authority = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var ticket = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var select = new HandoffFinalizeScopeSelection(repository,clock);
        try (var ingress = finalizeIngress(authority, actual, 2, "marketing-content-service", List.of(MarketingHandoffOperations.ASSIGN))) {
            assertThrows(AuthzException.class, () -> select.issue(subject,"scope",ticket.getPrivate()));
        }
        var work = new HandoffFinalizeScopeMaintenance(repository,clock);
        var change = new HandoffFinalizeScopeMaintenance.Range(2,100,105,101,501,1,actual.minusSeconds(10).getEpochSecond(),
                actual.plusSeconds(30).getEpochSecond(),0);
        HandoffFinalizeScopeMaintenance.Request pending;
        var configKey=java.util.UUID.randomUUID();
        try (var ingress = finalizeIngress(authority,actual,3,"auth-service",List.of(HandoffFinalizeScopeMaintenance.CONFIG))) {
            assertThrows(AuthzException.class, () -> work.configure(configKey,change));
        }
        try (var ingress = finalizeIngress(authority,actual,3,"auth-service",List.of("auth.users.manage",HandoffFinalizeScopeMaintenance.CONFIG,HandoffFinalizeScopeMaintenance.REVIEW))) {
            pending=work.configure(configKey,change);
            assertEquals(pending,work.configure(configKey,change));
            assertThrows(AuthzException.class, () -> work.confirm(pending.id(),1,pending.digest(),java.util.UUID.randomUUID()));
        }
        try (var ingress = finalizeIngress(authority, actual, 2, "marketing-content-service", List.of(MarketingHandoffOperations.FINALIZE))) {
            assertThrows(AuthzException.class, () -> select.issue(subject,"scope",ticket.getPrivate()));
        }
        var reviewKey=java.util.UUID.randomUUID();
        try (var ingress = finalizeIngress(authority,actual,4,"auth-service",List.of(HandoffFinalizeScopeMaintenance.REVIEW))) {
            assertThrows(AuthzException.class, () -> work.confirm(pending.id(),2,pending.digest(),reviewKey));
            assertThrows(AuthzException.class, () -> work.confirm(pending.id(),1,"0".repeat(64),reviewKey));
            var accepted=work.confirm(pending.id(),1,pending.digest(),reviewKey);
            assertEquals(4L,accepted.reviewedBy());
            assertEquals(accepted,work.confirm(pending.id(),1,pending.digest(),reviewKey));
            assertThrows(AuthzException.class, () -> work.confirm(pending.id(),1,pending.digest(),java.util.UUID.randomUUID()));
        }
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM auth_handoff_finalize_scope_grant",Integer.class));
        var hrKeys=java.security.KeyPairGenerator.getInstance("Ed25519");
        var hrMarketing=hrKeys.generateKeyPair(); var nonMarketing=hrKeys.generateKeyPair();
        var hrAuth=new HrHandoffCompletionEvidence.Pin("fixture-auth",authority.getPublic());
        var hrDomainPins=new java.util.EnumMap<HrHandoffCompletionEvidence.Domain,HrHandoffCompletionEvidence.Pin>(HrHandoffCompletionEvidence.Domain.class);
        for (var d:HrHandoffCompletionEvidence.Domain.values()) hrDomainPins.put(d,new HrHandoffCompletionEvidence.Pin(d.name(),hrKeys.generateKeyPair().getPublic()));
        var hr=HrHandoffAuthorityConfiguration.provider(repository,100,new HrHandoffCompletionEvidence.Pin("hr-marketing-test",hrMarketing.getPublic()),
                hrAuth,authority.getPrivate(),hrDomainPins,clock);
        var hrCase=new HrHandoffCustomerOriginRpc.CaseSource(java.util.UUID.randomUUID(),100,1,6,"2".repeat(64));
        var hrTarget=new HrHandoffCompletionEvidence.Target(hrCase,101,1,"8".repeat(64));
        var hrOriginal=hrReviewerRequest(authority,hrMarketing,actual,2,hrTarget);
        var limitation=hr.authorize(hrOriginal);
        var replay=hrReviewerRequest(authority,hrMarketing,actual,2,hrTarget,HrHandoffCompletionEvidence.Action.REVIEW_RECEIPT_READ);
        var readOnly=hr.authorize(replay);
        readOnly.verify(HrHandoffCompletionEvidence.Action.REVIEW_RECEIPT_READ,hrTarget,replay.userRequest(),2,
                replay.originalDigest(),replay.prior(),hrAuth,actual);
        assertThrows(AuthzException.class,()->readOnly.verify(HrHandoffCompletionEvidence.Action.ACTIVATE,hrTarget,replay.userRequest(),2,
                replay.originalDigest(),replay.prior(),hrAuth,actual));
        limitation.verify(HrHandoffCompletionEvidence.Action.INDEPENDENT_REJECT,hrTarget,hrOriginal.userRequest(),2,
                hrOriginal.originalDigest(),hrOriginal.prior(),hrAuth,actual);
        assertThrows(AuthzException.class,()->limitation.verify(HrHandoffCompletionEvidence.Action.INDEPENDENT_REVIEW,hrTarget,hrOriginal.userRequest(),2,
                hrOriginal.originalDigest(),hrOriginal.prior(),hrAuth,actual));
        assertThrows(AuthzException.class,()->hr.authorize(hrReviewerRequest(authority,nonMarketing,actual,2,hrTarget)));
        assertThrows(AuthzException.class,()->hr.authorize(hrReviewerRequest(authority,hrMarketing,actual,3,hrTarget)));
        // 本地新增分页授权是另一独立用例；不抢占旧用例最初已签发的20秒真实上下文。
        if(reviewOnly){
            assertNull(bridge);
            verifyReviewCommandFixture(authority,hrMarketing,actual,hrTarget,hrOriginal);
            return;
        }
        assertThrows(AuthzException.class,()->hr.authorize(hrReviewerRequest(authority,hrMarketing,actual,2,
                new HrHandoffCompletionEvidence.Target(hrCase,102,1,"8".repeat(64)))));
        assertThrows(AuthzException.class,()->new HrHandoffAuthorityRpc.Request(HrHandoffCompletionEvidence.Action.INDEPENDENT_REVIEW,
                hrTarget,hrOriginal.original(),hrOriginal.credentialDigest(),hrOriginal.ingress(),hrOriginal.userRequest(),hrOriginal.actionRequest(),
                hrOriginal.prior(),List.of(),hrOriginal.issued(),hrOriginal.expires(),hrOriginal.keyId(),null));
        try (var ingress = finalizeIngress(authority, actual, 2, "marketing-content-service", List.of(MarketingHandoffOperations.FINALIZE))) {
            if (bridge!=null) {
                runCaseBridge(bridge,select,ticket,membership,day);
            }
            var proof = select.issue(subject,"scope",ticket.getPrivate());
            select.verifyCurrent(subject,proof,"scope",ticket.getPublic(),ticket.getPrivate());
            var other = new HandoffFinalizeScopeSelection.Subject(100,105,101,501,1,membership,day,1,6,2,3,
                    id,3,3,4,"1".repeat(64),actual.plusSeconds(30).getEpochSecond(),1,java.util.UUID.randomUUID());
            assertThrows(AuthzException.class, () -> select.verifyCurrent(other,proof,"scope",ticket.getPublic(),ticket.getPrivate()));
            var wrongStore = new HandoffFinalizeScopeSelection.Subject(100,105,101,502,1,membership,day,1,6,2,3,
                    id,2,3,4,"1".repeat(64),actual.plusSeconds(30).getEpochSecond(),1,nonce);
            assertThrows(AuthzException.class, () -> select.issue(wrongStore,"scope",ticket.getPrivate()));
            var unknown = new HandoffFinalizeScopeSelection.Subject(100,105,101,501,1,membership+100,day,1,6,2,3,
                    id,2,3,4,"1".repeat(64),actual.plusSeconds(30).getEpochSecond(),1,nonce);
            assertThrows(AuthzException.class, () -> select.issue(unknown,"scope",ticket.getPrivate()));
            assertThrows(AuthzException.class, () -> new HandoffFinalizeScopeSelection.Subject(100,105,101,501,1,membership,day,1,2,2,3,
                    id,2,3,4,"1".repeat(64),actual.plusSeconds(30).getEpochSecond(),1,nonce));
            jdbc.update("UPDATE auth_handoff_finalize_scope_grant SET grant_version=2");
            assertThrows(AuthzException.class, () -> select.verifyCurrent(subject,proof,"scope",ticket.getPublic(),ticket.getPrivate()));
            jdbc.update("UPDATE auth_handoff_finalize_scope_grant SET grant_version=1,revoked_at=?",Timestamp.from(actual));
            assertThrows(AuthzException.class,()->hr.authorize(hrOriginal));
            assertThrows(AuthzException.class,()->hr.authorize(replay));
            System.out.println("HR_REAL_SCOPED_REVIEWER_REJECT_ONLY_WRONG_STORE_NO_FULL_GRANT_OK");
            assertThrows(AuthzException.class, () -> select.verifyCurrent(subject,proof,"scope",ticket.getPublic(),ticket.getPrivate()));
            jdbc.update("UPDATE auth_handoff_finalize_scope_grant SET revoked_at=NULL");
            jdbc.update("UPDATE auth_org_unit SET revision=2 WHERE id=101");
            assertThrows(AuthzException.class, () -> select.issue(subject,"scope",ticket.getPrivate()));
        }
    }

    // 本地真实Auth仓库/实际配置范围的受控验收：合成 accept 签名样本，不冒称四域原生已实际承接。
    private void verifyReviewCommandFixture(java.security.KeyPair authority,java.security.KeyPair marketing,Instant at,
            HrHandoffCompletionEvidence.Target originalTarget,HrHandoffAuthorityRpc.Request reject) throws Exception {
        jdbc.execute(Files.readString(Path.of("../sql/migrations/20261225_auth_hr_review_command.sql"))
                .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB",""));
        for(var statement:Files.readString(Path.of("../sql/migrations/20261225_auth_hr_inventory_evidence.sql"))
                .replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB","").split(";\s*\n"))
            if(!statement.isBlank())jdbc.execute(statement);
        var domainKeys=new java.util.EnumMap<HrHandoffCompletionEvidence.Domain,java.security.KeyPair>(HrHandoffCompletionEvidence.Domain.class);
        var domainPins=new java.util.EnumMap<HrHandoffCompletionEvidence.Domain,HrHandoffCompletionEvidence.Pin>(HrHandoffCompletionEvidence.Domain.class);
        var seals=new java.util.ArrayList<HrHandoffCompletionEvidence.SourceSeal>();
        for(var domain:HrHandoffCompletionEvidence.Domain.values()){
            var pair=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();domainKeys.put(domain,pair);
            var pin=new HrHandoffCompletionEvidence.Pin("test-"+domain.name(),pair.getPublic());domainPins.put(domain,pin);
            var cuts=new java.util.ArrayList<HrHandoffCompletionEvidence.FamilyCut>();
            for(var family:HrHandoffCompletionEvidence.Family.values())if(family.domain()==domain){
                var items=new java.util.ArrayList<HrHandoffCompletionEvidence.Item>();
                if(family==HrHandoffCompletionEvidence.Family.CUSTOMER_PROFILES)for(int i=1;i<=65;i++)
                    items.add(new HrHandoffCompletionEvidence.Item(String.format("%064x",i),HrHandoffCompletionEvidence.digest("fixture-item:"+i)));
                cuts.add(new HrHandoffCompletionEvidence.FamilyCut(family,HrHandoffCompletionEvidence.digest("fixture-coverage:"+family),items));
            }
            seals.add(new HrHandoffCompletionEvidence.SourceSeal(domain,HrHandoffCompletionEvidence.caseKey(originalTarget.source(),originalTarget.originalStore()),
                java.util.UUID.randomUUID(),cuts,at.getEpochSecond(),at.getEpochSecond()+8,pin.id(),null));
        }
        String frozenManifest=HrHandoffAuthorityRpc.manifest(originalTarget.source(),originalTarget.originalStore(),seals);
        var t=new HrHandoffCompletionEvidence.Target(originalTarget.source(),originalTarget.originalStore(),originalTarget.version(),
                HrHandoffCompletionEvidence.digest(frozenManifest));
        jdbc.update("INSERT INTO user_account(id,username,password_hash,display_name,role_code,tenant_code,business_admin) VALUES (6,'pending-review-recipient','test-only','test','UNKNOWN','test',0)");
        jdbc.update("INSERT INTO auth_user_authorization_state(user_id,permission_revision,credential_epoch,status) VALUES (6,1,1,'ACTIVE')");
        org.addPrimaryMember(admin,101,6);
        jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES (6,'BROKER',906)");
        int previousMode=jdbc.queryForObject("SELECT role_only_mode FROM auth_authorization_policy WHERE policy_id=1",Integer.class);
        jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=1 WHERE policy_id=1");
        try{
            // 仅独立H2合成接手人，以原已存在的站内业务权限目录码配置真实角色。
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES ('marketing.draft.write.own','marketing','draft.write.own',1,5)");
            jdbc.update("INSERT INTO auth_role(id,role_code,role_name,active,assignable,deleted) VALUES (63,'HR_STATUS_RECEIVER_FIXTURE','fixture',1,1,0)");
            jdbc.update("INSERT INTO auth_role_permission VALUES (63,'marketing.draft.write.own')");
            jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(6,63,1)");
            var actual=repository.snapshot(2,at).orElseThrow();
            assertTrue(actual.roleOnlyMode());
            assertTrue(actual.hasPermission(MarketingHandoffOperations.FINALIZE,at));
            var authPin=new HrHandoffCompletionEvidence.Pin("fixture-auth",authority.getPublic());
            var marketingPin=new HrHandoffCompletionEvidence.Pin("hr-marketing-test",marketing.getPublic());
            var ts=at.getEpochSecond();var key=java.util.UUID.randomUUID();
            var accept0=new HrHandoffCompletionEvidence.UserSeal(HrHandoffCompletionEvidence.Action.RECIPIENT_ACCEPT,t.binding(),
                    java.util.UUID.randomUUID(),6,906,"3".repeat(64),t.manifestDigest(),ts-1,ts+7,authPin.id(),null);
            var accept=new HrHandoffCompletionEvidence.UserSeal(accept0.action(),accept0.target(),accept0.request(),accept0.actor(),accept0.recipientBroker(),
                    accept0.originalRequestDigest(),accept0.previousStep(),accept0.issued(),accept0.expires(),accept0.keyId(),
                    com.bkanent.common.security.ServiceIdentityCrypto.encodeSignature(com.bkanent.common.security.ServiceIdentityCrypto.sign(
                    "bkanent:hr-handoff:completion:v1:auth:"+HrHandoffCompletionEvidence.purposeToken(accept0.action()),AuthzContract.ALGORITHM,accept0.bytes(),authority.getPrivate())));
            String path="/marketing/handoff/cases/"+t.source().caseRef()+"/versions/"+t.version()+"/approve";
            String credential=AuthzCanonicalHash.credentialDigest("synthetic-pending-review-fixture");
            var nonce=nonce();var binding=new RequestBinding("gateway","marketing-content-service","POST",path,path,List.of(),
                    key.toString(),null,null,HrHandoffCompletionEvidence.digest(key+"\n"+t.manifestDigest()+"\n"),"3".repeat(64),nonce,ts,ts+25);
            var claims=actual.businessIdentities();
            var snapshot=AuthzSignature.sign(new AuthorizationSnapshot("2",actual.permissionRevision(),actual.catalogVersion(),actual.businessAdmin(),
                    actual.permissions(),null,claims,AuthzContract.ALGORITHM,authPin.id(),null),authority.getPrivate());
            var hash=AuthzCanonicalHash.snapshotHash(snapshot);
            var context=AuthzSignature.sign(new AuthorizationContext("2",actual.permissionRevision(),actual.credentialEpoch(),hash,
                    List.of(MarketingHandoffOperations.FINALIZE),"marketing-content-service",binding.requestId(),null,null,binding.policyDigest(),
                    AuthzCanonicalHash.resolveRequestHashFromDigest(credential,binding),nonce,ts,ts+20,ts+25,claims,AuthzContract.ALGORITHM,authPin.id(),null),authority.getPrivate());
            var freshness=AuthzSignature.sign(new AuthzFreshness("2",actual.permissionRevision(),actual.credentialEpoch(),AuthorizationStatus.ACTIVE,
                    hash,ts,ts+18,nonce,AuthzContract.ALGORITHM,authPin.id(),null),authority.getPrivate());
            var base=new AuthzResponse(snapshot,context,freshness);
            var pure=actual.businessAdmin()
                    ?new AuthzResponse(snapshot,context,freshness,HrRolePolicyEvidence.sign(base,at,authPin.id(),authority.getPrivate())):base;
            var request=HrHandoffReviewCommandRpc.IntentRequest.sign(t,binding,credential,pure,key,accept,at,marketingPin.id(),marketing.getPrivate());
            var provider=HrHandoffAuthorityConfiguration.reviewCommandProvider(repository,100,marketingPin,authPin,authority.getPrivate(),clock);
            var store=new AuthHrReviewCommandStore(repository,authPin,clock,100);
            assertThrows(AuthzException.class,()->store.currentFacts(t,key,"4".repeat(64)));
            assertThrows(AuthzException.class,()->provider.remember(HrHandoffReviewCommandRpc.IntentRequest.sign(t,reject.original(),
                    reject.credentialDigest(),reject.ingress(),reject.userRequest(),accept,at,marketingPin.id(),marketing.getPrivate())));
            String actualAccept=HrHandoffCompletionEvidence.digest(HrHandoffCompletionEvidence.Action.RECIPIENT_ACCEPT.name()+"\n"+t.binding()+"\n6\n"+accept.request()+"\n"+t.manifestDigest());
            var absent=provider.observe(request);absent.verify(request,2,actualAccept,authPin,at);assertNull(absent.receipt());
            var receipt=provider.remember(request);
            receipt.verify(t,key,2,actualAccept,authPin,at);
            // 同一实际用户原键的新的合法入站只能观察原事实；不能用新原请求摘要覆盖原命令。
            var nonce2=nonce();var replayBinding=new RequestBinding("gateway","marketing-content-service","POST",path,path,List.of(),
                    java.util.UUID.randomUUID().toString(),null,null,HrHandoffCompletionEvidence.digest(key+"\n"+t.manifestDigest()+"\n"),"3".repeat(64),nonce2,ts,ts+25);
            var replayContext=AuthzSignature.sign(new AuthorizationContext("2",actual.permissionRevision(),actual.credentialEpoch(),hash,
                    List.of(MarketingHandoffOperations.FINALIZE),"marketing-content-service",replayBinding.requestId(),null,null,replayBinding.policyDigest(),
                    AuthzCanonicalHash.resolveRequestHashFromDigest(credential,replayBinding),nonce2,ts,ts+20,ts+25,claims,AuthzContract.ALGORITHM,authPin.id(),null),authority.getPrivate());
            var replayFresh=AuthzSignature.sign(new AuthzFreshness("2",actual.permissionRevision(),actual.credentialEpoch(),AuthorizationStatus.ACTIVE,
                    hash,ts,ts+18,nonce2,AuthzContract.ALGORITHM,authPin.id(),null),authority.getPrivate());
            var replayBase=new AuthzResponse(snapshot,replayContext,replayFresh);
            var replayResponse=actual.businessAdmin()?new AuthzResponse(snapshot,replayContext,replayFresh,HrRolePolicyEvidence.sign(replayBase,at,authPin.id(),authority.getPrivate())):replayBase;
            var replayRequest=HrHandoffReviewCommandRpc.IntentRequest.sign(t,replayBinding,credential,replayResponse,key,accept,at,marketingPin.id(),marketing.getPrivate());
            assertNotEquals(request.originalDigest(),replayRequest.originalDigest());
            var originalOnly=provider.observe(replayRequest);originalOnly.verify(replayRequest,2,actualAccept,authPin,at);
            assertEquals(receipt.commandDigest(),originalOnly.receipt().commandDigest());
            assertEquals(receipt.recorded(),originalOnly.receipt().recorded());assertEquals(receipt.deadline(),originalOnly.receipt().deadline());
            assertThrows(AuthzException.class,()->provider.remember(replayRequest));
            System.out.println("HR_PENDING_COMMAND_FRESH_REQUEST_OBSERVES_ONLY_ORIGINAL_NO_REWRITE_OK");
            assertThrows(AuthzException.class,()->receipt.verify(t,key,3,actualAccept,authPin,at));
            assertEquals(at.plusSeconds(30).getEpochSecond(),receipt.deadline());
            var command=store.currentFacts(t,key,receipt.commandDigest());
            assertEquals(receipt.commandDigest(),provider.remember(request).commandDigest());
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM auth_hr_review_command",Integer.class));
            assertEquals(906,command.recipientBroker());
            // 域和中央是受控签名对手；Auth实际验原中央短证、仓库、原权限、逐页持久和原旧根。
            var liveCentral=new java.util.concurrent.atomic.AtomicBoolean(true);
            var transientUnavailable=new java.util.concurrent.atomic.AtomicBoolean(false);
            var approvedCentral=new java.util.concurrent.atomic.AtomicBoolean(false);
            String realApproval=HrHandoffCompletionEvidence.digest("INDEPENDENT_REVIEW\n"+t.binding()+"\n"+command.reviewer()+"\n"+command.request()+"\n"+command.accept());
            HrHandoffCommandStateRpc central=q->{
                q.verify(authPin,clock.instant());
                if(transientUnavailable.get())throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
                var expected=approvedCentral.get()?HrHandoffCommandStateRpc.Purpose.AUTH_APPROVED:HrHandoffCommandStateRpc.Purpose.AUTH_PENDING;
                if(!liveCentral.get()||q.purpose()!=expected
                        ||!q.target().equals(t)||!q.request().equals(key)||!q.command().equals(command.digest()))
                    throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
                return HrHandoffCommandStateRpc.Proof.sign(q,approvedCentral.get()?realApproval:null,clock.instant(),marketingPin.id(),marketing.getPrivate());
            };
            var inventory=new AuthHrInventoryEvidenceStore(repository,store,clock,domainPins,
                    new AuthHrCentralObservation(central,authPin,marketingPin,authority.getPrivate(),clock));
            var purpose=AuthHrInventoryEvidenceStore.Purpose.SOURCE_RECHECK;
            var inventoryRpc=AuthHrInventoryConfiguration.provider(inventory,marketingPin,authPin,domainPins,authority.getPrivate(),clock);
            var beginReq=HrHandoffInventoryEvidenceRpc.Request.sign(t,key,command.digest(),HrHandoffInventoryEvidenceRpc.Mode.SOURCE_RECHECK,
                    HrHandoffInventoryEvidenceRpc.Step.BEGIN,null,null,null,clock.instant(),marketingPin.id(),marketing.getPrivate());
            var observed=inventoryRpc.inspectCurrent(beginReq);observed.verify(beginReq,authPin,clock.instant());
            assertEquals(HrHandoffInventoryEvidenceRpc.CurrentState.CURRENT,observed.state());assertNull(observed.withdrawnPermission());
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM auth_hr_inventory_attempt",Integer.class));
            transientUnavailable.set(true);
            try{assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,assertThrows(AuthzException.class,()->inventoryRpc.inspectCurrent(beginReq)).code());}
            finally{transientUnavailable.set(false);}
            // 合成独立H2的原实际业务角色撤回；只验证本库已确认的原权限事实，不发新票。
            assertEquals(1,jdbc.update("DELETE FROM auth_role_permission WHERE role_id=20 AND permission_code=?",MarketingHandoffOperations.FINALIZE));
            try{
                assertFalse(repository.snapshot(2,clock.instant()).orElseThrow().hasPermission(MarketingHandoffOperations.FINALIZE,clock.instant()));
                var withdrawn=inventoryRpc.inspectCurrent(beginReq);withdrawn.verify(beginReq,authPin,clock.instant());
                assertEquals(HrHandoffInventoryEvidenceRpc.CurrentState.PERMISSION_WITHDRAWN,withdrawn.state());
                assertEquals(MarketingHandoffOperations.FINALIZE,withdrawn.withdrawnPermission());
                assertThrows(AuthzException.class,()->inventoryRpc.evidence(beginReq));
                assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM auth_hr_inventory_attempt",Integer.class));
            }finally{jdbc.update("INSERT INTO auth_role_permission VALUES (20,?)",MarketingHandoffOperations.FINALIZE);}
            var statusPath="/marketing/handoff/cases/"+t.source().caseRef()+"/versions/"+t.version()+"/status";
            var readBinding=new RequestBinding(binding.callerService(),binding.audience(),"GET",statusPath,statusPath,
                    List.of(new RequestBinding.QueryParameter("handoff","hr")),binding.requestId(),null,null,
                    HrHandoffCompletionEvidence.digest(""),binding.policyDigest(),binding.nonce(),ts,ts+25);
            var readContext=AuthzSignature.sign(new AuthorizationContext("2",actual.permissionRevision(),actual.credentialEpoch(),hash,
                    List.of(MarketingHandoffOperations.FINALIZE),"marketing-content-service",readBinding.requestId(),null,null,readBinding.policyDigest(),
                    AuthzCanonicalHash.resolveRequestHashFromDigest(credential,readBinding),nonce,ts,ts+20,ts+25,claims,AuthzContract.ALGORITHM,authPin.id(),null),authority.getPrivate());
            var readBase=new AuthzResponse(snapshot,readContext,freshness);
            var readSigned=actual.businessAdmin()?new AuthzResponse(snapshot,readContext,freshness,HrRolePolicyEvidence.sign(readBase,at,authPin.id(),authority.getPrivate())):readBase;
            var readKey=HrHandoffAuthorityRpc.manifestReadKey(readBinding,credential);
            var summary=HrHandoffAuthorityRpc.Request.sign(HrHandoffCompletionEvidence.Action.REVIEW_STATUS_READ,t,readBinding,credential,readSigned,
                    readKey,readKey,t.manifestDigest(),List.of(),at,marketingPin.id(),marketing.getPrivate());
            var authorityPort=HrHandoffAuthorityConfiguration.provider(repository,100,marketingPin,authPin,authority.getPrivate(),domainPins,clock);
            var readSeal=authorityPort.authorize(summary);
            readSeal.verify(HrHandoffCompletionEvidence.Action.REVIEW_STATUS_READ,t,readKey,2,summary.originalDigest(),t.manifestDigest(),authPin,at);
            assertEquals(0,readSeal.recipientBroker());
            var receiverFacts=repository.snapshot(6,at).orElseThrow();var receiverClaims=receiverFacts.businessIdentities();
            var receiverNonce=nonce();
            var receiverBinding=new RequestBinding("gateway","marketing-content-service","GET",statusPath,statusPath,
                    List.of(new RequestBinding.QueryParameter("handoff","hr")),java.util.UUID.randomUUID().toString(),null,null,
                    HrHandoffCompletionEvidence.digest(""),binding.policyDigest(),receiverNonce,ts,ts+25);
            var receiverSnap=AuthzSignature.sign(new AuthorizationSnapshot("6",receiverFacts.permissionRevision(),receiverFacts.catalogVersion(),receiverFacts.businessAdmin(),
                    receiverFacts.permissions(),null,receiverClaims,AuthzContract.ALGORITHM,authPin.id(),null),authority.getPrivate());
            var receiverHash=AuthzCanonicalHash.snapshotHash(receiverSnap);
            var receiverCtx=AuthzSignature.sign(new AuthorizationContext("6",receiverFacts.permissionRevision(),receiverFacts.credentialEpoch(),receiverHash,
                    List.of("marketing.draft.write.own"),"marketing-content-service",receiverBinding.requestId(),null,null,receiverBinding.policyDigest(),
                    AuthzCanonicalHash.resolveRequestHashFromDigest(credential,receiverBinding),receiverNonce,ts,ts+20,ts+25,receiverClaims,
                    AuthzContract.ALGORITHM,authPin.id(),null),authority.getPrivate());
            var receiverFresh=AuthzSignature.sign(new AuthzFreshness("6",receiverFacts.permissionRevision(),receiverFacts.credentialEpoch(),AuthorizationStatus.ACTIVE,
                    receiverHash,ts,ts+18,receiverNonce,AuthzContract.ALGORITHM,authPin.id(),null),authority.getPrivate());
            var receiverResponse=new AuthzResponse(receiverSnap,receiverCtx,receiverFresh);
            var receiverKey=HrHandoffAuthorityRpc.manifestReadKey(receiverBinding,credential);
            var receiverRead=HrHandoffAuthorityRpc.Request.sign(HrHandoffCompletionEvidence.Action.RECIPIENT_STATUS_READ,t,receiverBinding,credential,
                    receiverResponse,receiverKey,receiverKey,t.manifestDigest(),List.of(),at,marketingPin.id(),marketing.getPrivate());
            var ownStatus=authorityPort.authorize(receiverRead);
            ownStatus.verify(HrHandoffCompletionEvidence.Action.RECIPIENT_STATUS_READ,t,receiverKey,6,receiverRead.originalDigest(),t.manifestDigest(),authPin,at);
            assertEquals(906,ownStatus.recipientBroker());
            jdbc.update("DELETE FROM auth_role_permission WHERE role_id=63 AND permission_code='marketing.draft.write.own'");
            try{assertThrows(AuthzException.class,()->authorityPort.authorize(receiverRead));}
            finally{jdbc.update("INSERT INTO auth_role_permission VALUES (63,'marketing.draft.write.own')");}
            jdbc.update("UPDATE auth_handoff_finalize_scope_grant SET revoked_at=?",Timestamp.from(at));
            try{assertThrows(AuthzException.class,()->authorityPort.authorize(summary));}
            finally{jdbc.update("UPDATE auth_handoff_finalize_scope_grant SET revoked_at=NULL");}
            var initialReply=inventoryRpc.evidence(beginReq);initialReply.verify(beginReq,authPin,clock.instant());
            assertEquals(HrHandoffInventoryEvidenceRpc.State.COLLECTING,initialReply.state());
            assertThrows(AuthzException.class,()->inventory.begin(t,key,command.digest(),AuthHrInventoryEvidenceStore.Purpose.PREPARE_RECHECK));
            var discarded=inventory.begin(t,key,command.digest(),purpose);
            assertEquals(initialReply.attempt(),discarded.id());
            assertEquals(discarded,inventory.begin(t,key,command.digest(),purpose));
            inventory.abandonIncomplete(t,discarded.id(),key,command.digest(),purpose);
            var attempt=inventory.begin(t,key,command.digest(),purpose);
            assertNotEquals(discarded.id(),attempt.id());
            var domain=HrHandoffCompletionEvidence.Domain.CUSTOMER;
            var ownQuery=HrHandoffInventoryEvidenceRpc.DomainQuery.sign(t,key,command.digest(),HrHandoffInventoryEvidenceRpc.Mode.SOURCE_RECHECK,
                    attempt.id(),domain,attempt.captures().get(domain),clock.instant(),domainPins.get(domain).id(),domainKeys.get(domain).getPrivate());
            inventoryRpc.observe(ownQuery).verify(ownQuery,authPin,clock.instant());
            var oldCaptureQuery=HrHandoffInventoryEvidenceRpc.DomainQuery.sign(t,key,command.digest(),HrHandoffInventoryEvidenceRpc.Mode.SOURCE_RECHECK,
                    attempt.id(),domain,discarded.captures().get(domain),clock.instant(),domainPins.get(domain).id(),domainKeys.get(domain).getPrivate());
            assertThrows(AuthzException.class,()->inventoryRpc.observe(oldCaptureQuery));
            var activeReply=inventoryRpc.evidence(beginReq);activeReply.verify(beginReq,authPin,clock.instant());
            assertEquals(attempt.id(),activeReply.attempt());
            var sourceObservers=new java.util.EnumMap<HrHandoffCompletionEvidence.Domain,HrHandoffDomainSourceObservation>(HrHandoffCompletionEvidence.Domain.class);
            for(var d0:HrHandoffCompletionEvidence.Domain.values()){
                var observer=new HrHandoffDomainSourceObservation(inventoryRpc,beginReq,activeReply,d0,marketingPin,domainPins.get(d0),authPin,
                        domainKeys.get(d0).getPrivate(),clock);
                observer.requireCurrent();sourceObservers.put(d0,observer);
            }
            assertThrows(AuthzException.class,()->inventory.verifyWhole(t,attempt.id(),key,command.digest(),purpose));
            assertNull(inventory.nextReady());
            // 域锚必须先在真实短窗口验签持久化；缺少该锚不能接受来源页。
            var first=seals.get(0);var cut0=first.cuts().get(0);
            var unanchored=HrHandoffManifestPage.sign(t,attempt.captures().get(first.domain()),cut0.family(),first.stableDigest(),cut0.coverageRevision(),
                    0,cut0.items().size(),cut0.items().subList(0,Math.min(HrHandoffJdbcPages.PAGE_SIZE,cut0.items().size())),List.of(),attempt.started(),at,
                    domainPins.get(first.domain()).id(),domainKeys.get(first.domain()).getPrivate());
            assertThrows(AuthzException.class,()->inventory.record(t,attempt.id(),key,command.digest(),unanchored,purpose));
            for(var seal:seals){
                var d=seal.domain();var pin=domainPins.get(d);var pair=domainKeys.get(d);
                var actualSource=new HrHandoffCompletionEvidence.SourceSeal(d,seal.caseKey(),attempt.captures().get(d),
                        seal.cuts(),ts,ts+8,pin.id(),null);
                var signedSource=new HrHandoffCompletionEvidence.SourceSeal(d,actualSource.caseKey(),actualSource.nonce(),
                        actualSource.cuts(),actualSource.issued(),actualSource.expires(),pin.id(),
                        com.bkanent.common.security.ServiceIdentityCrypto.encodeSignature(com.bkanent.common.security.ServiceIdentityCrypto.sign(
                        "bkanent:hr-handoff:completion:v1:source:"+HrHandoffCompletionEvidence.purposeToken(d),AuthzContract.ALGORITHM,actualSource.bytes(),pair.getPrivate())));
                var rights0=new HrHandoffAuthorityRpc.RightsSeal(d,t.binding(),t.source().receiver(),signedSource.stableDigest(),List.of(),signedSource.nonce(),ts,ts+8,pin.id(),null);
                var rights=new HrHandoffAuthorityRpc.RightsSeal(d,t.binding(),t.source().receiver(),signedSource.stableDigest(),List.of(),signedSource.nonce(),ts,ts+8,pin.id(),
                        com.bkanent.common.security.ServiceIdentityCrypto.encodeSignature(com.bkanent.common.security.ServiceIdentityCrypto.sign(
                        "bkanent:domain-to-auth:hr-case-rights:v1:"+HrHandoffCompletionEvidence.purposeToken(d),AuthzContract.ALGORITHM,rights0.bytes(),pair.getPrivate())));
                var anchor=HrHandoffDomainAnchor.from(signedSource,rights);
                var anchorReq=HrHandoffInventoryEvidenceRpc.Request.sign(t,key,command.digest(),HrHandoffInventoryEvidenceRpc.Mode.SOURCE_RECHECK,
                        HrHandoffInventoryEvidenceRpc.Step.ANCHOR,attempt.id(),anchor,null,clock.instant(),marketingPin.id(),marketing.getPrivate());
                inventoryRpc.evidence(anchorReq).verify(anchorReq,authPin,clock.instant());
                sourceObservers.get(d).anchor(anchor);
                inventory.recordAnchor(t,attempt.id(),key,command.digest(),anchor,purpose);
            }
            assertEquals(4,jdbc.queryForObject("SELECT COUNT(*) FROM auth_hr_inventory_anchor",Integer.class));
            int actualPages=0;
            for(var seal:seals)for(var cut:seal.cuts()){
                int offset=0;
                do {
                    int end=offset+Math.min(HrHandoffJdbcPages.PAGE_SIZE,cut.items().size()-offset);
                    var page=HrHandoffManifestPage.sign(t,attempt.captures().get(seal.domain()),cut.family(),seal.stableDigest(),cut.coverageRevision(),
                            offset,cut.items().size(),cut.items().subList(offset,end),List.of(),attempt.started(),at,
                            domainPins.get(seal.domain()).id(),domainKeys.get(seal.domain()).getPrivate());
                    var pageReq=HrHandoffInventoryEvidenceRpc.Request.sign(t,key,command.digest(),HrHandoffInventoryEvidenceRpc.Mode.SOURCE_RECHECK,
                            HrHandoffInventoryEvidenceRpc.Step.PAGE,attempt.id(),null,page,clock.instant(),marketingPin.id(),marketing.getPrivate());
                    var response=sourceObservers.get(seal.domain()).page(page);
                    // 原中枢同签页重复观察也必须保留已实际记账的唯一页。
                    var repeated=inventoryRpc.evidence(pageReq);repeated.verify(pageReq,authPin,clock.instant());
                    var progress=inventory.record(t,attempt.id(),key,command.digest(),page,purpose);
                    assertEquals(response.nextFamily(),progress.nextFamily());assertEquals(response.nextOffset(),progress.nextOffset());
                    assertEquals(repeated.nextFamily(),response.nextFamily());assertEquals(repeated.nextOffset(),response.nextOffset());
                    assertEquals(progress,inventory.record(t,attempt.id(),key,command.digest(),page,purpose));
                    actualPages++;offset=end;
                }while(offset<cut.items().size());
            }
            assertThrows(AuthzException.class,()->inventoryRpc.observe(ownQuery));
            assertThrows(AuthzException.class,()->sourceObservers.get(domain).requireCurrent());
            assertEquals(20,actualPages);
            assertEquals(20,jdbc.queryForObject("SELECT COUNT(*) FROM auth_hr_inventory_page",Integer.class));
            // 新组件仅从本库恢复同一真实READY目标；不依赖原API请求线程或旧用户短票。
            var recovered=new AuthHrInventoryEvidenceStore(repository,store,clock,domainPins,
                    new AuthHrCentralObservation(central,authPin,marketingPin,authority.getPrivate(),clock));
            var ready=recovered.nextReady();
            assertEquals(new AuthHrInventoryEvidenceStore.ReadyCandidate(attempt.id(),t,key,command.digest(),purpose),ready);
            try(var worker=new AuthHrInventoryWorker(recovered)){
                transientUnavailable.set(true);
                try{
                    assertTrue(worker.runOne());
                    assertEquals(ready,recovered.nextReady());
                    assertEquals("READY",jdbc.queryForObject("SELECT status FROM auth_hr_inventory_attempt WHERE active_slot=1",String.class));
                }finally{transientUnavailable.set(false);}
                assertTrue(worker.runOne());
                assertNull(recovered.nextReady());
                assertFalse(worker.runOne());
            }
            var statusRequest=HrHandoffInventoryEvidenceRpc.Request.sign(t,key,command.digest(),HrHandoffInventoryEvidenceRpc.Mode.SOURCE_RECHECK,
                    HrHandoffInventoryEvidenceRpc.Step.STATUS,attempt.id(),null,null,clock.instant(),marketingPin.id(),marketing.getPrivate());
            var statusReply=inventoryRpc.evidence(statusRequest);statusReply.verify(statusRequest,authPin,clock.instant());
            assertEquals(HrHandoffInventoryEvidenceRpc.State.VERIFIED,statusReply.state());assertEquals(t.manifestDigest(),statusReply.verifiedRoot());            // 真Auth原命令+刚核完整旧根，签的仅原独审动作。其旧源时间绝不因重读或短签续期。
            var reviewBackend=AuthHrBackgroundReviewConfiguration.provider(recovered,marketingPin,authPin,authority.getPrivate(),clock);
            var originalReview=HrHandoffBackgroundReviewRpc.Request.sign(t,key,command.digest(),attempt.id(),clock.instant(),marketingPin.id(),marketing.getPrivate());
            var originalReviewReply=reviewBackend.reviewed(originalReview);
            originalReviewReply.verify(originalReview,2,actualAccept,authPin,clock.instant());
            assertEquals(HrHandoffCompletionEvidence.Action.INDEPENDENT_REVIEW,originalReviewReply.actual().action());
            assertEquals(command.original(),originalReviewReply.actual().originalRequestDigest());
            assertEquals(906,originalReviewReply.actual().recipientBroker());assertEquals(at.plusSeconds(8).getEpochSecond(),originalReviewReply.actual().expires());
            clock.set(at.plusSeconds(8));
            try {
                var expired=HrHandoffBackgroundReviewRpc.Request.sign(t,key,command.digest(),attempt.id(),clock.instant(),marketingPin.id(),marketing.getPrivate());
                assertEquals(AuthzErrorCode.EXPIRED,assertThrows(AuthzException.class,()->reviewBackend.reviewed(expired)).code());
            }finally{clock.set(at);}
            System.out.println("HR_AUTH_BACKGROUND_EXACT_ORIGINAL_REVIEW_ONLY_FRESH_FULL_ROOT_NO_OLD_PROOF_REISSUE_OK");

            assertEquals(t.manifestDigest(),jdbc.queryForObject("SELECT verified_root FROM auth_hr_inventory_attempt WHERE active_slot=1",String.class));
            // 不晚到覆盖原完整验根；该方法只允许记录仍在READY的实际本地交接证核验结果。
            recovered.recordReadyFailure(ready,AuthzErrorCode.PERMISSION_DENIED);
            assertNull(recovered.nextReady());
            assertEquals("VERIFIED",jdbc.queryForObject("SELECT status FROM auth_hr_inventory_attempt WHERE active_slot=1",String.class));
            liveCentral.set(false);
            try{assertThrows(AuthzException.class,()->inventory.verifyWhole(t,attempt.id(),key,command.digest(),purpose));}
            finally{liveCentral.set(true);}
            System.out.println("HR_AUTH_PERSISTED_20_SIGNED_PAGES_OLD_COMPLETE_ROOT_NO_PARTIAL_OK");
            jdbc.update("UPDATE auth_handoff_finalize_scope_grant SET revoked_at=?",Timestamp.from(at));
            try{
                assertThrows(AuthzException.class,()->store.currentFacts(t,key,receipt.commandDigest()));
                assertThrows(AuthzException.class,()->inventory.verifyWhole(t,attempt.id(),key,command.digest(),purpose));
                var scopeLost=inventoryRpc.inspectCurrent(beginReq);scopeLost.verify(beginReq,authPin,clock.instant());
                assertEquals(HrHandoffInventoryEvidenceRpc.CurrentState.AUTH_CONTEXT_CHANGED,scopeLost.state());assertNull(scopeLost.withdrawnPermission());
            }finally{jdbc.update("UPDATE auth_handoff_finalize_scope_grant SET revoked_at=NULL");}
            jdbc.update("UPDATE auth_user_authorization_state SET permission_revision=permission_revision+1 WHERE user_id=2");
            try{
                assertThrows(AuthzException.class,()->store.currentFacts(t,key,receipt.commandDigest()));
                var changed=inventoryRpc.inspectCurrent(beginReq);changed.verify(beginReq,authPin,clock.instant());
                assertEquals(HrHandoffInventoryEvidenceRpc.CurrentState.AUTH_CONTEXT_CHANGED,changed.state());assertNull(changed.withdrawnPermission());
            }finally{jdbc.update("UPDATE auth_user_authorization_state SET permission_revision=? WHERE user_id=2",actual.permissionRevision());}
            clock.set(at.plusSeconds(8));
            try {
                var next=recovered.begin(t,key,command.digest(),purpose);
                assertNotEquals(attempt.id(),next.id());
                assertEquals(AuthHrInventoryEvidenceStore.State.COLLECTING,next.state());
                assertEquals(0,next.nextFamily());assertEquals(0,next.nextOffset());
                for(var d:HrHandoffCompletionEvidence.Domain.values())assertNotEquals(attempt.captures().get(d),next.captures().get(d));
                assertEquals(next,recovered.begin(t,key,command.digest(),purpose));
                assertEquals("VERIFIED",jdbc.queryForObject("SELECT status FROM auth_hr_inventory_attempt WHERE attempt_id=?",String.class,attempt.id().toString()));
                assertEquals(t.manifestDigest(),jdbc.queryForObject("SELECT verified_root FROM auth_hr_inventory_attempt WHERE attempt_id=?",String.class,attempt.id().toString()));
                assertEquals(20,jdbc.queryForObject("SELECT COUNT(*) FROM auth_hr_inventory_page",Integer.class));
                assertEquals(4,jdbc.queryForObject("SELECT COUNT(*) FROM auth_hr_inventory_anchor",Integer.class));
                var expiredAgain=HrHandoffBackgroundReviewRpc.Request.sign(t,key,command.digest(),attempt.id(),clock.instant(),marketingPin.id(),marketing.getPrivate());
                assertEquals(AuthzErrorCode.EXPIRED,assertThrows(AuthzException.class,()->reviewBackend.reviewed(expiredAgain)).code());
                assertThrows(AuthzException.class,()->recovered.freshReview(t,next.id(),key,command.digest()));
                System.out.println("HR_AUTH_EXPIRED_VERIFIED_ROOT_IMMUTABLE_NEW_READ_CAPTURE_REQUIRES_COMPLETE_NEW_PROOF_OK");
            }finally{clock.set(at);}
            assertEquals(AuthzErrorCode.EXPIRED,assertThrows(AuthzException.class,()->recovered.freshReview(t,attempt.id(),key,command.digest())).code());
            // 受控中央原真审批状态配合本库真实原命令/逐页历史校验，只观察本页准备依据，不签执行许可。
            approvedCentral.set(true);clock.set(at.plusSeconds(10));
            var preparing=AuthHrInventoryEvidenceStore.Purpose.PREPARE_RECHECK;
            var preparation=recovered.begin(t,key,command.digest(),preparing);
            var plan=HrHandoffBatchPlan.fromFrozenManifest(t,frozenManifest);
            var customer=HrHandoffCompletionEvidence.Domain.CUSTOMER;
            var planned=plan.first(customer);
            assertThrows(AuthzException.class,()->recovered.preparationPage(t,preparation.id(),key,command.digest(),customer,planned,realApproval));
            // SOURCE_RECHECK即使完整也不能替PREPARE_RECHECK的实际完整根。
            assertThrows(AuthzException.class,()->recovered.preparationPage(t,attempt.id(),key,command.digest(),customer,planned,realApproval));
            for(var seal:seals){
                var d=seal.domain();var pin=domainPins.get(d);var pair=domainKeys.get(d);long stamp=clock.instant().getEpochSecond();
                var s0=new HrHandoffCompletionEvidence.SourceSeal(d,seal.caseKey(),preparation.captures().get(d),seal.cuts(),stamp,stamp+8,pin.id(),null);
                var signedSource=new HrHandoffCompletionEvidence.SourceSeal(d,s0.caseKey(),s0.nonce(),s0.cuts(),s0.issued(),s0.expires(),s0.keyId(),
                        com.bkanent.common.security.ServiceIdentityCrypto.encodeSignature(com.bkanent.common.security.ServiceIdentityCrypto.sign(
                                "bkanent:hr-handoff:completion:v1:source:"+HrHandoffCompletionEvidence.purposeToken(d),AuthzContract.ALGORITHM,s0.bytes(),pair.getPrivate())));
                var r0=new HrHandoffAuthorityRpc.RightsSeal(d,t.binding(),t.source().receiver(),signedSource.stableDigest(),List.of(),s0.nonce(),stamp,stamp+8,pin.id(),null);
                var rights=new HrHandoffAuthorityRpc.RightsSeal(d,t.binding(),t.source().receiver(),signedSource.stableDigest(),List.of(),s0.nonce(),stamp,stamp+8,pin.id(),
                        com.bkanent.common.security.ServiceIdentityCrypto.encodeSignature(com.bkanent.common.security.ServiceIdentityCrypto.sign(
                                "bkanent:domain-to-auth:hr-case-rights:v1:"+HrHandoffCompletionEvidence.purposeToken(d),AuthzContract.ALGORITHM,r0.bytes(),pair.getPrivate())));
                recovered.recordAnchor(t,preparation.id(),key,command.digest(),HrHandoffDomainAnchor.from(signedSource,rights),preparing);
                for(var cut:seal.cuts()){
                    int offset=0;
                    do{
                        int end=offset+Math.min(HrHandoffJdbcPages.PAGE_SIZE,cut.items().size()-offset);
                        var page=HrHandoffManifestPage.sign(t,preparation.captures().get(d),cut.family(),seal.stableDigest(),cut.coverageRevision(),offset,
                                cut.items().size(),cut.items().subList(offset,end),List.of(),preparation.started(),clock.instant(),pin.id(),pair.getPrivate());
                        recovered.record(t,preparation.id(),key,command.digest(),page,preparing);
                        offset=end;
                    }while(offset<cut.items().size());
                }
            }
            assertEquals(t.manifestDigest(),recovered.verifyWhole(t,preparation.id(),key,command.digest(),preparing));
            var fact=recovered.preparationPage(t,preparation.id(),key,command.digest(),customer,planned,realApproval);
            assertEquals(preparation.captures().get(customer),fact.capture());assertEquals(planned,fact.page());
            assertEquals(realApproval,fact.approval());assertEquals(seals.get(0).stableDigest(),fact.source());assertEquals(906,fact.recipientBroker());
            assertEquals(at.plusSeconds(18).getEpochSecond(),fact.expires());
            var batchAuthority=new AuthHrBatchPrepareAuthority(recovered,marketingPin,authPin,authority.getPrivate(),clock);
            var prepareRequest=HrHandoffBatchPrepareRpc.Request.sign(t,key,command.digest(),realApproval,preparation.id(),customer,planned,
                    clock.instant(),marketingPin.id(),marketing.getPrivate());
            var permit=batchAuthority.authorize(prepareRequest);
            permit.verify(prepareRequest,customer,marketingPin,authPin,clock.instant());
            assertEquals(fact.capture(),permit.capture());assertEquals(fact.source(),permit.source());assertEquals(fact.recipientBroker(),permit.recipientBroker());
            assertEquals(fact.expires(),permit.expires());
            var anotherPage=plan.next(customer,planned).orElseThrow();
            var different=HrHandoffBatchPrepareRpc.Request.sign(t,key,command.digest(),realApproval,preparation.id(),customer,anotherPage,
                    clock.instant(),marketingPin.id(),marketing.getPrivate());
            assertThrows(AuthzException.class,()->permit.verify(different,customer,marketingPin,authPin,clock.instant()));
            assertThrows(AuthzException.class,()->permit.verify(prepareRequest,HrHandoffCompletionEvidence.Domain.LISTING,marketingPin,authPin,clock.instant()));
            var wrongPurpose=HrHandoffBatchPrepareRpc.Request.sign(t,key,command.digest(),realApproval,attempt.id(),customer,planned,
                    clock.instant(),marketingPin.id(),marketing.getPrivate());
            assertThrows(AuthzException.class,()->batchAuthority.authorize(wrongPurpose));
            var wrongApproval=HrHandoffBatchPrepareRpc.Request.sign(t,key,command.digest(),HrHandoffCompletionEvidence.digest("wrong-approval"),
                    preparation.id(),customer,planned,clock.instant(),marketingPin.id(),marketing.getPrivate());
            assertThrows(AuthzException.class,()->batchAuthority.authorize(wrongApproval));
            var falsePage=new HrHandoffBatchPlan.Page(planned.family(),planned.coverageRevision(),planned.from(),planned.total(),planned.items(),
                    HrHandoffCompletionEvidence.digest("wrong-page-digest"));
            assertThrows(AuthzException.class,()->recovered.preparationPage(t,preparation.id(),key,command.digest(),customer,falsePage,realApproval));
            assertThrows(AuthzException.class,()->recovered.preparationPage(t,preparation.id(),key,command.digest(),customer,planned,HrHandoffCompletionEvidence.digest("wrong-approval")));
            liveCentral.set(false);
            try{assertThrows(AuthzException.class,()->recovered.preparationPage(t,preparation.id(),key,command.digest(),customer,planned,realApproval));}
            finally{liveCentral.set(true);}
            clock.set(at.plusSeconds(19));
            assertThrows(AuthzException.class,()->permit.verify(prepareRequest,customer,marketingPin,authPin,clock.instant()));
            var exactCurrentRequest=HrHandoffBatchPrepareRpc.Request.sign(t,key,command.digest(),realApproval,preparation.id(),customer,planned,
                    clock.instant(),marketingPin.id(),marketing.getPrivate());
            var exactCurrent=batchAuthority.authorize(exactCurrentRequest);
            exactCurrent.verify(exactCurrentRequest,customer,marketingPin,authPin,clock.instant());
            assertEquals(permit.capture(),exactCurrent.capture());assertEquals(at.plusSeconds(27).getEpochSecond(),exactCurrent.expires());
            var samePageCurrent=recovered.preparationPage(t,preparation.id(),key,command.digest(),customer,planned,realApproval);
            assertEquals(fact.capture(),samePageCurrent.capture());assertEquals(at.plusSeconds(27).getEpochSecond(),samePageCurrent.expires());
            assertEquals(40,jdbc.queryForObject("SELECT COUNT(*) FROM auth_hr_inventory_page",Integer.class));
            assertEquals(8,jdbc.queryForObject("SELECT COUNT(*) FROM auth_hr_inventory_anchor",Integer.class));
            var finalPurpose=AuthHrInventoryEvidenceStore.Purpose.FINAL_RECHECK;
            var finalRead=recovered.begin(t,key,command.digest(),finalPurpose);
            var finalAuthority=new AuthHrFinalPreparePageAuthority(recovered,marketingPin,authPin,authority.getPrivate(),clock);
            var finalRequest=com.bkanent.common.authz.HrHandoffFinalPreparePageRpc.Request.sign(t,key,command.digest(),realApproval,
                    preparation.id(),finalRead.id(),customer,planned,HrHandoffCompletionEvidence.digest("actual-local-partial-reference"),
                    clock.instant(),marketingPin.id(),marketing.getPrivate());
            assertThrows(AuthzException.class,()->finalAuthority.authorize(finalRequest));
            for(var seal:seals){
                var d=seal.domain();var pin=domainPins.get(d);var pair=domainKeys.get(d);long stamp=clock.instant().getEpochSecond();
                var s0=new HrHandoffCompletionEvidence.SourceSeal(d,seal.caseKey(),finalRead.captures().get(d),seal.cuts(),stamp,stamp+8,pin.id(),null);
                var signedSource=new HrHandoffCompletionEvidence.SourceSeal(d,s0.caseKey(),s0.nonce(),s0.cuts(),s0.issued(),s0.expires(),s0.keyId(),
                        com.bkanent.common.security.ServiceIdentityCrypto.encodeSignature(com.bkanent.common.security.ServiceIdentityCrypto.sign(
                                "bkanent:hr-handoff:completion:v1:source:"+HrHandoffCompletionEvidence.purposeToken(d),AuthzContract.ALGORITHM,s0.bytes(),pair.getPrivate())));
                var r0=new HrHandoffAuthorityRpc.RightsSeal(d,t.binding(),t.source().receiver(),signedSource.stableDigest(),List.of(),s0.nonce(),stamp,stamp+8,pin.id(),null);
                var rights=new HrHandoffAuthorityRpc.RightsSeal(d,t.binding(),t.source().receiver(),signedSource.stableDigest(),List.of(),s0.nonce(),stamp,stamp+8,pin.id(),
                        com.bkanent.common.security.ServiceIdentityCrypto.encodeSignature(com.bkanent.common.security.ServiceIdentityCrypto.sign(
                                "bkanent:domain-to-auth:hr-case-rights:v1:"+HrHandoffCompletionEvidence.purposeToken(d),AuthzContract.ALGORITHM,r0.bytes(),pair.getPrivate())));
                recovered.recordAnchor(t,finalRead.id(),key,command.digest(),HrHandoffDomainAnchor.from(signedSource,rights),finalPurpose);
                for(var cut:seal.cuts()){
                    int offset=0;
                    do{
                        int end=offset+Math.min(HrHandoffJdbcPages.PAGE_SIZE,cut.items().size()-offset);
                        var page=HrHandoffManifestPage.sign(t,finalRead.captures().get(d),cut.family(),seal.stableDigest(),cut.coverageRevision(),offset,
                                cut.items().size(),cut.items().subList(offset,end),List.of(),finalRead.started(),clock.instant(),pin.id(),pair.getPrivate());
                        recovered.record(t,finalRead.id(),key,command.digest(),page,finalPurpose);
                        offset=end;
                    }while(offset<cut.items().size());
                }
            }
            assertEquals(t.manifestDigest(),recovered.verifyWhole(t,finalRead.id(),key,command.digest(),finalPurpose));
            var finalPermit=finalAuthority.authorize(finalRequest);
            finalPermit.verify(finalRequest,customer,marketingPin,authPin,clock.instant());
            assertEquals(preparation.captures().get(customer),finalPermit.preparedCapture());
            assertEquals(finalRead.captures().get(customer),finalPermit.finalCapture());
            assertEquals(fact.source(),finalPermit.source());assertEquals(fact.recipientBroker(),finalPermit.recipientBroker());
            assertEquals(at.plusSeconds(27).getEpochSecond(),finalPermit.expires());
            assertThrows(AuthzException.class,()->finalPermit.verify(finalRequest,HrHandoffCompletionEvidence.Domain.LISTING,marketingPin,authPin,clock.instant()));
            assertThrows(AuthzException.class,()->recovered.finalPreparationPage(t,attempt.id(),finalRead.id(),key,command.digest(),customer,planned,realApproval));
            liveCentral.set(false);
            try{assertThrows(AuthzException.class,()->finalAuthority.authorize(finalRequest));}
            finally{liveCentral.set(true);}
            assertEquals(60,jdbc.queryForObject("SELECT COUNT(*) FROM auth_hr_inventory_page",Integer.class));
            assertEquals(12,jdbc.queryForObject("SELECT COUNT(*) FROM auth_hr_inventory_anchor",Integer.class));
            var proofMap=new java.util.EnumMap<HrHandoffCompletionEvidence.Domain,com.bkanent.common.authz.HrHandoffFinalActivateRpc.DomainProof>(HrHandoffCompletionEvidence.Domain.class);
            for(var d:HrHandoffCompletionEvidence.Domain.values()){
                var page=plan.first(d);
                for(;;){var next=plan.next(d,page);if(next.isEmpty())break;page=next.orElseThrow();}
                var q=com.bkanent.common.authz.HrHandoffFinalPreparePageRpc.Request.sign(t,key,command.digest(),realApproval,preparation.id(),finalRead.id(),d,page,
                        HrHandoffCompletionEvidence.digest("controlled-local-scope:"+d),clock.instant(),marketingPin.id(),marketing.getPrivate());
                var qPermit=finalAuthority.authorize(q);
                var localCommand=com.bkanent.common.authz.HrHandoffDomainFinalPageRpc.Command.sign(com.bkanent.common.authz.HrHandoffDomainFinalPageRpc.Mode.FINALIZE,
                        q,qPermit,clock.instant(),marketingPin.id(),marketing.getPrivate());
                // 域末页真实签名的受控对手：Auth测试不冒称任何域已经执行。
                var localResult=new com.bkanent.common.authz.HrHandoffFinalPageJournal.Result(q.partialRef(),page.digest(),
                        HrHandoffCompletionEvidence.digest("controlled-local-final-page:"+d),page.items().size(),HrHandoffCompletionEvidence.digest("controlled-local-prepared:"+d));
                var view=com.bkanent.common.authz.HrHandoffDomainFinalPageRpc.View.sign(localCommand,localResult,clock.instant(),domainPins.get(d).id(),domainKeys.get(d).getPrivate());
                proofMap.put(d,new com.bkanent.common.authz.HrHandoffFinalActivateRpc.DomainProof(localCommand,view));
            }
            var commitPurpose=AuthHrInventoryEvidenceStore.Purpose.COMMIT_RECHECK;
            var commitRead=recovered.begin(t,key,command.digest(),commitPurpose);
            var activateAuthority=new AuthHrFinalActivateAuthority(recovered,marketingPin,authPin,authority.getPrivate(),clock);
            var requestActivate=com.bkanent.common.authz.HrHandoffFinalActivateRpc.Request.sign(t,key,command.digest(),realApproval,
                    preparation.id(),finalRead.id(),commitRead.id(),proofMap,clock.instant(),marketingPin.id(),marketing.getPrivate());
            assertThrows(AuthzException.class,()->activateAuthority.authorize(requestActivate));
            for(var seal:seals){
                var d=seal.domain();var pin=domainPins.get(d);var pair=domainKeys.get(d);long stamp=clock.instant().getEpochSecond();
                var s0=new HrHandoffCompletionEvidence.SourceSeal(d,seal.caseKey(),commitRead.captures().get(d),seal.cuts(),stamp,stamp+8,pin.id(),null);
                var signedSource=new HrHandoffCompletionEvidence.SourceSeal(d,s0.caseKey(),s0.nonce(),s0.cuts(),s0.issued(),s0.expires(),s0.keyId(),
                        com.bkanent.common.security.ServiceIdentityCrypto.encodeSignature(com.bkanent.common.security.ServiceIdentityCrypto.sign(
                                "bkanent:hr-handoff:completion:v1:source:"+HrHandoffCompletionEvidence.purposeToken(d),AuthzContract.ALGORITHM,s0.bytes(),pair.getPrivate())));
                var r0=new HrHandoffAuthorityRpc.RightsSeal(d,t.binding(),t.source().receiver(),signedSource.stableDigest(),List.of(),s0.nonce(),stamp,stamp+8,pin.id(),null);
                var rights=new HrHandoffAuthorityRpc.RightsSeal(d,t.binding(),t.source().receiver(),signedSource.stableDigest(),List.of(),s0.nonce(),stamp,stamp+8,pin.id(),
                        com.bkanent.common.security.ServiceIdentityCrypto.encodeSignature(com.bkanent.common.security.ServiceIdentityCrypto.sign(
                                "bkanent:domain-to-auth:hr-case-rights:v1:"+HrHandoffCompletionEvidence.purposeToken(d),AuthzContract.ALGORITHM,r0.bytes(),pair.getPrivate())));
                recovered.recordAnchor(t,commitRead.id(),key,command.digest(),HrHandoffDomainAnchor.from(signedSource,rights),commitPurpose);
                for(var cut:seal.cuts()){
                    int offset=0;
                    do{
                        int end=offset+Math.min(HrHandoffJdbcPages.PAGE_SIZE,cut.items().size()-offset);
                        var page=HrHandoffManifestPage.sign(t,commitRead.captures().get(d),cut.family(),seal.stableDigest(),cut.coverageRevision(),offset,
                                cut.items().size(),cut.items().subList(offset,end),List.of(),commitRead.started(),clock.instant(),pin.id(),pair.getPrivate());
                        recovered.record(t,commitRead.id(),key,command.digest(),page,commitPurpose);
                        offset=end;
                    }while(offset<cut.items().size());
                }
            }
            assertEquals(t.manifestDigest(),recovered.verifyWhole(t,commitRead.id(),key,command.digest(),commitPurpose));
            var activation=activateAuthority.authorize(requestActivate);
            activation.verify(requestActivate,authPin,originalReviewReply.actual(),clock.instant());
            assertEquals(command.reviewer(),activation.activation().actor());assertEquals(command.original(),activation.activation().originalRequestDigest());
            assertEquals(at.plusSeconds(27).getEpochSecond(),activation.activation().expires());
            liveCentral.set(false);
            try{assertThrows(AuthzException.class,()->activateAuthority.authorize(requestActivate));}
            finally{liveCentral.set(true);}
            clock.set(at.plusSeconds(27));
            assertThrows(AuthzException.class,()->activation.verify(requestActivate,authPin,originalReviewReply.actual(),clock.instant()));
            var commitAgain=recovered.begin(t,key,command.digest(),commitPurpose);
            assertNotEquals(commitRead.id(),commitAgain.id());assertEquals(AuthHrInventoryEvidenceStore.State.COLLECTING,commitAgain.state());
            var renewed=com.bkanent.common.authz.HrHandoffFinalActivateRpc.Request.sign(t,key,command.digest(),realApproval,
                    preparation.id(),finalRead.id(),commitAgain.id(),proofMap,clock.instant(),marketingPin.id(),marketing.getPrivate());
            assertThrows(AuthzException.class,()->activateAuthority.authorize(renewed));
            assertEquals(80,jdbc.queryForObject("SELECT COUNT(*) FROM auth_hr_inventory_page",Integer.class));
            assertEquals(16,jdbc.queryForObject("SELECT COUNT(*) FROM auth_hr_inventory_anchor",Integer.class));
            System.out.println("HR_AUTH_REAL_FOUR_COMPLETE_ROOTS_EXACT_DOMAIN_FINAL_RECEIPTS_ACTIVATE_SHORT_PROOF_NOT_COMMITTED_OK");
            clock.set(at.plusSeconds(30));
            assertThrows(AuthzException.class,()->finalAuthority.authorize(finalRequest));
            assertThrows(AuthzException.class,()->recovered.preparationPage(t,preparation.id(),key,command.digest(),customer,planned,realApproval));
            System.out.println("HR_AUTH_FINAL_PREPARE_EXACT_INDEPENDENT_ACTUAL_VERIFIED_CURRENT_ROOTS_ROLE_DENIAL_NO_EXECUTION_OK");
            clock.set(at);
            System.out.println("HR_AUTH_PREPARE_READ_EXACT_ACTUAL_APPROVED_PAGE_OLD_ROOT_WRONG_OR_EXPIRED_DENIED_NO_EXECUTION_OK");
            System.out.println("HR_AUTH_SHORT_PREPARE_ONLY_EXACT_PAGE_SOURCE_ORIGINAL_REVIEW_AND_CURRENT_AUTHORITY_OK");
            System.out.println("HR_AUTH_PENDING_COMMAND_EXACT_ORIGINAL_CURRENT_REAL_SCOPE_AND_REVISION_FAIL_CLOSED_OK");
        }finally{
            jdbc.update("UPDATE auth_authorization_policy SET role_only_mode=? WHERE policy_id=1",previousMode);
        }
    }

    private void runCaseBridge(Path bridge,HandoffFinalizeScopeSelection select,java.security.KeyPair ticket,long originMembership,
                               java.time.LocalDate businessDate) throws Exception {
        if ("1".equals(System.getenv("BK_HANDOFF_JOINT_CASE"))) {
            runCombinedExternalBusinessBridge(bridge,select,ticket,originMembership,businessDate);
            return;
        }
        if ("1".equals(System.getenv("BK_HANDOFF_CUSTOMER_CASE"))) {
            runCustomerCaseBridge(bridge,select,ticket,originMembership,businessDate);
            return;
        }
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var marketing=com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(
                Files.readString(waitCaseFile(bridge.resolve("marketing-case-public"),2)));
        var listing=com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(
                Files.readString(waitCaseFile(bridge.resolve("listing-case-public"),2)));
        writeCaseProof(bridge.resolve("case-auth-public"),com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(ticket.getPublic()));
        Files.writeString(bridge.resolve("auth-case-armed"),"ready");
        var department=json.readValue(waitCaseFile(bridge.resolve("marketing-case-proof.json"),12).toFile(),HandoffFinalizeCaseEvidence.DepartmentProof.class);
        clock.set(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        var locator=new HandoffFinalizeCaseEvidence.FrozenStore(101,501,1,originMembership,businessDate.toString());
        boolean five="1".equals(System.getenv("BK_HANDOFF_LISTING_FIVE"));
        boolean pendingItem="1".equals(System.getenv("BK_HANDOFF_LISTING_PENDING_ITEM"));
        boolean pendingReceipt="1".equals(System.getenv("BK_HANDOFF_LISTING_PENDING_RECEIPT"));
        boolean pendingReview="1".equals(System.getenv("BK_HANDOFF_LISTING_PENDING_REVIEW"));
        boolean additional="1".equals(System.getenv("BK_HANDOFF_LISTING_ADDITIONAL"));
        var pre=five ? select.preReadListingFive(department,"fixture-marketing-case",marketing,locator,1,"scope",ticket.getPrivate())
                : additional ? select.preReadListingAdditional(department,"fixture-marketing-case",marketing,locator,1,"scope",ticket.getPrivate())
                : select.preRead(department,"fixture-marketing-case",marketing,locator,1,"scope",ticket.getPrivate());
        if (additional || five) assertThrows(AuthzException.class,()->HandoffFinalizeCaseEvidence.verifyReadPermit(
                department,pre,"scope",ticket.getPublic(),clock.instant()));
        writeCaseProof(bridge.resolve("case-read-permit.json"),json.writeValueAsString(pre));
        java.util.UUID challenge=null;
        HandoffFinalizeCaseEvidence.LiveCheck mark=null;
        var livePermit=pre;
        boolean receiptReview="1".equals(System.getenv("BK_HANDOFF_PENDING_TRANSFER_NATIVE_REVIEW"));
        int endReceiptReads=("1".equals(System.getenv("BK_HANDOFF_PENDING_TRANSFER_ACK_DRIFT"))?12:10)+(receiptReview?2:0);
        for (int i=1;i<=("1".equals(System.getenv("BK_HANDOFF_LISTING_PENDING_TRANSFER_BOARD"))?("1".equals(System.getenv("BK_HANDOFF_PENDING_TRANSFER_REAL_ACK"))
                ?endReceiptReads:4):pendingReview?11:pendingReceipt?10:pendingItem?7:five?("1".equals(System.getenv("BK_HANDOFF_LISTING_FIVE_ITEMS"))?("1".equals(System.getenv("BK_HANDOFF_LISTING_FIVE_UNIFIED_ONLY"))?6:12):"1".equals(System.getenv("BK_HANDOFF_LISTING_DRAFT_ITEMS"))?("1".equals(System.getenv("BK_HANDOFF_LISTING_DRAFT_RECEIPT"))?11:5):11):additional?6:2);i++) {
            if (i==3 && "1".equals(System.getenv("BK_HANDOFF_LISTING_PENDING_TRANSFER_BOARD"))) {
                waitCaseFile(bridge.resolve("pending-transfer-refresh"),4);
                clock.set(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
                livePermit=select.preReadListingFive(department,"fixture-marketing-case",marketing,locator,1,"scope",ticket.getPrivate());
                assertNotEquals(pre.nonce(),livePermit.nonce());
                assertEquals(pre.store(),livePermit.store());
                assertEquals(pre.grantId(),livePermit.grantId());
                assertEquals(pre.permissionRevision(),livePermit.permissionRevision());
                writeCaseProof(bridge.resolve("pending-transfer-fresh-permit.json"),json.writeValueAsString(livePermit));
            }
            if ((i==5 || i==8 || i==11 || i==13 && receiptReview)
                    && "1".equals(System.getenv("BK_HANDOFF_PENDING_TRANSFER_REAL_ACK"))) {
                int round=i==5?1:i==8?2:3;
                boolean separateReview=i==11 && receiptReview;
                waitCaseFile(bridge.resolve(separateReview?"pending-transfer-read-review-renew":"pending-transfer-ack-renew-"+round),10);
                clock.set(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
                var prior=livePermit;
                livePermit=select.preReadListingFive(department,"fixture-marketing-case",marketing,locator,1,"scope",ticket.getPrivate());
                assertNotEquals(prior.nonce(),livePermit.nonce());
                assertEquals(prior.store(),livePermit.store());
                assertEquals(prior.grantId(),livePermit.grantId());
                var name=separateReview?"pending-transfer-read-review-permit.json":"pending-transfer-ack-permit-"+round+".json";
                writeCaseProof(bridge.resolve(name),json.writeValueAsString(livePermit));
            }
            challenge=java.util.UUID.fromString(Files.readString(waitCaseFile(bridge.resolve("read-challenge-"+i),4)));
            mark=json.readValue(waitCaseFile(bridge.resolve("read-marketing-"+i+".json"),4).toFile(),HandoffFinalizeCaseEvidence.LiveCheck.class);
            clock.set(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
            var confirmed=five ? select.recheckListingFiveRead(department,"fixture-marketing-case",marketing,livePermit,challenge,
                    mark,"scope",ticket.getPublic(),ticket.getPrivate())
                    : additional ? select.recheckListingAdditionalRead(department,"fixture-marketing-case",marketing,livePermit,challenge,mark,"scope",
                            ticket.getPublic(),ticket.getPrivate())
                    : select.recheckRead(department,"fixture-marketing-case",marketing,livePermit,challenge,mark,"scope",ticket.getPublic(),ticket.getPrivate());
            writeCaseProof(bridge.resolve("read-auth-"+i+".json"),json.writeValueAsString(confirmed));
        }
        if (five) {
            var fiveProof=json.readValue(waitCaseFile(bridge.resolve("listing-case-proof.json"),4).toFile(),
                    HandoffFinalizeCaseEvidence.ListingFiveProof.class);
            if ("1".equals(System.getenv("BK_HANDOFF_LISTING_PENDING_TRANSFER_BOARD"))) {
                var proofName=receiptReview?"pending-transfer-read-review-proof.json":
                        "1".equals(System.getenv("BK_HANDOFF_PENDING_TRANSFER_REAL_ACK"))
                            ?"pending-transfer-ack-proof-2.json":"pending-transfer-board-proof.json";
                var both=json.readValue(waitCaseFile(bridge.resolve(proofName),4).toFile(),
                        com.bkanent.common.authz.ListingDraftItemsEvidence.PendingTransferBundle.class);
                boolean drift="1".equals(System.getenv("BK_HANDOFF_PENDING_TRANSFER_ACK_DRIFT"));
                if (!drift) {
                    assertNotNull(HandoffFinalizeCaseEvidence.verifyListingFiveProof(department,livePermit,both.cut(),
                            "scope",ticket.getPublic(),"fixture-listing-case",listing,clock.instant()));
                }
                var fresh=livePermit;
                assertThrows(AuthzException.class,()->HandoffFinalizeCaseEvidence.verifyListingFiveProof(department,fresh,fiveProof,
                        "scope",ticket.getPublic(),"fixture-listing-case",listing,clock.instant()));
            } else {
                assertNotNull(HandoffFinalizeCaseEvidence.verifyListingFiveProof(department,pre,fiveProof,
                        "scope",ticket.getPublic(),"fixture-listing-case",listing,clock.instant()));
            }
            if (pendingItem) {
                var request=json.readValue(waitCaseFile(bridge.resolve("pending-item-request.json"),4).toFile(),
                        HandoffFinalizeCaseEvidence.ListingPendingSigningItemRequest.class);
                var item=json.readValue(waitCaseFile(bridge.resolve("pending-item-proof.json"),4).toFile(),
                        HandoffFinalizeCaseEvidence.ListingPendingSigningItemProof.class);
                assertEquals(item,HandoffFinalizeCaseEvidence.verifyListingPendingSigningItemProof(department,pre,request,item,
                        "scope",ticket.getPublic(),"fixture-marketing-case",marketing,"fixture-listing-case",listing,clock.instant()));
                System.out.println("HANDOFF_LISTING_PENDING_SIGNING_AUTH_EXACT_ITEM_SCOPE_OK");
            }
            var latest=challenge;
            var approval=mark;
            assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,
                    ()->select.recheckListingAdditionalRead(department,"fixture-marketing-case",marketing,pre,latest,approval,
                            "scope",ticket.getPublic(),ticket.getPrivate())).code());
            // 撤回的是当前真实活性对应的新票；旧票本来已过期，不用它假充撤权拒绝。
            var currentReadPermit=livePermit;
            jdbc.update("UPDATE auth_handoff_finalize_scope_grant SET revoked_at=?",Timestamp.from(clock.instant()));
            assertEquals(AuthzErrorCode.PERMISSION_DENIED,assertThrows(AuthzException.class,
                    ()->select.recheckListingFiveRead(department,"fixture-marketing-case",marketing,currentReadPermit,latest,approval,
                            "scope",ticket.getPublic(),ticket.getPrivate())).code());
            jdbc.update("UPDATE auth_handoff_finalize_scope_grant SET revoked_at=NULL");
            Files.writeString(bridge.resolve("auth-case-complete"),"范围通过，不办结");
            System.out.println("HANDOFF_REAL_AUTH_TWO_SIGNERS_EXACT_CASE_SCOPE_OK");
            System.out.println("HANDOFF_LISTING_FIVE_AUTH_LIVE_REVOKED_OLD_PURPOSE_DENIED_OK");
            return;
        }
        if (additional) {
            var materials=json.readValue(waitCaseFile(bridge.resolve("listing-case-proof.json"),4).toFile(),
                    HandoffFinalizeCaseEvidence.ListingAdditionalProof.class);
            assertNotNull(HandoffFinalizeCaseEvidence.verifyListingAdditionalProof(department,pre,materials,
                    "scope",ticket.getPublic(),"fixture-listing-case",listing,clock.instant()));
            var latest=challenge;
            var approval=mark;
            assertThrows(AuthzException.class,()->select.recheckRead(department,"fixture-marketing-case",marketing,pre,
                    latest,approval,"scope",ticket.getPublic(),ticket.getPrivate()));
            jdbc.update("UPDATE auth_handoff_finalize_scope_grant SET revoked_at=?",Timestamp.from(clock.instant()));
            assertThrows(AuthzException.class,()->select.recheckListingAdditionalRead(department,"fixture-marketing-case",marketing,
                    pre,latest,approval,"scope",ticket.getPublic(),ticket.getPrivate()));
            jdbc.update("UPDATE auth_handoff_finalize_scope_grant SET revoked_at=NULL");
            Files.writeString(bridge.resolve("auth-case-complete"),"范围通过，不办结");
            System.out.println("HANDOFF_REAL_AUTH_TWO_SIGNERS_EXACT_CASE_SCOPE_OK");
            System.out.println("HANDOFF_LISTING_ADDITIONAL_AUTH_DISTINCT_SCOPE_REVOCATION_OK");
            return;
        }
        var materials=json.readValue(waitCaseFile(bridge.resolve("listing-case-proof.json"),10).toFile(),HandoffFinalizeCaseEvidence.ListingProof.class);
        jdbc.update("UPDATE auth_handoff_finalize_scope_grant SET revoked_at=?",Timestamp.from(clock.instant()));
        var latestChallenge=challenge;
        var latestMark=mark;
        assertThrows(AuthzException.class,()->select.recheckRead(department,"fixture-marketing-case",marketing,pre,
                latestChallenge,latestMark,"scope",ticket.getPublic(),ticket.getPrivate()));
        jdbc.update("UPDATE auth_handoff_finalize_scope_grant SET revoked_at=NULL");
        clock.set(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        var proof=select.issueForCase(department,"fixture-marketing-case",marketing,materials,"fixture-listing-case",listing,1,"scope",ticket.getPrivate());
        assertEquals(department.scope().cutDigest(),proof.subject().cutDigest());
        assertEquals(department.scope().nonce(),proof.subject().nonce());
        assertEquals(materials.store().threeKindsDigest(),proof.inventoryDigest());
        assertEquals(101,proof.subject().storeOrg());
        assertEquals(105,proof.subject().department());
        assertThrows(AuthzException.class,()->select.issueForCase(department,"fixture-marketing-case",marketing,materials,
                "other-key",listing,1,"scope",ticket.getPrivate()));
        assertThrows(AuthzException.class,()->select.issueForCase(department,"fixture-marketing-case",marketing,materials,
                "fixture-listing-case",listing,2,"scope",ticket.getPrivate()));
        var scope=department.scope();
        var altered=new HandoffFinalizeCaseEvidence.DepartmentProof(new HandoffFinalizeCaseEvidence.Case(scope.company(),
                scope.department(),scope.outgoing(),scope.receiver(),scope.reviewer(),scope.assigner(),scope.assignment(),
                scope.assignmentVersion(),scope.dutyVersion(),scope.archiveVersion()+1,scope.cutDigest(),scope.nonce(),
                scope.issuedAt(),scope.expiresAt()),department.keyId(),department.signature());
        assertThrows(AuthzException.class,()->select.issueForCase(altered,"fixture-marketing-case",marketing,materials,
                "fixture-listing-case",listing,1,"scope",ticket.getPrivate()));
        var wrongStore=new HandoffFinalizeCaseEvidence.Store(materials.store().organization(),materials.store().business()+1,
                materials.store().mappingRevision(),materials.store().originMembership(),materials.store().businessDate(),materials.store().threeKindsDigest());
        var alteredStore=new HandoffFinalizeCaseEvidence.ListingProof(materials.departmentDigest(),wrongStore,materials.keyId(),materials.signature());
        assertThrows(AuthzException.class,()->select.issueForCase(department,"fixture-marketing-case",marketing,alteredStore,
                "fixture-listing-case",listing,1,"scope",ticket.getPrivate()));
        jdbc.update("UPDATE auth_handoff_finalize_scope_grant SET revoked_at=?",Timestamp.from(clock.instant()));
        assertThrows(AuthzException.class,()->select.issueForCase(department,"fixture-marketing-case",marketing,materials,
                "fixture-listing-case",listing,1,"scope",ticket.getPrivate()));
        jdbc.update("UPDATE auth_handoff_finalize_scope_grant SET revoked_at=NULL");
        Files.writeString(bridge.resolve("auth-case-complete"),"范围通过，不办结");
        System.out.println("HANDOFF_REAL_AUTH_TWO_SIGNERS_EXACT_CASE_SCOPE_OK");
    }

    private void runCustomerCaseBridge(Path bridge,HandoffFinalizeScopeSelection select,java.security.KeyPair ticket,
            long originMembership,java.time.LocalDate day) throws Exception {
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var marketing=com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(
                Files.readString(waitCaseFile(bridge.resolve("marketing-case-public"),2)));
        writeCaseProof(bridge.resolve("customer-case-store-basis"),originMembership+" "+day+"\n");
        var customer=com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(
                Files.readString(waitCaseFile(bridge.resolve("customer-case-public"),150)));
        writeCaseProof(bridge.resolve("case-auth-public"),com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(ticket.getPublic()));
        Files.writeString(bridge.resolve("auth-case-armed"),"ready");
        var department=json.readValue(waitCaseFile(bridge.resolve("marketing-case-proof.json"),12).toFile(),
                HandoffFinalizeCaseEvidence.DepartmentProof.class);
        boolean assets="1".equals(System.getenv("BK_HANDOFF_CUSTOMER_ASSET_ENUM"));
        // 合成桥统一按本次签发的逻辑时钟验三进程，线上授权时限不变。
        clock.set(assets?Instant.ofEpochSecond(department.scope().issuedAt()):Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        var locator=new HandoffFinalizeCaseEvidence.FrozenStore(101,501,1,originMembership,day.toString());
        boolean moved=assets && "1".equals(System.getenv("BK_HANDOFF_CUSTOMER_ASSET_MOVE"));
        var permit=moved?select.preReadMovedCustomerAsset(department,"fixture-marketing-case",marketing,locator,1,"scope",ticket.getPrivate())
                :select.preReadCustomer(department,"fixture-marketing-case",marketing,locator,1,"scope",ticket.getPrivate());
        if (moved) {
            assertThrows(AuthzException.class,()->select.preReadCustomer(department,"fixture-marketing-case",marketing,locator,1,"scope",ticket.getPrivate()));
            assertThrows(AuthzException.class,()->select.preReadMovedCustomerAsset(department,"fixture-marketing-case",marketing,locator,2,"scope",ticket.getPrivate()));
            assertThrows(AuthzException.class,()->HandoffFinalizeCaseEvidence.verifyCustomerReadPermit(department,permit,"scope",ticket.getPublic(),clock.instant()));
        }
        assertThrows(AuthzException.class,()->HandoffFinalizeCaseEvidence.verifyReadPermit(department,permit,
                "scope",ticket.getPublic(),clock.instant()));
        writeCaseProof(bridge.resolve("case-read-permit.json"),json.writeValueAsString(permit));
        boolean selected="1".equals(System.getenv("BK_HANDOFF_CUSTOMER_ITEM"));
        java.util.UUID challenge=null;
        HandoffFinalizeCaseEvidence.LiveCheck mark=null;
        boolean enumerate="1".equals(System.getenv("BK_HANDOFF_CUSTOMER_OPEN_ENUM"));
        boolean acknowledged="1".equals(System.getenv("BK_HANDOFF_CUSTOMER_RECEIPT"));
        for (int i=1;i<=(assets?3:enumerate?7:acknowledged?11:selected?4:2);i++) {
            challenge=java.util.UUID.fromString(Files.readString(waitCaseFile(bridge.resolve("read-challenge-"+i),4)));
            mark=json.readValue(waitCaseFile(bridge.resolve("read-marketing-"+i+".json"),4).toFile(),HandoffFinalizeCaseEvidence.LiveCheck.class);
            if (!assets) clock.set(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
            var actual=moved?select.recheckMovedCustomerAsset(department,"fixture-marketing-case",marketing,permit,challenge,mark,
                    "scope",ticket.getPublic(),ticket.getPrivate()):select.recheckCustomerRead(department,"fixture-marketing-case",marketing,permit,challenge,mark,
                    "scope",ticket.getPublic(),ticket.getPrivate());
            writeCaseProof(bridge.resolve("read-auth-"+i+".json"),json.writeValueAsString(actual));
        }
        if (assets) {
            var request=json.readValue(waitCaseFile(bridge.resolve("customer-assets-request.json"),4).toFile(),
                    HandoffFinalizeCaseEvidence.CustomerOpenInquiryRequest.class);
            var proof=json.readValue(waitCaseFile(bridge.resolve("customer-assets-proof.json"),4).toFile(),
                    HandoffFinalizeCaseEvidence.CustomerOpenInquiryProof.class);
            assertEquals(1,HandoffFinalizeCaseEvidence.verifyCustomerOpenInquiryAssetProof(department,permit,request,proof,
                    "scope",ticket.getPublic(),"fixture-marketing-case",marketing,"fixture-customer-case",customer,clock.instant(),moved).items().size());
            assertThrows(AuthzException.class,()->HandoffFinalizeCaseEvidence.verifyCustomerOpenInquiryProof(department,permit,request,proof,
                    "scope",ticket.getPublic(),"fixture-marketing-case",marketing,"fixture-customer-case",customer,clock.instant()));
        } else if (enumerate) {
            var request=json.readValue(waitCaseFile(bridge.resolve("customer-open-request-3.json"),4).toFile(),
                    HandoffFinalizeCaseEvidence.CustomerOpenInquiryRequest.class);
            var proof=json.readValue(waitCaseFile(bridge.resolve("customer-open-proof-3.json"),4).toFile(),
                    HandoffFinalizeCaseEvidence.CustomerOpenInquiryProof.class);
            assertTrue(HandoffFinalizeCaseEvidence.verifyCustomerOpenInquiryProof(department,permit,request,proof,
                    "scope",ticket.getPublic(),"fixture-marketing-case",marketing,"fixture-customer-case",customer,clock.instant()).items().isEmpty());
        } else if (selected) {
            var selection=json.readValue(waitCaseFile(bridge.resolve("customer-selected-request.json"),4).toFile(),
                    HandoffFinalizeCaseEvidence.CustomerInquiryItemRequest.class);
            var picked=json.readValue(waitCaseFile(bridge.resolve("customer-case-proof.json"),4).toFile(),
                    HandoffFinalizeCaseEvidence.CustomerInquiryItemProof.class);
            var proof=HandoffFinalizeCaseEvidence.verifyCustomerInquiryItemProof(department,permit,selection,picked,
                    "scope",ticket.getPublic(),"fixture-marketing-case",marketing,"fixture-customer-case",customer,clock.instant());
            assertTrue(proof.opaqueRef().matches("[a-f0-9]{64}") && proof.versionDigest().matches("[a-f0-9]{64}"));
        } else {
            var proof=json.readValue(waitCaseFile(bridge.resolve("customer-case-proof.json"),4).toFile(),
                    HandoffFinalizeCaseEvidence.CustomerInquiryProof.class);
            assertNotNull(HandoffFinalizeCaseEvidence.verifyCustomerInquiryProof(department,permit,proof,
                    "scope",ticket.getPublic(),"fixture-customer-case",customer,clock.instant()));
        }
        jdbc.update("UPDATE auth_handoff_finalize_scope_grant SET revoked_at=?",Timestamp.from(clock.instant()));
        var latest=challenge;
        var latestMark=mark;
        assertThrows(AuthzException.class,()->select.recheckCustomerRead(department,"fixture-marketing-case",marketing,permit,latest,
                latestMark,"scope",ticket.getPublic(),ticket.getPrivate()));
        assertThrows(AuthzException.class,()->select.preReadCustomer(department,"fixture-marketing-case",marketing,locator,1,
                "scope",ticket.getPrivate()));
        if (moved) {
            assertThrows(AuthzException.class,()->select.recheckMovedCustomerAsset(department,"fixture-marketing-case",marketing,permit,latest,
                    latestMark,"scope",ticket.getPublic(),ticket.getPrivate()));
            jdbc.update("UPDATE auth_handoff_finalize_scope_grant SET revoked_at=NULL");
            Long incoming=jdbc.queryForObject("""
                    SELECT i.membership_id FROM auth_work_store_membership_event o JOIN auth_work_store_membership_event i
                        ON i.auth_event_id=o.auth_event_id AND i.action_code='MOVE_IN'
                    WHERE o.membership_id=? AND o.action_code='MOVE_OUT'
                    """,Long.class,originMembership);
            long operator=jdbc.queryForObject("SELECT operator_user_id FROM auth_work_store_membership_event WHERE membership_id=? AND event_slot='OPEN'",
                    Long.class,incoming);
            jdbc.update("UPDATE auth_work_store_membership_event SET operator_user_id=? WHERE membership_id=? AND event_slot='OPEN'",operator+10,incoming);
            assertThrows(AuthzException.class,()->select.preReadMovedCustomerAsset(department,"fixture-marketing-case",marketing,locator,1,"scope",ticket.getPrivate()));
            jdbc.update("UPDATE auth_work_store_membership_event SET operator_user_id=? WHERE membership_id=? AND event_slot='OPEN'",operator,incoming);
            jdbc.update("DELETE FROM auth_role_permission WHERE role_id=63 AND permission_code='customer.inquiry.read.own'");
            assertThrows(AuthzException.class,()->select.preReadMovedCustomerAsset(department,"fixture-marketing-case",marketing,locator,1,"scope",ticket.getPrivate()));
            jdbc.update("INSERT INTO auth_role_permission VALUES (63,'customer.inquiry.read.own')");
            org.movePrimaryMember(admin,101,6,103);
            assertThrows(AuthzException.class,()->select.preReadMovedCustomerAsset(department,"fixture-marketing-case",marketing,locator,1,"scope",ticket.getPrivate()));
            System.out.println("HANDOFF_REAL_AUTH_ACTIVE_STORE_MOVE_PAIRED_OLD_RECEIVER_REVOKED_OK");
        }
        jdbc.update("UPDATE auth_handoff_finalize_scope_grant SET revoked_at=NULL");
        Files.writeString(bridge.resolve("auth-case-complete"),"范围通过，不办结");
        System.out.println("HANDOFF_REAL_AUTH_TWO_SIGNERS_EXACT_CASE_SCOPE_OK");
        System.out.println("HANDOFF_CUSTOMER_AUTH_TWO_SIGNERS_REVOKED_READ_SCOPE_OK");
    }

    private void runCombinedExternalBusinessBridge(Path bridge,HandoffFinalizeScopeSelection select,java.security.KeyPair ticket,
            long membership,java.time.LocalDate day) throws Exception {
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var marketing=com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(Files.readString(waitCaseFile(bridge.resolve("marketing-case-public"),3)));
        writeCaseProof(bridge.resolve("customer-case-store-basis"),membership+" "+day+"\n");
        var customer=com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(Files.readString(waitCaseFile(bridge.resolve("customer-case-public"),12)));
        var listing=com.bkanent.common.security.ServiceIdentityCrypto.decodePublicKey(Files.readString(waitCaseFile(bridge.resolve("listing-case-public"),12)));
        writeCaseProof(bridge.resolve("case-auth-public"),com.bkanent.common.security.ServiceIdentityCrypto.encodePublicKey(ticket.getPublic()));
        Files.writeString(bridge.resolve("auth-case-armed"),"ready");
        var department=json.readValue(waitCaseFile(bridge.resolve("marketing-case-proof.json"),6).toFile(),HandoffFinalizeCaseEvidence.DepartmentProof.class);
        clock.set(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        var locator=new HandoffFinalizeCaseEvidence.FrozenStore(101,501,1,membership,day.toString());
        var pa=select.preRead(department,"fixture-marketing-case",marketing,locator,1,"scope",ticket.getPrivate());
        var pb=select.preReadCustomer(department,"fixture-marketing-case",marketing,locator,1,"scope",ticket.getPrivate());
        writeCaseProof(bridge.resolve("case-read-permit.json"),json.writeValueAsString(pa));
        writeCaseProof(bridge.resolve("customer-case-read-permit.json"),json.writeValueAsString(pb));
        for (int i=1;i<=2;i++) {
            for (String prefix:java.util.List.of("","customer-")) {
                var challenge=java.util.UUID.fromString(Files.readString(waitCaseFile(bridge.resolve(prefix+"read-challenge-"+i),4)));
                var mk=json.readValue(waitCaseFile(bridge.resolve(prefix+"read-marketing-"+i+".json"),4).toFile(),HandoffFinalizeCaseEvidence.LiveCheck.class);
                clock.set(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
                var proof=prefix.isEmpty() ? select.recheckRead(department,"fixture-marketing-case",marketing,pa,challenge,mk,"scope",ticket.getPublic(),ticket.getPrivate())
                        :select.recheckCustomerRead(department,"fixture-marketing-case",marketing,pb,challenge,mk,"scope",ticket.getPublic(),ticket.getPrivate());
                writeCaseProof(bridge.resolve(prefix+"read-auth-"+i+".json"),json.writeValueAsString(proof));
            }
        }
        var a=json.readValue(waitCaseFile(bridge.resolve("listing-case-proof.json"),4).toFile(),HandoffFinalizeCaseEvidence.ListingProof.class);
        var b=json.readValue(waitCaseFile(bridge.resolve("customer-case-proof.json"),4).toFile(),HandoffFinalizeCaseEvidence.CustomerInquiryProof.class);
        assertTrue(pa.store().matches(HandoffFinalizeCaseEvidence.verifyListing(department,a,"fixture-listing-case",listing)));
        assertNotNull(HandoffFinalizeCaseEvidence.verifyCustomerInquiryProof(department,pb,b,"scope",ticket.getPublic(),
                "fixture-customer-case",customer,clock.instant()));
        var req=json.readTree(waitCaseFile(bridge.resolve("joint-live-request.json"),4).toFile());
        var ac=java.util.UUID.fromString(req.path("listingChallenge").asText());
        var bc=java.util.UUID.fromString(req.path("customerChallenge").asText());
        var am=json.treeToValue(req.path("listingMarketing"),HandoffFinalizeCaseEvidence.LiveCheck.class);
        var bm=json.treeToValue(req.path("customerMarketing"),HandoffFinalizeCaseEvidence.LiveCheck.class);
        clock.set(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        var al=select.recheckRead(department,"fixture-marketing-case",marketing,pa,ac,am,"scope",ticket.getPublic(),ticket.getPrivate());
        var bl=select.recheckCustomerRead(department,"fixture-marketing-case",marketing,pb,bc,bm,"scope",ticket.getPublic(),ticket.getPrivate());
        writeCaseProof(bridge.resolve("joint-live-auth.json"),json.writeValueAsString(java.util.Map.of("listing",al,"customer",bl)));
        var merged=json.readTree(waitCaseFile(bridge.resolve("joint-current-result.json"),4).toFile());
        assertEquals("PARTIAL_LISTING_THREE_AND_CUSTOMER_INQUIRY",merged.path("coverage").asText());
        assertTrue(merged.path("digest").asText().matches("[a-f0-9]{64}"));
        jdbc.update("UPDATE auth_handoff_finalize_scope_grant SET revoked_at=?",Timestamp.from(clock.instant()));
        assertThrows(AuthzException.class,()->select.recheckRead(department,"fixture-marketing-case",marketing,pa,ac,am,"scope",ticket.getPublic(),ticket.getPrivate()));
        assertThrows(AuthzException.class,()->select.recheckCustomerRead(department,"fixture-marketing-case",marketing,pb,bc,bm,"scope",ticket.getPublic(),ticket.getPrivate()));
        jdbc.update("UPDATE auth_handoff_finalize_scope_grant SET revoked_at=NULL");
        Files.writeString(bridge.resolve("auth-case-complete"),"范围通过，不办结");
        System.out.println("HANDOFF_REAL_AUTH_TWO_SIGNERS_EXACT_CASE_SCOPE_OK");
        System.out.println("HANDOFF_AUTH_REAL_DOUBLE_DOMAIN_PARTIAL_CURRENT_REVOKED_OK");
    }

    private static void writeCaseProof(Path path,String value) throws Exception {
        var tmp=path.resolveSibling(path.getFileName()+".tmp");
        Files.writeString(tmp,value);
        Files.move(tmp,path,java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    private static Path waitCaseFile(Path file,int seconds) throws Exception {
        long end=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(seconds);
        while (!Files.isRegularFile(file) && System.nanoTime()<end) Thread.sleep(25);
        if (!Files.isRegularFile(file)) throw new AssertionError("案卷签名握手逾期："+file.getFileName());
        return file;
    }

    private HrHandoffAuthorityRpc.Request hrReviewerRequest(java.security.KeyPair issuer,java.security.KeyPair marketing,
            Instant at,long user,HrHandoffCompletionEvidence.Target target) {
        return hrReviewerRequest(issuer,marketing,at,user,target,HrHandoffCompletionEvidence.Action.INDEPENDENT_REJECT);
    }

    private HrHandoffAuthorityRpc.Request hrReviewerRequest(java.security.KeyPair issuer,java.security.KeyPair marketing,
            Instant at,long user,HrHandoffCompletionEvidence.Target target,HrHandoffCompletionEvidence.Action action){
        var id=java.util.UUID.randomUUID(); long ts=at.getEpochSecond();
        var live=repository.snapshot(user,at).orElseThrow(); var claims=live.businessIdentities(); var nonce=nonce();
        String audience="marketing-content-service";
        String path="/marketing/handoff/cases/"+target.source().caseRef()+"/versions/"+target.version()+"/"+HrHandoffAuthorityRpc.verb(action);
        String credential=AuthzCanonicalHash.credentialDigest("synthetic-reviewer-session-for-auth-fixture");
        var binding=new RequestBinding("gateway",audience,"POST",path,path,List.of(),id.toString(),null,null,
                HrHandoffCompletionEvidence.digest(id+"\n"+target.manifestDigest()+"\n"),"3".repeat(64),nonce,ts,ts+25);
        var snap=AuthzSignature.sign(new AuthorizationSnapshot(Long.toString(user),live.permissionRevision(),live.catalogVersion(),
                live.businessAdmin(),live.permissions(),null,claims,AuthzContract.ALGORITHM,"fixture-auth",null),issuer.getPrivate());
        var hash=AuthzCanonicalHash.snapshotHash(snap);
        var ctx=AuthzSignature.sign(new AuthorizationContext(Long.toString(user),live.permissionRevision(),live.credentialEpoch(),hash,
                List.of(MarketingHandoffOperations.FINALIZE),audience,binding.requestId(),null,null,binding.policyDigest(),
                AuthzCanonicalHash.resolveRequestHashFromDigest(credential,binding),nonce,ts,ts+20,ts+25,claims,AuthzContract.ALGORITHM,"fixture-auth",null),issuer.getPrivate());
        var fresh=AuthzSignature.sign(new AuthzFreshness(Long.toString(user),live.permissionRevision(),live.credentialEpoch(),AuthorizationStatus.ACTIVE,
                hash,ts,ts+18,nonce,AuthzContract.ALGORITHM,"fixture-auth",null),issuer.getPrivate());
        return HrHandoffAuthorityRpc.Request.sign(action,target,binding,credential,new AuthzResponse(snap,ctx,fresh),id,id,
                "7".repeat(64),List.of(),at,"hr-marketing-test",marketing.getPrivate());
    }

    private AuthzRequestScope.Scope finalizeIngress(java.security.KeyPair key, Instant at, long actor, String audience, List<String> operations) {
        var live=repository.snapshot(actor,at).orElseThrow();
        var claims=live.businessIdentities();
        var now=at.getEpochSecond();
        var nonce=nonce();
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot(Long.toString(actor),live.permissionRevision(),5,true,
                live.permissions(),null,claims,AuthzContract.ALGORITHM,"fixture-auth",null),key.getPrivate());
        var snapshotHash=AuthzCanonicalHash.snapshotHash(snapshot);
        var context=AuthzSignature.sign(new AuthorizationContext(Long.toString(actor),live.permissionRevision(),live.credentialEpoch(),
                snapshotHash,operations,audience,"scope-fixture",null,null,"3".repeat(64),"4".repeat(64),
                nonce,now,now+30,now+30,claims,AuthzContract.ALGORITHM,"fixture-auth",null),key.getPrivate());
        var freshness=AuthzSignature.sign(new AuthzFreshness(Long.toString(actor),live.permissionRevision(),live.credentialEpoch(),
                AuthorizationStatus.ACTIVE,snapshotHash,now,now+20,nonce,AuthzContract.ALGORITHM,"fixture-auth",null),key.getPrivate());
        return AuthzRequestScope.verifyAndOpenForwarded(new AuthzResponse(snapshot,context,freshness),audience,
                java.util.Map.of("fixture-auth",key.getPublic()),at);
    }

    private void orgClockForSignedFixture(Instant dayStart) {
        clock.set(dayStart.minusSeconds(120));
        org.addPrimaryMember(admin, 101, 1);
        clock.set(dayStart.plusSeconds(1));
        org.movePrimaryMember(admin, 101, 1, 102);
    }

    private CallerProof serviceProof(AuthzResponse ingress, RequestBinding binding, AuthzRpcOperation op,
            java.security.KeyPair listing) {
        long now = clock.instant().getEpochSecond();
        return AuthzSignature.sign(new CallerProof(ListingRegistrationStoreReceipt.CALLER, "auth-service", op,
                java.util.UUID.randomUUID().toString(), ListingRegistrationDayStoreReceipt.callerHash(ingress, binding),
                nonce(), now, now + 15, AuthzContract.ALGORITHM, "listing", null), listing.getPrivate());
    }

    private static String nonce() {
        byte[] bytes = new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private WorkStoreDayAttribution.Result attribution(long user, Instant command) {
        return repository.withWriterLock(() -> new WorkStoreDayAttribution(repository).read(user, 100, command, clock.instant()));
    }

    private void unavailable(long actor) {
        assertEquals(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE,
                assertThrows(AuthzException.class, () -> attribution(actor, clock.instant())).code());
    }

    private Instant point(String event, String action) {
        return jdbc.queryForObject("""
                SELECT event_at FROM auth_work_store_membership_event WHERE auth_event_id=? AND action_code=?
                """, Timestamp.class, event, action).toInstant();
    }

    private List<Long> eventStoreIds(String event) {
        return jdbc.queryForList("""
                SELECT store_business_id FROM auth_work_store_membership_event WHERE auth_event_id=? ORDER BY store_business_id
                """, Long.class, event);
    }

    private int total() { return jdbc.queryForObject("SELECT COUNT(*) FROM auth_work_store_membership_event", Integer.class); }

    private static Instant at(String time) { return OffsetDateTime.parse(time).toInstant(); }

    private static final class ManualClock extends Clock {
        private Instant instant;
        ManualClock(Instant instant) { this.instant = instant; }
        void set(Instant value) { instant = value; }
        @Override public Instant instant() { return instant; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant, zone); }
    }
}
