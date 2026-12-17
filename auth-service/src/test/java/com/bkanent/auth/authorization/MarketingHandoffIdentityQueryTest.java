package com.bkanent.auth.authorization;

import static org.junit.jupiter.api.Assertions.*;
import static com.bkanent.common.authz.MarketingHandoffOperations.*;

import com.bkanent.common.authz.*;
import com.bkanent.auth.config.AuthAuthorizationProperties;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ProtocolConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.spring.ServiceBean;
import org.apache.dubbo.rpc.model.ModuleModel;
import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

class MarketingHandoffIdentityQueryTest {
    private JdbcTemplate jdbc;
    private AuthorizationRepository repository;
    private MarketingHandoffIdentityQuery query;
    private KeyPair issuer;
    private Instant now;

    @BeforeEach
    void setup() throws Exception {
        var fx = new AuthorizationRepositoryTest();
        fx.setup();
        jdbc = fx.jdbc;
        repository = new AuthorizationRepository(jdbc, new DataSourceTransactionManager(jdbc.getDataSource()), true);
        issuer = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        now = Instant.now();
        query = new MarketingHandoffIdentityQuery(repository, Clock.fixed(now, ZoneOffset.UTC));
        jdbc.update("INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id) VALUES "
                + "(100,'CO','公司','COMPANY',NULL),(200,'OTHER','其他公司','COMPANY',NULL),"
                + "(101,'STORE','门店','STORE',100),(102,'MKT','营销','DEPARTMENT',100),"
                + "(201,'FAR','外部门店','STORE',200)");
        jdbc.update("INSERT INTO auth_org_membership(user_id,org_id,is_primary) VALUES(1,101,1),(2,101,1),(3,102,1)");
        jdbc.update("INSERT INTO auth_user_business_identity(user_id,identity_type,identity_id) VALUES(1,'BROKER',101),(2,'BROKER',102)");
        for (String code : List.of(ASSIGN, VERIFY_DUTY)) {
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'marketing',?,1,5)",
                    code, code.substring("marketing.".length()));
            jdbc.update("INSERT INTO auth_role_permission VALUES(20,?)", code);
        }
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(3,20,1)");
    }

    @Test
    void verifiedExactOperationsReturnOnlySameCompanyBrokerFacts() throws Exception {
        assertThrows(AuthzException.class, () -> query.forDuty(2));
        try (var ignored = signed(ASSIGN, 100, "marketing-content-service", issuer)) {
            var pair = query.forAssignment(1, 2);
            assertEquals(new MarketingHandoffIdentityQuery.Identity(1, 100, 101, true), pair.outgoing());
            assertEquals(new MarketingHandoffIdentityQuery.Identity(2, 100, 102, true), pair.receiver());
            assertThrows(AuthzException.class, () -> query.forAssignment(1, 3));
            assertThrows(AuthzException.class, () -> query.forDuty(2));
        }
        try (var ignored = signed(VERIFY_DUTY, 100, "marketing-content-service", issuer)) {
            assertEquals(102, query.forDuty(2).broker());
            assertThrows(AuthzException.class, () -> query.forDuty(3));
            assertThrows(AuthzException.class, () -> query.forAssignment(1, 2));
        }
        try (var ignored = signed(VERIFY_DUTY, 200, "marketing-content-service", issuer)) {
            assertThrows(AuthzException.class, () -> query.forDuty(2));
        }
        try (var ignored = signed(VERIFY_DUTY, 100, "listing-master-service", issuer)) {
            assertThrows(AuthzException.class, () -> query.forDuty(2));
        }
        var other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        assertThrows(AuthzException.class, () -> signed(VERIFY_DUTY, 100, "marketing-content-service", other));
    }

    @Test
    void assignmentAndDutyIdentityDoNotGrantReceiverAcceptance() throws Exception {
        // 同店、有效、已绑经纪号的人仍不从管理员的身份查询获得任何交接专项操作。
        try (var ignored = signed(ASSIGN, 100, "marketing-content-service", issuer)) {
            assertEquals(new MarketingHandoffIdentityQuery.Identity(2, 100, 102, true),
                    query.forAssignment(1, 2).receiver());
        }
        try (var ignored = signed(VERIFY_DUTY, 100, "marketing-content-service", issuer)) {
            assertEquals(102, query.forDuty(2).broker());
        }
        var recipient = repository.snapshot(2, now).orElseThrow();
        assertEquals("ACTIVE", recipient.status());
        assertEquals(102L, recipient.businessIdentities().get("BROKER"));
        assertEquals(List.of(), recipient.permissions().stream().filter(code -> code.startsWith("marketing.handoff.")).toList());
        assertEquals(Set.of(ASSIGN, VERIFY_DUTY), Set.copyOf(repository.snapshot(3, now).orElseThrow().permissions()
                .stream().filter(code -> code.startsWith("marketing.handoff.")).toList()));
    }

    @Test
    void readRechecksRevocationAndRejectsCrossCompanyOrMissingBroker() throws Exception {
        try (var ignored = signed(VERIFY_DUTY, 100, "marketing-content-service", issuer)) {
            assertEquals(2, query.forDuty(2).user());
            repository.mutateUsers(List.of(2L), "TEST_MOVED", false,
                    tx -> tx.update("UPDATE auth_org_membership SET org_id=201 WHERE user_id=2"));
            assertThrows(AuthzException.class, () -> query.forDuty(2));
            repository.mutateUsers(List.of(2L), "TEST_MOVED_BACK_NO_BROKER", false, tx -> {
                tx.update("UPDATE auth_org_membership SET org_id=101 WHERE user_id=2");
                tx.update("DELETE FROM auth_user_business_identity WHERE user_id=2");
            });
            assertThrows(AuthzException.class, () -> query.forDuty(2));
            repository.mutateUsers(List.of(3L), "TEST_REVOKED", false,
                    tx -> tx.update("UPDATE auth_user_role SET active=0 WHERE user_id=3"));
            // 原签名尚未到期，仍不得查询；旧管理员兼容标记也不恢复专项权限。
            assertThrows(AuthzException.class, () -> query.forDuty(1));
        }
        try (var ignored = signed(VERIFY_DUTY, 100, "marketing-content-service", issuer)) {
            assertThrows(AuthzException.class, () -> query.forDuty(1));
        }
    }

    @Test
    void disabledOutgoingCanBeIdentifiedButCannotBeTheReceiver() throws Exception {
        repository.mutateUsers(List.of(1L), "TEST_DISABLED", true,
                tx -> tx.update("UPDATE user_account SET account_status='DISABLED' WHERE id=1"));
        try (var ignored = signed(ASSIGN, 100, "marketing-content-service", issuer)) {
            assertFalse(query.forAssignment(1, 2).outgoing().accountActive());
            assertThrows(AuthzException.class, () -> query.forAssignment(2, 1));
        }
    }

    @Test
    void trueStoreMoveSignsOnlyTheExactNewCaseWithTheOriginalStoreReceiver() throws Exception {
        var sql=Files.readString(Path.of("../sql/migrations/20261215_auth_work_store_membership_event.sql"));
        jdbc.execute(sql.replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4",""));
        jdbc.update("UPDATE auth_org_unit SET store_business_id=501 WHERE id=101");
        jdbc.update("INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id) VALUES (103,'NEW','新店','STORE',100,503)");
        jdbc.update("DELETE FROM auth_org_membership WHERE user_id IN (1,2)");
        jdbc.update("INSERT INTO auth_role(id,role_code,role_name,active,assignable,deleted) VALUES(61,'CASE_MOVE_RECEIVER','隔离接手',1,1,0)");
        String inquiry="customer.inquiry.read.own";
        if (jdbc.queryForObject("SELECT COUNT(*) FROM auth_permission WHERE permission_code=?",Integer.class,inquiry)==0)
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'customer','inquiry.read.own',1,5)",inquiry);
        jdbc.update("INSERT INTO auth_role_permission VALUES(61,?)",inquiry);
        jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(2,61,1)");
        var config=new com.bkanent.auth.config.AuthTokenProperties();
        config.setSecret("isolated-handoff-effective-move-test-secret");
        var tokenService=new com.bkanent.auth.service.AuthTokenService(config,new com.bkanent.auth.service.InMemoryTokenRevocationStore());
        tokenService.initialize();
        var operator=new com.bkanent.auth.entity.UserAccountEntity(); operator.setId(3L);
        String token=tokenService.issueAccessToken(operator);
        var organizations=new OrganizationManagementService(tokenService,repository,Clock.systemUTC(),true);
        organizations.addPrimaryMember(token,101,1);
        organizations.addPrimaryMember(token,101,2);
        var entered=organizations.movePrimaryMember(token,101,1,103);
        UUID event=UUID.fromString(entered.eventId());
        var activation=Instant.now().minusSeconds(120);
        now=Instant.now();
        var marketplace=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var auth=admission(marketplace,Set.of(AuthzRpcOperation.CHECK_MARKETING_HANDOFF_IDENTITY),now);
        var command=new MarketingHandoffIdentityCommand(MarketingHandoffIdentityCommand.Action.ASSIGN,1,2,0,
                MarketingHandoffEffectiveMove.assignmentCode(event,1),now,now.plusSeconds(300));
        var origin=ingress(command);
        var proof=service(command,origin,marketplace,"marketing-content-service",10);
        var verified=auth.checkAndIssueForEffectiveMove(command,origin.binding(),origin.digest(),origin.auth(),proof,"case-receipt",issuer.getPrivate(),activation);
        assertEquals(event,verified.move().fact().event());
        assertEquals(101,verified.move().fact().originalStore());
        assertEquals(501,verified.move().fact().originalBusinessStore());
        assertEquals(103,verified.move().fact().destinationStore());
        assertEquals(2,verified.identity().receiver().user());
        var trust=Map.of("case-receipt",issuer.getPublic());
        verified.identity().verify(command,origin.auth(),proof,trust,now);
        verified.move().verify(command,verified.identity(),trust);
        var fake=new MarketingHandoffIdentityCommand(command.action(),1,2,0,
                MarketingHandoffEffectiveMove.assignmentCode(UUID.randomUUID(),1),now,now.plusSeconds(300));
        var fakeOrigin=ingress(fake);
        var badProof=service(fake,fakeOrigin,marketplace,"marketing-content-service",10);
        assertThrows(AuthzException.class,()->auth.checkAndIssueForEffectiveMove(fake,fakeOrigin.binding(),fakeOrigin.digest(),
                fakeOrigin.auth(),badProof,"case-receipt",issuer.getPrivate(),activation));
        assertEquals(AuthzErrorCode.REPLAY_DETECTED,assertThrows(AuthzException.class,()->auth.checkAndIssueForEffectiveMove(fake,
                fakeOrigin.binding(),fakeOrigin.digest(),fakeOrigin.auth(),badProof,"case-receipt",issuer.getPrivate(),activation)).code());
        assertThrows(AuthzException.class,()->verified.move().verify(fake,verified.identity(),trust));
        var early=ingress(command);
        assertThrows(AuthzException.class,()->auth.checkAndIssueForEffectiveMove(command,early.binding(),early.digest(),early.auth(),
                service(command,early,marketplace,"marketing-content-service",10),"case-receipt",issuer.getPrivate(),now.plusSeconds(1)));
        organizations.movePrimaryMember(token,101,2,103);
        now=Instant.now();
        var invalid=ingress(command);
        var liveAuth=admission(marketplace,Set.of(AuthzRpcOperation.CHECK_MARKETING_HANDOFF_IDENTITY),now);
        assertThrows(AuthzException.class,()->liveAuth.checkAndIssueForEffectiveMove(command,invalid.binding(),invalid.digest(),invalid.auth(),
                service(command,invalid,marketplace,"marketing-content-service",10),"case-receipt",issuer.getPrivate(),activation));
    }

    @Test
    void marketingCallerAndOriginalCommandMustBothMatchAndNonceCannotReplay() throws Exception {
        var marketing = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var admission = admission(marketing, Set.of(AuthzRpcOperation.CHECK_MARKETING_HANDOFF_IDENTITY), now);
        var command = new MarketingHandoffIdentityCommand(MarketingHandoffIdentityCommand.Action.ASSIGN,
                1, 2, 0, "fixture-reference", now, now.plusSeconds(300));
        var original = ingress(command);
        var foreign = service(command, original, other, "marketing-content-service", 20);
        assertThrows(AuthzException.class, () -> admission.check(command, original.binding(), original.digest(), original.auth(), foreign));
        var wrongService = service(command, original, marketing, "listing-master-service", 20);
        assertThrows(AuthzException.class, () -> admission.check(command, original.binding(), original.digest(), original.auth(), wrongService));
        var allowed = service(command, original, marketing, "marketing-content-service", 20);
        var noAcl = admission(marketing, Set.of(), now);
        assertThrows(AuthzException.class, () -> noAcl.check(command, original.binding(), original.digest(), original.auth(), allowed));

        var changed = new MarketingHandoffIdentityCommand(command.action(), 1, 3, command.expectedVersion(),
                command.evidenceCode(), command.validFrom(), command.expiresAt());
        var changedProof = service(changed, original, marketing, "marketing-content-service", 20);
        // 即使由正确营销服务为改过的人重新签名，仍不能改变 Auth 已签的原命令。
        assertThrows(AuthzException.class, () -> admission.check(changed, original.binding(), original.digest(), original.auth(), changedProof));
        var wrongAction = new MarketingHandoffIdentityCommand(MarketingHandoffIdentityCommand.Action.VERIFY_DUTY,
                0, 2, 0, "fixture-reference", now, now.plusSeconds(300));
        var wrongProof = service(wrongAction, original, marketing, "marketing-content-service", 20);
        assertThrows(AuthzException.class, () -> admission.check(wrongAction, original.binding(), original.digest(), original.auth(), wrongProof));
        assertThrows(AuthzException.class, () -> admission.check(command, original.binding(), "0".repeat(64), original.auth(), allowed));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_nonce", Integer.class));

        var result = admission.check(command, original.binding(), original.digest(), original.auth(), allowed);
        assertEquals(101, result.outgoing().broker());
        assertEquals(102, result.receiver().broker());
        assertEquals(AuthzErrorCode.REPLAY_DETECTED, assertThrows(AuthzException.class,
                () -> admission.check(command, original.binding(), original.digest(), original.auth(), allowed)).code());
    }

    @Test
    void proofCannotExtendOriginalDeadlineAndExpiredProofConsumesNothing() throws Exception {
        var marketing = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var command = new MarketingHandoffIdentityCommand(MarketingHandoffIdentityCommand.Action.VERIFY_DUTY,
                0, 2, 0, "fixture-reference", now, now.plusSeconds(300));
        var original = ingress(command);
        var acl = Set.of(AuthzRpcOperation.CHECK_MARKETING_HANDOFF_IDENTITY);
        var longProof = service(command, original, marketing, "marketing-content-service", 31);
        var admission = admission(marketing, acl, now);
        assertThrows(AuthzException.class, () -> admission.check(command, original.binding(), original.digest(), original.auth(), longProof));
        var shortProof = service(command, original, marketing, "marketing-content-service", 10);
        var late = admission(marketing, acl, now.plusSeconds(10));
        assertThrows(AuthzException.class, () -> late.check(command, original.binding(), original.digest(), original.auth(), shortProof));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_nonce", Integer.class));
        var result = admission.check(command, original.binding(), original.digest(), original.auth(), shortProof);
        assertNull(result.outgoing());
        assertEquals(102, result.receiver().broker());
    }

    @Test
    void rehearsalProviderNeedsBothSwitchesAndNeverRegistersWithOnlyNormalAuth() {
        var runner = new ApplicationContextRunner().withUserConfiguration(MarketingHandoffIdentityRpcConfiguration.class);
        runner.withPropertyValues("auth.authorization.enabled=true",
                "auth.authorization.handoff-identity-rehearsal=true")
                .run(context -> assertFalse(context.containsBean("marketingHandoffIdentityRpc")));
        runner.withPropertyValues("spring.profiles.active=handoff-rehearsal", "auth.authorization.enabled=true")
                .run(context -> assertFalse(context.containsBean("marketingHandoffIdentityRpc")));
        runner.withPropertyValues("spring.profiles.active=handoff-rehearsal",
                "auth.authorization.handoff-identity-rehearsal=true")
                .run(context -> assertFalse(context.containsBean("marketingHandoffIdentityRpc")));
    }

    @Test
    void enablingRehearsalWithoutAnExplicitMarketingSpecialtyRefusesToStart() throws Exception {
        var marketing = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var caller = marketingCaller(marketing);
        caller.setOperations(Set.of(AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION.name()));
        var properties = new AuthAuthorizationProperties();
        properties.setTrustedCallers(Map.of("test-marketing-service", caller));
        providerRunner(properties).run(context -> {
            assertNotNull(context.getStartupFailure());
            assertTrue(context.getStartupFailure().getCause().getCause().getMessage().contains("缺少营销服务专项许可"));
        });
    }

    @Test
    void localDubboChecksRealDirectoryWithoutNetworkExportAndDeniesWrongServiceOrSpecialty(@TempDir Path keys)
            throws Exception {
        var marketing = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var caller = marketingCaller(marketing);
        var properties = new AuthAuthorizationProperties();
        Path keyFile = keys.resolve("ephemeral-auth.key");
        Files.writeString(keyFile, "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getEncoder().encodeToString(issuer.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n");
        properties.setPrivateKeyFile(keyFile.toString());
        properties.setResponseKeyId("test-handoff-signer");
        properties.setResponsePublicKey(ServiceIdentityCrypto.encodePublicKey(issuer.getPublic()));
        properties.setTrustedCallers(Map.of("test-marketing-service", caller));
        providerRunner(properties).withUserConfiguration(IsolatedDubbo.class)
                .withBean(ApplicationConfig.class, () -> {
                    var app = new ApplicationConfig("auth-handoff-fixture-" + UUID.randomUUID());
                    app.setQosEnable(false);
                    return app;
                })
                .withBean(RegistryConfig.class, () -> new RegistryConfig("N/A"))
                .withBean(ProtocolConfig.class, () -> {
                    var protocol = new ProtocolConfig("dubbo", -1);
                    protocol.setHost("127.0.0.1");
                    return protocol;
                })
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    var bean = context.getBean("marketingHandoffIdentityRpc", ServiceBean.class);
                    assertTrue(bean.isExported());
                    assertEquals("local", bean.getScope());
                    assertFalse(bean.isRegister());
                    var reference = new ReferenceConfig<MarketingHandoffIdentityRpc>((ModuleModel) bean.getScopeModel());
                    reference.setInterface(MarketingHandoffIdentityRpc.class);
                    reference.setGroup(MarketingHandoffIdentityRpcConfiguration.GROUP);
                    reference.setVersion(MarketingHandoffIdentityRpcConfiguration.VERSION);
                    reference.setInjvm(true);
                    try {
                        var rpc = reference.get();
                        now = Instant.now();
                        var duty = new MarketingHandoffIdentityCommand(MarketingHandoffIdentityCommand.Action.VERIFY_DUTY,
                                0, 2, 0, "fixture-reference", now, now.plusSeconds(60));
                        var original = ingress(duty);
                        var foreign = service(duty, original, marketing, "listing-master-service", 20);
                        assertThrows(AuthzException.class, () -> call(rpc, duty, original, foreign));
                        var assignment = new MarketingHandoffIdentityCommand(MarketingHandoffIdentityCommand.Action.ASSIGN,
                                1, 2, 0, "fixture-reference", now, now.plusSeconds(60));
                        var assignOriginal = ingress(assignment);
                        var assignProof = service(assignment, assignOriginal, marketing, "marketing-content-service", 20);
                        assertThrows(AuthzException.class, () -> call(rpc, assignment, assignOriginal, assignProof));
                        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_authorization_nonce", Integer.class));
                        var proof = service(duty, original, marketing, "marketing-content-service", 20);
                        var receipt = call(rpc, duty, original, proof);
                        receipt.verify(duty, original.auth(), proof, Map.of("test-handoff-signer", issuer.getPublic()), Instant.now());
                        assertEquals(102, receipt.receiver().broker());
                        assertNull(receipt.outgoing());
                        assertEquals(AuthzErrorCode.REPLAY_DETECTED,
                                assertThrows(AuthzException.class, () -> call(rpc, duty, original, proof)).code());
                        repository.mutateUsers(List.of(3L), "TEST_REVOKED", false,
                                tx -> tx.update("UPDATE auth_user_role SET active=0 WHERE user_id=3"));
                        var afterRevocation = service(duty, original, marketing, "marketing-content-service", 20);
                        assertThrows(AuthzException.class, () -> call(rpc, duty, original, afterRevocation));
                    } finally {
                        reference.destroy();
                    }
                });
    }

    private ApplicationContextRunner providerRunner(AuthAuthorizationProperties properties) {
        return new ApplicationContextRunner().withUserConfiguration(MarketingHandoffIdentityRpcConfiguration.class)
                .withPropertyValues("spring.profiles.active=handoff-rehearsal", "auth.authorization.enabled=true",
                        "auth.authorization.handoff-identity-rehearsal=true")
                .withBean(AuthorizationRepository.class, () -> repository)
                .withBean(AuthAuthorizationProperties.class, () -> properties);
    }

    private static AuthAuthorizationProperties.TrustedCaller marketingCaller(KeyPair marketing) {
        var caller = new AuthAuthorizationProperties.TrustedCaller();
        caller.setService("marketing-content-service");
        caller.setAudiences(Set.of("marketing-content-service"));
        caller.setPublicKey(ServiceIdentityCrypto.encodePublicKey(marketing.getPublic()));
        caller.setOperations(Set.of(AuthzRpcOperation.CHECK_MARKETING_HANDOFF_IDENTITY.name()));
        caller.setPermissionCodes(Set.of(VERIFY_DUTY));
        return caller;
    }

    private static MarketingHandoffIdentityReceipt call(MarketingHandoffIdentityRpc rpc,
            MarketingHandoffIdentityCommand command, Original original, CallerProof proof) {
        return rpc.check(command, original.binding(), original.digest(), original.auth(), proof);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableDubbo(scanBasePackages = "com.bkanent.auth.rehearsal.fixture")
    static class IsolatedDubbo { }

    private MarketingHandoffIdentityAdmission admission(KeyPair marketing, Set<AuthzRpcOperation> acl, Instant time) {
        return new MarketingHandoffIdentityAdmission(repository, Map.of("test-handoff-signer", issuer.getPublic()),
                Map.of("test-marketing-service", marketing.getPublic()), acl, Clock.fixed(time, ZoneOffset.UTC));
    }

    private CallerProof service(MarketingHandoffIdentityCommand command, Original original, KeyPair marketing,
                                String caller, long duration) {
        long sec = now.getEpochSecond();
        return AuthzSignature.sign(new CallerProof(caller, "auth-service", AuthzRpcOperation.CHECK_MARKETING_HANDOFF_IDENTITY,
                UUID.randomUUID().toString(), command.callerRequestHash(original.auth()), nonce(),
                sec, sec + duration, AuthzContract.ALGORITHM, "test-marketing-service", null), marketing.getPrivate());
    }

    private Original ingress(MarketingHandoffIdentityCommand command) {
        var current = repository.snapshot(3, now).orElseThrow();
        long sec = now.getEpochSecond();
        var audience = "marketing-content-service";
        var operation = command.action().operation();
        String path = command.action().registrationPath();
        var company = Map.of("COMPANY", 100L);
        var policy = "f".repeat(64);
        String kid = "test-handoff-signer";
        var digest = AuthzCanonicalHash.credentialDigest("synthetic-handoff-ingress-token");
        var binding = new RequestBinding("gateway", audience, "POST", path, path, List.of(), UUID.randomUUID().toString(),
                null, null, AuthzCanonicalHash.bodyHash(command.ingressBody()), policy, nonce(), sec, sec + 60);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("3", current.permissionRevision(), 5, true,
                List.of(operation), null, company, AuthzContract.ALGORITHM, kid, null), issuer.getPrivate());
        String hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext("3", current.permissionRevision(), current.credentialEpoch(),
                hash, List.of(operation), audience, binding.requestId(), null, null, policy,
                AuthzCanonicalHash.resolveRequestHashFromDigest(digest, binding), binding.nonce(), sec, sec + 60, sec + 300,
                company, AuthzContract.ALGORITHM, kid, null), issuer.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness("3", current.permissionRevision(), current.credentialEpoch(),
                AuthorizationStatus.ACTIVE, hash, sec, sec + 30, binding.nonce(), AuthzContract.ALGORITHM, kid, null), issuer.getPrivate());
        return new Original(binding, digest, new AuthzResponse(snapshot, context, freshness));
    }

    private static String nonce() {
        byte[] bytes = new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    record Original(RequestBinding binding, String digest, AuthzResponse auth) { }

    AuthorizationRepository rehearsalRepository() { return repository; }

    KeyPair rehearsalIssuer() { return issuer; }

    Original rehearsalIngress(MarketingHandoffIdentityCommand command) {
        now = Instant.now();
        return ingress(command);
    }

    void prepareTradeReceiptFixture() {
        // 只在隔离目录夹具分配有名称的角色。接手人尚未赋操作，不能从同公司或在岗获得签收。
        jdbc.update("UPDATE auth_org_membership SET org_id=102 WHERE user_id=2");
        for (String code : List.of(AUTHORIZE_WORK_RECEIPT, ACCEPT_WORK_RECEIPT)) {
            jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'marketing',?,1,5)",
                    code, code.substring("marketing.".length()));
        }
        jdbc.update("INSERT INTO auth_role_permission VALUES(20,?)", AUTHORIZE_WORK_RECEIPT);
        jdbc.update("INSERT INTO auth_role(id,role_code,role_name,active,assignable,deleted) VALUES(61,'FIXTURE_HANDOFF','隔离签收',1,1,0)");
        jdbc.update("INSERT INTO auth_role_permission VALUES(61,?)", ACCEPT_WORK_RECEIPT);
    }

    void grantTradeReceiptFixture() {
        repository.mutateUsers(List.of(2L), "TEST_EXPLICIT_TRADE_RECEIPT", false,
                tx -> tx.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(2,61,1)"));
    }

    Original rehearsalTradeProof(long user, String operation, byte[] body, String path) {
        if (user < 1 || user > 3 || body.length > 640
                || !(("/internal/marketing/handoff/work-receipt".equals(path)
                          && List.of(AUTHORIZE_WORK_RECEIPT, ACCEPT_WORK_RECEIPT).contains(operation))
                      || ("/internal-synthetic/handoff-cut".equals(path) && ASSIGN.equals(operation)))) {
            throw new AuthzException(AuthzErrorCode.INVALID_ARGUMENT);
        }
        var now = Instant.now();
        var current = repository.snapshot(user, now).orElseThrow();
        var identities = current.businessIdentities();
        var permissions = current.permissions().contains(operation) ? List.of(operation) : List.<String>of();
        String actor = Long.toString(user);
        String audience = "marketing-content-service";
        String key = "test-handoff-signer";
        String credential = AuthzCanonicalHash.credentialDigest("isolated-trade-handoff-session-" + user);
        String bodyHash = AuthzCanonicalHash.bodyHash(body);
        long sec = now.getEpochSecond();
        var binding = new RequestBinding("gateway", audience, "POST", path, path, List.of(), UUID.randomUUID().toString(),
                null, null, bodyHash, bodyHash, nonce(), sec, sec + 30);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actor, current.permissionRevision(), 5,
                true, permissions, null, identities, AuthzContract.ALGORITHM, key, null), issuer.getPrivate());
        var hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var ctx = AuthzSignature.sign(new AuthorizationContext(actor, current.permissionRevision(), current.credentialEpoch(),
                hash, permissions, audience, binding.requestId(), null, null, bodyHash,
                AuthzCanonicalHash.resolveRequestHashFromDigest(credential, binding), binding.nonce(),
                sec, sec + 30, sec + 30, identities, AuthzContract.ALGORITHM, key, null), issuer.getPrivate());
        var fresh = AuthzSignature.sign(new AuthzFreshness(actor, current.permissionRevision(), current.credentialEpoch(),
                AuthorizationStatus.ACTIVE, hash, sec, sec + 25, binding.nonce(), AuthzContract.ALGORITHM, key, null), issuer.getPrivate());
        return new Original(binding, credential, new AuthzResponse(snapshot, ctx, fresh));
    }

    private AuthzRequestScope.Scope signed(String operation, long company, String audience, KeyPair keys) {
        String token = "synthetic-auth-handoff-token";
        String path = "/marketing/test-only-handoff";
        String kid = "test-handoff-signer";
        byte[] body = new byte[0];
        Instant signedAt = Instant.now();
        long sec = signedAt.getEpochSecond();
        var current = repository.snapshot(3, now).orElseThrow();
        var permissions = List.of(operation);
        var identities = Map.of("COMPANY", company);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        String digest = AuthzCanonicalHash.bodyHash(body);
        var binding = new RequestBinding("gateway", audience, "POST", path, path, AuthzWireCodec.parseQuery(null),
                UUID.randomUUID().toString(), null, null, digest, digest, nonce, sec, sec + 60);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot("3", current.permissionRevision(), 5, true, permissions,
                null, identities, AuthzContract.ALGORITHM, kid, null), keys.getPrivate());
        String hash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext("3", current.permissionRevision(), current.credentialEpoch(),
                hash, permissions, audience, binding.requestId(), null, null, digest,
                AuthzCanonicalHash.resolveRequestHash(token, binding), nonce, sec, sec + 60, sec + 300,
                identities, AuthzContract.ALGORITHM, kid, null), keys.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness("3", current.permissionRevision(), current.credentialEpoch(),
                AuthorizationStatus.ACTIVE, hash, sec, sec + 30, nonce, AuthzContract.ALGORITHM, kid, null), keys.getPrivate());
        return AuthzRequestScope.verifyAndOpen(new AuthzResponse(snapshot, context, freshness), binding, token,
                audience, "POST", path, null, body, Map.of(kid, issuer.getPublic()), signedAt);
    }
    @Test
    void exactSavedStoreWitnessDoesNotSurviveAsPermissionAcrossTheActualMove() throws Exception {
        assertEquals(List.of("record"),java.util.Arrays.stream(HandoffStoreSaveWitnessRpc.class.getDeclaredMethods())
                .map(java.lang.reflect.Method::getName).sorted().toList());
        for (var relative : List.of("../sql/migrations/20261215_auth_work_store_membership_event.sql",
                "../scripts/verification/fixtures/auth-handoff-store-save-witness.sql")) {
            var ddl=Files.readString(Path.of(relative));
            jdbc.execute(ddl.replace(" CHARACTER SET ascii COLLATE ascii_bin","").replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin","")
                    .replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4",""));
        }
        jdbc.update("UPDATE auth_org_unit SET store_business_id=501 WHERE id=101");
        jdbc.update("INSERT INTO auth_org_unit(id,org_code,org_name,org_type,parent_id,store_business_id) VALUES (103,'MOVE_TARGET','新店','STORE',100,503)");
        jdbc.update("DELETE FROM auth_org_membership WHERE user_id=1");
        for (var permission:List.of(HandoffStoreSaveWitnessRpc.WRITE,HandoffStoreSaveWitnessRpc.READ_LISTING)) {
            if (jdbc.queryForObject("SELECT COUNT(*) FROM auth_permission WHERE permission_code=?",Integer.class,permission)==0)
                jdbc.update("INSERT INTO auth_permission(permission_code,domain,operation,active,version) VALUES (?,'marketing',?,1,1)",
                        permission,permission.substring(permission.indexOf('.')+1));
            if (jdbc.queryForObject("SELECT COUNT(*) FROM auth_role_permission WHERE role_id=20 AND permission_code=?",Integer.class,permission)==0)
                jdbc.update("INSERT INTO auth_role_permission VALUES(20,?)",permission);
        }
        if (jdbc.queryForObject("SELECT COUNT(*) FROM auth_user_role WHERE user_id=1 AND role_id=20",Integer.class)==0)
            jdbc.update("INSERT INTO auth_user_role(user_id,role_id,active) VALUES(1,20,1)");
        var config=new com.bkanent.auth.config.AuthTokenProperties();
        config.setSecret("isolated-auth-store-save-witness-livedb-test");
        var tokens=new com.bkanent.auth.service.AuthTokenService(config,new com.bkanent.auth.service.InMemoryTokenRevocationStore());
        tokens.initialize();
        var operator=new com.bkanent.auth.entity.UserAccountEntity(); operator.setId(3L);
        var organizations=new OrganizationManagementService(tokens,repository,Clock.systemUTC(),true);
        var token=tokens.issueAccessToken(operator);
        organizations.addPrimaryMember(token,101,1);
        var agent=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var recorder=new HandoffStoreSaveWitnessConfiguration.Recorder(repository,Clock.systemUTC(),agent.getPublic(),
                "store-witness-test",issuer.getPublic(),issuer.getPrivate());
        var original=storeSaveContext(1);
        var a=storeSave("first",1);
        var proof=HandoffStoreSaveWitnessRpc.Proof.issue(a,original,Instant.now(),agent.getPrivate());
        assertTrue(recorder.record(proof));
        assertTrue(recorder.record(proof));
        assertFalse(recorder.record(new HandoffStoreSaveWitnessRpc.Request(storeSave("changed",2),original,
                proof.issued(),proof.expires(),proof.signature())));
        assertFalse(recorder.record(new HandoffStoreSaveWitnessRpc.Request(a,storeSaveContext(2),
                proof.issued(),proof.expires(),proof.signature())));
        var previous=jdbc.queryForList("SELECT membership_id FROM auth_handoff_store_save_witness",Long.class);
        assertEquals(1,previous.size());
        var late=HandoffStoreSaveWitnessRpc.Proof.issue(storeSave("accepted-before-callback",2),original,Instant.now(),agent.getPrivate());
        var change=organizations.movePrimaryMember(token,101,1,103);
        assertTrue(Instant.now().getEpochSecond()<late.expires());
        assertFalse(recorder.record(late));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM auth_handoff_store_save_witness",Integer.class));
        assertEquals(previous,jdbc.queryForList("SELECT membership_id FROM auth_work_store_membership_event WHERE auth_event_id=? AND event_slot='CLOSE'",Long.class,change.eventId()));
        var v2=storeSave("new-store",2);
        assertTrue(recorder.record(HandoffStoreSaveWitnessRpc.Proof.issue(v2,storeSaveContext(1),Instant.now(),agent.getPrivate())));
        assertEquals(2,jdbc.queryForObject("SELECT COUNT(DISTINCT store_org_id) FROM auth_handoff_store_save_witness",Integer.class));
        assertNotEquals(a.draftHash(),v2.draftHash());
    }

    private HandoffStoreSaveWitnessRpc.Save storeSave(String request,long rev) {
        return new HandoffStoreSaveWitnessRpc.Save("save-run",request,"root-"+request,"resume-"+request,"receipt-"+request,
                "mwd-11a1fb66-0c45-4815-b1d7-5677909dba59",rev,"a".repeat(64));
    }

    private AuthzResponse storeSaveContext(long actor) {
        var live=repository.snapshot(actor,Instant.now()).orElseThrow();
        String user=Long.toString(actor), kid="store-witness-test", empty="1".repeat(64);
        String nonce=Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        long instant=Instant.now().getEpochSecond();
        var snapshot=AuthzSignature.sign(new AuthorizationSnapshot(user,live.permissionRevision(),live.catalogVersion(),
                live.businessAdmin(),live.permissions(),null,live.businessIdentities(),AuthzContract.ALGORITHM,kid,null),issuer.getPrivate());
        String hash=AuthzCanonicalHash.snapshotHash(snapshot);
        var allowed=actor==1?List.of(HandoffStoreSaveWitnessRpc.WRITE,HandoffStoreSaveWitnessRpc.READ_LISTING):List.<String>of();
        var context=AuthzSignature.sign(new AuthorizationContext(user,live.permissionRevision(),live.credentialEpoch(),hash,allowed,
                "agent-service","test-store-save","save-run","save-session",empty,empty,nonce,instant,instant+30,instant+60,
                live.businessIdentities(),AuthzContract.ALGORITHM,kid,null),issuer.getPrivate());
        var freshness=AuthzSignature.sign(new AuthzFreshness(user,live.permissionRevision(),live.credentialEpoch(),AuthorizationStatus.ACTIVE,
                hash,instant,instant+25,nonce,AuthzContract.ALGORITHM,kid,null),issuer.getPrivate());
        return new AuthzResponse(snapshot,context,freshness);
    }
}
