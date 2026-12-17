package com.bkanent.agent.workflow;

import com.bkanent.common.authz.HandoffIsolatedAdminSupport;
import com.bkanent.common.authz.HandoffStoreSaveWitnessRpc;
import com.bkanent.common.security.ServiceIdentityCrypto;
import java.nio.file.Path;
import java.time.Clock;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods=false)
@Profile(HandoffIsolatedAdminSupport.PROFILE)
@ConditionalOnProperty(prefix="handoff.rehearsal",name="store-save-witness-enabled",havingValue="true")
class HandoffStoreSaveWitnessWorkerConfiguration {
    @DubboReference(group=HandoffStoreSaveWitnessRpc.GROUP,version=HandoffStoreSaveWitnessRpc.VERSION,check=false,
            retries=0,timeout=1200,parameters={"serialization=fastjson2ctor"})
    private HandoffStoreSaveWitnessRpc auth;

    @Bean(destroyMethod="close")
    HandoffStoreSaveWitnessWorker handoffStoreSaveWitnessWorker(Environment env) {
        HandoffIsolatedAdminSupport.requireLoopback(env);
        return new HandoffStoreSaveWitnessWorker(auth,Clock.systemUTC(),ServiceIdentityCrypto.loadPrivateKey(
                Path.of(env.getRequiredProperty("handoff.rehearsal.store-save-agent-private-key-file"))));
    }
}
