package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzException;
import com.bkanent.customer.converter.CustomerConverter;
import com.bkanent.customer.entity.CustomerEntity;
import org.mockito.ArgumentCaptor;
import com.bkanent.customer.model.CustomerUpsertRequest;
import com.bkanent.customer.service.impl.CustomerManagementServiceImpl;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class CustomerVersionedAuthorizationTest {
    @Test
    void brokerCanUpdateOnlyMappedCustomerAndCannotMoveItsBrokerOwnership() {
        var customers = mock(CustomerDomainService.class);
        var management = new CustomerManagementServiceImpl(customers, mock(CustomerFollowRecordDomainService.class),
                mock(OwnerEntrustRecordDomainService.class), mock(CustomerFavoriteListingDomainService.class),
                new CustomerConverter(), mock(ListingReadClient.class),
                mock(com.bkanent.customer.service.CustomerListingInquiryDomainService.class));
        var customer = new CustomerEntity();
        customer.setId(1L);
        customer.setBrokerId(41L);
        customer.setProfileType("BUYER");
        when(customers.getById(1L)).thenReturn(customer);
        var otherBrokerCustomer = new CustomerEntity();
        otherBrokerCustomer.setId(2L);
        otherBrokerCustomer.setBrokerId(82L);
        otherBrokerCustomer.setProfileType("BUYER");
        when(customers.getById(2L)).thenReturn(otherBrokerCustomer);

        var mismatchedBody = request(82L);
        try (var ignored = CustomerAuthzScopeFixture.open(false,
                List.of("customer.update.own"), java.util.Map.of("BROKER", 41L))) {
            assertThrows(AuthzException.class, () -> management.updateProfile(1L, mismatchedBody));
            assertThrows(AuthzException.class, () -> management.updateProfile(2L, request(null)));
        }
        verify(customers, never()).updateById(any());
    }

    @Test
    void absentProofStopsBeforeReadingCustomerAndCreateUsesSignedBrokerMapping() {
        var customers = mock(CustomerDomainService.class);
        var management = new CustomerManagementServiceImpl(customers, mock(CustomerFollowRecordDomainService.class),
                mock(OwnerEntrustRecordDomainService.class), mock(CustomerFavoriteListingDomainService.class),
                new CustomerConverter(), mock(ListingReadClient.class),
                mock(com.bkanent.customer.service.CustomerListingInquiryDomainService.class));
        assertThrows(AuthzException.class, () -> management.updateProfile(1L, request(null)));
        verifyNoInteractions(customers);

        try (var ignored = CustomerAuthzScopeFixture.open(false,
                List.of("customer.create"), java.util.Map.of("BROKER", 41L))) {
            assertThrows(AuthzException.class, () -> management.createProfile(request(82L)));
            verify(customers, never()).save(any());
        }
    }

    @Test
    void explicitOwnerUserIdOverridesLegacyBrokerForOwnResourceChecks() {
        var customers = mock(CustomerDomainService.class);
        var management = new CustomerManagementServiceImpl(customers, mock(CustomerFollowRecordDomainService.class),
                mock(OwnerEntrustRecordDomainService.class), mock(CustomerFavoriteListingDomainService.class),
                new CustomerConverter(), mock(ListingReadClient.class),
                mock(com.bkanent.customer.service.CustomerListingInquiryDomainService.class));
        var ownedByAnotherUser = new CustomerEntity();
        ownedByAnotherUser.setId(3L);
        ownedByAnotherUser.setBrokerId(41L);
        ownedByAnotherUser.setOwnerUserId(124L);
        ownedByAnotherUser.setProfileType("BUYER");
        when(customers.getById(3L)).thenReturn(ownedByAnotherUser);
        var ownedByActor = new CustomerEntity();
        ownedByActor.setId(4L);
        ownedByActor.setBrokerId(82L);
        ownedByActor.setOwnerUserId(123L);
        ownedByActor.setProfileType("CUSTOMER");
        when(customers.getById(4L)).thenReturn(ownedByActor);

        try (var ignored = CustomerAuthzScopeFixture.open(false,
                List.of("customer.update.own"), java.util.Map.of("BROKER", 41L))) {
            assertThrows(AuthzException.class, () -> management.updateProfile(3L, request(null)));
            assertDoesNotThrow(() -> management.updateProfile(4L, request(null)));
        }
        verify(customers).updateById(ownedByActor);
        verify(customers, never()).updateById(ownedByAnotherUser);
    }

    @Test
    void newlyCreatedCustomerOwnerComesFromVerifiedActor() {
        var customers = mock(CustomerDomainService.class);
        var management = new CustomerManagementServiceImpl(customers, mock(CustomerFollowRecordDomainService.class),
                mock(OwnerEntrustRecordDomainService.class), mock(CustomerFavoriteListingDomainService.class),
                new CustomerConverter(), mock(ListingReadClient.class),
                mock(com.bkanent.customer.service.CustomerListingInquiryDomainService.class));
        when(customers.save(any(CustomerEntity.class))).thenReturn(true);
        try (var ignored = CustomerAuthzScopeFixture.open(false,
                List.of("customer.create"), java.util.Map.of("BROKER", 41L))) {
            management.createProfile(request(null));
        }
        var captor = ArgumentCaptor.forClass(CustomerEntity.class);
        verify(customers).save(captor.capture());
        verify(customers).confirmSignedProfileCreation(captor.getValue());
        assertEquals(41L, captor.getValue().getBrokerId());
        assertEquals(123L, captor.getValue().getOwnerUserId());
    }

    @Test
    void followUsesVerifiedUcidEvenWhenLegacyCustomerBrokerChanged() {
        var customers = mock(CustomerDomainService.class);
        var follows = mock(CustomerFollowRecordDomainService.class);
        var management = new CustomerManagementServiceImpl(customers, follows,
                mock(OwnerEntrustRecordDomainService.class), mock(CustomerFavoriteListingDomainService.class),
                new CustomerConverter(), mock(ListingReadClient.class), mock(CustomerListingInquiryDomainService.class));
        var customer = new CustomerEntity();
        customer.setId(1L);
        customer.setOwnerUserId(123L);
        customer.setBrokerId(82L);
        when(customers.getById(1L)).thenReturn(customer);

        try (var ignored = CustomerAuthzScopeFixture.open(false,
                List.of("customer.follow.write.own"), java.util.Map.of("BROKER", 41L))) {
            management.addFollowRecord(1L, new com.bkanent.customer.model.CustomerFollowRecordRequest(
                    null, "PHONE", "电话跟进", null, null, null));
        }
        var captor = ArgumentCaptor.forClass(com.bkanent.customer.entity.CustomerFollowRecordEntity.class);
        verify(follows).save(captor.capture());
        assertEquals(123L, captor.getValue().getOwnerUserId());
        assertEquals(41L, captor.getValue().getBrokerId());
        assertEquals(123L, customer.getOwnerUserId());
        assertEquals(82L, customer.getBrokerId());
    }

    @Test
    void sameBrokerCannotAddFollowToAnotherUcidsCustomer() {
        var customers = mock(CustomerDomainService.class);
        var follows = mock(CustomerFollowRecordDomainService.class);
        var management = new CustomerManagementServiceImpl(customers, follows,
                mock(OwnerEntrustRecordDomainService.class), mock(CustomerFavoriteListingDomainService.class),
                new CustomerConverter(), mock(ListingReadClient.class), mock(CustomerListingInquiryDomainService.class));
        var customer = new CustomerEntity();
        customer.setId(1L);
        customer.setOwnerUserId(124L);
        customer.setBrokerId(41L);
        when(customers.getById(1L)).thenReturn(customer);
        try (var ignored = CustomerAuthzScopeFixture.open(false,
                List.of("customer.follow.write.own"), java.util.Map.of("BROKER", 41L))) {
            assertThrows(AuthzException.class, () -> management.addFollowRecord(1L,
                    new com.bkanent.customer.model.CustomerFollowRecordRequest(null, "PHONE", "电话跟进", null, null, null)));
        }
        verifyNoInteractions(follows);
    }

    private static CustomerUpsertRequest request(Long brokerId) {
        return new CustomerUpsertRequest("CUSTOMER", "客户", "13800000000", null, null, null,
                null, null, null, null, null, null, brokerId, null, null);
    }
}
