package com.bkanent.memory.live;

import com.bkanent.common.rpc.MemoryRagRetrievalRpcService;
import com.bkanent.common.rpc.RagIndexRpcService;
import com.bkanent.common.rpc.RagRetrievalRpcService;
import org.apache.dubbo.config.ReferenceConfig;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationRunner;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.config.TaskManagementConfigUtils;

/** 仅在只读联调进程中不启动周期写任务。保留鉴权、并发控制和同步业务方法。 */
@Configuration
@Profile("t05-r01-readonly & t05-live-candidate")
public class R01ReadOnlyScheduling {
    /** 仅解析三个延迟引用，建立真实订阅。不得调用检索、索引或管理方法来代替就绪检查。 */
    @Bean
    ApplicationRunner warmSubscriptions(
            @Qualifier("memoryRetrievalReference") ReferenceConfig<RagRetrievalRpcService> retrieval,
            @Qualifier("memoryDomainRetrievalReference") ReferenceConfig<MemoryRagRetrievalRpcService> domain,
            @Qualifier("memoryIndexReference") ReferenceConfig<RagIndexRpcService> index) {
        return args -> {
            retrieval.get();
            domain.get();
            index.get();
        };
    }

    @Bean
    static BeanFactoryPostProcessor excludeScheduledWrites() {
        return beans -> {
            BeanDefinitionRegistry registry = (BeanDefinitionRegistry) beans;
            registry.removeBeanDefinition(TaskManagementConfigUtils.SCHEDULED_ANNOTATION_PROCESSOR_BEAN_NAME);
        };
    }
}
