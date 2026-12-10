package com.bkanent.agent.workflow;

import com.bkanent.agent.authorization.LocalDraftBoundAuthorization;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.common.a2a.A2aBeaconAuthentication;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.env.StandardEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.bkanent.agent.authorization.LocalDraftBoundAuthorization.AUTH_KEY_ID;
import static com.bkanent.agent.authorization.LocalDraftBoundAuthorization.CALLER_KEY_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 以网站之外的隔离 HTTPS 先取营销真实草稿，再委派房源复核和回查；不启动外发。 */
@EnabledIfSystemProperty(named = "localTradePreflightId", matches = "[A-Za-z0-9_-]{1,50}")
class SupervisedTradeSourceLocalRehearsalTest {
    private static final List<String> OPS = List.of("listing.read", "marketing.draft.write.own");

    @Test
    @Timeout(140)
    void signedPreflightReadsTwoProvidersAndRefusesStaleSource() throws Exception {
        String id = System.getProperty("localTradePreflightId");
        try (var processes = new LocalDraftProcesses()) {
            Files.createFile(processes.directory.resolve("trade-preflight-only"));
            processes.createTls();
            var generator = KeyPairGenerator.getInstance("Ed25519");
            processes.keys(generator.generateKeyPair(), generator.generateKeyPair());
            processes.provider("listing", "listing-master-service", id);
            processes.provider("marketing", "marketing-content-service", id);
            var agent = processes.runAgent(Driver.class.getName());
            boolean done = agent.waitFor(75, TimeUnit.SECONDS);
            assertThat(done && agent.exitValue() == 0)
                    .withFailMessage("交易草稿复核失败：%s%n%s%n%s", processes.log("agent"), processes.log("listing"), processes.log("marketing"))
                    .isTrue();
            assertThat(processes.log("agent")).contains("TRADE_PREFLIGHT_SIGNED_TWO_PROVIDERS_OK");
        }
    }

    public static final class Driver {
        public static void main(String[] args) throws Exception {
            var work = Path.of(args[0]);
            System.setProperty("javax.net.ssl.trustStore", work.resolve("trust.p12").toString());
            System.setProperty("javax.net.ssl.trustStorePassword", java.util.Objects.requireNonNull(System.getenv("LOCAL_DRAFT_TLS_SECRET")));
            System.setProperty("javax.net.ssl.trustStoreType", "PKCS12");
            var authPublic = Files.readString(work.resolve("authority.pub"));
            var keys = new KeyPair(ServiceIdentityCrypto.decodePublicKey(authPublic),
                    ServiceIdentityCrypto.loadPrivateKey(work.resolve("authority.pem")));
            var config = new AgentAuthorizationProperties();
            config.setEnabled(true);
            config.setKeyId(CALLER_KEY_ID);
            config.setPrivateKeyPath(work.resolve("caller.pem").toString());
            config.setPublicKey(Files.readString(work.resolve("caller.pub")));
            config.setAuthorityPublicKeys(Map.of(AUTH_KEY_ID, authPublic));
            config.validate();
            var env = new StandardEnvironment();
            env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
            var mapper = new ObjectMapper();
            var transport = new SupervisedWorkflowTransport(mapper, config, new A2aBeaconAuthentication(env),
                    LocalDraftProcesses.endpoint(work.resolve("listing")), LocalDraftProcesses.endpoint(work.resolve("marketing")));
            var stored = mapper.readTree(work.resolve("marketing/trade-draft-input.json").toFile());
            String draft = stored.path("draftId").textValue(), digest = stored.path("contentDigest").textValue();
            var actor = new LocalDraftBoundAuthorization(keys,"42","session-trade-source",OPS,Map.of("BROKER",41L));
            try (var ignored = actor.open("run-trade-current","request-current","a".repeat(64))) {
                var source = transport.checkTradeDraftSource(draft,1,digest);
                assertThat(source.at("/listingRef/sourceId").textValue()).isEqualTo("21");
                assertThat(source.path("listingVersion").textValue()).isEqualTo("listing-v5");
                assertThat(source.path("marketingUse").textValue()).isEqualTo("SHOWCASE");
            }
            var third = new LocalDraftBoundAuthorization(keys,"43","session-third",OPS,Map.of("BROKER",41L));
            try (var ignored = third.open("run-trade-other","request-other","b".repeat(64))) {
                assertThatThrownBy(() -> transport.checkTradeDraftSource(draft,1,digest))
                        .isInstanceOfSatisfying(AuthzException.class, ex -> assertThat(ex.code()).isEqualTo(AuthzErrorCode.PERMISSION_DENIED));
            }
            Files.createFile(work.resolve("listing/first-reprice"));
            try (var ignored = actor.open("run-trade-stale","request-stale","c".repeat(64))) {
                assertThatThrownBy(() -> transport.checkTradeDraftSource(draft,1,digest))
                        .isInstanceOfSatisfying(AuthzException.class, ex -> assertThat(ex.code()).isEqualTo(AuthzErrorCode.CONTEXT_CONFLICT));
            }
            System.out.println("TRADE_PREFLIGHT_SIGNED_TWO_PROVIDERS_OK");
        }
    }
}
