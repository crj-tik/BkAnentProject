package com.bkanent.notification.security;

import com.bkanent.common.rpc.AuthorizedNotificationPermit;
import com.bkanent.common.rpc.AuthorizedNotificationPermitSignature;
import com.bkanent.common.rpc.NotificationRpcService;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.notification.config.NotificationAuthorizationProperties;
import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.serialize.fastjson2.FastJson2Serialization;
import org.apache.dubbo.common.utils.SerializeSecurityConfigurator;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

class AuthorizedNotificationPermitVerifierTest {
    @Test
    void acceptsOnlyShortLivedCustomerEntrustPermitAndRejectsAlteredRecipient() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var properties = new NotificationAuthorizationProperties();
        var caller = new NotificationAuthorizationProperties.TrustedSystemCaller();
        caller.setCallerService("customer-service");
        caller.setPublicKey(ServiceIdentityCrypto.encodePublicKey(pair.getPublic()));
        properties.setTrustedSystemCallers(Map.of("customer-service-current", caller));
        var verifier = new AuthorizedNotificationPermitVerifier(properties);
        long issued = 1_800_000_000L;
        var unsigned = new AuthorizedNotificationPermit("customer-service", "customer-service-current",
                AuthorizedNotificationPermit.CUSTOMER_ENTRUST_REMINDER_OPERATION, 42L,
                AuthorizedNotificationPermit.CUSTOMER_ENTRUST_EXPIRING_SCENE, "房屋委托即将到期", "请及时跟进",
                "customer-entrust-expiring:7:2026-12-01", issued, issued + 30,
                AuthorizedNotificationPermitSignature.payloadHash(
                        AuthorizedNotificationPermit.CUSTOMER_ENTRUST_EXPIRING_SCENE, "房屋委托即将到期", "请及时跟进"), null);
        var valid = AuthorizedNotificationPermitSignature.sign(unsigned, pair.getPrivate());

        assertDoesNotThrow(() -> verifier.verify(valid, Instant.ofEpochSecond(issued + 1)));
        var altered = new AuthorizedNotificationPermit(valid.callerService(), valid.keyId(), valid.operationCode(),
                43L, valid.sceneCode(), valid.title(), valid.content(), valid.idempotencyKey(),
                valid.issuedAtEpochSecond(), valid.expiresAtEpochSecond(), valid.payloadHash(), valid.signature());
        assertThatThrownBy(() -> verifier.verify(altered, Instant.ofEpochSecond(issued + 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> verifier.verify(valid, Instant.ofEpochSecond(issued + 30)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void acceptsMarketingOnlyWhenEnabledWithTheRegisteredMarketingKey() throws Exception {
        var marketing = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var customer = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var properties = new NotificationAuthorizationProperties();
        var verifier = new AuthorizedNotificationPermitVerifier(properties);
        var valid = AuthorizedNotificationPermitSignature.sign(marketingPermit("marketing-content-service-current",
                "marketing-rights-loss:use-1:42", "review item", MARKETING_ISSUED + 30), marketing.getPrivate());
        var marketingKey = trustedCaller("marketing-content-service", ServiceIdentityCrypto.encodePublicKey(marketing.getPublic()));
        var customerKey = trustedCaller("customer-service", ServiceIdentityCrypto.encodePublicKey(customer.getPublic()));
        properties.setTrustedSystemCallers(Map.of("marketing-content-service-current", marketingKey,
                "customer-service-current", customerKey));

        assertRejected(verifier, valid);
        properties.setMarketingRightsLossEnabled(true);
        assertDoesNotThrow(() -> verifier.verify(valid, MARKETING_NOW));

        var wrongSigner = AuthorizedNotificationPermitSignature.sign(marketingPermit(valid.keyId(),
                valid.idempotencyKey(), valid.content(), valid.expiresAtEpochSecond()), customer.getPrivate());
        assertRejected(verifier, wrongSigner);
        var wrongKeyId = AuthorizedNotificationPermitSignature.sign(marketingPermit("customer-service-current",
                valid.idempotencyKey(), valid.content(), valid.expiresAtEpochSecond()), customer.getPrivate());
        assertRejected(verifier, wrongKeyId);
        properties.setTrustedSystemCallers(Map.of("customer-service-current", customerKey));
        assertRejected(verifier, valid);
        for (String badKey : new String[]{"", "not-a-key"}) {
            properties.setTrustedSystemCallers(Map.of(valid.keyId(), trustedCaller(valid.callerService(), badKey)));
            assertRejected(verifier, valid);
        }
    }

    @Test
    void tradeVoidRequiresSeparateOnSiteScopeAndExactRecipient() throws Exception {
        var keys=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var p=new NotificationAuthorizationProperties();
        p.setMarketingRightsLossEnabled(true);
        var key="marketing-content-service-current";
        p.setTrustedSystemCallers(Map.of(key,trustedCaller("marketing-content-service",ServiceIdentityCrypto.encodePublicKey(keys.getPublic()))));
        var v=new AuthorizedNotificationPermitVerifier(p);
        var title=AuthorizedNotificationPermit.TRADE_CASE_VOID_TITLE;
        var body=AuthorizedNotificationPermit.TRADE_CASE_VOID_CONTENT;
        var scene=AuthorizedNotificationPermit.TRADE_CASE_VOID_SCENE;
        String trace="marketing-trade-case-void:892:22222222-2222-2222-2222-222222222222:42";
        var cmd=new AuthorizedNotificationPermit("marketing-content-service",key,AuthorizedNotificationPermit.TRADE_CASE_VOID_OPERATION,
                42L,scene,title,body,trace,MARKETING_ISSUED,MARKETING_ISSUED+30,
                AuthorizedNotificationPermitSignature.payloadHash(scene,title,body),null);
        var signed=AuthorizedNotificationPermitSignature.sign(cmd,keys.getPrivate());
        assertRejected(v,signed);
        p.setTradeCaseVoidEnabled(true);
        assertDoesNotThrow(()->v.verify(signed,MARKETING_NOW));
        assertThat(signed.matchesMarketingRightsLossScope()).isFalse();
        assertThat(signed.matchesTradeCaseVoidScope()).isTrue();
        assertThat(signed.tradeCaseVoidDepartment()).isEqualTo(892);
        assertThatThrownBy(()->new AuthorizedNotificationPermit("marketing-content-service",key,cmd.operationCode(),
                43L,scene,title,body,trace,cmd.issuedAtEpochSecond(),cmd.expiresAtEpochSecond(),cmd.payloadHash(),cmd.signature()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsMarketingContentAndExpiryTamperingAndCrossCapabilityFields() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var properties = new NotificationAuthorizationProperties();
        properties.setMarketingRightsLossEnabled(true);
        properties.setTrustedSystemCallers(Map.of("marketing-content-service-current",
                trustedCaller("marketing-content-service", ServiceIdentityCrypto.encodePublicKey(pair.getPublic()))));
        var verifier = new AuthorizedNotificationPermitVerifier(properties);
        var valid = AuthorizedNotificationPermitSignature.sign(marketingPermit("marketing-content-service-current",
                "marketing-rights-loss:use-1:42", "review item", MARKETING_ISSUED + 30), pair.getPrivate());
        var altered = new AuthorizedNotificationPermit(valid.callerService(), valid.keyId(), valid.operationCode(),
                valid.recipientUserId(), valid.sceneCode(), valid.title(), "changed", valid.idempotencyKey(),
                valid.issuedAtEpochSecond(), valid.expiresAtEpochSecond(), valid.payloadHash(), valid.signature());
        assertRejected(verifier, altered);
        assertThatThrownBy(() -> verifier.verify(valid, Instant.ofEpochSecond(valid.expiresAtEpochSecond())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> verifier.verify(valid, Instant.ofEpochSecond(MARKETING_ISSUED - 6)))
                .isInstanceOf(IllegalArgumentException.class);
        var tooLong = AuthorizedNotificationPermitSignature.sign(marketingPermit(valid.keyId(), valid.idempotencyKey(),
                valid.content(), MARKETING_ISSUED + 61), pair.getPrivate());
        assertRejected(verifier, tooLong);

        assertBadScope("customer-service", valid.operationCode(), valid.sceneCode(), valid.idempotencyKey());
        assertBadScope("marketing-content-service", AuthorizedNotificationPermit.CUSTOMER_ENTRUST_REMINDER_OPERATION,
                valid.sceneCode(), valid.idempotencyKey());
        assertBadScope("marketing-content-service", valid.operationCode(),
                AuthorizedNotificationPermit.CUSTOMER_ENTRUST_EXPIRING_SCENE, valid.idempotencyKey());
        assertBadScope("marketing-content-service", valid.operationCode(), valid.sceneCode(), "customer-entrust-expiring:1");
        assertBadScope("marketing-content-service", valid.operationCode(), valid.sceneCode(), "marketing-rights-loss:");
        var customerScene = AuthorizedNotificationPermit.CUSTOMER_ENTRUST_EXPIRING_SCENE;
        var customerScopeSignedByMarketing = AuthorizedNotificationPermitSignature.sign(new AuthorizedNotificationPermit(
                valid.callerService(), valid.keyId(), AuthorizedNotificationPermit.CUSTOMER_ENTRUST_REMINDER_OPERATION,
                42L, customerScene, valid.title(), valid.content(), "customer-entrust-expiring:1", MARKETING_ISSUED,
                valid.expiresAtEpochSecond(), AuthorizedNotificationPermitSignature.payloadHash(customerScene,
                        valid.title(), valid.content()), null), pair.getPrivate());
        assertRejected(verifier, customerScopeSignedByMarketing);
    }

    @Test
    void marketingReminderScopesRequireSeparateOptIns() throws Exception {
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var properties = new NotificationAuthorizationProperties();
        var verifier = new AuthorizedNotificationPermitVerifier(properties);
        var update = AuthorizedNotificationPermitSignature.sign(imageUpdatePermit(), key.getPrivate());
        var loss = AuthorizedNotificationPermitSignature.sign(marketingPermit(update.keyId(),
                "marketing-rights-loss:use-1:42", "review item", MARKETING_ISSUED + 30), key.getPrivate());
        var withdrawn = AuthorizedNotificationPermitSignature.sign(libraryShareWithdrawalPermit(), key.getPrivate());
        properties.setTrustedSystemCallers(Map.of(update.keyId(),
                trustedCaller(update.callerService(), ServiceIdentityCrypto.encodePublicKey(key.getPublic()))));

        assertRejected(verifier, update);
        assertRejected(verifier, withdrawn);
        properties.setMarketingRightsLossEnabled(true);
        assertDoesNotThrow(() -> verifier.verify(loss, MARKETING_NOW));
        assertRejected(verifier, update);
        assertRejected(verifier, withdrawn);
        properties.setMarketingRightsLossEnabled(false);
        properties.setMarketingImageUpdateEnabled(true);
        assertDoesNotThrow(() -> verifier.verify(update, MARKETING_NOW));
        assertRejected(verifier, loss);
        assertRejected(verifier, withdrawn);
        properties.setMarketingImageUpdateEnabled(false);
        properties.setMarketingLibraryShareWithdrawalEnabled(true);
        assertDoesNotThrow(() -> verifier.verify(withdrawn, MARKETING_NOW));
        assertRejected(verifier, loss);
        assertRejected(verifier, update);
    }

    @Test
    void imageUpdateRequiresMarketingScopeAndCanonicalUuidAndRecipientKey() {
        var update = imageUpdatePermit();
        assertThat(update.hasAllowedScope()).isTrue();
        assertThat(update.matchesMarketingRightsLossScope()).isFalse();
        assertBadScope("customer-service", update.operationCode(), update.sceneCode(), update.idempotencyKey());
        assertBadScope(update.callerService(), AuthorizedNotificationPermit.MARKETING_RIGHTS_LOSS_OPERATION,
                update.sceneCode(), update.idempotencyKey());
        assertBadScope(update.callerService(), update.operationCode(), AuthorizedNotificationPermit.MARKETING_RIGHTS_LOSS_SCENE,
                update.idempotencyKey());
        for (String invalidKey : new String[]{
                "marketing-rights-loss:" + IMAGE_UPDATE_NOTICE_ID + ":42",
                "marketing-image-update:not-a-uuid:42",
                "marketing-image-update:1-2-3-4-5:42",
                "marketing-image-update:3A4C7871-927C-4B50-A91E-123456789ABC:42",
                "marketing-image-update:" + IMAGE_UPDATE_NOTICE_ID,
                "marketing-image-update:" + IMAGE_UPDATE_NOTICE_ID + ":43",
                "marketing-image-update:" + IMAGE_UPDATE_NOTICE_ID + ":042",
                "marketing-image-update:" + IMAGE_UPDATE_NOTICE_ID + ":42:extra"}) {
            assertBadScope(update.callerService(), update.operationCode(), update.sceneCode(), invalidKey);
        }
    }

    @Test
    void libraryShareWithdrawalRequiresItsOwnSceneOperationAndCanonicalRecipientKey() {
        var withdrawn = libraryShareWithdrawalPermit();
        assertThat(withdrawn.hasAllowedScope()).isTrue();
        assertThat(withdrawn.matchesMarketingLibraryShareWithdrawalScope()).isTrue();
        assertThat(withdrawn.matchesMarketingImageUpdateScope()).isFalse();
        assertThat(withdrawn.matchesMarketingRightsLossScope()).isFalse();
        assertBadScope("customer-service", withdrawn.operationCode(), withdrawn.sceneCode(), withdrawn.idempotencyKey());
        assertBadScope(withdrawn.callerService(), AuthorizedNotificationPermit.MARKETING_IMAGE_UPDATE_OPERATION,
                withdrawn.sceneCode(), withdrawn.idempotencyKey());
        assertBadScope(withdrawn.callerService(), withdrawn.operationCode(),
                AuthorizedNotificationPermit.MARKETING_RIGHTS_LOSS_SCENE, withdrawn.idempotencyKey());
        String prefix = AuthorizedNotificationPermit.MARKETING_LIBRARY_SHARE_WITHDRAWAL_IDEMPOTENCY_PREFIX;
        for (String badKey : new String[]{imageUpdatePermit().idempotencyKey(), prefix + "not-a-uuid:42",
                prefix + "3A4C7871-927C-4B50-A91E-123456789ABC:42", prefix + IMAGE_UPDATE_NOTICE_ID,
                prefix + IMAGE_UPDATE_NOTICE_ID + ":43", prefix + IMAGE_UPDATE_NOTICE_ID + ":042",
                prefix + IMAGE_UPDATE_NOTICE_ID + ":42:extra"}) {
            assertBadScope(withdrawn.callerService(), withdrawn.operationCode(), withdrawn.sceneCode(), badKey);
        }
    }

    @ParameterizedTest
    @MethodSource("canonicalMarketingPermits")
    void imageRemindersRejectWrongSignerTamperingAndExpiry(AuthorizedNotificationPermit unsigned) throws Exception {
        var marketing = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var customer = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var properties = new NotificationAuthorizationProperties();
        properties.setMarketingImageUpdateEnabled(true);
        properties.setMarketingLibraryShareWithdrawalEnabled(true);
        var verifier = new AuthorizedNotificationPermitVerifier(properties);
        properties.setTrustedSystemCallers(Map.of(unsigned.keyId(), trustedCaller(unsigned.callerService(),
                        ServiceIdentityCrypto.encodePublicKey(marketing.getPublic())),
                "customer-service-current", trustedCaller("customer-service",
                        ServiceIdentityCrypto.encodePublicKey(customer.getPublic()))));
        var valid = AuthorizedNotificationPermitSignature.sign(unsigned, marketing.getPrivate());
        assertRejected(verifier, AuthorizedNotificationPermitSignature.sign(unsigned, customer.getPrivate()));
        var foreignKey = AuthorizedNotificationPermitSignature.sign(new AuthorizedNotificationPermit(
                valid.callerService(), "customer-service-current", valid.operationCode(), valid.recipientUserId(),
                valid.sceneCode(), valid.title(), valid.content(), valid.idempotencyKey(), valid.issuedAtEpochSecond(),
                valid.expiresAtEpochSecond(), valid.payloadHash(), null), customer.getPrivate());
        assertRejected(verifier, foreignKey);
        var changedBody = new AuthorizedNotificationPermit(valid.callerService(), valid.keyId(), valid.operationCode(),
                valid.recipientUserId(), valid.sceneCode(), valid.title(), "changed", valid.idempotencyKey(),
                valid.issuedAtEpochSecond(), valid.expiresAtEpochSecond(), AuthorizedNotificationPermitSignature.payloadHash(
                        valid.sceneCode(), valid.title(), "changed"), valid.signature());
        assertRejected(verifier, changedBody);
        var changedRecipient = new AuthorizedNotificationPermit(valid.callerService(), valid.keyId(), valid.operationCode(),
                43L, valid.sceneCode(), valid.title(), valid.content(), valid.idempotencyKey().replace(":42", ":43"),
                valid.issuedAtEpochSecond(), valid.expiresAtEpochSecond(), valid.payloadHash(), valid.signature());
        assertRejected(verifier, changedRecipient);
        assertThatThrownBy(() -> verifier.verify(valid, Instant.ofEpochSecond(valid.expiresAtEpochSecond())))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void signedCapabilitiesRoundTripThroughTheExistingDubboCodec() throws Exception {
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var marketing = marketingPermit("marketing-content-service-current", "marketing-rights-loss:use-1:42",
                "review item", MARKETING_ISSUED + 30);
        String scene = AuthorizedNotificationPermit.CUSTOMER_ENTRUST_EXPIRING_SCENE;
        var customer = new AuthorizedNotificationPermit("customer-service", "customer-service-current",
                AuthorizedNotificationPermit.CUSTOMER_ENTRUST_REMINDER_OPERATION, 42L, scene, "title", "body",
                "customer-entrust-expiring:1", MARKETING_ISSUED, MARKETING_ISSUED + 30,
                AuthorizedNotificationPermitSignature.payloadHash(scene, "title", "body"), null);
        var url = URL.valueOf("dubbo://127.0.0.1:20883");
        // Use the declared-type registration that Dubbo's ProtocolSecurityWrapper runs during export/refer.
        ApplicationModel.defaultModel().getDefaultModule().getBeanFactory()
                .getBean(SerializeSecurityConfigurator.class).registerInterface(NotificationRpcService.class);
        var codec = new FastJson2Serialization();
        for (var unsigned : new AuthorizedNotificationPermit[]{customer, marketing, imageUpdatePermit(),
                libraryShareWithdrawalPermit()}) {
            var signed = AuthorizedNotificationPermitSignature.sign(unsigned, key.getPrivate());
            var bytes = new ByteArrayOutputStream();
            var output = codec.serialize(url, bytes);
            output.writeObject(signed);
            output.flushBuffer();
            var input = codec.deserialize(url, new ByteArrayInputStream(bytes.toByteArray()));
            var decoded = input.readObject(AuthorizedNotificationPermit.class);
            assertThat(decoded).isEqualTo(signed);
            AuthorizedNotificationPermitSignature.verify(decoded, key.getPublic());
        }
    }

    private static void assertBadScope(String caller, String operation, String scene, String idempotencyKey) {
        assertThatThrownBy(() -> new AuthorizedNotificationPermit(caller, "marketing-content-service-current", operation,
                42L, scene, "title", "body", idempotencyKey, MARKETING_ISSUED, MARKETING_ISSUED + 30,
                AuthorizedNotificationPermitSignature.payloadHash(scene, "title", "body"), null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static void assertRejected(AuthorizedNotificationPermitVerifier verifier, AuthorizedNotificationPermit permit) {
        assertThatThrownBy(() -> verifier.verify(permit, MARKETING_NOW)).isInstanceOf(IllegalArgumentException.class);
    }

    private static AuthorizedNotificationPermit marketingPermit(String keyId, String idempotencyKey, String content,
                                                                long expires) {
        String scene = AuthorizedNotificationPermit.MARKETING_RIGHTS_LOSS_SCENE;
        return new AuthorizedNotificationPermit("marketing-content-service", keyId,
                AuthorizedNotificationPermit.MARKETING_RIGHTS_LOSS_OPERATION, 42L, scene, "title", content,
                idempotencyKey, MARKETING_ISSUED, expires,
                AuthorizedNotificationPermitSignature.payloadHash(scene, "title", content), null);
    }

    private static AuthorizedNotificationPermit imageUpdatePermit() {
        String scene = "MARKETING_IMAGE_UPDATE";
        return new AuthorizedNotificationPermit("marketing-content-service", "marketing-content-service-current",
                "marketing.publication.image-update.remind", 42L, scene, "图片已有新版", "请查看新版",
                "marketing-image-update:" + IMAGE_UPDATE_NOTICE_ID + ":42", MARKETING_ISSUED, MARKETING_ISSUED + 30,
                AuthorizedNotificationPermitSignature.payloadHash(scene, "图片已有新版", "请查看新版"), null);
    }

    private static Stream<AuthorizedNotificationPermit> canonicalMarketingPermits() {
        return Stream.of(imageUpdatePermit(), libraryShareWithdrawalPermit());
    }

    private static AuthorizedNotificationPermit libraryShareWithdrawalPermit() {
        String scene = AuthorizedNotificationPermit.MARKETING_LIBRARY_SHARE_WITHDRAWAL_SCENE;
        String title = "图片库共享已撤回";
        String content = "请查看本次使用的图片";
        return new AuthorizedNotificationPermit("marketing-content-service", "marketing-content-service-current",
                AuthorizedNotificationPermit.MARKETING_LIBRARY_SHARE_WITHDRAWAL_OPERATION, 42L, scene, title, content,
                AuthorizedNotificationPermit.MARKETING_LIBRARY_SHARE_WITHDRAWAL_IDEMPOTENCY_PREFIX + IMAGE_UPDATE_NOTICE_ID + ":42",
                MARKETING_ISSUED, MARKETING_ISSUED + 30,
                AuthorizedNotificationPermitSignature.payloadHash(scene, title, content), null);
    }

    private static NotificationAuthorizationProperties.TrustedSystemCaller trustedCaller(String service, String publicKey) {
        var caller = new NotificationAuthorizationProperties.TrustedSystemCaller();
        caller.setCallerService(service);
        caller.setPublicKey(publicKey);
        return caller;
    }

    private static final String IMAGE_UPDATE_NOTICE_ID = "3a4c7871-927c-4b50-a91e-123456789abc";
    private static final long MARKETING_ISSUED = 1_800_000_000L;
    private static final Instant MARKETING_NOW = Instant.ofEpochSecond(MARKETING_ISSUED + 1);
}
