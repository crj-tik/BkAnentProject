package com.bkanent.notification.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.model.MybatisPlusFillAutoConfiguration;
import com.bkanent.common.rpc.AuthPermissionRpcService;
import com.bkanent.common.rpc.AuthorizedNotificationPermit;
import com.bkanent.common.rpc.AuthorizedNotificationPermitSignature;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.notification.config.NotificationAuthorizationProperties;
import com.bkanent.notification.config.NotificationIntegrationProperties;
import com.bkanent.notification.converter.NotificationConverter;
import com.bkanent.notification.entity.NotificationRecordEntity;
import com.bkanent.notification.mapper.NotificationRecordMapper;
import com.bkanent.notification.rpc.NotificationRpcServiceImpl;
import com.bkanent.notification.security.AuthorizedNotificationPermitVerifier;
import com.bkanent.notification.service.NotificationManagementService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.bkanent.common.rpc.AuthorizedNotificationPermit.MARKETING_IMAGE_UPDATE_OPERATION;
import static com.bkanent.common.rpc.AuthorizedNotificationPermit.MARKETING_IMAGE_UPDATE_SCENE;
import static com.bkanent.common.rpc.AuthorizedNotificationPermit.MARKETING_LIBRARY_SHARE_WITHDRAWAL_OPERATION;
import static com.bkanent.common.rpc.AuthorizedNotificationPermit.MARKETING_LIBRARY_SHARE_WITHDRAWAL_SCENE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NotificationImageUpdateInboxTest {
    private static final String CALLER = "marketing-content-service";
    private static final long RECIPIENT = 73L;
    private static final String PUBLICATION = "3a4c7871-927c-4b50-a91e-123456789abc";
    private static final String CONTENT = "请查看图片使用记录";

    @ParameterizedTest
    @EnumSource(Reminder.class)
    void concurrentRetriesAndFreshPermitAfterLostReplyCreateOneInboxRow(Reminder reminder) throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;INIT=SET SESSION CHARACTERISTICS AS TRANSACTION ISOLATION LEVEL REPEATABLE READ",
                "sa", "");
        try (var databaseLifetime = source.getConnection()) {
            var jdbc = new JdbcTemplate(source);
            createInbox(jdbc);
            var records = new ConcurrentStartRecords(inboxMapper(source));
            var proxy = new ProxyFactory(new NotificationManagementServiceImpl(
                    records, new NotificationConverter(), new NotificationIntegrationProperties()));
            TransactionManager transactions = new DataSourceTransactionManager(source);
            proxy.addAdvice(new TransactionInterceptor(transactions, new AnnotationTransactionAttributeSource()));

            var marketing = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            var caller = new NotificationAuthorizationProperties.TrustedSystemCaller();
            caller.setCallerService(reminder.caller());
            caller.setPublicKey(ServiceIdentityCrypto.encodePublicKey(marketing.getPublic()));
            var properties = new NotificationAuthorizationProperties();
            properties.setTrustedSystemCallers(Map.of(reminder.caller() + "-current", caller));
            properties.setMarketingImageUpdateEnabled(reminder == Reminder.IMAGE_UPDATE);
            properties.setMarketingLibraryShareWithdrawalEnabled(reminder == Reminder.LIBRARY_SHARE_WITHDRAWAL);
            var rpc = new NotificationRpcServiceImpl(new AuthorizedNotificationPermitVerifier(properties),
                    (NotificationManagementService) proxy.getProxy());
            var auth = mock(AuthPermissionRpcService.class);
            when(auth.hasPermission(RECIPIENT, "notification.message.read.own")).thenReturn(true);
            ReflectionTestUtils.setField(rpc, "authPermissionRpcService", auth);
            String text = reminder == Reminder.DERIVATIVE
                    ? AuthorizedNotificationPermit.derivativeWithdrawalContent(PUBLICATION)
                    : reminder == Reminder.APPOINTMENT ? AuthorizedNotificationPermit.LISTING_APPOINTMENT_CANCEL_CONTENT : CONTENT;
            var original = permit(reminder, marketing.getPrivate(), Instant.now().minusSeconds(5), text);
            if (reminder == Reminder.DERIVATIVE) {
                // Default closed, then require the user's current active Marketing permission as well as the inbox.
                assertThatThrownBy(() -> rpc.sendAuthorizedDerivativeWithdrawal(original))
                        .isInstanceOfSatisfying(AuthzException.class,
                                error -> assertThat(error.code()).isEqualTo(AuthzErrorCode.AUTHENTICATION_FAILED));
                properties.setDerivativeWithdrawalEnabled(true);
                assertThatThrownBy(() -> rpc.sendAuthorizedDerivativeWithdrawal(original))
                        .isInstanceOfSatisfying(AuthzException.class,
                                error -> assertThat(error.code()).isEqualTo(AuthzErrorCode.PERMISSION_DENIED));
                when(auth.hasPermission(RECIPIENT, AuthorizedNotificationPermit.DERIVATIVE_WITHDRAWAL_RECIPIENT_PERMISSION)).thenReturn(true);
                assertThatThrownBy(() -> rpc.sendAuthorizedReminder(original))
                        .isInstanceOfSatisfying(AuthzException.class,
                                error -> assertThat(error.code()).isEqualTo(AuthzErrorCode.AUTHENTICATION_FAILED));
                assertThat(jdbc.queryForList("SELECT * FROM notification_record")).isEmpty();
            }
            if (reminder == Reminder.APPOINTMENT) {
                assertThatThrownBy(() -> rpc.sendAuthorizedListingAppointmentCancellation(original))
                        .isInstanceOfSatisfying(AuthzException.class,
                                error -> assertThat(error.code()).isEqualTo(AuthzErrorCode.AUTHENTICATION_FAILED));
                properties.setListingAppointmentCancellationEnabled(true);
                assertThatThrownBy(() -> rpc.sendAuthorizedReminder(original))
                        .isInstanceOfSatisfying(AuthzException.class,
                                error -> assertThat(error.code()).isEqualTo(AuthzErrorCode.AUTHENTICATION_FAILED));
                var forged = permit(reminder, KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPrivate(),
                        Instant.now(), text);
                var expired = permit(reminder, marketing.getPrivate(), Instant.now().minusSeconds(61), text);
                for (var wrong : java.util.List.of(forged, expired)) {
                    assertThatThrownBy(() -> rpc.sendAuthorizedListingAppointmentCancellation(wrong))
                            .isInstanceOfSatisfying(AuthzException.class,
                                    error -> assertThat(error.code()).isEqualTo(AuthzErrorCode.AUTHENTICATION_FAILED));
                }
                assertThatThrownBy(() -> new AuthorizedNotificationPermit(reminder.caller(), reminder.caller()+"-current",
                        reminder.operation, RECIPIENT + 1, reminder.scene, reminder.title, text, reminder.key,
                        original.issuedAtEpochSecond(), original.expiresAtEpochSecond(), original.payloadHash(), null))
                        .isInstanceOf(IllegalArgumentException.class);
                assertThatThrownBy(() -> new AuthorizedNotificationPermit(reminder.caller(), reminder.caller()+"-current",
                        reminder.operation, RECIPIENT, "MARKETING_IMAGE_UPDATE", reminder.title, text, reminder.key,
                        original.issuedAtEpochSecond(), original.expiresAtEpochSecond(), original.payloadHash(), null))
                        .isInstanceOf(IllegalArgumentException.class);
                when(auth.hasPermission(RECIPIENT, "notification.message.read.own")).thenReturn(false);
                assertThatThrownBy(() -> rpc.sendAuthorizedListingAppointmentCancellation(original))
                        .isInstanceOfSatisfying(AuthzException.class,
                                error -> assertThat(error.code()).isEqualTo(AuthzErrorCode.PERMISSION_DENIED));
                assertThat(jdbc.queryForList("SELECT * FROM notification_record")).isEmpty();
                when(auth.hasPermission(RECIPIENT, "notification.message.read.own")).thenReturn(true);
            }

            var callers = Executors.newFixedThreadPool(2);
            try {
                var firstReply = callers.submit(() -> deliver(rpc, reminder, original));
                var concurrentReplay = callers.submit(() -> deliver(rpc, reminder, original));
                assertThat(firstReply.get(15, TimeUnit.SECONDS)).isEqualTo(concurrentReplay.get(15, TimeUnit.SECONDS));
            } finally {
                callers.shutdownNow();
            }

            var committedRow = jdbc.queryForMap("SELECT * FROM notification_record");
            // Notification committed, but Marketing did not observe the response and signs a new permit.
            var fresh = permit(reminder, marketing.getPrivate(), Instant.now(), text);
            assertThat(fresh.signature()).isNotEqualTo(original.signature());
            Long receipt = deliver(rpc, reminder, fresh);
            if (reminder == Reminder.DERIVATIVE || reminder == Reminder.APPOINTMENT) {
                assertThat(receipt).isEqualTo(jdbc.queryForObject("SELECT id FROM notification_record", Long.class));
                assertThatThrownBy(() -> permit(reminder, marketing.getPrivate(), Instant.now(), "另一条通知正文"))
                        .isInstanceOf(IllegalArgumentException.class);
            } else {
                var changed = permit(reminder, marketing.getPrivate(), Instant.now(), "另一条通知正文");
                assertThatThrownBy(() -> rpc.sendAuthorizedReminder(changed))
                        .isInstanceOfSatisfying(AuthzException.class,
                                error -> assertThat(error.code()).isEqualTo(AuthzErrorCode.CONTEXT_CONFLICT));
            }

            if (reminder == Reminder.APPOINTMENT) {
                when(auth.hasPermission(RECIPIENT, "notification.message.read.own")).thenReturn(false);
                assertThatThrownBy(() -> rpc.sendAuthorizedListingAppointmentCancellation(fresh))
                        .isInstanceOfSatisfying(AuthzException.class,
                                error -> assertThat(error.code()).isEqualTo(AuthzErrorCode.PERMISSION_DENIED));
            }
            // No extra or replaced physical row, including soft-deleted rows, and the row is in the recipient's inbox.
            assertThat(jdbc.queryForList("SELECT * FROM notification_record")).containsExactly(committedRow);
            assertThat(records.listUserMessages(RECIPIENT, "STATION", "UNREAD")).singleElement().satisfies(row -> {
                assertThat(row.getIdempotencyKey()).isEqualTo(reminder.key);
                assertThat(row.getRecipientUserId()).isEqualTo(RECIPIENT);
                assertThat(row.getChannel()).isEqualTo("STATION");
                assertThat(row.getSceneCode()).isEqualTo(reminder.scene);
                assertThat(row.getTitle()).isEqualTo(reminder.title);
                assertThat(row.getContent()).isEqualTo(text);
                assertThat(row.getSendStatus()).isEqualTo("SENT");
                assertThat(row.getReadStatus()).isEqualTo("UNREAD");
                assertThat(row.getReceiverAddress()).isNull();
                assertThat(row.getExternalWebhook()).isNull();
            });
        }
    }

    private static Long deliver(NotificationRpcServiceImpl rpc, Reminder reminder, AuthorizedNotificationPermit permit) {
        if (reminder == Reminder.DERIVATIVE) return rpc.sendAuthorizedDerivativeWithdrawal(permit);
        if (reminder == Reminder.APPOINTMENT) return rpc.sendAuthorizedListingAppointmentCancellation(permit);
        rpc.sendAuthorizedReminder(permit);
        return null;
    }

    private static AuthorizedNotificationPermit permit(Reminder reminder, PrivateKey key, Instant instant, String content) {
        long issued = instant.getEpochSecond();
        var unsigned = new AuthorizedNotificationPermit(reminder.caller(), reminder.caller() + "-current", reminder.operation, RECIPIENT,
                reminder.scene, reminder.title, content, reminder.key, issued, issued + 60,
                AuthorizedNotificationPermitSignature.payloadHash(reminder.scene, reminder.title, content), null);
        return AuthorizedNotificationPermitSignature.sign(unsigned, key);
    }

    private enum Reminder {
        IMAGE_UPDATE(MARKETING_IMAGE_UPDATE_OPERATION, MARKETING_IMAGE_UPDATE_SCENE, "图片已有新版",
                "marketing-image-update:3a4c7871-927c-4b50-a91e-123456789abc:73"),
        LIBRARY_SHARE_WITHDRAWAL(MARKETING_LIBRARY_SHARE_WITHDRAWAL_OPERATION, MARKETING_LIBRARY_SHARE_WITHDRAWAL_SCENE,
                "图片库共享已撤回", "marketing-library-share-withdrawal:3a4c7871-927c-4b50-a91e-123456789abc:73"),
        DERIVATIVE(AuthorizedNotificationPermit.DERIVATIVE_WITHDRAWAL_OPERATION, AuthorizedNotificationPermit.DERIVATIVE_WITHDRAWAL_SCENE,
                AuthorizedNotificationPermit.DERIVATIVE_WITHDRAWAL_TITLE,
                AuthorizedNotificationPermit.DERIVATIVE_WITHDRAWAL_IDEMPOTENCY_PREFIX + PUBLICATION + ":73"),
        APPOINTMENT(AuthorizedNotificationPermit.LISTING_APPOINTMENT_CANCEL_OPERATION,
                AuthorizedNotificationPermit.LISTING_APPOINTMENT_CANCEL_SCENE,
                AuthorizedNotificationPermit.LISTING_APPOINTMENT_CANCEL_TITLE,
                AuthorizedNotificationPermit.LISTING_APPOINTMENT_CANCEL_PREFIX + "FORMAL:" + PUBLICATION + ":73");

        String caller() { return this == APPOINTMENT ? "listing-master-service" : CALLER; }

        private final String operation;
        private final String scene;
        private final String title;
        private final String key;

        Reminder(String operation, String scene, String title, String key) {
            this.operation = operation;
            this.scene = scene;
            this.title = title;
            this.key = key;
        }
    }

    private static NotificationRecordMapper inboxMapper(DriverManagerDataSource source) throws Exception {
        var configuration = new MybatisConfiguration();
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        var global = new GlobalConfig().setDbConfig(new GlobalConfig.DbConfig());
        global.setMetaObjectHandler(new MybatisPlusFillAutoConfiguration().baseEntityTimeFillHandler());
        factory.setGlobalConfig(global);
        var sessions = new SqlSessionTemplate(factory.getObject());
        configuration.addMapper(NotificationRecordMapper.class);
        return sessions.getMapper(NotificationRecordMapper.class);
    }

    private static void createInbox(JdbcTemplate jdbc) {
        jdbc.execute("""
                CREATE TABLE notification_record (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    recipient_user_id BIGINT NOT NULL,
                    channel VARCHAR(32) NOT NULL,
                    scene_code VARCHAR(64) NOT NULL,
                    title VARCHAR(128) NOT NULL,
                    content TEXT NOT NULL,
                    receiver_address VARCHAR(128),
                    external_webhook VARCHAR(255),
                    send_status VARCHAR(32) NOT NULL,
                    read_status VARCHAR(32) NOT NULL,
                    read_time DATETIME,
                    send_time DATETIME,
                    external_message_id VARCHAR(128),
                    error_message VARCHAR(255),
                    idempotency_key VARCHAR(128),
                    created_at DATETIME NOT NULL,
                    updated_at DATETIME NOT NULL,
                    deleted TINYINT NOT NULL DEFAULT 0,
                    CONSTRAINT uk_notification_record_idempotency_key UNIQUE (idempotency_key)
                )
                """);
    }

    private static final class ConcurrentStartRecords extends NotificationRecordDomainServiceImpl {
        private final CountDownLatch firstReads = new CountDownLatch(2);

        private ConcurrentStartRecords(NotificationRecordMapper mapper) {
            this.baseMapper = mapper;
        }

        @Override
        public NotificationRecordEntity getOne(Wrapper<NotificationRecordEntity> query, boolean throwEx) {
            var row = super.getOne(query, throwEx);
            if (row == null) {
                // Force both real transactions to miss before either insert so the unique constraint arbitrates the race.
                firstReads.countDown();
                try {
                    if (!firstReads.await(10, TimeUnit.SECONDS)) {
                        throw new AssertionError("Concurrent reminder did not reach the initial inbox lookup");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Interrupted during inbox lookup", e);
                }
            }
            return row;
        }
    }
}
