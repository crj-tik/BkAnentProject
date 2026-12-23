package com.bkanent.media.service.impl;

import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSnapshot;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthzOperationPolicy;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzRestExceptionHandler;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.AuthzTransportHeaders;
import com.bkanent.common.authz.AuthzWireCodec;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.common.model.MediaImageEvidence;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.media.client.GeneratedMediaFile;
import com.bkanent.media.client.MediaImageGenerationClient;
import com.bkanent.media.client.MediaObjectStorageClient;
import com.bkanent.media.config.MediaAuthorizationProperties;
import com.bkanent.media.config.MediaMinioProperties;
import com.bkanent.media.config.MediaRocketMqProperties;
import com.bkanent.media.config.MediaTaskProperties;
import com.bkanent.media.controller.MediaWorkerController;
import com.bkanent.media.model.MediaGenerateTaskMessage;
import com.bkanent.media.model.MediaImageItemResult.Outcome;
import com.bkanent.media.model.MediaTaskContext;
import com.bkanent.media.model.MediaTaskContext.RegenerationSource;
import com.bkanent.media.mq.MediaGenerateTaskConsumer;
import com.bkanent.media.security.MediaAuthorizationIngressFilter;
import com.bkanent.media.service.MediaBackgroundPermitSigner;
import com.bkanent.media.service.MediaImageEvidenceSigner;
import com.bkanent.media.service.MediaListingAuthorizationClient;
import com.bkanent.media.service.MediaTaskStoreService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class MediaBoundBatchHttpTest {
    private static final String AUDIENCE = "media-worker-service";
    private static final String AUTH_KEY_ID = "auth-test";
    private static final String MEDIA_KEY_ID = "media-evidence-test";
    private static final String OWNER = "73";
    private static final String TOKEN = "fixture-token";
    private static final String BATCH = "bef569a1-81c5-455d-8648-3bf795c70d7f";
    private static final String TASKS = "/media/tasks";
    private static final String SUBMIT = TASKS + "/batches/" + BATCH;
    private static final String EVIDENCE = SUBMIT + "/evidence";
    private static final String ITEMS = SUBMIT + "/items";
    private static final String NEW_BATCH = "c7f7b291-e87e-45ef-997e-1c282531b0b8";
    private static final String BODY = "{\"listingId\":101,\"prompt\":\"prompt\"}";
    private static final String SHA = "039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81";
    private static final String NONCE = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
    private static final List<String> SUBMIT_OPS = List.of("media.task.submit.own", "media.generate.background",
            "listing.assets.bind.own");
    private static final List<String> OWN_READ = List.of("media.task.read.own");
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir Path tempDir;
    private final Instant admissionTime = Instant.now();
    private final JdbcDataSource database = new JdbcDataSource();
    private MediaTaskStoreService store;
    private final RocketMQTemplate queue = mock(RocketMQTemplate.class);
    private final MediaListingAuthorizationClient listings = mock(MediaListingAuthorizationClient.class);
    private final MediaAuthorizationProperties auth = new MediaAuthorizationProperties();
    private final MediaRocketMqProperties mq = new MediaRocketMqProperties();
    private KeyPair authKey;
    private KeyPair evidenceKey;
    private MediaGenerationTaskServiceImpl service;
    private MockMvc mvc;

    @BeforeEach
    void setup() throws Exception {
        database.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        database.setUser("sa");
        JdbcMediaTaskStoreServiceTest.initializeSchema(database);
        store = new JdbcMediaTaskStoreService(database, Clock.fixed(admissionTime, ZoneOffset.UTC));
        var keys = KeyPairGenerator.getInstance("Ed25519");
        authKey = keys.generateKeyPair();
        evidenceKey = keys.generateKeyPair();
        auth.setEnabled(true);
        auth.setSigningSecret("test-media-background-signing-key".repeat(2));
        auth.setAuthorityPublicKeys(Map.of(AUTH_KEY_ID, ServiceIdentityCrypto.encodePublicKey(authKey.getPublic())));
        Path pem = Files.writeString(tempDir.resolve("evidence-key.pem"), "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getEncoder().encodeToString(evidenceKey.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n");
        configure(new MediaImageEvidenceSigner(MEDIA_KEY_ID, pem.toString()));
    }

    @Test
    void dispatchUsesBoundIdAndEvidenceSignsOnlyConfirmedImagesForExactOwner() throws Exception {
        signed(HttpMethod.POST, SUBMIT, BODY, OWNER, SUBMIT_OPS)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value(BATCH));
        verify(listings).requireAssetWrite(101L);
        var dispatch = dispatchedOnce();
        assertThat(dispatch.taskId()).isEqualTo(BATCH);
        assertThat(dispatch.permit().taskId()).isEqualTo(BATCH);
        signed(HttpMethod.GET, EVIDENCE, "", OWNER, OWN_READ)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(0));

        var worker = new MediaGenerateTaskConsumer((listingId, prompt, angles) -> {
            assertThat(listingId).isEqualTo(101L);
            assertThat(store.findTaskContext(BATCH).getAdmittedAtMillis()).isEqualTo(admissionTime.toEpochMilli());
            return angles.equals(List.of("first"))
                    ? List.of(new GeneratedMediaFile("fixture.png", new byte[]{1, 2, 3})) : List.of();
        }, (path, content) -> "fixture-store/" + path, store, service, new MediaMinioProperties());
        worker.onMessage(dispatch);

        mvc.perform(get(EVIDENCE)).andExpect(status().isUnauthorized());
        signed(HttpMethod.GET, EVIDENCE, "", "74", OWN_READ).andExpect(status().isForbidden());
        signed(HttpMethod.GET, EVIDENCE, "", "74", List.of("media.task.read.own", "media.task.read.all"))
                .andExpect(status().isForbidden());
        signed(HttpMethod.GET, EVIDENCE, "", OWNER, List.of("media.task.read.all"))
                .andExpect(status().isForbidden());
        var response = signed(HttpMethod.GET, EVIDENCE, "", OWNER, OWN_READ)
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andReturn().getResponse().getContentAsString();
        assertThat(response).doesNotContain("fixture-store", "assetUrl", "coverImageUrl");
        var evidence = JSON.treeToValue(JSON.readTree(response).at("/data/0"), MediaImageEvidence.class);
        assertThat(evidence.verify(evidenceKey.getPublic())).isTrue();
        assertThat(evidence.verify(authKey.getPublic())).isFalse();
        assertThat(evidence.keyId()).isEqualTo(MEDIA_KEY_ID);
        assertThat(evidence.batchId()).isEqualTo(BATCH);
        assertThat(evidence.actorId()).isEqualTo(OWNER);
        assertThat(evidence.listingId()).isEqualTo(101L);
        assertThat(evidence.admittedAtMillis()).isEqualTo(admissionTime.toEpochMilli());
        assertThat(evidence.image()).isEqualTo(store.getTaskImages(BATCH, OWNER, false).get(0));
        assertThat(evidence.image().sha256()).isEqualTo(SHA);
    }

    @Test
    void onlyIdenticalNormalizedPayloadAndOwnerReuseExistingBatch() throws Exception {
        signed(HttpMethod.POST, SUBMIT, BODY, OWNER, SUBMIT_OPS).andExpect(status().isOk());
        var admitted = store.findTaskContext(BATCH);
        signed(HttpMethod.POST, SUBMIT, """
                {"listingId":101,"prompt":"prompt","angles":["first","failed"],"expectedAssetCount":2,
                 "callerService":"ignored-client-label","taskType":"LISTING_IMAGE"}
                """, OWNER, SUBMIT_OPS).andExpect(status().isOk()).andExpect(jsonPath("$.data").value(BATCH));
        signed(HttpMethod.POST, SUBMIT, BODY.replace("101", "102"), OWNER, SUBMIT_OPS)
                .andExpect(status().isConflict());
        signed(HttpMethod.POST, SUBMIT, "{\"listingId\":101,\"prompt\":\"changed\"}", OWNER, SUBMIT_OPS)
                .andExpect(status().isConflict());
        signed(HttpMethod.POST, SUBMIT, "{\"listingId\":101,\"prompt\":\"prompt\",\"angles\":[\"failed\",\"first\"]}",
                OWNER, SUBMIT_OPS).andExpect(status().isConflict());
        signed(HttpMethod.POST, SUBMIT, BODY, "74", SUBMIT_OPS).andExpect(status().isForbidden());
        var persisted = store.findTaskContext(BATCH);
        assertThat(persisted.getRequest()).isEqualTo(admitted.getRequest());
        assertThat(persisted.getPermit()).isEqualTo(admitted.getPermit());
        assertThat(persisted.getResult()).isEqualTo(admitted.getResult());
        assertThat(persisted.getItems()).isEqualTo(admitted.getItems());
        assertThat(dispatchedOnce().permit()).isEqualTo(admitted.getPermit());
    }

    @Test
    void invalidIdsMissingPermissionsAndListingDenialNeverDispatch() throws Exception {
        mvc.perform(post(SUBMIT).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isUnauthorized());
        String uppercase = TASKS + "/batches/" + BATCH.toUpperCase(Locale.ROOT);
        signed(HttpMethod.POST, uppercase, BODY, OWNER, SUBMIT_OPS).andExpect(status().isBadRequest());
        signed(HttpMethod.GET, uppercase + "/evidence", "", OWNER, OWN_READ).andExpect(status().isBadRequest());
        signed(HttpMethod.GET, EVIDENCE, "", OWNER, OWN_READ).andExpect(status().isForbidden());
        signed(HttpMethod.POST, SUBMIT, BODY, OWNER, List.of("media.task.submit.own"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(listings);
        doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(listings).requireAssetWrite(101L);
        signed(HttpMethod.POST, SUBMIT, BODY, OWNER, SUBMIT_OPS).andExpect(status().isForbidden());
        assertThatThrownBy(() -> store.findTaskContext(BATCH)).isInstanceOf(AuthzException.class);
        verifyNoInteractions(queue);
    }

    @Test
    void dispatchFailureKeepsExactBindingWithoutRecoveryOrRetry() throws Exception {
        doThrow(new IllegalStateException("unconfirmed send")).when(queue)
                .convertAndSend(eq(mq.getGenerateTopic()), any(MediaGenerateTaskMessage.class));
        signed(HttpMethod.POST, SUBMIT, BODY, OWNER, SUBMIT_OPS).andExpect(status().isServiceUnavailable());
        var task = store.findTaskContext(BATCH);
        assertThat(task.getResult().status()).isEqualTo("FAILED");
        signed(HttpMethod.POST, SUBMIT, BODY, OWNER, SUBMIT_OPS)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value(BATCH));
        var dispatch = dispatchedOnce();
        assertThat(service.claimTaskForWorker(BATCH, dispatch.permit())).isNull();
        var restartedStore = new JdbcMediaTaskStoreService(database, Clock.fixed(admissionTime, ZoneOffset.UTC));
        assertThat(restartedStore.findOwnedBoundBatch(BATCH, OWNER).getResult()).isEqualTo(task.getResult());
        assertThat(restartedStore.claimQueuedTask(BATCH, dispatch.permit())).isNull();
        signed(HttpMethod.GET, EVIDENCE, "", OWNER, OWN_READ)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    void evidenceKeyDefaultsOffWithoutChangingOrdinarySubmit() throws Exception {
        configure(new MediaImageEvidenceSigner("", ""));
        signed(HttpMethod.POST, SUBMIT, BODY, OWNER, SUBMIT_OPS).andExpect(status().isServiceUnavailable());
        signed(HttpMethod.GET, EVIDENCE, "", OWNER, OWN_READ).andExpect(status().isServiceUnavailable());
        verifyNoInteractions(queue, listings);
        var response = signed(HttpMethod.POST, TASKS, BODY, OWNER, SUBMIT_OPS).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        var ordinaryId = JSON.readTree(response).get("data").asText();
        assertThat(ordinaryId).matches("[a-f0-9]{32}").isEqualTo(dispatchedOnce().taskId());
        assertThat(store.findTaskContext(ordinaryId).isBoundBatch()).isFalse();
    }

    @Test
    void confirmedManualRegenerationUsesOnlyTheExactFailedSlotAndKeepsOriginalHistory() throws Exception {
        signed(HttpMethod.POST, SUBMIT, BODY, OWNER, SUBMIT_OPS).andExpect(status().isOk());
        var originalMessage = dispatchedOnce();
        var provider = mock(MediaImageGenerationClient.class);
        var storage = mock(MediaObjectStorageClient.class);
        var file = new GeneratedMediaFile("fixture.png", new byte[]{1, 2, 3});
        when(provider.generateListingImages(101L, "prompt", List.of("first"))).thenReturn(List.of(file));
        when(provider.generateListingImages(101L, "prompt", List.of("failed")))
                .thenReturn(List.of(), List.of(), List.of(), List.of(), List.of(file));
        when(storage.upload(any(), any())).thenAnswer(call -> "fixture-store/" + call.getArgument(0));
        var worker = new MediaGenerateTaskConsumer(provider, storage, store, service, new MediaMinioProperties());
        worker.onMessage(originalMessage);
        worker.onMessage(originalMessage);
        var original = store.findTaskContext(BATCH);
        var originalItems = original.getItems();
        var originalResult = original.getResult();
        var exhausted = originalItems.get(1);
        dispatchedOnce();
        verify(provider, times(4)).generateListingImages(101L, "prompt", List.of("failed"));

        mvc.perform(get(ITEMS)).andExpect(status().isUnauthorized());
        signed(HttpMethod.GET, ITEMS, "", "74", List.of("media.task.read.own", "media.task.read.all"))
                .andExpect(status().isForbidden());
        var itemResponse = signed(HttpMethod.GET, ITEMS, "", OWNER, OWN_READ).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].status").value("SUCCEEDED"))
                .andReturn().getResponse().getContentAsString();
        assertThat(JSON.readTree(itemResponse).at("/data/1")).isEqualTo(JSON.valueToTree(Map.of(
                "imageUuid", exhausted.imageUuid().toString(), "status", "FAILED_AWAITING_BROKER",
                "angle", "failed", "attemptCount", 4)));

        String path = regenerationPath(exhausted.imageUuid());
        var click = click(NEW_BATCH);
        signed(HttpMethod.POST, path, click, OWNER, SUBMIT_OPS)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value(NEW_BATCH));
        var successor = store.findOwnedBoundBatch(NEW_BATCH, OWNER);
        var newMessage = dispatched(2).get(1);
        assertThat(newMessage.taskId()).isEqualTo(NEW_BATCH);
        assertThat(newMessage.permit()).isEqualTo(successor.getPermit());
        assertThat(newMessage.permit().authorizationContext().requestId())
                .isNotEqualTo(originalMessage.permit().authorizationContext().requestId());
        assertThat(successor.getRegenerationSource()).isEqualTo(new RegenerationSource(BATCH, exhausted.imageUuid()));
        assertThat(successor.getRequest().angles()).containsExactly("failed");
        assertThat(successor.getRequest().expectedAssetCount()).isEqualTo(1);
        assertThat(successor.getItems()).hasSize(1);
        var regenerated = successor.getItems().get(0);
        assertThat(regenerated.imageUuid()).isNotIn(exhausted.imageUuid(), originalItems.get(0).imageUuid());
        assertThat(regenerated.version()).isEqualTo(1L);
        assertThatThrownBy(() -> service.claimTaskForWorker(NEW_BATCH, originalMessage.permit()))
                .isInstanceOf(AuthzException.class);

        worker.onMessage(newMessage);
        worker.onMessage(newMessage);
        signed(HttpMethod.POST, path, click, OWNER, SUBMIT_OPS)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value(NEW_BATCH));
        var persistedSuccessor = store.findTaskContext(NEW_BATCH);
        assertThat(persistedSuccessor.getRegenerationSource()).isEqualTo(successor.getRegenerationSource());
        assertThat(persistedSuccessor.getPermit()).isEqualTo(successor.getPermit());
        assertThat(persistedSuccessor.getItems().get(0).imageUuid()).isEqualTo(regenerated.imageUuid());
        verify(listings, times(3)).requireAssetWrite(101L);
        verify(provider).generateListingImages(101L, "prompt", List.of("first"));
        verify(provider, times(5)).generateListingImages(101L, "prompt", List.of("failed"));
        verify(storage).upload(eq("101/" + NEW_BATCH + "/" + regenerated.imageUuid() + "/v1.png"), any());
        var persistedOriginal = store.findTaskContext(BATCH);
        assertThat(persistedOriginal.getItems()).isEqualTo(originalItems);
        assertThat(persistedOriginal.getResult()).isEqualTo(originalResult);
        signed(HttpMethod.GET, TASKS + "/batches/" + NEW_BATCH + "/evidence", "", OWNER, OWN_READ)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].batchId").value(NEW_BATCH))
                .andExpect(jsonPath("$.data[0].image.imageUuid").value(regenerated.imageUuid().toString()));
        dispatched(2);
    }

    @Test
    void invalidClicksAndCurrentListingDenialCannotAdmitWork() throws Exception {
        var source = finishOriginal(Outcome.SUCCEEDED, Outcome.PROVIDER_FAILURE);
        String path = regenerationPath(source.getItems().get(1).imageUuid());
        var click = click(NEW_BATCH);
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(click))
                .andExpect(status().isUnauthorized());
        for (String invalid : List.of(click.replace("true", "false"), click.replace("true", "\"true\""),
                "{\"newBatchId\":\"" + NEW_BATCH + "\"}", click + "{}", click(BATCH),
                click(NEW_BATCH.toUpperCase(Locale.ROOT)), click.replace("true", "false,\"userConfirmed\":true"))) {
            signed(HttpMethod.POST, path, invalid, OWNER, SUBMIT_OPS).andExpect(status().isBadRequest());
        }
        for (String extra : List.of("\"listingId\":999", "\"prompt\":\"spoof\"", "\"angle\":\"spoof\"",
                "\"angles\":[\"spoof\"]")) {
            signed(HttpMethod.POST, path, click.replace("}", "," + extra + "}"), OWNER, SUBMIT_OPS)
                    .andExpect(status().isBadRequest());
        }
        signed(HttpMethod.POST, path, click, "74", List.of("media.task.submit.all", "media.generate.background",
                "listing.assets.bind.all")).andExpect(status().isForbidden());
        signed(HttpMethod.POST, path, click, OWNER, List.of("media.task.submit.own", "listing.assets.bind.own"))
                .andExpect(status().isForbidden());
        signed(HttpMethod.POST, regenerationPath(source.getItems().get(0).imageUuid()), click, OWNER, SUBMIT_OPS)
                .andExpect(status().isConflict());
        signed(HttpMethod.POST, regenerationPath(UUID.randomUUID()), click, OWNER, SUBMIT_OPS)
                .andExpect(status().isForbidden());
        signed(HttpMethod.POST, path.replace(BATCH, UUID.randomUUID().toString()), click, OWNER, SUBMIT_OPS)
                .andExpect(status().isForbidden());
        verify(listings).requireAssetWrite(101L); // Only the original submission.
        doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(listings).requireAssetWrite(101L);
        signed(HttpMethod.POST, path, click, OWNER, SUBMIT_OPS).andExpect(status().isForbidden());
        assertThatThrownBy(() -> store.findTaskContext(NEW_BATCH)).isInstanceOf(AuthzException.class);
        dispatchedOnce();
    }

    @Test
    void expiredAndUnconfirmedItemsAreNotManualCandidates() throws Exception {
        var source = finishOriginal(Outcome.PERMIT_EXPIRED, Outcome.UPLOAD_UNCONFIRMED);
        for (var item : source.getItems()) {
            signed(HttpMethod.POST, regenerationPath(item.imageUuid()), click(NEW_BATCH), OWNER, SUBMIT_OPS)
                    .andExpect(status().isConflict());
        }
        verify(listings).requireAssetWrite(101L);
        dispatchedOnce();
    }

    @Test
    void regeneratingOneSlotOnlyReplaysThatExactLinkEvenWhenDifferentSlotsHaveIdenticalAngles() throws Exception {
        signed(HttpMethod.POST, SUBMIT, BODY.replace("}", ",\"angles\":[\"same\",\"same\"]}"), OWNER, SUBMIT_OPS)
                .andExpect(status().isOk());
        var source = finishDispatchedOriginal(Outcome.PROVIDER_FAILURE, Outcome.PROVIDER_FAILURE);
        String first = regenerationPath(source.getItems().get(0).imageUuid());
        String second = regenerationPath(source.getItems().get(1).imageUuid());
        signed(HttpMethod.POST, first, click(NEW_BATCH), OWNER, SUBMIT_OPS).andExpect(status().isOk());
        signed(HttpMethod.POST, first, click(UUID.randomUUID().toString()), OWNER, SUBMIT_OPS)
                .andExpect(status().isConflict());
        signed(HttpMethod.POST, second, click(NEW_BATCH), OWNER, SUBMIT_OPS).andExpect(status().isConflict());
        signed(HttpMethod.POST, TASKS + "/batches/" + NEW_BATCH, BODY.replace("}", ",\"angles\":[\"same\"]}"),
                OWNER, SUBMIT_OPS).andExpect(status().isConflict());
        signed(HttpMethod.POST, first, click(NEW_BATCH), OWNER, SUBMIT_OPS)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value(NEW_BATCH));
        dispatched(2);
    }

    @Test
    void unconfirmedRegenerationDispatchIsNeverRetriedByClickReplay() throws Exception {
        var source = finishOriginal(Outcome.SUCCEEDED, Outcome.PROVIDER_FAILURE);
        String path = regenerationPath(source.getItems().get(1).imageUuid());
        doThrow(new IllegalStateException("unconfirmed send")).when(queue)
                .convertAndSend(eq(mq.getGenerateTopic()), any(MediaGenerateTaskMessage.class));
        signed(HttpMethod.POST, path, click(NEW_BATCH), OWNER, SUBMIT_OPS).andExpect(status().isServiceUnavailable());
        signed(HttpMethod.POST, path, click(NEW_BATCH), OWNER, SUBMIT_OPS)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value(NEW_BATCH));
        var task = store.findTaskContext(NEW_BATCH);
        assertThat(task.getResult().status()).isEqualTo("FAILED");
        assertThat(service.claimTaskForWorker(NEW_BATCH, dispatched(2).get(1).permit())).isNull();
        doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(listings).requireAssetWrite(101L);
        signed(HttpMethod.POST, path, click(NEW_BATCH), OWNER, SUBMIT_OPS).andExpect(status().isForbidden());
        dispatched(2);
    }

    private static String regenerationPath(UUID imageUuid) {
        return ITEMS + "/" + imageUuid + "/regenerate";
    }

    private static String click(String batchId) {
        return "{\"newBatchId\":\"" + batchId + "\",\"userConfirmed\":true}";
    }

    private MediaTaskContext finishOriginal(Outcome first, Outcome second) throws Exception {
        signed(HttpMethod.POST, SUBMIT, BODY, OWNER, SUBMIT_OPS).andExpect(status().isOk());
        return finishDispatchedOriginal(first, second);
    }

    private MediaTaskContext finishDispatchedOriginal(Outcome... outcomes) {
        var message = dispatchedOnce();
        var claim = service.claimTaskForWorker(message.taskId(), message.permit());
        for (int index = 0; index < outcomes.length; index++) {
            for (int count = outcomes[index] == Outcome.PROVIDER_FAILURE ? 4 : 1; count > 0; count--) {
                int number = store.startAttempt(claim, index).number();
                store.finishAttempt(claim, index, number, outcomes[index], "fixture-store/" + index, SHA);
            }
        }
        store.finishTask(claim);
        return store.findTaskContext(message.taskId());
    }

    private MediaGenerateTaskMessage dispatchedOnce() {
        return dispatched(1).get(0);
    }

    private List<MediaGenerateTaskMessage> dispatched(int count) {
        var message = ArgumentCaptor.forClass(MediaGenerateTaskMessage.class);
        verify(queue, times(count)).convertAndSend(eq(mq.getGenerateTopic()), message.capture());
        return message.getAllValues();
    }

    @Test
    void legacyRuntimeStoreRejectsBoundAdmissionWithoutSendingToQueue() throws Exception {
        store = new MediaTaskStoreServiceImpl(Clock.systemUTC(), false);
        configure(new MediaImageEvidenceSigner(MEDIA_KEY_ID, tempDir.resolve("evidence-key.pem").toString()));
        signed(HttpMethod.POST, SUBMIT, BODY, OWNER, SUBMIT_OPS).andExpect(status().isServiceUnavailable());
        verifyNoInteractions(queue);
    }

    private void configure(MediaImageEvidenceSigner evidenceSigner) {
        var taskProperties = new MediaTaskProperties();
        taskProperties.setDefaultAngles(List.of("first", "failed"));
        service = new MediaGenerationTaskServiceImpl(queue, mq, taskProperties, store,
                new MediaBackgroundPermitSigner(auth), listings, evidenceSigner);
        mvc = MockMvcBuilders.standaloneSetup(new MediaWorkerController(service))
                .setControllerAdvice(new AuthzRestExceptionHandler())
                .addFilters(new MediaAuthorizationIngressFilter(auth)).build();
    }

    private ResultActions signed(HttpMethod method, String path, String body, String actor, List<String> operations)
            throws Exception {
        long now = Instant.now().getEpochSecond();
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String hash = AuthzCanonicalHash.bodyHash(bytes);
        String requestId = UUID.randomUUID().toString();
        var binding = new RequestBinding("gateway", AUDIENCE, method.name(), path, path, List.of(), requestId,
                null, null, hash, hash, NONCE, now, now + 30);
        var identities = Map.of("BROKER", 901L);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actor, 1, 1, false,
                AuthzOperationPolicy.requiredPermissions(operations), null, identities, AuthzContract.ALGORITHM,
                AUTH_KEY_ID, null), authKey.getPrivate());
        String permissionHash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext(actor, 1, 0, permissionHash, operations,
                AUDIENCE, requestId, null, null, hash, AuthzCanonicalHash.resolveRequestHash(TOKEN, binding), NONCE,
                now, now + 30, now + 30, identities, AuthzContract.ALGORITHM, AUTH_KEY_ID, null), authKey.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(actor, 1, 0, AuthorizationStatus.ACTIVE,
                permissionHash, now, now + 30, NONCE, AuthzContract.ALGORITHM, AUTH_KEY_ID, null), authKey.getPrivate());
        return mvc.perform(request(method, path).contentType(MediaType.APPLICATION_JSON).content(bytes)
                .header("Authorization", "Bearer " + TOKEN)
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER, AuthzWireCodec.encodeBinding(binding))
                .header(AuthzTransportHeaders.RESPONSE_HEADER,
                        AuthzWireCodec.encodeResponse(new AuthzResponse(snapshot, context, freshness))));
    }
}
