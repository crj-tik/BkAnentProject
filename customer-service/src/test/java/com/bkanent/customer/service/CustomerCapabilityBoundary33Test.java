package com.bkanent.customer.service;

import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.controller.CustomerController;
import com.bkanent.customer.converter.CustomerConverter;
import com.bkanent.customer.entity.CustomerEntity;
import com.bkanent.customer.entity.CustomerFollowRecordEntity;
import com.bkanent.customer.entity.CustomerListingInquiryEntity;
import com.bkanent.customer.rpc.CustomerRpcServiceImpl;
import com.bkanent.customer.service.impl.CustomerManagementServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.security.KeyPairGenerator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CustomerCapabilityBoundary33Test {
    @Test
    void historicalGenericRpcRemainsClosedEvenWithCurrentLegitimateCustomerReadAndMatchPermissions(){
        // 保留兼容接口的明确停用；已合法登录的用户也须走当前受签业务入口。
        var delegate=mock(CustomerManagementService.class);
        var legacy=new CustomerRpcServiceImpl(delegate);
        try(var scope=CustomerAuthzScopeFixture.open(false,List.of("customer.read","customer.match.own"),Map.of("BROKER",41L))){
            assertEquals(AuthzErrorCode.AUTHENTICATION_REQUIRED,assertThrows(AuthzException.class,()->legacy.getCustomerProfile(9L)).code());
            assertEquals(AuthzErrorCode.AUTHENTICATION_REQUIRED,assertThrows(AuthzException.class,()->legacy.matchListingsForCustomer(9L)).code());
        }
        verifyNoInteractions(delegate);
    }

    @Test
    void actualSignedFollowHttpWritesOnlyFollowRecordAndReadsItWithOwnSeparatePermission() throws Exception {
        var profiles=mock(CustomerDomainService.class);var follows=mock(CustomerFollowRecordDomainService.class);
        var inquiries=mock(CustomerListingInquiryDomainService.class);var listing=mock(ListingReadClient.class);
        var buyer=new CustomerEntity();buyer.setId(9L);buyer.setProfileType("CUSTOMER");buyer.setBrokerId(41L);buyer.setOwnerUserId(123L);
        when(profiles.getById(9L)).thenReturn(buyer);
        var inquiry=new CustomerListingInquiryEntity();inquiry.setId(5L);inquiry.setCustomerId(9L);inquiry.setListingId(77L);
        inquiry.setBrokerId(41L);inquiry.setOwnerUserId(123L);inquiry.setStatus("OPEN");inquiry.setValidationState("CONFIRMED");
        when(inquiries.getById(5L)).thenReturn(inquiry);
        var saved=new AtomicReference<CustomerFollowRecordEntity>();
        when(follows.save(any(CustomerFollowRecordEntity.class))).thenAnswer(call->{var item=(CustomerFollowRecordEntity)call.getArgument(0);item.setId(50L);saved.set(item);return true;});
        when(follows.listByCustomerId(9L)).thenAnswer(call->List.of(saved.get()));
        var service=new CustomerManagementServiceImpl(profiles,follows,mock(OwnerEntrustRecordDomainService.class),
                mock(CustomerFavoriteListingDomainService.class),new CustomerConverter(),listing,inquiries);
        var keys=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var filter=new AuthzIngressFilter("/customers","customer-service",AuthzContract.MAX_BODY_BYTES,
                Map.of("f",ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        var mvc=MockMvcBuilders.standaloneSetup(new CustomerController(service,null))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(filter).build();
        String path="/customers/9/follow-records",body="{\"followType\":\"SHOWING\",\"content\":\"合成跟进备注\",\"resultTag\":\"INTERESTED\",\"inquiryId\":5}";
        // 登录、实际经纪身份和显式跟进读写权限是三项独立条件。
        mvc.perform(CustomerSignedHttpFixture.signed(keys,"GET",path,"",123,41,List.of())).andExpect(status().isForbidden());
        mvc.perform(CustomerSignedHttpFixture.signed(keys,"POST",path,body,123,41,List.of())).andExpect(status().isForbidden());
        mvc.perform(CustomerSignedHttpFixture.signed(keys,"POST",path,body,123,41,"customer.follow.write.own"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(50)).andExpect(jsonPath("$.data.inquiryId").value(5));
        mvc.perform(CustomerSignedHttpFixture.signed(keys,"GET",path,"",123,41,"customer.follow.read.own"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].followType").value("SHOWING"));
        // 明确授予跟进读的本人可读取；跟进写仍须真实经纪人身份，其他经办人不可据此读取。
        mvc.perform(CustomerSignedHttpFixture.signed(keys,"GET",path,"",123,Map.of(),List.of("customer.follow.read.own")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].id").value(50));
        mvc.perform(CustomerSignedHttpFixture.signed(keys,"POST",path,body,123,Map.of(),List.of("customer.follow.write.own")))
                .andExpect(status().isForbidden());
        mvc.perform(CustomerSignedHttpFixture.signed(keys,"GET",path,"",124,41,List.of("customer.follow.read.own")))
                .andExpect(status().isForbidden());
        // 通用SHOWING备注不等于正式实看、匹配或新咨询，不能隐式改原咨询状态。
        assertEquals(123L,saved.get().getOwnerUserId());assertEquals(41L,saved.get().getBrokerId());
        assertEquals("OPEN",inquiry.getStatus());assertEquals("CONFIRMED",inquiry.getValidationState());
        verify(follows,times(1)).save(any(CustomerFollowRecordEntity.class));verify(inquiries,times(1)).getById(5L);
        verifyNoMoreInteractions(inquiries);verifyNoInteractions(listing);
        System.out.println("KI296_REAL_SIGNED_ROLE_ONLY_FOLLOW_OWNER_READ_WRITE_BROKER_AND_EMPTY_ROLE_DENY_OK");
    }
}
