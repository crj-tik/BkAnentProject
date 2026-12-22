package verification.hostes;

import com.bkanent.common.rag.*;
import com.bkanent.rag.RagApplication;
import com.bkanent.rag.config.RagProperties;
import com.bkanent.rag.security.http.*;
import com.bkanent.rag.storage.ElasticsearchDeadlineReader;
import com.bkanent.rag.storage.ElasticsearchProjectionStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.RestClient;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.elasticsearch.ElasticsearchRestClientAutoConfiguration;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.FileSystemResource;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 仅供宿主脚本在中央核验后加载，不注册控制器、RPC 或新的客户端。 */
public final class GuardedHostEs {
    private static void require(boolean ok) {
        if (!ok) throw new IllegalStateException("Guarded ES invariant failed");
    }

    private static RagHttpPolicyConfiguration exact(String ip) {
        return new RagHttpPolicyConfiguration("MANAGED_INTERNAL", List.of(ip), Map.of(ip, List.of(ip + "/32")));
    }

    private static String uri(String ip) { return "http://" + ip + ":9200"; }

    private static void pin(ConfigurableApplicationContext context, String ip) {
        // 叶节点覆盖会与 Nacos 的容器 CIDR 合并。给生产 Binder 完整的不可变对象，刷新也不会扩张该白名单。
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("guardedR01", Map.of(
                "rag.http", exact(ip), "spring.elasticsearch.uris[0]", uri(ip))));
    }

    private static void checkClient(ConfigurableApplicationContext context, String ip) {
        var bound = Binder.get(context.getEnvironment()).bind("rag.http", RagHttpPolicyConfiguration.class).get();
        require(bound.equals(exact(ip)));
        var policy = context.getBean(RagEndpointPolicy.class);
        policy.validateUrl(uri(ip));
        for (String denied : List.of("127.0.0.1", "elasticsearch", "host.docker.internal", "api.siliconflow.cn")) {
            try {
                policy.validateHost(denied);
                throw new IllegalStateException("Unexpected host authorization");
            } catch (RagException expected) { require(expected.code() == RagErrorCode.ENDPOINT_POLICY_DENIED); }
        }
        var client = context.getBean(RestClient.class);
        var nodes = client.getNodes();
        require(client.isRunning() && nodes.size() == 1 && uri(ip).equals(nodes.get(0).getHost().toURI())
                && nodes.get(0).getHost().getAddress() == null);
        require(context.containsBean("ragElasticsearchRestClientBuilderCustomizer"));
    }

    private static void verifyOffline(ConfigurableApplicationContext context, String ip) throws Exception {
        // 数字地址不做 DNS 或 socket I/O；撤掉宿主覆盖后，同一生产解析器应重新绑定模板并拒绝它。
        var resolver = context.getBean(RagPublicDnsResolver.class);
        require(List.of(resolver.resolve(ip)).equals(List.of(InetAddress.getByName(ip))));
        context.getEnvironment().getPropertySources().remove("guardedR01");
        try {
            resolver.resolve(ip);
            throw new IllegalStateException("Template unexpectedly authorizes the test IP");
        } catch (RagException expected) { require(expected.code() == RagErrorCode.ENDPOINT_POLICY_DENIED); }
    }

    private static void readOnly(RagProperties properties, ElasticsearchDeadlineReader reader, ElasticsearchProjectionStore store) {
        var product = reader.read(new Request("HEAD", "/"), Duration.ofSeconds(5), 65536);
        require(product.getStatusLine().getStatusCode() == 200 && "Elasticsearch".equals(product.getHeader("X-elastic-product")));
        var space = properties.spaces().get("listing.knowledge");
        require(space != null && "rag_listing_knowledge_v1".equals(space.elasticsearchIndex()));
        store.inspectSchema(space);
        String marker = "host-es-" + UUID.randomUUID();
        var filter = new RagFilter("listingId", RagFilterOperator.EQ, RagValue.string(marker));
        require(store.search(space, marker, List.of(filter), 1, Duration.ofSeconds(5)).isEmpty());
    }

    public static void main(String[] args) throws Exception {
        String ip = args[1];
        require(System.getProperty("os.name").startsWith("Windows") && ip.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}"));
        var address = InetAddress.getByName(ip);
        require(address.isSiteLocalAddress() && ip.equals(address.getHostAddress()));
        if (args[0].equals("host")) {
            var app = new SpringApplication(RagApplication.class);
            app.addInitializers(ctx -> pin(ctx, ip));
            var ctx = app.run(Arrays.copyOfRange(args, 2, args.length));
            try {
                checkClient(ctx, ip);
                readOnly(ctx.getBean(RagProperties.class), ctx.getBean(ElasticsearchDeadlineReader.class),
                        ctx.getBean(ElasticsearchProjectionStore.class));
                // 仅原应用上下文完成检索才通知父进程；liveness 或独立探针均不能代替此证据。
                Files.createFile(Path.of("guarded-es-read-ok"));
            } catch (Exception failure) { ctx.close(); throw failure; }
            return;
        }
        require(args.length == 3 && (args[0].equals("probe") || args[0].equals("offline")));
        try (var ctx = new AnnotationConfigApplicationContext()) {
            var sources = new YamlPropertySourceLoader().load("managed", new FileSystemResource(args[2]));
            sources.forEach(ctx.getEnvironment().getPropertySources()::addLast);
            pin(ctx, ip);
            // 只装配 Boot 的生产 ES 客户端和对应传输配置，不扫描服务、不启动 Web、模型或 Nacos。
            ctx.register(RagHttpTransportConfiguration.class, RagElasticsearchTransportConfiguration.class,
                    ElasticsearchRestClientAutoConfiguration.class, ElasticsearchDeadlineReader.class);
            ctx.refresh();
            checkClient(ctx, ip);
            if (args[0].equals("probe")) {
                var reader = ctx.getBean(ElasticsearchDeadlineReader.class);
                var properties = Binder.get(ctx.getEnvironment()).bind("rag", RagProperties.class).get();
                readOnly(properties, reader, new ElasticsearchProjectionStore(null, null, new ObjectMapper(), reader));
            } else {
                verifyOffline(ctx, ip);
            }
        }
    }
}
