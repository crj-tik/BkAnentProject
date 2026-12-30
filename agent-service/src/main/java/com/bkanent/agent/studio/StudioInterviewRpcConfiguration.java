package com.bkanent.agent.studio;
import com.bkanent.common.rpc.StudioInterviewRpcService;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;

@Configuration
@Profile("!local")
@ConditionalOnExpression("${agent.studio.v3.enabled:false} and ${agent.studio.v3.interview-enabled:false}")
public class StudioInterviewRpcConfiguration {
    @DubboReference(check=false,protocol="dubbo",group="studio-ordinary-interview",version="1.0",timeout=10000,retries=0,parameters={"serialization=fastjson2ctor"})
    private StudioInterviewRpcService interview;
    @Bean public StudioInterviewRpcService studioInterviewRpcBridge(){return interview;}
}
