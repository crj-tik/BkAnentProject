package com.bkanent.rag.config;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;
import com.bkanent.common.rag.MemoryRagRecordType;
import com.bkanent.common.rag.MemoryRagSpaceIds;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 核对应用与 Nacos 模板的模型、密钥归属和网络配置。 */
class NacosRagTemplateTest {
    private static final Path TEMPLATE = Path.of("..", "nacos", "rag-service.yaml");
    private static final Path APPLICATION = Path.of("src", "main", "resources", "application.yml");

    private static Map<String, Object> template() throws java.io.IOException {
        assumeTrue(Files.exists(TEMPLATE), "nacos template not present in this checkout");
        return new Yaml().load(Files.readString(TEMPLATE));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> root, String key) {
        return (Map<String, Object>) root.get(key);
    }

    @Test void siliconFlowRerankProfileReachesAllRegisteredSpaces() throws java.io.IOException {
        Map<String, Object> spaces = section(section(template(), "rag"), "spaces");
        assertThat(spaces).hasSize(33);
        for (String spaceId : spaces.keySet()) {
            Map<String, Object> profile = section(section(spaces, spaceId), "rerank-profile");
            assertThat(profile).containsEntry("provider", "siliconflow")
                    .containsEntry("model-version", "BAAI/bge-reranker-v2-m3")
                    .containsEntry("scoring-version", "siliconflow-bge-reranker-v2-m3-relevance-v1")
                    .containsEntry("scale", "BOUNDED_0_1");
        }
    }

    @Test void nacosConfigClientUsesItsOwnCredentialPair() throws java.io.IOException {
        Map<String, Object> spring = section(new Yaml().load(Files.readString(APPLICATION)), "spring");
        Map<String, Object> cloud = section(spring, "cloud");
        Map<String, Object> nacos = section(cloud, "nacos");
        assertThat(nacos.get("username")).isEqualTo("${NACOS_CLIENT_USERNAME:}");
        assertThat(nacos.get("password")).isEqualTo("${NACOS_CLIENT_PASSWORD:}");
    }

    @Test void bothTemplatesUsePublicSiliconFlowWithTheDedicatedKey() throws java.io.IOException {
        Map<String, Object> rag = section(template(), "rag");
        Map<String, Object> expected = Map.of("protocol", "siliconflow", "model", "BAAI/bge-reranker-v2-m3",
                "endpoint", "https://api.siliconflow.cn/v1/rerank", "api-key", "${SILICONFLOW_API_KEY:}");
        assertThat(section(rag, "rerank")).isEqualTo(expected);
        Map<String, Object> local = section(new Yaml().load(Files.readString(APPLICATION)), "rag");
        assertThat(section(local, "rerank")).isEqualTo(expected);
        Map<String, Object> http = section(rag, "http");
        assertThat((List<?>) http.get("allowed-hosts")).asList().contains("api.siliconflow.cn")
                .doesNotContain("bkanent-reranker-dev");
        assertThat(section(http, "internal-networks")).doesNotContainKeys("bkanent-reranker-dev", "api.siliconflow.cn");
    }

    @Test void memoryV2SpacesAreRegisteredWithRequiredScopeAndUniquePhysicalTargets() throws java.io.IOException {
        Map<String, Object> spaces = section(section(template(), "rag"), "spaces");
        List<String> keys = spaces.keySet().stream().filter(key -> key.startsWith("[memory.v2.")).toList();
        assertThat(keys).hasSize(30).noneMatch(key -> key.contains("compare")
                || key.contains(".contract.contract-agent") || key.contains(".settlement.settlement-agent")
                || key.contains(".trade.trade-agent"));
        for (String[] identity : List.of(
                new String[]{"analytics", "platform-operations-analytics"},
                new String[]{"review", "platform-operations-review"},
                new String[]{"knowledge", "platform-operations-knowledge"})) {
            for (MemoryRagRecordType type : MemoryRagRecordType.values()) {
                assertThat(keys).contains("[" + MemoryRagSpaceIds.spaceId(type, identity[0], identity[1]) + "]");
            }
        }
        Set<String> indices = new HashSet<>();
        Set<String> collections = new HashSet<>();
        for (String key : keys) {
            Map<String, Object> definition = section(spaces, key);
            String spaceId = (String) definition.get("space-id");
            MemoryRagRecordType type = MemoryRagRecordType.fromId((String) definition.get("memory-record-type"));
            String domain = (String) definition.get("memory-domain-id");
            String agent = (String) definition.get("memory-agent-id");
            assertThat(spaceId).isEqualTo(key.substring(1, key.length() - 1));
            assertThat(spaceId).isEqualTo(MemoryRagSpaceIds.spaceId(type, domain, agent));
            assertThat(definition.get("owner-domain")).isEqualTo("memory-service");
            assertThat(definition.get("schema-version")).isEqualTo("memory-v2.1");
            assertThat(definition.get("candidate-authorization-required")).isEqualTo(true);
            assertThat(indices.add((String) definition.get("elasticsearch-index"))).isTrue();
            Map<String, Object> vector = section(definition, "vector-schema");
            assertThat((String) definition.get("elasticsearch-index")).doesNotContain("business_review", "trade");
            assertThat((String) vector.get("collection")).doesNotContain("business_review", "trade");
            assertThat(collections.add((String) vector.get("collection"))).isTrue();

            Map<String, Object> fields = section(definition, "fields");
            List<String> required = type == MemoryRagRecordType.COLLABORATION
                    ? List.of("ownerId", "active", "recipientDomainId", "recipientAgentId", "grantId")
                    : List.of("ownerId", "active", "domainId", "agentId");
            for (String fieldName : required) {
                assertThat(section(fields, fieldName).get("required")).isEqualTo(true);
            }
            Map<String, Object> clients = section(definition, "allowed-clients");
            assertThat((List<String>) clients.get("memory-service")).contains("MEMORY_SEARCH");
        }
    }
}
