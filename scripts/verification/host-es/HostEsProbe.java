package verification.hostes;

import com.bkanent.common.rag.RagErrorCode;
import com.bkanent.common.rag.RagException;
import com.bkanent.common.rag.RagFilter;
import com.bkanent.common.rag.RagFilterOperator;
import com.bkanent.common.rag.RagValue;
import com.bkanent.rag.config.RagProperties;
import com.bkanent.rag.security.http.RagElasticsearchTransportConfiguration;
import com.bkanent.rag.security.http.RagEndpointPolicy;
import com.bkanent.rag.security.http.RagHttpPolicyConfiguration;
import com.bkanent.rag.security.http.RagHttpTransportConfiguration;
import com.bkanent.rag.storage.ElasticsearchDeadlineReader;
import com.bkanent.rag.storage.ElasticsearchProjectionStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.http.HttpHost;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.RestClient;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.FileSystemResource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 只运行对应入口核对过的只读 ES 验证，不启动应用或模型。 */
public final class HostEsProbe {
    private static final String WORKBENCH = "WorkbenchDev";
    private static final String WORKBENCH_TEMPLATE = "/workspace/nacos/rag-service.yaml";
    private static final String WORKBENCH_MARKER = "bkworkbenchesr01syntheticnomatchv1";

    private static Binder template(String path) throws java.io.IOException {
        var sources = new YamlPropertySourceLoader().load("template", new FileSystemResource(path));
        return new Binder(ConfigurationPropertySources.from(sources));
    }

    public static void main(String[] args) {
        String scope = "UNKNOWN";
        String stage = "INPUT";
        try {
            boolean workbench = args.length == 1 && WORKBENCH.equals(args[0]);
            if (!workbench && args.length != 5) throw new IllegalArgumentException();
            boolean negative = "WindowsLoopback".equals(args[0]);
            boolean windows = System.getProperty("os.name").startsWith("Windows");
            boolean control = "ContainerControl".equals(args[0]);
            HttpHost host;
            RagHttpPolicyConfiguration config;
            Binder workbenchTemplate = null;
            if (workbench) {
                if (!"Linux".equals(System.getProperty("os.name"))) throw new IllegalArgumentException();
                scope = WORKBENCH;
                stage = "TEMPLATE";
                // 只从本地受管模板绑定；不加入宿主环境覆盖，不用解析到的 IP 构造放行规则。
                workbenchTemplate = template(WORKBENCH_TEMPLATE);
                config = workbenchTemplate.bind("rag.http", RagHttpPolicyConfiguration.class).get();
                if (!"MANAGED_INTERNAL".equals(config.mode())) throw new IllegalStateException();
                host = new HttpHost("elasticsearch", 9200, "http");
            } else {
                if ((!negative && !control && !"WindowsLive".equals(args[0])) || windows == control) {
                    throw new IllegalArgumentException();
                }
                scope = args[0];
                String ip = args[1];
                int port = Integer.parseInt(args[2]);
                String scheme = args[3];
                if (port < 1 || port > 65535 || !(scheme.equals("http") || scheme.equals("https"))
                        || !ip.matches("(?:0|[1-9][0-9]{0,2})(?:\\.(?:0|[1-9][0-9]{0,2})){3}")) {
                    throw new IllegalArgumentException();
                }
                if (negative ? !ip.equals("127.0.0.1") : !java.net.InetAddress.getByName(ip).isSiteLocalAddress()) {
                    throw new IllegalArgumentException();
                }
                // 原有宿主与容器对照入口仅授权它们已核对的单地址；环回负例不配置 CIDR。
                config = new RagHttpPolicyConfiguration("MANAGED_INTERNAL", List.of(ip),
                        negative ? Map.of() : Map.of(ip, List.of(ip + "/32")));
                host = new HttpHost(ip, port, scheme);
            }
            var policy = RagEndpointPolicy.configured(() -> config);
            stage = "POLICY";
            if (negative) {
                try {
                    policy.validateUrl(host.toURI());
                    throw new IllegalStateException("loopback permitted");
                } catch (RagException expected) {
                    if (expected.code() != RagErrorCode.ENDPOINT_POLICY_DENIED) throw expected;
                }
            } else {
                policy.validateUrl(host.toURI());
            }
            stage = "HC4";
            var transport = new RagHttpTransportConfiguration();
            var es = new RagElasticsearchTransportConfiguration();
            var dns = transport.ragDnsExecutor();
            try {
                var manager = es.ragEsConnectionManager(policy, transport.ragPublicDnsResolver(policy, dns));
                try {
                    var customizer = es.ragElasticsearchRestClientBuilderCustomizer(policy, manager);
                    var builder = RestClient.builder(host);
                    builder.setHttpClientConfigCallback(b -> { customizer.customize(b); return b; });
                    builder.setRequestConfigCallback(b -> { customizer.customize(b); return b; });
                    try (var client = builder.build()) {
                        var reader = new ElasticsearchDeadlineReader(client);
                        try {
                            var response = reader.read(new Request("HEAD", "/"), Duration.ofSeconds(5), 65536);
                            if (negative || response.getStatusLine().getStatusCode() != 200
                                    || !"Elasticsearch".equals(response.getHeader("X-elastic-product"))) {
                                throw new IllegalStateException("unexpected product or status");
                            }
                            System.out.println("scope=" + scope + " stage=HC4 result=PASS http=200 product=Elasticsearch");
                            stage = "TEMPLATE";
                            // 只绑定版本化空间定义，不启动 Spring 应用或访问 Nacos。
                            var binder = workbench ? workbenchTemplate : template(args[4]);
                            var space = binder.bind("rag", RagProperties.class).get().spaces().get("listing.knowledge");
                            if (space == null || !"rag_listing_knowledge_v1".equals(space.elasticsearchIndex())) {
                                throw new IllegalStateException("unexpected index");
                            }
                            // 两个只读方法依赖 reader 和空间快照；故意不提供具备写入能力的 operations。
                            var store = new ElasticsearchProjectionStore(null, null, new ObjectMapper(), reader);
                            stage = "SCHEMA";
                            store.inspectSchema(space);
                            System.out.println("scope=" + scope + " stage=SCHEMA result=PASS"
                                    + (workbench ? " space=listing.knowledge checks=index-head,mapping" : ""));
                            stage = "SEARCH";
                            String marker = workbench ? WORKBENCH_MARKER : "host-es-" + UUID.randomUUID();
                            var filter = new RagFilter("listingId", RagFilterOperator.EQ, RagValue.string(marker));
                            if (!store.search(space, marker, List.of(filter), 1, Duration.ofSeconds(5)).isEmpty()) {
                                throw new IllegalStateException("unexpected match");
                            }
                            System.out.println("scope=" + scope + " stage=SEARCH result=PASS syntheticHits=0");
                        } catch (RagException failure) {
                            if (!negative || failure.code() != RagErrorCode.ENDPOINT_POLICY_DENIED) throw failure;
                            System.out.println("scope=" + scope + " result=EXPECTED_DENIAL code=" + failure.code());
                        } finally {
                            reader.close();
                        }
                    }
                } finally {
                    manager.shutdown();
                }
            } finally {
                dns.shutdownNow();
            }
        } catch (Exception failure) {
            // 不输出响应体、URL、请求头或底层异常消息。
            String code = failure instanceof RagException rag ? rag.code().name() : failure.getClass().getSimpleName();
            System.err.printf("scope=%s stage=%s result=FAIL code=%s%n", scope, stage, code);
            System.exit(1);
        }
    }
}
