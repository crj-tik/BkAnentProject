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

    VerifiedPublicationPort.DeliveryStatus enqueueGroup(DepartmentPublicationDeliveryLedger.Attempt attempt,
            DepartmentPublicationAuthority.GroupQueueTarget target, Instant deadline) {
        var facts = attempt.facts();
        var ref = target.ref();
        var images = target.images();
        if (!LEDGER_PLATFORM.equals(facts.platform()) || attempt.status() != DepartmentPublicationDeliveryLedger.Status.CLAIMED
                || !target.decisionId().equals(facts.planId()) || !ref.groupHash().equals(facts.contentHash())
                || !ref.draftId().equals(facts.contentId()) || ref.revision() != facts.contentRevision()
                || facts.accountId() != target.account() || facts.bindingVersion() != target.binding()
                || facts.departmentId() != target.department() || facts.actorUserId() != target.owner()
                || images.size() != 2 || images.get(0).position() != 1 || images.get(1).position() != 2
                || facts.uses().size() != 2 || images.stream().anyMatch(image -> !facts.uses().contains(image.rightUse()))) {
            return VerifiedPublicationPort.DeliveryStatus.FAILED;
        }
        // 独立双图契约固定原终审和原顺序，只放脱敏成品的引用和摘要，不传正文、原图、过户资料或凭据。
        var request = json.createObjectNode().put("schemaVersion", 1).put("type", "MARKETING_CASE_GROUP_PUBLICATION_REQUESTED")
                .put("messageKey", attempt.attemptId()).put("receiptId", attempt.receiptId())
                .put("departmentId", Long.toString(facts.departmentId())).put("accountId", Long.toString(facts.accountId()))
                .put("bindingVersion", facts.bindingVersion()).put("approvalId", target.decisionId())
                .put("snapshotHash", facts.snapshotHash());
        request.putObject("groupRef").put("draftId", ref.draftId()).put("revision", ref.revision())
                .put("groupId", ref.groupId()).put("groupHash", ref.groupHash()).put("confirmationId", ref.confirmationId())
                .put("contentDigest", target.bodyHash());
        var ordered = request.putArray("images");
        for (var image : images) {
            ordered.addObject().put("position", image.position()).put("assetId", image.imageUuid())
                    .put("version", image.imageVersion()).put("contentHash", image.imageHash())
                    .put("previewSha256", image.previewSha256());
        }
        return send(request, "CASE_GROUP_PUBLICATION_REQUESTED", attempt.attemptId(), deadline);
    }

    VerifiedPublicationPort.DeliveryStatus enqueueInternalCase(DepartmentPublicationDeliveryLedger.Attempt attempt,
            MarketingHrInternalCaseMq.Admission target,Instant deadline){
        var f=attempt.facts();var c=target.consent();var s=target.subject();var d=target.decision();
        if(!LEDGER_PLATFORM.equals(f.platform())||attempt.status()!=DepartmentPublicationDeliveryLedger.Status.CLAIMED
                ||f.actorUserId()!=c.operator()||f.departmentId()!=c.department()||f.accountId()!=c.department()||f.bindingVersion()!=1
                ||!f.planId().equals(d.id())||!f.contentId().equals(c.draft())||f.contentRevision()!=c.revision()
                ||!f.contentHash().equals(s.frozenHash())||f.uses().size()!=1||!f.uses().get(0).rightId().equals(d.image()))
            return VerifiedPublicationPort.DeliveryStatus.FAILED;
        // 专用站内事件；不把部门路由映射为外部账号，不传正文、原图、私人会话、地址和过户隐私。
        var message=json.createObjectNode().put("schemaVersion",1).put("type","INTERNAL_CASE_MQ_REQUESTED")
            .put("companyId",Long.toString(c.company())).put("departmentId",Long.toString(c.department()))
            .put("messageKey",attempt.attemptId()).put("receiptId",attempt.receiptId()).put("approvalId",d.id())
            .put("snapshotHash",f.snapshotHash());
        message.putObject("caseRef").put("draftId",c.draft()).put("revision",c.revision())
            .put("frozenHash",c.frozen()).put("packetId",c.packet()).put("previewSha256",c.preview());
        message.putObject("image").put("assetId",s.imageUuid()).put("version",s.imageVersion()).put("contentHash",s.imageHash());
        return send(message,"INTERNAL_CASE_MQ_REQUESTED",attempt.attemptId(),deadline);
    }

    VerifiedPublicationPort.DeliveryStatus enqueueInternalGroup(DepartmentPublicationDeliveryLedger.Attempt attempt,
            MarketingHrInternalCaseMq.GroupAdmission target,Instant deadline){
        var f=attempt.facts();var c=target.consent();var g=target.group();var d=target.decision();
        if(!LEDGER_PLATFORM.equals(f.platform())||attempt.status()!=DepartmentPublicationDeliveryLedger.Status.CLAIMED
                ||f.actorUserId()!=c.operator()||f.departmentId()!=c.department()||f.accountId()!=c.department()||f.bindingVersion()!=1
                ||!f.planId().equals(d.id())||!f.contentId().equals(c.draft())||f.contentRevision()!=c.revision()
                ||!f.contentHash().equals(c.frozen())||g.images().size()!=2||f.uses().size()!=2)
            return VerifiedPublicationPort.DeliveryStatus.FAILED;
        var msg=json.createObjectNode().put("schemaVersion",1).put("type","INTERNAL_CASE_GROUP_MQ_REQUESTED")
            .put("companyId",Long.toString(c.company())).put("departmentId",Long.toString(c.department()))
            .put("messageKey",attempt.attemptId()).put("receiptId",attempt.receiptId()).put("approvalId",d.id())
            .put("snapshotHash",f.snapshotHash());
        msg.putObject("groupRef").put("draftId",c.draft()).put("revision",c.revision()).put("groupId",c.packet()).put("groupHash",c.frozen())
            .put("confirmationId",c.confirmation());
        var ordered=msg.putArray("images");
        for(int i=0;i<2;i++){
            var x=g.images().get(i);
            String right=i==0?d.image():d.second();
            if(!f.uses().contains(new DepartmentPublicationDeliveryLedger.RightUse(right,x.imageUuid(),x.imageVersion(),x.imageHash(),"TRADE_COMPLETED_CASE")))
                return VerifiedPublicationPort.DeliveryStatus.FAILED;
            ordered.addObject().put("position",i+1).put("assetId",x.imageUuid()).put("version",x.imageVersion())
                .put("contentHash",x.imageHash()).put("previewSha256",x.previewSha256());
        }
        return send(msg,"INTERNAL_CASE_GROUP_MQ_REQUESTED",attempt.attemptId(),deadline);
    }

    AcceptedPublicationQueue.BrokerAck enqueueAcceptedApplication(JsonNode packet,String key,Instant deadline) {
        // 沿用零 SDK 重试的专用投递器，只发站内投递引用；不套旧账号/登录流程。
        long remaining=Math.min(3000,Duration.between(clock.instant(),deadline).toMillis());
        if(remaining<1)return null;
        try {
            var result=sender.send(new Message(topic,"INTERNAL_V2_APPLICATION_REQUESTED",key,
                    packet.toString().getBytes(StandardCharsets.UTF_8)),remaining);
            if(result==null||result.getSendStatus()!=SendStatus.SEND_OK||result.getMessageQueue()==null
                    ||!topic.equals(result.getMessageQueue().getTopic())||result.getMsgId()==null
                    ||!result.getMsgId().matches("[A-Za-z0-9_-]{1,128}")
                    ||result.getMessageQueue().getBrokerName()==null
                    ||!result.getMessageQueue().getBrokerName().matches("[A-Za-z0-9_-]{1,128}")
                    ||result.getMessageQueue().getQueueId()<0||result.getQueueOffset()<0)return null;
            // ACK 可以晚于素材失权或本地领取期限；同一真实发送凭证只对原键记一次，不再次发。
            return new AcceptedPublicationQueue.BrokerAck(topic,result.getMessageQueue().getBrokerName(),result.getMsgId(),
                    result.getMessageQueue().getQueueId(),result.getQueueOffset());
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();return null;}
        catch(Exception unavailable){return null;}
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
