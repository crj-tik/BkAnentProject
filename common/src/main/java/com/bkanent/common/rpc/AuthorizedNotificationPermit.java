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

    public static final String TRADE_CASE_VOID_OPERATION = "notification.message.send.marketing-trade-case-void";
    public static final String TRADE_CASE_VOID_SCENE = "MARKETING_TRADE_CASE_VOID";
    public static final String TRADE_CASE_VOID_TITLE = "已展示成交案例的原交易已作废";
    public static final String TRADE_CASE_VOID_CONTENT = "原交易已确认作废。原站内展示和历史记录仍保留，不得新增成功案例。";
    public static final String TRADE_CASE_VOID_PREFIX = "marketing-trade-case-void:";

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
    public static final String DERIVATIVE_WITHDRAWAL_OPERATION = "marketing.derivative-withdrawal.remind";
    public static final String DERIVATIVE_WITHDRAWAL_SCENE = "MARKETING_DERIVATIVE_WITHDRAWAL";
    public static final String DERIVATIVE_WITHDRAWAL_IDEMPOTENCY_PREFIX = "marketing-derivative-withdrawal:";
    public static final String DERIVATIVE_WITHDRAWAL_TITLE = "衍生成品的上游授权变更";
    public static final String DERIVATIVE_WITHDRAWAL_RECIPIENT_PERMISSION = "marketing.draft.write.own";

    public static String derivativeWithdrawalContent(String publication) {
        return "已发布衍生成品 " + publication + " 的上游创作授权已撤回，请查看本人撤权影响清单。此提醒不表示营销渠道已下架。";
    }
    public static final String LISTING_APPOINTMENT_CANCEL_OPERATION = "notification.message.send.listing-appointment-cancel";
    public static final String LISTING_APPOINTMENT_CANCEL_SCENE = "LISTING_APPOINTMENT_CANCELLED_BY_SIGNING";
    public static final String LISTING_APPOINTMENT_CANCEL_PREFIX = "listing-appointment-cancel:";
    public static final String LISTING_APPOINTMENT_CANCEL_TITLE = "带看预约因签约审核通过已取消";
    public static final String LISTING_APPOINTMENT_CANCEL_CONTENT = "您经办的一条带看预约已自动取消。请在站内预约取消记录查看详情。";

    public static final String SIGNING_WAITLIST_OPERATION = "notification.message.send.listing-signing-waitlist";
    public static final String SIGNING_WAITLIST_PROMOTED_SCENE = "LISTING_SIGNING_WAITLIST_PROMOTED";
    public static final String SIGNING_WAITLIST_COMPLETED_SCENE = "LISTING_SIGNING_WAITLIST_COMPLETED";
    public static final String SIGNING_WAITLIST_PROMOTED_TITLE = "签约候补已递补";
    public static final String SIGNING_WAITLIST_COMPLETED_TITLE = "房源交易已完成，签约候补已封存";
    public static final String SIGNING_WAITLIST_PROMOTED_CONTENT = "您经办的签约候补已递补成功，请在站内原截止前发起确认。递补不表示已签署合同。";
    public static final String SIGNING_WAITLIST_COMPLETED_CONTENT = "该房源交易已完成，您经办的签约候补已封存。";

    // Canonical UUID and recipient spellings keep one key per notice and recipient.
    private static final String NOTICE_RECIPIENT_SUFFIX = "[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}:([1-9][0-9]{0,18})";
    private static final Pattern TRADE_CASE_VOID_KEY = Pattern.compile(TRADE_CASE_VOID_PREFIX+"[1-9][0-9]{0,18}:"+NOTICE_RECIPIENT_SUFFIX);
    private static final Pattern IMAGE_UPDATE_KEY = Pattern.compile(MARKETING_IMAGE_UPDATE_IDEMPOTENCY_PREFIX
            + NOTICE_RECIPIENT_SUFFIX);
    private static final Pattern LIBRARY_SHARE_WITHDRAWAL_KEY = Pattern.compile(
            MARKETING_LIBRARY_SHARE_WITHDRAWAL_IDEMPOTENCY_PREFIX + NOTICE_RECIPIENT_SUFFIX);

    private static final Pattern DERIVATIVE_WITHDRAWAL_KEY = Pattern.compile(
            DERIVATIVE_WITHDRAWAL_IDEMPOTENCY_PREFIX + NOTICE_RECIPIENT_SUFFIX);

    private static final Pattern LISTING_APPOINTMENT_CANCEL_KEY = Pattern.compile(
            LISTING_APPOINTMENT_CANCEL_PREFIX + "(?:FORMAL|TEMPORARY):" + NOTICE_RECIPIENT_SUFFIX);

    private static final Pattern SIGNING_WAITLIST_PROMOTED_KEY=Pattern.compile("waitlist:promoted:"+NOTICE_RECIPIENT_SUFFIX);
    private static final Pattern SIGNING_WAITLIST_COMPLETED_KEY=Pattern.compile("waitlist:completed:"+NOTICE_RECIPIENT_SUFFIX);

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
                                idempotencyKey, recipientUserId)
                        || derivativeWithdrawalScope(callerService, operationCode, sceneCode, idempotencyKey,
                                recipientUserId, title, content)
                        || tradeCaseVoidScope(callerService,operationCode,sceneCode,idempotencyKey,recipientUserId,title,content)
                        || signingWaitlistScope(callerService,operationCode,sceneCode,idempotencyKey,recipientUserId,title,content)
                        || listingAppointmentCancellationScope(callerService, operationCode, sceneCode, idempotencyKey,
                                recipientUserId, title, content))
                || issuedAtEpochSecond <= 0 || expiresAtEpochSecond <= issuedAtEpochSecond
                || payloadHash == null || !payloadHash.matches("[a-f0-9]{64}")
                || signature != null && !signature.matches("[A-Za-z0-9_-]{86}")) {
            throw new IllegalArgumentException("Invalid authorized notification permit");
        }
    }

    public boolean matchesSigningWaitlistScope(){
        return signingWaitlistScope(callerService,operationCode,sceneCode,idempotencyKey,recipientUserId,title,content);
    }
    private static boolean signingWaitlistScope(String caller,String operation,String scene,String key,long user,String title,String content){
        if(!"listing-master-service".equals(caller)||!SIGNING_WAITLIST_OPERATION.equals(operation)||key==null)return false;
        boolean promote=SIGNING_WAITLIST_PROMOTED_SCENE.equals(scene);
        if(!promote&&!SIGNING_WAITLIST_COMPLETED_SCENE.equals(scene))return false;
        var matcher=(promote?SIGNING_WAITLIST_PROMOTED_KEY:SIGNING_WAITLIST_COMPLETED_KEY).matcher(key);
        return matcher.matches()&&Long.toString(user).equals(matcher.group(1))
                &&(promote?SIGNING_WAITLIST_PROMOTED_TITLE:SIGNING_WAITLIST_COMPLETED_TITLE).equals(title)
                &&(promote?SIGNING_WAITLIST_PROMOTED_CONTENT:SIGNING_WAITLIST_COMPLETED_CONTENT).equals(content);
    }
    public boolean hasAllowedScope() {
        return ("customer-service".equals(callerService) && customerScope(operationCode, sceneCode, idempotencyKey))
                || matchesMarketingRightsLossScope()
                || matchesMarketingImageUpdateScope()
                || matchesMarketingLibraryShareWithdrawalScope()
                || matchesDerivativeWithdrawalScope()
                || matchesListingAppointmentCancellationScope()
                || matchesSigningWaitlistScope()
                || matchesTradeCaseVoidScope();
    }

    public boolean matchesTradeCaseVoidScope(){
        return tradeCaseVoidScope(callerService,operationCode,sceneCode,idempotencyKey,recipientUserId,title,content);
    }

    private static boolean tradeCaseVoidScope(String caller,String operation,String scene,String key,long recipient,
                                             String title,String content){
        return "marketing-content-service".equals(caller)&&TRADE_CASE_VOID_OPERATION.equals(operation)
                &&TRADE_CASE_VOID_SCENE.equals(scene)&&TRADE_CASE_VOID_TITLE.equals(title)&&TRADE_CASE_VOID_CONTENT.equals(content)
                &&matchesNoticeRecipient(TRADE_CASE_VOID_KEY,key,recipient)&&tradeCaseVoidDepartment(key)>0;
    }

    public long tradeCaseVoidDepartment(){
        return matchesTradeCaseVoidScope()?tradeCaseVoidDepartment(idempotencyKey):0;
    }

    private static long tradeCaseVoidDepartment(String key){
        int start=TRADE_CASE_VOID_PREFIX.length();
        int end=key.indexOf(':',start);
        if(end<=start)return 0;
        try{return Long.parseLong(key.substring(start,end));}
        catch(NumberFormatException invalid){return 0;}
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

    public boolean matchesDerivativeWithdrawalScope() {
        return derivativeWithdrawalScope(callerService, operationCode, sceneCode, idempotencyKey, recipientUserId, title, content);
    }

    public boolean matchesListingAppointmentCancellationScope() {
        return listingAppointmentCancellationScope(callerService, operationCode, sceneCode, idempotencyKey,
                recipientUserId, title, content);
    }

    private static boolean listingAppointmentCancellationScope(String caller, String operation, String scene,
                                                                String key, long recipient, String title, String content) {
        // 原预约来源及收件人固定在独立键，文案不包含任何客户或签约资料。
        return "listing-master-service".equals(caller) && LISTING_APPOINTMENT_CANCEL_OPERATION.equals(operation)
                && LISTING_APPOINTMENT_CANCEL_SCENE.equals(scene) && LISTING_APPOINTMENT_CANCEL_TITLE.equals(title)
                && LISTING_APPOINTMENT_CANCEL_CONTENT.equals(content)
                && matchesNoticeRecipient(LISTING_APPOINTMENT_CANCEL_KEY, key, recipient);
    }

    private static boolean derivativeWithdrawalScope(String caller, String operation, String scene, String key,
                                                       long recipient, String title, String content) {
        if (!"marketing-content-service".equals(caller) || !DERIVATIVE_WITHDRAWAL_OPERATION.equals(operation)
                || !DERIVATIVE_WITHDRAWAL_SCENE.equals(scene) || !DERIVATIVE_WITHDRAWAL_TITLE.equals(title)
                || !matchesNoticeRecipient(DERIVATIVE_WITHDRAWAL_KEY, key, recipient)) return false;
        int start = DERIVATIVE_WITHDRAWAL_IDEMPOTENCY_PREFIX.length();
        return derivativeWithdrawalContent(key.substring(start, start + 36)).equals(content);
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
