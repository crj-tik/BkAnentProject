import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.rpc.MarketingContentRpcService;
import com.bkanent.common.model.PublishRequest;
import com.bkanent.common.serialize.Fastjson2ConstructorSerialization;
import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.bootstrap.DubboBootstrap;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;

public class PackagedPromotion76Rpc {
    public static void main(String[] args) {
        if (args.length != 1) throw new IllegalArgumentException("Marketing loopback port required");
        assertLegacyAgentDtoNotTransportable();
        var app = new ApplicationConfig("promotion76-private-probe");
        app.setQosEnable(false);
        var bootstrap = DubboBootstrap.getInstance().application(app)
                .registry(new RegistryConfig("N/A")).start();
        var marketing = reference(MarketingContentRpcService.class, args[0]);
        try {
            var content = marketing.get();
            for (long id : List.of(1L, 9223372036854760000L)) {
                requireDenied(() -> content.bindGeneratedAssets(id, List.of(), null, null, null));
            }
            System.out.println("PROMOTION76_NATIVE_REAL_MARKETING_DUBBO_WITHOUT_USER_DELEGATION_DENIED_BEFORE_WORK_OK");
        } finally {
            marketing.destroy();
            bootstrap.stop();
        }
    }

    private static void assertLegacyAgentDtoNotTransportable() {
        // 旧 Agent 入口无现行 Dubbo 消费者。不为验收恢复编解码，不把本地失败记作服务授权拒绝。
        var dto = new PublishRequest(1L, List.of("DOUYIN"), "isolated legacy draft test");
        try {
            new Fastjson2ConstructorSerialization().serialize(null, new ByteArrayOutputStream()).writeObject(dto);
        } catch (IOException failure) {
            if (failure.getCause() instanceof com.alibaba.fastjson2.JSONException cause
                    && ("not support none serializable class " + PublishRequest.class.getName()).equals(cause.getMessage())) {
                System.out.println("PROMOTION76_LEGACY_AGENT_STRICT_DUBBO_DTO_NOT_ENCODED_NOT_AN_AUTH_DECISION_OK");
                return;
            }
            throw new IllegalStateException("unexpected isolated legacy Agent serializer result");
        }
        throw new IllegalStateException("legacy Agent draft DTO unexpectedly transportable; review the retired binding");
    }

    private static <T> ReferenceConfig<T> reference(Class<T> type, String port) {
        if (!port.matches("[0-9]{1,5}") || Integer.parseInt(port) < 1024 || Integer.parseInt(port) > 65535)
            throw new IllegalArgumentException("invalid loopback port");
        var config = new ReferenceConfig<T>();
        config.setInterface(type);
        config.setUrl("dubbo://[::1]:" + port + "/" + type.getName() + "?serialization=fastjson2ctor");
        config.setTimeout(4000);
        config.setRetries(0);
        config.setCheck(true);
        return config;
    }

    private static void requireDenied(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException failure) {
            // Dubbo 合约不声明领域异常时可能保留异常名和固定码，而不是反序列化异常类。
            for (int depth = 0; depth < 6 && failure != null; depth++) {
                if (failure instanceof AuthzException auth && auth.code() == AuthzErrorCode.AUTHENTICATION_REQUIRED) return;
                String value = failure.getMessage();
                if (value != null && value.startsWith("com.bkanent.common.authz.AuthzException: AUTHENTICATION_REQUIRED")) return;
                if (!(failure.getCause() instanceof RuntimeException next)) break;
                failure = next;
            }
        }
        throw new IllegalStateException("expected a real authorization refusal, not an unavailable transport");
    }
}
