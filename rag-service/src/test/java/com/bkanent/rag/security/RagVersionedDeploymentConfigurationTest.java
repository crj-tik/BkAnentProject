package com.bkanent.rag.security;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;

import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RagVersionedDeploymentConfigurationTest {
    @Test
    void composeAndBothConfigurationLayersDoNotExposeAuthorizationModeSwitches() throws Exception {
        Path root = Path.of(System.getProperty("maven.multiModuleProjectDirectory"));
        var loader = new YamlPropertySourceLoader();
        PropertySource<?> compose = loader.load("compose", new FileSystemResource(root.resolve("docker-compose.yml"))).get(0);
        Map<String, String> settings = Map.of(
                "agent-service", "AGENT_RAG_VERSIONED_AUTHORIZATION_REQUIRED",
                "listing-master-service", "LISTING_RAG_VERSIONED_AUTHORIZATION_REQUIRED",
                "memory-service", "MEMORY_RAG_VERSIONED_AUTHORIZATION_REQUIRED",
                "rag-service", "RAG_VERSIONED_AUTHORIZATION_ENABLED");
        settings.forEach((service, removedKey) -> {
            assertThat(compose.getProperty("services." + service + ".environment." + removedKey)).isNull();
            try {
                for (Path path : new Path[]{root.resolve("nacos/" + service + ".yaml"), root.resolve(service + "/src/main/resources/application.yml")}) {
                    PropertySource<?> config = loader.load(path.toString(), new FileSystemResource(path)).get(0);
                    assertThat(config.getProperty(removedKey)).as("removed switch in %s", path).isNull();
                    assertThat(config.getProperty("rag.security.versioned-authorization-enabled")).isNull();
                    assertThat(config.getProperty("rag.versioned-authorization-required")).isNull();
                }
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
        assertThat(compose.getProperty("services.rag-service.env_file[0]"))
                .isEqualTo("./.secrets/service-identities/public-keys.env");
        for (Path path : new Path[]{root.resolve("nacos/rag-service.yaml"),
                root.resolve("rag-service/src/main/resources/application.yml")}) {
            PropertySource<?> config = loader.load(path.toString(), new FileSystemResource(path)).get(0);
            assertThat(config.getProperty("rag.security.authz-authority-public-keys.auth-service-current"))
                    .isEqualTo("${AUTH_SERVICE_IDENTITY_PUBLIC_KEY:}");
        }
    }
}
