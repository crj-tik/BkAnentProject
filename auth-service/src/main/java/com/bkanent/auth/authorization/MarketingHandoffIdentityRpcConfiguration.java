package com.bkanent.auth.authorization;

import com.bkanent.auth.config.AuthAuthorizationProperties;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzRpcOperation;
import com.bkanent.common.authz.MarketingHandoffIdentityCommand;
import com.bkanent.common.authz.MarketingHandoffIdentityRpc;
import com.bkanent.common.security.ServiceIdentityCrypto;
import org.apache.dubbo.config.spring.ServiceBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import java.security.PublicKey;
import java.time.Clock;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

@Configuration(proxyBeanMethods = false)
@Profile("handoff-rehearsal")
@ConditionalOnProperty(prefix = "auth.authorization", name = {"enabled", "handoff-identity-rehearsal"}, havingValue = "true")
class MarketingHandoffIdentityRpcConfiguration {
    static final String GROUP = "marketing-handoff-rehearsal";
    static final String VERSION = "1.0";
    private static final AuthzRpcOperation OPERATION = AuthzRpcOperation.CHECK_MARKETING_HANDOFF_IDENTITY;

    @Bean
    ServiceBean<MarketingHandoffIdentityRpc> marketingHandoffIdentityRpc(AuthorizationRepository repository,
                                                                        AuthAuthorizationProperties properties,
                                                                        ApplicationContext context) {
        var service = new ServiceBean<MarketingHandoffIdentityRpc>(context);
        service.setInterface(MarketingHandoffIdentityRpc.class);
        service.setRef(provider(repository, properties));
        service.setGroup(GROUP);
        service.setVersion(VERSION);
        // 与受管 Auth RPC 一致，按构造器还原不可变签名对象，不能降级为普通反序列化。
        service.setSerialization("fastjson2ctor");
        service.setPreferSerialization("fastjson2ctor");
        // 只导出 JVM 内演习服务，不挂网络协议、注册中心或网关。
        service.setScope("local");
        service.setRegister(false);
        return service;
    }

    static MarketingHandoffIdentityRpc provider(AuthorizationRepository repository, AuthAuthorizationProperties properties) {
        var keys = new HashMap<String, PublicKey>();
        var permissions = new HashMap<String, Set<String>>();
        properties.getTrustedCallers().forEach((id, caller) -> {
            if (!MarketingHandoffIdentityAdmission.CALLER.equals(caller.getService())
                    || !caller.getAudiences().contains(MarketingHandoffIdentityAdmission.CALLER)
                    || !caller.getOperations().contains(OPERATION.name())
                    || Arrays.stream(MarketingHandoffIdentityCommand.Action.values())
                    .noneMatch(action -> caller.getPermissionCodes().contains(action.operation()))) return;
            keys.put(id, ServiceIdentityCrypto.decodePublicKey(caller.getPublicKey()));
            permissions.put(id, Set.copyOf(caller.getPermissionCodes()));
        });
        if (keys.isEmpty()) {
            throw new IllegalStateException("交接身份核验演习缺少营销服务专项许可");
        }
        var grants = Map.copyOf(permissions);
        var keyId = properties.getResponseKeyId();
        if (keyId == null || !keyId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,95}")) {
            throw new IllegalStateException("交接身份核验演习缺少有效的回执密钥标识");
        }
        var signer = properties.signingKey();
        var authority = ServiceIdentityCrypto.decodePublicKey(properties.getResponsePublicKey());
        byte[] check = new byte[0];
        String domain = "bkanent:auth:handoff-signing-key-check:v1";
        if (keys.containsValue(authority) || !ServiceIdentityCrypto.verify(domain, ServiceIdentityCrypto.ED25519, check,
                ServiceIdentityCrypto.sign(domain, ServiceIdentityCrypto.ED25519, check, signer), authority)) {
            throw new IllegalStateException("交接身份核验演习的签名密钥配置不匹配");
        }
        var admission = new MarketingHandoffIdentityAdmission(repository, Map.of(keyId, authority),
                keys, Set.of(OPERATION), Clock.systemUTC());
        return (command, original, digest, ingress, proof) -> {
            // 即使服务持有调用凭证，也只允许该密钥获准的动作；人员专项权限仍由目录重新核验。
            if (command == null || proof == null
                    || !grants.getOrDefault(proof.keyId(), Set.of()).contains(command.action().operation())) {
                throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED);
            }
            try {
                return admission.checkAndIssue(command, original, digest, ingress, proof, keyId, signer);
            } catch (AuthzException e) {
                throw e;
            } catch (RuntimeException e) {
                throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
            }
        };
    }
}
