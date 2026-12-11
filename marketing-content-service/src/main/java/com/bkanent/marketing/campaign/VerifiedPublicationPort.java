package com.bkanent.marketing.campaign;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

/** Accepts only server-selected channels and validated, immutable Marketing projections. */
public interface VerifiedPublicationPort {
    PreparedContent resolveApprovedContent(JsonNode approvedDraftRef, DepartmentPublicationAuthority.Channel channel);

    LoginState login(DepartmentPublicationAuthority.Channel channel);

    LoginReference loginReference(DepartmentPublicationAuthority.Channel channel, long actorId, long expiresMs);

    default byte[] preview(DepartmentPublicationAuthority.Channel channel, DepartmentPublicationAuthority.Use use) {
        return null;
    }

    /** Optional delivery capability; a login or projection provider does not imply permission to send. */
    interface Delivery extends VerifiedPublicationPort {
        /** One invocation, no retries. Verify the selected account and exact asset bytes at delivery; honor the deadline. */
        DeliveryResult publish(DepartmentPublicationAuthority.Channel channel, PreparedContent content, java.time.Instant deadline);
    }

    interface Queue extends VerifiedPublicationPort {
        String LEDGER_PLATFORM = "PUBLICATION_MQ";

        /** 唯一业务消息键在占用已提交后取得；仅确认入队，不授予实际发帖凭据。 */
        DeliveryStatus enqueue(DepartmentPublicationDeliveryLedger.Attempt attempt, PreparedContent content, java.time.Instant deadline);

        @Override
        default LoginState login(DepartmentPublicationAuthority.Channel channel) { return LoginState.UNVERIFIED; }

        @Override
        default LoginReference loginReference(DepartmentPublicationAuthority.Channel channel, long actorId, long expiresMs) {
            return null;
        }
    }

    enum DeliveryStatus { SUCCEEDED, FAILED, OUTCOME_UNKNOWN, ENQUEUED }

    record DeliveryResult(DeliveryStatus status, String externalId) { }

    enum LoginState { READY, SIGNED_OUT, UNVERIFIED }

    record LoginReference(String reference, long expiresMs) { }

    record PreparedContent(JsonNode approvedDraft, List<DepartmentPublicationAuthority.Use> uses) {
        public PreparedContent {
            approvedDraft = approvedDraft.deepCopy();
            uses = List.copyOf(uses);
        }
    }
}
