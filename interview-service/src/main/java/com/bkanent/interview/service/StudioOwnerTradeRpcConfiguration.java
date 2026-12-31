package com.bkanent.interview.service;
import com.bkanent.common.rpc.StudioOwnerTradeRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.interview.config.InterviewAuthorizationProperties;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import java.nio.file.Path;
import java.util.Map;
@Configuration(proxyBeanMethods=false)
@ConditionalOnExpression("${interview.studio-v3.enabled:false} and ${interview.owner-trade.enabled:false}")
public class StudioOwnerTradeRpcConfiguration {
    @Bean ServiceBean<StudioOwnerTradeRpcService> studioOwnerTradeRpc(ApplicationContext ctx,OwnerTradeInterviewService svc,
            InterviewOwnerTradeSourceClient source,OwnerTradeInterviewBindingStore bindings,InterviewAuthorizationService permissions,
            InterviewAuthorizationProperties auth,@Value("${interview.studio-v3.agent-key-id:agent-service-current}") String agentId,
            @Value("${interview.studio-v3.agent-public-key:}") String agentKey,@Value("${service.identity.key-id:interview-service-current}") String keyId,
            @Value("${service.identity.private-key-file:}") String keyFile){
        var b=new ServiceBean<StudioOwnerTradeRpcService>(ctx);b.setInterface(StudioOwnerTradeRpcService.class);
        b.setGroup("studio-owner-trade");b.setVersion("1.0");b.setSerialization("fastjson2ctor");b.setPreferSerialization("fastjson2ctor");
        b.setRef(new StudioOwnerTradeProvider(svc,source,bindings,permissions,auth.verificationKeys(),Map.of(agentId,ServiceIdentityCrypto.decodePublicKey(agentKey)),
                keyId,ServiceIdentityCrypto.loadPrivateKey(Path.of(keyFile))));return b;
    }
}
