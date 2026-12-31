package com.bkanent.agent.studio;
import com.bkanent.common.rpc.StudioIndependentTextRpcService;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.*;
@Configuration(proxyBeanMethods=false)
@Profile("!local")
@ConditionalOnExpression("${agent.studio.v3.enabled:false} and ${agent.studio.v3.independent-text-enabled:false}")
public class StudioIndependentTextTransportConfiguration{
    @DubboReference(check=false,protocol="dubbo",group="studio-independent-marketing-text",version="1.0",timeout=10000,retries=0,
            parameters={"serialization=fastjson2ctor"})
    private StudioIndependentTextRpcService marketing;
    @Bean StudioIndependentTextRpcService studioIndependentTextRpcBridge(){return marketing;}
}
