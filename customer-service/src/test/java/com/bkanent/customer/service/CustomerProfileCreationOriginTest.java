package com.bkanent.customer.service;

import com.bkanent.common.authz.AuthzContract;
import com.bkanent.customer.entity.CustomerEntity;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class CustomerProfileCreationOriginTest {
    @Test
    void callerWithoutVerifiedOriginalIngressDoesNotCreateOrigin() {
        var jdbc = mock(JdbcTemplate.class);
        var profile = new CustomerEntity();
        profile.setId(1L);
        profile.setProfileType("CUSTOMER");
        profile.setOwnerUserId(123L);
        profile.setBrokerId(41L);
        try (var ignored = CustomerAuthzScopeFixture.open(false, List.of("customer.create"),
                Map.of("BROKER", 41L, AuthzContract.COMPANY_IDENTITY, 50L))) {
            new CustomerProfileCreationOrigin(jdbc).record(profile);
        }
        verifyNoInteractions(jdbc);
    }
}
