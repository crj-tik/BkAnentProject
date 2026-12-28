package com.bkanent.listing.rag;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.authorization.ListingSigningBrokerPairClient;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.customer.ListingSigningIdentityClient;
import com.bkanent.common.rag.ListingSigningBuyerRequest;
import com.bkanent.common.rag.ListingSigningSellerRequest;
import com.bkanent.common.rpc.ListingSigningBuyerReceipt;
import com.bkanent.common.rpc.ListingSigningSellerReceipt;
import com.bkanent.common.rpc.ListingSigningIdentityReceipt;
import com.bkanent.common.rpc.ListingSigningCorrectionIdentityReceipt;
import com.bkanent.listing.controller.ListingSigningCollaborationController;
import com.bkanent.listing.controller.ListingSigningCollaborationCorrectionController;
import com.bkanent.listing.config.ListingSigningReturnScopeProperties;
import com.bkanent.listing.service.ListingSigningCollaborationCorrectionService;
import com.bkanent.listing.controller.ListingSigningCancellationController;
import com.bkanent.listing.controller.ListingSigningApprovalController;
import com.bkanent.listing.service.ListingSigningApprovalService;
import com.bkanent.listing.controller.ListingSigningCurrentVersionController;
import com.bkanent.listing.controller.ListingSigningRevisionController;
import com.bkanent.listing.config.ListingSigningCancellationScopeProperties;
import com.bkanent.listing.config.ListingSigningReviewScopeProperties;
import com.bkanent.listing.service.ListingSigningCancellationService;
import com.bkanent.listing.service.ListingSigningCurrentVersionService;
import com.bkanent.listing.service.ListingSigningPrecheckService;
import com.bkanent.listing.service.ListingSigningRegistrationService;
import com.bkanent.listing.service.ListingSigningReturnService;
import com.bkanent.listing.service.ListingSigningCollaborationService;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ListingSigningCollaborationHttpTest extends ListingRegistrationHttpFixture {
    private static final String PATH = "/listings/11/signing/collaborations";
    private static final List<String> INVITE = List.of(SigningBrokerPair.INVITE);
    private static final List<String> RECEIVE = List.of(SigningBrokerPair.RECEIVE);
    private static final List<String> CONFIRM = List.of(SigningBrokerPair.RECEIVE, ListingSigningBuyerRequest.OPERATION,
            ListingSigningBuyerRequest.CUSTOMER_OPERATION);
    private static final List<String> CONFIRM_SELLER = List.of(SigningBrokerPair.INVITE, ListingSigningSellerRequest.OPERATION,
            ListingSigningSellerRequest.CUSTOMER_OPERATION);
    private static final List<String> REGISTER = java.util.stream.Stream.concat(
            SigningRegistrationQualification.SELLER_OPERATIONS.stream(),
            java.util.stream.Stream.of(SigningRegistrationQualification.REGISTER)).toList();
    private static final List<String> PREPARE_CORRECTION = List.of(SigningBrokerPair.INVITE, SigningRegistrationQualification.PREPARE_CORRECTION);
    private static final List<String> BUYER_CORRECTION_READ = List.of(SigningBrokerPair.RECEIVE, SigningRegistrationQualification.READ_CORRECTION);
    private static final List<String> SELLER_CORRECTION_READ = List.of(SigningBrokerPair.INVITE, SigningRegistrationQualification.READ_CORRECTION);
    private static final List<String> BUYER_RECONFIRM = List.of(SigningBrokerPair.RECEIVE, SigningRegistrationQualification.READ_CORRECTION,
            SigningRegistrationQualification.CONFIRM_CORRECTION, SigningRegistrationQualification.IDENTITY);
    private static final List<String> SELLER_RECONFIRM = List.of(SigningBrokerPair.INVITE, SigningRegistrationQualification.READ_CORRECTION,
            SigningRegistrationQualification.CONFIRM_CORRECTION, SigningRegistrationQualification.IDENTITY);
    private final String signedAt = Instant.now().minusSeconds(30).truncatedTo(java.time.temporal.ChronoUnit.MILLIS).toString();
    private static final String PROOF = "11111111-1111-4111-8111-111111111111";
    private static final String SELLER_PROOF = "22222222-2222-4222-8222-222222222222";
    private final ListingSigningIdentityClient identity = mock(ListingSigningIdentityClient.class);
    private final ListingSigningBrokerPairClient pair = mock(ListingSigningBrokerPairClient.class);
    private MockMvc http;
    private ListingSigningCurrentVersionService versionsForAdoptedBuyer;
    private ListingSigningCollaborationService collaborationForDayStore;
    private ListingSigningCollaborationCorrectionService correctionsForDayStore;

    @BeforeEach
    void setupCollaboration() throws Exception {
        insert(11);
        insert(12);
        apply("20261209_listing_primary_signing");
        apply("20261209_listing_signing_cancellation");
        apply("20261209_listing_signing_revision");
        apply("20261209_listing_signing_approval");
        apply("20261209_listing_viewing_appointment");
        apply("20261209_listing_temporary_appointment");
        apply("20261214_listing_signing_appointment_disposition");
        apply("20261210_listing_signing_collaboration");
        apply("20261210_listing_signing_buyer_confirmation");
        apply("20261210_listing_signing_seller_confirmation");
        apply("20261210_listing_signing_collaboration_registration");
        apply("20261210_listing_signing_collaboration_correction");
        apply("20261210_listing_signing_collaboration_correction_confirm");
        jdbc.execute("ALTER TABLE listing_signing_registration ADD COLUMN registered_company_id BIGINT");
        setupPairAndIdentityProofs();
    }

    private void setupPairAndIdentityProofs() {
        http = endpoint(true);
        when(pair.check(any())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            var request = call.<SigningBrokerPair.Request>getArgument(0);
            long now = Instant.now().getEpochSecond();
            long actor = AuthzRequestScope.actorId();
            if ((request.sellerSide() ? actor == 123 && request.otherUserId() == 456
                    : actor == 456 && request.otherUserId() == 123)) {
                return new SigningBrokerPair.Receipt(101L, 41L, 42L, now + 20, "unused", "unused");
            }
            throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
        });
        when(identity.verifyBuyer(anyString(),anyLong(),anyLong(),any(),anyLong(),anyLong(),
                any(com.bkanent.common.rpc.ListingProjectEvidence.class))).thenAnswer(call -> {
            assertEquals(com.bkanent.listing.model.ListingPhysicalAddress.project(domain.getById(call.<Long>getArgument(1))),call.getArgument(6));
            return identity.verifyBuyer(call.getArgument(0),call.<Long>getArgument(1),call.<Long>getArgument(2),
                    call.getArgument(3),call.<Long>getArgument(4),call.<Long>getArgument(5));
        });
        when(identity.verifyBuyer(anyString(), anyLong(), anyLong(), any(), anyLong(), anyLong())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals(456, AuthzRequestScope.actorId());
            assertEquals(5L, call.<Long>getArgument(2));
            assertEquals(1L, call.<Long>getArgument(4));
            if (call.<Long>getArgument(5) != 902) throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            return buyerProof(3, 15);
        });
        when(identity.verifySeller(anyString(), anyLong(), anyLong(), any(), anyLong(), anyLong())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals(123, AuthzRequestScope.actorId());
            assertEquals(901L, call.<Long>getArgument(5));
            assertEquals(5L, call.<Long>getArgument(2));
            assertEquals(1L, call.<Long>getArgument(4));
            return sellerProof(4);
        });
    }

    JsonNode registerDualForTradeRehearsal(ListingSigningRegistrationTest fixture) throws Exception {
        return registerDualForTradeRehearsal(fixture,null);
    }
    JsonNode registerDualForTradeRehearsal(ListingSigningRegistrationTest fixture,com.bkanent.listing.service.ListingCommissionTerms terms) throws Exception {
        return registerDualForTradeRehearsal(fixture,terms,null);
    }
    JsonNode registerDualForTradeRehearsal(ListingSigningRegistrationTest fixture,com.bkanent.listing.service.ListingCommissionTerms terms,
        com.bkanent.listing.service.ListingSalesEventOutbox events) throws Exception {
        // 共用房源与交易库；走真实邀请、双边确认和登记接口，不手工补协作关联。
        jdbc = fixture.jdbc;
        tx = fixture.tx;
        domain = fixture.domain;
        json = fixture.json;
        authority = fixture.authority;
        apply("20261210_listing_signing_buyer_confirmation");
        apply("20261210_listing_signing_seller_confirmation");
        setupPairAndIdentityProofs();
        enableRegistrationProof();
        if(events!=null)org.springframework.test.util.ReflectionTestUtils.setField(collaborationForDayStore,"salesEvents",events);
        if(terms!=null){
            apply("20261215_listing_signing_collab_registration_day_store_origin");
            org.springframework.test.util.ReflectionTestUtils.setField(collaborationForDayStore,"commissionTerms",terms);
            var keys=java.security.KeyPairGenerator.getInstance("Ed25519");
            var svc=keys.generateKeyPair();var auth=keys.generateKeyPair();
            collaborationForDayStore.setCollaborationRegistrationDayStore(new com.bkanent.listing.service.ListingCollaborationRegistrationDayStoreProvenance(jdbc,
                    (t,b,d,c,pf)->{
                        var now=Instant.now();
                        return com.bkanent.common.authz.ListingCollaborationRegistrationDayStoreReceipt.issue(t,c,b,pf,123,101,41,
                                com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.businessDate(now),
                                new com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.Store(71,881,1881,9),
                                new com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.Store(72,882,8,4),
                                new com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.Store(81,983,1983,6),
                                new com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.Store(82,984,1984,7),
                                now,now.plusSeconds(5).getEpochSecond(),"receipt",auth.getPrivate());
                    },"listing",svc.getPrivate(),Map.of("receipt",auth.getPublic()),java.time.Clock.systemUTC()));
        }
        var path = readyToRegister(11, "live-trade-dual");
        var result = accepted(http.perform(register(path, 123, 41, 101, "live-trade-dual-register", true, "310.60",
                REGISTER, "2026-12-01T09:00:00Z")).andExpect(status().isOk()).andReturn());
        assertWriteCounts(1);
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_buyer_confirmation WHERE buyer_user_id=456"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_seller_confirmation WHERE seller_user_id=123"));
        return result;
    }

    @Test
    void hrScopeCapturesBothActualConfirmationsWithIndependentOriginalStores() throws Exception {
        var origin=com.bkanent.listing.service.ListingHrCollaborationOriginFixture.attach(jdbc,collaborationForDayStore);
        String buyer=confirmationPath(),seller=buyer.replace("buyer-confirmation","seller-confirmation");
        String id=buyer.substring(PATH.length()+1,buyer.lastIndexOf('/'));
        var buyerBody=json.writeValueAsBytes(Map.of("buyerProfileId",902,"expectedCollaborationVersion",1,"requestId","hr-buyer-signed"));
        var sellerBody=json.writeValueAsBytes(Map.of("expectedCollaborationVersion",1,"requestId","hr-seller-signed"));
        var buyerIds=Map.of("BROKER",42L,"COMPANY",101L,"STORE",9L,"ORG_STORE",882L);
        var sellerIds=Map.of("BROKER",41L,"COMPANY",101L,"STORE",8L,"ORG_STORE",881L);
        assertEquals(0,value("SELECT COUNT(*) FROM listing_hr_collaboration_side"));
        http.perform(signedAs(buyerBody,CONFIRM,buyerIds,buyer,false,"456",HttpMethod.POST)).andExpect(status().isOk());
        assertNull(origin.observe(id,456,882)); // 单方确认不代表对方的答复或原店。
        assertEquals(1,value("SELECT COUNT(*) FROM listing_hr_collaboration_side"));
        http.perform(signedAs(sellerBody,CONFIRM_SELLER,sellerIds,seller,false,"123",HttpMethod.POST)).andExpect(status().isOk());
        var buyerCut=origin.observe(id,456,882);var sellerCut=origin.observe(id,123,881);
        assertNotNull(buyerCut);assertNotNull(sellerCut);assertNotEquals(sellerCut,buyerCut);
        assertNull(origin.observe(id,456,881));assertNull(origin.observe(id,123,882));assertNull(origin.observe(id,457,882));
        var changedStore=Map.of("BROKER",42L,"COMPANY",101L,"STORE",10L,"ORG_STORE",883L);
        http.perform(signedAs(buyerBody,CONFIRM,changedStore,buyer,false,"456",HttpMethod.POST)).andExpect(status().isOk());
        assertEquals(buyerCut,origin.observe(id,456,882));assertEquals(sellerCut,origin.observe(id,123,881));
        assertNull(origin.observe(id,456,883));
        assertEquals(List.of(881L,882L),jdbc.queryForList("SELECT original_store FROM listing_hr_collaboration_side ORDER BY original_store",Long.class));
        assertEquals(456,value("SELECT buyer_user_id FROM listing_signing_buyer_confirmation"));
        assertEquals(123,value("SELECT seller_user_id FROM listing_signing_seller_confirmation"));
        assertWriteCounts(0);
        assertNull(origin.expired(id,456,882));
        System.out.println("HR_LISTING_BOTH_REAL_SIGNED_CONFIRMED_STORES_INDEPENDENT_NO_PRIMARY_OR_OTHER_PARTY_CHANGE_OK");
    }

    @Test
    void effectiveHrBuyerConfirmsOnlyAsHimselfThroughOriginalRouteWithoutExtendingOldDeadline() throws Exception {
        var fixture=com.bkanent.listing.service.ListingHrCollaborationOriginFixture.attach(jdbc,collaborationForDayStore);
        String buyer=confirmationPath(),seller=buyer.replace("buyer-confirmation","seller-confirmation");
        String id=buyer.substring(PATH.length()+1,buyer.lastIndexOf('/'));
        var buyerBody=json.writeValueAsBytes(Map.of("buyerProfileId",902,"expectedCollaborationVersion",1,"requestId","hr-buy-old"));
        var sellerBody=json.writeValueAsBytes(Map.of("expectedCollaborationVersion",1,"requestId","hr-sell-old"));
        var oldBuyer=Map.of("BROKER",42L,"COMPANY",101L,"STORE",9L,"ORG_STORE",882L);
        var oldSeller=Map.of("BROKER",41L,"COMPANY",101L,"STORE",8L,"ORG_STORE",881L);
        http.perform(signedAs(buyerBody,CONFIRM,oldBuyer,buyer,false,"456",HttpMethod.POST)).andExpect(status().isOk());
        http.perform(signedAs(sellerBody,CONFIRM_SELLER,oldSeller,seller,false,"123",HttpMethod.POST)).andExpect(status().isOk());
        var sellerHistory=jdbc.queryForList("SELECT * FROM listing_signing_seller_confirmation");
        var buyerHistory=jdbc.queryForList("SELECT * FROM listing_signing_buyer_confirmation");
        var control=fixture.prepareBuyer(collaborationForDayStore,id,versionsForAdoptedBuyer,correctionsForDayStore);
        doAnswer(call->{
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            var p=call.<SigningBrokerPair.Request>getArgument(0);
            assertFalse(p.sellerSide());assertEquals(123,p.otherUserId());
            assertEquals(457,AuthzRequestScope.actorId());
            return new SigningBrokerPair.Receipt(101L,41L,43L,Instant.now().getEpochSecond()+20,"fixture","fixture-pair-valid");
        }).when(pair).check(any());
        doAnswer(call->{
            assertEquals(457,AuthzRequestScope.actorId());assertEquals(902L,call.<Long>getArgument(5));return buyerProof(17,20);
        }).when(identity).verifyBuyer(anyString(),anyLong(),anyLong(),any(),anyLong(),anyLong());
        var next=Map.of("BROKER",43L,"COMPANY",101L,"STORE",9L,"ORG_STORE",882L);
        var nextBody=json.writeValueAsBytes(Map.of("buyerProfileId",902,"expectedCollaborationVersion",1,"requestId","actual-new-buyer"));
        http.perform(signedAs(nextBody,CONFIRM,next,buyer,false,"457",HttpMethod.POST)).andExpect(status().isConflict());
        control.complete().set(true);
        http.perform(signedAs(buyerBody,CONFIRM,oldBuyer,buyer,false,"456",HttpMethod.POST)).andExpect(status().isForbidden());
        http.perform(signedAs(nextBody,CONFIRM,Map.of("BROKER",43L,"COMPANY",101L,"ORG_STORE",883L),buyer,false,"457",HttpMethod.POST))
            .andExpect(status().isForbidden());
        var done=accepted(http.perform(signedAs(nextBody,CONFIRM,next,buyer,false,"457",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        assertEquals("BUYER_CONFIRMED",done.path("status").asText());
        assertEquals(done,accepted(http.perform(signedAs(nextBody,CONFIRM,next,buyer,false,"457",HttpMethod.POST)).andExpect(status().isOk()).andReturn()));
        assertEquals(457,value("SELECT actual_actor FROM listing_hr_collaboration_buyer_decision"));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_hr_collaboration_buyer_decision"));
        assertEquals(control.deadline(),value("SELECT expires_ms FROM listing_signing_collaboration"));
        assertEquals(control.deadline(),value("SELECT deadline_ms FROM listing_hr_collaboration_buyer_handler"));
        var currentStore=new java.util.concurrent.atomic.AtomicBoolean(false);
        doAnswer(inv->{
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals(123,AuthzRequestScope.actorId());
            var request=inv.<SigningRegistrationQualification.Request>getArgument(0);
            assertEquals(457,request.buyerUserId());assertEquals(882,request.hrBuyerScope().originalStore());
            assertEquals(17,request.buyer().identityRevision());assertEquals(4,request.seller().identityRevision());
            assertEquals(1,value("SELECT COUNT(*) FROM listing_hr_collaboration_buyer_decision"));
            if(!currentStore.get())throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            var g=qualificationGrant();var r=g.receipt();
            return new SigningRegistrationQualification.Grant(g.proof(),
                    new SigningBrokerPair.Receipt(101,41,43,r.expiresAtEpochSecond(),r.keyId(),r.signature()));
        }).when(pair).checkRegistration(any());
        doAnswer(inv->{
            assertEquals(457,inv.<SigningRegistrationQualification.Request>getArgument(0).buyerUserId());
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return Instant.now().getEpochSecond()+15;
        }).when(identity).verifyRegistrationQualification(any(),any());
        var path=buyer.replace("buyer-confirmation","registration");
        http.perform(register(path,123,41,101,"hr-final-registration",true,"310.60",REGISTER)).andExpect(status().isForbidden());
        assertWriteCounts(0);
        currentStore.set(true);
        var formal=accepted(http.perform(register(path,123,41,101,"hr-final-registration",true,"310.60",REGISTER)).andExpect(status().isOk()).andReturn());
        assertEquals(formal,accepted(http.perform(register(path,123,41,101,"hr-final-registration",true,"310.60",REGISTER)).andExpect(status().isOk()).andReturn()));
        assertEquals(457,value("SELECT actual_buyer FROM listing_hr_collaboration_registration_buyer"));
        assertEquals(123,value("SELECT actor_user_id FROM listing_signing_registration"));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_hr_collaboration_registration_buyer"));
        var one="/listings/11/signing/registrations/"+formal.path("signingId").asText();
        http.perform(read(one,457,43,101,List.of(ListingSigningCurrentVersionService.REVIEW_READ),true)).andExpect(status().isForbidden());
        http.perform(read(one,458,44,101,List.of(ListingSigningCurrentVersionService.REVIEW_READ),false)).andExpect(status().isOk());
        control.clock().set(Instant.ofEpochMilli(control.deadline()));
        http.perform(signedAs(nextBody,CONFIRM,next,buyer,false,"457",HttpMethod.POST)).andExpect(status().isUnauthorized());
        assertEquals(sellerHistory,jdbc.queryForList("SELECT * FROM listing_signing_seller_confirmation"));
        assertEquals(buyerHistory,jdbc.queryForList("SELECT * FROM listing_signing_buyer_confirmation"));
        assertWriteCounts(1);
        System.out.println("HR_LISTING_ACTUAL_BUYER_SUCCESSOR_SIGNED_REGISTRATION_AND_REVIEWER_SEPARATION_ORIGINAL_TWO_RECEIPTS_UNCHANGED_OK");
    }

    @Test
    void nativeVacantHrScopeFencesExactBothPartyInvitationWithoutCreatingPrimary() throws Exception {
        var shop=new java.util.concurrent.atomic.AtomicLong(881);
        doAnswer(call->{
            var request=call.<SigningBrokerPair.Request>getArgument(0);
            assertTrue(request.storeForInvite());assertTrue(request.sellerSide());assertEquals(456,request.otherUserId());
            return new SigningBrokerPair.Receipt(101,41,42,Instant.now().getEpochSecond()+10,"fixture","auth-fixture-pair-store",shop.get());
        }).when(pair).check(any());
        var seller=Map.of("BROKER",41L,"COMPANY",101L,"STORE",8L,"ORG_STORE",887L);
        var bytes=body("same-case-invitation",456,5);
        var c=com.bkanent.listing.service.ListingHrVacancyFixture.prepare(jdbc,collaborationForDayStore,()->{
            http.perform(signedAs(bytes,INVITE,seller,PATH,false,"123",HttpMethod.POST)).andExpect(status().isConflict());
            assertEquals(0,value("SELECT COUNT(*) FROM listing_signing_collaboration"));
            assertEquals(0,value("SELECT COUNT(*) FROM listing_hr_scope_admission"));
            assertEquals(0,value("SELECT COUNT(*) FROM listing_hr_vacant_receipt"));
        });
        http.perform(signedAs(bytes,INVITE,seller,PATH,false,"123",HttpMethod.POST)).andExpect(status().isConflict());
        assertEquals(0,value("SELECT COUNT(*) FROM listing_signing_collaboration"));
        assertEquals(0,value("SELECT COUNT(*) FROM listing_hr_scope_admission"));
        shop.set(882);
        var written=accepted(http.perform(signedAs(bytes,INVITE,seller,PATH,false,"123",HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        assertEquals(written,accepted(http.perform(signedAs(bytes,INVITE,seller,PATH,false,"123",HttpMethod.POST)).andExpect(status().isOk()).andReturn()));
        assertEquals(2,value("SELECT COUNT(*) FROM listing_hr_scope_admission"));
        assertEquals(882,value("SELECT original_store FROM listing_hr_scope_admission WHERE kind='COLLAB_BUYER'"));
        assertEquals(887,value("SELECT original_store FROM listing_hr_scope_admission WHERE kind='COLLAB_SELLER'"));
        assertEquals(c.inquire().nonce(),c.rpc().source(c.inquire()).nonce());
        var applied=c.rpc().apply(c.effect());
        var order=c.effect();
        applied.verify(com.bkanent.common.authz.HrHandoffCompletionEvidence.Domain.LISTING,
                com.bkanent.common.authz.HrHandoffCompletionEvidence.Effect.EFFECTIVE,order.target(),order.approved(),order.source(),order.nonce(),
                c.listing(),c.clock().instant());
        assertEquals(applied.receiptId(),c.rpc().apply(order).receiptId());
        assertEquals(1,value("SELECT COUNT(*) FROM listing_hr_vacant_receipt WHERE effect_digest IS NOT NULL"));
        assertWriteCounts(0);
        c.release().set(true);shop.set(881);
        var enabled=body("after-central-release",456,5);
        http.perform(signedAs(enabled,INVITE,seller,PATH,false,"123",HttpMethod.POST)).andExpect(status().isOk());
        assertEquals(0,value("SELECT COUNT(*) FROM listing_hr_scope_reservation"));
        assertThrows(AuthzException.class,()->c.rpc().source(c.inquire()));
        assertEquals(applied.receiptId(),c.rpc().apply(order).receiptId());
        assertWriteCounts(0);
        System.out.println("HR_LISTING_SIX_NATIVE_FAMILIES_VACANCY_REAL_SIGNED_INVITE_SCOPED_PREPARE_AND_EFFECT_NO_PRIMARY_OK");
    }

    @Test
    void exactInviteeAndSellerReadTheSameMinimalRecordWithoutSigningOrChangingTheSeller() throws Exception {
        var created = accepted(http.perform(invite("first", 456, 5)).andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertKeys(created, "collaborationId", "listingId", "listingVersion", "collaborationVersion", "createdAt", "expiresAt", "status");
        var path = PATH + "/" + created.path("collaborationId").asText();
        assertEquals("AWAITING_CONFIRMATIONS", created.path("status").asText());
        assertEquals(1, created.path("collaborationVersion").asInt());
        assertEquals(created, accepted(http.perform(invite("first", 456, 5)).andReturn()));
        assertEquals(created, accepted(http.perform(read(path, 123, 41, 101, INVITE, false)).andReturn()));
        assertEquals(created, accepted(http.perform(read(path, 456, 42, 101, RECEIVE, false)).andReturn()));
        http.perform(read(path, 457, 43, 101, RECEIVE, true)).andExpect(status().isForbidden());
        http.perform(read(path, 456, 42, 102, RECEIVE, false)).andExpect(status().isForbidden());
        http.perform(read(path, 456, 42, 101, List.of(), false)).andExpect(status().isForbidden());
        http.perform(read(path.replace("/11/", "/12/"), 456, 42, 101, RECEIVE, false)).andExpect(status().isForbidden());
        verify(pair, times(4)).check(any());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_collaboration"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_primary_hold"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_registration"));
        assertEquals(901, value("SELECT owner_customer_id FROM listing_info WHERE id=11"));
    }

    @Test
    void wrongStaffDisabledFeatureAndOtherCompanyDoNotCreateRows() throws Exception {
        endpoint(false).perform(invite("disabled", 456, 5)).andExpect(status().isForbidden());
        http.perform(invite("self", 123, 5)).andExpect(status().isForbidden());
        http.perform(signedAs(body("not-owner", 456, 5), INVITE, ids(77, 101), PATH, true,
                "778", HttpMethod.POST)).andExpect(status().isForbidden());
        verifyNoInteractions(pair);
        http.perform(invite("cross-company", 457, 5)).andExpect(status().isForbidden());
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_collaboration"));
    }

    @Test
    void oldVersionExpiredInvitationAndReassignedListingCannotBeReused() throws Exception {
        var created = accepted(http.perform(invite("first", 456, 5)).andReturn());
        var path = PATH + "/" + created.path("collaborationId").asText();
        jdbc.update("UPDATE listing_info SET version=6 WHERE id=11");
        http.perform(read(path, 456, 42, 101, RECEIVE, false)).andExpect(status().isConflict());
        http.perform(invite("first", 456, 5)).andExpect(status().isConflict());
        http.perform(invite("first", 456, 6)).andExpect(status().isConflict());
        jdbc.update("UPDATE listing_info SET owner_user_id=777 WHERE id=11");
        http.perform(invite("reassigned", 456, 6)).andExpect(status().isForbidden());
        jdbc.update("UPDATE listing_signing_collaboration SET created_ms=1, expires_ms=2");
        http.perform(read(path, 456, 42, 101, RECEIVE, false)).andExpect(status().isUnauthorized());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_collaboration"));
    }

    @Test
    void concurrentSameRequestHasOneRecordAndAChangeDuringAuthorityLookupCannotWrite() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            var left = pool.submit(() -> accepted(http.perform(invite("parallel", 456, 5)).andReturn()));
            var right = pool.submit(() -> accepted(http.perform(invite("parallel", 456, 5)).andReturn()));
            assertEquals(left.get(15, TimeUnit.SECONDS), right.get(15, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        doAnswer(call -> {
            jdbc.update("UPDATE listing_info SET version=6 WHERE id=11");
            return new SigningBrokerPair.Receipt(101L, 41L, 42L, Instant.now().getEpochSecond() + 20, "unused", "unused");
        }).when(pair).check(any());
        http.perform(invite("during-lookup", 456, 5)).andExpect(status().isConflict());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_collaboration"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_primary_hold"));
    }

    @Test
    void buyerConfirmsOnlyOwnProfileAndPrivateProofIsNotReturnedOrShared() throws Exception {
        var path = confirmationPath();
        http.perform(confirm(path, 123, 41, 101, 902, 1, "seller", CONFIRM)).andExpect(status().isForbidden());
        http.perform(confirm(path, 457, 43, 101, 902, 1, "same-store", CONFIRM)).andExpect(status().isForbidden());
        http.perform(confirm(path, 456, 42, 102, 902, 1, "cross-company", CONFIRM)).andExpect(status().isForbidden());
        http.perform(confirm(path, 456, 42, 101, 902, 1, "read-only", RECEIVE)).andExpect(status().isForbidden());
        http.perform(confirm(path, 456, 42, 101, 902, 2, "wrong-version", CONFIRM)).andExpect(status().isConflict());
        http.perform(confirm(path, 456, 42, 101, 901, 1, "seller-archive", CONFIRM)).andExpect(status().isForbidden());
        assertEquals("BUYER_AWAITING_CONFIRMATION", accepted(http.perform(read(path, 456, 42, 101, CONFIRM, false))
                .andReturn()).path("status").asText());
        verifyNoInteractions(identity);
        http.perform(confirm(path, 456, 42, 101, 903, 1, "other-archive", CONFIRM)).andExpect(status().isForbidden());
        var own = confirm(path, 456, 42, 101, 902, 1, "valid", CONFIRM);
        var result = accepted(http.perform(own).andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertKeys(result, "collaborationId", "listingId", "collaborationVersion", "status", "confirmedAt");
        assertEquals("BUYER_CONFIRMED", result.path("status").asText());
        assertFalse(result.toString().contains(PROOF));
        assertEquals(result, accepted(http.perform(read(path, 456, 42, 101, CONFIRM, false)).andReturn()));
        http.perform(read(path, 123, 41, 101, CONFIRM, false)).andExpect(status().isForbidden());
        assertEquals(result, accepted(http.perform(confirm(path, 456, 42, 101, 902, 1, "valid", CONFIRM)).andReturn()));
        http.perform(confirm(path, 456, 42, 101, 902, 1, "different-command", CONFIRM)).andExpect(status().isConflict());
        var sellerPath = path.replace("/buyer-confirmation", "");
        assertEquals("AWAITING_CONFIRMATIONS", accepted(http.perform(read(sellerPath, 123, 41, 101, INVITE, false))
                .andReturn()).path("status").asText());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_buyer_confirmation"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_registration"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_primary_hold"));
    }

    @Test
    void revokedExpiredChangedProofOrListingNeverReturnsAnOldConfirmationAsCurrent() throws Exception {
        var path = confirmationPath();
        var begin = confirm(path, 456, 42, 101, 902, 1, "valid", CONFIRM);
        accepted(http.perform(begin).andReturn());
        doReturn(buyerProof(4, 15)).when(identity).verifyBuyer(anyString(), anyLong(), anyLong(), any(), anyLong(), anyLong());
        http.perform(read(path, 456, 42, 101, CONFIRM, false)).andExpect(status().isConflict());
        http.perform(confirm(path, 456, 42, 101, 902, 1, "valid", CONFIRM)).andExpect(status().isConflict());
        doReturn(buyerProof(3, -1)).when(identity).verifyBuyer(anyString(), anyLong(), anyLong(), any(), anyLong(), anyLong());
        http.perform(confirm(path, 456, 42, 101, 902, 1, "valid", CONFIRM)).andExpect(status().isUnauthorized());
        doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(pair).check(any());
        http.perform(confirm(path, 456, 42, 101, 902, 1, "valid", CONFIRM)).andExpect(status().isForbidden());
        jdbc.update("UPDATE listing_info SET version=6 WHERE id=11");
        http.perform(confirm(path, 456, 42, 101, 902, 1, "valid", CONFIRM)).andExpect(status().isConflict());
        jdbc.update("UPDATE listing_signing_collaboration SET created_ms=1, expires_ms=2");
        http.perform(confirm(path, 456, 42, 101, 902, 1, "valid", CONFIRM)).andExpect(status().isUnauthorized());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_buyer_confirmation"));
    }

    @Test
    void concurrentConfirmationReplaysAndARebindDuringCustomerProofCannotWrite() throws Exception {
        var path = confirmationPath();
        var pool = Executors.newFixedThreadPool(2);
        try {
            var left = pool.submit(() -> accepted(http.perform(confirm(path, 456, 42, 101, 902, 1, "parallel", CONFIRM)).andReturn()));
            var right = pool.submit(() -> accepted(http.perform(confirm(path, 456, 42, 101, 902, 1, "parallel", CONFIRM)).andReturn()));
            assertEquals(left.get(15, TimeUnit.SECONDS), right.get(15, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        var second = pathFor("next-invite");
        http.perform(confirm(second, 456, 42, 101, 902, 1, "parallel", CONFIRM)).andExpect(status().isConflict());
        doAnswer(call -> {
            jdbc.update("UPDATE listing_info SET owner_customer_id=999,version=6 WHERE id=11");
            return buyerProof(3, 15);
        }).when(identity).verifyBuyer(anyString(), anyLong(), anyLong(), any(), anyLong(), anyLong());
        http.perform(confirm(second, 456, 42, 101, 902, 1, "after-rebind", CONFIRM)).andExpect(status().isConflict());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_buyer_confirmation"));
    }

    @Test
    void sellerIndependentlyConfirmsOnlyTheCurrentListingOwnerAndBothSidesReadOnlyTheirOwnReceipt() throws Exception {
        String buyer = confirmationPath();
        var path = buyer.replace("buyer-confirmation", "seller-confirmation");
        assertEquals("SELLER_AWAITING_CONFIRMATION", accepted(http.perform(read(path, 123, 41, 101, CONFIRM_SELLER, false))
                .andReturn()).path("status").asText());
        http.perform(sell(path, 456, 42, 101, 1, "buyer-not-seller", CONFIRM_SELLER)).andExpect(status().isForbidden());
        http.perform(sell(path, 457, 43, 101, 1, "third-not-seller", CONFIRM_SELLER)).andExpect(status().isForbidden());
        http.perform(sell(path, 123, 41, 102, 1, "wrong-company", CONFIRM_SELLER)).andExpect(status().isForbidden());
        http.perform(sell(path, 123, 41, 101, 1, "no-write", INVITE)).andExpect(status().isForbidden());
        http.perform(sell(path, 123, 41, 101, 2, "version-conflict", CONFIRM_SELLER)).andExpect(status().isConflict());
        http.perform(signedAs(json.writeValueAsBytes(Map.of("expectedCollaborationVersion", 1, "requestId", "injected",
                "sellerProfileId", 903)), CONFIRM_SELLER, ids(41, 101), path, false, "123", HttpMethod.POST))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(identity);
        var result = accepted(http.perform(sell(path, 123, 41, 101, 1, "seller-one", CONFIRM_SELLER))
                .andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertKeys(result, "collaborationId", "listingId", "collaborationVersion", "status", "confirmedAt");
        assertEquals("SELLER_CONFIRMED", result.path("status").asText());
        assertFalse(result.toString().contains(PROOF));
        verify(identity).verifySeller(eq("seller-one"), eq(11L), eq(5L), any(), eq(1L), eq(901L));
        verify(identity, never()).verifyBuyer(anyString(), anyLong(), anyLong(), any(), anyLong(), anyLong());
        http.perform(read(path, 456, 42, 101, CONFIRM_SELLER, false)).andExpect(status().isForbidden());
        http.perform(read(buyer, 123, 41, 101, CONFIRM, false)).andExpect(status().isForbidden());
        assertEquals(result, accepted(http.perform(read(path, 123, 41, 101, CONFIRM_SELLER, false)).andReturn()));
        assertEquals(result, accepted(http.perform(sell(path, 123, 41, 101, 1, "seller-one", CONFIRM_SELLER)).andReturn()));
        http.perform(sell(path, 123, 41, 101, 1, "seller-two", CONFIRM_SELLER)).andExpect(status().isConflict());
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_buyer_confirmation"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_seller_confirmation"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_primary_hold"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_registration"));
    }

    @Test
    void sellerConfirmationRejectsReassignmentProofChangeAndConcurrentReplayWritesOnce() throws Exception {
        var path = confirmationPath().replace("buyer-confirmation", "seller-confirmation");
        var pool = Executors.newFixedThreadPool(2);
        try {
            var left = pool.submit(() -> accepted(http.perform(sell(path, 123, 41, 101, 1, "parallel", CONFIRM_SELLER)).andReturn()));
            var right = pool.submit(() -> accepted(http.perform(sell(path, 123, 41, 101, 1, "parallel", CONFIRM_SELLER)).andReturn()));
            assertEquals(left.get(15, TimeUnit.SECONDS), right.get(15, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        doReturn(sellerProof(5)).when(identity).verifySeller(anyString(), anyLong(), anyLong(), any(), anyLong(), anyLong());
        http.perform(read(path, 123, 41, 101, CONFIRM_SELLER, false)).andExpect(status().isConflict());
        http.perform(sell(path, 123, 41, 101, 1, "parallel", CONFIRM_SELLER)).andExpect(status().isConflict());
        doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(pair).check(any());
        http.perform(read(path, 123, 41, 101, CONFIRM_SELLER, false)).andExpect(status().isForbidden());
        doReturn(new SigningBrokerPair.Receipt(101L, 41L, 42L, Instant.now().getEpochSecond() + 60, "unused", "unused"))
                .when(pair).check(any());
        var second = pathFor("second-seller-invite").replace("buyer-confirmation", "seller-confirmation");
        doAnswer(call -> {
            jdbc.update("UPDATE listing_info SET version=6,owner_customer_id=999 WHERE id=11");
            return sellerProof(4);
        }).when(identity).verifySeller(anyString(), anyLong(), anyLong(), any(), anyLong(), anyLong());
        http.perform(sell(second, 123, 41, 101, 1, "changed", CONFIRM_SELLER)).andExpect(status().isConflict());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_seller_confirmation"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_primary_hold"));
    }

    private MockHttpServletRequestBuilder sell(String path, long user, long broker, long company, long version,
                                               String id, List<String> ops) throws Exception {
        return signedAs(json.writeValueAsBytes(Map.of("expectedCollaborationVersion", version, "requestId", id)),
                ops, ids(broker, company), path, false, Long.toString(user), HttpMethod.POST);
    }

    private static ListingSigningSellerReceipt sellerProof(long revision) {
        return new ListingSigningSellerReceipt(1, "rpc-seller", "c".repeat(64), Instant.now().plusSeconds(15).getEpochSecond(),
                new ListingSigningIdentityReceipt.Party(901, SELLER_PROOF, revision));
    }

    @Test
    void registrationQualificationIsPrivateToCurrentSellerAndRechecksBothFrozenFactsWithoutHoldingSlot() throws Exception {
        var buyerPath = confirmationPath();
        var checkPath = buyerPath.replace("buyer-confirmation", "registration-qualification");
        http.perform(qualify(checkPath, 123, 41, 101, 1, SigningRegistrationQualification.SELLER_OPERATIONS))
                .andExpect(status().isConflict());
        var buyer = accepted(http.perform(confirm(buyerPath, 456, 42, 101, 902, 1, "confirmed-buyer", CONFIRM)).andReturn());
        http.perform(qualify(checkPath, 123, 41, 101, 1, SigningRegistrationQualification.SELLER_OPERATIONS))
                .andExpect(status().isConflict());
        var sellerPath = buyerPath.replace("buyer-confirmation", "seller-confirmation");
        var seller = accepted(http.perform(sell(sellerPath, 123, 41, 101, 1, "confirmed-seller", CONFIRM_SELLER)).andReturn());
        http.perform(qualify(checkPath, 456, 42, 101, 1, SigningRegistrationQualification.SELLER_OPERATIONS))
                .andExpect(status().isForbidden());
        http.perform(qualify(checkPath, 457, 43, 101, 1, SigningRegistrationQualification.SELLER_OPERATIONS))
                .andExpect(status().isForbidden());
        http.perform(qualify(checkPath, 123, 41, 101, 1, CONFIRM_SELLER)).andExpect(status().isForbidden());
        http.perform(qualify(checkPath, 123, 41, 101, 2, SigningRegistrationQualification.SELLER_OPERATIONS))
                .andExpect(status().isConflict());
        verify(pair, never()).checkRegistration(any());
        when(pair.checkRegistration(any())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            var request = call.<SigningRegistrationQualification.Request>getArgument(0);
            assertEquals(11, request.listingId());
            assertEquals(5, request.listingVersion());
            assertEquals(456, request.buyerUserId());
            assertEquals(seller.path("collaborationId").asText(), request.collaborationId());
            assertEquals(new SigningRegistrationQualification.PartyFact(901, SELLER_PROOF, 4), request.seller());
            assertEquals(new SigningRegistrationQualification.PartyFact(902, PROOF, 3), request.buyer());
            return qualificationGrant();
        });
        when(identity.verifyRegistrationQualification(any(), any())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return Instant.now().getEpochSecond()+10;
        });
        var qualified = accepted(http.perform(qualify(checkPath, 123, 41, 101, 1, SigningRegistrationQualification.SELLER_OPERATIONS))
                .andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertKeys(qualified, "collaborationId", "listingId", "collaborationVersion", "status", "commissionRateReady", "commissionRatePlanHash");
        assertTrue(qualified.path("commissionRateReady").asBoolean());
        assertTrue(qualified.path("commissionRatePlanHash").isNull());
        assertEquals("QUALIFICATIONS_RECHECKED", qualified.path("status").asText());
        assertEquals(buyer, accepted(http.perform(read(buyerPath, 456, 42, 101, CONFIRM, false)).andReturn()));
        assertEquals(seller, accepted(http.perform(read(sellerPath, 123, 41, 101, CONFIRM_SELLER, false)).andReturn()));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_registration"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_primary_hold"));
    }

    @Test
    void registrationQualificationRejectsLiveRevocationExpiredResponseAndRebindWhileChecking() throws Exception {
        var buyerPath = confirmationPath();
        var checkPath = buyerPath.replace("buyer-confirmation", "registration-qualification");
        accepted(http.perform(confirm(buyerPath, 456, 42, 101, 902, 1, "confirmed-buyer", CONFIRM)).andReturn());
        accepted(http.perform(sell(buyerPath.replace("buyer-confirmation", "seller-confirmation"),
                123, 41, 101, 1, "confirmed-seller", CONFIRM_SELLER)).andReturn());
        var ops = SigningRegistrationQualification.SELLER_OPERATIONS;
        when(pair.checkRegistration(any())).thenThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED));
        http.perform(qualify(checkPath, 123, 41, 101, 1, ops)).andExpect(status().isForbidden());
        verify(identity, never()).verifyRegistrationQualification(any(), any());
        doAnswer(call -> qualificationGrant()).when(pair).checkRegistration(any());
        when(identity.verifyRegistrationQualification(any(), any())).thenThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED));
        http.perform(qualify(checkPath, 123, 41, 101, 1, ops)).andExpect(status().isForbidden());
        doAnswer(call -> Instant.now().getEpochSecond()-1).when(identity).verifyRegistrationQualification(any(), any());
        http.perform(qualify(checkPath, 123, 41, 101, 1, ops)).andExpect(status().isUnauthorized());
        doAnswer(call -> {
            jdbc.update("UPDATE listing_info SET version=6,owner_customer_id=999 WHERE id=11");
            return Instant.now().getEpochSecond()+10;
        }).when(identity).verifyRegistrationQualification(any(), any());
        http.perform(qualify(checkPath, 123, 41, 101, 1, ops)).andExpect(status().isConflict());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_buyer_confirmation"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_seller_confirmation"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_primary_hold"));
    }

    @Test
    void ownedDualRegistrationFreezesSellerDayAndRollsBackBothBoundConfirmationsStayUnchanged() throws Exception {
        apply("20261215_listing_signing_collab_registration_day_store_origin");
        apply("20261228_listing_commission_terms");
        var timing=new CommissionDayTicketTiming();
        var terms=new com.bkanent.listing.service.ListingCommissionTerms(timing.commissionJdbc(jdbc));
        org.springframework.test.util.ReflectionTestUtils.setField(terms,"freezeEnabled",true);
        org.springframework.test.util.ReflectionTestUtils.setField(collaborationForDayStore,"commissionTerms",terms);
        var path = readyToRegister(11, "day-primary");
        enableRegistrationProof();
        var issuer = new java.util.concurrent.atomic.AtomicInteger();
        var svc = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var auth = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        collaborationForDayStore.setCollaborationRegistrationDayStore(
                new com.bkanent.listing.service.ListingCollaborationRegistrationDayStoreProvenance(jdbc,
                        (target, binding, digest, context, proof) -> {
                            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                            assertTrue(path.contains(target.collaboration().toString()));
                            assertEquals(1, target.collaborationVersion());
                            assertEquals(5, target.version());
                            assertEquals("123", context.context().actorId());
                            issuer.incrementAndGet();
                            var now = Instant.now();
                            return com.bkanent.common.authz.ListingCollaborationRegistrationDayStoreReceipt.issue(target,
                                    context, binding, proof, 123, 101, 41,
                                    com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.businessDate(now),
                                    new com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.Store(71, 881, 1881, 9),
                                    new com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.Store(72, 882, 8, 4),
                                    new com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.Store(81, 983, 1983, 6),
                                    new com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.Store(82, 984, 1984, 7),
                                    now, now.plusSeconds(5).getEpochSecond(), "receipt", auth.getPrivate());
                        }, "listing", svc.getPrivate(), Map.of("receipt", auth.getPublic()), timing.clock));
        http.perform(register(path, 456, 42, 101, "buyer-cannot-file", true, "310.60", REGISTER)).andExpect(status().isForbidden());
        http.perform(register(path, 123, 41, 101, "no-write", true, "310.60", SigningRegistrationQualification.SELLER_OPERATIONS))
                .andExpect(status().isForbidden());
        assertEquals(0, issuer.get());
        jdbc.execute("ALTER TABLE listing_signing_collab_registration_day_store_origin ADD CONSTRAINT fixture_day_fail CHECK(company_id<>101)");
        assertThrows(Exception.class, () -> http.perform(register(path, 123, 41, 101, "dual-day", true, "310.60", REGISTER)));
        assertWriteCounts(0);
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_buyer_confirmation WHERE buyer_user_id=456"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_seller_confirmation WHERE seller_user_id=123"));
        jdbc.execute("ALTER TABLE listing_signing_collab_registration_day_store_origin DROP CONSTRAINT fixture_day_fail");
        timing.expireAfterNextWrite();
        http.perform(register(path,123,41,101,"dual-day",true,"310.60",REGISTER)).andExpect(status().isUnauthorized());
        assertTrue(timing.advanced());assertWriteCounts(0);
        assertEquals(0,value("SELECT COUNT(*) FROM listing_commission_terms"));
        assertEquals(0,value("SELECT COUNT(*) FROM listing_signing_collab_registration_day_store_origin"));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_signing_buyer_confirmation WHERE buyer_user_id=456"));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_signing_seller_confirmation WHERE seller_user_id=123"));
        timing.reset();
        var result = accepted(http.perform(register(path, 123, 41, 101, "dual-day", true, "310.60", REGISTER))
                .andExpect(status().isOk()).andReturn());
        assertEquals(result, accepted(http.perform(register(path, 123, 41, 101, "dual-day", true, "310.60", REGISTER))
                .andExpect(status().isOk()).andReturn()));
        http.perform(register(path, 123, 41, 101, "dual-day", true, "310.61", REGISTER)).andExpect(status().isConflict());
        assertEquals(3, issuer.get(), "仅新写尝试取票；原键回读和改体不取新票");
        assertWriteCounts(1);
        var stored = jdbc.queryForMap("""
                SELECT o.attributed_store_business_id,o.current_store_business_id,o.party_proof_digest
                FROM listing_signing_collab_registration_day_store_origin o JOIN listing_signing_collaboration_registration c
                    ON c.collaboration_id=o.collaboration_id AND c.signing_id=o.signing_id AND c.collaboration_version=o.collaboration_version
                JOIN listing_signing_registration r ON r.signing_id=o.signing_id AND r.draft_id=o.draft_id AND r.initial_hold_id=o.hold_id
                    AND LOWER(RAWTOHEX(r.request_hash))=o.declaration_digest AND r.actor_user_id=o.actor_user_id
                JOIN listing_signing_primary_hold h ON h.signing_id=o.signing_id AND h.hold_id=o.hold_id AND h.listing_id=o.listing_id
                WHERE o.signing_id=? AND o.actor_user_id=123 AND o.broker_id=41 AND r.status='PENDING_REVIEW'
                """, result.path("signingId").asText());
        assertEquals(1881L, stored.get("attributed_store_business_id"));
        assertEquals(8L, stored.get("current_store_business_id"));
        var frozen=jdbc.queryForMap("SELECT buyer_actor,buyer_broker,buyer_store_business,seller_actor,seller_broker,seller_store_business,base_amount_yuan,buyer_rate_bps,seller_rate_bps FROM listing_commission_terms");
        assertEquals(456L,frozen.get("buyer_actor"));assertEquals(42L,frozen.get("buyer_broker"));
        assertEquals(1983L,frozen.get("buyer_store_business"));assertEquals(123L,frozen.get("seller_actor"));
        assertEquals(41L,frozen.get("seller_broker"));assertEquals(1881L,frozen.get("seller_store_business"));
        assertEquals(new java.math.BigDecimal("310.60"),frozen.get("base_amount_yuan"));
        assertEquals(150,frozen.get("buyer_rate_bps"));assertEquals(150,frozen.get("seller_rate_bps"));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_commission_terms"));
        System.out.println("SIGNED_DUAL_COMMISSION_TERMS_ACTUAL_BOTH_BROKERS_DAY_STORES_OK");
        assertTrue(((String) stored.get("party_proof_digest")).matches("[a-f0-9]{64}"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_approval"));
        // 此笔真实双经纪登记已冻结，退回后双侧再确认的金额版本必须重核同一次既有日票。
        apply("20261215_listing_signing_collab_resubmission_day_store_origin");
        apply("20261215_listing_signing_single_submission_day_store_origin");
        apply("20261215_listing_signing_single_resubmission_day_store_origin");
        apply("20261210_listing_transfer_termination");
        var c=new CorrectionCase("/listings/11/signing/registrations/"+result.path("signingId").asText(),
                result.path("holdId").asText(),path.substring(0,path.lastIndexOf('/')));
        returnBySpecialist(c);
        enableCorrectionProof();
        String correction=newCorrection(c,0,"commission-corrected");
        enableResubmitProof();
        org.springframework.test.util.ReflectionTestUtils.setField(correctionsForDayStore,"commissionTerms",terms);
        correctionsForDayStore.setCollaborationResubmissionDayStore(new com.bkanent.listing.service.ListingCollaborationResubmissionDayStoreProvenance(jdbc,
                (target,b,d,context,proof)->{
                    var now=Instant.now();
                    return com.bkanent.common.authz.ListingCollaborationResubmissionDayStoreReceipt.issue(target,context,b,proof,123,101,41,
                            com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.businessDate(now),
                            new com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.Store(71,881,1881,9),
                            new com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.Store(72,882,8,4),
                            now,now.plusSeconds(5).getEpochSecond(),"receipt",auth.getPrivate());
                },"listing",svc.getPrivate(),Map.of("receipt",auth.getPublic()),timing.clock));
        accepted(http.perform(reconfirm(correction+"/confirmation",456,42,101,2,1,"fee-buy",BUYER_RECONFIRM)).andReturn());
        accepted(http.perform(reconfirm(correction+"/confirmation",123,41,101,2,1,"fee-sell",SELLER_RECONFIRM)).andReturn());
        var ops=SigningRegistrationQualification.CORRECTION_SELLER_OPERATIONS;
        timing.expireAfterNextWrite();
        http.perform(submit(correction,123,41,2,1,"fee-day",ops)).andExpect(status().isUnauthorized());
        assertTrue(timing.advanced());assertEquals(1,value("SELECT COUNT(*) FROM listing_commission_terms"));
        assertEquals(0,value("SELECT COUNT(*) FROM listing_signing_collab_resubmission_day_store_origin"));
        assertEquals(2,value("SELECT registration_revision FROM listing_signing_registration"));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_signing_revision"));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_signing_primary_hold"));
        timing.reset();
        http.perform(submit(correction,123,41,2,1,"fee-day",ops)).andExpect(status().isOk());
        assertEquals(2,value("SELECT COUNT(*) FROM listing_commission_terms"));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_signing_collab_resubmission_day_store_origin"));
        System.out.println("COMMISSION_FINAL_DUAL_DAY_TICKET_AFTER_ACTUAL_TERMS_WRITE_ROLLBACK_OK");
    }

    @Test
    void formalRegistrationRechecksFreshAndReplaysOnlyTheSameDeclaration() throws Exception {
        var path = readyToRegister(11, "first-formal");
        enableRegistrationProof();
        http.perform(register(path, 123, 41, 101, "unsigned", false, "310.60", REGISTER)).andExpect(status().isBadRequest());
        http.perform(register(path, 123, 41, 101, "missing-write", true, "310.60", SigningRegistrationQualification.SELLER_OPERATIONS))
                .andExpect(status().isForbidden());
        http.perform(register(path, 456, 42, 101, "buyer-cannot-submit", true, "310.60", REGISTER)).andExpect(status().isForbidden());
        assertWriteCounts(0);
        var result=accepted(http.perform(register(path, 123, 41, 101, "submit-one", true, "310.60", REGISTER))
                .andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertKeys(result, "collaborationId", "listingId", "signingId", "holdId", "registrationRevision", "registeredAt", "originalStatus");
        assertEquals("PENDING_REVIEW", result.path("originalStatus").asText());
        assertEquals(1, result.path("registrationRevision").asLong());
        assertEquals(result, accepted(http.perform(register(path, 123, 41, 101, "submit-one", true, "310.60", REGISTER)).andReturn()));
        http.perform(register(path, 123, 41, 101, "submit-one", true, "310.61", REGISTER)).andExpect(status().isConflict());
        http.perform(register(path, 123, 41, 101, "another-key", true, "310.60", REGISTER)).andExpect(status().isConflict());
        verify(pair, times(4)).checkRegistration(any());
        verify(identity, times(4)).verifyRegistrationQualification(any(), any());
        assertWriteCounts(1);
        assertEquals(new java.math.BigDecimal("310.60"), jdbc.queryForObject(
                "SELECT declared_price_yuan FROM listing_signing_registration", java.math.BigDecimal.class));
        assertEquals(101, value("SELECT registered_company_id FROM listing_signing_registration"));
        assertEquals("ON_SALE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
    }

    @Test
    void sellerReadsOwnExactRegistrationStateWithoutLegacyWriteOrFollowingNewPrimaryHold() throws Exception {
        var path = readyToRegister(11, "read-formal");
        var other = readyToRegister(11, "next-formal");
        enableRegistrationProof();
        http.perform(readFormal(path, 123, 41, 101, REGISTER)).andExpect(status().isNotFound());
        var receipt = accepted(http.perform(register(path, 123, 41, 101, "registered", true, "310.60", REGISTER)).andReturn());
        assertEquals("PENDING_REVIEW", receipt.path("originalStatus").asText());
        var initial = accepted(http.perform(readFormal(path, 123, 41, 101, REGISTER))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertKeys(initial, "collaborationId", "listingId", "signingId", "registrationRevision", "status", "primaryHoldActive");
        assertEquals(receipt.path("signingId"), initial.path("signingId"));
        assertEquals("PENDING_REVIEW", initial.path("status").asText());
        assertTrue(initial.path("primaryHoldActive").booleanValue());
        http.perform(readFormal(path, 456, 42, 101, REGISTER)).andExpect(status().isForbidden());
        http.perform(readFormal(path, 987, 43, 101, REGISTER)).andExpect(status().isForbidden());
        http.perform(readFormal(path, 123, 41, 102, REGISTER)).andExpect(status().isForbidden());
        http.perform(readFormal(path, 123, 41, 101, SigningRegistrationQualification.SELLER_OPERATIONS))
                .andExpect(status().isForbidden());
        http.perform(readFormal(other, 123, 41, 101, REGISTER)).andExpect(status().isNotFound());

        String signing = receipt.path("signingId").asText();
        // 造确切状态机持久事实，证明 GET 返回当前修订，而非原受理文案或邀请阶段。
        jdbc.update("UPDATE listing_signing_registration SET status='CORRECTION_REQUIRED',registration_revision=2 WHERE signing_id=?", signing);
        var returned = accepted(http.perform(readFormal(path, 123, 41, 101, REGISTER)).andExpect(status().isOk()).andReturn());
        assertEquals(2, returned.path("registrationRevision").asInt());
        assertEquals("CORRECTION_REQUIRED", returned.path("status").asText());
        assertTrue(returned.path("primaryHoldActive").booleanValue());
        jdbc.update("UPDATE listing_signing_registration SET status='CANCELLED',registration_revision=3 WHERE signing_id=?", signing);
        jdbc.update("DELETE FROM listing_signing_primary_hold WHERE signing_id=?", signing);
        var next = accepted(http.perform(register(other, 123, 41, 101, "replacement", true, "310.60", REGISTER)).andReturn());
        var historic = accepted(http.perform(readFormal(path, 123, 41, 101, REGISTER)).andExpect(status().isOk()).andReturn());
        assertEquals(signing, historic.path("signingId").asText());
        assertNotEquals(next.path("signingId"), historic.path("signingId"));
        assertEquals(3, historic.path("registrationRevision").asInt());
        assertEquals("CANCELLED", historic.path("status").asText());
        assertFalse(historic.path("primaryHoldActive").booleanValue());
        assertEquals(2, value("SELECT COUNT(*) FROM listing_signing_registration"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_primary_hold"));
        verify(pair, times(2)).checkRegistration(any());
        verify(identity, times(2)).verifyRegistrationQualification(any(), any());
        jdbc.update("UPDATE listing_info SET owner_user_id=999 WHERE id=11");
        http.perform(readFormal(path, 123, 41, 101, REGISTER)).andExpect(status().isForbidden());
    }

    private MockHttpServletRequestBuilder readFormal(String path, long actor, long broker, long company, List<String> ops) {
        return signedAs(new byte[0], ops, ids(broker, company), path, false, Long.toString(actor), HttpMethod.GET);
    }

    @Test
    void concurrentDifferentCollaborationsCanOnlyRegisterOnePrimaryHold() throws Exception {
        var first = readyToRegister(11, "first-race");
        var second = readyToRegister(11, "second-race");
        enableRegistrationProof();
        var barrier = new CyclicBarrier(2);
        when(identity.verifyRegistrationQualification(any(), any())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            barrier.await(8, TimeUnit.SECONDS);
            return Instant.now().getEpochSecond()+10;
        });
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> http.perform(register(first, 123, 41, 101, "race-a", true, "310.60", REGISTER))
                    .andReturn().getResponse().getStatus());
            var b = pool.submit(() -> http.perform(register(second, 123, 41, 101, "race-b", true, "310.60", REGISTER))
                    .andReturn().getResponse().getStatus());
            assertEquals(List.of(200,409), java.util.stream.Stream.of(a.get(15, TimeUnit.SECONDS),b.get(15, TimeUnit.SECONDS)).sorted().toList());
        } finally {
            pool.shutdownNow();
        }
        assertWriteCounts(1);
    }

    @Test
    void writesRollBackOnGlobalRequestCollisionAndDoNotUseOldQualification() throws Exception {
        var first = readyToRegister(11, "first-global");
        var second = readyToRegister(12, "second-global");
        enableRegistrationProof();
        accepted(http.perform(register(first, 123, 41, 101, "global-key", true, "310.60", REGISTER)).andReturn());
        http.perform(register(second, 123, 41, 101, "global-key", true, "310.60", REGISTER)).andExpect(status().isConflict());
        assertWriteCounts(1);
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_draft WHERE listing_id=12"));
        var ops=SigningRegistrationQualification.SELLER_OPERATIONS;
        accepted(http.perform(qualify(second.replace("/registration", "/registration-qualification"), 123, 41, 101, 1, ops)).andReturn());
        doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(pair).checkRegistration(any());
        http.perform(register(second, 123, 41, 101, "after-revoke", true, "310.60", REGISTER)).andExpect(status().isForbidden());
        doAnswer(call -> qualificationGrant()).when(pair).checkRegistration(any());
        doAnswer(call -> {
            jdbc.update("UPDATE listing_info SET owner_customer_id=999,version=6 WHERE id=12");
            return Instant.now().getEpochSecond()+10;
        }).when(identity).verifyRegistrationQualification(any(), any());
        http.perform(register(second, 123, 41, 101, "after-rebind", true, "310.60", REGISTER)).andExpect(status().isConflict());
        assertWriteCounts(1);
    }

    @Test
    void independentReviewerCanSeeAndCancelNewRecordWithoutRecastingItsHoldOnReplay() throws Exception {
        var first = readyToRegister(11, "first-review");
        enableRegistrationProof();
        var registered = accepted(http.perform(register(first, 123, 41, 101, "to-cancel", true, "310.60", REGISTER)).andReturn());
        String signingId = registered.path("signingId").asText();
        var reviewer = List.of(ListingSigningCurrentVersionService.REVIEW_READ, ListingSigningCancellationService.OPERATION);
        var queuePath = "/listings/signing-review/queue";
        var queue = accepted(http.perform(read(queuePath, 779, 82, 101, reviewer, false)).andReturn());
        assertEquals(signingId, queue.path("items").get(0).path("signingId").asText());
        assertEquals(0, accepted(http.perform(read(queuePath, 123, 41, 101, reviewer, false)).andReturn()).path("items").size());
        String registrationPath = "/listings/11/signing/registrations/" + signingId;
        var oldCaller = List.of(ListingSigningRegistrationService.WRITE,
                com.bkanent.common.rag.ListingSigningIdentityRequest.OPERATION, ListingSigningBuyerRequest.CUSTOMER_OPERATION);
        byte[] oldCorrection = json.writeValueAsBytes(Map.of("expectedRegistrationRevision", 1,
                "holdId", registered.path("holdId").asText(), "reason", "合成补正", "declaration", Map.of("requestId", "old-submit",
                "signedConfirmed", true, "signedAt", signedAt, "declaredPriceYuan", 310.60, "evidenceNote", "合成记录")));
        http.perform(signedAs(oldCorrection, oldCaller, ids(41,101), registrationPath+"/resubmit", false, "123", HttpMethod.POST))
                .andExpect(status().isForbidden());
        byte[] cancellation = json.writeValueAsBytes(Map.of("requestId", "cancel-held", "expectedRegistrationRevision", 1,
                "holdId", registered.path("holdId").asText(), "reason", "隔离测试取消"));
        var cancelled = accepted(http.perform(signedAs(cancellation, reviewer, ids(82,101), registrationPath+"/cancel",
                false, "779", HttpMethod.POST)).andReturn());
        assertEquals("CANCELLED", cancelled.path("status").asText());
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_primary_hold"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_collaboration_registration"));
        var second = readyToRegister(11, "next-review");
        var next = accepted(http.perform(register(second, 123, 41, 101, "next-signing", true, "311.60", REGISTER)).andReturn());
        assertNotEquals(registered.path("holdId"), next.path("holdId"));
        assertEquals(registered, accepted(http.perform(register(first, 123, 41, 101, "to-cancel", true, "310.60", REGISTER))
                .andReturn()));
        assertEquals(next.path("holdId").asText(), jdbc.queryForObject("SELECT hold_id FROM listing_signing_primary_hold", String.class));
        assertEquals(2, value("SELECT COUNT(*) FROM listing_signing_registration"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_primary_hold"));
    }

    @Test
    void returnedDualRegistrationFreezesSharedTermsWithoutChangingOriginalHoldOrRevision() throws Exception {
        var context = registerForCorrection("first-correction");
        http.perform(propose(context.path(), 123, 41, 101, 1, 0, "before-return", "311.60", PREPARE_CORRECTION))
                .andExpect(status().isConflict());
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_collaboration_correction"));
        returnBySpecialist(context);
        var created = accepted(http.perform(propose(context.path(), 123, 41, 101, 2, 0, "proposal-first", "311.60", PREPARE_CORRECTION))
                .andExpect(header().string("Cache-Control", "no-store")).andReturn());
        assertKeys(created, "proposalId", "listingId", "signingId", "holdId", "baseRegistrationRevision", "proposalVersion",
                "signedAt", "declaredPriceYuan", "proposedAt", "status");
        assertEquals("AWAITING_SIDE_CONFIRMATIONS", created.path("status").asText());
        assertEquals(context.hold(), created.path("holdId").asText());
        assertEquals(1, created.path("proposalVersion").asInt());
        assertEquals(created, accepted(http.perform(propose(context.path(), 123, 41, 101, 2, 0, "proposal-first", "311.60",
                PREPARE_CORRECTION)).andReturn()));
        assertEquals(created, accepted(http.perform(readCorrection(context.path()+"/current", 456, 42, 101, 2,
                BUYER_CORRECTION_READ)).andReturn()));
        assertEquals(created, accepted(http.perform(readCorrection(context.path()+"/"+created.path("proposalId").asText(),
                123, 41, 101, 2, SELLER_CORRECTION_READ)).andReturn()));
        http.perform(readCorrection(context.path()+"/current", 777, 77, 101, 2, BUYER_CORRECTION_READ)).andExpect(status().isForbidden());
        http.perform(readCorrection(context.path()+"/current", 456, 42, 102, 2, BUYER_CORRECTION_READ)).andExpect(status().isForbidden());
        http.perform(readCorrection(context.path()+"/current", 456, 42, 101, 2, CONFIRM)).andExpect(status().isForbidden());
        http.perform(propose(context.path(), 456, 42, 101, 2, 1, "buyer-writes", "312.20", PREPARE_CORRECTION))
                .andExpect(status().isForbidden());
        http.perform(propose(context.path(), 123, 41, 101, 1, 1, "old-registration", "312.20", PREPARE_CORRECTION))
                .andExpect(status().isConflict());
        assertEquals(2, value("SELECT registration_revision FROM listing_signing_registration"));
        assertEquals("CORRECTION_REQUIRED", jdbc.queryForObject("SELECT status FROM listing_signing_registration", String.class));
        assertEquals(new java.math.BigDecimal("310.60"),
                jdbc.queryForObject("SELECT declared_price_yuan FROM listing_signing_registration", java.math.BigDecimal.class));
        assertEquals(context.hold(), jdbc.queryForObject("SELECT hold_id FROM listing_signing_primary_hold", String.class));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_revision"));
    }

    @Test
    void correctionReplacementRejectsOldVersionAndTwoConcurrentUpdatesCannotBothReplace() throws Exception {
        var context = registerForCorrection("replace");
        returnBySpecialist(context);
        var old = accepted(http.perform(propose(context.path(), 123, 41, 101, 2, 0, "old", "310.61", PREPARE_CORRECTION)).andReturn());
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a=pool.submit(() -> http.perform(propose(context.path(), 123, 41, 101, 2, 1, "new-a", "310.62", PREPARE_CORRECTION))
                    .andReturn().getResponse().getStatus());
            var b=pool.submit(() -> http.perform(propose(context.path(), 123, 41, 101, 2, 1, "new-b", "310.63", PREPARE_CORRECTION))
                    .andReturn().getResponse().getStatus());
            assertEquals(List.of(200,409), java.util.stream.Stream.of(a.get(15, TimeUnit.SECONDS),b.get(15, TimeUnit.SECONDS)).sorted().toList());
        } finally {
            pool.shutdownNow();
        }
        http.perform(propose(context.path(), 123, 41, 101, 2, 0, "old", "310.61", PREPARE_CORRECTION)).andExpect(status().isConflict());
        http.perform(readCorrection(context.path()+"/"+old.path("proposalId").asText(), 456, 42, 101, 2, BUYER_CORRECTION_READ))
                .andExpect(status().isConflict());
        var current = accepted(http.perform(readCorrection(context.path()+"/current", 456, 42, 101, 2, BUYER_CORRECTION_READ)).andReturn());
        assertEquals(2, current.path("proposalVersion").asInt());
        assertEquals(2, value("SELECT COUNT(*) FROM listing_signing_collaboration_correction"));
        assertEquals(context.hold(),jdbc.queryForObject("SELECT hold_id FROM listing_signing_primary_hold",String.class));
    }

    @Test
    void originalSellerCanReadExactPrepareVersionButCannotAssumeZeroOrWrite() throws Exception {
        var c = registerForCorrection("prepare-qualification");
        String path = c.collaboration() + "/correction-prepare-qualification";
        http.perform(read(path, 123, 41, 101, PREPARE_CORRECTION, false)).andExpect(status().isConflict());
        returnBySpecialist(c);
        http.perform(read(path, 456, 42, 101, PREPARE_CORRECTION, false)).andExpect(status().isForbidden());
        http.perform(read(path, 123, 41, 999, PREPARE_CORRECTION, false)).andExpect(status().isForbidden());
        http.perform(read(path, 123, 41, 101, SELLER_RECONFIRM, false)).andExpect(status().isForbidden());
        http.perform(read(path.replace("/11/", "/12/"), 123, 41, 101, PREPARE_CORRECTION, false))
                .andExpect(status().isForbidden());
        var initial = accepted(http.perform(read(path, 123, 41, 101, PREPARE_CORRECTION, false)).andReturn());
        assertEquals(3, initial.size());
        assertEquals(c.registration().substring(c.registration().lastIndexOf('/') + 1), initial.path("signingId").asText());
        assertEquals(2, initial.path("registrationRevision").asInt());
        assertTrue(initial.path("expectedProposalVersion").isIntegralNumber());
        assertEquals(0, initial.path("expectedProposalVersion").asInt());
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_collaboration_correction"));
        accepted(http.perform(propose(c.path(), 123, 41, 101, 2, 0, "draft-v1", "310.61", PREPARE_CORRECTION)).andReturn());
        assertEquals(1, accepted(http.perform(read(path, 123, 41, 101, PREPARE_CORRECTION, false))
                .andReturn()).path("expectedProposalVersion").asInt());
        accepted(http.perform(propose(c.path(), 123, 41, 101, 2, 1, "draft-v2", "310.62", PREPARE_CORRECTION)).andReturn());
        assertEquals(2, accepted(http.perform(read(path, 123, 41, 101, PREPARE_CORRECTION, false))
                .andReturn()).path("expectedProposalVersion").asInt());
        jdbc.update("UPDATE listing_signing_collaboration_correction SET hold_id=? WHERE proposal_version=2", "10000000-0000-0000-0000-000000000001");
        http.perform(read(path, 123, 41, 101, PREPARE_CORRECTION, false)).andExpect(status().isConflict());
        jdbc.update("UPDATE listing_signing_collaboration_correction SET hold_id=? WHERE proposal_version=2", c.hold());
        doAnswer(call -> {
            jdbc.update("UPDATE listing_info SET owner_customer_id=999,version=6 WHERE id=11");
            return qualificationGrant().receipt();
        }).when(pair).check(any());
        http.perform(read(path, 123, 41, 101, PREPARE_CORRECTION, false)).andExpect(status().isConflict());
        assertEquals(2, value("SELECT COUNT(*) FROM listing_signing_collaboration_correction"));
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_revision"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_collaboration_correction_confirm"));
    }

    @Test
    void discoversOnlyCurrentOwnCorrectionReferenceAndNeverWrites() throws Exception {
        var c = registerForCorrection("reference");
        String ref = c.collaboration() + "/correction-confirmation-reference";
        http.perform(read(ref, 456, 42, 101, BUYER_RECONFIRM, false)).andExpect(status().isConflict());
        returnBySpecialist(c);
        http.perform(read(ref, 456, 42, 101, BUYER_RECONFIRM, false)).andExpect(status().isConflict());
        var first = accepted(http.perform(propose(c.path(), 123, 41, 101, 2, 0, "reference-first",
                "310.61", PREPARE_CORRECTION)).andReturn());
        enableCorrectionProof();
        var buyer = accepted(http.perform(read(ref, 456, 42, 101, BUYER_RECONFIRM, false)).andReturn());
        var seller = accepted(http.perform(read(ref, 123, 41, 101, SELLER_RECONFIRM, false)).andReturn());
        assertEquals(5, buyer.size());
        assertEquals("BUYER", buyer.path("side").asText());
        assertEquals("SELLER", seller.path("side").asText());
        assertEquals(first.path("proposalId"), buyer.path("proposalId"));
        assertEquals(buyer.path("signingId"), seller.path("signingId"));
        assertEquals(2, buyer.path("baseRegistrationRevision").asInt());
        assertEquals(1, buyer.path("proposalVersion").asInt());
        http.perform(read(ref, 456, 42, 101, BUYER_CORRECTION_READ, false)).andExpect(status().isForbidden());
        http.perform(read(ref, 456, 42, 999, BUYER_RECONFIRM, false)).andExpect(status().isForbidden());
        http.perform(read(ref, 999, 42, 101, BUYER_RECONFIRM, false)).andExpect(status().isForbidden());
        http.perform(read(ref.replace("/11/", "/12/"), 456, 42, 101, BUYER_RECONFIRM, false)).andExpect(status().isForbidden());
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_collaboration_correction_confirm"));
        var newer = accepted(http.perform(propose(c.path(), 123, 41, 101, 2, 1, "reference-next",
                "310.62", PREPARE_CORRECTION)).andReturn());
        assertEquals(newer.path("proposalId"), accepted(http.perform(read(ref, 456, 42, 101, BUYER_RECONFIRM, false))
                .andReturn()).path("proposalId"));
        doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(identity)
                .verifyCorrection(anyLong(),anyLong(),any(),anyLong(),any(),anyLong(),anyString(),anyBoolean(),anyLong());
        http.perform(read(ref, 456, 42, 101, BUYER_RECONFIRM, false)).andExpect(status().isForbidden());
        doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(pair).check(any());
        http.perform(read(ref, 123, 41, 101, SELLER_RECONFIRM, false)).andExpect(status().isForbidden());
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_collaboration_correction_confirm"));
    }

    @Test
    void revokedReboundOrCancelledCorrectionCannotAddOrResurrectProposal() throws Exception {
        var context = registerForCorrection("closed");
        returnBySpecialist(context);
        accepted(http.perform(propose(context.path(), 123, 41, 101, 2, 0, "initial", "310.61", PREPARE_CORRECTION)).andReturn());
        doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(pair).check(any());
        http.perform(readCorrection(context.path()+"/current", 456, 42, 101, 2, BUYER_CORRECTION_READ)).andExpect(status().isForbidden());
        doAnswer(call -> {
            jdbc.update("UPDATE listing_info SET owner_customer_id=999,version=6 WHERE id=11");
            return qualificationGrant().receipt();
        }).when(pair).check(any());
        http.perform(propose(context.path(), 123, 41, 101, 2, 1, "after-rebind", "310.62", PREPARE_CORRECTION)).andExpect(status().isConflict());
        jdbc.update("UPDATE listing_info SET owner_customer_id=901,version=5 WHERE id=11");
        byte[] cancellation = json.writeValueAsBytes(Map.of("requestId", "cancel-correction", "expectedRegistrationRevision", 2,
                "holdId", context.hold(), "reason", "隔离测试取消补正"));
        accepted(http.perform(signedAs(cancellation,
                List.of(ListingSigningCurrentVersionService.REVIEW_READ, ListingSigningCancellationService.OPERATION),
                ids(82,101), context.registration()+"/cancel", false, "779", HttpMethod.POST)).andReturn());
        http.perform(propose(context.path(), 123, 41, 101, 2, 0, "initial", "310.61", PREPARE_CORRECTION)).andExpect(status().isConflict());
        http.perform(readCorrection(context.path()+"/current", 456, 42, 101, 2, BUYER_CORRECTION_READ)).andExpect(status().isConflict());
        http.perform(read(context.collaboration()+"/correction-confirmation-reference", 456, 42, 101,
                BUYER_RECONFIRM, false)).andExpect(status().isConflict());
        assertEquals(1, value("SELECT COUNT(*) FROM listing_signing_collaboration_correction"));
        assertEquals(0, value("SELECT COUNT(*) FROM listing_signing_primary_hold"));
    }

    @Test
    void eachOriginalAgentConfirmsOnlyOwnPartyAndExactlyTheSameFrozenCorrectionVersion() throws Exception {
        var c=registerForCorrection("both-confirm");
        returnBySpecialist(c);
        var proposal=accepted(http.perform(propose(c.path(),123,41,101,2,0,"same-terms","311.10",PREPARE_CORRECTION)).andReturn());
        var path=c.path()+"/"+proposal.path("proposalId").asText()+"/confirmation";
        enableCorrectionProof();
        assertEquals("AWAITING_OWN_CONFIRMATION", accepted(http.perform(readReconfirm(path,456,42,101,2,1,BUYER_RECONFIRM))
                .andReturn()).path("status").asText());
        http.perform(reconfirm(path,777,77,101,2,1,"third",BUYER_RECONFIRM)).andExpect(status().isForbidden());
        http.perform(reconfirm(path,456,42,102,2,1,"foreign-company",BUYER_RECONFIRM)).andExpect(status().isForbidden());
        http.perform(reconfirm(path,456,42,101,2,1,"only-read",BUYER_CORRECTION_READ)).andExpect(status().isForbidden());
        http.perform(reconfirm(path,456,42,101,2,2,"wrong-version",BUYER_RECONFIRM)).andExpect(status().isConflict());
        var buyer=accepted(http.perform(reconfirm(path,456,42,101,2,1,"buyer-yes",BUYER_RECONFIRM))
                .andExpect(header().string("Cache-Control","no-store")).andReturn());
        assertKeys(buyer,"proposalId","signingId","holdId","baseRegistrationRevision","proposalVersion","side","confirmedAt","status");
        assertEquals("BUYER", buyer.path("side").asText());
        assertEquals("SIDE_CONFIRMED", buyer.path("status").asText());
        assertEquals("AWAITING_OWN_CONFIRMATION", accepted(http.perform(readReconfirm(path,123,41,101,2,1,SELLER_RECONFIRM))
                .andReturn()).path("status").asText());
        assertEquals("AWAITING_SIDE_CONFIRMATIONS", accepted(http.perform(readCorrection(c.path()+"/current",123,41,101,2,
                SELLER_CORRECTION_READ)).andReturn()).path("status").asText());
        var seller=accepted(http.perform(reconfirm(path,123,41,101,2,1,"seller-yes",SELLER_RECONFIRM)).andReturn());
        assertEquals("SELLER", seller.path("side").asText());
        assertEquals(buyer.path("proposalId"),seller.path("proposalId"));
        assertEquals(buyer, accepted(http.perform(reconfirm(path,456,42,101,2,1,"buyer-yes",BUYER_RECONFIRM)).andReturn()));
        assertEquals(buyer, accepted(http.perform(readReconfirm(path,456,42,101,2,1,BUYER_RECONFIRM)).andReturn()));
        assertEquals("SIDE_CONFIRMATIONS_RECORDED", accepted(http.perform(readCorrection(c.path()+"/current",456,42,101,2,
                BUYER_CORRECTION_READ)).andReturn()).path("status").asText());
        assertEquals(2,value("SELECT COUNT(*) FROM listing_signing_collaboration_correction_confirm"));
        assertEquals(1,value("SELECT COUNT(DISTINCT snapshot_hash) FROM listing_signing_collaboration_correction_confirm"));
        assertEquals(c.hold(),jdbc.queryForObject("SELECT hold_id FROM listing_signing_primary_hold",String.class));
        assertEquals("CORRECTION_REQUIRED",jdbc.queryForObject("SELECT status FROM listing_signing_registration",String.class));
        assertEquals(2,value("SELECT registration_revision FROM listing_signing_registration"));
    }

    @Test
    void correctionConfirmationCannotSurviveReplacementRevokedProofOrRebindBetweenLookupAndWrite() throws Exception {
        var c=registerForCorrection("stale-reconfirm");
        returnBySpecialist(c);
        var first=accepted(http.perform(propose(c.path(),123,41,101,2,0,"first-terms","311.10",PREPARE_CORRECTION)).andReturn());
        var firstPath=c.path()+"/"+first.path("proposalId").asText()+"/confirmation";
        enableCorrectionProof();
        accepted(http.perform(reconfirm(firstPath,456,42,101,2,1,"first-buy",BUYER_RECONFIRM)).andReturn());
        doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(identity)
                .verifyCorrection(anyLong(),anyLong(),any(),anyLong(),any(),anyLong(),anyString(),anyBoolean(),anyLong());
        http.perform(readReconfirm(firstPath,456,42,101,2,1,BUYER_RECONFIRM)).andExpect(status().isForbidden());
        enableCorrectionProof();
        var second=accepted(http.perform(propose(c.path(),123,41,101,2,1,"second-terms","311.20",PREPARE_CORRECTION)).andReturn());
        var secondPath=c.path()+"/"+second.path("proposalId").asText()+"/confirmation";
        http.perform(readReconfirm(firstPath,456,42,101,2,1,BUYER_RECONFIRM)).andExpect(status().isConflict());
        http.perform(reconfirm(firstPath,456,42,101,2,1,"first-buy",BUYER_RECONFIRM)).andExpect(status().isConflict());
        assertEquals("AWAITING_OWN_CONFIRMATION", accepted(http.perform(readReconfirm(secondPath,456,42,101,2,2,BUYER_RECONFIRM))
                .andReturn()).path("status").asText());
        doAnswer(call -> {
            jdbc.update("UPDATE listing_info SET owner_customer_id=999,version=6 WHERE id=11");
            return correctionProof(901, SELLER_PROOF);
        }).when(identity).verifyCorrection(anyLong(),anyLong(),any(),anyLong(),any(),anyLong(),anyString(),anyBoolean(),anyLong());
        http.perform(reconfirm(secondPath,123,41,101,2,2,"rebound",SELLER_RECONFIRM)).andExpect(status().isConflict());
        assertEquals(1,value("SELECT COUNT(*) FROM listing_signing_collaboration_correction_confirm"));
        assertEquals(c.hold(),jdbc.queryForObject("SELECT hold_id FROM listing_signing_primary_hold",String.class));
    }

    @Test
    void correctionConfirmationRejectsChangedTermsUnderTheSameProposalIdAndVersion() throws Exception {
        var c=registerForCorrection("snapshot-tamper");
        returnBySpecialist(c);
        var proposal=accepted(http.perform(propose(c.path(),123,41,101,2,0,"terms-hash","311.10",PREPARE_CORRECTION)).andReturn());
        var path=c.path()+"/"+proposal.path("proposalId").asText()+"/confirmation";
        enableCorrectionProof();
        doAnswer(call -> {
            jdbc.update("UPDATE listing_signing_collaboration_correction SET declared_price_yuan=900 WHERE proposal_version=1");
            return correctionProof(902, PROOF);
        }).when(identity).verifyCorrection(anyLong(),anyLong(),any(),anyLong(),any(),anyLong(),anyString(),anyBoolean(),anyLong());
        http.perform(reconfirm(path,456,42,101,2,1,"did-not-agree-to-900",BUYER_RECONFIRM)).andExpect(status().isConflict());
        assertEquals(0,value("SELECT COUNT(*) FROM listing_signing_collaboration_correction_confirm"));
    }

    @Test
    void sameConfirmedCorrectionSubmitsExactlyOnceWithOriginalHoldAndReturnsToSpecialist() throws Exception {
        // 旧双边签约没有冻结日店，仅真实双方和原公司可作为经营事件路由。
        for(String file:List.of("20261209_listing_transfer_submission","20261209_listing_transfer_completion",
                "20261210_listing_transfer_return","20261210_listing_transfer_termination","20261216_listing_completed_transfer_void",
                "20261215_listing_signing_single_submission_day_store_origin","20261228_listing_commission_terms","20261228_listing_sales_event_outbox"))apply(file);
        var facts=new com.bkanent.listing.service.ListingSalesFactsService(jdbc,tx.getTransactionManager(),new com.bkanent.listing.service.ListingCommissionTerms(jdbc));
        var events=new com.bkanent.listing.service.ListingSalesEventOutbox(jdbc,json,facts);
        org.springframework.test.util.ReflectionTestUtils.setField(collaborationForDayStore,"salesEvents",events);
        org.springframework.test.util.ReflectionTestUtils.setField(correctionsForDayStore,"salesEvents",events);
        var c=registerForCorrection("resubmit");
        returnBySpecialist(c);
        enableCorrectionProof();
        String path=newCorrection(c,0,"corrected");
        enableResubmitProof();
        http.perform(submit(path,123,41,2,1,"none",SigningRegistrationQualification.CORRECTION_SELLER_OPERATIONS))
                .andExpect(status().isConflict());
        accepted(http.perform(reconfirm(path+"/confirmation",456,42,101,2,1,"buy",BUYER_RECONFIRM)).andReturn());
        http.perform(submit(path,123,41,2,1,"one",SigningRegistrationQualification.CORRECTION_SELLER_OPERATIONS))
                .andExpect(status().isConflict());
        accepted(http.perform(reconfirm(path+"/confirmation",123,41,101,2,1,"sell",SELLER_RECONFIRM)).andReturn());
        http.perform(submit(path,456,42,2,1,"foreign",SigningRegistrationQualification.CORRECTION_SELLER_OPERATIONS))
                .andExpect(status().isForbidden());
        http.perform(submit(path,123,41,2,1,"missing-write",SELLER_RECONFIRM)).andExpect(status().isForbidden());
        var ops=SigningRegistrationQualification.CORRECTION_SELLER_OPERATIONS;
        var barrier=new CyclicBarrier(2);
        var executor=Executors.newFixedThreadPool(2);
        try {
            var first=executor.submit(() -> { barrier.await(5,TimeUnit.SECONDS); return accepted(http.perform(submit(path,123,41,2,1,"same",ops)).andReturn()); });
            var second=executor.submit(() -> { barrier.await(5,TimeUnit.SECONDS); return accepted(http.perform(submit(path,123,41,2,1,"same",ops)).andReturn()); });
            var receipt=first.get(10,TimeUnit.SECONDS);
            assertEquals(receipt,second.get(10,TimeUnit.SECONDS));
            assertEquals(receipt, accepted(http.perform(submit(path,123,41,2,1,"same",ops)).andReturn()));
            assertEquals(c.hold(),receipt.path("holdId").asText());
            assertEquals(3,receipt.path("registrationRevision").asInt());
            assertEquals("PENDING_REVIEW",receipt.path("status").asText());
        } finally { executor.shutdownNow(); }
        http.perform(submit(path,123,41,2,1,"new",ops)).andExpect(status().isConflict());
        assertEquals(1,value("SELECT COUNT(*) FROM listing_signing_primary_hold"));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_signing_registration"));
        assertEquals(2,value("SELECT COUNT(*) FROM listing_signing_revision"));
        var queue = accepted(http.perform(read("/listings/signing-review/queue",779,82,101,
                List.of(ListingSigningCurrentVersionService.REVIEW_READ),false)).andReturn());
        assertEquals(3,queue.path("items").get(0).path("registrationRevision").asInt());
        assertEquals("PENDING_REVIEW",jdbc.queryForObject("SELECT status FROM listing_signing_registration",String.class));
        assertEquals(new java.math.BigDecimal("310.60"),jdbc.queryForObject("SELECT declared_price_yuan FROM listing_signing_registration",java.math.BigDecimal.class));
        assertEquals(new java.math.BigDecimal("322.10"),jdbc.queryForObject("SELECT declared_price_yuan FROM listing_signing_revision WHERE action='RESUBMIT'",java.math.BigDecimal.class));
        assertEquals(2,value("SELECT COUNT(*) FROM listing_sales_event_outbox"));
        var correctionEvent=json.readValue(jdbc.queryForObject("SELECT payload FROM listing_sales_event_outbox WHERE event_kind='SIGNING_CORRECTED'",String.class),
             com.bkanent.common.sales.SalesBusinessEvent.Event.class);
        assertEquals(101,correctionEvent.companyId());
        assertEquals(Set.of(com.bkanent.common.sales.SalesBusinessEvent.companyRoute(101),com.bkanent.common.sales.SalesBusinessEvent.personalRoute(101,123),
                com.bkanent.common.sales.SalesBusinessEvent.personalRoute(101,456),com.bkanent.common.sales.SalesBusinessEvent.allStoresRoute(101)),
                Set.copyOf(correctionEvent.routingKeys()));
        System.out.println("SALES32_EVENT_DUAL_CORRECTION_REPLAY_EXACT_OLD_PARTIES_UNKNOWN_STORE_OK");

    }

    @Test
    void signedResubmissionRecordsOnlySellerDayAndAtomicallyPreservesOriginalReturn() throws Exception {
        apply("20261215_listing_signing_collab_resubmission_day_store_origin");
        apply("20261215_listing_signing_single_submission_day_store_origin");
        apply("20261215_listing_signing_collab_registration_day_store_origin");
        apply("20261215_listing_signing_single_resubmission_day_store_origin");
        apply("20261210_listing_transfer_termination");
        var c=registerForCorrection("resubmit-day");
        returnBySpecialist(c);
        com.bkanent.listing.source.ReturnedSigningInventoryAssertions.blocked(jdbc);
        enableCorrectionProof();
        String path=newCorrection(c,0,"corrected");
        enableResubmitProof();
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var listing=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var issuer=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        correctionsForDayStore.setCollaborationResubmissionDayStore(
                new com.bkanent.listing.service.ListingCollaborationResubmissionDayStoreProvenance(jdbc,
                        (target, binding, digest, ingress, proof) -> {
                            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                            assertEquals(3, target.revision());
                            assertEquals(2, target.returnRevision());
                            assertEquals(1, target.priorRevision());
                            assertEquals(1, target.proposalVersion());
                            assertTrue(path.contains(target.proposal().toString()));
                            calls.incrementAndGet();
                            var now=Instant.now();
                            return com.bkanent.common.authz.ListingCollaborationResubmissionDayStoreReceipt.issue(target,
                                    ingress,binding,proof,123,101,41,
                                    com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.businessDate(now),
                                    new com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.Store(71,881,1881,9),
                                    new com.bkanent.common.authz.ListingRegistrationDayStoreReceipt.Store(72,882,8,4),
                                    now,now.plusSeconds(5).getEpochSecond(),"receipt",issuer.getPrivate());
                        },"listing",listing.getPrivate(),Map.of("receipt",issuer.getPublic()),java.time.Clock.systemUTC()));
        var ops=SigningRegistrationQualification.CORRECTION_SELLER_OPERATIONS;
        accepted(http.perform(reconfirm(path+"/confirmation",456,42,101,2,1,"day-buy",BUYER_RECONFIRM)).andReturn());
        http.perform(submit(path,123,41,2,1,"need-both",ops)).andExpect(status().isConflict());
        accepted(http.perform(reconfirm(path+"/confirmation",123,41,101,2,1,"day-sell",SELLER_RECONFIRM)).andReturn());
        http.perform(submit(path,456,42,2,1,"buyer",ops)).andExpect(status().isForbidden());
        http.perform(submit(path,123,41,2,2,"wrong-proposal",ops)).andExpect(status().isConflict());
        assertEquals(0,calls.get());
        jdbc.execute("ALTER TABLE listing_signing_collab_resubmission_day_store_origin ADD CONSTRAINT fixture_2390_fail CHECK(company_id<>101)");
        assertThrows(Exception.class,()->http.perform(submit(path,123,41,2,1,"day",ops)));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_signing_revision"));
        assertEquals(2,value("SELECT registration_revision FROM listing_signing_registration"));
        jdbc.execute("ALTER TABLE listing_signing_collab_resubmission_day_store_origin DROP CONSTRAINT fixture_2390_fail");
        var receipt=accepted(http.perform(submit(path,123,41,2,1,"day",ops)).andExpect(status().isOk()).andReturn());
        assertEquals(receipt,accepted(http.perform(submit(path,123,41,2,1,"day",ops)).andExpect(status().isOk()).andReturn()));
        assertEquals(2,calls.get());
        assertEquals(1,value("""
                SELECT COUNT(*) FROM listing_signing_collab_resubmission_day_store_origin o
                JOIN listing_signing_collaboration_registration c ON c.signing_id=o.signing_id AND c.collaboration_id=o.collaboration_id
                JOIN listing_signing_revision r ON r.event_id=o.return_id AND r.action='RETURN'
                JOIN listing_signing_revision n ON n.event_id=o.event_id AND n.hold_id=o.hold_id AND n.action='RESUBMIT'
                WHERE o.actor_user_id=123 AND o.broker_id=41 AND o.attributed_store_business_id=1881
                  AND o.current_store_business_id=8
                """));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_signing_primary_hold"));
        assertEquals(0,value("SELECT COUNT(*) FROM listing_signing_approval"));
        com.bkanent.listing.source.ReturnedSigningInventoryAssertions.none(jdbc);
        var returned = accepted(http.perform(signedAs(json.writeValueAsBytes(Map.of("requestId", "return-again-day",
                        "holdId", c.hold(), "expectedRegistrationRevision", 3, "reason", "合成再次退回确切新材料")),
                List.of(ListingSigningCurrentVersionService.REVIEW_READ, ListingSigningReturnService.OPERATION),
                ids(82,101), c.registration()+"/return", false, "779", HttpMethod.POST)).andExpect(status().isOk()).andReturn());
        com.bkanent.listing.source.ReturnedSigningInventoryAssertions.exact(jdbc, receipt.path("signingId").asText(),
                returned.path("eventId").asText(), 4);
        jdbc.update("UPDATE listing_signing_collab_resubmission_day_store_origin SET revision_digest=?", "a".repeat(64));
        com.bkanent.listing.source.ReturnedSigningInventoryAssertions.blocked(jdbc);
    }

    @Test
    void resubmitQualificationIsSellerOnlyCurrentAndDoesNotWrite() throws Exception {
        var c=registerForCorrection("resubmit-qualification");
        returnBySpecialist(c);
        enableCorrectionProof();
        String path=newCorrection(c,0,"candidate");
        enableResubmitProof();
        var ops=SigningRegistrationQualification.CORRECTION_SELLER_OPERATIONS;
        String precheck=path+"/resubmit-qualification";
        http.perform(readReconfirm(precheck,123,41,101,2,1,ops)).andExpect(status().isConflict());
        confirmBoth(path,1,"candidate");
        http.perform(readReconfirm(precheck,456,42,101,2,1,ops)).andExpect(status().isForbidden());
        http.perform(readReconfirm(precheck,123,41,999,2,1,ops)).andExpect(status().isForbidden());
        http.perform(readReconfirm(precheck,123,41,101,2,1,SELLER_RECONFIRM)).andExpect(status().isForbidden());
        http.perform(readReconfirm(precheck,123,41,101,2,3,ops)).andExpect(status().isConflict());
        doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(pair).checkCorrection(any());
        http.perform(readReconfirm(precheck,123,41,101,2,1,ops)).andExpect(status().isForbidden());
        enableResubmitProof();
        doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(identity).verifyCorrectionQualification(any(),any());
        http.perform(readReconfirm(precheck,123,41,101,2,1,ops)).andExpect(status().isForbidden());
        enableResubmitProof();
        var qualified=accepted(http.perform(readReconfirm(precheck,123,41,101,2,1,ops)).andReturn());
        assertEquals(1, qualified.size());
        assertTrue(qualified.path("canResubmit").booleanValue());
        assertEquals(0,value("SELECT COUNT(*) FROM listing_signing_revision WHERE action='RESUBMIT'"));
        assertEquals(2,value("SELECT COUNT(*) FROM listing_signing_collaboration_correction_confirm"));
        accepted(http.perform(submit(path,123,41,2,1,"explicit",ops)).andReturn());
        http.perform(readReconfirm(precheck,123,41,101,2,1,ops)).andExpect(status().isConflict());
        assertEquals(1,value("SELECT COUNT(*) FROM listing_signing_revision WHERE action='RESUBMIT'"));
    }

    @Test
    void staleProposalRevocationAndChangeDuringResubmitNeverModifyTheOriginalHold() throws Exception {
        var c=registerForCorrection("resubmit-stale");
        returnBySpecialist(c);
        enableCorrectionProof();
        String former=newCorrection(c,0,"older");
        confirmBoth(former,1,"older");
        String current=newCorrection(c,1,"newer");
        confirmBoth(current,2,"newer");
        enableResubmitProof();
        var ops=SigningRegistrationQualification.CORRECTION_SELLER_OPERATIONS;
        http.perform(submit(former,123,41,2,1,"old",ops)).andExpect(status().isConflict());
        doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(pair).checkCorrection(any());
        http.perform(submit(current,123,41,2,2,"revoked",ops)).andExpect(status().isForbidden());
        doReturn(qualificationGrant()).when(pair).checkCorrection(any());
        doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(identity).verifyCorrectionQualification(any(),any());
        http.perform(submit(current,123,41,2,2,"identity-changed",ops)).andExpect(status().isForbidden());
        doAnswer(call -> {
            jdbc.update("UPDATE listing_info SET owner_customer_id=777 WHERE id=11");
            return Instant.now().getEpochSecond()+18;
        }).when(identity).verifyCorrectionQualification(any(),any());
        http.perform(submit(current,123,41,2,2,"rebound",ops)).andExpect(status().isConflict());
        assertEquals("CORRECTION_REQUIRED",jdbc.queryForObject("SELECT status FROM listing_signing_registration",String.class));
        assertEquals(c.hold(),jdbc.queryForObject("SELECT hold_id FROM listing_signing_primary_hold",String.class));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_signing_revision"));
    }

    @Test
    void cancelledSupplementReplayCannotAffectAnotherSigningOrItsHold() throws Exception {
        var c=registerForCorrection("resubmit-cancel");
        returnBySpecialist(c);
        enableCorrectionProof();
        enableResubmitProof();
        var path=newCorrection(c,0,"only-snapshot");
        confirmBoth(path,1,"confirmed");
        var ops=SigningRegistrationQualification.CORRECTION_SELLER_OPERATIONS;
        var receipt=accepted(http.perform(submit(path,123,41,2,1,"prior-submission",ops)).andReturn());
        var reviewer=List.of(ListingSigningCurrentVersionService.REVIEW_READ,ListingSigningCancellationService.OPERATION);
        var effective=accepted(http.perform(read(c.registration(),779,82,101,reviewer,false)).andReturn());
        assertEquals(receipt.path("registrationRevision"),effective.path("factsRevision"));
        assertEquals(322.10,effective.path("declaredPriceYuan").asDouble(),0.001);
        var body=json.writeValueAsBytes(Map.of("requestId","resubmit-cancelled","expectedRegistrationRevision",3,
                "holdId",c.hold(),"reason","隔离测试取消原补正"));
        accepted(http.perform(signedAs(body,reviewer,ids(82,101),c.registration()+"/cancel",false,"779",HttpMethod.POST)).andReturn());
        var next=readyToRegister(11,"after-cancel");
        var nextReceipt=accepted(http.perform(register(next,123,41,101,"second-signing",true,"300.00",REGISTER)).andReturn());
        http.perform(submit(path,123,41,2,1,"prior-submission",ops)).andExpect(status().isConflict());
        assertNotEquals(c.hold(),nextReceipt.path("holdId").asText());
        assertEquals(nextReceipt.path("holdId").asText(),jdbc.queryForObject("SELECT hold_id FROM listing_signing_primary_hold",String.class));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_signing_revision WHERE action='RESUBMIT'"));
    }

    @Test
    void evenMixedRoleParticipantsCannotReviewTheirOwnCaseAndSpecialistApprovesOnlyCurrentSupplement() throws Exception {
        var c=registerForCorrection("approval-separation");
        var reviewOps=List.of(ListingSigningCurrentVersionService.REVIEW_READ, ListingSigningApprovalService.OPERATION,
                ListingSigningCancellationService.OPERATION, ListingSigningReturnService.OPERATION);
        String queuePath="/listings/signing-review/queue";
        var original=accepted(http.perform(read(c.registration(),779,82,101,reviewOps,false)).andReturn());
        returnBySpecialist(c);
        enableCorrectionProof();
        var proposal=newCorrection(c,0,"approval-terms");
        confirmBoth(proposal,1,"approval-both");
        enableResubmitProof();
        accepted(http.perform(submit(proposal,123,41,2,1,"approval-submit",SigningRegistrationQualification.CORRECTION_SELLER_OPERATIONS)).andReturn());
        var updated=accepted(http.perform(read(c.registration(),779,82,101,reviewOps,false)).andReturn());
        assertEquals(3,updated.path("factsRevision").asInt());
        assertEquals(322.10,updated.path("declaredPriceYuan").asDouble(),0.001);
        for (long actor : List.of(123L,456L)) {
            long broker=actor==123L?41L:42L;
            for (boolean legacy : List.of(false,true)) {
                var queue=accepted(http.perform(read(queuePath,actor,broker,101,reviewOps,legacy)).andReturn());
                assertTrue(queue.path("items").isEmpty());
                http.perform(read(c.registration(),actor,broker,101,reviewOps,legacy)).andExpect(status().isForbidden());
                http.perform(specialistDecision(c,"approve",actor,broker,legacy,reviewOps,"no-self-approve",3,3,
                        updated.path("versionDigest").asText())).andExpect(status().isForbidden());
                http.perform(specialistDecision(c,"return",actor,broker,legacy,reviewOps,"no-self-return",3,0,""))
                        .andExpect(status().isForbidden());
                http.perform(specialistDecision(c,"cancel",actor,broker,legacy,reviewOps,"no-self-cancel",3,0,""))
                        .andExpect(status().isForbidden());
            }
        }
        http.perform(specialistDecision(c,"approve",779,82,false,reviewOps,"old-number",1,1,original.path("versionDigest").asText()))
                .andExpect(status().isConflict());
        http.perform(specialistDecision(c,"approve",779,82,false,reviewOps,"old-digest",3,3,original.path("versionDigest").asText()))
                .andExpect(status().isConflict());
        http.perform(specialistDecision(c,"approve",779,82,false,
                List.of(ListingSigningCurrentVersionService.REVIEW_READ), "read-only",3,3,updated.path("versionDigest").asText()))
                .andExpect(status().isForbidden());
        var approval=accepted(http.perform(specialistDecision(c,"approve",779,82,false,reviewOps,"good-approval",3,3,
                updated.path("versionDigest").asText())).andReturn());
        assertEquals(4,approval.path("registrationRevision").asInt());
        assertEquals(3,approval.path("factsRevision").asInt());
        assertEquals(c.hold(),approval.path("holdId").asText());
        assertEquals(approval,accepted(http.perform(specialistDecision(c,"approve",779,82,false,reviewOps,"good-approval",3,3,
                updated.path("versionDigest").asText())).andReturn()));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_signing_approval"));
        assertEquals(1,value("SELECT COUNT(*) FROM listing_signing_primary_hold"));
        assertEquals("ON_SALE",jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11",String.class));
        assertTrue(accepted(http.perform(read(queuePath,779,82,101,reviewOps,false)).andReturn()).path("items").isEmpty());
    }

    private MockHttpServletRequestBuilder specialistDecision(CorrectionCase c,String action,long actor,long broker,boolean admin,
            List<String> ops,String request,long revision,long facts,String digest) throws Exception {
        Map<String,Object> payload=new java.util.HashMap<>(Map.of("requestId",request,"holdId",c.hold(),
                "expectedRegistrationRevision",revision,"reason","隔离审核"));
        if (action.equals("approve")) {
            payload.put("expectedFactsRevision",facts);
            payload.put("versionDigest",digest);
        }
        return signedAs(json.writeValueAsBytes(payload),ops,ids(broker,101),c.registration()+"/"+action,admin,
                Long.toString(actor),HttpMethod.POST);
    }

    private String newCorrection(CorrectionCase c, int preceding, String request) throws Exception {
        var proposal=accepted(http.perform(propose(c.path(),123,41,101,2,preceding,request,"322.10",PREPARE_CORRECTION)).andReturn());
        return c.path()+"/"+proposal.path("proposalId").asText();
    }

    private void confirmBoth(String path, int version, String prefix) throws Exception {
        accepted(http.perform(reconfirm(path+"/confirmation",456,42,101,2,version,prefix+"-buy",BUYER_RECONFIRM)).andReturn());
        accepted(http.perform(reconfirm(path+"/confirmation",123,41,101,2,version,prefix+"-sell",SELLER_RECONFIRM)).andReturn());
    }

    private void enableResubmitProof() {
        doAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            var request=call.<SigningRegistrationQualification.CorrectionRequest>getArgument(0);
            assertEquals(11L, request.listingId());
            assertEquals(2L, request.registrationRevision());
            assertEquals(456L, request.buyerUserId());
            assertEquals(SELLER_PROOF, request.seller().attestationId());
            assertEquals(PROOF, request.buyer().attestationId());
            assertEquals(901L, request.seller().profileId());
            assertEquals(902L, request.buyer().profileId());
            return qualificationGrant();
        }).when(pair).checkCorrection(any());
        doAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return Instant.now().getEpochSecond()+18;
        }).when(identity).verifyCorrectionQualification(any(),any());
    }

    private MockHttpServletRequestBuilder submit(String path, long user, long broker, long base, long version,
                                                 String request, List<String> operations) throws Exception {
        return signedAs(json.writeValueAsBytes(Map.of("expectedRegistrationRevision",base,"expectedProposalVersion",version,
                "submitConfirmed",true,"requestId",request)),operations,ids(broker,101),path+"/resubmit",false,
                Long.toString(user),HttpMethod.POST);
    }

    private void enableCorrectionProof() {
        doAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals(2L, call.<Long>getArgument(3));
            assertTrue(call.<String>getArgument(6).matches("[a-f0-9]{64}"));
            boolean seller = call.getArgument(7);
            assertEquals(seller ? 901L : 902L, call.<Long>getArgument(8));
            assertEquals(seller ? 123L : 456L, AuthzRequestScope.actorId());
            return correctionProof(seller ? 901L : 902L, seller ? SELLER_PROOF : PROOF);
        }).when(identity).verifyCorrection(anyLong(),anyLong(),any(),anyLong(),any(),anyLong(),anyString(),anyBoolean(),anyLong());
    }

    private static ListingSigningCorrectionIdentityReceipt correctionProof(long profile, String attestation) {
        return new ListingSigningCorrectionIdentityReceipt(1,"fixture","e".repeat(64),Instant.now().getEpochSecond()+18,
                new ListingSigningIdentityReceipt.Party(profile,attestation,3));
    }

    private MockHttpServletRequestBuilder reconfirm(String path, long user, long broker, long company, long base, long proposal,
                                                    String request, List<String> ops) throws Exception {
        var body=json.writeValueAsBytes(Map.of("expectedRegistrationRevision",base,"expectedProposalVersion",proposal,
                "confirmed",true,"requestId",request));
        return signedAs(body,ops,ids(broker,company),path,false,Long.toString(user),HttpMethod.POST);
    }

    private MockHttpServletRequestBuilder readReconfirm(String path, long user, long broker, long company, long base, long proposal,
                                                        List<String> ops) {
        return signedFor("listing-master-service",new byte[0],ops,ids(broker,company),path,false,Long.toString(user),HttpMethod.GET,
                List.of(new RequestBinding.QueryParameter("expectedProposalVersion",Long.toString(proposal)),
                        new RequestBinding.QueryParameter("expectedRegistrationRevision",Long.toString(base))));
    }

    private CorrectionCase registerForCorrection(String tag) throws Exception {
        var path = readyToRegister(11, tag);
        enableRegistrationProof();
        var receipt=accepted(http.perform(register(path, 123, 41, 101, tag+"-register", true, "310.60", REGISTER)).andReturn());
        return new CorrectionCase("/listings/11/signing/registrations/" + receipt.path("signingId").asText(),
                receipt.path("holdId").asText(), path.substring(0, path.lastIndexOf('/')));
    }

    private void returnBySpecialist(CorrectionCase context) throws Exception {
        var body = json.writeValueAsBytes(Map.of("requestId", "return-to-correct", "holdId", context.hold(),
                "expectedRegistrationRevision", 1, "reason", "合成专项退回"));
        accepted(http.perform(signedAs(body, List.of(ListingSigningCurrentVersionService.REVIEW_READ, ListingSigningReturnService.OPERATION),
                ids(82,101), context.registration()+"/return", false, "779", HttpMethod.POST)).andReturn());
    }

    private MockHttpServletRequestBuilder propose(String path, long user, long broker, long company, int base, int old, String request,
                                                  String price, List<String> ops) throws Exception {
        var body=json.writeValueAsBytes(Map.of("expectedRegistrationRevision",base,"expectedProposalVersion",old,"requestId", request,
                "signedConfirmed",true,"signedAt",signedAt,"declaredPriceYuan",new java.math.BigDecimal(price),
                "evidenceNote","不对双方公开的合成附注","reason","合成补正原因"));
        return signedAs(body, ops, ids(broker,company), path, false, Long.toString(user), HttpMethod.POST);
    }

    private MockHttpServletRequestBuilder readCorrection(String path, long user, long broker, long company, long base, List<String> ops) {
        return signedFor("listing-master-service", new byte[0], ops, ids(broker,company), path, false, Long.toString(user),
                HttpMethod.GET, List.of(new RequestBinding.QueryParameter("expectedRegistrationRevision",Long.toString(base))));
    }

    private record CorrectionCase(String registration, String hold, String collaboration) {
        String path() {return registration+"/collaboration-corrections";}
    }

    private String readyToRegister(long listing, String prefix) throws Exception {
        var url = "/listings/" + listing + "/signing/collaborations";
        var invitation = signedAs(body(prefix + "-invite", 456, 5), INVITE, ids(41, 101), url, false, "123", HttpMethod.POST);
        var root = url + "/" + accepted(http.perform(invitation).andReturn()).path("collaborationId").asText();
        accepted(http.perform(confirm(root+"/buyer-confirmation", 456, 42, 101, 902, 1, prefix+"-buyer", CONFIRM)).andReturn());
        accepted(http.perform(sell(root+"/seller-confirmation", 123, 41, 101, 1, prefix+"-seller", CONFIRM_SELLER)).andReturn());
        return root + "/registration";
    }

    private MockHttpServletRequestBuilder register(String path, long actor, long broker, long company, String request,
                                                   boolean confirmed, String amount, List<String> ops) throws Exception {
        return register(path, actor, broker, company, request, confirmed, amount, ops, signedAt);
    }

    private MockHttpServletRequestBuilder register(String path, long actor, long broker, long company, String request,
                                                   boolean confirmed, String amount, List<String> ops, String declaredTime) throws Exception {
        return signedAs(json.writeValueAsBytes(Map.of("expectedCollaborationVersion", 1, "requestId", request,
                "signedConfirmed", confirmed, "signedAt", declaredTime, "declaredPriceYuan", new java.math.BigDecimal(amount),
                "evidenceNote", "合成签署声明，仅用于隔离测试")), ops, ids(broker, company), path, false, Long.toString(actor), HttpMethod.POST);
    }

    private void enableRegistrationProof() {
        when(pair.checkRegistration(any())).thenAnswer(call -> qualificationGrant());
        when(identity.verifyRegistrationQualification(any(), any())).thenAnswer(call -> Instant.now().getEpochSecond()+10);
    }

    private void assertWriteCounts(long count) {
        assertEquals(count, value("SELECT COUNT(*) FROM listing_signing_draft"));
        assertEquals(count, value("SELECT COUNT(*) FROM listing_signing_registration"));
        assertEquals(count, value("SELECT COUNT(*) FROM listing_signing_primary_hold"));
        assertEquals(count, value("SELECT COUNT(*) FROM listing_signing_collaboration_registration"));
    }

    private MockHttpServletRequestBuilder qualify(String path, long actor, long broker, long company, long version, List<String> ops) {
        return signedFor("listing-master-service", new byte[0], ops, ids(broker, company), path, false,
                Long.toString(actor), HttpMethod.GET,
                List.of(new RequestBinding.QueryParameter("expectedCollaborationVersion", Long.toString(version))));
    }

    private static SigningRegistrationQualification.Grant qualificationGrant() {
        long now = Instant.now().getEpochSecond();
        var proof = new CallerProof(SigningBrokerPair.LISTING, SigningBrokerPair.AUTH, AuthzRpcOperation.CHECK_SIGNING_REGISTRATION_PAIR,
                "fixture", "a".repeat(64), "A".repeat(43), now, now+20, AuthzContract.ALGORITHM, "fixture", null);
        return new SigningRegistrationQualification.Grant(proof,
                new SigningBrokerPair.Receipt(101, 41, 42, now+20, "unused", "unused"));
    }

    private String confirmationPath() throws Exception {
        return pathFor("invite-for-confirmation");
    }

    private String pathFor(String id) throws Exception {
        return PATH + "/" + accepted(http.perform(invite(id, 456, 5)).andReturn()).path("collaborationId").asText()
                + "/buyer-confirmation";
    }

    private MockHttpServletRequestBuilder confirm(String path, long user, long broker, long company, long profile,
                                                  int version, String id, List<String> ops) throws Exception {
        return signedAs(json.writeValueAsBytes(Map.of("buyerProfileId", profile, "expectedCollaborationVersion", version,
                "requestId", id)), ops, ids(broker, company), path, false, Long.toString(user), HttpMethod.POST);
    }

    private static ListingSigningBuyerReceipt buyerProof(long revision, long lifetime) {
        return new ListingSigningBuyerReceipt(1, "rpc", "b".repeat(64), Instant.now().getEpochSecond() + lifetime,
                new ListingSigningIdentityReceipt.Party(902, PROOF, revision));
    }

    private MockMvc endpoint(boolean enabled) {
        var props = new ListingAuthorizationProperties();
        props.setEnabled(true);
        props.setAuthorityPublicKeys(Map.of(KEY_ID, ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        var reviewScope = new ListingSigningReviewScopeProperties();
        reviewScope.setQueueCompanyIds(java.util.Set.of(101L));
        reviewScope.setApprovalEnabled(true);
        // 即使有人误配双身份和旧逐房授权，本笔专项也不能回到参与人手上。
        reviewScope.setGrants(List.of(new ListingSigningReviewScopeProperties.ScopeGrant(123,11,123L,null),
                new ListingSigningReviewScopeProperties.ScopeGrant(456,11,123L,null)));
        var cancelScope=new ListingSigningCancellationScopeProperties();
        cancelScope.setGrants(List.of(new ListingSigningCancellationScopeProperties.ScopeGrant(123,11,123L,null),
                new ListingSigningCancellationScopeProperties.ScopeGrant(456,11,123L,null)));
        var returnScope=new ListingSigningReturnScopeProperties();
        returnScope.setGrants(List.of(new ListingSigningReturnScopeProperties.ScopeGrant(123,11,123L,null),
                new ListingSigningReturnScopeProperties.ScopeGrant(456,11,123L,null)));
        var versions = new ListingSigningCurrentVersionService(jdbc, tx.getTransactionManager(), reviewScope, new com.bkanent.listing.config.ListingSigningReturnScopeProperties());
        versionsForAdoptedBuyer=versions;
        var cancellation = new ListingSigningCancellationService(jdbc, tx.getTransactionManager(),
                cancelScope, versions);
        var oldRegistration = new ListingSigningRegistrationService(jdbc, tx.getTransactionManager(),
                new ListingSigningPrecheckService(domain, identity));
        var corrections = new ListingSigningCollaborationCorrectionService(jdbc, tx.getTransactionManager(),
                versions, pair, identity, enabled);
        correctionsForDayStore = corrections;
        collaborationForDayStore = new ListingSigningCollaborationService(jdbc, tx.getTransactionManager(), pair, identity, enabled);
        return MockMvcBuilders.standaloneSetup(new ListingSigningCollaborationController(
                        collaborationForDayStore, corrections),
                new ListingSigningCancellationController(cancellation), new ListingSigningCurrentVersionController(versions),
                new ListingSigningApprovalController(new ListingSigningApprovalService(jdbc,tx.getTransactionManager(),reviewScope,versions)),
                new ListingSigningRevisionController(new ListingSigningReturnService(jdbc, tx.getTransactionManager(),
                        returnScope, versions), oldRegistration),
                new ListingSigningCollaborationCorrectionController(corrections))
                .setControllerAdvice(new AuthzRestExceptionHandler())
                .addFilters(new ListingAuthorizationIngressFilter(props)).build();
    }

    private void apply(String file) throws Exception {
        Path migration = Path.of("sql/migrations/" + file + ".sql");
        if (!Files.isRegularFile(migration)) migration = Path.of("..").resolve(migration);
        String ddl = Files.readString(migration);
        new ResourceDatabasePopulator(new ByteArrayResource(ddl.getBytes(StandardCharsets.UTF_8))).execute(jdbc.getDataSource());
    }

    private MockHttpServletRequestBuilder invite(String requestId, long buyer, int version) {
        return signedAs(body(requestId, buyer, version), INVITE, ids(41, 101), PATH, false, "123", HttpMethod.POST);
    }

    private MockHttpServletRequestBuilder read(String path, long user, long broker, long company, List<String> ops, boolean admin) {
        return signedAs(new byte[0], ops, ids(broker, company), path, admin, Long.toString(user), HttpMethod.GET);
    }

    private static Map<String, Long> ids(long broker, long company) {
        return Map.of("BROKER", broker, "COMPANY", company, "STORE", 8L);
    }

    private static byte[] body(String requestId, long buyer, int version) {
        return ("{\"requestId\":\"" + requestId + "\",\"buyerUserId\":" + buyer
                + ",\"expectedListingVersion\":" + version + "}").getBytes(StandardCharsets.UTF_8);
    }
}
