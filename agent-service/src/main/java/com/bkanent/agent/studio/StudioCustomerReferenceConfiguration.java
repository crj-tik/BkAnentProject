package com.bkanent.agent.studio;

import com.bkanent.common.rpc.CustomerStudioReferenceRpcService;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;

/** 仅 V3 隔离环境订阅最小客户引用接口，未启用 V3 的 V2 进程不新增服务依赖。 */
@Configuration
@Profile("!local")
@ConditionalOnProperty(name="agent.studio.v3.enabled",havingValue="true")
public class StudioCustomerReferenceConfiguration {
    @DubboReference(check=false,protocol="dubbo",retries=0,timeout=10000,parameters={"serialization=fastjson2ctor"})
    private CustomerStudioReferenceRpcService customerStudioReference;
    @Bean CustomerStudioReferenceRpcService customerStudioReferenceBridge(){return customerStudioReference;}
}
