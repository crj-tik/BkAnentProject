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
        assertTrue(AuthzOperationPolicy.isBaseline("listing.read"));
        assertDoesNotThrow(()->HrHandoffAuthorityConfiguration.requireHandledFamilies(covered,java.util.Set.of(read,cancel)::contains));
        assertThrows(AuthzException.class,()->HrHandoffAuthorityConfiguration.requireHandledFamilies(covered,java.util.Set.of(read,"listing.read.all")::contains));
        assertThrows(AuthzException.class,()->HrHandoffAuthorityConfiguration.requireHandledFamilies(covered,java.util.Set.of(cancel,"listing.read.all")::contains));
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
        jdbc.update("UPDATE auth_user_role SET active=0 WHERE user_id=2 AND role_id=10");
        var revoked=historyRequest(target,2,auth);
        assertThrows(AuthzException.class,()->rpc.verify(revoked,historyCaller(revoked,customer)));
        jdbc.update("UPDATE auth_user_role SET active=1 WHERE user_id=2 AND role_id=10");
        clock.set(actual.plusSeconds(1));org.movePrimaryMember(admin,102,2,103);
        var moved=historyRequest(target,2,auth);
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
        var bind=new RequestBinding("gateway","customer-service",t.anomaly()?"GET":"POST",t.path(),t.path(),List.of(),id,null,null,
                t.anomaly()?AuthzCanonicalHash.bodyHash(new byte[0]):body,body,nonce(),now,now+30);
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
        jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES (1,'BROKER',901)");
        clock.set(actual);
        var permissions = ListingCollaborationRegistrationDayStoreReceipt.REQUIRED_OPERATIONS;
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
    }

    private CallerProof collaborationRegistrationServiceProof(ListingCollaborationRegistrationDayStoreReceipt.Target target, AuthzResponse ingress,
            RequestBinding binding, AuthzRpcOperation op, java.security.KeyPair listing) {
        long now = clock.instant().getEpochSecond();
        return AuthzSignature.sign(new CallerProof(ListingRegistrationStoreReceipt.CALLER, "auth-service", op,
                java.util.UUID.randomUUID().toString(), ListingCollaborationRegistrationDayStoreReceipt.callerHash(target, ingress, binding),
                nonce(), now, now + 15, AuthzContract.ALGORITHM, "listing", null), listing.getPrivate());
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
