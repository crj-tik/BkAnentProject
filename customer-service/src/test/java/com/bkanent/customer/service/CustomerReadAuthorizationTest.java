package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRequestScope;
import com.bkanent.customer.converter.CustomerConverter;
import com.bkanent.customer.entity.CustomerEntity;
import com.bkanent.customer.entity.CustomerFollowRecordEntity;
import com.bkanent.customer.model.CustomerQueryRequest;
import com.bkanent.customer.service.impl.CustomerManagementServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class CustomerReadAuthorizationTest {
    private static final Map<String, Long> BROKER = Map.of("BROKER", 41L, "STORE", 7L);
    private static final List<String> ALL_READS = List.of("customer.read.all", "customer.match.all",
            "customer.follow.read.all", "customer.entrust.read.all", "customer.favorite.read.all");

    private final CustomerDomainService customers = mock(CustomerDomainService.class);
    private final CustomerFollowRecordDomainService follows = mock(CustomerFollowRecordDomainService.class);
    private final OwnerEntrustRecordDomainService entrusts = mock(OwnerEntrustRecordDomainService.class);
    private final CustomerFavoriteListingDomainService favorites = mock(CustomerFavoriteListingDomainService.class);
    private final ListingReadClient listings = mock(ListingReadClient.class);
    private final CustomerManagementServiceImpl management = new CustomerManagementServiceImpl(customers, follows,
            entrusts, favorites, new CustomerConverter(), listings, mock(CustomerListingInquiryDomainService.class));

    @Test
    void searchSeparatesRequestedBrokerFromVerifiedScopeAndRequiresExactProfileWideRead() {
        var query = new CustomerQueryRequest("CUSTOMER", "地区", 82L, null, null, null);
        try (var ignored = CustomerAuthzScopeFixture.open(false, List.of("customer.read"), BROKER)) {
            management.searchProfiles(query);
            management.searchProfiles(null);
            verify(customers).searchProfiles(query, 123L, 41L);
            verify(customers).searchProfiles(new CustomerQueryRequest(null, null, null, null, null, null), 123L, 41L);
        }
        try (var ignored = CustomerAuthzScopeFixture.open(false, List.of("customer.read.all"), BROKER)) {
            management.searchProfiles(query);
            verify(customers).searchProfiles(query, null, null);
        }
        try (var ignored = CustomerAuthzScopeFixture.open(true, List.of("customer.read", "customer.match.all"), Map.of())) {
            management.searchProfiles(query);
            verify(customers).searchProfiles(query, 123L, null);
        }
        try (var ignored = CustomerAuthzScopeFixture.open(true, List.of("customer.read.all"), Map.of())) {
            management.searchProfiles(query);
            verify(customers, times(2)).searchProfiles(query, null, null);
        }
        try (var ignored = CustomerAuthzScopeFixture.open(true, List.of("customer.match.all"), Map.of())) {
            denied(() -> management.searchProfiles(query));
            verifyNoMoreInteractions(customers);
        }
    }

    @Test
    void exactProfileWideReadDoesNotExpandIndependentReadsEvenWithTheSameBroker() {
        customer(1L, 124L, 41L);
        var independent = new java.util.ArrayList<>(List.of("customer.read.all"));
        independent.remove("customer.match.all");
        independent.add("customer.match.own");
        try (var ignored = CustomerAuthzScopeFixture.open(false, independent, BROKER)) {
            var detail = management.getCustomerDetail(1L);
            assertThat(detail.profile().id()).isEqualTo(1L);
            assertThat(detail.followRecords()).isEmpty();
            assertThat(detail.entrustRecords()).isEmpty();
            assertThat(detail.favoriteListings()).isEmpty();
            verify(customers).requireCurrentProfileRoleRead(any(CustomerEntity.class),
                    eq("customer.read.all"), eq("customer.read.all"));
            denied(() -> management.matchListings(1L));
            denied(() -> management.listFollowRecords(1L));
            denied(() -> management.listEntrusts(1L));
            denied(() -> management.listFavorites(1L));
        }
        verifyNoInteractions(follows, entrusts, favorites, listings);
    }

    @Test
    void ownProfileAndIndependentOrdinaryOperationsReadOwnLegacyButNotAnUnmappedLegacyRow() {
        customer(1L, 123L, 82L);
        customer(2L, null, 41L);
        customer(3L, null, 82L);
        var ownProfile = new java.util.ArrayList<>(ALL_READS);
        ownProfile.remove("customer.read.all");
        ownProfile.remove("customer.match.all");
        ownProfile.add("customer.read");
        ownProfile.add("customer.match.own");
        try (var ignored = CustomerAuthzScopeFixture.open(false, ownProfile, BROKER)) {
            var user = new ListingReadClient.UserRead("123", null, AuthzRequestScope.requireCurrent());
            when(listings.authenticate()).thenReturn(user);
            for (long id : List.of(1L, 2L)) {
                assertThat(management.getCustomerDetail(id).profile().id()).isEqualTo(id);
                verify(follows).listByCustomerId(id);
                verify(entrusts).listByCustomerId(id);
                verify(favorites).listByCustomerId(id);
                management.matchListings(id);
            }
            denied(() -> management.getCustomerDetail(3L));
            denied(() -> management.matchListings(3L));
            verify(listings, times(2)).authenticate();
            verify(listings, times(2)).search("天河", user);
        }
        try (var ignored = CustomerAuthzScopeFixture.open(false, List.of("customer.read"), Map.of())) {
            assertThat(management.getCustomerDetail(1L).profile().id()).isEqualTo(1L);
            denied(() -> management.getCustomerDetail(2L));
        }
    }

    @Test
    void detailOnlyReadsAuthorizedSubresourcesAndDirectReadsEnforceTheirOwnOperations() {
        customer(1L, 124L, 41L);
        var record = new CustomerFollowRecordEntity();
        record.setContent("已跟进");
        when(follows.listByCustomerId(1L)).thenReturn(List.of(record));
        try (var ignored = CustomerAuthzScopeFixture.open(true, List.of("customer.read.all", "customer.follow.read.all",
                "customer.entrust.read.own", "customer.match.own"), BROKER)) {
            var detail = management.getCustomerDetail(1L);
            assertThat(detail.profile().id()).isEqualTo(1L);
            assertThat(detail.followRecords()).singleElement().satisfies(row -> assertThat(row.content()).isEqualTo("已跟进"));
            assertThat(detail.entrustRecords()).isEmpty();
            assertThat(detail.favoriteListings()).isEmpty();
            assertThat(management.listFollowRecords(1L)).isEqualTo(detail.followRecords());
            denied(() -> management.listEntrusts(1L));
            denied(() -> management.listFavorites(1L));
            denied(() -> management.matchListings(1L));
        }
        verifyNoInteractions(entrusts, favorites, listings);
        try (var ignored = CustomerAuthzScopeFixture.open(false, List.of("customer.follow.read.all"), BROKER)) {
            assertThat(management.listFollowRecords(1L)).hasSize(1);
            verify(customers, atLeastOnce()).requireCurrentProfileRoleRead(any(),eq("customer.follow.read.all"),eq("customer.follow.read.all"));
        }
        verify(follows, times(3)).listByCustomerId(1L);
    }

    @Test
    void scopedPlatformSubresourceReadsDoNotRequireOrGrantProfileRead() {
        customer(1L, 124L, 82L);
        try (var ignored = CustomerAuthzScopeFixture.open(true,
                List.of("customer.entrust.read.all", "customer.favorite.read.all"), Map.of())) {
            management.listEntrusts(1L);
            management.listFavorites(1L);
            verify(entrusts).listByCustomerId(1L);
            verify(favorites).listByCustomerId(1L);
            denied(() -> management.listFollowRecords(1L));
            denied(() -> management.getCustomerDetail(1L));
            verifyNoInteractions(follows);
        }
    }

    @Test
    void exactMatchPermissionForAnyRoleDoesNotConferDetailOrOtherOperations() {
        customer(1L, 124L, 82L);
        try (var ignored = CustomerAuthzScopeFixture.open(true, List.of("customer.match.all"), Map.of())) {
            var user = new ListingReadClient.UserRead("123", null, AuthzRequestScope.requireCurrent());
            when(listings.authenticate()).thenReturn(user);
            management.matchListings(1L);
            verify(listings).authenticate();
            verify(listings).search("天河", user);
            denied(() -> management.getCustomerDetail(1L));
        }
        try (var ignored = CustomerAuthzScopeFixture.open(false, List.of("customer.match.all"), BROKER)) {
            var user = new ListingReadClient.UserRead("123", null, AuthzRequestScope.requireCurrent());
            when(listings.authenticate()).thenReturn(user);
            management.matchListings(1L);
            verify(listings, times(2)).authenticate();
            verify(listings).search("天河", user);
            denied(() -> management.getCustomerDetail(1L));
        }
        try (var ignored = CustomerAuthzScopeFixture.open(false, List.of("customer.read.all", "customer.match.own"), BROKER)) {
            denied(() -> management.matchListings(1L));
        }
        try (var ignored = CustomerAuthzScopeFixture.open(true, List.of("customer.match.own"), BROKER)) {
            denied(() -> management.matchListings(1L));
        }
        verify(customers, times(2)).requireCurrentProfileRoleRead(any(CustomerEntity.class),
                eq("customer.match.all"),eq("customer.match.all"));
        verifyNoMoreInteractions(listings);
    }

    @Test
    void roleOrCompanySourceFailureStopsBeforeListingRpcEvenForExplicitMatchRole() {
        customer(1L, 124L, 82L);
        doThrow(new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE)).when(customers)
                .requireCurrentProfileRoleRead(any(CustomerEntity.class),eq("customer.match.all"),eq("customer.match.all"));
        try (var ignored = CustomerAuthzScopeFixture.open(false, List.of("customer.match.all"), BROKER)) {
            assertThat(assertThrows(AuthzException.class,() -> management.matchListings(1L)).code())
                    .isEqualTo(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
        }
        verifyNoInteractions(listings);
    }

    @Test
    void profileWideReadRequiresTheCurrentExactGrantAndIsNotInheritedFromAdministratorOrOtherOperation() {
        customer(1L, 124L, 82L);
        try (var ignored = CustomerAuthzScopeFixture.open(false, List.of("customer.read.all"), BROKER)) {
            assertThat(management.getCustomerDetail(1L).profile().id()).isEqualTo(1L);
        }
        try (var ignored = CustomerAuthzScopeFixture.open(false, List.of("customer.read"), BROKER)) {
            denied(() -> management.getCustomerDetail(1L));
        }
        try (var ignored = CustomerAuthzScopeFixture.open(true, List.of("customer.read"), Map.of())) {
            denied(() -> management.getCustomerDetail(1L));
        }
        verifyNoInteractions(follows, entrusts, favorites, listings);
    }

    @Test
    void readGrantsDoNotAllowWritesEvenOnOwnCustomer() {
        customer(1L, 123L, 41L);
        try (var ignored = CustomerAuthzScopeFixture.open(true, ALL_READS, BROKER)) {
            denied(() -> management.deleteProfile(1L));
            denied(() -> management.removeFavorite(1L, 2L));
        }
        verifyNoInteractions(customers, favorites);
    }

    @Test
    void existingManagementHttpStillReturnsOriginalMatchFieldsWithoutPretendingFullWorkflowResult() throws Exception {
        customer(1L,123L,41L);
        customers.getById(1L).setPreferredLayout("三房");
        var listing=new com.bkanent.common.model.ListingDTO(91L,"合成房源","天河合成地址","三房",
                new java.math.BigDecimal("80"),new java.math.BigDecimal("100"),"ON_SALE",null,null,null,null,null);
        try(var ignored=CustomerAuthzScopeFixture.open(false,List.of("customer.match.own"),BROKER)){
            var user=new ListingReadClient.UserRead("123",null,AuthzRequestScope.requireCurrent());
            when(listings.authenticate()).thenReturn(user);
            when(listings.search("天河",user)).thenReturn(List.of(listing));
            var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                    new com.bkanent.customer.controller.CustomerController(management,null)).build();
            var response=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/customers/1/matched-listings"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn();
            var row=new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.getResponse().getContentAsString()).at("/data/0");
            var names=new java.util.HashSet<String>();row.fieldNames().forEachRemaining(names::add);
            assertThat(names).containsExactlyInAnyOrder("customerId","listing","matchReason","matchScore");
            assertThat(row.at("/listing/id").longValue()).isEqualTo(91L);
            assertThat(row.path("matchScore").intValue()).isEqualTo(70);
            assertThat(row.path("matchReason").asText()).isNotBlank();
        }
    }

    private void customer(long id, Long ownerUserId, Long brokerId) {
        var customer = new CustomerEntity();
        customer.setId(id);
        customer.setProfileType("CUSTOMER");
        customer.setOwnerUserId(ownerUserId);
        customer.setBrokerId(brokerId);
        customer.setPreferredArea("天河");
        when(customers.getById(id)).thenReturn(customer);
    }

    private static void denied(Executable request) {
        assertThat(assertThrows(AuthzException.class, request).code()).isEqualTo(AuthzErrorCode.PERMISSION_DENIED);
    }
}
