package com.bkanent.agent.live;

import com.bkanent.common.rpc.RagListingDomainRpcService;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/** 同一 Dubbo 引用和本地桥接 Bean 必须指向同一个代理。仅选择已装配的桥，不替换 RPC 实现。 */
@Configuration
@Profile("t05-live-candidate & t05-r01-readonly")
public class R01AgentBridge {
    @Bean
    static BeanFactoryPostProcessor selectListingBridge() {
        return factory -> factory.getBeanDefinition("ragListingDomainBridge").setPrimary(true);
    }

    @Bean
    ApplicationRunner verifyListingBridge(ApplicationContext context) {
        return args -> {
            var beans = context.getBeansOfType(RagListingDomainRpcService.class);
            var selected = context.getBean(RagListingDomainRpcService.class);
            if (selected != beans.get("ragListingDomainBridge") || beans.values().stream().anyMatch(v -> v != selected)) {
                throw new IllegalStateException("房源领域 RPC 存在不同的服务引用");
            }
            System.out.println("T05 LISTING_REFERENCE " + beans.keySet());
        };
    }
}
