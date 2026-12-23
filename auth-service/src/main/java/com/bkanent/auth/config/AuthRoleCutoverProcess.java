package com.bkanent.auth.config;

import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/** 新正式 Auth 不允许从数据库的历史兼容模式或无签授权启动。 */
public final class AuthRoleCutoverProcess {
    public static final String PROFILE = "auth-role-cutover-offline";

    private AuthRoleCutoverProcess() {}

    public static boolean checkProcess(Environment env, boolean versionedAuthorization) {
        if (!versionedAuthorization) throw new IllegalStateException("AUTH_VERSIONED_AUTHORIZATION_REQUIRED");
        if (!env.acceptsProfiles(Profiles.of(PROFILE))) return false;
        // 只允许无 Web、无 Dubbo 导出、无服务发现的单次本机迁移程序，绝不向业务签发。
        if (!"none".equals(env.getProperty("spring.main.web-application-type"))
                || !"N/A".equals(env.getProperty("dubbo.registry.address"))
                // 跨进程沿用真实吊销记录和受控签发密钥；禁止重新生成本机令牌环境。
                || !"redis".equals(env.getProperty("auth.token.revocation.provider"))
                || !off(env, "auth.token.allow-random-secret")
                || !off(env, "dubbo.provider.export") || !off(env, "dubbo.application.qos-enable")
                || !off(env, "spring.cloud.nacos.discovery.enabled") || !off(env, "spring.cloud.nacos.config.enabled")
                || !off(env, "spring.cloud.service-registry.auto-registration.enabled"))
            throw new IllegalStateException("AUTH_ROLE_CUTOVER_OFFLINE_REQUIRED");
        return true;
    }

    private static boolean off(Environment env, String name) { return "false".equals(env.getProperty(name)); }
}
