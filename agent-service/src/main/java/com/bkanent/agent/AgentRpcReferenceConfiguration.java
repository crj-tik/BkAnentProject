package com.bkanent.agent;

import com.bkanent.common.rpc.ListingMasterRpcService;
import com.bkanent.common.rpc.ListingBusinessSourceRpcService;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;

/**
 * AgentRpcReferenceConfiguration 配置类。
 */
@Configuration
@Profile("!local")
public class AgentRpcReferenceConfiguration {

    /**
     * 字段：listingMasterRpcService。
     */
    @DubboReference(check = false, protocol = "dubbo", retries = 0, timeout = 10000)
    private ListingMasterRpcService listingMasterRpcService;

    @DubboReference(check = false, protocol = "dubbo", retries = 0, timeout = 10000)
    private ListingBusinessSourceRpcService listingBusinessSourceRpcService;

    /**
     * 查询ingMasterRpcServiceBridge。
     */
    @Bean
    @Primary
    public ListingMasterRpcService listingMasterRpcServiceBridge() {
        return listingMasterRpcService;
    }

    @DubboReference(check=false, protocol="dubbo", retries=0,timeout=10000,parameters={"serialization=fastjson2ctor"})
    private com.bkanent.common.rpc.CustomerRecommendationSourceRpcService customerRecommendationSource;
    @DubboReference(check=false, protocol="dubbo", retries=0,timeout=10000,parameters={"serialization=fastjson2ctor"})
    private com.bkanent.common.rpc.ListingRecommendationSourceRpcService listingRecommendationSource;
    @Bean public com.bkanent.common.rpc.CustomerRecommendationSourceRpcService customerRecommendationSourceBridge(){return customerRecommendationSource;}
    @Bean public com.bkanent.common.rpc.ListingRecommendationSourceRpcService listingRecommendationSourceBridge(){return listingRecommendationSource;}
    @DubboReference(check=false, protocol="dubbo", retries=0,timeout=10000,parameters={"serialization=fastjson2ctor"})
    private com.bkanent.common.rpc.ReviewScopedDelegationRpcService scopedReviewDelegation;
    @Bean public com.bkanent.common.rpc.ReviewScopedDelegationRpcService scopedReviewDelegationBridge(){return scopedReviewDelegation;}


    @Bean
    public ListingBusinessSourceRpcService listingBusinessSourceRpcServiceBridge() {
        return listingBusinessSourceRpcService;
    }
}
