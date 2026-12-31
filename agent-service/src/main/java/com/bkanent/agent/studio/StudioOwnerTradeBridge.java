package com.bkanent.agent.studio;
import com.bkanent.common.rpc.StudioOwnerTradeRpcService;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.context.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
@Configuration(value="studioOwnerTradeBridgeConfiguration",proxyBeanMethods=false)
@Profile("!local")
@ConditionalOnExpression("${agent.studio.v3.enabled:false} and ${agent.studio.v3.interview-enabled:false}")
public class StudioOwnerTradeBridge {
    @DubboReference(check=false,protocol="dubbo",group="studio-owner-trade",version="1.0",timeout=10000,retries=0,parameters={"serialization=fastjson2ctor"})
    private StudioOwnerTradeRpcService rpc;
    @Bean public StudioOwnerTradeRpcService studioOwnerTradeBridge(){return rpc;}
}
