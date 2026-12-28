package com.bkanent.media.service.impl;

import com.bkanent.common.a2a.VerifiedDomainAuthorization;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSnapshot;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzRestExceptionHandler;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.AuthzTransportHeaders;
import com.bkanent.common.authz.AuthzWireCodec;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.common.model.MediaGenerateTaskRequest;
import com.bkanent.common.model.MediaImageFact;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.media.client.GeneratedMediaFile;
import com.bkanent.media.client.MediaImageGenerationClient;
import com.bkanent.media.client.MediaImageGenerationClient.ProviderFailure;
import com.bkanent.media.client.MediaObjectStorageClient;
import com.bkanent.media.config.MediaAuthorizationProperties;
import com.bkanent.media.config.MediaMinioProperties;
import com.bkanent.media.config.MediaRocketMqProperties;
import com.bkanent.media.config.MediaTaskProperties;
import com.bkanent.media.controller.MediaWorkerController;
import com.bkanent.media.model.MediaGenerateTaskMessage;
import com.bkanent.media.model.MediaImageItemResult;
import com.bkanent.media.model.MediaImageItemResult.Attempt;
import com.bkanent.media.model.MediaImageItemResult.Outcome;
import com.bkanent.media.model.MediaImageItemResult.Status;
import com.bkanent.media.mq.MediaGenerateTaskConsumer;
import com.bkanent.media.security.MediaAuthorizationIngressFilter;
import com.bkanent.media.service.MediaBackgroundPermitSigner;
import com.bkanent.media.service.MediaImageEvidenceSigner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class MediaImageBatchRuntimeTest {
    private static final String TASK_ID = "task-73";
    private static final String KEY_ID = "auth-test";
    private static final String AUDIENCE = "media-worker-service";
    private static final String PATH = "/media/tasks/" + TASK_ID + "/images";
    private static final String TOKEN = "fixture-token";
    private static final byte[] CONTENT = {1, 2, 3};
    private static final String SHA = "039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81";
    private static final String NONCE = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
    private final TestClock clock = new TestClock();
    private final MediaTaskStoreServiceImpl store = new MediaTaskStoreServiceImpl(clock);
    private final MediaAuthorizationProperties properties = new MediaAuthorizationProperties();
    private KeyPair key;
    private MediaBackgroundPermitSigner signer;
    private MediaGenerationTaskServiceImpl service;

    @BeforeEach
    void setup() throws Exception {
        key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        properties.setEnabled(true);
        properties.setSigningSecret("test-media-background-signing-key".repeat(2));
        properties.setAuthorityPublicKeys(Map.of(KEY_ID, ServiceIdentityCrypto.encodePublicKey(key.getPublic())));
        signer = new MediaBackgroundPermitSigner(properties);
        service = new MediaGenerationTaskServiceImpl(null, new MediaRocketMqProperties(),
                new MediaTaskProperties(), store, signer, null, new MediaImageEvidenceSigner("", ""));
    }

    @Test
    void mixedBatchRetriesOnlyFailedItemsAndNeverReplaysOrStartsAManualAttempt() {
        var message = queue("first", "second", "third");
        var task = store.findTaskContext(TASK_ID);
        var reserved = task.getItems();
        List<String> events = new ArrayList<>();
        Map<String, Integer> calls = new HashMap<>();
        var worker = consumer((listing, prompt, angles) -> {
            assertThat(angles).hasSize(1);
            String angle = angles.get(0);
            events.add("generate:" + angle);
            // Simulate redelivery during RUNNING as well as after terminal completion.
            assertThat(service.claimTaskForWorker(TASK_ID, message.permit())).isNull();
            int count = calls.merge(angle, 1, Integer::sum);
            if (angle.equals("third") || angle.equals("second") && count == 1) {
                throw new ProviderFailure("fixture provider failure");
            }
            return singleton();
        }, (path, content) -> {
            assertThat(content).isEqualTo(CONTENT);
            events.add("upload:" + path);
            return "store/" + path;
        });

        worker.onMessage(message);
        worker.onMessage(message);

        String firstPath = path(reserved.get(0));
        String secondPath = path(reserved.get(1));
        assertThat(events).containsExactly("generate:first", "upload:" + firstPath,
                "generate:second", "generate:second", "upload:" + secondPath,
                "generate:third", "generate:third", "generate:third", "generate:third");
        var items = task.getItems();
        assertThat(items).extracting(MediaImageItemResult::itemId)
                .containsExactlyElementsOf(reserved.stream().map(MediaImageItemResult::itemId).toList());
        assertThat(items).extracting(MediaImageItemResult::imageUuid)
                .containsExactlyElementsOf(reserved.stream().map(MediaImageItemResult::imageUuid).toList())
                .doesNotHaveDuplicates();
        assertThat(items).extracting(MediaImageItemResult::version).containsExactly(1L, 1L, 1L);
        assertThat(items).extracting(MediaImageItemResult::status)
                .containsExactly(Status.SUCCEEDED, Status.SUCCEEDED, Status.FAILED_AWAITING_BROKER);
        assertThat(items.get(0).attempts()).extracting(Attempt::outcome).containsExactly(Outcome.SUCCEEDED);
        assertThat(items.get(1).attempts()).extracting(Attempt::outcome)
                .containsExactly(Outcome.PROVIDER_FAILURE, Outcome.SUCCEEDED);
        assertThat(items.get(2).attempts()).extracting(Attempt::number).containsExactly(1, 2, 3, 4);
        assertThat(items.get(2).attempts()).extracting(Attempt::outcome).containsOnly(Outcome.PROVIDER_FAILURE);
        assertThat(items.get(2).attempts()).allMatch(attempt -> attempt.finishedAt() != null);
        assertThat(task.startAttempt(0)).isNull();
        assertThat(task.startAttempt(2)).isNull();
        assertThat(task.getResult().status()).isEqualTo("PARTIAL_SUCCESS");
        assertThat(task.getResult().assetUrls()).containsExactly("store/" + firstPath, "store/" + secondPath);
        assertThat(task.getResult().coverImageUrl()).isEqualTo("store/" + firstPath);
        assertThat(task.getResult().contentId()).isNull();
        assertThat(store.getTaskImages(TASK_ID, "73", false)).containsExactly(fact(items.get(0)), fact(items.get(1)));
    }

    @Test
    void identicalAnglesHaveDistinctImageIdsAndObjectPaths() {
        var message = queue("same", "same");
        List<String> uploaded = new ArrayList<>();
        consumer((listing, prompt, angles) -> singleton(), (path, content) -> {
            uploaded.add(path);
            return "store/" + path;
        }).onMessage(message);

        var task = store.findTaskContext(TASK_ID);
        assertThat(task.getResult().status()).isEqualTo("SUCCESS");
        assertThat(uploaded).hasSize(2).doesNotHaveDuplicates();
        assertThat(task.getItems()).extracting(MediaImageItemResult::itemId).doesNotHaveDuplicates();
        assertThat(task.getItems()).extracting(MediaImageItemResult::imageUuid).doesNotHaveDuplicates();
    }

    @Test
    void invalidSingletonRetriesButUnconfirmedUploadNeverRegenerates() {
        var message = queue("invalid", "unconfirmed", "last");
        List<String> calls = new ArrayList<>();
        List<String> uploads = new ArrayList<>();
        var worker = consumer((listing, prompt, angles) -> {
            String angle = angles.get(0);
            calls.add(angle);
            if (angle.equals("invalid")) {
                return switch (calls.size()) {
                    case 1 -> List.of(new GeneratedMediaFile("a.png", CONTENT), new GeneratedMediaFile("b.png", CONTENT));
                    case 2 -> List.of(new GeneratedMediaFile("empty.png", new byte[0]));
                    case 3 -> List.of();
                    default -> null;
                };
            }
            return singleton();
        }, (path, content) -> {
            uploads.add(path);
            if (uploads.size() == 1) throw new IllegalStateException("no storage acknowledgment");
            return "store/" + path;
        });

        worker.onMessage(message);
        worker.onMessage(message);

        var task = store.findTaskContext(TASK_ID);
        assertThat(calls).containsExactly("invalid", "invalid", "invalid", "invalid", "unconfirmed", "last");
        assertThat(uploads).containsExactly(path(task.getItems().get(1)), path(task.getItems().get(2)));
        assertThat(task.getItems()).extracting(MediaImageItemResult::status).containsExactly(
                Status.FAILED_AWAITING_BROKER, Status.UPLOAD_UNCONFIRMED, Status.SUCCEEDED);
        assertThat(task.getItems().get(0).attempts()).extracting(Attempt::outcome)
                .containsOnly(Outcome.INVALID_PROVIDER_RESULT);
        assertThat(task.getItems().get(1).attempts()).extracting(Attempt::outcome)
                .containsExactly(Outcome.UPLOAD_UNCONFIRMED);
        assertThat(task.getResult().assetUrls()).containsExactly("store/" + uploads.get(1));
    }

    @Test
    void expiredPermitStopsRetriesAndUploadsWhileKeepingEarlierSuccess() {
        var message = queue("first", "retry", "unstarted");
        List<String> calls = new ArrayList<>();
        List<String> uploads = new ArrayList<>();
        var worker = consumer((listing, prompt, angles) -> {
            calls.add(angles.get(0));
            if (angles.get(0).equals("retry")) {
                clock.now = Instant.ofEpochSecond(message.permit().expiresAtEpochSecond());
                throw new ProviderFailure("expired during provider failure");
            }
            return singleton();
        }, (path, content) -> {
            uploads.add(path);
            return "store/" + path;
        });
        worker.onMessage(message);
        worker.onMessage(message);
        var task = store.findTaskContext(TASK_ID);
        assertThat(calls).containsExactly("first", "retry");
        assertThat(uploads).containsExactly(path(task.getItems().get(0)));
        assertThat(task.getItems()).extracting(MediaImageItemResult::status)
                .containsExactly(Status.SUCCEEDED, Status.PERMIT_EXPIRED, Status.PERMIT_EXPIRED);
        assertThat(task.getItems().get(1).attempts()).extracting(Attempt::outcome).containsExactly(Outcome.PROVIDER_FAILURE);
        assertThat(task.getItems().get(2).attempts()).isEmpty();
        assertThat(task.getResult().status()).isEqualTo("PARTIAL_SUCCESS");
    }

    @Test
    void fourthProviderFailureAtDeadlineIsExpiredRatherThanExhausted() {
        var message = queue("failed");
        List<String> calls = new ArrayList<>();
        consumer((listing, prompt, angles) -> {
            calls.add(angles.get(0));
            if (calls.size() == 4) {
                clock.now = Instant.ofEpochSecond(message.permit().expiresAtEpochSecond());
            }
            throw new ProviderFailure("fixture provider failure");
        }, (path, content) -> { throw new AssertionError("failed generation must not upload"); })
                .onMessage(message);
        var item = store.findTaskContext(TASK_ID).getItems().get(0);
        assertThat(item.status()).isEqualTo(Status.PERMIT_EXPIRED);
        assertThat(item.attempts()).extracting(Attempt::outcome)
                .containsExactly(Outcome.PROVIDER_FAILURE, Outcome.PROVIDER_FAILURE,
                        Outcome.PROVIDER_FAILURE, Outcome.PROVIDER_FAILURE);
    }

    @Test
    void lateGeneratedResultIsNotUploadedOrAdvertised() {
        var message = queue("late");
        consumer((listing, prompt, angles) -> {
            clock.now = Instant.ofEpochSecond(message.permit().expiresAtEpochSecond());
            return singleton();
        }, (path, content) -> { throw new AssertionError("expired generation must not start storage upload"); })
                .onMessage(message);
        var task = store.findTaskContext(TASK_ID);
        assertThat(task.getItems().get(0).attempts()).extracting(Attempt::outcome).containsExactly(Outcome.PERMIT_EXPIRED);
        assertThat(task.getResult().status()).isEqualTo("FAILED");
        assertThat(task.getResult().assetUrls()).isEmpty();
        assertThat(store.getTaskImages(TASK_ID, "73", false)).isEmpty();
    }

    @Test
    void unexpectedWorkerFailureIsNotRetriedAndPreservesConfirmedUpload() {
        var message = queue("first", "bug");
        var worker = consumer((listing, prompt, angles) -> {
            if (angles.get(0).equals("bug")) throw new IllegalArgumentException("not a provider failure");
            return singleton();
        }, (path, content) -> "store/" + path);
        worker.onMessage(message);
        worker.onMessage(message);
        var task = store.findTaskContext(TASK_ID);
        assertThat(task.getResult().status()).isEqualTo("PARTIAL_SUCCESS");
        assertThat(task.getItems().get(1).attempts()).extracting(Attempt::outcome)
                .containsExactly(Outcome.OUTCOME_UNCERTAIN);
        assertThat(task.getResult().assetUrls()).containsExactly("store/" + path(task.getItems().get(0)));
    }

    @Test
    void signedImageReadRequiresStoredOwnerOrExplicitWidePermissionAndExposesNoUrl() throws Exception {
        var message = queue("first", "failed");
        consumer((listing, prompt, angles) -> angles.get(0).equals("first") ? singleton() : List.of(),
                (path, content) -> "store/" + path).onMessage(message);
        var item = store.findTaskContext(TASK_ID).getItems().get(0);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new MediaWorkerController(service))
                .setControllerAdvice(new AuthzRestExceptionHandler())
                .addFilters(new MediaAuthorizationIngressFilter(properties)).build();
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized());
        // 空角色登录、本人的工作读、其他人的媒体本人读，均不构成读取此媒体任务的授权。
        performImageRead(mvc, "73", List.of(), List.of()).andExpect(status().isForbidden());
        performImageRead(mvc, "74", List.of("media.task.read.own"), List.of("media.task.read.own")).andExpect(status().isForbidden());
        performImageRead(mvc, "73", List.of("agent.workflow.read"), List.of("agent.workflow.read")).andExpect(status().isForbidden());
        performImageRead(mvc, "73", List.of("media.task.read.own"), List.of("media.task.read.own"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].itemId").value(item.itemId().toString()))
                .andExpect(jsonPath("$.data[0].imageUuid").value(item.imageUuid().toString()))
                .andExpect(jsonPath("$.data[0].version").value(1))
                .andExpect(jsonPath("$.data[0].sha256").value(SHA))
                .andExpect(jsonPath("$.data[0].assetUrl").doesNotExist());
        performImageRead(mvc, "74", List.of("media.task.read.all"), List.of("media.task.read.all"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].imageUuid").value(item.imageUuid().toString()));
    }

    private ResultActions performImageRead(
            MockMvc mvc, String actor, List<String> operations, List<String> permissions) throws Exception {
        long now = Instant.now().getEpochSecond();
        String hash = AuthzCanonicalHash.bodyHash(new byte[0]);
        var binding = new RequestBinding("gateway", AUDIENCE, "GET", PATH, PATH, List.of(), "request-test", null,
                null, hash, hash, NONCE, now, now + 30);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actor, 1, 1, false, permissions, null,
                Map.of(), AuthzContract.ALGORITHM, KEY_ID, null), key.getPrivate());
        var verified = signedContext(actor, operations, Map.of(), AuthzCanonicalHash.snapshotHash(snapshot), hash,
                AuthzCanonicalHash.resolveRequestHash(TOKEN, binding), now, null, null);
        return mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN)
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER, AuthzWireCodec.encodeBinding(binding))
                .header(AuthzTransportHeaders.RESPONSE_HEADER,
                        AuthzWireCodec.encodeResponse(new AuthzResponse(snapshot, verified.context(), verified.freshness()))));
    }

    private MediaGenerateTaskMessage queue(String... angles) {
        var request = new MediaGenerateTaskRequest(101L, null, AUDIENCE, "LISTING_IMAGE", "prompt",
                List.of(angles), angles.length);
        var verified = signedContext("73", List.of("listing.assets.bind.own", "media.generate.background",
                "media.task.submit.own"), Map.of("BROKER", 901L), "a".repeat(64), "b".repeat(64), "c".repeat(64),
                clock.instant().getEpochSecond(), "run-test", "session-test");
        var permit = signer.create(TASK_ID, request, verified);
        store.createQueuedTask(TASK_ID, request, permit);
        return new MediaGenerateTaskMessage(TASK_ID, permit);
    }

    private VerifiedDomainAuthorization.VerifiedContext signedContext(String actor, List<String> operations,
            Map<String, Long> identities, String permissionHash, String bodyHash, String requestHash, long now,
            String runId, String sessionId) {
        var context = AuthzSignature.sign(new AuthorizationContext(actor, 1, 0, permissionHash, operations,
                AUDIENCE, "request-test", runId, sessionId, bodyHash, requestHash, NONCE, now, now + 30, now + 30,
                identities, AuthzContract.ALGORITHM, KEY_ID, null), key.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(actor, 1, 0, AuthorizationStatus.ACTIVE,
                permissionHash, now, now + 30, NONCE, AuthzContract.ALGORITHM, KEY_ID, null), key.getPrivate());
        return new VerifiedDomainAuthorization.VerifiedContext(actor, context, freshness, now + 30);
    }

    private MediaGenerateTaskConsumer consumer(MediaImageGenerationClient provider, MediaObjectStorageClient storage) {
        return new MediaGenerateTaskConsumer(provider, storage, store, service, new MediaMinioProperties());
    }

    private static String path(MediaImageItemResult item) {
        return "101/" + TASK_ID + "/" + item.imageUuid() + "/v1.png";
    }

    private static List<GeneratedMediaFile> singleton() {
        return List.of(new GeneratedMediaFile("provider-name.png", CONTENT.clone()));
    }

    private static MediaImageFact fact(MediaImageItemResult item) {
        return new MediaImageFact(item.itemId().toString(), item.imageUuid().toString(), 1, SHA);
    }

    private static final class TestClock extends Clock {
        private Instant now = Instant.now();

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
