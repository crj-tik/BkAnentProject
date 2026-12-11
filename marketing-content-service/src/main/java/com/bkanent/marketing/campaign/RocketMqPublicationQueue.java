package com.bkanent.marketing.campaign;

import com.bkanent.marketing.draft.AiImageClaims;
import com.bkanent.marketing.draft.DraftImageSelectionService.ImageRef;
import com.bkanent.marketing.draft.ReviewedImageArtifacts;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

final class RocketMqPublicationQueue implements VerifiedPublicationPort.Queue {
    private final ApprovedPublicationContent approved;
    private final ReviewedImageArtifacts artifacts;
    private final ObjectMapper json;
    private final Clock clock;
    private final String topic;
    private final Sender sender;

    RocketMqPublicationQueue(ApprovedPublicationContent approved, ReviewedImageArtifacts artifacts, ObjectMapper json,
                             Clock clock, String topic, Sender sender) {
        if (topic == null || !topic.matches("[a-zA-Z0-9_-]{1,100}")) throw new IllegalArgumentException("Invalid publication topic");
        this.approved = approved;
        this.artifacts = artifacts;
        this.json = json;
        this.clock = clock;
        this.topic = topic;
        this.sender = sender;
    }

    @Override
    public VerifiedPublicationPort.PreparedContent resolveApprovedContent(JsonNode ref, DepartmentPublicationAuthority.Channel channel) {
        if (channel == null || !channel.active()) return null;
        var result = approved.find(ref, channel);
        if (result == null || result.uses().isEmpty() || result.uses().size() > 9) return null;
        var draft = result.approvedDraft().path("draft");
        // 只读既有审核成品，不接受请求自带图片、链接或未冻结版本。
        return !AiImageClaims.misrepresents(draft)
                && artifacts.matchesManifest(ref.path("contentId").textValue(), ref.path("revision").longValue(), draft)
                && result.uses().stream().allMatch(use -> artifacts.isCurrent(imageRef(use))) ? result : null;
    }

    @Override
    public byte[] preview(DepartmentPublicationAuthority.Channel channel, DepartmentPublicationAuthority.Use use) {
        return channel.active() && artifacts.isCurrent(imageRef(use))
                ? artifacts.read(use.contentId(), use.contentRevision(), imageRef(use)) : null;
    }

    private static ImageRef imageRef(DepartmentPublicationAuthority.Use use) {
        return new ImageRef(UUID.fromString(use.imageUuid()), use.imageVersion(), use.imageHash());
    }

    @Override
    public VerifiedPublicationPort.DeliveryStatus enqueue(DepartmentPublicationDeliveryLedger.Attempt attempt,
                                                          VerifiedPublicationPort.PreparedContent content, Instant deadline) {
        var facts = attempt.facts();
        if (!LEDGER_PLATFORM.equals(facts.platform()) || attempt.status() != DepartmentPublicationDeliveryLedger.Status.CLAIMED) {
            return VerifiedPublicationPort.DeliveryStatus.FAILED;
        }
        var draft = content.approvedDraft().path("draft");
        var ref = draft.path("ref");
        if (!facts.contentId().equals(ref.path("contentId").asText())
                || facts.contentRevision() != ref.path("revision").asLong()
                || !facts.contentHash().equals(ref.path("contentHash").asText())
                || AiImageClaims.misrepresents(draft)) return VerifiedPublicationPort.DeliveryStatus.FAILED;
        // 发布前证明 MQ 所指的是审核冻结字节，不只是同 UUID 或同一条摘要记录。
        var rendered = artifacts.verifiedRenderedHashes(facts.contentId(), facts.contentRevision(), draft);
        if (rendered.isEmpty() || rendered.size() != draft.path("assetRefs").size()) {
            return VerifiedPublicationPort.DeliveryStatus.FAILED;
        }
        var request = json.createObjectNode().put("schemaVersion", 1).put("type", "MARKETING_PUBLICATION_REQUESTED")
                .put("messageKey", attempt.attemptId()).put("receiptId", attempt.receiptId())
                .put("departmentId", Long.toString(facts.departmentId())).put("accountId", Long.toString(facts.accountId()))
                .put("bindingVersion", facts.bindingVersion())
                .put("planId", facts.planId()).put("planVersion", facts.planVersion()).put("snapshotHash", facts.snapshotHash())
                .put("approvalId", content.approvedDraft().path("approvalId").textValue());
        request.set("draft", ref);
        request.set("images", draft.path("assetRefs"));
        request.set("reviewedImageSha256s", json.valueToTree(rendered));
        return send(request, "PUBLICATION_REQUESTED", attempt.attemptId(), deadline);
    }

    VerifiedPublicationPort.DeliveryStatus enqueueCase(DepartmentPublicationDeliveryLedger.Attempt attempt,
            DepartmentPublicationAuthority.CaseQueueTarget target, Instant deadline) {
        var facts = attempt.facts();
        var identity = target.identity();
        if (!LEDGER_PLATFORM.equals(facts.platform()) || attempt.status() != DepartmentPublicationDeliveryLedger.Status.CLAIMED
                || !identity.decisionId().equals(facts.planId()) || !identity.frozenHash().equals(facts.contentHash())
                || !identity.draftId().equals(facts.contentId()) || facts.contentRevision() != target.revision()
                || facts.accountId() != identity.accountId() || facts.bindingVersion() != identity.bindingVersion()
                || facts.departmentId() != target.department() || facts.actorUserId() != identity.owner()) {
            return VerifiedPublicationPort.DeliveryStatus.FAILED;
        }
        // 仅给后续消费者确切终审和冻结产物引用，不包含客户、过户依据、地址、文案、图字节或凭据。
        var request = json.createObjectNode().put("schemaVersion", 1).put("type", "MARKETING_CASE_PUBLICATION_REQUESTED")
                .put("messageKey", attempt.attemptId()).put("receiptId", attempt.receiptId())
                .put("departmentId", Long.toString(facts.departmentId())).put("accountId", Long.toString(facts.accountId()))
                .put("bindingVersion", facts.bindingVersion()).put("approvalId", identity.decisionId())
                .put("snapshotHash", facts.snapshotHash());
        request.putObject("caseRef").put("draftId", identity.draftId()).put("revision", target.revision())
                .put("packetId", target.packetId()).put("frozenHash", identity.frozenHash())
                .put("previewSha256", target.previewSha256());
        request.putObject("image").put("assetId", target.imageUuid()).put("version", target.imageVersion())
                .put("contentHash", target.imageHash());
        return send(request, "CASE_PUBLICATION_REQUESTED", attempt.attemptId(), deadline);
    }

    private VerifiedPublicationPort.DeliveryStatus send(JsonNode request, String tag, String key, Instant deadline) {
        var message = new Message(topic, tag, key, request.toString().getBytes(StandardCharsets.UTF_8));
        long budget = Math.min(3000, Duration.between(clock.instant(), deadline).toMillis());
        if (budget < 1) return VerifiedPublicationPort.DeliveryStatus.FAILED;
        try {
            var result = sender.send(message, budget);
            // 只有确切主题的 SEND_OK 才是入队；刷盘或同步超时不能当作未入队或成功。
            if (result != null && result.getSendStatus() == SendStatus.SEND_OK && result.getMessageQueue() != null
                    && topic.equals(result.getMessageQueue().getTopic()) && result.getMsgId() != null && !result.getMsgId().isBlank()
                    && clock.instant().isBefore(deadline)) {
                return VerifiedPublicationPort.DeliveryStatus.ENQUEUED;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception unavailable) {
            // 已开始调用而没有充分证据，留原消息键待核实，不在生产者层重发。
        }
        return VerifiedPublicationPort.DeliveryStatus.OUTCOME_UNKNOWN;
    }

    @FunctionalInterface
    interface Sender {
        SendResult send(Message message, long timeoutMs) throws Exception;
    }
}
