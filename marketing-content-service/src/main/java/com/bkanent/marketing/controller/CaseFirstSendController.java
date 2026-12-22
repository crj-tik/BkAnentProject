package com.bkanent.marketing.controller;

import com.bkanent.common.model.ApiResponse;
import com.bkanent.marketing.campaign.CampaignDomainException;
import com.bkanent.marketing.campaign.CaseFirstSendWorkflow;
import com.bkanent.marketing.campaign.CasePublicationQueueWorkflow;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class CaseFirstSendController {
    private final CaseFirstSendWorkflow workflow;
    private final CasePublicationQueueWorkflow queue;
    private final ObjectReader reader;
    private final ObjectReader groupQueueReader;
    private final ObjectReader resumeReader;
    private final ObjectReader resendReader;

    public CaseFirstSendController(CaseFirstSendWorkflow workflow, CasePublicationQueueWorkflow queue, ObjectMapper json) {
        this.workflow = workflow;
        this.queue = queue;
        this.reader = strictReader(json, CaseFirstSendWorkflow.Command.class);
        this.groupQueueReader = DepartmentPublicationAdminController.exactGroupReader(
                DepartmentPublicationAdminController.exactGroupMapper(), CasePublicationQueueWorkflow.GroupCommand.class);
        this.resumeReader = strictReader(json, CaseFirstSendWorkflow.ResumeCommand.class);
        this.resendReader = strictReader(json, CaseFirstSendWorkflow.ResendCommand.class);
    }

    private static ObjectReader strictReader(ObjectMapper json, Class<?> type) {
        return json.readerFor(type).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }

    @PostMapping("/marketing/publication/channels/{accountId}/trade-cases/enqueue")
    public ResponseEntity<ApiResponse<CasePublicationQueueWorkflow.Receipt>> enqueue(
            @PathVariable(name = "accountId") long accountId, @RequestBody byte[] raw) {
        try {
            return queueResponse(queue.enqueue(accountId, reader.readValue(raw)));
        } catch (java.io.IOException malformed) {
            throw CampaignDomainException.invalid("invalid case queue confirmation");
        }
    }

    @PostMapping(path = "/marketing/publication/channels/{accountId}/trade-cases/group-enqueue",
            consumes = org.springframework.http.MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<CasePublicationQueueWorkflow.Receipt>> enqueueGroup(
            @PathVariable(name = "accountId") long accountId, @RequestBody byte[] raw) {
        try {
            return queueResponse(queue.enqueueGroup(accountId, groupQueueReader.readValue(raw)));
        } catch (java.io.IOException malformed) {
            throw CampaignDomainException.invalid("invalid case group queue confirmation");
        }
    }

    private static ResponseEntity<ApiResponse<CasePublicationQueueWorkflow.Receipt>> queueResponse(
            CasePublicationQueueWorkflow.Receipt receipt) {
        // 没有本次确切 Broker 回执时，不返回发布成功。
        if ("ENQUEUED".equals(receipt.status())) {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.ok(receipt));
        }
        return ResponseEntity.status(409).cacheControl(CacheControl.noStore()).body(
                new ApiResponse<>(false, receipt.status(), "Case queue delivery was not confirmed", receipt));
    }

    @PostMapping("/marketing/publication/channels/{accountId}/trade-cases/first-send")
    public ResponseEntity<ApiResponse<CaseFirstSendWorkflow.Receipt>> confirm(
            @PathVariable(name = "accountId") long accountId, @RequestBody byte[] raw) {
        try {
            CaseFirstSendWorkflow.Command command=reader.readValue(raw);
            if(Boolean.TRUE.equals(command.internalDepartmentMq()))throw CampaignDomainException.invalid("internal MQ is not direct send");
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(ApiResponse.ok(workflow.confirmFirstSend(accountId, command)));
        } catch (java.io.IOException malformed) {
            throw CampaignDomainException.invalid("invalid case first send confirmation");
        }
    }

    @PostMapping("/marketing/publication/channels/{accountId}/trade-cases/first-send/resume")
    public ResponseEntity<ApiResponse<CaseFirstSendWorkflow.Receipt>> resume(
            @PathVariable(name = "accountId") long accountId, @RequestBody byte[] raw) {
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(ApiResponse.ok(workflow.resumeAfterLogin(accountId, resumeReader.readValue(raw))));
        } catch (java.io.IOException malformed) {
            throw CampaignDomainException.invalid("invalid case login resume confirmation");
        }
    }

    @PostMapping("/marketing/publication/channels/{accountId}/trade-cases/resend")
    public ResponseEntity<ApiResponse<CaseFirstSendWorkflow.Receipt>> resend(
            @PathVariable(name = "accountId") long accountId, @RequestBody byte[] raw) {
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(ApiResponse.ok(workflow.resendAfterVerifiedNotSent(accountId, resendReader.readValue(raw))));
        } catch (java.io.IOException malformed) {
            throw CampaignDomainException.invalid("invalid case resend confirmation");
        }
    }
}
