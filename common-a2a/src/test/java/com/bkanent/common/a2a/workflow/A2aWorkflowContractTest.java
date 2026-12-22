package com.bkanent.common.a2a.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Structural contracts only. No identity, approval store, channel, or domain workflow is simulated. */
class A2aWorkflowContractTest {
    private static final String ROOT = "/contracts/a2a-workflow/";
    private static final String LISTING = "listing-agent";
    private static final String MARKETING = "marketing-agent";
    private static final String READ = "listing.snapshot.read";
    private static final String DRAFT = "marketing.draft.create";
    private static final String PREPARE = "marketing.publish.prepare";
    private static final String CORRECT = "marketing.publish.mark-not-published";
    private static final String VERIFY = "marketing.publish.mark-published";
    private static final String REPUBLISH = "marketing.publish.republish";
    private static final String VERSION = "1.0";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonNode EXAMPLES = resource("examples/draft-workflow.json");
    private static final WorkflowContractRegistry CONTRACTS = new WorkflowContractRegistry();

    @Test
    void registersRealPublicationVersionWithoutChangingLegacyFingerprintOrEnvelopes() {
        String action=WorkflowContractRegistry.PUBLICATION_APPLICATION_ACTION;
        String v2=WorkflowContractRegistry.PUBLICATION_CONTRACT_VERSION;
        var legacy=example("draftRequest").put("action",action);
        var input=legacy.putObject("payload").put("requestId","request-here").put("channel","XIAOHONGSHU")
                .put("targetRef","42a94e6d-6db3-46b6-88a4-6d7c2fc87c29");
        input.putObject("draft").put("contentId","mwd-1").put("revision",1).put("contentHash","a".repeat(64));
        CONTRACTS.validateRequest(MARKETING,action,VERSION,legacy);
        var modern=legacy.deepCopy().put("contractVersion",v2);
        var modernInput=(ObjectNode)modern.path("payload");
        modernInput.set("reviewedDraft",modernInput.remove("draft"));
        CONTRACTS.validateRequest(MARKETING,action,v2,modern);
        assertThrows(IllegalArgumentException.class,()->CONTRACTS.validateRequest(MARKETING,action,v2,legacy));
        assertThrows(IllegalArgumentException.class,()->CONTRACTS.validateRequest(MARKETING,action,VERSION,modern));
        assertThrows(IllegalArgumentException.class,()->CONTRACTS.validateRequest(MARKETING,action,v2,legacy.deepCopy().put("contractVersion",v2)));
        assertThrows(IllegalArgumentException.class,()->CONTRACTS.validateRequest(MARKETING,action,v2,modern.deepCopy().put("schemaVersion",v2)));
        var marketing=resource("marketing-actions.schema.json");
        ((ObjectNode)marketing.at("/$defs/PublicationContract2Request/properties/targetRef")).put("maxLength",37);
        var changed=registry(resource("listing-actions.schema.json"),marketing);
        assertEquals(CONTRACTS.fingerprint(MARKETING,action,VERSION),changed.fingerprint(MARKETING,action,VERSION));
        assertNotEquals(CONTRACTS.fingerprint(MARKETING,action,v2),changed.fingerprint(MARKETING,action,v2));
        assertNotEquals(CONTRACTS.fingerprint(MARKETING,action,VERSION),CONTRACTS.fingerprint(MARKETING,action,v2));
    }

    @Test
    void publishedExamplesValidateAsMessagesAndAsCorrelatedReplies() {
        ObjectNode draft = example("draftRequest"), needListing = example("listingWait");
        ObjectNode listing = example("listingRequest"), foundListing = example("listingResult");
        ObjectNode resume = example("domainResume"), review = example("draftWait");
        CONTRACTS.validateRequest(MARKETING, DRAFT, VERSION, draft);
        CONTRACTS.validateResponse(MARKETING, DRAFT, VERSION, draft, needListing);
        CONTRACTS.validateRequest(LISTING, READ, VERSION, listing);
        CONTRACTS.validateResponse(LISTING, READ, VERSION, listing, foundListing);
        CONTRACTS.validateResume(MARKETING, DRAFT, VERSION, needListing, resume);
        CONTRACTS.validateResponse(MARKETING, DRAFT, VERSION, resume, review);
        CONTRACTS.validateResume(MARKETING, DRAFT, VERSION, review, example("humanResume"));
        CONTRACTS.validateResponse(LISTING, READ, VERSION, listing, example("listingFailure"));
        // These assertions keep the published examples coherent, not a substitute for a trusted task store.
        assertEquals(needListing.get("messageId"), listing.get("causationId"));
        assertEquals(needListing.at("/payload/request"), payload(listing));
        assertEquals(foundListing.get("messageId"), resume.at("/payload/outcome/messageId"));
        assertEquals(payload(foundListing), resume.at("/payload/outcome/payload"));
    }

    @ParameterizedTest
    @ValueSource(strings = {READ, DRAFT, PREPARE, CORRECT, REPUBLISH})
    void everyRegisteredActionChecksItsOwnRequestAndResultNotTheDocumentRoot(String action) {
        String agent = action.equals(READ) ? LISTING : MARKETING;
        ObjectNode request = example(action.equals(READ) ? "listingRequest" : "draftRequest").put("action", action);
        ObjectNode response = example("listingResult").put("action", action).put("sourceAgent", agent)
                .put("inReplyTo", request.get("messageId").asText());
        ObjectNode requestBody, resultBody;
        switch (action) {
            case READ -> { requestBody = payload(request); resultBody = payload(response); }
            case DRAFT -> { requestBody = payload(request); resultBody = approvedDraft(); }
            case PREPARE -> {
                requestBody = object().put("platform", "XIAOHONGSHU");
                requestBody.set("approvedDraft", example("draftWait").at("/payload/view/draft/ref"));
                resultBody = receipt();
            }
            case CORRECT -> {
                requestBody = object().put("attemptId", "attempt-1").put("expectedAttemptVersion", 1).put("reason", "Not published");
                resultBody = correction();
            }
            case REPUBLISH -> {
                requestBody = object().put("correctionId", "correction-1");
                resultBody = receipt().put("previousAttemptId", "attempt-1").put("attemptId", "attempt-2");
            }
            default -> throw new AssertionError(action);
        }
        request.set("payload", requestBody);
        response.set("payload", resultBody);
        CONTRACTS.validateRequest(agent, action, VERSION, request);
        CONTRACTS.validateResponse(agent, action, VERSION, request, response);
        request.set("payload", resultBody);
        response.set("payload", requestBody);
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(agent, action, VERSION, request));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(agent, action, VERSION, response));
    }

    @Test
    void positiveVerificationIsAnIndependentTerminalContractAndPreservesExistingFingerprints() {
        ObjectNode request = example("draftRequest").put("action", VERIFY);
        ObjectNode input = request.putObject("payload").put("attemptId", "attempt-1")
                .put("expectedAttemptVersion", 2).put("reason", "Saw the original post").put("externalPublishId", "post-._1");
        ObjectNode result = example("listingResult").put("action", VERIFY).put("sourceAgent", MARKETING)
                .put("inReplyTo", request.path("messageId").asText());
        ObjectNode evidence = correction().put("verificationId", "verification-1").put("decision", "PUBLISHED")
                .put("reason", input.path("reason").asText()).put("externalPublishId", "post-._1");
        evidence.remove("correctionId");
        result.set("payload", evidence);
        CONTRACTS.validateRequest(MARKETING, VERIFY, VERSION, request);
        CONTRACTS.validateResponse(MARKETING, VERIFY, VERSION, request, result);

        for (String id : new String[]{"", "x".repeat(129), "https://example.test/post-1", "post 1", " post-1", "post-1\n"}) {
            input.put("externalPublishId", id);
            evidence.put("externalPublishId", id);
            assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, VERIFY, VERSION, request));
            assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, VERIFY, VERSION, result));
        }
        input.put("externalPublishId", "x".repeat(128));
        evidence.put("externalPublishId", "x".repeat(128));
        CONTRACTS.validateRequest(MARKETING, VERIFY, VERSION, request);
        CONTRACTS.validateResponse(MARKETING, VERIFY, VERSION, request, result);
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, VERIFY, VERSION,
                request.deepCopy().set("payload", input.deepCopy().without("externalPublishId"))));
        for (ObjectNode invalid : new ObjectNode[]{receipt(), correction(), evidence.deepCopy().put("previousStatus", "SUCCEEDED"),
                evidence.deepCopy().put("decision", "NOT_PUBLISHED"), evidence.deepCopy().without("externalPublishId"),
                evidence.deepCopy().put("receiptId", "receipt-1")}) {
            assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, VERIFY, VERSION,
                    result.deepCopy().set("payload", invalid)));
        }
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, VERIFY, VERSION,
                example("draftWait").put("action", VERIFY)));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateOutbound(MARKETING, VERIFY, VERSION,
                example("humanResume").put("action", VERIFY)));

        ObjectNode legacyMarketing = resource("marketing-actions.schema.json");
        ((ObjectNode) legacyMarketing.path("x-actions")).remove(VERIFY);
        var legacy = registry(resource("listing-actions.schema.json"), legacyMarketing);
        for (String action : new String[]{PREPARE, CORRECT, REPUBLISH}) {
            assertEquals(legacy.fingerprint(MARKETING, action, VERSION), CONTRACTS.fingerprint(MARKETING, action, VERSION), action);
        }
        assertThrows(IllegalArgumentException.class, () -> legacy.fingerprint(MARKETING, VERIFY, VERSION));
    }

    @Test
    void prepareAcceptsOnlyTheOptionalLogicalTaskIdAndChangesOnlyItsOwnFingerprint() {
        ObjectNode listing = resource("listing-actions.schema.json");
        ObjectNode legacyMarketing = resource("marketing-actions.schema.json");
        ((ObjectNode) legacyMarketing.at("/$defs/PublishPrepareInput/properties")).remove("followUpTaskId");
        var legacy = registry(listing, legacyMarketing);
        for (var actions = legacyMarketing.path("x-actions").fieldNames(); actions.hasNext();) {
            String action = actions.next();
            String before = legacy.fingerprint(MARKETING, action, VERSION);
            String after = CONTRACTS.fingerprint(MARKETING, action, VERSION);
            if (PREPARE.equals(action)) assertNotEquals(before, after, action);
            else assertEquals(before, after, action);
        }
        for (var actions = listing.path("x-actions").fieldNames(); actions.hasNext();) {
            String action = actions.next();
            assertEquals(legacy.fingerprint(LISTING, action, VERSION), CONTRACTS.fingerprint(LISTING, action, VERSION), action);
        }

        var request = example("draftRequest").put("action", PREPARE);
        var body = request.putObject("payload").put("platform", "XIAOHONGSHU");
        body.set("approvedDraft", example("draftWait").at("/payload/view/draft/ref"));
        legacy.validateRequest(MARKETING, PREPARE, VERSION, request);
        CONTRACTS.validateRequest(MARKETING, PREPARE, VERSION, request);
        body.put("followUpTaskId", "marketing:original-task.1");
        CONTRACTS.validateRequest(MARKETING, PREPARE, VERSION, request);
        assertThrows(IllegalArgumentException.class, () -> legacy.validateRequest(MARKETING, PREPARE, VERSION, request));
        for (ObjectNode invalid : new ObjectNode[]{body.deepCopy().putNull("followUpTaskId"),
                body.deepCopy().put("followUpTaskId", 1), body.deepCopy().put("followUpTaskId", "a/b"),
                body.deepCopy().put("followUpTaskId", ""), body.deepCopy().put("followUpTaskId", "a".repeat(129)),
                body.deepCopy().put("accountId", "forged"), body.deepCopy().without("approvedDraft")}) {
            assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, PREPARE, VERSION,
                    request.deepCopy().set("payload", invalid)));
        }
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, REPUBLISH, VERSION,
                example("draftRequest").put("action", REPUBLISH).set("payload",
                        object().put("correctionId", "correction-1").put("followUpTaskId", "marketing:original-task.1"))));
    }

    @Test
    void republishAcceptsAnOptionalExactDraftRefWithoutChangingOtherActionFingerprints() {
        ObjectNode request = example("draftRequest").put("action", REPUBLISH);
        ObjectNode body = request.putObject("payload").put("correctionId", "correction-1");
        ObjectNode legacyMarketing = resource("marketing-actions.schema.json");
        ((ObjectNode) legacyMarketing.at("/$defs/RepublishInput/properties")).remove("approvedDraft");
        WorkflowContractRegistry legacy = registry(resource("listing-actions.schema.json"), legacyMarketing);

        CONTRACTS.validateRequest(MARKETING, REPUBLISH, VERSION, request);
        legacy.validateRequest(MARKETING, REPUBLISH, VERSION, request);
        assertNotEquals(legacy.fingerprint(MARKETING, REPUBLISH, VERSION), CONTRACTS.fingerprint(MARKETING, REPUBLISH, VERSION));
        for (String action : new String[]{DRAFT, PREPARE, CORRECT}) {
            assertEquals(legacy.fingerprint(MARKETING, action, VERSION), CONTRACTS.fingerprint(MARKETING, action, VERSION), action);
        }
        assertEquals(legacy.fingerprint(LISTING, READ, VERSION), CONTRACTS.fingerprint(LISTING, READ, VERSION));

        ObjectNode ref = (ObjectNode) example("draftWait").at("/payload/view/draft/ref");
        body.set("approvedDraft", ref);
        CONTRACTS.validateRequest(MARKETING, REPUBLISH, VERSION, request);
        assertThrows(IllegalArgumentException.class, () -> legacy.validateRequest(MARKETING, REPUBLISH, VERSION, request));
        for (String required : new String[]{"contentId", "revision", "contentHash"}) {
            ObjectNode incomplete = ref.deepCopy();
            incomplete.remove(required);
            body.set("approvedDraft", incomplete);
            assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, REPUBLISH, VERSION, request));
        }
        body.set("approvedDraft", ref.deepCopy().put("extra", "unexpected"));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, REPUBLISH, VERSION, request));
        body.putNull("approvedDraft");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, REPUBLISH, VERSION, request));
    }

    @Test
    void textOnlyDraftSaveAndSubmitUseClosedVersionedPayloads() {
        String save = "marketing.draft.save", submit = "marketing.draft.submit";
        ObjectNode request = example("draftRequest").put("action", save);
        payload(request).put("title", "Safe draft").put("body", "The listing summary.");
        ObjectNode draft = (ObjectNode) example("draftWait").at("/payload/view/draft");
        payload(request).set("expectedDraft", draft.get("ref"));
        CONTRACTS.validateOutbound(MARKETING, save, VERSION, request);
        var textRestart = request.deepCopy();
        payload(textRestart).put("clearImages", true);
        CONTRACTS.validateRequest(MARKETING, save, VERSION, textRestart);
        payload(textRestart).put("clearImages", false);
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, save, VERSION, textRestart));
        payload(textRestart).put("clearImages", true).remove("expectedDraft");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, save, VERSION, textRestart));
        var tooLong = request.deepCopy();
        payload(tooLong).put("title", "x".repeat(201));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, save, VERSION, tooLong));
        payload(tooLong).put("title", " ");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, save, VERSION, tooLong));
        ObjectNode result = example("listingResult").put("action", save).put("sourceAgent", MARKETING)
                .put("inReplyTo", request.path("messageId").asText());
        result.set("payload", draft);
        CONTRACTS.validateResponse(MARKETING, save, VERSION, request, result);
        draft.withArray("assetRefs").add(object().put("assetId", "asset-1").put("version", 1)
                .put("contentHash", "a".repeat(64)));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, save, VERSION, result));

        var submitRequest = request.deepCopy().put("action", submit);
        var submission = submitRequest.putObject("payload");
        submission.set("draft", draft.get("ref"));
        submission.putArray("selectedAssets");
        CONTRACTS.validateRequest(MARKETING, submit, VERSION, submitRequest);
        result.put("action", submit).set("payload", approvedDraft());
        CONTRACTS.validateResponse(MARKETING, submit, VERSION, submitRequest, result);
        submission.withArray("selectedAssets").add("outside-the-text-only-slice");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, submit, VERSION, submitRequest));
    }

    @Test
    void imageSubmitBindsReviewedImagesAndUsesExistingReviewDecisionsWithoutChangingTextSchemas() {
        String action = "marketing.draft.submit-with-images", text = "marketing.draft.submit";
        var wait = example("draftWait").put("action", action);
        var draft = (ObjectNode) wait.at("/payload/view/draft");
        var resume = example("humanResume").put("action", action);
        var request = example("draftRequest").put("action", action);
        var submission = request.putObject("payload");
        submission.set("draft", draft.path("ref"));
        var assets = submission.putArray("selectedAssets");
        var result = example("listingResult").put("sourceAgent", MARKETING).put("action", action);
        result.set("payload", approvedDraft().set("draft", draft));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, action, VERSION, request));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, wait));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, result));

        var image = object().put("assetId", "3dc86144-96a9-4428-83d1-688c356ff800").put("version", 2)
                .put("contentHash", "a".repeat(64));
        assets.add(image);
        draft.withArray("assetRefs").add(image);
        CONTRACTS.validateRequest(MARKETING, action, VERSION, request);
        CONTRACTS.validateResume(MARKETING, action, VERSION, wait, resume);
        CONTRACTS.validateResponse(MARKETING, action, VERSION, result);
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, text, VERSION,
                request.deepCopy().put("action", text)));
        var emptyOrNaked = request.deepCopy();
        payload(emptyOrNaked).putArray("selectedAssets").add(image.path("assetId").asText());
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, action, VERSION, emptyOrNaked));
        assets.add(image.deepCopy());
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, action, VERSION, request));
        payload(resume).put("humanAction", "marketing.resolve-draft-price").put("decision", "KEEP_DRAFT_PRICE").putObject("answers");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateOutbound(MARKETING, action, VERSION, resume));

        ObjectNode marketing = resource("marketing-actions.schema.json");
        ((ObjectNode) marketing.path("x-actions")).remove(action);
        var withoutImages = registry(resource("listing-actions.schema.json"), marketing);
        for (String unchanged : new String[]{text, "marketing.draft.save", DRAFT}) {
            assertEquals(withoutImages.fingerprint(MARKETING, unchanged, VERSION), CONTRACTS.fingerprint(MARKETING, unchanged, VERSION));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"marketing.draft.save", "marketing.draft.submit", "marketing.draft.submit-with-images"})
    void draftActionsBindListingDependencyAndItsVersion(String action) {
        var wait = example("listingWait").put("action", action);
        var resume = example("domainResume").put("action", action);
        CONTRACTS.validateResponse(MARKETING, action, VERSION, wait);
        CONTRACTS.validateOutbound(MARKETING, action, VERSION, resume);
        CONTRACTS.validateResume(MARKETING, action, VERSION, wait, resume);
        payload(wait).put("contractVersion", "1.1");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResume(MARKETING, action, VERSION, wait, resume));
    }

    @Test
    void submitPriceReplacementRequiresNewTextWhileKeepAndLegacyPriceDecisionDoNot() {
        String submit = "marketing.draft.submit", price = "marketing.resolve-draft-price";
        var wait = example("draftWait").put("action", submit);
        var resume = example("humanResume").put("action", submit);
        CONTRACTS.validateResume(MARKETING, submit, VERSION, wait, resume); // Existing review.
        JsonNode draft = wait.at("/payload/view/draft");
        var waitPayload = payload(wait).put("humanAction", price);
        waitPayload.putArray("allowedDecisions").add("UPDATE_DRAFT_PRICE").add("KEEP_DRAFT_PRICE");
        var view = waitPayload.putObject("view");
        view.set("draft", draft.get("ref"));
        view.set("draftPrice", draft.at("/listingSnapshot/askingPrice"));
        view.set("currentListingSnapshot", draft.get("listingSnapshot"));
        var answer = payload(resume).put("humanAction", price).put("decision", "UPDATE_DRAFT_PRICE");
        answer.putObject("answers");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResume(MARKETING, submit, VERSION, wait, resume));
        var text = answer.putObject("answers").put("title", "x".repeat(200)).put("body", "x".repeat(10000));
        CONTRACTS.validateOutbound(MARKETING, submit, VERSION, resume);
        CONTRACTS.validateResume(MARKETING, submit, VERSION, wait, resume);
        text.put("body", "x".repeat(10001));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResume(MARKETING, submit, VERSION, wait, resume));
        answer.put("decision", "KEEP_DRAFT_PRICE");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResume(MARKETING, submit, VERSION, wait, resume));
        answer.putObject("answers");
        CONTRACTS.validateResume(MARKETING, submit, VERSION, wait, resume);
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, DRAFT, VERSION,
                wait.deepCopy().put("action", DRAFT)));
        wait.put("action", DRAFT);
        resume.put("action", DRAFT);
        waitPayload.put("humanAction", "marketing.decide-price-change");
        answer.put("humanAction", "marketing.decide-price-change").put("decision", "UPDATE_DRAFT_PRICE");
        CONTRACTS.validateResume(MARKETING, DRAFT, VERSION, wait, resume);
    }

    @Test
    void successfulReceiptIsNotProofOfPublicationAndRepublishRequiresItsOwnOutput() {
        ObjectNode response = example("listingResult").put("sourceAgent", MARKETING).put("action", PREPARE);
        ObjectNode body = receipt().put("status", "OUTCOME_UNKNOWN");
        response.set("payload", body);
        CONTRACTS.validateResponse(MARKETING, PREPARE, VERSION, response);
        body.put("externalPublishId", "post-1");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, PREPARE, VERSION, response));
        body.remove("externalPublishId");
        response.put("action", REPUBLISH);
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, REPUBLISH, VERSION, response));
    }

    @Test
    void rejectsWrongKindAndEnvelopeFieldsEvenWithOtherwiseValidPayload() {
        ObjectNode request = example("listingRequest"), result = example("listingResult");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(LISTING, READ, VERSION, result));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(LISTING, READ, VERSION, request));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, DRAFT, VERSION, example("humanResume")));
        for (String field : new String[]{"idempotencyKey", "messageId", "payload"}) {
            ObjectNode missing = request.deepCopy();
            missing.remove(field);
            assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(LISTING, READ, VERSION, missing), field);
        }
        request.put("status", "SUCCEEDED");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(LISTING, READ, VERSION, request));
        result.put("schemaVersion", "2.0");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(LISTING, READ, VERSION, result));
    }

    @Test
    void bothTrustedBindingAndEnvelopeMustIdentifySameRegisteredActionVersionAndAgent() {
        ObjectNode request = example("listingRequest"), result = example("listingResult");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, READ, VERSION, request));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(LISTING, READ, VERSION,
                request.deepCopy().put("targetAgent", "another-agent")));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(LISTING, READ, VERSION,
                result.deepCopy().put("sourceAgent", "another-agent")));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(LISTING, READ, VERSION,
                request.deepCopy().put("contractVersion", "1.1")));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(LISTING, READ, "1.1",
                result.deepCopy().put("contractVersion", "1.1")));
        String draftOnly = "listing.candidate.search";
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(LISTING, draftOnly, VERSION,
                request.deepCopy().put("action", draftOnly)));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(LISTING, READ, VERSION,
                result.deepCopy().put("action", draftOnly)));
    }

    @Test
    void repliesAreBoundToOriginalMessageAndWorkflow() {
        ObjectNode sent = example("listingRequest"), reply = example("listingResult");
        CONTRACTS.validateResponse(LISTING, READ, VERSION, sent, reply);
        for (String field : new String[]{"inReplyTo", "workflowId"}) {
            ObjectNode other = reply.deepCopy().put(field, "other");
            assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(LISTING, READ, VERSION, sent, other), field);
        }
    }

    @Test
    void waitsValidateRegisteredViewAndDecisionSubsetForOriginalBusinessAction() {
        ObjectNode wait = example("draftWait");
        payload(wait).putArray("allowedDecisions").add("RETURN_FOR_CHANGES");
        CONTRACTS.validateResponse(MARKETING, DRAFT, VERSION, wait);
        payload(wait).withArray("allowedDecisions").add("PUBLISH");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, DRAFT, VERSION, wait));

        ObjectNode invalidView = example("draftWait");
        ((ObjectNode) invalidView.at("/payload/view/draft")).remove("assetHash");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, DRAFT, VERSION, invalidView));
        ObjectNode wrongParent = example("draftWait").put("action", PREPARE);
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, PREPARE, VERSION, wrongParent));
    }

    @Test
    void humanResumeMustMatchOfferedDecisionAndItsAnswerSchema() {
        ObjectNode wait = example("draftWait"), resume = example("humanResume");
        checkResume(wait, resume);
        ObjectNode approve = resume.deepCopy();
        payload(approve).put("decision", "APPROVE");
        rejectResume(wait, approve); // reason belongs to RETURN_FOR_CHANGES, not APPROVE
        payload(approve).set("answers", object());
        checkResume(wait, approve);
        payload(wait).putArray("allowedDecisions").add("RETURN_FOR_CHANGES");
        rejectResume(wait, approve); // valid registered option, not offered by this wait
        ((ObjectNode) resume.at("/payload/answers")).put("reason", "  ");
        rejectResume(wait, resume);
    }

    @Test
    void humanResumeChecksBoundWaitAndCannotSwitchHumanActionEvenWithinSameDraftAction() {
        ObjectNode wait = example("draftWait"), resume = example("humanResume");
        rejectResume(wait, resume.deepCopy().put("inReplyTo", "other-message"));
        rejectResume(wait, resume.deepCopy().put("workflowId", "other-workflow"));
        ObjectNode stale = resume.deepCopy();
        ((ObjectNode) stale.at("/payload/subject")).put("revision", "3");
        rejectResume(wait, stale);
        ObjectNode anotherChallenge = resume.deepCopy();
        payload(anotherChallenge).put("challengeId", "another-challenge");
        rejectResume(wait, anotherChallenge);
        payload(resume).put("humanAction", "marketing.decide-price-change").put("decision", "KEEP_DRAFT_PRICE").set("answers", object());
        rejectResume(wait, resume);
    }

    @Test
    void domainWaitBindsRegisteredDependencyAndUsesItsRequestSchema() {
        ObjectNode wait = example("listingWait");
        CONTRACTS.validateResponse(MARKETING, DRAFT, VERSION, wait);
        for (String field : new String[]{"action", "targetAgent", "contractVersion"}) {
            ObjectNode wrong = wait.deepCopy();
            payload(wrong).put(field, switch (field) {
                case "action" -> "listing.unknown";
                case "targetAgent" -> "unknown-agent";
                default -> "1.1";
            });
            assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, DRAFT, VERSION, wrong), field);
        }
        // The child is registered and its request is valid, but not as a dependency of publish.prepare.
        ObjectNode otherParent = wait.deepCopy().put("action", PREPARE);
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, PREPARE, VERSION, otherParent));
        payload(wait).set("request", payload(example("listingResult")));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, DRAFT, VERSION, wait));
    }

    @Test
    void domainResumeValidatesDependencyResultOrFailureNotParentActionOrRequestPayload() {
        ObjectNode wait = example("listingWait"), resume = example("domainResume");
        checkResume(wait, resume);
        ObjectNode wrongId = resume.deepCopy();
        payload(wrongId).put("dependencyId", "other-dependency");
        rejectResume(wait, wrongId);
        ObjectNode outcome = (ObjectNode) resume.at("/payload/outcome");
        outcome.set("payload", payload(example("listingRequest")));
        rejectResume(wait, resume);
        outcome.set("payload", approvedDraft());
        rejectResume(wait, resume);
        outcome.set("payload", payload(example("listingFailure")));
        rejectResume(wait, resume);
        outcome.put("status", "FAILED").put("messageId", "listing-read-failed");
        checkResume(wait, resume);
        ((ObjectNode) outcome.get("payload")).remove("recovery");
        rejectResume(wait, resume);
    }

    @Test
    void technicalFailureIsNeitherAnUnavailableListingNorAChannelReceipt() {
        ObjectNode reply = example("listingFailure");
        reply.set("payload", object().put("status", "UNAVAILABLE"));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(LISTING, READ, VERSION, reply));
        reply.put("status", "SUCCEEDED");
        CONTRACTS.validateResponse(LISTING, READ, VERSION, reply);
        payload(reply).put("reason", "Not found");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(LISTING, READ, VERSION, reply));
        reply.put("status", "FAILED");
        reply.set("payload", payload(example("listingFailure")).put("recovery", "RESUME"));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(LISTING, READ, VERSION, reply));
    }

    @Test
    void formatAssertionsApplyToBothEnvelopeAndReferencedPayload() {
        ObjectNode reply = example("listingResult");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(LISTING, READ, VERSION,
                reply.deepCopy().put("sentAt", "2026-11-25")));
        ((ObjectNode) reply.at("/payload/snapshot")).put("observedAt", "not-a-date");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(LISTING, READ, VERSION, reply));
    }

    @Test
    void independentTradeSourceActionDoesNotChangeExistingWorkflowFingerprints() {
        var previous = resource("listing-actions.schema.json");
        var marketing = resource("marketing-actions.schema.json");
        var trade = "listing.marketing.trade-source.check";
        ((ObjectNode) previous.path("x-actions")).remove(trade);
        ((ObjectNode) previous.path("$defs")).remove(List.of("TradeSourceCheckRequest", "TradeSourceCheckResult", "CheckedTradeSource"));
        ((ObjectNode) marketing.path("x-actions")).remove(List.of("marketing.trade-draft.source.read",
                "marketing.trade-draft.pending-review.read", "marketing.trade-draft.pending-image-review.read",
                "marketing.trade-draft.sale-conversions.read", "marketing.trade-draft.sale-showcase.create",
                "marketing.trade-draft.sale-conversion.submit", "marketing.trade-draft.sale-conversion.submit-image",
                "marketing.trade-draft.sale-conversion.submit-image-group",
                "marketing.trade-draft.sale-conversion.decide-image-group",
                "marketing.trade-draft.sale-conversion.decide", "marketing.trade-draft.sale-conversion.return-image",
                "marketing.trade-draft.sale-conversion.confirm-image",
                "marketing.trade-draft.sale-conversions.read-with-pending",
                "marketing.trade-draft.sale-conversions.read-with-group-pending"));
        ((ObjectNode) marketing.path("$defs")).remove(List.of("TradeDraftSourceReadInput", "TradeDraftSourceReadResult",
                "TradeDraftPendingReviewReadResult", "TradeDraftPendingImageReadInput", "TradeDraftPendingImageReadResult",
                "TradeDraftReviewPacketId", "TradeSaleOrigin", "TradeSaleConversionsInput", "TradeSaleConversion",
                "TradeSaleConversionsResult", "SaleShowcaseCommandId", "SaleShowcaseCommand", "SaleShowcaseResult",
                "TradeConversionSubmitCommand", "TradeConversionSubmitResult", "TradeConversionImageSubmitCommand",
                "TradeConversionDecisionCommand", "TradeConversionDecisionResult",
                "TradeConversionImageReturnCommand", "TradeConversionImageReturnResult",
                "TradeConversionImageConfirmCommand", "TradeConversionImageConfirmResult",
                "TradeConversionImageSubmitResult", "TradeConversionSelectedImage", "TradeConversionPendingReference",
                "TradeSaleConversionsPendingItem", "TradeSaleConversionsPendingResult",
                "TradeConversionGroupPendingReference", "TradeSaleConversionsGroupPendingItem",
                "TradeSaleConversionsGroupPendingResult", "TradeConversionGroupSubmitCommand", "TradeConversionGroupSubmitResult",
                "TradeConversionGroupDecisionCommand", "TradeConversionGroupDecisionResult"));
        var legacy = registry(previous, marketing);
        assertEquals(legacy.fingerprint(LISTING, READ, VERSION), CONTRACTS.fingerprint(LISTING, READ, VERSION));
        marketing.path("x-actions").fieldNames().forEachRemaining(action ->
                assertEquals(legacy.fingerprint(MARKETING, action, VERSION), CONTRACTS.fingerprint(MARKETING, action, VERSION), action));
        assertThrows(IllegalArgumentException.class, () -> legacy.fingerprint(LISTING, trade, VERSION));
        assertTrue(CONTRACTS.fingerprint(LISTING, trade, VERSION).matches("[0-9a-f]{64}"));
    }

    @Test
    void caseAlternativesRejectOldCaseAndDuplicateCandidateAtAnyRevision() {
        String action = "listing.marketing.case-alternatives.read";
        var request = example("listingRequest").put("action", action);
        var exact = request.putObject("payload").put("expectedListingVersion", "listing-v1")
                .put("expectedBasisRef", "transfer-completion:" + "a".repeat(64));
        exact.putObject("listingRef").put("sourceSystem", "legacy-local").put("sourceId", "11");
        CONTRACTS.validateRequest(LISTING, action, VERSION, request);
        exact.put("districtCode", "other");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(LISTING, action, VERSION, request));
        exact.remove("districtCode");

        var reply = example("listingResult").put("action", action).put("inReplyTo", request.path("messageId").textValue())
                .put("workflowId", request.path("workflowId").textValue());
        var view = reply.putObject("payload").put("status", "AVAILABLE");
        view.set("case", exact.deepCopy());
        var candidates = view.putArray("items");
        CONTRACTS.validateResponse(LISTING, action, VERSION, request, reply);
        var candidate = candidates.addObject().put("expectedRevision", "listing-v1");
        var ref = candidate.putObject("listingRef").put("sourceSystem", "legacy-local").put("sourceId", "12");
        CONTRACTS.validateResponse(LISTING, action, VERSION, request, reply);
        ref.put("sourceId", "11");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(LISTING, action, VERSION, request, reply));
        ref.put("sourceId", "12");
        candidates.add(candidate.deepCopy().put("expectedRevision", "listing-v2"));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(LISTING, action, VERSION, request, reply));
        candidates.remove(1);
        ((ObjectNode) view.path("case")).put("expectedBasisRef", "transfer-completion:" + "b".repeat(64));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(LISTING, action, VERSION, request, reply));
    }

    @Test
    void explicitConversionSubmitCorrelatesBothRevisionsWithoutReturningApproval() {
        String action = "marketing.trade-draft.sale-conversion.submit";
        var request = example("draftRequest").put("action", action);
        var command = request.putObject("payload").put("originalRunId", "original-work").put("requestId", "submit-selected");
        command.putObject("origin").put("contentId", "mwd-11111111-1111-4111-8111-111111111111")
                .put("revision", 2L).put("contentHash", "a".repeat(64));
        command.putObject("draft").put("draftId", "mtd-22222222-2222-4222-8222-222222222222")
                .put("revision", 1L).put("contentDigest", "b".repeat(64));
        CONTRACTS.validateRequest(MARKETING, action, VERSION, request);
        var result = example("draftWait").put("action", action).put("status", "SUCCEEDED")
                .put("inReplyTo", request.path("messageId").textValue());
        var payload = result.putObject("payload").put("state", "REVIEW_SUBMITTED")
                .put("reviewId", "mtr-33333333-3333-4333-8333-333333333333");
        payload.set("command", command.deepCopy());
        ((ObjectNode) payload.at("/command/origin")).put("revision", 2);
        ((ObjectNode) payload.at("/command/draft")).put("revision", 1);
        CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result);
        ((ObjectNode) payload.at("/command/draft")).put("revision", 2);
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result));
        ((ObjectNode) payload.at("/command/draft")).put("revision", 1);
        payload.put("approvalId", "not-from-submit");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result));
    }

    @Test
    void imageInternalConfirmationRequiresHumanFlagAndExactFrozenPreview() {
        String action = "marketing.trade-draft.sale-conversion.confirm-image";
        var request = example("draftRequest").put("action", action);
        var command = request.putObject("payload").put("originalRunId", "original-work").put("requestId", "confirm-graphic")
                .put("packetId", "mtp-33333333-3333-4333-8333-333333333333")
                .put("previewSha256", "c".repeat(64)).put("humanReviewedDeidentification", true);
        command.putObject("origin").put("contentId", "mwd-11111111-1111-4111-8111-111111111111")
                .put("revision", 2L).put("contentHash", "a".repeat(64));
        command.putObject("draft").put("draftId", "mtd-22222222-2222-4222-8222-222222222222")
                .put("revision", 1L).put("contentDigest", "b".repeat(64));
        CONTRACTS.validateRequest(MARKETING, action, VERSION, request);
        var result = example("draftWait").put("action", action).put("status", "SUCCEEDED")
                .put("inReplyTo", request.path("messageId").textValue());
        var payload = result.putObject("payload").put("confirmationId", "mtv-44444444-4444-4444-8444-444444444444");
        var echo = command.deepCopy();
        payload.set("command", echo);
        CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result);
        echo.put("previewSha256", "d".repeat(64));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result));
        echo.put("previewSha256", "c".repeat(64));
        payload.put("publicationPlan", "not-a-publish-confirmation");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result));
        command.put("humanReviewedDeidentification", false);
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, action, VERSION, request));
    }

    @Test
    void imageReturnReceiptMustMatchFrozenPacketPreviewAndReason() {
        String action = "marketing.trade-draft.sale-conversion.return-image";
        var request = example("draftRequest").put("action", action);
        var command = request.putObject("payload").put("originalRunId", "original-work").put("requestId", "return-graphic")
                .put("packetId", "mtp-33333333-3333-4333-8333-333333333333")
                .put("previewSha256", "c".repeat(64)).put("reason", "ADDRESS_OR_LOCATION");
        command.putObject("origin").put("contentId", "mwd-11111111-1111-4111-8111-111111111111")
                .put("revision", 2L).put("contentHash", "a".repeat(64));
        command.putObject("draft").put("draftId", "mtd-22222222-2222-4222-8222-222222222222")
                .put("revision", 1L).put("contentDigest", "b".repeat(64));
        CONTRACTS.validateRequest(MARKETING, action, VERSION, request);
        var result = example("draftWait").put("action", action).put("status", "SUCCEEDED")
                .put("inReplyTo", request.path("messageId").textValue());
        var payload = result.putObject("payload").put("findingId", "mtf-44444444-4444-4444-8444-444444444444");
        var echo = command.deepCopy();
        payload.set("command", echo);
        ((ObjectNode) echo.path("draft")).put("revision", 1);
        CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result);
        for (var change : java.util.Map.of("packetId", "mtp-55555555-5555-4555-8555-555555555555",
                "previewSha256", "d".repeat(64), "reason", "FACE_OR_CONTACT").entrySet()) {
            echo.put(change.getKey(), change.getValue());
            assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result));
            echo.set(change.getKey(), command.path(change.getKey()));
        }
        command.put("reason", "UNKNOWN_REASON");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, action, VERSION, request));
    }

    @Test
    void conversionDecisionReceiptMustMatchReviewOutcomeAndReturnReason() {
        String action = "marketing.trade-draft.sale-conversion.decide";
        var request = example("draftRequest").put("action", action);
        var command = request.putObject("payload").put("originalRunId", "original-work").put("requestId", "return-selected")
                .put("reviewId", "mtr-33333333-3333-4333-8333-333333333333")
                .put("decision", "REQUEST_CHANGES").put("reason", "请删除可定位信息");
        command.putObject("origin").put("contentId", "mwd-11111111-1111-4111-8111-111111111111")
                .put("revision", 2L).put("contentHash", "a".repeat(64));
        command.putObject("draft").put("draftId", "mtd-22222222-2222-4222-8222-222222222222")
                .put("revision", 1L).put("contentDigest", "b".repeat(64));
        CONTRACTS.validateRequest(MARKETING, action, VERSION, request);
        var result = example("draftWait").put("action", action).put("status", "SUCCEEDED")
                .put("inReplyTo", request.path("messageId").textValue());
        var payload = result.putObject("payload").put("decisionId", "mrc-44444444-4444-4444-8444-444444444444");
        var echo = command.deepCopy();
        ((ObjectNode) echo.path("draft")).put("revision", 1);
        payload.set("command", echo);
        CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result);
        echo.put("reason", "不同意见");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result));
        echo.put("reason", command.path("reason").textValue()).put("reviewId", "mtr-55555555-5555-4555-8555-555555555555");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result));
        echo.put("reviewId", command.path("reviewId").textValue()).put("decision", "APPROVE_INTERNAL").remove("reason");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result));
        command.remove("reason");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, action, VERSION, request));
    }

    @Test
    void selectedConversionImageReceiptCannotChangeImageOrPreview() {
        String action = "marketing.trade-draft.sale-conversion.submit-image";
        var request = example("draftRequest").put("action", action);
        var command = request.putObject("payload").put("originalRunId", "original-work").put("requestId", "submit-graphic");
        command.putObject("origin").put("contentId", "mwd-11111111-1111-4111-8111-111111111111")
                .put("revision", 1L).put("contentHash", "a".repeat(64));
        command.putObject("draft").put("draftId", "mtd-22222222-2222-4222-8222-222222222222")
                .put("revision", 1L).put("contentDigest", "b".repeat(64));
        command.putObject("image").put("candidateId", "mti-33333333-3333-4333-8333-333333333333")
                .put("imageUuid", "44444444-4444-4444-8444-444444444444").put("imageVersion", 1L)
                .put("imageHash", "c".repeat(64)).put("previewSha256", "d".repeat(64));
        CONTRACTS.validateRequest(MARKETING, action, VERSION, request);
        var result = example("draftWait").put("action", action).put("status", "SUCCEEDED")
                .put("inReplyTo", request.path("messageId").textValue());
        var payload = result.putObject("payload").put("state", "IMAGE_REVIEW_SUBMITTED")
                .put("packetId", "mtp-55555555-5555-4555-8555-555555555555");
        payload.set("command", command.deepCopy());
        var image = (ObjectNode) payload.at("/command/image");
        image.put("imageVersion", 1);
        CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result);
        image.put("imageVersion", 2);
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result));
        image.put("imageVersion", 1).put("previewSha256", "e".repeat(64));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result));
    }

    @Test
    void groupSubmitRequiresExplicitConfirmationAndReturnsOnlySameFrozenGroup() {
        String action = "marketing.trade-draft.sale-conversion.submit-image-group";
        var request = example("draftRequest").put("action", action);
        var command = request.putObject("payload").put("originalRunId", "original-work").put("requestId", "submit-group");
        command.putObject("origin").put("contentId", "mwd-11111111-1111-4111-8111-111111111111")
                .put("revision", 2L).put("contentHash", "a".repeat(64));
        command.putObject("draft").put("draftId", "mtd-22222222-2222-4222-8222-222222222222")
                .put("revision", 1L).put("contentDigest", "b".repeat(64));
        command.putObject("group").put("groupId", "mtg-33333333-3333-4333-8333-333333333333")
                .put("groupHash", "c".repeat(64));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, action, VERSION, request));
        command.put("confirmSubmit", "true");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, action, VERSION, request));
        command.put("confirmSubmit", true);
        CONTRACTS.validateRequest(MARKETING, action, VERSION, request);
        var reply = example("draftWait").put("action", action).put("status", "SUCCEEDED")
                .put("inReplyTo", request.path("messageId").textValue());
        var payload = reply.putObject("payload").put("state", "SUBMITTED_AWAITING_REVIEW_ROUTING")
                .put("submissionId", "mgs-44444444-4444-4444-8444-444444444444");
        payload.set("command", command.deepCopy());
        CONTRACTS.validateResponse(MARKETING, action, VERSION, request, reply);
        ((ObjectNode) payload.at("/command/group")).put("groupHash", "f".repeat(64));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, reply));
        payload.set("command", command.deepCopy());
        payload.put("approvalId", "invalid-extra-field");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, reply));
    }

    @Test
    void groupDecisionBindsOrderedEvidenceAndCannotSwapOutcomeOrReason() {
        String action = "marketing.trade-draft.sale-conversion.decide-image-group";
        var request = example("draftRequest").put("action", action);
        var command = request.putObject("payload").put("originalRunId", "original-work").put("requestId", "review-group");
        command.putObject("origin").put("contentId", "mwd-11111111-1111-4111-8111-111111111111")
                .put("revision", 2L).put("contentHash", "a".repeat(64));
        command.putObject("draft").put("draftId", "mtd-22222222-2222-4222-8222-222222222222")
                .put("revision", 1L).put("contentDigest", "b".repeat(64));
        command.putObject("group").put("groupId", "mtg-33333333-3333-4333-8333-333333333333").put("groupHash", "c".repeat(64))
                .put("submissionId", "mgs-44444444-4444-4444-8444-444444444444")
                .putArray("previewSha256").add("d".repeat(64)).add("e".repeat(64));
        command.put("decision", "CONFIRM_INTERNAL").put("confirmDecision", true);
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, action, VERSION, request));
        command.put("humanReviewedDeidentification", true);
        CONTRACTS.validateRequest(MARKETING, action, VERSION, request);
        var reply = example("draftWait").put("action", action).put("status", "SUCCEEDED")
                .put("inReplyTo", request.path("messageId").textValue());
        var payload = reply.putObject("payload").put("state", "INTERNAL_DEIDENTIFICATION_CONFIRMED")
                .put("decisionId", "mgc-55555555-5555-4555-8555-555555555555");
        payload.set("command", command.deepCopy());
        CONTRACTS.validateResponse(MARKETING, action, VERSION, request, reply);
        ((ObjectNode) payload.at("/command/group")).putArray("previewSha256").add("e".repeat(64)).add("d".repeat(64));
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, reply));
        command.put("decision", "REQUEST_CHANGES").remove("humanReviewedDeidentification");
        command.put("reason", "COMBINED_IDENTIFICATION_RISK");
        CONTRACTS.validateRequest(MARKETING, action, VERSION, request);
        payload.set("command", command.deepCopy());
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, reply));
        payload.put("state", "INTERNAL_DEIDENTIFICATION_CHANGES_REQUESTED")
                .put("decisionId", "mgf-66666666-6666-4666-8666-666666666666");
        CONTRACTS.validateResponse(MARKETING, action, VERSION, request, reply);
        ((ObjectNode) payload.path("command")).put("reason", "FACE_OR_CONTACT");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, reply));
    }

    @Test
    void unifiedPendingProjectionCannotPromoteClosedTextReviewOrDuplicateImages() {
        String action = "marketing.trade-draft.sale-conversions.read-with-pending";
        var request = example("draftRequest").put("action", action);
        var input = request.putObject("payload").put("page", 1).put("pageSize", 2);
        input.putObject("origin").put("contentId", "mwd-11111111-1111-4111-8111-111111111111")
                .put("revision", 1L).put("contentHash", "a".repeat(64));
        var result = example("draftWait").put("action", action).put("status", "SUCCEEDED")
                .put("inReplyTo", request.path("messageId").textValue());
        var payload = result.putObject("payload").put("page", 1).put("pageSize", 2)
                .put("hasMore", false).put("sourceCurrent", true);
        payload.set("origin", input.path("origin").deepCopy());
        var item = payload.putArray("items").addObject();
        var conversion = item.putObject("conversion").put("draftId", "mtd-22222222-2222-4222-8222-222222222222")
                .put("revision", 1).put("contentDigest", "b".repeat(64)).put("marketingUse", "SHOWCASE")
                .put("status", "PENDING_REVIEW").put("tradeReviewId", "mtr-33333333-3333-4333-8333-333333333333");
        var queue = item.putArray("pendingReviews");
        queue.addObject().put("kind", "TEXT_REVIEW").set("reviewId", conversion.path("tradeReviewId"));
        queue.addObject().put("kind", "IMAGE_DEIDENTIFICATION_REVIEW").put("packetId", "mtp-44444444-4444-4444-8444-444444444444");
        CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result);
        conversion.put("status", "REQUEST_CHANGES");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result));
        queue.remove(0);
        queue.addObject().put("kind", "IMAGE_DEIDENTIFICATION_REVIEW").put("packetId", "mtp-55555555-5555-4555-8555-555555555555");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result));

        queue.removeAll();
        var group = queue.addObject().put("kind", "IMAGE_GROUP_DEIDENTIFICATION_REVIEW")
                .put("submissionId", "mgs-55555555-5555-4555-8555-555555555555")
                .put("groupId", "mtg-66666666-6666-4666-8666-666666666666").put("groupHash", "c".repeat(64));
        conversion.put("status", "DRAFT").put("marketingUse", "COMPLETED_CASE").remove("tradeReviewId");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result));
        String groupAction = "marketing.trade-draft.sale-conversions.read-with-group-pending";
        request.put("action", groupAction);
        result.put("action", groupAction);
        CONTRACTS.validateRequest(MARKETING, groupAction, VERSION, request);
        CONTRACTS.validateResponse(MARKETING, groupAction, VERSION, request, result);

        conversion.put("marketingUse", "SHOWCASE");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, groupAction, VERSION, request, result));
        conversion.put("marketingUse", "COMPLETED_CASE");
        group.put("publishable", true);
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, groupAction, VERSION, request, result));
        group.remove("publishable");
        queue.addObject().put("kind", "IMAGE_DEIDENTIFICATION_REVIEW").put("packetId", "mtp-55555555-5555-4555-8555-555555555555");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, groupAction, VERSION, request, result));
    }

    @Test
    void explicitShowcaseWriteCorrelatesOriginalWorkAndCannotReturnApproval() {
        String action = "marketing.trade-draft.sale-showcase.create";
        var request = example("draftRequest").put("action", action);
        var command = request.putObject("payload").put("originalRunId", "original-work").put("requestId", "choose-showcase");
        command.putObject("origin").put("contentId", "mwd-11111111-1111-4111-8111-111111111111")
                .put("revision", 2L).put("contentHash", "a".repeat(64));
        CONTRACTS.validateRequest(MARKETING, action, VERSION, request);
        var reply = example("draftWait").put("action", action).put("status", "SUCCEEDED")
                .put("inReplyTo", request.path("messageId").textValue());
        var payload = reply.putObject("payload").put("state", "SHOWCASE_DRAFT_SAVED");
        payload.set("command", command.deepCopy());
        ((ObjectNode) payload.at("/command/origin")).put("revision", 2);
        payload.putObject("draft").put("draftId", "mtd-22222222-2222-4222-8222-222222222222")
                .put("revision", 1).put("contentDigest", "b".repeat(64));
        CONTRACTS.validateResponse(MARKETING, action, VERSION, request, reply);
        ((ObjectNode) payload.at("/command/origin")).put("revision", 3);
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, reply));
        ((ObjectNode) payload.at("/command/origin")).put("revision", 2);
        ((ObjectNode) payload.path("command")).put("originalRunId", "other-work");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, reply));
        payload.set("command", command.deepCopy());
        payload.put("approvalId", "inherited");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, reply));
        payload.remove("approvalId");
        payload.remove("draft");
        payload.put("state", "NO_SHOWCASE");
        CONTRACTS.validateResponse(MARKETING, action, VERSION, request, reply);
        command.put("body", "仍可售");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(MARKETING, action, VERSION, request));
    }

    @Test
    void pendingReviewIsCorrelatedAndCannotCarryPrivateDecisionOrUnrelatedTask() {
        String action = "marketing.trade-draft.pending-review.read";
        var request = example("draftRequest").put("action", action);
        var subject = request.putObject("payload").put("draftId", "mtd-11111111-1111-4111-8111-111111111111")
                .put("revision", 2).put("contentDigest", "a".repeat(64));
        CONTRACTS.validateRequest(MARKETING, action, VERSION, request);
        var result = example("draftWait").put("action", action).put("status", "SUCCEEDED")
                .put("inReplyTo", request.path("messageId").textValue());
        var view = result.putObject("payload").put("state", "PENDING_REVIEW")
                .put("reviewId", "mtr-11111111-1111-4111-8111-111111111111");
        view.set("draft", subject.deepCopy());
        CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result);
        for (var invalid : List.of(view.deepCopy().put("state", "NO_PENDING_REVIEW"),
                view.deepCopy().put("reason", "private"), view.deepCopy().put("runId", "some-original-work"),
                view.deepCopy().without("reviewId"), view.deepCopy().set("draft", subject.deepCopy().put("revision", 3)))) {
            assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION,
                    request, result.deepCopy().set("payload", invalid)));
        }
        view.put("state", "NO_PENDING_REVIEW").remove("reviewId");
        CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result);
    }

    @Test
    void imagePendingReadRequiresExactPacketAndReturnsNoImageOrDecisionData() {
        String action = "marketing.trade-draft.pending-image-review.read";
        var request = example("draftRequest").put("action", action);
        var subject = object().put("draftId", "mtd-11111111-1111-4111-8111-111111111111")
                .put("revision", 2).put("contentDigest", "a".repeat(64));
        String packet = "mtp-11111111-1111-4111-8111-111111111111";
        request.set("payload", subject.deepCopy().put("packetId", packet).put("previewSha256", "b".repeat(64)));
        CONTRACTS.validateRequest(MARKETING, action, VERSION, request);
        var result = example("draftWait").put("action", action).put("status", "SUCCEEDED")
                .put("inReplyTo", request.path("messageId").textValue());
        var view = result.putObject("payload").put("state", "PENDING_DEIDENTIFICATION_REVIEW").put("packetId", packet);
        view.set("draft", subject);
        CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result);
        for (var bad : List.of(view.deepCopy().put("packetId", "mtp-22222222-2222-4222-8222-222222222222"),
                view.deepCopy().put("previewUrl", "unused"), view.deepCopy().put("reason", "private"),
                view.deepCopy().put("state", "NO_PENDING_IMAGE_REVIEW"))) {
            assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION,
                    request, result.deepCopy().set("payload", bad)));
        }
        view.put("state", "NO_PENDING_IMAGE_REVIEW").remove("packetId");
        CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result);
    }

    @Test
    void conversionResultCannotSubstituteOriginalOrReturnOldApprovalAsCurrent() {
        String action = "marketing.trade-draft.sale-conversions.read";
        var request = example("draftRequest").put("action", action);
        request.putObject("payload").put("page", 1).put("pageSize", 1).putObject("origin")
                .put("contentId", "mwd-11111111-1111-4111-8111-111111111111").put("revision", 2).put("contentHash", "a".repeat(64));
        var result = example("draftWait").put("action", action).put("status", "SUCCEEDED")
                .put("inReplyTo", request.path("messageId").textValue());
        var payload = result.putObject("payload").put("page", 1).put("pageSize", 1).put("hasMore", false).put("sourceCurrent", false);
        payload.set("origin", request.at("/payload/origin").deepCopy());
        var item = payload.putArray("items").addObject().put("draftId", "mtd-11111111-1111-4111-8111-111111111111")
                .put("revision", 3).put("contentDigest", "b".repeat(64)).put("marketingUse", "COMPLETED_CASE").put("status", "DRAFT");
        item.putObject("previousReview").put("revision", 2).put("status", "APPROVE_INTERNAL");
        CONTRACTS.validateRequest(MARKETING, action, VERSION, request);
        CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result);
        item.put("tradeReviewId", "mtr-11111111-1111-4111-8111-111111111111");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result));
        item.remove("tradeReviewId");
        ((ObjectNode) payload.path("origin")).put("revision", 1);
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result));
        ((ObjectNode) payload.path("origin")).put("revision", 2);
        payload.put("page", 2);
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateResponse(MARKETING, action, VERSION, request, result));
    }

    @Test
    void requestEvolutionChangesValidationAndActionFingerprint() {
        ObjectNode listing = resource("listing-actions.schema.json");
        ((ObjectNode) listing.at("/$defs/SnapshotReadRequest/properties/purpose")).withArray("enum").add("READ_AUDIT");
        WorkflowContractRegistry changed = registry(listing, resource("marketing-actions.schema.json"));
        ObjectNode request = example("listingRequest");
        payload(request).put("purpose", "READ_AUDIT");
        assertThrows(IllegalArgumentException.class, () -> CONTRACTS.validateRequest(LISTING, READ, VERSION, request));
        changed.validateRequest(LISTING, READ, VERSION, request);
        assertNotEquals(CONTRACTS.fingerprint(LISTING, READ, VERSION), changed.fingerprint(LISTING, READ, VERSION));
    }

    @Test
    void outputEvolutionFollowsTransitiveAndCrossDocumentRefsWithoutAnyInputChange() {
        ObjectNode listing = resource("listing-actions.schema.json"), marketing = resource("marketing-actions.schema.json");
        // Valid managed-document reference reached only through result -> snapshot -> facts -> title.
        ((ObjectNode) listing.at("/$defs/PublicMarketingFacts/properties")).set("title",
                object().put("$ref", marketing.get("$id").asText() + "#/$defs/Id"));
        WorkflowContractRegistry before = registry(listing, marketing);
        ObjectNode evolvedMarketing = marketing.deepCopy();
        ((ObjectNode) evolvedMarketing.at("/$defs/Id")).put("maxLength", 4);
        WorkflowContractRegistry after = registry(listing, evolvedMarketing);
        for (WorkflowContractRegistry version : new WorkflowContractRegistry[]{before, after}) {
            version.validateRequest(LISTING, READ, VERSION, example("listingRequest"));
        }
        ObjectNode result = example("listingResult");
        before.validateResponse(LISTING, READ, VERSION, result);
        assertThrows(IllegalArgumentException.class, () -> after.validateResponse(LISTING, READ, VERSION, result));
        assertNotEquals(before.fingerprint(LISTING, READ, VERSION), after.fingerprint(LISTING, READ, VERSION));
    }

    @Test
    void unreachableDraftDefinitionNeitherChangesFingerprintNorRegistersANewAction() {
        ObjectNode listing = resource("listing-actions.schema.json");
        ((ObjectNode) listing.at("/$defs/DraftCandidateSearchInput/properties/pageSize")).put("maximum", 2);
        WorkflowContractRegistry changed = registry(listing, resource("marketing-actions.schema.json"));
        assertEquals(CONTRACTS.fingerprint(LISTING, READ, VERSION), changed.fingerprint(LISTING, READ, VERSION));
        ObjectNode candidateQuery = example("listingRequest");
        candidateQuery.set("payload", object().put("pageSize", 2));
        assertThrows(IllegalArgumentException.class, () -> changed.validateRequest(LISTING, READ, VERSION, candidateQuery));
        String draftAction = "listing.candidate.search";
        candidateQuery.put("action", draftAction);
        assertThrows(IllegalArgumentException.class, () -> changed.validateRequest(LISTING, draftAction, VERSION, candidateQuery));
        assertThrows(IllegalArgumentException.class, () -> changed.fingerprint(LISTING, draftAction, VERSION));
    }

    @Test
    void rejectsUnknownReferencesIncludingAnOtherwiseReadableLocalSchema(@TempDir Path directory) throws IOException {
        Path foreign = Files.writeString(directory.resolve("foreign.json"), "{\"$defs\":{\"Title\":{\"type\":\"string\"}}}");
        for (String ref : new String[]{foreign.toUri() + "#/$defs/Title", "urn:test:absent:1.0#/$defs/Title", "#/$defs/Absent"}) {
            ObjectNode listing = resource("listing-actions.schema.json");
            ((ObjectNode) listing.at("/$defs/PublicMarketingFacts/properties")).set("title", object().put("$ref", ref));
            assertThrows(IllegalArgumentException.class, () -> registry(listing, resource("marketing-actions.schema.json")), ref);
        }
    }

    private static WorkflowContractRegistry registry(ObjectNode listing, ObjectNode marketing) {
        return new WorkflowContractRegistry(resource("a2a-workflow.schema.json"), listing, marketing);
    }

    private static ObjectNode example(String name) {
        JsonNode node = EXAMPLES.required(name);
        return ((ObjectNode) node).deepCopy();
    }

    private static ObjectNode resource(String name) {
        try (InputStream in = A2aWorkflowContractTest.class.getResourceAsStream(ROOT + name)) {
            if (in == null) throw new AssertionError("Missing classpath resource: " + ROOT + name);
            return (ObjectNode) JSON.readTree(in);
        } catch (IOException ex) {
            throw new AssertionError("Invalid classpath resource: " + name, ex);
        }
    }

    private static ObjectNode payload(ObjectNode message) {
        return (ObjectNode) message.required("payload");
    }

    private static ObjectNode object() {
        return JSON.createObjectNode();
    }

    private static ObjectNode approvedDraft() {
        ObjectNode body = object().put("approvalId", "approval-21").put("approvedAt", "2026-11-25T11:00:00Z");
        body.set("draft", example("draftWait").at("/payload/view/draft"));
        return body;
    }

    private static ObjectNode receipt() {
        ObjectNode body = object().put("receiptId", "receipt-1").put("attemptId", "attempt-1").put("attemptVersion", 1)
                .put("status", "SUCCEEDED").put("recordedAt", "2026-11-25T12:00:00Z");
        body.set("plan", object().put("planId", "plan-21").put("planVersion", 1).put("snapshotHash", "4".repeat(64)));
        return body;
    }

    private static ObjectNode correction() {
        ObjectNode body = object().put("correctionId", "correction-1").put("attemptId", "attempt-1").put("attemptVersion", 2)
                .put("previousStatus", "OUTCOME_UNKNOWN").put("decision", "NOT_PUBLISHED").put("reason", "Not published")
                .put("operatorUserId", "handler-1").put("recordedAt", "2026-11-25T12:10:00Z");
        body.set("plan", receipt().get("plan"));
        return body;
    }

    private static void checkResume(ObjectNode wait, ObjectNode resume) {
        CONTRACTS.validateResume(MARKETING, DRAFT, VERSION, wait, resume);
    }

    private static void rejectResume(ObjectNode wait, ObjectNode resume) {
        assertThrows(IllegalArgumentException.class, () -> checkResume(wait, resume));
    }
}
