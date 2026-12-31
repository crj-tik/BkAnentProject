package com.bkanent.common.authz;

import com.bkanent.common.listing.StudioListingApplication;

/**
 * Versioned native RPC contract only. Implementations must authenticate current user authority,
 * enforce caller-operation ACLs, consume nonces durably and correlate the signed response.
 * Tokens and proofs belong solely in the dedicated transport, never business/model metadata.
 */
public interface AuthAuthorizationRpcService {
    AuthzResponse resolveRequestAuthorization(String token, RequestBinding requestBinding, CallerProof callerProof)
            throws AuthzException;

    /** 配套 Gateway 显式 opt-in 的正式交接事实；沿用原 resolve 权限、绑定和一次性 nonce。 */
    default AuthzResponse resolveRequestAuthorizationWithHrPolicy(String token,RequestBinding requestBinding,CallerProof callerProof){
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    /** Binds an unbound, fully signed ingress once; never refreshes or replaces an existing execution. */
    AuthzResponse bindExecution(AuthzResponse ingress, ExecutionBinding binding, CallerProof proof)
            throws AuthzException;

    /** 仅已受理原运行的一次房源送审；不重绑入口，旧 Auth 默认关闭。 */
    default StudioListingApplication.SubmissionGrant bindStudioListingSubmission(StudioListingApplication.Command command,
            StudioListingApplication.Delegation parent, ExecutionBinding child, CallerProof proof) {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    default boolean admitStudioListingApproval(StudioListingApplication.Command command,StudioListingApplication.Delegation parent,ExecutionBinding child,RequestBinding request,String credentialDigest,StudioScopedAction.ApprovalAnchor approval,CallerProof proof){
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }
    default StudioListingApplication.SubmissionGrant bindStudioListingApprovedSubmission(StudioListingApplication.Command command,StudioListingApplication.Delegation parent,ExecutionBinding child,RequestBinding request,String credentialDigest,StudioScopedAction.ApprovalResume resume,CallerProof proof){
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    /** 仅已受理 V3 原工作精确受限业务命令；服务 ACL、现授权和原执行均须核实。 */
    default StudioScopedAction.Grant bindStudioScopedAction(StudioScopedAction.Command command, StudioScopedAction.Delegation parent, ExecutionBinding child, RequestBinding original, String credentialDigest, CallerProof proof) {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    /** 等待安全确认前，仅登记原命令与原批次，无可执行授权。 */
    default boolean admitStudioScopedApproval(StudioScopedAction.Command command,StudioScopedAction.Delegation parent,ExecutionBinding child,RequestBinding request,String credentialDigest,StudioScopedAction.ApprovalAnchor approval,CallerProof proof){
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }
    /** 已批准的原批次只能在实际原回调的当前授权下续接该确定目标。 */
    default StudioScopedAction.Grant bindStudioScopedApprovedAction(StudioScopedAction.Command command,StudioScopedAction.Delegation parent,ExecutionBinding child,RequestBinding request,String credentialDigest,StudioScopedAction.ApprovalResume resume,CallerProof proof){
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    /**
     * Refreshes a still-valid run with real access credentials, never a new audience, scope or deadline.
     * Caller signs REFRESH_AUTHORIZATION over refreshRequestHash(token, originalContext, binding).
     */
    AuthzResponse refreshAuthorization(String token, AuthorizationContext originalContext,
                                       RequestBinding requestBinding, CallerProof callerProof) throws AuthzException;

    /**
     * Origin signs for the target audience; the receiver independently signs its request to Auth.
     * Both cover delegationRequestHash(context, binding), with separately consumed proof nonces.
     */
    AuthzResponse validateDelegation(AuthorizationContext context, DelegationBinding binding,
                                     CallerProof originProof, CallerProof receiverProof) throws AuthzException;
    /** 仅供 Listing 核对本笔的两名经纪，不返回用户目录或客户数据。 */
    SigningBrokerPair.Receipt checkSigningBrokerPair(SigningBrokerPair.Request request, AuthzResponse actor,
                                                   CallerProof proof) throws AuthzException;

    /** 指定协作的双方现行组织与办理权限，不能替代 Customer 对照。 */
    SigningBrokerPair.Receipt checkSigningCorrectionPair(SigningRegistrationQualification.CorrectionRequest request,
                                                        AuthzResponse actor, CallerProof proof);

    SigningBrokerPair.Receipt checkSigningRegistrationPair(SigningRegistrationQualification.Request request,
                                                          AuthzResponse actor, CallerProof proof) throws AuthzException;
    /** 服务间只核已受理候补的现任经纪，绝不签发代办或档案查询权限。 */
    default SigningWaitlistQualification.SignedResult checkSigningWaitlistBroker(SigningWaitlistQualification.Target target,CallerProof proof){
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    /** 只核当前独立项目转交指定人员，不签发代办能力或原档访问权限。 */
    default CustomerBuyerProjectTransferTarget.Receipt checkCustomerBuyerProjectTransferTarget(CustomerBuyerProjectTransferTarget target,
            RequestBinding original,String credentialDigest,AuthzResponse ingress,CallerProof proof) {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    /** 校验本案 GET 的原经办或指定接手人，既不枚举目录，也不授业务操作。 */
    default MarketingHandoffParticipantRead.Receipt checkMarketingHandoffParticipantRead(MarketingHandoffParticipantRead target,
            RequestBinding original,String credentialDigest,AuthzResponse ingress,CallerProof proof) {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    /** 只核历史实看及当前所属门店审核，不授代办权限。 */
    default ViewingHistoryReviewProof.Receipt checkCustomerViewingHistory(ViewingHistoryReviewProof.Request request,CallerProof proof) {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }
    /** 挂牌原命令的北京日归属；旧 Auth 不支持时保持依赖不可用，不回退即时店。 */
    default ListingRegistrationDayStoreReceipt checkListingRegistrationDayStore(RequestBinding original,
            String credentialDigest, AuthzResponse ingress, CallerProof proof) throws AuthzException {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    /** 未提交的单经纪签约草稿只认独立的来源用途，旧 Auth 不回退挂牌票。 */
    default ListingSigningDraftDayStoreReceipt checkListingSigningDraftDayStore(ListingSigningDraftDayStoreReceipt.Target target,
            RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof) throws AuthzException {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    default ListingViewingAppointmentDayStoreReceipt checkListingViewingAppointmentDayStore(ListingViewingAppointmentDayStoreReceipt.Target target,
            RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof) throws AuthzException {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    default CustomerInquiryDayStoreReceipt checkCustomerInquiryDayStore(CustomerInquiryDayStoreReceipt.Target target,
            RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof) throws AuthzException {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    default ListingSingleSigningSubmissionDayStoreReceipt checkListingSingleSigningSubmissionDayStore(ListingSingleSigningSubmissionDayStoreReceipt.Target target,
            RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof) throws AuthzException {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    default ListingSingleSigningResubmissionDayStoreReceipt checkListingSingleSigningResubmissionDayStore(ListingSingleSigningResubmissionDayStoreReceipt.Target target,
            RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof) throws AuthzException {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    default ListingCollaborationResubmissionDayStoreReceipt checkListingCollaborationResubmissionDayStore(ListingCollaborationResubmissionDayStoreReceipt.Target target,
            RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof) throws AuthzException {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    default ListingCollaborationRegistrationDayStoreReceipt checkListingCollaborationRegistrationDayStore(ListingCollaborationRegistrationDayStoreReceipt.Target target,
            RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof) throws AuthzException {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    /** 独立真人复盘工作委托短票，不改变原 Gateway 负责人名单入口。 */
    /** 现有门店报表读权仅限本次明确复盘来源核验，默认关闭。 */
    default ReviewListingSourceScope.Receipt checkReviewListingSourceScope(ReviewListingSourceScope.Target target,RequestBinding original,
            String credentialDigest,AuthzResponse ingress,CallerProof proof){
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }
    default ReviewScopedDelegation.ScopeReceipt checkScopedReviewDelegation(ReviewScopedDelegation.Admission admission,
            CallerProof platformProof) throws AuthzException {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    /** 仅新销售月报的当前精确作用域；不签发其他业务域通用代办权限。 */
    default SalesReportScopeReceipt checkSalesReportScope(SalesReportScopeReceipt.Target target,RequestBinding original,
            String credentialDigest,AuthzResponse ingress,CallerProof proof) throws AuthzException {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    /** 复盘负责人名单只用于现行计划拟订和确认，不能替代其他域的业务授权。 */
    default ReviewAssigneeScopeReceipt checkReviewAssigneeScope(String operation, RequestBinding original,
            String credentialDigest, AuthzResponse ingress, CallerProof proof) throws AuthzException {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    /** 仅真实已确认佣金之退款申请、实退登记、分别审批与确认的独立用途。 */
    default ListingCommissionRefundScopeReceipt checkListingCommissionRefundScope(ListingCommissionRefundScopeReceipt.Target target,
            RequestBinding original,String credentialDigest,AuthzResponse ingress,CallerProof proof) throws AuthzException {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    /** 仅签约前佣金费率各独立用途及真实当前门店证明。 */
    default ListingCommissionRateStoreReceipt checkListingCommissionRateStore(ListingCommissionRateStoreReceipt.Target target,
            RequestBinding original,String credentialDigest,AuthzResponse ingress,CallerProof proof) throws AuthzException {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    default ListingCommissionReviewStoreReceipt checkListingCommissionReviewStore(ListingCommissionReviewStoreReceipt.Target target,
            RequestBinding original,String credentialDigest,AuthzResponse ingress,CallerProof proof) throws AuthzException {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    default ListingTransferFirstDayStoreReceipt checkListingTransferFirstDayStore(ListingTransferFirstDayStoreReceipt.Target target,
            RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof) throws AuthzException {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }

    default ListingTransferCorrectionDayStoreReceipt checkListingTransferCorrectionDayStore(ListingTransferCorrectionDayStoreReceipt.Target target,
            RequestBinding original, String credentialDigest, AuthzResponse ingress, CallerProof proof) throws AuthzException {
        throw new AuthzException(AuthzErrorCode.AUTHORIZATION_UNAVAILABLE);
    }
}
