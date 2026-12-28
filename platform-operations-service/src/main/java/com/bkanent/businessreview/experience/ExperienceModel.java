package com.bkanent.businessreview.experience;

import java.time.Instant;
import java.util.List;

/** 对外只返回脱密结构和本次独立交付；隐私证据及权限票据不进入公开 DTO。 */
public final class ExperienceModel {
    public static final String READ="business.review.experience.read",
            FEEDBACK="business.review.experience.feedback.own",REVIEW="business.review.experience.governance.review";
    private ExperienceModel(){}
    public enum Choice { HELPFUL, NOT_USEFUL }
    public enum TurnKind { QUESTION, COURTESY, END }
    public enum Availability { ACTIVE, SUSPENDED, DISABLED, PENDING_REVIEW }
    public enum SourceState { AVAILABLE, WITHDRAWN, FORBIDDEN, UNAVAILABLE }
    public enum Outcome { LOW_RELEVANCE, ANALYZED, DEPENDENCY_FAILED, SOURCE_REVOKED, UNDETERMINED }
    public enum ReviewDecision { RESTORE_FALSE_POSITIVE, CONFIRM_RISK, APPROVE_CORRECTION }
    public enum Use { SHARED_READ, FEEDBACK, ADVICE_READ, ANALYSIS, RISK_REVIEW }
    public record Actor(long company,long user){}
    public record PublicContent(String title,String practice,List<String> applicable,List<String> prerequisites,
                                List<String> contrary,List<String> limitations){}
    public record ThemeView(String themeId,long revision,PublicContent content){}
    public record CandidateReceipt(String themeId,long revision,Availability availability){}
    public record ThemePage(List<ThemeView> items,String nextBefore){}
    public record Candidate(long company,String stableTheme,String sourceRef,String sourceVersion,String sourceDigest,
                            boolean deidentified,PublicContent content){}
    public record Advice(String adviceRef,String themeId,long revision,String sourceDigest){}
    public record Turn(Actor actor,String sessionRef,String businessRef,String messageRef,long sourceSequence,TurnKind kind,
                       String replyRef,String switchFrom,List<Advice> advice){}
    public record DeliveryView(String deliveryId,String themeId,long themeRevision){}
    public record TurnReceipt(String windowId,String state,int observed,int target,List<DeliveryView> deliveries,String analysisJobId){}
    public record FeedbackRequest(String requestId,Long expectedRevision,Choice choice,String reason){}
    public record FeedbackView(String deliveryId,long revision,Choice choice,String reason,@com.fasterxml.jackson.annotation.JsonFormat(shape=com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Instant recordedAt,String message){}
    public record Context(Actor actor,String sessionRef,String businessRef){}
    public record Risk(String eventRef,long company,String themeId,long revision,String reasonCode){}
    public record ReviewRequest(String requestId,String themeId,long revision,ReviewDecision decision,Long correctedRevision,String proofRef){}
    public record GovernanceReceipt(String themeId,long revision,Availability availability){}
    public record ReviewPermit(Actor reviewer,String requestId,String themeId,long revision,ReviewDecision decision,Long correctedRevision){}
    public record AnalysisStart(String jobId,String startRef){}
    public record SelectedFeedback(String deliveryId,long revision,Choice choice,String reason){}
    /** 受限分析输入：交付发生在第几轮回复后，只关联真实后续问题。 */
    public record AnalysisDelivery(String deliveryId,String themeId,long themeRevision,String adviceRef,String replyRef,long sourceSequence,int deliveryRound){}
    public record AnalysisInput(String jobId,String windowId,long cutoffMs,List<String> questionRefs,
                                List<AnalysisDelivery> deliveries,List<SelectedFeedback> feedback){}
    public record AnalysisView(String jobId,String state,String inputHash,AnalysisInput input,int attempt){}
    /** 分析正文留受限账；低相关、不确定、依赖失败或失权不能以正文冒充成功。 */
    public record Association(String deliveryId,String questionRef,String relationshipBasis,List<String> applicable,List<String> unknowns){}
    public record AnalysisResult(String jobId,int attempt,String inputHash,Outcome outcome,List<Association> associations){}
    public record UseRequest(Use purpose,Actor actor,String resourceRef,Long revision,String sessionRef,String businessRef,List<String> exactRefs){}
    public record Lease<T>(T value,SourceState state,long expiresAtMs){}
}
