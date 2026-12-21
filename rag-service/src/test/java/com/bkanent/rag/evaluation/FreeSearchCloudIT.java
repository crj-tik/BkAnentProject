package com.bkanent.rag.evaluation;

import com.bkanent.rag.security.http.RagEndpointPolicy;
import com.bkanent.rag.security.http.RagHttpPolicyConfiguration;
import com.bkanent.rag.security.http.RagHttpTransportConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** 只在显式选择供应商与模式后运行，不读取应用配置或生产凭据。 */
@EnabledIfSystemProperty(named = "rag.free.provider", matches = ".+")
class FreeSearchCloudIT {
    @Test
    void verify(@TempDir Path temp) throws Exception {
        String provider = System.getProperty("rag.free.provider");
        String mode = System.getProperty("rag.free.mode", "");
        var rows = FreeSearchProbe.prepare(temp.resolve("corpus"));
        var env = System.getenv();
        var endpoint = endpoint(provider, mode, env);
        var config = new RagHttpPolicyConfiguration("PUBLIC_ONLY", List.of(endpoint.getHost()), Map.of());
        var policy = RagEndpointPolicy.configured(() -> config);
        var transport = new RagHttpTransportConfiguration();
        var dns = transport.ragDnsExecutor();
        var scheduler = transport.ragHttpDeadlineScheduler();
        FreeSearchProbe probe = null;
        try (var manager = transport.ragHttpConnectionManager(policy, transport.ragPublicDnsResolver(policy, dns));
             var http = transport.ragProtectedHttpClient(policy, manager)) {
            var builder = transport.ragProtectedRestClientBuilder(http, policy, scheduler);
            probe = new FreeSearchProbe(client(builder, provider, endpoint, env), rows);
            if (mode.equals("smoke")) {
                // 进程中断时可据此复核唯一临时资源，不按前缀批量清理。
                System.out.println("provider=" + provider + " mode=smoke plannedResource=" + probe.name);
            }
            probe.run(provider.equals("zilliz"), mode.equals("smoke"));
            System.out.println("provider=" + provider + " mode=" + mode + " " + probe.report() + " result=PASS");
        } catch (Exception failure) {
            // 不把异常链、服务地址、请求或返回正文写入测试报告。
            String state = probe == null ? "stage=setup" : probe.report();
            throw new AssertionError("provider=" + provider + " mode=" + mode + " " + state
                    + " result=FAIL type=" + failure.getClass().getSimpleName());
        } finally {
            scheduler.shutdownNow();
            dns.shutdownNow();
        }
    }

    static URI endpoint(String provider, String mode, Map<String, String> env) {
        if (!"true".equals(env.get("RAG_FREE_PLAN_CONFIRMED"))
                || !("check".equals(mode) || ("smoke".equals(mode) && "true".equals(env.get("RAG_FREE_TEMP_WRITES"))))) {
            throw new IllegalArgumentException("请先确认专用免费实例、运行模式和临时写入许可");
        }
        boolean zilliz = switch (provider) {
            case "zilliz" -> true;
            case "aiven" -> false;
            default -> throw new IllegalArgumentException("未知托管服务");
        };
        URI uri;
        try {
            uri = URI.create(env.getOrDefault(zilliz ? "RAG_FREE_ZILLIZ_URL" : "RAG_FREE_AIVEN_URL", ""));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("地址格式无效");
        }
        String host = uri.getHost();
        if (!"https".equals(uri.getScheme()) || host == null || uri.getPort() == 0 || uri.getPort() > 65535
                || uri.getRawAuthority().endsWith(":") || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || !List.of("", "/").contains(uri.getRawPath())
                || !(zilliz ? host.matches("[a-z0-9-]+\\.serverless\\.[a-z0-9-]+\\.(vectordb\\.zillizcloud\\.com|cloud\\.zilliz\\.com\\.cn)")
                : host.endsWith(".aivencloud.com"))) {
            throw new IllegalArgumentException("仅支持指定托管服务的独立 HTTPS 地址");
        }
        return URI.create("https://" + uri.getRawAuthority());
    }

    static RestClient client(RestClient.Builder builder, String provider, URI endpoint, Map<String, String> env) {
        return builder.baseUrl(endpoint.toString()).defaultHeaders(headers -> {
            if (provider.equals("zilliz")) {
                headers.setBearerAuth(required(env, "RAG_FREE_ZILLIZ_TOKEN"));
            } else {
                headers.setBasicAuth(required(env, "RAG_FREE_AIVEN_USER"), required(env, "RAG_FREE_AIVEN_PASSWORD"));
            }
        }).build();
    }

    private static String required(Map<String, String> env, String key) {
        String value = env.get(key);
        if (value == null || value.isBlank() || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("缺少或无效的测试凭据 " + key);
        }
        return value;
    }
}
