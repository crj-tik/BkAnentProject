package com.bkanent.customer.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bkanent.customer.entity.CustomerEntity;
import com.bkanent.customer.mapper.CustomerMapper;
import com.bkanent.customer.model.CustomerQueryRequest;
import com.bkanent.customer.service.impl.CustomerDomainServiceImpl;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class CustomerOwnerQueryTest {
    @Test
    void requestedBrokerNarrowsBothUserOwnerAndNullOwnerLegacyBranches() {
        String sql = query(82L, 123L, 41L);
        assertThat(sql).contains("broker_id = 82 AND (owner_user_id = 123 OR (owner_user_id IS NULL AND broker_id = 41) OR",
                "customer_profile_role r WHERE r.profile_id=customer_profile.id AND (r.owner_user_id=123 OR (r.owner_user_id IS NULL AND r.broker_id=41))");
    }

    @Test
    void noSignedBrokerMappingCannotUseRequestedBrokerAsLegacyProof() {
        assertThat(query(82L, 123L, null)).contains("broker_id = 82 AND (owner_user_id = 123 OR",
                "customer_profile_role r WHERE r.profile_id=customer_profile.id AND r.owner_user_id=123")
                .doesNotContain("IS NULL", "r.broker_id");
    }

    @Test
    void adminBrokerFilterIsStillAppliedWithoutAnOwnershipPredicate() {
        assertThat(query(82L, null, null)).contains("broker_id = 82").doesNotContain("owner_user_id");
    }

    @Test
    void ownerKeywordCannotMatchBuyerPreferenceField() {
        assertThat(query(82L,123L,41L,"OWNER","private")).contains("name","mobile").doesNotContain("preferred_area");
        assertThat(query(82L,123L,41L,"CUSTOMER","private")).contains("preferred_area");
    }

    private String query(Long requestedBroker, Long owner, Long signedBroker) {
        return query(requestedBroker,owner,signedBroker,null,null);
    }

    private String query(Long requestedBroker, Long owner, Long signedBroker,String role,String keyword) {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(),
                "customer-owner-query-test"), CustomerEntity.class);
        var mapper = mock(CustomerMapper.class);
        var service = new CustomerDomainServiceImpl();
        ReflectionTestUtils.setField(service, "baseMapper", mapper);
        service.searchProfiles(new CustomerQueryRequest(role, keyword, requestedBroker, null, null, null), owner, signedBroker);

        var captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper).selectList(captor.capture());
        var wrapper = (LambdaQueryWrapper<?>) captor.getValue();
        String sql = wrapper.getCustomSqlSegment();
        for (var param : wrapper.getParamNameValuePairs().entrySet()) {
            sql = sql.replace("#{ew.paramNameValuePairs." + param.getKey() + "}", param.getValue().toString());
        }
        return sql;
    }
}
