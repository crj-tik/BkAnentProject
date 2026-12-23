package com.bkanent.auth.authorization;

import com.bkanent.auth.config.AuthRoleCutoverProcess;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.*;

class AuthRoleCutoverProcessTest {
    @Test
    void ordinaryRuntimeRequiresVersionedAuthorizationAndCannotSelectOldFlagMode() {
        var env = new MockEnvironment();
        assertFalse(AuthRoleCutoverProcess.checkProcess(env,true));
        assertEquals("AUTH_VERSIONED_AUTHORIZATION_REQUIRED", assertThrows(IllegalStateException.class,
                () -> AuthRoleCutoverProcess.checkProcess(env,false)).getMessage());
    }

    @Test
    void onlyExplicitOfflineProfilesWithoutHttpRpcRegistryOrQosCanPerformCutover() {
        var env = new MockEnvironment();
        env.setActiveProfiles(AuthRoleCutoverProcess.PROFILE);
        assertThrows(IllegalStateException.class, () -> AuthRoleCutoverProcess.checkProcess(env,true));
        env.setProperty("spring.main.web-application-type","none");
        env.setProperty("dubbo.registry.address","N/A");
        env.setProperty("auth.token.revocation.provider","redis");
        env.setProperty("auth.token.allow-random-secret","false");
        for (String key : new String[]{"dubbo.provider.export","dubbo.application.qos-enable",
                "spring.cloud.nacos.discovery.enabled","spring.cloud.nacos.config.enabled",
                "spring.cloud.service-registry.auto-registration.enabled"}) env.setProperty(key,"false");
        assertTrue(AuthRoleCutoverProcess.checkProcess(env,true));
        for (String key : new String[]{"dubbo.provider.export","dubbo.application.qos-enable",
                "spring.cloud.nacos.discovery.enabled","spring.cloud.nacos.config.enabled",
                "spring.cloud.service-registry.auto-registration.enabled"}) {
            env.setProperty(key,"true");
            assertEquals("AUTH_ROLE_CUTOVER_OFFLINE_REQUIRED", assertThrows(IllegalStateException.class,
                    () -> AuthRoleCutoverProcess.checkProcess(env,true)).getMessage());
            env.setProperty(key,"false");
        }
        env.setProperty("auth.token.revocation.provider","memory");
        assertThrows(IllegalStateException.class, () -> AuthRoleCutoverProcess.checkProcess(env,true));
        env.setProperty("auth.token.revocation.provider","redis");
        env.setProperty("spring.main.web-application-type","servlet");
        assertThrows(IllegalStateException.class, () -> AuthRoleCutoverProcess.checkProcess(env,true));
    }
}
