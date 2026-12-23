package com.bkanent.customer.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.bkanent.common.authz.*;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.customer.controller.CustomerController;
import com.bkanent.customer.converter.CustomerConverter;
import com.bkanent.customer.entity.CustomerEntity;
import com.bkanent.customer.entity.OwnerEntrustRecordEntity;
import com.bkanent.customer.service.impl.CustomerManagementServiceImpl;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.security.KeyPairGenerator;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CustomerEntrustSignedHttpTest {
    @Test
    void existingSignedEndpointCreatesThenBindsTheExactRecordAndCannotRebindOrUseAnotherOwner() throws Exception {
        // 独立 MVC 夹具没有容器注册 mapper，先初始化本接口的两种实体列映射。
        var mapper = new MapperBuilderAssistant(new MybatisConfiguration(), "customer-entrust-signed-http-test");
        TableInfoHelper.initTableInfo(mapper, CustomerEntity.class);
        TableInfoHelper.initTableInfo(mapper, OwnerEntrustRecordEntity.class);
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var profiles = mock(CustomerDomainService.class);
        var entrusts = mock(OwnerEntrustRecordDomainService.class);
        var listings = mock(ListingInquiryVerifyClient.class);
        var customer = new CustomerEntity();
        customer.setId(15L);
        customer.setProfileType("OWNER");
        customer.setOwnerUserId(42L);
        customer.setBrokerId(84L);
        when(profiles.getById(15L)).thenReturn(customer);
        when(entrusts.list(any(LambdaQueryWrapper.class))).thenReturn(List.of());
        when(entrusts.save(any(OwnerEntrustRecordEntity.class))).thenAnswer(call -> {
            var row = (OwnerEntrustRecordEntity) call.getArgument(0);
            row.setId(80L);
            when(entrusts.getOne(any(LambdaQueryWrapper.class))).thenReturn(row);
            return true;
        });
        when(entrusts.update(any(LambdaUpdateWrapper.class))).thenReturn(true);
        var ownerService = new CustomerManagementServiceImpl(profiles, null, entrusts, null,
                new CustomerConverter(), null, null);
        ReflectionTestUtils.invokeMethod(ownerService, "bindEntrustListings", listings);
        var filter = new AuthzIngressFilter("/customers", "customer-service", AuthzContract.MAX_BODY_BYTES,
                Map.of("f", ServiceIdentityCrypto.encodePublicKey(keys.getPublic())));
        var mvc = MockMvcBuilders.standaloneSetup(new CustomerController(ownerService, null))
                .setControllerAdvice(new AuthzRestExceptionHandler()).addFilters(filter).build();
        String path="/customers/15/entrusts", role="customer.entrust.write.own";
        String initial="{\"contractNo\":\"SYNTHETIC-ENTRUST\",\"status\":\"ACTIVE\"}";
        String binds="{\"entrustId\":80,\"listingId\":11}";
        mvc.perform(CustomerSignedHttpFixture.signed(keys,"POST",path,initial,42,84,role))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(80))
                .andExpect(jsonPath("$.data.listingId").value(nullValue()));
        mvc.perform(CustomerSignedHttpFixture.signed(keys,"POST",path,binds,77,84,role))
                .andExpect(status().isForbidden());
        mvc.perform(CustomerSignedHttpFixture.signed(keys,"POST",path,binds,42,85,role))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.listingId").value(11))
                .andExpect(jsonPath("$.data.contractNo").value("SYNTHETIC-ENTRUST"));
        mvc.perform(CustomerSignedHttpFixture.signed(keys,"POST",path,binds,42,85,role))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(80));
        mvc.perform(CustomerSignedHttpFixture.signed(keys,"POST",path,
                        "{\"entrustId\":80,\"listingId\":12}",42,85,role))
                .andExpect(status().isConflict());
        verify(listings).requireOwnerEntrust(15L,42L,80L,11L);
        verifyNoMoreInteractions(listings);
        verify(entrusts,times(1)).update(any(LambdaUpdateWrapper.class));
    }
}
