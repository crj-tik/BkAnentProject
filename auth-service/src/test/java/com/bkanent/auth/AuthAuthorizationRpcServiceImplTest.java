package com.bkanent.auth;

import com.bkanent.auth.authorization.AuthorizationRepository;
import com.bkanent.auth.authorization.EffectivePermissionService;
import com.bkanent.auth.config.AuthAuthorizationProperties;
import com.bkanent.auth.rpc.AuthAuthorizationRpcServiceImpl;
import com.bkanent.auth.service.AuthTokenService;
import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AuthAuthorizationRpcServiceImplTest {
    private static final String TOKEN = "synthetic-access";
    private static final String HASH = "a".repeat(64);
    private static final List<String> PERMISSIONS = List.of(
            "agent.workflow.invoke.platform-operations.analytics", "interview.read");
    private static final List<String> BASELINE_OPERATIONS = AuthzOperationPolicy.contextOperations(List.of());

    @Test
    void entryAuthenticatesOnceAndReturnsRequestBoundSignedAuthority() throws Exception {
        Fixture f = new Fixture();
        var response = f.service.resolveRequestAuthorization(TOKEN, f.request, f.entryProof());
        AuthzSignature.verifyResponse(response, "agent-service", f.request.requestId(),
                AuthzCanonicalHash.resolveRequestHash(TOKEN, f.request), f.request.nonce(), f.authorityKeys(), f.clock.instant());
        assertThat(response.snapshot().permissions()).containsExactly("agent.workflow.invoke.platform-operations.analytics");
        assertThat(response.context().allowedOperations()).containsAll(BASELINE_OPERATIONS)
                .contains("agent.workflow.invoke.platform-operations.analytics");
        assertThat(response.context().runHardDeadlineEpochSecond()).isLessThanOrEqualTo(f.now + 300);
        verify(f.tokens, times(1)).parse(TOKEN);
        verify(f.repository, times(1)).snapshot(eq(7L), any(Instant.class));
    }

    @Test
    void activeEmptyRoleSnapshotReceivesExistingBaselineOperationsNotNewRoleGrants() throws Exception {
        Fixture f=new Fixture();
        when(f.repository.snapshot(eq(7L),any())).thenReturn(Optional.of(new EffectivePermissionService.Snapshot(
                7,1,1,"ACTIVE",false,1,List.of(),Instant.ofEpochSecond(f.now+25),Map.of())));
        var response=f.entry();
        AuthzSignature.verifyResponse(response,"agent-service",f.request.requestId(),
                AuthzCanonicalHash.resolveRequestHash(TOKEN,f.request),f.request.nonce(),f.authorityKeys(),f.clock.instant());
        assertThat(response.snapshot().permissions()).isEmpty();
        assertThat(response.context().businessIdentities()).isEmpty();
        assertThat(response.context().allowedOperations()).containsExactlyElementsOf(AuthzOperationPolicy.contextOperations(List.of()));
        assertThat(response.context().allowedOperations()).contains("customer.follow.read.own","customer.follow.write.own","customer.match.own")
                .doesNotContain("customer.follow.read.all","customer.follow.write.all","customer.match.all","customer.inquiry.write.own");
        System.out.println("CUSTOMER33_ACTUAL_AUTH_ACTIVE_EMPTY_ROLE_BASELINE_CONTEXT_NO_RESTRICTED_GRANTS_OK");
    }

    @Test
    void departmentIsSignedForActualActorAndCannotFollowAnOldRunAcrossTransfers() throws Exception {
        Fixture f = new Fixture();
        var identities = Map.of("STORE", 23L, "DEPARTMENT", 301L);
        when(f.repository.snapshot(eq(7L), any())).thenReturn(Optional.of(new EffectivePermissionService.Snapshot(
                7, 1, 1, "ACTIVE", false, 1, PERMISSIONS, Instant.ofEpochSecond(f.now + 25), identities)));
        var entry = f.entry();
        AuthzSignature.verifyResponse(entry, "agent-service", f.request.requestId(),
                AuthzCanonicalHash.resolveRequestHash(TOKEN, f.request), f.request.nonce(), f.authorityKeys(), f.clock.instant());
        assertThat(entry.context().actorId()).isEqualTo("7");
        assertThat(entry.context().departmentId()).isEqualTo(301L);
        assertThat(entry.snapshot().businessIdentities()).isEqualTo(identities);
        assertThat(entry.context().expiresAtEpochSecond()).isEqualTo(f.now + 25);
        assertThat(entry.context().allowedOperations()).doesNotContain("marketing.campaign.publish.manage");

        var child = f.delegate(entry.context(), List.of("interview.read"), 20);
        assertThat(child.context().departmentId()).isEqualTo(301L);
        assertThat(child.context().expiresAtEpochSecond()).isEqualTo(f.now + 25);
        f.clock.advance(10);
        when(f.repository.snapshot(eq(7L), any())).thenReturn(Optional.of(new EffectivePermissionService.Snapshot(
                7, 2, 1, "ACTIVE", false, 1, PERMISSIONS, null, Map.of("STORE", 23L, "DEPARTMENT", 302L))));
        when(f.repository.currentVersion(7)).thenReturn(Optional.of(new AuthorizationRepository.UserVersion(7, 2, 1, "ACTIVE")));
        assertThatThrownBy(() -> f.refresh(entry.context(), 21)).isInstanceOf(AuthzException.class).hasMessage("CONTEXT_CONFLICT");
        assertThatThrownBy(() -> f.delegate(entry.context(), List.of("interview.read"), 22))
                .isInstanceOf(AuthzException.class).hasMessage("CONTEXT_CONFLICT");
        f.clock.advance(15);
        assertThatThrownBy(() -> AuthzSignature.verifyContext(child.context(), "interview-service", f.authorityKeys(), f.clock.instant()))
                .isInstanceOf(AuthzException.class).hasMessage("EXPIRED");
    }

    @Test
    void formalRolePolicyResolutionIsExplicitAndOnlyCurrentPureModeCanAttest() throws Exception {
        for(boolean currentPureMode:java.util.List.of(false,true)){
            var f=new Fixture();
            var ids=Map.of("COMPANY",100L,"ORG_STORE",101L,"BROKER",23L);
            when(f.repository.snapshot(eq(7L),any())).thenReturn(Optional.of(new EffectivePermissionService.Snapshot(
                    7,1,1,"ACTIVE",true,1,PERMISSIONS,null,ids,currentPureMode)));
            var optIn=f.service.resolveRequestAuthorizationWithHrPolicy(TOKEN,f.request,f.entryProof());
            assertThat(optIn.hrRolePolicy()!=null).isEqualTo(currentPureMode);
            assertThat(optIn.context().allowedOperations()).containsExactlyElementsOf(AuthzOperationPolicy.contextOperations(PERMISSIONS));
            assertThat(optIn.snapshot().businessIdentities()).isEqualTo(ids);
            AuthzSignature.verifyResponse(optIn,"agent-service",f.request.requestId(),
                    AuthzCanonicalHash.resolveRequestHash(TOKEN,f.request),f.request.nonce(),f.authorityKeys(),f.clock.instant());
        }
        var old=new Fixture();
        when(old.repository.snapshot(eq(7L),any())).thenReturn(Optional.of(new EffectivePermissionService.Snapshot(
                7,1,1,"ACTIVE",true,1,PERMISSIONS,null,Map.of("COMPANY",100L),true)));
        assertThat(old.entry().hrRolePolicy()).isNull();
    }

    @Test
    void libraryOrgClaimsAreSignedAndEndAtTheMembershipDeadlineWithoutGrantingOperations() throws Exception {
        Fixture f = new Fixture();
        var identities = Map.of("COMPANY", 100L, "ORG_STORE", 101L, "STORE", 23L);
        when(f.repository.snapshot(eq(7L), any())).thenReturn(Optional.of(new EffectivePermissionService.Snapshot(
                7, 1, 1, "ACTIVE", false, 1, PERMISSIONS, Instant.ofEpochSecond(f.now + 15), identities)));
        var entry = f.entry();
        AuthzSignature.verifyResponse(entry, "agent-service", f.request.requestId(),
                AuthzCanonicalHash.resolveRequestHash(TOKEN, f.request), f.request.nonce(), f.authorityKeys(), f.clock.instant());
        assertThat(entry.snapshot().businessIdentities()).isEqualTo(identities);
        assertThat(entry.context().companyId()).isEqualTo(100L);
        assertThat(entry.context().orgStoreId()).isEqualTo(101L);
        assertThat(entry.snapshot().grantDeadlineEpochSecond()).isEqualTo(f.now + 15);
        assertThat(entry.context().expiresAtEpochSecond()).isEqualTo(f.now + 15);
        assertThat(entry.context().runHardDeadlineEpochSecond()).isEqualTo(f.now + 15);
        assertThat(entry.context().allowedOperations()).containsExactlyElementsOf(AuthzOperationPolicy.contextOperations(PERMISSIONS));

        var child = f.delegate(entry.context(), List.of("interview.read"), 20);
        assertThat(child.context().businessIdentities()).isEqualTo(identities);
        assertThat(child.context().expiresAtEpochSecond()).isEqualTo(f.now + 15);
        f.clock.advance(5);
        when(f.repository.snapshot(eq(7L), any())).thenReturn(Optional.of(new EffectivePermissionService.Snapshot(
                7, 2, 1, "ACTIVE", false, 1, PERMISSIONS, null, Map.of("COMPANY", 100L, "ORG_STORE", 102L))));
        when(f.repository.currentVersion(7)).thenReturn(Optional.of(new AuthorizationRepository.UserVersion(7, 2, 1, "ACTIVE")));
        assertThatThrownBy(() -> f.refresh(entry.context(), 21)).isInstanceOf(AuthzException.class).hasMessage("CONTEXT_CONFLICT");
        assertThatThrownBy(() -> f.delegate(entry.context(), List.of("interview.read"), 22))
                .isInstanceOf(AuthzException.class).hasMessage("CONTEXT_CONFLICT");
        f.clock.advance(10);
        assertThatThrownBy(() -> AuthzSignature.verifyContext(child.context(), "interview-service", f.authorityKeys(), f.clock.instant()))
                .isInstanceOf(AuthzException.class).hasMessage("EXPIRED");
    }

    @Test
    void signingPairUsesLiveSameCompanyExactPartiesAndVerifiableShortReceipt() throws Exception {
        var f = new SigningFixture();
        var req = new SigningBrokerPair.Request(11, 5, 8, true);
        var proof = f.proof(req, f.seller, 44);
        var receipt = f.base.service.checkSigningBrokerPair(req, f.seller, proof);
        SigningBrokerPair.verify(receipt, proof, f.base.authorityKeys(), f.base.clock.instant());
        assertThat(receipt.companyId()).isEqualTo(100L);
        assertThat(receipt.sellerBrokerId()).isEqualTo(41L);
        assertThat(receipt.buyerBrokerId()).isEqualTo(42L);
        assertThat(receipt.expiresAtEpochSecond()).isEqualTo(f.base.now + 7);
        assertThatThrownBy(() -> f.base.service.checkSigningBrokerPair(req, f.seller, proof)).hasMessage("REPLAY_DETECTED");
        assertThatThrownBy(() -> SigningBrokerPair.verify(receipt, f.proof(req, f.seller, 45),
                f.base.authorityKeys(), f.base.clock.instant())).hasMessage("AUTHORIZATION_UNAVAILABLE");

        var reverse = new SigningBrokerPair.Request(11, 5, 7, false);
        assertThat(f.base.service.checkSigningBrokerPair(reverse, f.buyer, f.proof(reverse, f.buyer, 46)).sellerBrokerId())
                .isEqualTo(41L);
        f.base.clock.advance(7);
        assertThatThrownBy(() -> SigningBrokerPair.verify(receipt, proof, f.base.authorityKeys(), f.base.clock.instant()))
                .hasMessage("EXPIRED");
    }

    @Test
    void signingPairRejectsTamperingCrossCompanyDisabledBrokerAndRevokedGrant() throws Exception {
        var f = new SigningFixture();
        var req = new SigningBrokerPair.Request(11, 5, 8, true);
        assertThatThrownBy(() -> f.base.service.checkSigningBrokerPair(new SigningBrokerPair.Request(11, 6, 8, true),
                f.seller, f.proof(req, f.seller, 51))).hasMessage("AUTHENTICATION_FAILED");
        f.role(8, 200, 42L, SigningBrokerPair.RECEIVE, "ACTIVE", 2);
        assertThatThrownBy(() -> f.base.service.checkSigningBrokerPair(req, f.seller, f.proof(req, f.seller, 52)))
                .hasMessage("PERMISSION_DENIED");
        f.role(8, 100, 42L, SigningBrokerPair.RECEIVE, "DISABLED", 2);
        assertThatThrownBy(() -> f.base.service.checkSigningBrokerPair(req, f.seller, f.proof(req, f.seller, 53)))
                .hasMessage("PERMISSION_DENIED");
        f.role(8, 100, null, SigningBrokerPair.RECEIVE, "ACTIVE", 3);
        assertThatThrownBy(() -> f.base.service.checkSigningBrokerPair(req, f.seller, f.proof(req, f.seller, 54)))
                .hasMessage("PERMISSION_DENIED");
        f.role(8, 100, 42L, "listing.read", "ACTIVE", 3);
        assertThatThrownBy(() -> f.base.service.checkSigningBrokerPair(req, f.seller, f.proof(req, f.seller, 55)))
                .hasMessage("PERMISSION_DENIED");
        f.role(8, 100, 42L, SigningBrokerPair.RECEIVE, "ACTIVE", 4);
        f.role(7, 100, 41L, SigningBrokerPair.INVITE, "ACTIVE", 2);
        assertThatThrownBy(() -> f.base.service.checkSigningBrokerPair(req, f.seller, f.proof(req, f.seller, 56)))
                .hasMessage("PERMISSION_DENIED");
    }

    @Test
    void signingPairRequiresDedicatedServicePermission() throws Exception {
        var f = new SigningFixture();
        var req = new SigningBrokerPair.Request(11, 5, 8, true);
        f.base.properties.getTrustedCallers().get("listing-key").setOperations(Set.of("VALIDATE_DELEGATION"));
        assertThatThrownBy(() -> f.base.service.checkSigningBrokerPair(req, f.seller, f.proof(req, f.seller, 62)))
                .isInstanceOf(AuthzException.class);
        verify(f.base.repository, never()).withWriterLock(any());
    }

    @Test
    void registrationGrantRechecksBothCurrentRolesAndCannotBeUsedForAnotherFact() throws Exception {
        var f = new SigningFixture();
        var acl = f.base.properties.getTrustedCallers().get("listing-key");
        acl.setOperations(Set.of("CHECK_SIGNING_REGISTRATION_PAIR"));
        f.role(7, 100, 41L, SigningRegistrationQualification.SELLER_OPERATIONS, "ACTIVE", 2);
        f.role(8, 100, 42L, SigningRegistrationQualification.BUYER_OPERATIONS, "ACTIVE", 2);
        var seller = f.entry(7, 83);
        var request = registration(11, 8, 3);
        var proof = f.registrationProof(request, seller, 85);
        var receipt = f.base.service.checkSigningRegistrationPair(request, seller, proof);
        var grant = new SigningRegistrationQualification.Grant(proof, receipt);
        assertThat(SigningRegistrationQualification.verifyGrant(request, grant, seller, f.base.authorityKeys(),
                f.base.clock.instant()).buyerBrokerId()).isEqualTo(42L);
        assertThatThrownBy(() -> SigningRegistrationQualification.verifyGrant(registration(11, 8, 4), grant, seller,
                f.base.authorityKeys(), f.base.clock.instant())).hasMessage("PERMISSION_DENIED");
        assertThatThrownBy(() -> f.base.service.checkSigningRegistrationPair(request, seller, proof)).hasMessage("REPLAY_DETECTED");
        f.role(8, 100, 42L, List.of(SigningBrokerPair.RECEIVE, SigningRegistrationQualification.IDENTITY), "ACTIVE", 3);
        assertThatThrownBy(() -> f.base.service.checkSigningRegistrationPair(request, seller, f.registrationProof(request, seller, 86)))
                .hasMessage("PERMISSION_DENIED");
        f.role(8, 200, 42L, SigningRegistrationQualification.BUYER_OPERATIONS, "ACTIVE", 4);
        assertThatThrownBy(() -> f.base.service.checkSigningRegistrationPair(request, seller, f.registrationProof(request, seller, 87)))
                .hasMessage("PERMISSION_DENIED");
        acl.setOperations(Set.of("CHECK_SIGNING_BROKER_PAIR"));
        assertThatThrownBy(() -> f.base.service.checkSigningRegistrationPair(request, seller, f.registrationProof(request, seller, 88)))
                .isInstanceOf(AuthzException.class);
    }

    @Test
    void adoptedBuyerRegistrationRequiresCurrentUniqueOriginalStoreAndBindsExactChoice() throws Exception {
        var f=new SigningFixture();
        f.base.properties.getTrustedCallers().get("listing-key").setOperations(Set.of("CHECK_SIGNING_REGISTRATION_PAIR"));
        f.role(7,100,41L,SigningRegistrationQualification.SELLER_OPERATIONS,"ACTIVE",2);
        f.role(8,100,42L,SigningRegistrationQualification.BUYER_OPERATIONS,"ACTIVE",2,882L);
        var seller=f.entry(7,111);
        var old=registration(11,8,17);
        var exact=new SigningRegistrationQualification.Request(old.listingId(),old.listingVersion(),old.collaborationId(),old.collaborationVersion(),
                old.buyerUserId(),old.seller(),old.buyer(),new SigningRegistrationQualification.HrBuyerScope(882L,"a".repeat(64),"b".repeat(64)));
        assertThatThrownBy(()->f.base.service.checkSigningRegistrationPair(exact,seller,f.registrationProof(exact,seller,112)))
                .hasMessage("PERMISSION_DENIED");
        org.springframework.test.util.ReflectionTestUtils.setField(f.base.service,"hrBuyerRegistration",true);
        var ds=new org.springframework.jdbc.datasource.DriverManagerDataSource("jdbc:h2:mem:hr_exact_buyer_store;DB_CLOSE_DELAY=-1","sa","");
        var j=new org.springframework.jdbc.core.JdbcTemplate(ds);
        j.execute("CREATE TABLE auth_org_unit(id BIGINT PRIMARY KEY,parent_id BIGINT,org_type VARCHAR(20),status VARCHAR(20))");
        j.execute("CREATE TABLE auth_org_membership(user_id BIGINT,org_id BIGINT,is_primary BOOLEAN,status VARCHAR(20),valid_from TIMESTAMP,valid_until TIMESTAMP)");
        j.update("INSERT INTO auth_org_unit VALUES (882,100,'STORE','ACTIVE'),(883,100,'STORE','ACTIVE')");
        j.update("INSERT INTO auth_org_membership VALUES (8,882,TRUE,'ACTIVE',NULL,NULL)");
        var real=new AuthorizationRepository(j,new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
        doAnswer(c->real.hasUniqueCurrentStore(c.getArgument(0),c.getArgument(1),c.getArgument(2),c.getArgument(3)))
           .when(f.base.repository).hasUniqueCurrentStore(anyLong(),anyLong(),anyLong(),any());
        var proof=f.registrationProof(exact,seller,113);
        var answer=f.base.service.checkSigningRegistrationPair(exact,seller,proof);
        assertThat(SigningRegistrationQualification.verifyGrant(exact,new SigningRegistrationQualification.Grant(proof,answer),
                seller,f.base.authorityKeys(),f.base.clock.instant()).buyerBrokerId()).isEqualTo(42);
        assertThatThrownBy(()->SigningRegistrationQualification.verifyGrant(old,new SigningRegistrationQualification.Grant(proof,answer),
                seller,f.base.authorityKeys(),f.base.clock.instant())).hasMessage("PERMISSION_DENIED");
        j.update("INSERT INTO auth_org_membership VALUES (8,883,FALSE,'ACTIVE',NULL,NULL)");
        assertThatThrownBy(()->f.base.service.checkSigningRegistrationPair(exact,seller,f.registrationProof(exact,seller,114)))
                .hasMessage("PERMISSION_DENIED");
        j.update("DELETE FROM auth_org_membership WHERE org_id=883");
        f.role(8,100,42L,SigningRegistrationQualification.BUYER_OPERATIONS,"ACTIVE",3,883L);
        assertThatThrownBy(()->f.base.service.checkSigningRegistrationPair(exact,seller,f.registrationProof(exact,seller,115)))
                .hasMessage("PERMISSION_DENIED");
        System.out.println("HR_DUAL_ACTUAL_BUYER_CURRENT_ORIGINAL_STORE_SERVER_QUALIFICATION_OK");
    }

    @Test
    void listingInviteStoreIsNarrowSignatureBoundAndAbsentFromLegacyPair() throws Exception {
        var fixture=new SigningFixture();
        fixture.role(7,100,41L,List.of(SigningBrokerPair.INVITE),"ACTIVE",2,881L);
        fixture.role(8,100,42L,List.of(SigningBrokerPair.RECEIVE),"ACTIVE",2,882L);
        var actor=fixture.entry(7,121);
        var old=new SigningBrokerPair.Request(11,5,8,true);
        var scoped=new SigningBrokerPair.Request(11,5,8,true,true);
        var legacy=fixture.base.service.checkSigningBrokerPair(old,actor,fixture.proof(old,actor,122));
        assertThat(legacy.inviteBuyerStore()).isNull();
        assertThatThrownBy(()->fixture.base.service.checkSigningBrokerPair(scoped,actor,fixture.proof(scoped,actor,123))).hasMessage("PERMISSION_DENIED");
        org.springframework.test.util.ReflectionTestUtils.setField(fixture.base.service,"hrScopeForInvite",true);
        java.util.concurrent.atomic.AtomicBoolean active=new java.util.concurrent.atomic.AtomicBoolean(true);
        doAnswer(call->active.get()).when(fixture.base.repository).hasUniqueCurrentStore(8,100,882,fixture.base.clock.instant());
        var p=fixture.proof(scoped,actor,124);
        var r=fixture.base.service.checkSigningBrokerPair(scoped,actor,p);
        assertThat(SigningBrokerPair.verify(r,p,fixture.base.authorityKeys(),fixture.base.clock.instant()).inviteBuyerStore()).isEqualTo(882L);
        assertThatThrownBy(()->SigningBrokerPair.verify(r,fixture.proof(old,actor,124),fixture.base.authorityKeys(),fixture.base.clock.instant()))
                .isInstanceOf(AuthzException.class);
        active.set(false);
        assertThatThrownBy(()->fixture.base.service.checkSigningBrokerPair(scoped,actor,fixture.proof(scoped,actor,125))).hasMessage("PERMISSION_DENIED");
    }

    @Test
    void correctionGrantBindsSpecificSnapshotAndBothCurrentCorrectionPermissions() throws Exception {
        var f = new SigningFixture();
        f.base.properties.getTrustedCallers().get("listing-key").setOperations(Set.of("CHECK_SIGNING_CORRECTION_PAIR"));
        f.role(7, 100, 41L, SigningRegistrationQualification.CORRECTION_SELLER_OPERATIONS, "ACTIVE", 2);
        f.role(8, 100, 42L, SigningRegistrationQualification.CORRECTION_BUYER_OPERATIONS, "ACTIVE", 2);
        var seller = f.entry(7, 107);
        var request = correctionRegistration(2);
        var proof = correctionGrantProof(f, request, seller, 108);
        var receipt = f.base.service.checkSigningCorrectionPair(request, seller, proof);
        var grant = new SigningRegistrationQualification.Grant(proof, receipt);
        assertThat(SigningRegistrationQualification.verifyGrant(request, grant, seller, f.base.authorityKeys(),
                f.base.clock.instant()).buyerBrokerId()).isEqualTo(42L);
        assertThatThrownBy(() -> SigningRegistrationQualification.verifyGrant(correctionRegistration(3), grant, seller,
                f.base.authorityKeys(), f.base.clock.instant())).hasMessage("PERMISSION_DENIED");
        assertThatThrownBy(() -> SigningRegistrationQualification.verifyGrant(registration(11, 8, 3), grant, seller,
                f.base.authorityKeys(), f.base.clock.instant())).hasMessage("PERMISSION_DENIED");
        f.role(8, 100, 42L, List.of(SigningBrokerPair.RECEIVE, SigningRegistrationQualification.IDENTITY,
                SigningRegistrationQualification.READ_CORRECTION), "ACTIVE", 3);
        assertThatThrownBy(() -> f.base.service.checkSigningCorrectionPair(request, seller, correctionGrantProof(f, request, seller, 109)))
                .hasMessage("PERMISSION_DENIED");
    }

    private static SigningRegistrationQualification.CorrectionRequest correctionRegistration(long proposalVersion) {
        var r = registration(11, 8, 3);
        return new SigningRegistrationQualification.CorrectionRequest(11, 5, r.collaborationId(),
                "44444444-4444-4444-8444-444444444444", 2, "55555555-5555-4555-8555-555555555555",
                "66666666-6666-4666-8666-666666666666", proposalVersion, "b".repeat(64), r.buyerUserId(), r.seller(), r.buyer());
    }

    private static CallerProof correctionGrantProof(SigningFixture f, SigningRegistrationQualification.CorrectionRequest request,
                                                     AuthzResponse seller, int salt) {
        var bytes = new byte[32];
        bytes[0] = (byte) salt;
        long now = f.base.clock.instant().getEpochSecond();
        return AuthzSignature.sign(new CallerProof(SigningBrokerPair.LISTING, SigningBrokerPair.AUTH,
                AuthzRpcOperation.CHECK_SIGNING_CORRECTION_PAIR, seller.context().requestId(),
                SigningRegistrationQualification.authHash(request, seller), Base64.getUrlEncoder().withoutPadding().encodeToString(bytes),
                now, now+10, AuthzContract.ALGORITHM, "listing-key", null), f.listingKey.getPrivate());
    }

    private static SigningRegistrationQualification.Request registration(long listing, long buyerUser, long buyerRevision) {
        return new SigningRegistrationQualification.Request(listing, 5, "11111111-1111-4111-8111-111111111111", 1, buyerUser,
                new SigningRegistrationQualification.PartyFact(901, "22222222-2222-4222-8222-222222222222", 4),
                new SigningRegistrationQualification.PartyFact(902, "33333333-3333-4333-8333-333333333333", buyerRevision));
    }

    private static final class SigningFixture {
        final Fixture base = new Fixture();
        final KeyPair listingKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        final AuthzResponse seller;
        final AuthzResponse buyer;

        SigningFixture() throws Exception {
            base.register("listing-key", SigningBrokerPair.LISTING, listingKey, Set.of(SigningBrokerPair.LISTING));
            base.properties.getTrustedCallers().get("listing-key").setOperations(Set.of("CHECK_SIGNING_BROKER_PAIR"));
            base.properties.getTrustedCallers().get("gateway-key").setAudiences(Set.of(SigningBrokerPair.LISTING));
            when(base.repository.withWriterLock(any())).thenAnswer(c -> c.<java.util.function.Supplier<?>>getArgument(0).get());
            role(7, 100, 41L, SigningBrokerPair.INVITE, "ACTIVE", 1);
            role(8, 100, 42L, SigningBrokerPair.RECEIVE, "ACTIVE", 1);
            seller = entry(7, 30);
            buyer = entry(8, 31);
        }

        void role(long user, long company, Long broker, String operation, String status, long revision) {
            role(user, company, broker, List.of(operation), status, revision);
        }

        void role(long user, long company, Long broker, List<String> operations, String status, long revision) {
            role(user,company,broker,operations,status,revision,null);
        }

        void role(long user,long company,Long broker,List<String> operations,String status,long revision,Long exactStore){
            var ids = new java.util.HashMap<>(Map.of("COMPANY", company, "STORE", user + 300));
            if (broker != null) ids.put("BROKER", broker);
            if(exactStore!=null)ids.put(AuthzContract.ORG_STORE_IDENTITY,exactStore);
            when(base.repository.snapshot(eq(user), any())).thenReturn(Optional.of(new EffectivePermissionService.Snapshot(
                    user, revision, 1, status, false, 1, operations, user == 8 ? Instant.ofEpochSecond(base.now + 7) : null, ids)));
            when(base.repository.currentVersion(user)).thenReturn(Optional.of(new AuthorizationRepository.UserVersion(
                    user, revision, 1, status)));
        }

        AuthzResponse entry(long actor, int n) {
            String token = "synthetic-" + actor;
            when(base.tokens.parse(token)).thenReturn(new AuthTokenService.TokenPrincipal(actor, "access", base.now + 600));
            var request = new RequestBinding("gateway", SigningBrokerPair.LISTING, "POST", "/listings/11/signing/collaborations",
                    "/listings/11/signing/collaborations", List.of(), "signing-" + n, null, null, HASH, HASH,
                    nonce(n), base.now, base.now + 25);
            var proof = AuthzSignature.sign(new CallerProof("gateway", SigningBrokerPair.AUTH,
                    AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION, request.requestId(), AuthzCanonicalHash.resolveRequestHash(token, request),
                    request.nonce(), base.now, base.now + 25, AuthzContract.ALGORITHM, "gateway-key", null), base.gateway.getPrivate());
            return base.service.resolveRequestAuthorization(token, request, proof);
        }

        CallerProof registrationProof(SigningRegistrationQualification.Request request, AuthzResponse actor, int n) {
            return AuthzSignature.sign(new CallerProof(SigningBrokerPair.LISTING, SigningBrokerPair.AUTH,
                    AuthzRpcOperation.CHECK_SIGNING_REGISTRATION_PAIR, actor.context().requestId(),
                    SigningRegistrationQualification.authHash(request, actor), nonce(n), base.now, base.now + 10,
                    AuthzContract.ALGORITHM, "listing-key", null), listingKey.getPrivate());
        }

        CallerProof proof(SigningBrokerPair.Request request, AuthzResponse actor, int n) {
            return AuthzSignature.sign(new CallerProof(SigningBrokerPair.LISTING, SigningBrokerPair.AUTH,
                    AuthzRpcOperation.CHECK_SIGNING_BROKER_PAIR, actor.context().requestId(), SigningBrokerPair.hash(request, actor),
                    nonce(n), base.now, base.now + 10, AuthzContract.ALGORITHM, "listing-key", null), listingKey.getPrivate());
        }
    }

    @Test
    void agentRefreshRequiresTheExactConfiguredOperationAndAudience() throws Exception {
        Fixture f = new Fixture();
        var agentCaller = f.properties.getTrustedCallers().get("agent-key");
        agentCaller.setOperations(Set.of("BIND_EXECUTION", "REFRESH_AUTHORIZATION"));
        agentCaller.setAudiences(Set.of("agent-service"));
        var entry = f.entry();
        var refreshed = f.refresh(entry.context(), 2);
        assertThat(refreshed.context().audience()).isEqualTo("agent-service");
        assertThat(refreshed.context().actorId()).isEqualTo(entry.context().actorId());

        agentCaller.setAudiences(Set.of("interview-service"));
        assertThatThrownBy(() -> f.refresh(entry.context(), 3))
                .isInstanceOf(AuthzException.class).hasMessage("PERMISSION_DENIED");
    }

    @Test
    void changedBodyFailsBeforeUserLookup() throws Exception {
        Fixture f = new Fixture();
        var proof = f.entryProof();
        var altered = new RequestBinding("gateway", "agent-service", "POST", "/agent/chat", "/agent/chat",
                List.of(), "entry-1", "run-1", "session-1", "b".repeat(64), HASH, f.request.nonce(), f.now, f.now + 60);
        assertThatThrownBy(() -> f.service.resolveRequestAuthorization(TOKEN, altered, proof))
                .isInstanceOf(AuthzException.class).hasMessage("AUTHENTICATION_FAILED");
        verifyNoInteractions(f.tokens, f.repository);
    }

    @Test
    void delegationRequiresIndependentOriginAndReceiverProofs() throws Exception {
        Fixture f = new Fixture();
        var entry = f.service.resolveRequestAuthorization(TOKEN, f.request, f.entryProof());
        var binding = new DelegationBinding("agent-service", "interview-service", "7", List.of("interview.read"),
                "run-1", "child-1", "delegation-1", HASH, HASH, nonce(2),
                entry.context().issuedAtEpochSecond(), entry.context().issuedAtEpochSecond() + 60);
        String hash = AuthzCanonicalHash.delegationRequestHash(entry.context(), binding);
        var origin = AuthzSignature.sign(new CallerProof("agent-service", "interview-service",
                AuthzRpcOperation.VALIDATE_DELEGATION, "delegation-1", hash, binding.nonce(), binding.issuedAtEpochSecond(),
                binding.expiresAtEpochSecond(), AuthzContract.ALGORITHM, "agent-key", null), f.agent.getPrivate());
        var receiver = AuthzSignature.sign(new CallerProof("interview-service", "auth-service",
                AuthzRpcOperation.VALIDATE_DELEGATION, "delegation-1", hash, nonce(3), binding.issuedAtEpochSecond(),
                binding.expiresAtEpochSecond(), AuthzContract.ALGORITHM, "interview-key", null), f.interview.getPrivate());
        var child = f.service.validateDelegation(entry.context(), binding, origin, receiver);
        AuthzSignature.verifyChildContext(entry.context(), child.context(), binding, f.authorityKeys(), f.clock.instant());
        assertThat(child.context().allowedOperations()).containsExactly("interview.read");
        assertThatThrownBy(() -> f.service.validateDelegation(entry.context(), binding, receiver, receiver))
                .isInstanceOf(AuthzException.class).hasMessage("AUTHENTICATION_FAILED");
    }

    @Test
    void staleParentRevisionCannotBeRenewedByAValidService() throws Exception {
        Fixture f = new Fixture();
        var entry = f.service.resolveRequestAuthorization(TOKEN, f.request, f.entryProof());
        when(f.repository.snapshot(eq(7L), any())).thenReturn(Optional.of(new EffectivePermissionService.Snapshot(
                7, 2, 1, "ACTIVE", false, 1, PERMISSIONS, null)));
        when(f.repository.currentVersion(7)).thenReturn(Optional.of(new AuthorizationRepository.UserVersion(7, 2, 1, "ACTIVE")));
        var binding = new DelegationBinding("agent-service", "interview-service", "7", List.of("interview.read"),
                "run-1", "child-1", "delegation-1", HASH, HASH, nonce(2),
                entry.context().issuedAtEpochSecond(), entry.context().issuedAtEpochSecond() + 60);
        String hash = AuthzCanonicalHash.delegationRequestHash(entry.context(), binding);
        var source = AuthzSignature.sign(new CallerProof("agent-service", "interview-service",
                AuthzRpcOperation.VALIDATE_DELEGATION, "delegation-1", hash, binding.nonce(), binding.issuedAtEpochSecond(),
                binding.expiresAtEpochSecond(), AuthzContract.ALGORITHM, "agent-key", null), f.agent.getPrivate());
        var target = AuthzSignature.sign(new CallerProof("interview-service", "auth-service",
                AuthzRpcOperation.VALIDATE_DELEGATION, "delegation-1", hash, nonce(3), binding.issuedAtEpochSecond(),
                binding.expiresAtEpochSecond(), AuthzContract.ALGORITHM, "interview-key", null), f.interview.getPrivate());
        assertThatThrownBy(() -> f.service.validateDelegation(entry.context(), binding, source, target))
                .isInstanceOf(AuthzException.class).hasMessage("CONTEXT_CONFLICT");
    }

    @Test
    void replayAndUnregisteredCallerFailClosed() throws Exception {
        Fixture f = new Fixture();
        when(f.repository.consumeNonce(anyString(), anyString(), anyString(), any(), any())).thenReturn(false);
        assertThatThrownBy(() -> f.service.resolveRequestAuthorization(TOKEN, f.request, f.entryProof()))
                .isInstanceOf(AuthzException.class).hasMessage("REPLAY_DETECTED");
        f.properties.getTrustedCallers().clear();
        assertThatThrownBy(() -> f.service.resolveRequestAuthorization(TOKEN, f.request, f.entryProof()))
                .isInstanceOf(AuthzException.class).hasMessage("AUTHENTICATION_FAILED");
    }

    @Test
    void sameRunRefreshAtTenSecondsInstallsNewVersionThenDelegatesOnlyRemainingScope() throws Exception {
        Fixture f = new Fixture();
        AuthzResponse entry = f.entry();
        AuthorizationSession session = f.session(entry);
        f.clock.advance(10);
        f.version(2, 1, List.of("agent.workflow.invoke.platform-operations.review", "interview.read", "memory.read"), null, false);
        session.onNotification("7", 2, 1);
        assertThat(session.state()).isEqualTo(AuthorizationLocalState.DIRTY);
        assertThatThrownBy(() -> f.delegate(entry.context(), List.of("interview.read"), 20))
                .isInstanceOf(AuthzException.class).hasMessage("CONTEXT_CONFLICT");
        RequestBinding refreshBinding = f.refreshBinding(entry.context(), 10);
        String refreshHash = AuthzCanonicalHash.refreshRequestHash(TOKEN, entry.context(), refreshBinding);
        AuthzResponse refreshed = f.service.refreshAuthorization(TOKEN, entry.context(), refreshBinding,
                f.refreshProof(TOKEN, entry.context(), refreshBinding));
        session.refresh(refreshed, new AuthorizationSession.ResponseCorrelation(refreshBinding.requestId(),
                refreshHash, refreshBinding.nonce()));
        assertThat(session.state()).isEqualTo(AuthorizationLocalState.VALID);
        assertThat(session.context().permissionRevision()).isEqualTo(2);
        assertThat(session.context().issuedAtEpochSecond()).isEqualTo(f.now + 10);
        assertThat(session.context().runHardDeadlineEpochSecond()).isEqualTo(f.now + 300);
        assertThat(session.context().expiresAtEpochSecond()).isEqualTo(f.now + 300);
        assertThat(refreshed.snapshot().permissions()).containsExactly("agent.workflow.invoke.platform-operations.review");
        assertThat(refreshed.context().allowedOperations()).containsExactlyElementsOf(BASELINE_OPERATIONS);
        assertThat(refreshed.freshness().checkedAtEpochSecond()).isEqualTo(f.now + 10);
        assertThat(refreshed.freshness().notAfterEpochSecond()).isEqualTo(f.now + 40);
        var child = f.delegate(session.context(), List.of("interview.read"), 21);
        assertThat(child.context().runHardDeadlineEpochSecond()).isEqualTo(f.now + 300);
        assertThat(child.context().expiresAtEpochSecond()).isLessThanOrEqualTo(session.context().expiresAtEpochSecond());
        assertThatThrownBy(() -> f.delegate(session.context(), List.of("agent.workflow.invoke.platform-operations.analytics"), 22))
                .isInstanceOf(AuthzException.class).hasMessage("PERMISSION_DENIED");
        assertThatThrownBy(() -> session.requirePermission("agent.workflow.invoke.platform-operations.analytics"))
                .isInstanceOf(AuthzException.class).hasMessage("PERMISSION_DENIED");
    }

    @Test
    void refreshCanRepairExpiredFreshnessButCannotRepairExpiredOriginalContext() throws Exception {
        Fixture f = new Fixture();
        AuthzResponse entry = f.entry();
        AuthorizationSession session = f.session(entry);
        f.clock.advance(31);
        assertThat(session.state()).isEqualTo(AuthorizationLocalState.EXPIRED);
        f.version(2, 1, PERMISSIONS, null, false);
        AuthzResponse refreshed = f.refresh(entry.context(), 10);
        session.refresh(refreshed, correlation(refreshed));
        assertThat(session.state()).isEqualTo(AuthorizationLocalState.VALID);
        RequestBinding binding = f.refreshBinding(refreshed.context(), 11);
        CallerProof proof = f.refreshProof(TOKEN, refreshed.context(), binding);
        f.clock.advance(269);
        clearInvocations(f.tokens, f.repository);
        assertThatThrownBy(() -> f.service.refreshAuthorization(TOKEN, refreshed.context(), binding, proof))
                .isInstanceOf(AuthzException.class).hasMessage("EXPIRED");
        verifyNoInteractions(f.tokens, f.repository);
    }

    @Test
    void refreshCannotChangeActorAudienceRunSessionPolicyOrOriginalSignature() throws Exception {
        Fixture f = new Fixture();
        AuthorizationContext original = f.entry().context();
        f.clock.advance(10);
        RequestBinding binding = f.refreshBinding(original, 10);
        List<RequestBinding> mismatches = List.of(
                requestCopy(binding, "agent-service", "interview-service", binding.runId(), binding.sessionId(), HASH, HASH),
                requestCopy(binding, "gateway", "agent-service", binding.runId(), binding.sessionId(), HASH, HASH),
                requestCopy(binding, "agent-service", "agent-service", "different-run", binding.sessionId(), HASH, HASH),
                requestCopy(binding, "agent-service", "agent-service", binding.runId(), "different-session", HASH, HASH),
                requestCopy(binding, "agent-service", "agent-service", binding.runId(), binding.sessionId(), "b".repeat(64), HASH));
        for (RequestBinding wrong : mismatches) {
            clearInvocations(f.tokens, f.repository);
            assertThatThrownBy(() -> f.service.refreshAuthorization(TOKEN, original, wrong, f.refreshProof(TOKEN, original, wrong)))
                    .isInstanceOf(AuthzException.class);
            verifyNoInteractions(f.tokens, f.repository);
        }
        AuthorizationContext forged = contextCopy(original, "8", original.expiresAtEpochSecond(), original.signature());
        clearInvocations(f.tokens, f.repository);
        assertThatThrownBy(() -> f.service.refreshAuthorization(TOKEN, forged, binding, f.refreshProof(TOKEN, forged, binding)))
                .isInstanceOf(AuthzException.class).hasMessage("AUTHENTICATION_FAILED");
        verifyNoInteractions(f.tokens, f.repository);
        when(f.tokens.parse(TOKEN)).thenReturn(new AuthTokenService.TokenPrincipal(8, "access", f.now + 600));
        assertThatThrownBy(() -> f.service.refreshAuthorization(TOKEN, original, binding, f.refreshProof(TOKEN, original, binding)))
                .isInstanceOf(AuthzException.class).hasMessage("CONTEXT_CONFLICT");
        verify(f.repository, never()).snapshot(anyLong(), any());
        verify(f.repository, never()).consumeNonce(anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    void refreshProofTypeAclUnknownKeyWrongKeyAndTamperedBodyFailBeforeTokenParse() throws Exception {
        Fixture f = new Fixture();
        AuthorizationContext original = f.entry().context();
        f.clock.advance(10);
        RequestBinding binding = f.refreshBinding(original, 10);
        CallerProof valid = f.refreshProof(TOKEN, original, binding);
        for (AuthzRpcOperation wrong : List.of(AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION, AuthzRpcOperation.VALIDATE_DELEGATION)) {
            CallerProof proof = AuthzSignature.sign(new CallerProof(valid.callerService(), valid.audience(), wrong,
                    valid.requestId(), valid.requestHash(), valid.nonce(), valid.issuedAtEpochSecond(), valid.expiresAtEpochSecond(),
                    valid.algorithm(), valid.keyId(), null), f.agent.getPrivate());
            clearInvocations(f.tokens, f.repository);
            assertThatThrownBy(() -> f.service.refreshAuthorization(TOKEN, original, binding, proof))
                    .isInstanceOf(AuthzException.class).hasMessage("AUTHENTICATION_FAILED");
            verifyNoInteractions(f.tokens, f.repository);
        }
        for (String kid : List.of("unknown-key", "agent-key")) {
            CallerProof badKey = AuthzSignature.sign(new CallerProof(valid.callerService(), valid.audience(), valid.operation(),
                    valid.requestId(), valid.requestHash(), valid.nonce(), valid.issuedAtEpochSecond(), valid.expiresAtEpochSecond(),
                    valid.algorithm(), kid, null), f.gateway.getPrivate());
            assertThatThrownBy(() -> f.service.refreshAuthorization(TOKEN, original, binding, badKey))
                    .isInstanceOf(AuthzException.class).hasMessage("AUTHENTICATION_FAILED");
        }
        CallerProof wrongNonce = AuthzSignature.sign(new CallerProof(valid.callerService(), valid.audience(), valid.operation(),
                valid.requestId(), valid.requestHash(), nonce(11), valid.issuedAtEpochSecond(), valid.expiresAtEpochSecond(),
                valid.algorithm(), valid.keyId(), null), f.agent.getPrivate());
        assertThatThrownBy(() -> f.service.refreshAuthorization(TOKEN, original, binding, wrongNonce))
                .isInstanceOf(AuthzException.class).hasMessage("AUTHENTICATION_FAILED");
        RequestBinding wrongBody = requestCopy(binding, binding.callerService(), binding.audience(), binding.runId(),
                binding.sessionId(), binding.policyDigest(), "b".repeat(64));
        assertThatThrownBy(() -> f.service.refreshAuthorization(TOKEN, original, wrongBody, valid))
                .isInstanceOf(AuthzException.class).hasMessage("AUTHENTICATION_FAILED");
        var caller = f.properties.getTrustedCallers().get("agent-key");
        caller.setOperations(Set.of("VALIDATE_DELEGATION"));
        assertThatThrownBy(() -> f.service.refreshAuthorization(TOKEN, original, binding, valid))
                .isInstanceOf(AuthzException.class).hasMessage("PERMISSION_DENIED");
        caller.setOperations(Set.of("REFRESH_AUTHORIZATION"));
        caller.setAudiences(Set.of("interview-service"));
        assertThatThrownBy(() -> f.service.refreshAuthorization(TOKEN, original, binding, valid))
                .isInstanceOf(AuthzException.class).hasMessage("PERMISSION_DENIED");
        verifyNoInteractions(f.tokens, f.repository);
    }

    @Test
    void durableRefreshNonceReplayDoesNotIssueAnotherResponse() throws Exception {
        Fixture f = new Fixture();
        AuthorizationContext original = f.entry().context();
        f.clock.advance(10);
        RequestBinding binding = f.refreshBinding(original, 10);
        CallerProof proof = f.refreshProof(TOKEN, original, binding);
        f.service.refreshAuthorization(TOKEN, original, binding, proof);
        assertThatThrownBy(() -> f.service.refreshAuthorization(TOKEN, original, binding, proof))
                .isInstanceOf(AuthzException.class).hasMessage("REPLAY_DETECTED");
        verify(f.repository, times(2)).consumeNonce(eq("agent-service"), eq("agent-key"), matches("[a-f0-9]{64}"), any(), any());
    }

    @Test
    void credentialEpochChangeRevisionRollbackAndSameRevisionContentChangeAreConflicts() throws Exception {
        Fixture f = new Fixture();
        f.version(2, 1, PERMISSIONS, null, false);
        AuthorizationContext original = f.entry().context();
        f.clock.advance(10);
        for (long[] version : List.of(new long[]{3, 2}, new long[]{1, 1})) {
            f.version(version[0], version[1], PERMISSIONS, null, false);
            clearInvocations(f.repository);
            assertThatThrownBy(() -> f.refresh(original, 10)).isInstanceOf(AuthzException.class).hasMessage("CONTEXT_CONFLICT");
            verify(f.repository, never()).consumeNonce(anyString(), anyString(), anyString(), any(), any());
        }
        f.version(2, 1, List.of("interview.read"), null, false);
        assertThatThrownBy(() -> f.refresh(original, 10)).isInstanceOf(AuthzException.class).hasMessage("CONTEXT_CONFLICT");
    }

    @Test
    void accessExpiryWrongTokenTypeAndDisabledAccountFailWithoutConsumingNonce() throws Exception {
        Fixture f = new Fixture();
        AuthorizationContext original = f.entry().context();
        f.clock.advance(10);
        for (AuthTokenService.TokenPrincipal invalid : List.of(
                new AuthTokenService.TokenPrincipal(7, "access", f.now + 10),
                new AuthTokenService.TokenPrincipal(7, "refresh", f.now + 600))) {
            when(f.tokens.parse(TOKEN)).thenReturn(invalid);
            clearInvocations(f.repository);
            assertThatThrownBy(() -> f.refresh(original, 10)).isInstanceOf(AuthzException.class);
            verify(f.repository, never()).snapshot(anyLong(), any());
            verify(f.repository, never()).consumeNonce(anyString(), anyString(), anyString(), any(), any());
        }
        when(f.tokens.parse(TOKEN)).thenReturn(new AuthTokenService.TokenPrincipal(7, "access", f.now + 600));
        when(f.repository.snapshot(eq(7L), any())).thenReturn(Optional.of(new EffectivePermissionService.Snapshot(
                7, 2, 1, "DISABLED", false, 1, PERMISSIONS, null)));
        assertThatThrownBy(() -> f.refresh(original, 10)).isInstanceOf(AuthzException.class).hasMessage("AUTHENTICATION_FAILED");
        verify(f.repository, never()).consumeNonce(anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    void refreshPreservesEarlierOriginalExpiryAndTightensAccessGrantAndChildDeadlines() throws Exception {
        Fixture f = new Fixture();
        f.version(1, 1, PERMISSIONS, f.now + 200, false);
        AuthorizationContext entry = f.entry().context();
        AuthorizationContext original = AuthzSignature.sign(contextCopy(entry, entry.actorId(), f.now + 150, null), f.authority.getPrivate());
        f.clock.advance(10);
        f.version(2, 1, PERMISSIONS, null, false);
        AuthzResponse preserved = f.refresh(original, 10);
        assertThat(preserved.context().expiresAtEpochSecond()).isEqualTo(f.now + 150);
        assertThat(preserved.context().runHardDeadlineEpochSecond()).isEqualTo(f.now + 200);
        when(f.tokens.parse(TOKEN)).thenReturn(new AuthTokenService.TokenPrincipal(7, "access", f.now + 120));
        f.version(3, 1, PERMISSIONS, f.now + 100, false);
        AuthzResponse tightened = f.refresh(preserved.context(), 11);
        assertThat(tightened.context().expiresAtEpochSecond()).isEqualTo(f.now + 100);
        assertThat(tightened.context().runHardDeadlineEpochSecond()).isEqualTo(f.now + 200);
        f.clock.advance(80);
        AuthzResponse child = f.delegate(tightened.context(), List.of("interview.read"), 20);
        assertThat(child.context().expiresAtEpochSecond()).isEqualTo(f.now + 100);
        assertThat(child.context().runHardDeadlineEpochSecond()).isEqualTo(f.now + 200);
        f.clock.advance(10);
        assertThatThrownBy(() -> AuthzSignature.verifyContext(child.context(), "interview-service", f.authorityKeys(), f.clock.instant()))
                .isInstanceOf(AuthzException.class).hasMessage("EXPIRED");
    }

    @Test
    void accessDeadlineAloneTightensRefreshWithoutChangingRunDeadline() throws Exception {
        Fixture f = new Fixture();
        AuthorizationContext original = f.entry().context();
        f.clock.advance(10);
        when(f.tokens.parse(TOKEN)).thenReturn(new AuthTokenService.TokenPrincipal(7, "access", f.now + 80));
        AuthzResponse refreshed = f.refresh(original, 10);
        assertThat(refreshed.context().expiresAtEpochSecond()).isEqualTo(f.now + 80);
        assertThat(refreshed.context().runHardDeadlineEpochSecond()).isEqualTo(f.now + 300);
    }

    @Test
    void sameVersionCacheRebuildDoesNotChangeStableHashOrOriginalDeadline() throws Exception {
        Fixture f = new Fixture();
        AuthzResponse entry = f.entry();
        AuthorizationSession session = f.session(entry);
        f.clock.advance(10);
        AuthzResponse rebuilt = f.refresh(entry.context(), 10);
        session.refresh(rebuilt, correlation(rebuilt));
        assertThat(rebuilt.snapshot()).isEqualTo(entry.snapshot());
        assertThat(rebuilt.context().permissionHash()).isEqualTo(entry.context().permissionHash());
        assertThat(rebuilt.context().expiresAtEpochSecond()).isEqualTo(f.now + 300);
        assertThat(rebuilt.context().runHardDeadlineEpochSecond()).isEqualTo(f.now + 300);
        assertThat(rebuilt.freshness().checkedAtEpochSecond()).isEqualTo(f.now + 10);
    }

    @Test
    void scopeAdditionsAdminPromotionAndRegrantCannotExpandRefreshedScope() throws Exception {
        Fixture f = new Fixture();
        AuthzResponse entry = f.entry();
        AuthorizationSession session = f.session(entry);
        f.clock.advance(10);
        f.version(2, 1, List.of("agent.workflow.invoke.platform-operations.review", "interview.read", "memory.read"), null, true);
        AuthzResponse restricted = f.refresh(entry.context(), 10);
        session.refresh(restricted, correlation(restricted));
        assertThat(restricted.snapshot().businessAdmin()).isTrue();
        assertThat(session.allowedOperations()).containsExactlyElementsOf(BASELINE_OPERATIONS);
        f.clock.advance(10);
        f.version(3, 1, List.of("agent.workflow.invoke.platform-operations.analytics", "interview.read", "memory.read"), null, true);
        AuthzResponse regranted = f.refresh(session.context(), 11);
        session.refresh(regranted, correlation(regranted));
        assertThat(session.allowedOperations()).containsExactlyElementsOf(BASELINE_OPERATIONS);
        f.clock.advance(10);
        f.version(4, 1, List.of("memory.read"), null, false);
        AuthzResponse empty = f.refresh(session.context(), 12);
        session.refresh(empty, correlation(empty));
        assertThat(session.state()).isEqualTo(AuthorizationLocalState.VALID);
        assertThat(session.allowedOperations()).containsExactlyElementsOf(BASELINE_OPERATIONS);
        assertThatThrownBy(() -> session.requirePermission("agent.workflow.invoke.platform-operations.review"))
                .isInstanceOf(AuthzException.class).hasMessage("PERMISSION_DENIED");
    }

    @Test
    void sessionRejectsProviderRefreshFromOlderWiderContextAfterRevocationAndRegrant() throws Exception {
        Fixture f = new Fixture();
        AuthzResponse c1 = f.entry();
        AuthorizationSession session = f.session(c1);
        f.clock.advance(10);
        f.version(2, 1, List.of("interview.read"), null, false);
        RequestBinding revokeBinding = f.refreshBinding(c1.context(), 10);
        var revokeCorrelation = new AuthorizationSession.ResponseCorrelation(revokeBinding.requestId(),
                AuthzCanonicalHash.refreshRequestHash(TOKEN, c1.context(), revokeBinding), revokeBinding.nonce());
        AuthzResponse c2 = f.service.refreshAuthorization(TOKEN, c1.context(), revokeBinding,
                f.refreshProof(TOKEN, c1.context(), revokeBinding));
        session.refresh(c2, revokeCorrelation);
        assertThat(session.allowedOperations()).containsExactlyElementsOf(BASELINE_OPERATIONS);
        f.clock.advance(10);
        f.version(3, 1, PERMISSIONS, null, false);
        session.onNotification("7", 3, 1);
        // The stateless provider cannot know this run already accepted narrower C2.
        // A holder can submit still-valid C1; local session must reject that restored scope.
        AuthzSignature.verifyContext(c1.context(), "agent-service", f.authorityKeys(), f.clock.instant());
        RequestBinding attackBinding = f.refreshBinding(c1.context(), 11);
        var attackCorrelation = new AuthorizationSession.ResponseCorrelation(attackBinding.requestId(),
                AuthzCanonicalHash.refreshRequestHash(TOKEN, c1.context(), attackBinding), attackBinding.nonce());
        AuthzResponse c3 = f.service.refreshAuthorization(TOKEN, c1.context(), attackBinding,
                f.refreshProof(TOKEN, c1.context(), attackBinding));
        AuthzSignature.verifyResponse(c3, "agent-service", attackCorrelation.requestId(), attackCorrelation.requestHash(),
                attackCorrelation.nonce(), f.authorityKeys(), f.clock.instant());
        assertThat(c3.context().allowedOperations()).containsExactlyElementsOf(
                AuthzOperationPolicy.contextOperations(PERMISSIONS));
        assertThatThrownBy(() -> session.refresh(c3, attackCorrelation))
                .isInstanceOf(AuthzException.class).hasMessage("PERMISSION_DENIED");
        assertThat(session.context()).isSameAs(c2.context());
        assertThat(session.snapshot()).isSameAs(c2.snapshot());
        assertThat(session.freshness()).isSameAs(c2.freshness());
        assertThat(session.allowedOperations()).containsExactlyElementsOf(BASELINE_OPERATIONS);
        assertThat(session.state()).isEqualTo(AuthorizationLocalState.DIRTY);
        RequestBinding safeBinding = f.refreshBinding(session.context(), 12);
        var safeCorrelation = new AuthorizationSession.ResponseCorrelation(safeBinding.requestId(),
                AuthzCanonicalHash.refreshRequestHash(TOKEN, session.context(), safeBinding), safeBinding.nonce());
        AuthzResponse limited = f.service.refreshAuthorization(TOKEN, session.context(), safeBinding,
                f.refreshProof(TOKEN, session.context(), safeBinding));
        session.refresh(limited, safeCorrelation);
        assertThat(session.state()).isEqualTo(AuthorizationLocalState.VALID);
        assertThat(session.context().permissionRevision()).isEqualTo(3);
        assertThat(session.allowedOperations()).containsExactlyElementsOf(BASELINE_OPERATIONS);
        assertThat(session.context().runHardDeadlineEpochSecond()).isEqualTo(f.now + 300);
        assertThatThrownBy(() -> session.requirePermission("agent.workflow.invoke.platform-operations.analytics"))
                .isInstanceOf(AuthzException.class).hasMessage("PERMISSION_DENIED");
    }

    @Test
    void authorityChangeDuringFinalRecheckReturnsConflictBeforeNonceConsumption() throws Exception {
        Fixture f = new Fixture();
        AuthorizationContext original = f.entry().context();
        f.clock.advance(10);
        f.version(2, 1, PERMISSIONS, null, false);
        when(f.repository.currentVersion(7)).thenReturn(
                Optional.of(new AuthorizationRepository.UserVersion(7, 2, 1, "ACTIVE")),
                Optional.of(new AuthorizationRepository.UserVersion(7, 3, 1, "ACTIVE")));
        clearInvocations(f.repository);
        assertThatThrownBy(() -> f.refresh(original, 10)).isInstanceOf(AuthzException.class).hasMessage("CONTEXT_CONFLICT");
        verify(f.repository, times(2)).currentVersion(7);
        verify(f.repository, never()).consumeNonce(anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    void authorityLatencyCannotExtendFreshnessOrAdmitExpiredProof() throws Exception {
        Fixture f = new Fixture();
        AuthorizationContext original = f.entry().context();
        f.clock.advance(10);
        when(f.repository.snapshot(eq(7L), any())).thenAnswer(invocation -> {
            f.clock.advance(30);
            return Optional.of(new EffectivePermissionService.Snapshot(7, 2, 1, "ACTIVE", false, 1, PERMISSIONS, null));
        });
        when(f.repository.currentVersion(7)).thenReturn(Optional.of(new AuthorizationRepository.UserVersion(7, 2, 1, "ACTIVE")));
        clearInvocations(f.repository);
        assertThatThrownBy(() -> f.refresh(original, 10)).isInstanceOf(AuthzException.class).hasMessage("EXPIRED");
        verify(f.repository, never()).consumeNonce(anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    void tokenParseAndAuthorizationStateFailuresAreUnavailableAndCannotConsumeNonce() throws Exception {
        Fixture f = new Fixture();
        AuthorizationContext original = f.entry().context();
        f.clock.advance(10);
        when(f.tokens.parse(TOKEN)).thenThrow(new IllegalStateException("synthetic token store outage"));
        clearInvocations(f.repository);
        assertThatThrownBy(() -> f.refresh(original, 10)).isInstanceOf(AuthzException.class).hasMessage("AUTHORIZATION_UNAVAILABLE");
        verify(f.repository, never()).consumeNonce(anyString(), anyString(), anyString(), any(), any());
        doReturn(new AuthTokenService.TokenPrincipal(7, "access", f.now + 600)).when(f.tokens).parse(TOKEN);
        when(f.repository.snapshot(eq(7L), any())).thenThrow(new IllegalStateException("synthetic state outage"));
        assertThatThrownBy(() -> f.refresh(original, 10)).isInstanceOf(AuthzException.class).hasMessage("AUTHORIZATION_UNAVAILABLE");
        f.version(2, 1, PERMISSIONS, null, false);
        when(f.repository.currentVersion(7)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> f.refresh(original, 10)).isInstanceOf(AuthzException.class).hasMessage("AUTHORIZATION_UNAVAILABLE");
        verify(f.repository, never()).consumeNonce(anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    void originalContextExpiryEarlierThanRunDeadlineStillBlocksRefresh() throws Exception {
        Fixture f = new Fixture();
        AuthorizationContext entry = f.entry().context();
        AuthorizationContext original = AuthzSignature.sign(contextCopy(entry, entry.actorId(), f.now + 100, null), f.authority.getPrivate());
        f.clock.advance(90);
        RequestBinding binding = f.refreshBinding(original, 10);
        CallerProof proof = f.refreshProof(TOKEN, original, binding);
        f.clock.advance(10);
        clearInvocations(f.tokens, f.repository);
        assertThatThrownBy(() -> f.service.refreshAuthorization(TOKEN, original, binding, proof))
                .isInstanceOf(AuthzException.class).hasMessage("EXPIRED");
        verifyNoInteractions(f.tokens, f.repository);
    }

    @Test
    void pendingLogoutStateDependencyAndDurableNonceStoreFailuresAreUnavailable() throws Exception {
        Fixture f = new Fixture();
        AuthorizationContext original = f.entry().context();
        f.clock.advance(10);
        when(f.repository.isLogoutRecorded(anyString())).thenThrow(new IllegalStateException("synthetic logout state outage"));
        clearInvocations(f.tokens, f.repository);
        assertThatThrownBy(() -> f.refresh(original, 10))
                .isInstanceOf(AuthzException.class).hasMessage("AUTHORIZATION_UNAVAILABLE");
        verifyNoInteractions(f.tokens);
        verify(f.repository, never()).consumeNonce(anyString(), anyString(), anyString(), any(), any());
        doReturn(false).when(f.repository).isLogoutRecorded(anyString());
        when(f.repository.consumeNonce(anyString(), anyString(), anyString(), any(), any()))
                .thenThrow(new IllegalStateException("synthetic nonce store outage"));
        assertThatThrownBy(() -> f.refresh(original, 10))
                .isInstanceOf(AuthzException.class).hasMessage("AUTHORIZATION_UNAVAILABLE");
    }

    @Test
    void durableLogoutRecordBlocksResolveAndRefreshBeforeTokenParse() throws Exception {
        Fixture f = new Fixture();
        AuthorizationContext original = f.entry().context();
        f.clock.advance(10);
        String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(TOKEN.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        when(f.repository.isLogoutRecorded(digest)).thenReturn(true);
        clearInvocations(f.tokens, f.repository);
        assertThatThrownBy(() -> f.refresh(original, 10)).isInstanceOf(AuthzException.class).hasMessage("AUTHENTICATION_FAILED");
        assertThatThrownBy(() -> f.service.resolveRequestAuthorization(TOKEN, f.request, f.entryProof()))
                .isInstanceOf(AuthzException.class).hasMessage("AUTHENTICATION_FAILED");
        verifyNoInteractions(f.tokens);
        verify(f.repository, times(2)).isLogoutRecorded(digest);
        verify(f.repository, never()).snapshot(anyLong(), any());
        verify(f.repository, never()).consumeNonce(anyString(), anyString(), anyString(), any(), any());
    }

    private static AuthorizationSession.ResponseCorrelation correlation(AuthzResponse response) {
        var context = response.context();
        return new AuthorizationSession.ResponseCorrelation(context.requestId(), context.requestHash(), context.nonce());
    }

    private static RequestBinding requestCopy(RequestBinding original, String caller, String audience, String run,
                                              String session, String policy, String body) {
        return new RequestBinding(caller, audience, original.method(), original.originalPath(), original.targetPath(),
                original.query(), original.requestId(), run, session, body, policy, original.nonce(),
                original.issuedAtEpochSecond(), original.expiresAtEpochSecond());
    }

    private static AuthorizationContext contextCopy(AuthorizationContext original, String actor, long expiry, String signature) {
        return new AuthorizationContext(actor, original.permissionRevision(), original.credentialEpoch(), original.permissionHash(),
                original.allowedOperations(), original.audience(), original.requestId(), original.runId(), original.sessionId(),
                original.policyDigest(), original.requestHash(), original.nonce(), original.issuedAtEpochSecond(), expiry,
                original.runHardDeadlineEpochSecond(), original.algorithm(), original.keyId(), signature);
    }

    private static final class MutableClock extends Clock {
        private Instant now;
        MutableClock(long epochSecond) { this.now = Instant.ofEpochSecond(epochSecond); }
        void advance(long seconds) { now = now.plusSeconds(seconds); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private static String nonce(int value) {
        byte[] bytes = new byte[32];
        bytes[0] = (byte) value;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static final class Fixture {
        final long now = 1_800_000_000L;
        final MutableClock clock = new MutableClock(now);
        final KeyPair authority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        final KeyPair gateway = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        final KeyPair agent = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        final KeyPair interview = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        final AuthTokenService tokens = mock(AuthTokenService.class);
        final AuthorizationRepository repository = mock(AuthorizationRepository.class);
        final AuthAuthorizationProperties properties = new AuthAuthorizationProperties() {
            @Override public java.security.PrivateKey signingKey() { return authority.getPrivate(); }
        };
        final RequestBinding request = new RequestBinding("gateway", "agent-service", "POST", "/agent/chat", "/agent/chat",
                List.of(), "entry-1", "run-1", "session-1", HASH, HASH, nonce(1), now, now + 60);
        final AuthAuthorizationRpcServiceImpl service;

        Fixture() throws Exception {
            properties.setResponseKeyId("auth-key");
            properties.setResponsePublicKey(ServiceIdentityCrypto.encodePublicKey(authority.getPublic()));
            register("gateway-key", "gateway", gateway, Set.of("agent-service"));
            register("agent-key", "agent-service", agent, Set.of("agent-service", "interview-service"));
            register("interview-key", "interview-service", interview, Set.of("interview-service"));
            when(tokens.parse(TOKEN)).thenReturn(new AuthTokenService.TokenPrincipal(7, "access", now + 600));
            when(repository.snapshot(eq(7L), any())).thenReturn(Optional.of(new EffectivePermissionService.Snapshot(
                    7, 1, 1, "ACTIVE", false, 1, PERMISSIONS, null)));
            when(repository.currentVersion(7)).thenReturn(Optional.of(new AuthorizationRepository.UserVersion(7, 1, 1, "ACTIVE")));
            Set<String> consumed = new HashSet<>();
            when(repository.consumeNonce(anyString(), anyString(), anyString(), any(), any())).thenAnswer(invocation ->
                    consumed.add(invocation.getArgument(0) + ":" + invocation.getArgument(1) + ":" + invocation.getArgument(2)));
            service = new AuthAuthorizationRpcServiceImpl(tokens, repository, properties, clock);
        }

        void register(String kid, String service, KeyPair pair, Set<String> audiences) {
            var caller = new AuthAuthorizationProperties.TrustedCaller();
            caller.setService(service);
            caller.setPublicKey(ServiceIdentityCrypto.encodePublicKey(pair.getPublic()));
            caller.setOperations(service.equals("agent-service")
                    ? Set.of("RESOLVE_REQUEST_AUTHORIZATION", "VALIDATE_DELEGATION", "REFRESH_AUTHORIZATION")
                    : Set.of("RESOLVE_REQUEST_AUTHORIZATION", "VALIDATE_DELEGATION"));
            caller.setAudiences(audiences);
            caller.setPermissionCodes(Set.copyOf(PERMISSIONS));
            properties.getTrustedCallers().put(kid, caller);
        }

        CallerProof entryProof() {
            return AuthzSignature.sign(new CallerProof("gateway", "auth-service", AuthzRpcOperation.RESOLVE_REQUEST_AUTHORIZATION,
                    request.requestId(), AuthzCanonicalHash.resolveRequestHash(TOKEN, request), request.nonce(), now,
                    now + 60, AuthzContract.ALGORITHM, "gateway-key", null), gateway.getPrivate());
        }

        AuthzResponse entry() {
            return service.resolveRequestAuthorization(TOKEN, request, entryProof());
        }

        void version(long revision, long epoch, List<String> permissions, Long deadline, boolean admin) {
            doReturn(Optional.of(new EffectivePermissionService.Snapshot(
                    7, revision, epoch, "ACTIVE", admin, 1, permissions,
                    deadline == null ? null : Instant.ofEpochSecond(deadline)))).when(repository).snapshot(eq(7L), any());
            doReturn(Optional.of(new AuthorizationRepository.UserVersion(7, revision, epoch, "ACTIVE")))
                    .when(repository).currentVersion(7);
        }

        RequestBinding refreshBinding(AuthorizationContext original, int id) {
            long issuedAt = clock.instant().getEpochSecond();
            return new RequestBinding("agent-service", "agent-service", "POST", "/authz/refresh", "/authz/refresh",
                    List.of(), "refresh-" + id, original.runId(), original.sessionId(), HASH, original.policyDigest(),
                    nonce(id), issuedAt, Math.min(issuedAt + 60, original.expiresAtEpochSecond()));
        }

        CallerProof refreshProof(String token, AuthorizationContext original, RequestBinding binding) {
            return AuthzSignature.sign(new CallerProof(binding.callerService(), "auth-service", AuthzRpcOperation.REFRESH_AUTHORIZATION,
                    binding.requestId(), AuthzCanonicalHash.refreshRequestHash(token, original, binding), binding.nonce(),
                    binding.issuedAtEpochSecond(), binding.expiresAtEpochSecond(), AuthzContract.ALGORITHM, "agent-key", null), agent.getPrivate());
        }

        AuthzResponse refresh(AuthorizationContext original, int id) {
            RequestBinding binding = refreshBinding(original, id);
            return service.refreshAuthorization(TOKEN, original, binding, refreshProof(TOKEN, original, binding));
        }

        AuthzResponse delegate(AuthorizationContext parent, List<String> operations, int id) {
            long issuedAt = clock.instant().getEpochSecond();
            var binding = new DelegationBinding("agent-service", "interview-service", parent.actorId(), operations,
                    parent.runId(), "child-" + id, "delegation-" + id, HASH, parent.policyDigest(), nonce(id),
                    issuedAt, Math.min(issuedAt + 60, parent.expiresAtEpochSecond()));
            String hash = AuthzCanonicalHash.delegationRequestHash(parent, binding);
            var source = AuthzSignature.sign(new CallerProof("agent-service", "interview-service", AuthzRpcOperation.VALIDATE_DELEGATION,
                    binding.requestId(), hash, binding.nonce(), issuedAt, binding.expiresAtEpochSecond(),
                    AuthzContract.ALGORITHM, "agent-key", null), agent.getPrivate());
            var target = AuthzSignature.sign(new CallerProof("interview-service", "auth-service", AuthzRpcOperation.VALIDATE_DELEGATION,
                    binding.requestId(), hash, nonce(id + 100), issuedAt, binding.expiresAtEpochSecond(),
                    AuthzContract.ALGORITHM, "interview-key", null), interview.getPrivate());
            return service.validateDelegation(parent, binding, source, target);
        }

        AuthorizationSession session(AuthzResponse entry) {
            return AuthorizationSession.fromEntry(entry, entry.context().audience(), correlation(entry),
                    new AuthorizationCache(8, 100_000, Duration.ofMinutes(5), 8), authorityKeys(), clock);
        }

        Map<String, java.security.PublicKey> authorityKeys() {
            return Map.of("auth-key", authority.getPublic());
        }
    }
}
