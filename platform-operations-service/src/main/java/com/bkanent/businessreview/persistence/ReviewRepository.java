package com.bkanent.businessreview.persistence;

import com.bkanent.businessreview.domain.ReviewDomain.*;
import java.util.List;
import java.util.Optional;

public interface ReviewRepository {
    void create(ReviewMatter matter, ReviewObservation observation);
    Optional<String> priorReceipt(String scopeKey,String requestId,String payloadHash);
    ReviewMatter createWithReceipt(ReviewMatter matter,ReviewObservation observation,String scopeKey,String requestId,String payloadHash);
    ReviewPlan appendPlanWithReceipt(ReviewPlan plan,long expectedMatterVersion,String scopeKey,String requestId,String payloadHash);
    List<ReviewAction> listOwnActions(long company,long storeOrg,long store,long actor,int limit,int offset);
    Optional<ReviewMatter> findMatter(String reviewId);
    List<ReviewMatter> listMatters(long storeId, int limit, int offset);
    void markPendingReview(String reviewId);
    void markPendingReview(String reviewId,long expectedMatterVersion);
    ReviewMatter refreshWithReceipt(ReviewMatter replacement,ReviewObservation observation,long expectedMatterVersion,
                                    String scopeKey,String requestId,String payloadHash);
    List<DiagnosisHistory> diagnosisHistory(String reviewId);
    Optional<ReviewPlan> findPlan(String reviewId, int version);
    Optional<ReviewPlan> findLatestPlan(String reviewId);
    List<ReviewPlan> listPlans(String reviewId);
    int latestDiagnosisRevision(String reviewId);
    void appendPlan(ReviewPlan plan, long expectedMatterVersion);
    ConfirmationReceipt confirm(ReviewPlan plan, String requestId, String parameterHash, long actorId);
    Optional<ReviewAction> findAction(String actionId);
    ReviewAction recordUserFeedback(String reviewId, String actionId, ActionStatus nextStatus, String note,
                                    long actorId, long expectedActionVersion, String requestId, String payloadHash);
    ReviewObservation saveObservation(ReviewObservation observation);
    Optional<ReviewObservation> findLatestObservation(String reviewId);
    List<ReviewAction> listActions(String reviewId);
}
