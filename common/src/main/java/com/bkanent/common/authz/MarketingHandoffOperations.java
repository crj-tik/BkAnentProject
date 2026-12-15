package com.bkanent.common.authz;

/** 营销站内交接的独立操作，不属于所有登录用户的基础权限。 */
public final class MarketingHandoffOperations {
    public static final String ASSIGN = "marketing.handoff.assignment.record";
    public static final String FINALIZE = "marketing.handoff.finalize";
    public static final String VERIFY_DUTY = "marketing.handoff.duty.verify";

    public static final String AUTHORIZE_PRIVATE_RECEIPT = "marketing.handoff.private-receipt.authorize";
    public static final String ACCEPT_PRIVATE_RECEIPT = "marketing.handoff.private-receipt.accept";

    public static final String AUTHORIZE_WORK_RECEIPT = "marketing.handoff.work-receipt.authorize";
    public static final String ACCEPT_WORK_RECEIPT = "marketing.handoff.work-receipt.accept";

    public static final String READ_RECOVERY_SCOPE = "marketing.handoff.recovery.read-scope";

    private MarketingHandoffOperations() { }
}
