package com.bkanent.common.rpc;

import java.io.Serializable;
import java.util.regex.Pattern;

/** A narrowly scoped, caller-signed permit for a background in-app reminder. */
public record AuthorizedNotificationPermit(
        String callerService,
        String keyId,
        String operationCode,
        long recipientUserId,
        String sceneCode,
        String title,
        String content,
        String idempotencyKey,
        long issuedAtEpochSecond,
        long expiresAtEpochSecond,
        String payloadHash,
        String signature) implements Serializable {

    public static final String CUSTOMER_ENTRUST_REMINDER_OPERATION = "notification.message.send.entrust-reminder";
    public static final String CUSTOMER_ENTRUST_EXPIRING_SCENE = "CUSTOMER_ENTRUST_EXPIRING";
    public static final String MARKETING_RIGHTS_LOSS_OPERATION = "notification.message.send.marketing-rights-loss";
    public static final String MARKETING_RIGHTS_LOSS_SCENE = "MARKETING_RIGHTS_LOSS";
    public static final String MARKETING_RIGHTS_LOSS_IDEMPOTENCY_PREFIX = "marketing-rights-loss:";
    public static final String MARKETING_IMAGE_UPDATE_OPERATION = "marketing.publication.image-update.remind";
    public static final String MARKETING_IMAGE_UPDATE_SCENE = "MARKETING_IMAGE_UPDATE";
    public static final String MARKETING_IMAGE_UPDATE_IDEMPOTENCY_PREFIX = "marketing-image-update:";
    public static final String MARKETING_LIBRARY_SHARE_WITHDRAWAL_OPERATION =
            "marketing.publication.library-share-withdrawal.remind";
    public static final String MARKETING_LIBRARY_SHARE_WITHDRAWAL_SCENE = "MARKETING_LIBRARY_SHARE_WITHDRAWAL";
    public static final String MARKETING_LIBRARY_SHARE_WITHDRAWAL_IDEMPOTENCY_PREFIX =
            "marketing-library-share-withdrawal:";
    // Canonical UUID and recipient spellings keep one key per notice and recipient.
    private static final String NOTICE_RECIPIENT_SUFFIX = "[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}:([1-9][0-9]{0,18})";
    private static final Pattern IMAGE_UPDATE_KEY = Pattern.compile(MARKETING_IMAGE_UPDATE_IDEMPOTENCY_PREFIX
            + NOTICE_RECIPIENT_SUFFIX);
    private static final Pattern LIBRARY_SHARE_WITHDRAWAL_KEY = Pattern.compile(
            MARKETING_LIBRARY_SHARE_WITHDRAWAL_IDEMPOTENCY_PREFIX + NOTICE_RECIPIENT_SUFFIX);

    public AuthorizedNotificationPermit {
        if (callerService == null || !callerService.matches("[a-z][a-z0-9-]{0,63}")
                || keyId == null || !keyId.matches("[A-Za-z0-9._-]{1,96}")
                || recipientUserId <= 0
                || title == null || title.isBlank() || title.length() > 128
                || content == null || content.isBlank() || content.length() > 2048
                || idempotencyKey == null || !idempotencyKey.matches("[A-Za-z0-9._:-]{1,128}")
                || !(customerScope(operationCode, sceneCode, idempotencyKey)
                        || marketingScope(callerService, operationCode, sceneCode, idempotencyKey)
                        || marketingImageUpdateScope(callerService, operationCode, sceneCode, idempotencyKey, recipientUserId)
                        || marketingLibraryShareWithdrawalScope(callerService, operationCode, sceneCode,
                                idempotencyKey, recipientUserId))
                || issuedAtEpochSecond <= 0 || expiresAtEpochSecond <= issuedAtEpochSecond
                || payloadHash == null || !payloadHash.matches("[a-f0-9]{64}")
                || signature != null && !signature.matches("[A-Za-z0-9_-]{86}")) {
            throw new IllegalArgumentException("Invalid authorized notification permit");
        }
    }

    public boolean hasAllowedScope() {
        return ("customer-service".equals(callerService) && customerScope(operationCode, sceneCode, idempotencyKey))
                || matchesMarketingRightsLossScope()
                || matchesMarketingImageUpdateScope()
                || matchesMarketingLibraryShareWithdrawalScope();
    }

    public boolean matchesMarketingImageUpdateScope() {
        return marketingImageUpdateScope(callerService, operationCode, sceneCode, idempotencyKey, recipientUserId);
    }

    public boolean matchesMarketingLibraryShareWithdrawalScope() {
        return marketingLibraryShareWithdrawalScope(callerService, operationCode, sceneCode,
                idempotencyKey, recipientUserId);
    }

    public boolean matchesMarketingRightsLossScope() {
        return marketingScope(callerService, operationCode, sceneCode, idempotencyKey);
    }

    private static boolean customerScope(String operation, String scene, String key) {
        return CUSTOMER_ENTRUST_REMINDER_OPERATION.equals(operation)
                && CUSTOMER_ENTRUST_EXPIRING_SCENE.equals(scene)
                && key.startsWith("customer-entrust-expiring:");
    }

    private static boolean marketingImageUpdateScope(String caller, String operation, String scene, String key,
                                                     long recipientUserId) {
        return "marketing-content-service".equals(caller) && MARKETING_IMAGE_UPDATE_OPERATION.equals(operation)
                && MARKETING_IMAGE_UPDATE_SCENE.equals(scene)
                && matchesNoticeRecipient(IMAGE_UPDATE_KEY, key, recipientUserId);
    }

    private static boolean marketingLibraryShareWithdrawalScope(String caller, String operation, String scene,
                                                                 String key, long recipientUserId) {
        return "marketing-content-service".equals(caller) && MARKETING_LIBRARY_SHARE_WITHDRAWAL_OPERATION.equals(operation)
                && MARKETING_LIBRARY_SHARE_WITHDRAWAL_SCENE.equals(scene)
                && matchesNoticeRecipient(LIBRARY_SHARE_WITHDRAWAL_KEY, key, recipientUserId);
    }

    private static boolean matchesNoticeRecipient(Pattern keyFormat, String key, long recipientUserId) {
        var match = keyFormat.matcher(key);
        return match.matches() && Long.toString(recipientUserId).equals(match.group(1));
    }

    private static boolean marketingScope(String caller, String operation, String scene, String key) {
        return "marketing-content-service".equals(caller)
                && MARKETING_RIGHTS_LOSS_OPERATION.equals(operation)
                && MARKETING_RIGHTS_LOSS_SCENE.equals(scene)
                && key.startsWith(MARKETING_RIGHTS_LOSS_IDEMPOTENCY_PREFIX)
                && key.length() > MARKETING_RIGHTS_LOSS_IDEMPOTENCY_PREFIX.length();
    }
}
