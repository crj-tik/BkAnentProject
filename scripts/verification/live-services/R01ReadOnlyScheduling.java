package com.bkanent.memory.live;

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
    @Bean
    static BeanFactoryPostProcessor excludeScheduledWrites() {
        return beans -> {
            BeanDefinitionRegistry registry = (BeanDefinitionRegistry) beans;
            registry.removeBeanDefinition(TaskManagementConfigUtils.SCHEDULED_ANNOTATION_PROCESSOR_BEAN_NAME);
        };
    }
}
