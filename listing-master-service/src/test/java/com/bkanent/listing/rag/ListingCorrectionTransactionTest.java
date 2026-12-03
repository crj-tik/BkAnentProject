package com.bkanent.listing.rag;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SpecVersion;
import java.nio.file.Path;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.bkanent.common.authz.*;
import com.bkanent.common.rpc.RagPrincipalRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.config.ListingPrivateInfoProperties;
import com.bkanent.listing.config.ListingRagProperties;
import com.bkanent.listing.controller.ListingController;
import com.bkanent.listing.controller.ListingRagExceptionHandler;
import com.bkanent.listing.converter.ListingConverter;
import com.bkanent.listing.mapper.ListingAssetMapper;
import com.bkanent.listing.mapper.ListingCorrectionRecordMapper;
import com.bkanent.listing.mapper.ListingPriceRecordMapper;
import com.bkanent.listing.mapper.ListingPrivateInfoMapper;
import com.bkanent.listing.model.ListingAssetUpsertItem;
import com.bkanent.listing.search.ListingKnowledgeDocumentAssembler;
import com.bkanent.listing.service.impl.ListingAssetServiceImpl;
import com.bkanent.listing.service.impl.ListingManagementServiceImpl;
import com.bkanent.listing.service.impl.ListingPrivateInfoServiceImpl;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/** 2.3/2.8：真实签名管理入口、Spring/H2 原子校正，保持在售并逐字段保护资料和审计。 */
class ListingCorrectionTransactionTest extends ListingApplicationH2Fixture {
    @Test void managementWriteSchemaValidatesBothRoutesAndExactAmounts() throws Exception {
        var factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
        String uri = Path.of("..", "docs", "contracts", "listing-correction.schema.json").toAbsolutePath().toUri().toString();
        var correct = factory.getSchema(SchemaLocation.of(uri));
        var assetsOnly = factory.getSchema(SchemaLocation.of(uri + "#/$defs/AssetsInput"));
        var decimals = json.copy().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        for (String input : List.of(
                "{\"expectedVersion\":5,\"askingPriceYuan\":3100000.01}",
                "{\"expectedVersion\":5,\"totalPrice\":310.000001}",
                "{\"expectedVersion\":5,\"description\":null,\"certificateNo\":null,\"imageUrls\":[]}")) {
            assertTrue(correct.validate(decimals.readTree(input)).isEmpty(), input);
        }
        for (String input : List.of(
                "{\"askingPriceYuan\":3100000.01}",
                "{\"expectedVersion\":\"5\",\"askingPriceYuan\":3100000.01}",
                "{\"expectedVersion\":5,\"askingPriceYuan\":3100000.001}",
                "{\"expectedVersion\":5,\"askingPriceYuan\":3100000,\"totalPrice\":310}",
                "{\"expectedVersion\":5,\"area\":0}",
                "{\"expectedVersion\":5,\"status\":\"ON_SALE\"}",
                "{\"expectedVersion\":5,\"address\":null}",
                "{\"expectedVersion\":5,\"imageUrls\":[\"old,new\"]}")) {
            assertFalse(correct.validate(decimals.readTree(input)).isEmpty(), input);
        }
        assertTrue(assetsOnly.validate(decimals.readTree("{\"expectedVersion\":5,\"imageUrls\":[]}")).isEmpty());
        assertFalse(assetsOnly.validate(decimals.readTree("{\"expectedVersion\":5,\"address\":\"not an asset\"}")).isEmpty());
    }
    private static final String UPDATE = "listing.update.own";
    private static final String ASSETS = "listing.assets.bind.own";
    private static final String PATH = "/listings/11";
    private static final String KEY_ID = "correction-test-authority";
    private static final String TOKEN = "correction-test-access";
    private static final String OLD_CERTIFICATE = "原产权证号-仅私有";
    private static final String NEW_CERTIFICATE = "新产权证号-仅私有";
    private static final String OLD_IMAGE = "private-test://old-image";
    private static final String NEW_IMAGE = "private-test://new-image";
    private final ListingPrivateInfoProperties encryption = new ListingPrivateInfoProperties();
    private MockMvc correctionMvc;
    private KeyPair authority;
    private ListingPrivateInfoServiceImpl privateInfo;
    private ListingAssetServiceImpl assets;

    @BeforeEach void correctionSetup() throws Exception {
        jdbc.update("""
                UPDATE listing_info SET asking_price_yuan=3202500.00,description='original description',
                  community_name='original community',district_code='440106',floor_level='middle',
                  decoration='decorated',certificate_no=NULL WHERE id=11
                """);
        jdbc.execute("""
                CREATE TABLE listing_price_record (id BIGINT AUTO_INCREMENT PRIMARY KEY,listing_id BIGINT NOT NULL,
                  old_price_yuan DECIMAL(16,2),new_price_yuan DECIMAL(16,2) NOT NULL,reason VARCHAR(255),
                  operator_user_id BIGINT NOT NULL,request_id VARCHAR(128) NOT NULL,created_at TIMESTAMP,
                  UNIQUE(listing_id,operator_user_id,request_id))
                """);
        jdbc.execute("""
                CREATE TABLE listing_correction_record (id VARCHAR(36) PRIMARY KEY,listing_id BIGINT NOT NULL,
                  operator_user_id BIGINT NOT NULL,previous_version BIGINT NOT NULL,resulting_version BIGINT NOT NULL,
                  changed_fields CLOB NOT NULL,occurred_at TIMESTAMP NOT NULL,index_event_id VARCHAR(64) NOT NULL,
                  UNIQUE(listing_id,resulting_version))
                """);
        var cfg = new MybatisConfiguration();
        cfg.setEnvironment(new Environment("correction-h2", new SpringManagedTransactionFactory(), jdbc.getDataSource()));
        cfg.addMapper(ListingPriceRecordMapper.class);
        cfg.addMapper(ListingCorrectionRecordMapper.class);
        cfg.addMapper(ListingAssetMapper.class);
        cfg.addMapper(ListingPrivateInfoMapper.class);
        var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));
        assets = transactional(new ListingAssetServiceImpl(session.getMapper(ListingAssetMapper.class), domain));
        privateInfo = transactional(new ListingPrivateInfoServiceImpl(session.getMapper(ListingPrivateInfoMapper.class), domain, encryption));
        var identity = new ListingRagIdentity(new ListingRagProperties(),
                new StaticListableBeanFactory().getBeanProvider(RagPrincipalRpcService.class));
        var management = transactional(new ListingManagementServiceImpl(domain, new ListingConverter(), null,
                new ListingKnowledgeDocumentAssembler(), outbox, identity, session.getMapper(ListingPriceRecordMapper.class),
                history, receipts, customer, assets, privateInfo, tx.getTransactionManager(),
                session.getMapper(ListingCorrectionRecordMapper.class)));
        tx.executeWithoutResult(ignored -> assets.replaceAssets(11L, List.of(
                new ListingAssetUpsertItem("IMAGE", OLD_IMAGE, "BUYER", 0, "ACTIVE"),
                new ListingAssetUpsertItem("FLOOR_PLAN", "private-test://old-plan", "BUYER", 0, "ACTIVE"),
                new ListingAssetUpsertItem("VIDEO", "private-test://old-video", "BUYER", 0, "ACTIVE")),
                Set.of("IMAGE", "FLOOR_PLAN", "VIDEO"), 123L));
        authority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var ingress = new ListingAuthorizationProperties();
        ingress.setEnabled(true);
        ingress.setAuthorityPublicKeys(Map.of(KEY_ID, ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        correctionMvc = MockMvcBuilders.standaloneSetup(new ListingController(management))
                .setControllerAdvice(new ListingRagExceptionHandler(), new AuthzRestExceptionHandler())
                .addFilters(new ListingAuthorizationIngressFilter(ingress)).build();
    }

    @Test void onSaleCorrectionChangesFactsPriceAndAssetsWithoutAnotherApproval() throws Exception {
        var patch = patch().put("address", "corrected address").put("layout", "3BR")
                .put("area", new BigDecimal("99.75")).put("description", "corrected description")
                .put("askingPriceYuan", new BigDecimal("3100000.55"));
        patch.putArray("imageUrls").add(NEW_IMAGE);
        JsonNode detail = accepted(perform(patch));
        assertEquals("ON_SALE", detail.path("status").asText());
        assertEquals(6, detail.path("version").asLong());
        assertEquals("corrected address", detail.path("address").asText());
        assertEquals("corrected description", detail.path("description").asText());
        assertMoney("3100000.55", detail.path("askingPriceYuan").decimalValue());
        assertMoney("310.000055", detail.path("totalPrice").decimalValue());
        assertEquals(1, domain.searchOnSalePage(null).rows().size());
        assertEquals(0, count("listing_application"));
        assertEquals(0, count("listing_application_review"));
        assertEquals(0, count("listing_status_record"));
        assertEquals(901L, value("SELECT owner_customer_id FROM listing_info WHERE id=11"));
        assertEquals(123L, value("SELECT owner_user_id FROM listing_info WHERE id=11"));
        assertEquals(1, count("listing_price_record"));
        var price = jdbc.queryForMap("SELECT * FROM listing_price_record");
        assertMoney("3202500.00", (BigDecimal) price.get("OLD_PRICE_YUAN"));
        assertMoney("3100000.55", (BigDecimal) price.get("NEW_PRICE_YUAN"));
        assertEquals(123L, ((Number) price.get("OPERATOR_USER_ID")).longValue());
        JsonNode changes = assertOneCorrection();
        assertEquals("original address", changes.path("address").path("before").asText());
        assertEquals("corrected address", changes.path("address").path("after").asText());
        assertEquals("original description", changes.path("description").path("before").asText());
        assertTrue(changes.has("askingPriceYuan"));
        assertTrue(changes.has("imageAssetIds"));
        assertFalse(changes.toString().contains(OLD_IMAGE));
        assertFalse(changes.toString().contains(NEW_IMAGE));
        verifyNoInteractions(customer);
    }

    @Test void omittedFieldsAndAssetTypesRemainUnchanged() throws Exception {
        var detail = accepted(perform(patch().put("address", "new address only")));
        assertEquals("original title", detail.path("title").asText());
        assertEquals("2BR", detail.path("layout").asText());
        assertEquals("original description", detail.path("description").asText());
        assertMoney("88.50", detail.path("area").decimalValue());
        assertMoney("3202500.00", detail.path("askingPriceYuan").decimalValue());
        assertEquals(OLD_IMAGE, detail.path("imageUrls").path(0).asText());
        assertEquals("private-test://old-plan", detail.path("floorPlanUrls").path(0).asText());
        assertEquals("private-test://old-video", detail.path("videoUrls").path(0).asText());
        assertEquals(3, activeAssets());
        assertEquals(3, count("listing_asset"));
        assertEquals(0, count("listing_price_record"));
        var changes = assertOneCorrection();
        assertEquals(Set.of("address"), fields(changes));
    }

    @Test void explicitEmptyImageListClearsOnlyImagesAndAuditUsesAssetIds() throws Exception {
        var patch = patch();
        patch.putArray("imageUrls");
        var detail = accepted(perform(patch));
        assertEquals(0, detail.path("imageUrls").size());
        assertEquals(1, detail.path("floorPlanUrls").size());
        assertEquals(1, detail.path("videoUrls").size());
        assertEquals(2, activeAssets());
        var changes = assertOneCorrection();
        assertTrue(changes.has("imageAssetIds"));
        assertFalse(changes.toString().contains(OLD_IMAGE));
        assertFalse(changes.has("imageUrls"));
    }

    @Test void assetReplacementRequiresItsOwnExactOperation() throws Exception {
        var patch = patch().put("address", "must roll back");
        patch.putArray("imageUrls").add(NEW_IMAGE);
        rejected(perform(patch, "123", false, List.of(UPDATE, READ)), 403, "PERMISSION_DENIED");
        assertUnchanged();
    }

    @Test void dedicatedAssetsPutRequiresVersionAndRejectsNonAssetFields() throws Exception {
        String route = PATH + "/assets";
        var noVersion = json.createObjectNode();
        noVersion.putArray("imageUrls").add(NEW_IMAGE);
        rejected(correctionMvc.perform(signed("PUT", route, null, json.writeValueAsBytes(noVersion),
                "123", false, List.of(ASSETS, READ))).andReturn(), 400, "INVALID_ARGUMENT");
        assertUnchanged();
        var forbidden = patch().put("address", "cannot smuggle facts");
        forbidden.putArray("imageUrls").add(NEW_IMAGE);
        rejected(correctionMvc.perform(signed("PUT", route, null, json.writeValueAsBytes(forbidden),
                "123", false, List.of(ASSETS, READ))).andReturn(), 400, "INVALID_ARGUMENT");
        assertUnchanged();
        var patch = patch();
        patch.putArray("imageUrls").add(NEW_IMAGE);
        var detail = accepted(correctionMvc.perform(signed("PUT", route, null, json.writeValueAsBytes(patch),
                "123", false, List.of(ASSETS, READ))).andReturn());
        assertEquals(NEW_IMAGE, detail.path("imageUrls").path(0).asText());
        assertEquals("private-test://old-plan", detail.path("floorPlanUrls").path(0).asText());
        assertEquals("original address", detail.path("address").asText());
        assertEquals(0, count("listing_price_record"));
        assertEquals(Set.of("imageAssetIds"), fields(assertOneCorrection()));
    }

    @Test void signedAssetDeleteRejectsStaleVersionAndAtomicallyRemovesLegacyReference() throws Exception {
        jdbc.update("UPDATE listing_info SET image_urls=? WHERE id=11", OLD_IMAGE);
        long assetId = value("SELECT id FROM listing_asset WHERE asset_type='IMAGE' AND deleted=0");
        String route = "/listings/assets/" + assetId;
        rejected(correctionMvc.perform(signed("DELETE", route, "expectedVersion=4", new byte[0],
                "123", false, List.of(ASSETS, READ))).andReturn(), 409, "LISTING_VERSION_CONFLICT");
        assertUnchanged();
        assertEquals(OLD_IMAGE, jdbc.queryForObject("SELECT image_urls FROM listing_info WHERE id=11", String.class));
        accepted(correctionMvc.perform(signed("DELETE", route, "expectedVersion=5", new byte[0],
                "123", false, List.of(ASSETS, READ))).andReturn());
        assertNull(jdbc.queryForObject("SELECT image_urls FROM listing_info WHERE id=11", String.class));
        assertEquals(2, activeAssets());
        assertEquals(1, value("SELECT deleted FROM listing_asset WHERE id=" + assetId));
        var changes = assertOneCorrection();
        assertEquals(Set.of("imageAssetIds"), fields(changes));
        assertEquals(Long.toString(assetId), changes.path("imageAssetIds").path("before").path(0).asText());
        assertEquals(0, changes.path("imageAssetIds").path("after").size());
        assertFalse(changes.toString().contains(OLD_IMAGE));
        assertEquals(0, count("listing_price_record"));
    }

    @Test void ordinaryCorrectionCannotChangeOwnerEvenAlongsideValidCorrections() throws Exception {
        rejected(perform(patch().put("ownerCustomerId", 902L).put("address", "must not save")
                .put("askingPriceYuan", 1000000)), 409, "OWNER_ASSOCIATION_COMMAND_REQUIRED");
        assertUnchanged();
        verifyNoInteractions(customer);
    }

    @Test void currentOwnerEchoAndIdenticalFactsAreANoOp() throws Exception {
        var detail = accepted(perform(patch().put("ownerCustomerId", 901L).put("address", "original address")
                .put("askingPriceYuan", new BigDecimal("3202500.00"))));
        assertEquals(5, detail.path("version").asLong());
        assertUnchanged();
    }

    @Test void emptyCorrectionIsANoOp() throws Exception {
        assertEquals(5, accepted(perform(patch())).path("version").asLong());
        assertUnchanged();
    }

    @Test void explicitNullOptionalDescriptionClearsWithoutClearingOtherFields() throws Exception {
        var detail = accepted(perform(patch().putNull("description")));
        assertTrue(detail.path("description").isNull());
        assertEquals("original address", detail.path("address").asText());
        var changes = assertOneCorrection();
        assertEquals("original description", changes.path("description").path("before").asText());
        assertTrue(changes.path("description").path("after").isNull());
    }

    @Test void staleClientVersionCannotOverwriteCurrentFacts() throws Exception {
        rejected(perform(patch().put("expectedVersion", 4).put("address", "stale change")),
                409, "LISTING_VERSION_CONFLICT");
        assertUnchanged();
    }

    @Test void secondCorrectionWithOldVersionPreservesFirstCommittedHistory() throws Exception {
        accepted(perform(patch().put("address", "first change")));
        rejected(perform(patch().put("address", "late overwrite")), 409, "LISTING_VERSION_CONFLICT");
        assertEquals("first change", jdbc.queryForObject("SELECT address FROM listing_info WHERE id=11", String.class));
        assertOneCorrection();
    }

    @Test void anotherBrokerCannotCorrectByClaimingTheSameBrokerId() throws Exception {
        rejected(perform(patch().put("address", "intrusion"), "456", false, List.of(UPDATE, READ, ASSETS)),
                403, "PERMISSION_DENIED");
        assertUnchanged();
    }

    @Test void broadAdministratorOperationAloneDoesNotGrantOwnership() throws Exception {
        rejected(perform(patch().put("address", "intrusion"), "456", true,
                List.of(UPDATE, "listing.update.all", READ, ASSETS)), 403, "PERMISSION_DENIED");
        assertUnchanged();
    }

    @Test void missingExpectedVersionFailsBeforeAnyMutation() throws Exception {
        var patch = patch().put("address", "missing version");
        patch.remove("expectedVersion");
        rejected(perform(patch), 400, "INVALID_ARGUMENT");
        assertUnchanged();
    }

    @ParameterizedTest @ValueSource(strings = {"-1", "5.1", "9223372036854775808", "null"})
    void invalidVersionCannotBeCoerced(String invalid) throws Exception {
        var patch = patch().put("address", "bad version");
        patch.set("expectedVersion", json.readTree(invalid));
        rejected(perform(patch), 400, "INVALID_ARGUMENT");
        assertUnchanged();
    }

    @ParameterizedTest @ValueSource(strings = {"0", "-1", "3100000.001", "100000000000000.00"})
    void invalidYuanCannotBeRoundedOrTruncated(String amount) throws Exception {
        rejected(perform(patch().put("askingPriceYuan", new BigDecimal(amount))), 400, "INVALID_ARGUMENT");
        assertUnchanged();
    }

    @Test void legacyWanAlternativeKeepsCentPrecisionExactly() throws Exception {
        var detail = accepted(perform(patch().put("totalPrice", new BigDecimal("1.234567"))));
        assertMoney("12345.67", detail.path("askingPriceYuan").decimalValue());
        assertMoney("1.234567", detail.path("totalPrice").decimalValue());
        assertMoney("12345.67", jdbc.queryForObject("SELECT new_price_yuan FROM listing_price_record", BigDecimal.class));
        assertOneCorrection();
    }

    @Test void bothPriceUnitsAreRejectedEvenIfTheirValuesAgree() throws Exception {
        rejected(perform(patch().put("askingPriceYuan", 1000000).put("totalPrice", 100)), 400, "INVALID_ARGUMENT");
        assertUnchanged();
    }

    @Test void unknownFieldsCannotWriteStatusOrManagerOrVerificationFacts() throws Exception {
        rejected(perform(patch().put("status", "OFFLINE").put("ownerUserId", 456)), 400, "INVALID_ARGUMENT");
        assertUnchanged();
    }

    @Test void malformedAssetDoesNotCommitOtherValidChanges() throws Exception {
        var patch = patch().put("address", "must not survive").put("askingPriceYuan", 3000000);
        patch.putArray("imageUrls").add(" ");
        rejected(perform(patch), 400, "INVALID_ARGUMENT");
        assertUnchanged();
    }

    @Test void changedCertificateUsesPrivateEncryptionAndProtectedAuditOnly() throws Exception {
        seedCertificate();
        var detail = accepted(perform(patch().put("certificateNo", NEW_CERTIFICATE)));
        assertEquals(NEW_CERTIFICATE, detail.path("certificateNo").asText());
        assertNull(jdbc.queryForObject("SELECT certificate_no FROM listing_info WHERE id=11", String.class));
        assertEquals(NEW_CERTIFICATE, privateInfo.readCertificate(11L));
        assertEquals(1, count("listing_private_info"));
        var changes = assertOneCorrection();
        assertTrue(changes.path("certificateNo").path("protected").asBoolean());
        String audit = changes.toString();
        assertFalse(audit.contains(OLD_CERTIFICATE));
        assertFalse(audit.contains(NEW_CERTIFICATE));
        String projection = jdbc.queryForObject("SELECT payload FROM listing_rag_outbox", String.class);
        assertFalse(projection.contains(OLD_CERTIFICATE));
        assertFalse(projection.contains(NEW_CERTIFICATE));
    }

    @Test void explicitNullCertificatePreservesExistingSecret() throws Exception {
        seedCertificate();
        var detail = accepted(perform(patch().putNull("certificateNo").put("address", "new address")));
        assertEquals(OLD_CERTIFICATE, detail.path("certificateNo").asText());
        assertEquals(OLD_CERTIFICATE, privateInfo.readCertificate(11L));
        assertFalse(assertOneCorrection().has("certificateNo"));
    }

    @Test void ownerNameAndPrivateDocumentReferencesAreProtectedInAudit() throws Exception {
        var detail = accepted(perform(patch().put("ownerName", "受保护业主姓名")
                .put("propertyCertificateUrl", "private-test://sensitive-certificate")
                .put("contractUrl", "private-test://sensitive-contract")));
        assertEquals("受保护业主姓名", detail.path("ownerName").asText());
        var changes = assertOneCorrection();
        for (String field : List.of("ownerName", "propertyCertificateUrl", "contractUrl")) {
            assertTrue(changes.path(field).path("protected").asBoolean(), field);
            assertEquals(Set.of("protected"), fields(changes.path(field)));
        }
        assertFalse(changes.toString().contains("受保护业主姓名"));
        assertFalse(changes.toString().contains("private-test://"));
    }

    @Test void certificateWithoutEncryptionKeyRejectsTheEntireCorrection() throws Exception {
        rejected(perform(patch().put("certificateNo", NEW_CERTIFICATE).put("address", "must not survive")),
                400, "INVALID_ARGUMENT");
        assertUnchanged();
        assertEquals(0, count("listing_private_info"));
    }

    @Test void outboxFailureRollsBackFactsPriceAssetsSecretAndCorrectionHistory() throws Exception {
        seedCertificate();
        byte[] originalCipher = jdbc.queryForObject("SELECT certificate_no_ciphertext FROM listing_private_info WHERE listing_id=11", byte[].class);
        jdbc.execute("ALTER TABLE listing_rag_outbox ADD CONSTRAINT forced_correction_outbox_failure CHECK (listing_id < 0)");
        var patch = patch().put("address", "must roll back").put("askingPriceYuan", 3000000).put("certificateNo", NEW_CERTIFICATE);
        patch.putArray("imageUrls").add(NEW_IMAGE);
        assertThrows(Exception.class, () -> perform(patch));
        assertUnchanged();
        assertArrayEquals(originalCipher, jdbc.queryForObject("SELECT certificate_no_ciphertext FROM listing_private_info WHERE listing_id=11", byte[].class));
        assertEquals(OLD_CERTIFICATE, privateInfo.readCertificate(11L));
        jdbc.execute("ALTER TABLE listing_rag_outbox DROP CONSTRAINT forced_correction_outbox_failure");
        accepted(perform(patch));
        assertOneCorrection();
    }

    @Test void auditFailureRollsBackTheBusinessRowAndPriceHistory() throws Exception {
        jdbc.execute("ALTER TABLE listing_correction_record ADD CONSTRAINT forced_correction_audit_failure CHECK (resulting_version < 0)");
        assertThrows(Exception.class, () -> perform(patch().put("address", "must roll back").put("askingPriceYuan", 3000000)));
        assertUnchanged();
    }

    @Test void concurrentCorrectionsWithOneExpectedVersionHaveExactlyOneWinner() throws Exception {
        var start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> { assertTrue(start.await(10, TimeUnit.SECONDS)); return perform(patch().put("address", "first concurrent")); });
            var second = executor.submit(() -> { assertTrue(start.await(10, TimeUnit.SECONDS)); return perform(patch().put("address", "second concurrent")); });
            start.countDown();
            var a = first.get(20, TimeUnit.SECONDS);
            var b = second.get(20, TimeUnit.SECONDS);
            assertEquals(Set.of(200, 409), Set.of(a.getResponse().getStatus(), b.getResponse().getStatus()));
            rejected(a.getResponse().getStatus() == 409 ? a : b, 409, "LISTING_VERSION_CONFLICT");
            accepted(a.getResponse().getStatus() == 200 ? a : b);
            assertTrue(Set.of("first concurrent", "second concurrent").contains(jdbc.queryForObject("SELECT address FROM listing_info WHERE id=11", String.class)));
            assertOneCorrection();
            assertEquals(0, count("listing_price_record"));
            assertEquals(3, activeAssets());
        } finally {
            executor.shutdownNow();
        }
    }

    private ObjectNode patch() { return json.createObjectNode().put("expectedVersion", 5); }

    private MvcResult perform(JsonNode patch) throws Exception {
        return perform(patch, "123", false, List.of(UPDATE, READ, ASSETS));
    }

    private MvcResult perform(JsonNode patch, String actor, boolean administrator, List<String> operations) throws Exception {
        return correctionMvc.perform(signed(json.writeValueAsBytes(patch), actor, administrator, operations)).andReturn();
    }

    private MockHttpServletRequestBuilder signed(byte[] body, String actor, boolean administrator, List<String> operations) {
        return signed("PUT", PATH, null, body, actor, administrator, operations);
    }

    private MockHttpServletRequestBuilder signed(String method, String path, String query, byte[] body,
                                                 String actor, boolean administrator, List<String> operations) {
        long now = Instant.now().getEpochSecond();
        String hash = AuthzCanonicalHash.bodyHash(body);
        byte[] nonceBytes = new byte[32];
        new SecureRandom().nextBytes(nonceBytes);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes);
        Map<String, Long> identities = Map.of("BROKER", 41L, "STORE", 8L);
        var binding = new RequestBinding("gateway", "listing-master-service", method, path, path, AuthzWireCodec.parseQuery(query),
                UUID.randomUUID().toString(), null, null, hash, hash, nonce, now, now + 60);
        var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actor, 1, 1, administrator, operations, null,
                identities, AuthzContract.ALGORITHM, KEY_ID, null), authority.getPrivate());
        String permissionHash = AuthzCanonicalHash.snapshotHash(snapshot);
        var context = AuthzSignature.sign(new AuthorizationContext(actor, 1, 0, permissionHash, operations,
                "listing-master-service", binding.requestId(), null, null, hash, AuthzCanonicalHash.resolveRequestHash(TOKEN, binding),
                nonce, now, now + 60, now + 300, identities, AuthzContract.ALGORITHM, KEY_ID, null), authority.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(actor, 1, 0, AuthorizationStatus.ACTIVE,
                permissionHash, now, now + 30, nonce, AuthzContract.ALGORITHM, KEY_ID, null), authority.getPrivate());
        return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request(HttpMethod.valueOf(method),
                        URI.create(path + (query == null ? "" : "?" + query)))
                .contentType(MediaType.APPLICATION_JSON).content(body).header("Authorization", "Bearer " + TOKEN)
                .header(AuthzTransportHeaders.RESPONSE_HEADER, AuthzWireCodec.encodeResponse(new AuthzResponse(snapshot, context, freshness)))
                .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER, AuthzWireCodec.encodeBinding(binding));
    }

    private JsonNode accepted(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(200, result.getResponse().getStatus(), body);
        JsonNode envelope = json.readTree(body);
        assertTrue(envelope.path("success").asBoolean(), body);
        assertEquals("0", envelope.path("code").asText(), body);
        assertFalse(AuthzRequestScope.present());
        return envelope.path("data");
    }

    private void rejected(MvcResult result, int status, String code) throws Exception {
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertEquals(status, result.getResponse().getStatus(), body);
        JsonNode envelope = json.readTree(body);
        assertFalse(envelope.path("success").asBoolean(), body);
        assertEquals(code, envelope.path("code").asText(), body);
        assertFalse(AuthzRequestScope.present());
    }

    private long count(String table) { return value("SELECT COUNT(*) FROM " + table); }
    private long activeAssets() { return value("SELECT COUNT(*) FROM listing_asset WHERE deleted=0"); }
    private static void assertMoney(String expected, BigDecimal actual) { assertEquals(0, new BigDecimal(expected).compareTo(actual)); }
    private static Set<String> fields(JsonNode value) {
        var fields = new java.util.HashSet<String>();
        value.fieldNames().forEachRemaining(fields::add);
        return fields;
    }

    private void seedCertificate() {
        encryption.setEncryptionKey(Base64.getEncoder().encodeToString(new byte[32]));
        tx.executeWithoutResult(ignored -> privateInfo.saveCertificate(11L, OLD_CERTIFICATE));
    }

    private JsonNode assertOneCorrection() throws Exception {
        assertEquals("ON_SALE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
        assertEquals(6, value("SELECT version FROM listing_info WHERE id=11"));
        assertEquals(1, count("listing_correction_record"));
        assertEquals(1, count("listing_rag_outbox"));
        var record = jdbc.queryForMap("SELECT * FROM listing_correction_record");
        assertDoesNotThrow(() -> UUID.fromString(record.get("ID").toString()));
        assertEquals(11, ((Number) record.get("LISTING_ID")).longValue());
        assertEquals(123, ((Number) record.get("OPERATOR_USER_ID")).longValue());
        assertEquals(5, ((Number) record.get("PREVIOUS_VERSION")).longValue());
        assertEquals(6, ((Number) record.get("RESULTING_VERSION")).longValue());
        assertNotNull(record.get("OCCURRED_AT"));
        assertEquals(record.get("INDEX_EVENT_ID"), jdbc.queryForObject("SELECT latest_event_id FROM listing_rag_revision WHERE listing_id=11", String.class));
        assertEquals(record.get("INDEX_EVENT_ID"), jdbc.queryForObject("SELECT event_id FROM listing_rag_outbox", String.class));
        return json.readTree(jdbc.queryForObject("SELECT changed_fields FROM listing_correction_record", String.class));
    }

    private void assertUnchanged() {
        assertEquals("original address", jdbc.queryForObject("SELECT address FROM listing_info WHERE id=11", String.class));
        assertEquals("original description", jdbc.queryForObject("SELECT description FROM listing_info WHERE id=11", String.class));
        assertEquals("ON_SALE", jdbc.queryForObject("SELECT status FROM listing_info WHERE id=11", String.class));
        assertEquals(5, value("SELECT version FROM listing_info WHERE id=11"));
        assertMoney("3202500.00", jdbc.queryForObject("SELECT asking_price_yuan FROM listing_info WHERE id=11", BigDecimal.class));
        assertEquals(901, value("SELECT owner_customer_id FROM listing_info WHERE id=11"));
        assertEquals(3, activeAssets());
        assertEquals(3, count("listing_asset"));
        for (String table : List.of("listing_correction_record", "listing_price_record", "listing_rag_outbox",
                "listing_status_record", "listing_application", "listing_application_review")) assertEquals(0, count(table), table);
    }
}
