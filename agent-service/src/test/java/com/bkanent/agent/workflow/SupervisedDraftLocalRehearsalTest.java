package com.bkanent.agent.workflow;

import com.bkanent.agent.authorization.LocalDraftBoundAuthorization;
import com.bkanent.agent.client.SupervisedWorkflowTransport;
import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.agent.orchestration.OrchestrationStore;
import com.bkanent.agent.stream.SessionStreamService;
import com.bkanent.common.a2a.A2aBeaconAuthentication;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSnapshot;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthzResponse;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.AuthzTransportHeaders;
import com.bkanent.common.authz.AuthzWireCodec;
import com.bkanent.common.authz.RequestBinding;
import com.bkanent.common.agent.SessionStreamEvent;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.rocketmq.client.consumer.DefaultMQPullConsumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.util.stream.StreamSupport;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static com.bkanent.agent.authorization.LocalDraftBoundAuthorization.ACTOR;
import static com.bkanent.agent.authorization.LocalDraftBoundAuthorization.AUTH_KEY_ID;
import static com.bkanent.agent.authorization.LocalDraftBoundAuthorization.CALLER;
import static com.bkanent.agent.authorization.LocalDraftBoundAuthorization.CALLER_KEY_ID;
import static com.bkanent.agent.authorization.LocalDraftBoundAuthorization.SESSION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Opt-in rehearsal. Run from the repository root with a new rehearsal ID for each attempt:
 * <pre>
 * mvn -gs .mvn-settings.xml -s .mvn-settings.xml -pl listing-master-service,marketing-content-service -am test -Dtest=LocalDraftProviderClasspathTest -Dsurefire.failIfNoSpecifiedTests=false -DlocalDraftRehearsalId=section3
 * mvn -gs .mvn-settings.xml -s .mvn-settings.xml -pl agent-service -am test -Dtest=SupervisedDraftLocalRehearsalTest -Dsurefire.failIfNoSpecifiedTests=false -DlocalDraftRehearsalId=section3
 * </pre>
 * Starts at an already-bound Supervisor command (not Supervisor HTTP/Auth). Both providers use the real
 * signed SDK ingress and official executors behind a tiny HTTPS-to-MockMvc adapter, not their full Boot stack.
 * No service discovery, application credentials, external database, browser or publish channel are used.
 */
@EnabledIfSystemProperty(named = "localDraftRehearsalId", matches = "[A-Za-z0-9_-]{1,50}")
public class SupervisedDraftLocalRehearsalTest {
    @Test
    @Timeout(value = 180, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void realSignedListingAndMarketingRoundTrip() throws Exception {
        String id = System.getProperty("localDraftRehearsalId");
        try (var processes = new LocalDraftProcesses()) {
            processes.createTls();
            var keygen = KeyPairGenerator.getInstance("Ed25519");
            processes.keys(keygen.generateKeyPair(), keygen.generateKeyPair());
            boolean journey = Boolean.getBoolean("localListingJourney");
            String listing = journey ? "listing-journey" : "listing";
            boolean mq = Boolean.getBoolean("localListingJourneyMq");
            boolean loseAck = Boolean.getBoolean("localListingJourneyMqLostAck");
            if (loseAck && !mq) throw new IllegalArgumentException("丢回执联验必须使用隔离 MQ");
            if (mq && !journey) throw new IllegalArgumentException("MQ 联验必须使用同一房源链路");
            String marketing = mq ? "marketing-journey-mq" : journey ? "marketing-journey" : "marketing";
            if (mq) {
                String namesrv = System.getProperty("publicationMqTestNamesrv", "");
                String topic = System.getProperty("localPublicationMqTestTopic", "");
                if (!namesrv.matches("127[.]0[.]0[.]1:[0-9]{4,5}")
                        || !topic.matches("bk-marketing-publication-it-[A-Za-z0-9_-]{1,65}")) {
                    throw new IllegalArgumentException("需使用隔离回环 MQ 及独占测试主题");
                }
                Files.writeString(processes.directory.resolve("mq-namesrv"), namesrv);
                Files.writeString(processes.directory.resolve("mq-topic"), topic);
                if (loseAck) Files.createFile(processes.directory.resolve("mq-drop-ack"));
            }
            processes.provider(listing, "listing-master-service", id);
            processes.provider(marketing, "marketing-content-service", id);
            var agent = processes.runAgent(Rehearsal.class.getName(), listing, marketing,
                    processes.migration("20261204_supervised_publication_workflow.sql").toString());
            boolean completed = agent.waitFor(80, TimeUnit.SECONDS);
            assertThat(completed && agent.exitValue() == 0).withFailMessage(
                    "Fixture failed (%s). Agent:%n%s%nListing:%n%s%nMarketing:%n%s",
                    completed ? "exit " + agent.exitValue() : "timeout", processes.log("agent"),
                    processes.log(listing), processes.log(marketing)).isTrue();
            if (journey) {
                assertThat(processes.log("agent")).contains("GENERATED_MARKETING_COPY_EXPLICIT_REVIEW_OK",
                        "SIGNED_INFLIGHT_IMAGE_APPROVAL_REJECTS_OLD_CALLBACK_OK");
                System.out.println("GENERATED_MARKETING_COPY_EXPLICIT_REVIEW_OK");
                System.out.println("SIGNED_INFLIGHT_IMAGE_APPROVAL_REJECTS_OLD_CALLBACK_OK");
            }
            if (!journey) {
                assertThat(processes.log("agent")).contains("SIGNED_DRAFT_APPROVAL_GUARDS_OK",
                        "SIGNED_MANUAL_DRAFT_REFRESH_AND_SUBMIT_OK");
                System.out.println("SIGNED_MANUAL_DRAFT_REFRESH_AND_SUBMIT_OK");
                System.out.println("SIGNED_DRAFT_APPROVAL_GUARDS_OK");
            }
            if (mq) {
                String marker = loseAck ? "LISTING_MARKETING_ROCKETMQ_HTTP_UNKNOWN_OK" : "LISTING_MARKETING_ROCKETMQ_JOURNEY_OK";
                assertThat(processes.log("agent")).contains(marker);
                System.out.println(marker);
            }
            for (String provider : List.of(listing, marketing)) {
                assertThat(processes.directory.resolve(provider).resolve("error")).doesNotExist();
            }
        }
    }

    /** New JVM so TLS trust and direct endpoint selection never affect the suite's shared JVM. */
    public static final class Rehearsal {
        private final ObjectMapper json = new ObjectMapper();
        private final List<SessionStreamEvent> events = new ArrayList<>();
        private final Path listing;
        private final Path marketing;
        private final LocalDraftBoundAuthorization authorization;
        private final SupervisedWorkflowTransport transport;
        private final KeyPair authority;
        private Runnable afterInFlightListingRead;
        private JdbcTemplate jdbc;
        private SupervisedDraftStore store;
        private OrchestrationStore canonical;

        private Rehearsal(Path work, String listingProvider, String marketingProvider) throws Exception {
            listing = work.resolve(listingProvider);
            marketing = work.resolve(marketingProvider);
            String listingEndpoint = LocalDraftProcesses.endpoint(listing);
            String marketingEndpoint = LocalDraftProcesses.endpoint(marketing);
            System.setProperty("javax.net.ssl.trustStore", work.resolve("trust.p12").toString());
            System.setProperty("javax.net.ssl.trustStorePassword",
                    java.util.Objects.requireNonNull(System.getenv("LOCAL_DRAFT_TLS_SECRET")));
            System.setProperty("javax.net.ssl.trustStoreType", "PKCS12");
            var authPublic = Files.readString(work.resolve("authority.pub"));
            authority = new KeyPair(ServiceIdentityCrypto.decodePublicKey(authPublic),
                    ServiceIdentityCrypto.loadPrivateKey(work.resolve("authority.pem")));
            authorization = new LocalDraftBoundAuthorization(authority);
            var properties = new AgentAuthorizationProperties();
            properties.setEnabled(true);
            properties.setKeyId(CALLER_KEY_ID);
            properties.setPrivateKeyPath(work.resolve("caller.pem").toString());
            properties.setPublicKey(Files.readString(work.resolve("caller.pub")));
            properties.setAuthorityPublicKeys(Map.of(AUTH_KEY_ID, authPublic));
            properties.validate();
            var environment = new StandardEnvironment();
            environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
            transport = new SupervisedWorkflowTransport(json, properties, new A2aBeaconAuthentication(environment),
                    listingEndpoint, marketingEndpoint) {
                @Override
                public JsonNode exchange(String target, String operation, String task, String context, JsonNode envelope) {
                    JsonNode reply = super.exchange(target, operation, task, context, envelope);
                    if (afterInFlightListingRead != null && "listing-agent".equals(target)
                            && "registered-listing-inflight-review".equals(envelope.path("workflowId").asText())
                            && "MARKETING_DRAFT_CONFIRM".equals(envelope.at("/payload/purpose").asText())) {
                        // 等真实房源结果已返回，先发布新版，再放行原结果到 Supervisor 和营销回调。
                        assertThat(reply.path("status").asText()).isEqualTo("SUCCEEDED");
                        assertThat(reply.at("/payload/status").asText()).isEqualTo("AVAILABLE");
                        var upgrade = afterInFlightListingRead;
                        afterInFlightListingRead = null;
                        upgrade.run();
                    }
                    return reply;
                }
            };
            assertThat(transport.configured()).isTrue();
        }

        public static void main(String[] arguments) throws Exception {
            if (arguments.length != 4) throw new IllegalArgumentException("Expected rehearsal directory, providers and migration");
            var rehearsal = new Rehearsal(Path.of(arguments[0]), arguments[1], arguments[2]);
            var db = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                    .addScript("classpath:workflow/supervised-draft-fixture.sql").build();
            try {
                rehearsal.jdbc = new JdbcTemplate(db);
                rehearsal.store = new SupervisedDraftStore(rehearsal.jdbc, rehearsal.json, new DataSourceTransactionManager(db));
                rehearsal.canonical = new OrchestrationStore(rehearsal.jdbc, rehearsal.json);
                if ("listing-journey".equals(arguments[1])) {
                    rehearsal.registeredListingPriceCorrectionFlowsToMarketingApproval();
                    rehearsal.publishApprovedImageDraft(Path.of(arguments[3]));
                    rehearsal.candidateNoLongerUsableAfterDelist();
                } else {
                    rehearsal.committedResponseLossIsRecoverable();
                    rehearsal.saveSubmitRepriceTwiceAndApprove();
                    rehearsal.returnReasonSurvivesPullAndNewRevision();
                    rehearsal.studioReconnectUsesPersistedEvents(Path.of(arguments[3])
                            .resolveSibling("20261013_mysql_init_bootstrap.sql"));
                    rehearsal.expiredStudioApprovalCannotRestartTheOriginalTask(Path.of(arguments[3])
                            .resolveSibling("20261013_mysql_init_bootstrap.sql"));
                    // 该用例保留一个待办用于回读，放在要求待办列表清空的用例之后。
                    rehearsal.manualStudioSaveRefreshAndSubmitCurrentRevision();
                }
            } finally {
                db.shutdown();
            }
        }

        private void registeredListingPriceCorrectionFlowsToMarketingApproval() throws Exception {
            String run = "registered-listing-draft";
            String listingId = Files.readString(listing.resolve("listing-id"));
            var coordinator = coordinator();
            var candidate = candidatePage("candidate-before-save.json").at("/items/0");
            assertThat(candidate.path("listingStatus").asText()).isEqualTo("ON_SALE");
            var create = saveCandidate(candidate);
            assertThat(create.at("/listingRef/sourceId").asText()).isEqualTo(listingId);
            var saved = command(coordinator, run, "save-registered", create);
            assertThat(saved.path("status").asText()).isEqualTo("SAVED");
            var draft = saved.path("draft");
            assertThat(draft.at("/listingSnapshot/listingRef/sourceId").asText()).isEqualTo(listingId);
            assertThat(new java.math.BigDecimal(draft.at("/listingSnapshot/askingPrice/amount").asText())).isEqualByComparingTo("3202500.00");

            var waiting = command(coordinator, run, "submit-registered", submit(draft));
            var firstReview = approval(coordinator, run, waiting);
            assertStudioReview(coordinator, run, firstReview);
            Files.createFile(listing.resolve("reprice-through-http"));
            var reprice = command(coordinator, run, "approve-prior-price", decision(firstReview, "APPROVE"));
            var priceReview = approval(coordinator, run, reprice);
            assertThat(priceReview.path("humanAction").asText()).isEqualTo("marketing.resolve-draft-price");
            assertThat(new java.math.BigDecimal(priceReview.at("/view/draftPrice/amount").asText())).isEqualByComparingTo("3202500.00");
            assertThat(priceReview.at("/view/currentListingSnapshot/askingPrice/amount").asText()).isEqualTo("3302500.23");
            assertThat(priceReview.at("/view/currentListingSnapshot/listingRef/sourceId").asText()).isEqualTo(listingId);
            assertThat(value(marketing, "approval")).isZero();
            var retain = decision(priceReview, "KEEP_DRAFT_PRICE");
            var approved = command(coordinator, run, "retain-noticed-price", retain);
            assertThat(approved.path("status").asText()).isEqualTo("APPROVED");
            assertThat(approved.path("draft")).isEqualTo(draft);

            var reopened = coordinator();
            try (var ignored = authorization.open(run, "refresh-run", canonical.hash(canonical.json("fixture run read")))) {
                var http = new LocalStudioWorkflowHttp(json, reopened, null);
                var read = http.read(LocalStudioWorkflowHttp.DRAFT + "/" + run, 200, true);
                assertThat(read.path("status")).isEqualTo(approved.path("status"));
                assertThat(read.path("draft")).isEqualTo(approved.path("draft"));
                assertThat(http.read(LocalStudioWorkflowHttp.APPROVALS, 200, true).path("items")).isEmpty();
                http.read(LocalStudioWorkflowHttp.APPROVALS + "/" + firstReview.path("approvalId").asText(), 404, true);
            }
            assertThat(command(reopened, run, "retain-noticed-price", retain)).isEqualTo(approved);
            assertThat(value(marketing, "approval")).isOne();
            assertThat(value(marketing, "revision")).isOne();
            var audit = approvalEvidence(firstReview.path("approvalId").asText());
            assertThat(audit.path("contentId")).isEqualTo(draft.at("/ref/contentId"));
            assertThat(audit.at("/listingSnapshot/listingId").asText()).isEqualTo(listingId);
            assertThat(audit.at("/listingSnapshot/askingPriceYuan").asText()).isEqualTo("3302500.23");
            var history = evidence(listing);
            assertThat(history.path("listingId").asText()).isEqualTo(listingId);
            assertThat(history.path("prices").valueStream().map(JsonNode::asText).toList()).containsExactly("3202500.00", "3302500.23");
            assertThat(history.path("statuses").valueStream().map(JsonNode::asText).toList()).containsExactly("PENDING_REVIEW", "ON_SALE");
            assertThat(history.path("approvedApplications").asInt()).isOne();
            assertThat(history.path("corrections").asInt()).isOne();
            assertThat(history.path("indexEvents").asInt()).isEqualTo(3);
            assertThat(history.path("verifiedTasks").asInt()).isEqualTo(3);
            assertThat(events).extracting(SessionStreamEvent::eventType)
                    .containsExactly("supervisor.draft.saved", "supervisor.draft.waiting_human", "supervisor.draft.waiting_human",
                            "supervisor.draft.approved");
        }

        private void candidateNoLongerUsableAfterDelist() throws Exception {
            String run = "registered-listing-delisted-candidate";
            String listingId = Files.readString(listing.resolve("listing-id"));
            // Select the signed candidate loaded earlier. Do not pass its status or revision as authority.
            var create = saveCandidate(candidatePage("candidate-before-save.json").at("/items/0"));
            var coordinator = coordinator();
            String recoveryRun = "registered-listing-replace-delisted";
            var oldDraft = command(coordinator, recoveryRun, "before-delist-save", create).path("draft");
            assertThat(oldDraft.at("/listingSnapshot/listingRef/sourceId").asText()).isEqualTo(listingId);
            var oldReview = approval(coordinator, recoveryRun,
                    command(coordinator, recoveryRun, "before-delist-submit", submit(oldDraft)));
            int revisions = value(marketing, "revision");
            int approvals = value(marketing, "approval");
            Files.createFile(listing.resolve("delist-through-http"));

            var failed = command(coordinator, run, "save-stale-candidate", create);
            assertThat(failed.path("status").asText()).isEqualTo("FAILED");
            assertThat(failed.at("/failure/code").asText()).isEqualTo("DRAFT_LISTING_UNAVAILABLE");
            assertThat(failed.at("/failure/showcaseCommand").isMissingNode()).isTrue();
            assertThat(failed.path("draft").isMissingNode()).isTrue();
            assertThat(candidatePage("candidate-before-delist.json").at("/items/0/listingRef/sourceId").asText())
                    .isEqualTo(listingId);
            assertThat(candidatePage("candidate-after-delist.json").path("items")).isEmpty();
            assertThat(evidence(listing).path("statuses").valueStream().map(JsonNode::asText).toList())
                    .containsExactly("PENDING_REVIEW", "ON_SALE", "OFFLINE");

            var reopened = coordinator();
            try (var ignored = authorization.open(run, "refresh-delisted", canonical.hash(canonical.json("delisted run read")))) {
                var read = new LocalStudioWorkflowHttp(json, reopened, null)
                        .read(LocalStudioWorkflowHttp.DRAFT + "/" + run, 200, true);
                assertThat(read.at("/failure/code")).isEqualTo(failed.at("/failure/code"));
                assertThat(read.path("draft").isMissingNode()).isTrue();
            }
            assertThat(command(reopened, run, "save-stale-candidate", create)).isEqualTo(failed);
            assertThat(value(marketing, "revision")).isEqualTo(revisions);
            assertThat(value(marketing, "approval")).isEqualTo(approvals);
            replaceDelistedSource(reopened, recoveryRun, oldDraft, oldReview, revisions, approvals);

        }

        private void replaceDelistedSource(SupervisedDraftCoordinator coordinator, String run, JsonNode oldDraft,
                                           JsonNode oldReview, int revisions, int approvals) throws Exception {
            var oldDecision = decision(oldReview, "APPROVE");
            Files.createFile(listing.resolve("register-replacements-through-http"));
            var notApproved = command(coordinator, run, "attempt-approve-delisted", oldDecision);
            assertThat(notApproved.path("status").asText()).isEqualTo("FAILED");
            assertThat(notApproved.at("/failure/code").asText()).isEqualTo("DRAFT_LISTING_UNAVAILABLE");
            assertThat(notApproved.at("/failure/showcaseCommand/requiresExplicitChoice").asBoolean()).isTrue();
            assertThat(notApproved.at("/failure/showcaseCommand/sourceRequestId").asText()).isEqualTo("attempt-approve-delisted");
            assertThat(notApproved.at("/failure/showcaseCommand/path").asText()).endsWith("/" + run + "/trade-conversions/showcase");
            assertThat(notApproved.at("/failure/showcaseCommand/state").isMissingNode()).isTrue();
            assertThat(notApproved.path("draft")).isEqualTo(oldDraft);
            assertThat(value(marketing, "approval")).isEqualTo(approvals);

            var choices = candidatePage("replacement-candidates.json");
            assertThat(choices.at("/selection/items")).hasSize(1);
            var inaccessible = (ObjectNode) save(choices.path("notOwnedId").textValue());
            inaccessible.set("expectedDraft", oldDraft.path("ref"));
            var declined = command(coordinator, run, "attempt-inaccessible-replacement", inaccessible);
            assertThat(declined.path("status").asText()).isEqualTo("FAILED");
            assertThat(declined.at("/failure/code").asText()).isEqualTo("DRAFT_LISTING_UNAVAILABLE");
            assertThat(declined.at("/failure/showcaseCommand").isMissingNode()).isTrue();
            assertThat(declined.path("draft")).isEqualTo(oldDraft);
            assertThat(value(marketing, "revision")).isEqualTo(revisions);

            var replacement = (ObjectNode) saveCandidate(choices.at("/selection/items/0"));
            replacement.put("title", "Replacement listing draft");
            replacement.put("body", "Revised fixture marketing copy for the selected listing");
            replacement.set("expectedDraft", oldDraft.path("ref"));
            var saved = command(coordinator, run, "explicit-replace-listing", replacement);
            var newDraft = saved.path("draft");
            assertThat(saved.path("status").asText()).isEqualTo("SAVED");
            assertThat(newDraft.at("/ref/contentId")).isEqualTo(oldDraft.at("/ref/contentId"));
            assertThat(newDraft.at("/ref/revision").asLong()).isEqualTo(oldDraft.at("/ref/revision").asLong() + 1);
            assertThat(newDraft.at("/ref/contentHash")).isNotEqualTo(oldDraft.at("/ref/contentHash"));
            assertThat(newDraft.at("/listingSnapshot/listingRef")).isEqualTo(replacement.path("listingRef"));
            assertThat(newDraft.at("/listingSnapshot/listingRef")).isNotEqualTo(oldDraft.at("/listingSnapshot/listingRef"));
            assertThat(newDraft.at("/listingSnapshot/askingPrice/amount").asText()).isEqualTo("4551234.57");
            assertThat(value(marketing, "revision")).isEqualTo(revisions + 1);
            assertThat(value(marketing, "approval")).isEqualTo(approvals);

            var reopened = coordinator();
            try (var ignored = authorization.open(run, "read-replacement", canonical.hash(canonical.json("fixture replacement read")))) {
                var http = new LocalStudioWorkflowHttp(json, reopened, null);
                assertThat(http.read(LocalStudioWorkflowHttp.DRAFT + "/" + run, 200, true).path("draft")).isEqualTo(newDraft);
                assertThat(http.read(LocalStudioWorkflowHttp.APPROVALS, 200, true).path("items")).isEmpty();
            }
            var freshReview = approval(reopened, run, command(reopened, run, "submit-replacement", submit(newDraft)));
            assertThat(freshReview.path("approvalId")).isNotEqualTo(oldReview.path("approvalId"));
            assertThat(freshReview.at("/view/draft")).isEqualTo(newDraft);
            String staleRequest = "click-old-after-replacement";
            String digest = canonical.hash(canonical.json(Map.of("kind", "supervised-marketing-draft-command-v1", "actor", ACTOR,
                    "runId", run, "sessionId", SESSION, "requestId", staleRequest, "command", oldDecision)));
            try (var ignored = authorization.open(run, staleRequest, digest)) {
                new LocalStudioWorkflowHttp(json, reopened, null)
                        .expectDraftConflict(run, staleRequest, oldDecision, "DRAFT_APPROVAL_NOT_CURRENT");
            }
            assertThat(command(reopened, run, "attempt-approve-delisted", oldDecision)).isEqualTo(notApproved);
            assertThat(value(marketing, "approval")).isEqualTo(approvals);
            var accepted = command(reopened, run, "approve-replacement", decision(freshReview, "APPROVE"));
            assertThat(accepted.path("status").asText()).isEqualTo("APPROVED");
            assertThat(accepted.path("draft")).isEqualTo(newDraft);
            var proof = approvalEvidence(freshReview.path("approvalId").asText());
            assertThat(proof.at("/listingSnapshot/listingId")).isEqualTo(replacement.at("/listingRef/sourceId"));
            assertThat(proof.at("/listingSnapshot/askingPriceYuan").asText()).isEqualTo("4551234.57");

            var audit = evidence(marketing);
            assertThat(audit.path("revisionViews").valueStream().toList()).contains(oldDraft, newDraft);
            assertThat(audit.path("humanDecisions").valueStream().toList()).contains(oldReview.path("approvalId"));
            assertThat(audit.path("approvedRevisions").valueStream().toList())
                    .noneMatch(row -> row.path("approvalId").equals(oldReview.path("approvalId")));
            assertThat(value(marketing, "approval")).isEqualTo(approvals + 1);
        }

        private JsonNode candidatePage(String filename) throws Exception {
            return json.readTree(Files.readString(listing.resolve(filename)));
        }

        private JsonNode saveCandidate(JsonNode row) {
            var ref = row.path("listingRef");
            assertThat(ref.path("sourceId").textValue()).isNotBlank();
            var command = (ObjectNode) save(ref.path("sourceId").textValue());
            command.set("listingRef", ref);
            return command;
        }

        private void assertStudioReview(SupervisedDraftCoordinator coordinator, String run, JsonNode review) throws Exception {
            String approvalId = review.path("approvalId").asText();
            var http = new LocalStudioWorkflowHttp(json, coordinator, null);
            String detail = LocalStudioWorkflowHttp.APPROVALS + "/" + approvalId;
            http.read(detail, 401, false);
            try (var ignored = authorization.open(run, "studio-read", canonical.hash(canonical.json("studio review read")))) {
                var inbox = http.read(LocalStudioWorkflowHttp.APPROVALS, 200, true).path("items");
                assertThat(inbox).hasSize(1);
                assertThat(inbox.at("/0/approvalId").asText()).isEqualTo(approvalId);
                assertThat(inbox.at("/0/view").isMissingNode()).isTrue();
                var read = http.read(detail, 200, true);
                assertThat(read.path("view")).isEqualTo(review.path("view"));
                assertThat(read.path("subject")).isEqualTo(review.path("subject"));
            }
            var other = new LocalDraftBoundAuthorization(authority, "43", SESSION,
                    List.of("marketing.draft.review.own"), Map.of("BROKER", 43L));
            try (var ignored = other.open(run, "studio-not-owner", canonical.hash(canonical.json("foreign review read")))) {
                assertThat(http.read(LocalStudioWorkflowHttp.APPROVALS, 200, true).path("items")).isEmpty();
                http.read(detail, 404, true);
                http.read(LocalStudioWorkflowHttp.DRAFT + "/" + run, 404, true);
            }
        }

        private JsonNode saveGeneratedCopy(SupervisedDraftCoordinator coordinator, String run, String listingId) throws Exception {
            String sourceTask = "registered-listing-generated-copy";
            String copy = "本次营销 Agent 生成的在售文案";
            var records = new ArrayList<com.bkanent.common.agent.ArtifactQueryResponse>();
            TaskArtifactStore artifacts = (task, session, agent, type, version, content, metadata, trace) -> {
                String artifact = "generated-artifact-" + (records.size() + 1);
                records.add(new com.bkanent.common.agent.ArtifactQueryResponse(
                        new com.bkanent.common.agent.ArtifactMeta(artifact, task, session, agent, type, version, metadata, trace, null),
                        content));
                return artifact;
            };
            int before = value(marketing, "revision");
            var node = new com.bkanent.agent.graph.node.PersistArtifactsNode(artifacts,
                    org.mockito.Mockito.mock(SessionStreamService.class));
            // 固定模型输出，实际成果持久化投影及后续业务入口照常执行；模型伪报的房号和发布状态不采信。
            var output = new com.bkanent.common.agent.AgentTaskInvokeResponse(SESSION, sourceTask, "marketing-agent", "COMPLETED",
                    Map.of("contentType", "copy_draft", "draftText", copy, "listingId", 9999999,
                            "publishStatus", "PUBLISHED", "contentId", "made-up-content"),
                    List.of(), List.of(), "生成一份合成营销文案", "fixture-trace");
            var ids = node.persistSingle(sourceTask, SESSION, "marketing-agent", ACTOR, "fixture-trace", output);
            var checkpoints = new InMemoryGraphCheckpointStore();
            var status = com.bkanent.common.agent.WorkflowStatus.COMPLETED;
            var source = new SupervisorWorkflowState(SESSION, sourceTask, "fixture-trace", ACTOR, "生成文案",
                    status, "marketing-agent", Map.of(), List.of(), ids, output, null, null, null);
            checkpoints.save(source);
            var memory = org.mockito.Mockito.mock(com.bkanent.agent.memory.MemoryStoreClient.class);
            for (var record : records) {
                org.mockito.Mockito.when(memory.findTaskArtifact(sourceTask, SESSION, record.meta().artifactId()))
                        .thenReturn(java.util.Optional.of(record));
            }
            var queries = new com.bkanent.agent.service.SupervisorWorkflowQueryService(checkpoints, memory, null, json);
            assertThat(queries.savedMarketingCopy("43", SESSION, sourceTask, ids.get(0), 1)).isEmpty();
            assertThat(queries.savedMarketingCopy(ACTOR, "wrong-session", sourceTask, ids.get(0), 1)).isEmpty();
            assertThat(queries.savedMarketingCopy(ACTOR, SESSION, sourceTask, ids.get(0), 2)).isEmpty();
            checkpoints.save(source.withWorkflowStatus(com.bkanent.common.agent.WorkflowStatus.RUNNING));
            assertThat(queries.savedMarketingCopy(ACTOR, SESSION, sourceTask, ids.get(0), 1)).isEmpty();
            checkpoints.save(source);

            var http = new LocalStudioWorkflowHttp(json, coordinator, null, null, queries);
            try (var ignored = authorization.open(run, "before-generated-save", canonical.hash(canonical.json("待办只读")))) {
                assertThat(http.read(LocalStudioWorkflowHttp.APPROVALS, 200, true).path("items")).isEmpty();
            }
            assertThat(value(marketing, "revision")).isEqualTo(before);
            var input = (ObjectNode) save(listingId);
            input.remove("body");
            input.putObject("generatedDraft").put("taskId", sourceTask).put("artifactId", ids.get(0)).put("version", 1);
            var bound = input.deepCopy().put("body", copy);
            var permissions = List.of("listing.read", "marketing.draft.write.own", "marketing.draft.review.own",
                    "agent.workflow.read", "agent.workflow.artifact.read");
            var signed = new LocalDraftBoundAuthorization(authority, ACTOR, SESSION, permissions, Map.of("BROKER", 42L));
            JsonNode result;
            String request = "save-current-listing";
            String hash = draftExecutionHash(run, request, bound);
            try (var ignored = signed.open(run, request, hash)) {
                result = http.draftCommand(run, request, input, bound);
            }
            // 刷新命中领域同一稿；重放和改用同文案的另一产物都不能写第二个修订。
            var reopened = new LocalStudioWorkflowHttp(json, coordinator(), null, null, queries);
            try (var ignored = signed.open(run, request, hash)) {
                assertThat(reopened.draftCommand(run, request, input, bound)).isEqualTo(result);
                assertThat(reopened.read(LocalStudioWorkflowHttp.DRAFT + "/" + run, 200, true).path("draft"))
                        .isEqualTo(result.path("draft"));
                assertThat(reopened.read(LocalStudioWorkflowHttp.APPROVALS, 200, true).path("items")).isEmpty();
            }
            var otherCopy = input.deepCopy();
            ((ObjectNode) otherCopy.path("generatedDraft")).put("artifactId", ids.get(1));
            String otherHash = draftExecutionHash(run, request, otherCopy.deepCopy().put("body", copy));
            try (var ignored = signed.open(run, request, otherHash)) {
                reopened.expectDraftConflict(run, request, otherCopy, "DRAFT_REQUEST_CONFLICT");
            }
            assertThat(value(marketing, "revision")).isEqualTo(before + 1);
            assertThat(result.at("/draft/body").textValue()).isEqualTo(copy);
            assertThat(result.at("/draft/ref/contentId").textValue()).isNotEqualTo("made-up-content");
            assertThat(result.at("/draft/assetRefs")).isEmpty();
            return result;
        }

        private void rejectInFlightImageReview(SupervisedDraftCoordinator coordinator, String listingId,
                                               JsonNode alreadyApproved) throws Exception {
            String run = "registered-listing-inflight-review";
            var saved = saveGeneratedCopy(coordinator, run, listingId);
            var ref = saved.at("/draft/ref");
            assertThat(ref.path("contentId")).isNotEqualTo(alreadyApproved.path("contentId"));
            Files.writeString(marketing.resolve("select-fixture-image"),
                    ((ObjectNode) ref.deepCopy()).put("listingId", Long.parseLong(listingId)).toString());
            var submit = json.createObjectNode().put("type", "SUBMIT_WITH_IMAGES");
            submit.set("draft", ref);
            submit.putArray("selectedAssets").add(json.readTree(Files.readString(marketing.resolve("asset-spec.json"))));
            var pending = command(coordinator, run, "submit-inflight-image", submit);
            var approval = approval(coordinator, run, pending);
            var input = decision(approval, "APPROVE");
            var before = evidence(marketing);
            afterInFlightListingRead = () -> {
                try {
                    Files.createFile(marketing.resolve("publish-fixture-image-v2"));
                    var current = selectionUpdate(alreadyApproved, ACTOR, 200);
                    assertThat(current.path("state").asText()).isEqualTo("UPDATE_AVAILABLE");
                    assertThat(current.at("/currentAssets/0/version").asInt()).isEqualTo(2);
                } catch (Exception failure) {
                    throw new AssertionError("房源返回后未能在回调前完成图库升版", failure);
                }
            };
            JsonNode rejected;
            try {
                rejected = command(coordinator, run, "approve-inflight-image", input);
                assertThat(afterInFlightListingRead).isNull();
            } finally {
                afterInFlightListingRead = null;
            }
            assertThat(rejected.path("status").asText()).isEqualTo("FAILED");
            assertThat(rejected.at("/failure/code").asText()).isEqualTo("DRAFT_IMAGE_SELECTION_CHANGED");
            var rejectedEvidence = evidence(marketing);
            assertThat(rejectedEvidence.path("draftApprovals")).isEqualTo(before.path("draftApprovals"));
            assertThat(rejectedEvidence.path("imageUpgrades").asInt()).isOne();
            assertThat(rejectedEvidence.path("payloads")).isEmpty();
            assertThat(rejectedEvidence.path("attempts")).isEmpty();
            assertThat(command(coordinator, run, "approve-inflight-image", input)).isEqualTo(rejected);
            assertThat(evidence(marketing)).isEqualTo(rejectedEvidence);
            System.out.println("SIGNED_INFLIGHT_IMAGE_APPROVAL_REJECTS_OLD_CALLBACK_OK");
        }

        private void publishApprovedImageDraft(Path migration) throws Exception {
            // A text-only approval is not publication evidence. Review the selected labeled image in its own draft,
            // on the very same registered and corrected Listing (no seeded approval or prebuilt plan).
            String listingId = Files.readString(listing.resolve("listing-id"));
            String run = "registered-listing-image-draft";
            var coordinator = coordinator();
            var saved = saveGeneratedCopy(coordinator, run, listingId);
            assertThat(saved.path("status").asText()).isEqualTo("SAVED");
            var ref = saved.at("/draft/ref");
            var selection = ((ObjectNode) ref.deepCopy()).put("listingId", Long.parseLong(listingId));
            Files.writeString(marketing.resolve("select-fixture-image"), selection.toString());
            var submit = json.createObjectNode().put("type", "SUBMIT_WITH_IMAGES");
            submit.set("draft", ref);
            submit.putArray("selectedAssets").add(json.readTree(Files.readString(marketing.resolve("asset-spec.json"))));
            var pending = command(coordinator, run, "submit-current-image", submit);
            assertThat(command(coordinator, run, "submit-current-image", submit)).isEqualTo(pending);
            var review = approval(coordinator, run, pending);
            assertStudioReview(coordinator, run, review);
            System.out.println("GENERATED_MARKETING_COPY_EXPLICIT_REVIEW_OK");
            var approved = command(coordinator, run, "approve-current-image", decision(review, "APPROVE"));
            assertThat(approved.path("status").asText()).isEqualTo("APPROVED");
            var oldDraft = approved.path("draft");
            assertThat(oldDraft.at("/listingSnapshot/listingRef/sourceId").asText()).isEqualTo(listingId);
            assertThat(oldDraft.at("/listingSnapshot/askingPrice/amount").asText()).isEqualTo("3302500.23");
            assertThat(oldDraft.path("assetRefs")).isEqualTo(submit.path("selectedAssets"));
            assertThat(evidence(marketing).path("payloads")).isEmpty();
            assertThat(selectionUpdate(oldDraft.path("ref"), ACTOR, 200).path("state").textValue()).isEqualTo("CURRENT");

            jdbc.execute("SET MODE MySQL");
            new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                    new org.springframework.core.io.FileSystemResource(migration)).execute(jdbc.getDataSource());
            new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                    new org.springframework.core.io.ClassPathResource("workflow/supervised-publication-origin-fixture.sql"),
                        new org.springframework.core.io.ClassPathResource("workflow/supervised-publication-click-fixture.sql"))
                    .execute(jdbc.getDataSource());
            var publishStore = new SupervisedPublicationStore(jdbc, json, new DataSourceTransactionManager(jdbc.getDataSource()));
            var publication = new SupervisedPublicationCoordinator(publishStore, canonical, json, transport, Clock.systemUTC());
            var publisher = new LocalDraftBoundAuthorization(authority, ACTOR, SESSION,
                    List.of(SupervisedWorkflowTransport.PUBLICATION_PREPARE, SupervisedWorkflowTransport.PUBLICATION_PUBLISH,
                            SupervisedWorkflowTransport.PUBLICATION_READ),
                    Map.of(com.bkanent.common.authz.AuthzContract.DEPARTMENT_IDENTITY, 24L));
            Files.createFile(marketing.resolve("allow-fixture-publication"));
            var prepare = json.createObjectNode().put("type", "PREPARE").put("platform", "XIAOHONGSHU");
            prepare.set("approvedDraft", oldDraft.path("ref"));
            String staleRun = "registered-listing-stale-plan";
            var stale = publicationCommand(publisher, publication, staleRun, "prepare-v1", prepare);
            assertThat(stale.path("status").asText()).isEqualTo("WAITING_CONFIRMATION");
            var oldClick = json.createObjectNode().put("type", "PUBLISH").put("approvalId", stale.at("/approval/approvalId").asText());
            oldClick.set("subject", stale.at("/approval/subject"));
            assertThat(evidence(marketing).path("imageUpgrades").intValue()).isZero();
            rejectInFlightImageReview(coordinator, listingId, oldDraft.path("ref"));
            var rejected = publicationCommand(publisher, publication, staleRun, "old-click", oldClick);
            assertThat(rejected.path("failureCode").asText()).isEqualTo("PLAN_VERSION_CONFLICT");
            var afterUpgrade = evidence(marketing);
            assertThat(afterUpgrade.path("imageUpgrades").intValue()).isOne();
            assertThat(afterUpgrade.path("payloads")).isEmpty();
            assertThat(afterUpgrade.path("attempts")).isEmpty();
            assertThat(publicationCommand(publisher, publication, staleRun, "old-click", oldClick)).isEqualTo(rejected);

            var beforeRead = evidence(marketing);
            var priorRef = oldDraft.path("ref");
            var observed = selectionUpdate(priorRef, ACTOR, 200);
            assertThat(observed.path("state").textValue()).isEqualTo("UPDATE_AVAILABLE");
            assertThat(observed.at("/currentAssets/0/version").intValue()).isEqualTo(2);
            assertThat(selectionUpdate(priorRef, ACTOR, 200)).isEqualTo(observed);
            selectionUpdate(priorRef, "43", 403);
            assertThat(evidence(marketing)).isEqualTo(beforeRead);

            var refresh = json.createObjectNode().put("type", "REFRESH_IMAGES");
            refresh.set("draft", oldDraft.path("ref"));
            var refreshed = command(coordinator, run, "follow-v2", refresh);
            assertThat(refreshed.path("status").asText()).isEqualTo("SAVED");
            var working = refreshed.path("draft");
            assertThat(working.at("/assetRefs/0/assetId")).isEqualTo(oldDraft.at("/assetRefs/0/assetId"));
            assertThat(working.at("/assetRefs/0/version").intValue()).isEqualTo(2);
            assertThat(working.at("/assetRefs/0/contentHash")).isEqualTo(observed.at("/currentAssets/0/contentHash"));
            selectionUpdate(priorRef, ACTOR, 409);
            assertThat(selectionUpdate(working.path("ref"), ACTOR, 200).path("state").textValue()).isEqualTo("CURRENT");
            assertThat(working.path("listingSnapshot")).isEqualTo(oldDraft.path("listingSnapshot"));
            assertThat(command(coordinator, run, "follow-v2", refresh)).isEqualTo(refreshed);
            assertThat(evidence(marketing).path("draftApprovals")).isEqualTo(afterUpgrade.path("draftApprovals"));

            var submitNew = json.createObjectNode().put("type", "SUBMIT_WITH_IMAGES");
            submitNew.set("draft", working.path("ref"));
            submitNew.set("selectedAssets", working.path("assetRefs"));
            var pendingNew = command(coordinator, run, "submit-v2", submitNew);
            var reviewNew = approval(coordinator, run, pendingNew);
            assertThat(reviewNew).isNotEqualTo(review);
            var approvedNew = command(coordinator, run, "approve-v2", decision(reviewNew, "APPROVE"));
            assertThat(approvedNew.path("status").asText()).isEqualTo("APPROVED");
            var draft = approvedNew.path("draft");
            assertThat(draft.at("/listingSnapshot/askingPrice/amount").asText()).isEqualTo("3302500.23");
            assertThat(draft.at("/assetRefs/0/version").intValue()).isEqualTo(2);
            assertThat(evidence(marketing).path("payloads")).isEmpty();

            Files.createFile(marketing.resolve("allow-fixture-publication"));
            prepare.set("approvedDraft", draft.path("ref"));
            prepare.put("followUpTaskId", afterUpgrade.path("stalePlanTaskId").textValue());
            String publishRun = "registered-listing-publication";
            var planned = publicationCommand(publisher, publication, publishRun, "prepare", prepare);
            assertThat(planned.path("status").asText()).as("新版计划：%s", planned).isEqualTo("WAITING_CONFIRMATION");
            assertThat(planned.at("/plan/approvedDraft/draft")).isEqualTo(draft);
            assertThat(planned.at("/plan/target")).isEqualTo(stale.at("/plan/target"));
            assertThat(planned.at("/approval/approvalId")).isNotEqualTo(stale.at("/approval/approvalId"));
            assertThat(evidence(marketing).path("payloads")).isEmpty();

            var click = json.createObjectNode().put("type", "PUBLISH").put("approvalId", planned.at("/approval/approvalId").asText());
            click.set("subject", planned.at("/approval/subject"));
            if (Files.isRegularFile(marketing.getParent().resolve("mq-topic"))) {
                confirmAndReadQueue(publisher, publishStore, publication, publishRun, planned, draft, click);
                return;
            }
            Files.createFile(marketing.resolve("channel-timeout"));
            var unknown = publicationCommand(publisher, publication, publishRun, "click", click);
            assertThat(unknown.path("status").asText()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(unknown.at("/receipt/externalPublishId").isMissingNode()).isTrue();
            var fresh = new SupervisedPublicationCoordinator(publishStore, canonical, json, transport, Clock.systemUTC());
            assertThat(readPublication(publisher, fresh, publishRun)).isEqualTo(unknown);
            assertThat(publicationCommand(publisher, fresh, publishRun, "click", click)).isEqualTo(unknown);
            assertThatThrownBy(() -> publicationCommand(publisher, fresh, publishRun, "extra-click", click))
                    .hasMessage("PUBLICATION_APPROVAL_NOT_CURRENT");
            var afterTimeout = evidence(marketing);
            assertThat(afterTimeout.path("payloads")).hasSize(1);
            assertThat(afterTimeout.path("attempts")).hasSize(1);
            assertThat(afterTimeout.path("corrections")).isEmpty();
            var original = afterTimeout.at("/attempts/0");
            assertThat(original.path("status").asText()).isEqualTo("OUTCOME_UNKNOWN");
            assertThat(original.path("attemptId")).isEqualTo(unknown.at("/receipt/attemptId"));
            assertThat(original.path("receiptId")).isEqualTo(unknown.at("/receipt/receiptId"));

            String reviewRun = "registered-listing-publication-review";
            String reason = "在模拟渠道核对后未发现对应图文";
            var mark = json.createObjectNode().put("type", "MARK_NOT_PUBLISHED").put("reason", reason)
                    .put("attemptId", original.path("attemptId").textValue())
                    .put("expectedAttemptVersion", original.path("attemptVersion").longValue());
            var marked = publicationCommand(publisher, fresh, reviewRun, "mark", mark);
            assertThat(marked.path("status").asText()).isEqualTo("NOT_PUBLISHED");
            var correction = marked.path("correction");
            assertThat(correction.path("operatorUserId").asText()).isEqualTo(ACTOR);
            assertThat(correction.path("reason").textValue()).isEqualTo(reason);
            assertThat(correction.path("plan")).isEqualTo(planned.at("/plan/ref"));
            assertThat(publicationCommand(publisher, fresh, reviewRun, "mark", mark)).isEqualTo(marked);
            var afterReview = evidence(marketing);
            assertThat(afterReview.path("attempts")).isEqualTo(afterTimeout.path("attempts"));
            assertThat(afterReview.path("payloads")).isEqualTo(afterTimeout.path("payloads"));
            assertThat(afterReview.path("corrections")).hasSize(1);
            assertThat(afterReview.at("/corrections/0/resendAttemptId").isNull()).isTrue();

            Files.delete(marketing.resolve("channel-timeout"));
            String resendRun = "registered-listing-publication-resend";
            var resend = publicationCommand(publisher, fresh, resendRun, "prepare-resend",
                    json.createObjectNode().put("type", "PREPARE_RESEND")
                            .put("correctionId", correction.path("correctionId").textValue()));
            assertThat(resend.path("status").asText()).isEqualTo("WAITING_CONFIRMATION");
            assertThat(resend.path("plan")).isEqualTo(planned.path("plan"));
            assertThat(resend.path("correction")).isEqualTo(correction);
            var origin = json.createObjectNode().put("runId", resendRun)
                    .put("correctionId", correction.path("correctionId").textValue())
                    .put("originalAttemptId", original.path("attemptId").textValue());
            assertThat(evidence(marketing).path("resendOrigins").valueStream().toList()).containsExactly(origin);
            assertThat(evidence(marketing).at("/corrections/0/resendAttemptId").isNull()).isTrue();
            assertThat(resend.at("/approval/allowedDecisions/0").asText()).isEqualTo("REPUBLISH");
            assertThat(resend.at("/approval/approvalId")).isNotEqualTo(planned.at("/approval/approvalId"));
            var reuse = click.deepCopy().put("type", "REPUBLISH");
            assertThatThrownBy(() -> publicationCommand(publisher, fresh, resendRun, "old-click", reuse))
                    .hasMessage("PUBLICATION_APPROVAL_NOT_CURRENT");
            // Prepare is a verified A2A command; an invalid approval does not dispatch any additional one.
            var preparedEvidence = (ObjectNode) afterReview.deepCopy();
            preparedEvidence.put("verifiedTasks", afterReview.path("verifiedTasks").intValue() + 1);
            preparedEvidence.putArray("resendOrigins").add(origin);
            assertThat(evidence(marketing)).isEqualTo(preparedEvidence);

            var republish = json.createObjectNode().put("type", "REPUBLISH")
                    .put("approvalId", resend.at("/approval/approvalId").asText());
            republish.set("subject", resend.at("/approval/subject"));
            var published = publicationCommand(publisher, fresh, resendRun, "resend-click", republish);
            assertThat(published.path("status").asText()).isEqualTo("SUCCEEDED");
            assertThat(published.at("/receipt/previousAttemptId")).isEqualTo(original.path("attemptId"));
            var restarted = new SupervisedPublicationCoordinator(publishStore, canonical, json, transport, Clock.systemUTC());
            assertThat(readPublication(publisher, restarted, publishRun)).isEqualTo(unknown);
            assertThat(readPublication(publisher, restarted, reviewRun)).isEqualTo(marked);
            assertThat(readPublication(publisher, restarted, resendRun)).isEqualTo(published);
            assertThat(publicationCommand(publisher, restarted, resendRun, "resend-click", republish)).isEqualTo(published);
            assertThatThrownBy(() -> publicationCommand(publisher, restarted, resendRun, "extra-resend", republish))
                    .hasMessage("PUBLICATION_APPROVAL_NOT_CURRENT");

            var proof = evidence(marketing);
            assertThat(proof.path("payloads")).hasSize(2);
            assertThat(proof.path("attempts")).hasSize(2);
            assertThat(proof.path("corrections")).hasSize(1);
            for (var attempt : proof.path("attempts")) {
                assertThat(attempt.path("contentId")).isEqualTo(draft.at("/ref/contentId"));
                assertThat(attempt.path("revision").longValue()).isEqualTo(draft.at("/ref/revision").longValue());
                assertThat(attempt.path("contentHash")).isEqualTo(draft.at("/ref/contentHash"));
            }
            var recordedResend = StreamSupport.stream(proof.path("attempts").spliterator(), false)
                    .filter(a -> resendRun.equals(a.path("runId").textValue())).findFirst().orElseThrow();
            var recordedOriginal = StreamSupport.stream(proof.path("attempts").spliterator(), false)
                    .filter(a -> publishRun.equals(a.path("runId").textValue())).findFirst().orElseThrow();
            assertThat(recordedOriginal).isEqualTo(original);
            assertThat(recordedResend.path("status").asText()).isEqualTo("SUCCEEDED");
            assertThat(recordedResend.path("attemptId")).isEqualTo(published.at("/receipt/attemptId"));
            assertThat(recordedResend.path("receiptId")).isEqualTo(published.at("/receipt/receiptId"));
            assertThat(proof.at("/corrections/0/correctionId")).isEqualTo(correction.path("correctionId"));
            assertThat(proof.at("/corrections/0/attemptId")).isEqualTo(original.path("attemptId"));
            assertThat(proof.at("/corrections/0/resendAttemptId")).isEqualTo(recordedResend.path("attemptId"));
            assertThat(proof.path("resendOrigins")).hasSize(1);
            assertThat(proof.at("/resendOrigins/0/originalAttemptId")).isEqualTo(original.path("attemptId"));
            assertThat(proof.at("/resendOrigins/0/correctionId")).isEqualTo(correction.path("correctionId"));
            assertThat(proof.at("/corrections/0/reason").textValue()).isEqualTo(reason);
            assertThat(proof.path("deliveredArtifacts").asInt()).isEqualTo(2);
            assertThat(proof.at("/payloads/0")).isEqualTo(proof.at("/payloads/1"));
            assertThat(proof.at("/payloads/1/body")).isEqualTo(draft.path("body"));
            assertThat(proof.at("/payloads/1/imageHashes/0")).isEqualTo(proof.path("fixtureAssetHash"));
            assertThat(proof.path("fixtureAssetHash")).isNotEqualTo(draft.at("/assetRefs/0/contentHash"));
        }

        private void confirmAndReadQueue(LocalDraftBoundAuthorization publisher, SupervisedPublicationStore publishStore,
                                         SupervisedPublicationCoordinator publication, String run, JsonNode plan,
                                         JsonNode draft, ObjectNode click) throws Exception {
            var work = marketing.getParent();
            boolean loseAck = Files.isRegularFile(work.resolve("mq-drop-ack"));
            var consumer = new DefaultMQPullConsumer("test-listing-mkt-" + java.util.UUID.randomUUID());
            consumer.setNamesrvAddr(Files.readString(work.resolve("mq-namesrv")));
            consumer.setVipChannelEnabled(false);
            consumer.setBrokerSuspendMaxTimeMillis(1000);
            consumer.setConsumerTimeoutMillisWhenSuspend(3000);
            consumer.start();
            try {
                var queues = consumer.fetchSubscribeMessageQueues(Files.readString(work.resolve("mq-topic")));
                assertThat(queues).hasSize(1);
                var queue = queues.iterator().next();
                // 本轮独占新主题，旧图版确认被拒后、当前计划明确确认前都不能有消息。
                assertThat(consumer.maxOffset(queue)).isZero();
                assertThat(plan.at("/plan/deliveryMode").asText()).isEqualTo("ROCKETMQ");
                assertThat(readPublication(publisher, publication, run)).isEqualTo(plan);
                var result = publicationCommand(publisher, publication, run, "click", click);
                String key;
                if (loseAck) {
                    assertThat(result.path("status").asText()).isEqualTo("QUEUE_OUTCOME_UNKNOWN");
                    assertThat(result.path("failureCode").asText()).isEqualTo("PUBLICATION_QUEUE_OUTCOME_UNKNOWN");
                    assertThat(result.has("receipt")).isFalse();
                    key = result.path("queueMessageKey").asText();
                } else {
                    assertThat(result.path("status").asText()).isEqualTo("ENQUEUED");
                    assertThat(result.at("/receipt/externalPublishId").isMissingNode()).isTrue();
                    key = result.at("/receipt/queueMessageKey").asText();
                    assertThat(key).isEqualTo(result.at("/receipt/attemptId").asText());
                }
                assertThat(key).isNotBlank();
                if (loseAck) assertThat(Files.readString(marketing.resolve("discarded-broker-ack-key"))).isEqualTo(key);
                var reopened = new SupervisedPublicationCoordinator(publishStore, canonical, json, transport, Clock.systemUTC());
                assertThat(readPublication(publisher, reopened, run)).isEqualTo(result);
                assertThat(publicationCommand(publisher, reopened, run, "click", click)).isEqualTo(result);
                assertThatThrownBy(() -> publicationCommand(publisher, reopened, run, "extra-click", click))
                        .hasMessage("PUBLICATION_APPROVAL_NOT_CURRENT");
                var approvedBytes = evidence(marketing).path("fixtureAssetHash");
                assertThat(approvedBytes.textValue()).matches("[a-f0-9]{64}");
                var pulled = consumer.pullBlockIfNotFound(queue, "*", 0, 10);
                assertThat(pulled.getMsgFoundList()).singleElement().satisfies(message -> {
                    assertThat(message.getKeys()).isEqualTo(key);
                    var body = json.readTree(message.getBody());
                    assertThat(body.path("type").asText()).isEqualTo("MARKETING_PUBLICATION_REQUESTED");
                    assertThat(body.path("messageKey").asText()).isEqualTo(key);
                    assertThat(body.path("receiptId").asText()).isNotBlank();
                    if (!loseAck) assertThat(body.path("receiptId")).isEqualTo(result.at("/receipt/receiptId"));
                    assertThat(body.path("draft")).isEqualTo(draft.path("ref"));
                    assertThat(body.path("images")).isEqualTo(draft.path("assetRefs"));
                    assertThat(body.path("reviewedImageSha256s")).isEqualTo(json.createArrayNode().add(approvedBytes));
                    assertThat(body.at("/reviewedImageSha256s/0")).isNotEqualTo(body.at("/images/0/contentHash"));
                    assertThat(body.path("approvalId")).isEqualTo(plan.at("/plan/approvedDraft/approvalId"));
                    assertThat(body.path("snapshotHash")).isEqualTo(plan.at("/plan/ref/snapshotHash"));
                });
                assertThat(consumer.maxOffset(queue)).isEqualTo(1);
                var proof = evidence(marketing);
                assertThat(proof.path("payloads")).isEmpty();
                assertThat(proof.path("corrections")).isEmpty();
                assertThat(proof.path("deliveredArtifacts").asInt()).isEqualTo(1);
                assertThat(proof.path("attempts").valueStream().toList()).singleElement().satisfies(attempt -> {
                    assertThat(attempt.path("runId").asText()).isEqualTo(run);
                    assertThat(attempt.path("attemptId").asText()).isEqualTo(key);
                    assertThat(attempt.path("receiptId")).isEqualTo(json.readTree(pulled.getMsgFoundList().get(0).getBody()).path("receiptId"));
                    assertThat(attempt.path("status").asText()).isEqualTo(loseAck ? "OUTCOME_UNKNOWN" : "ENQUEUED");
                    assertThat(attempt.path("contentHash")).isEqualTo(draft.at("/ref/contentHash"));
                });
                System.out.println(loseAck ? "LISTING_MARKETING_ROCKETMQ_HTTP_UNKNOWN_OK" : "LISTING_MARKETING_ROCKETMQ_JOURNEY_OK");
            } finally {
                consumer.shutdown();
            }
        }

        private JsonNode readPublication(LocalDraftBoundAuthorization publisher, SupervisedPublicationCoordinator coordinator,
                                         String run) throws Exception {
            try (var ignored = publisher.open(run, "read-publication", canonical.hash(canonical.json("fixture read")),
                    List.of(SupervisedWorkflowTransport.PUBLICATION_READ))) {
                return new LocalStudioWorkflowHttp(json, null, coordinator)
                        .read(LocalStudioWorkflowHttp.PUBLICATION + "/" + run, 200, true);
            }
        }

        private JsonNode publicationCommand(LocalDraftBoundAuthorization issuer, SupervisedPublicationCoordinator coordinator,
                                            String run, String request, ObjectNode input) throws Exception {
            var action = SupervisedPublicationCoordinator.Action.valueOf(input.path("type").asText());
            String digest = com.bkanent.agent.authorization.AgentExecutionBindingCoordinator.publicationExecutionHash(
                    canonical, ACTOR, 24L, run, SESSION, request, input);
            try (var ignored = issuer.open(run, request, digest, List.of(action.operation()))) {
                return new LocalStudioWorkflowHttp(json, null, coordinator)
                        .publicationCommand(run, request, action.operation(), input);
            }
        }

        private void committedResponseLossIsRecoverable() throws Exception {
            String run = "draft-recovery";
            Files.createFile(marketing.resolve("drop-save-response"));
            JsonNode save = save();
            JsonNode uncertain = command(coordinator(), run, "save-unknown", save);
            assertThat(uncertain.path("status").asText()).isEqualTo("RECOVERY_REQUIRED");
            assertThat(uncertain.at("/failure/code").asText()).isEqualTo("DRAFT_TRANSPORT_UNKNOWN");
            assertThat(events).isEmpty();
            assertThat(value(marketing, "revision")).isEqualTo(1);
            assertThat(value(marketing, "receipt")).isEqualTo(2);
            assertThat(value(marketing, "verifiedTasks")).isEqualTo(2);
            assertThat(value(listing, "verifiedTasks")).isEqualTo(1);
            String activeState = jdbc.queryForObject("SELECT state_json FROM agent_supervised_draft_workflow WHERE run_id=?",
                    String.class, run);
            JsonNode pending = json.readTree(activeState).at("/call/request");
            assertThat(pending.path("kind").asText()).isEqualTo("RESUME_DOMAIN");

            var restarted = coordinator(); // Same durable H2 state; new coordinator instance, no SDK task reuse.
            String revealedRequest;
            try (var ignored = authorization.open(run, "read-run", canonical.hash(canonical.json("fixture run read")))) {
                revealedRequest = restarted.get(ACTOR, run).path("recoveryRequestId").textValue();
            }
            assertThat(revealedRequest).isEqualTo("save-unknown");
            JsonNode saved = command(restarted, run, revealedRequest, json.createObjectNode().put("type", "RECOVER"));
            assertThat(saved.path("status").asText()).isEqualTo("SAVED");
            assertThat(value(marketing, "verifiedTasks")).isEqualTo(3);
            assertThat(value(marketing, "revision")).isEqualTo(1);
            assertThat(value(marketing, "receipt")).isEqualTo(2);
            assertThat(value(listing, "verifiedTasks")).isEqualTo(1);
            String recorded = jdbc.queryForObject("SELECT request_json FROM agent_supervised_draft_exchange WHERE run_id=? AND message_id=?",
                    String.class, run, pending.path("messageId").asText());
            assertThat(json.readTree(recorded)).isEqualTo(pending);
            assertThat(command(restarted, run, "save-unknown", save)).isEqualTo(saved);
            assertThat(value(marketing, "verifiedTasks")).isEqualTo(3);
            assertThat(events).extracting(SessionStreamEvent::eventType).containsExactly("supervisor.draft.saved");
            assertExchangeEvidence(run, 3);

            var draft = saved.path("draft");
            var waiting = command(restarted, run, "submit", submit(draft));
            assertThat(value(listing, "verifiedTasks")).isEqualTo(1);
            var review = approval(restarted, run, waiting);
            var approved = command(restarted, run, "approve", decision(review, "APPROVE"));
            assertThat(approved.path("status").asText()).isEqualTo("APPROVED");
            assertThat(approved.path("draft")).isEqualTo(draft);
            assertThat(value(listing, "verifiedTasks")).isEqualTo(2);
            assertThat(value(marketing, "approval")).isEqualTo(1);
            assertThat(approvalEvidence(waiting.path("approvalId").asText()).at("/listingSnapshot/askingPriceYuan").asText())
                    .isEqualTo("3202500.17");
            assertExchangeEvidence(run, 7);
        }

        private void saveSubmitRepriceTwiceAndApprove() throws Exception {
            String run = "draft-review";
            var coordinator = coordinator();
            var saved = command(coordinator, run, "save", save());
            assertThat(saved.path("status").asText()).isEqualTo("SAVED");
            var draft = saved.path("draft");
            assertThat(draft.at("/listingSnapshot/askingPrice/amount").asText()).isEqualTo("3202500.17");
            assertThat(draft.path("assetRefs").isEmpty()).isTrue();
            assertThat(value(listing, "verifiedTasks")).isEqualTo(3);
            assertThat(value(marketing, "approval")).isEqualTo(1);
            var waiting = command(coordinator, run, "submit", submit(draft));
            assertThat(waiting.path("status").asText()).isEqualTo("WAITING_HUMAN");
            assertThat(value(listing, "verifiedTasks")).isEqualTo(3);
            String originalApproval = waiting.path("approvalId").asText();
            var review = approval(coordinator, run, waiting);
            assertThat(review.at("/view/draft")).isEqualTo(draft);
            Files.createFile(listing.resolve("first-reprice"));
            var first = command(coordinator, run, "approve", decision(review, "APPROVE"));
            var priceReview = approval(coordinator, run, first);
            assertPriceWait(priceReview, "3302500.23");
            Files.createFile(listing.resolve("second-reprice"));
            var second = command(coordinator, run, "keep-first", decision(priceReview, "KEEP_DRAFT_PRICE"));
            var newReview = approval(coordinator, run, second);
            assertPriceWait(newReview, "3402500.42");
            assertThat(newReview.path("approvalId")).isNotEqualTo(priceReview.path("approvalId"));
            assertThatThrownBy(() -> command(coordinator, run, "stale", decision(priceReview, "KEEP_DRAFT_PRICE")))
                    .hasMessage("DRAFT_APPROVAL_NOT_CURRENT");
            assertThat(value(marketing, "approval")).isEqualTo(1);
            var keep = decision(newReview, "KEEP_DRAFT_PRICE");
            var approved = command(coordinator, run, "keep-second", keep);
            assertThat(approved.path("status").asText()).isEqualTo("APPROVED");
            assertThat(approved.path("draft")).isEqualTo(draft);
            int marketingCalls = value(marketing, "verifiedTasks");
            assertThat(command(coordinator(), run, "keep-second", keep)).isEqualTo(approved);
            assertThat(value(marketing, "verifiedTasks")).isEqualTo(marketingCalls);
            assertThat(value(listing, "verifiedTasks")).isEqualTo(6);
            assertThat(value(marketing, "approval")).isEqualTo(2);
            assertThat(value(marketing, "revision")).isEqualTo(2);
            assertThat(value(marketing, "priceNotices")).isEqualTo(2);
            var proof = approvalEvidence(originalApproval);
            assertThat(proof.path("contentId")).isEqualTo(draft.at("/ref/contentId"));
            assertThat(proof.path("revision").asLong()).isEqualTo(draft.at("/ref/revision").asLong());
            assertThat(proof.at("/listingSnapshot/askingPriceYuan").asText()).isEqualTo("3402500.42");
            assertThat(events.stream().filter(event -> run.equals(event.taskId())).map(SessionStreamEvent::eventType).toList())
                    .containsExactly("supervisor.draft.saved", "supervisor.draft.waiting_human", "supervisor.draft.waiting_human",
                            "supervisor.draft.waiting_human", "supervisor.draft.approved");
            assertExchangeEvidence(run, 13);
        }

        private void returnReasonSurvivesPullAndNewRevision() throws Exception {
            String run = "draft-return";
            var coordinator = coordinator();
            var saved = command(coordinator, run, "save", save()).path("draft");
            var waiting = command(coordinator, run, "submit", submit(saved));
            var decision = (ObjectNode) decision(approval(coordinator, run, waiting), "RETURN_FOR_CHANGES");
            String reason = "Please clarify the listing example.";
            decision.withObjectProperty("answers").put("reason", reason);
            var returned = command(coordinator, run, "return", decision);
            assertThat(returned.at("/failure/code").textValue()).isEqualTo("DRAFT_RETURNED");
            assertThat(returned.at("/failure/returnReason").textValue()).isEqualTo(reason);
            assertThat(returned.path("draft")).isEqualTo(saved);

            var restarted = coordinator();
            try (var ignored = authorization.open(run, "read-return", canonical.hash(canonical.json("returned draft read")))) {
                assertThat(restarted.get(ACTOR, run)).isEqualTo(returned);
            }
            var edit = ((ObjectNode) save()).put("body", "Clarified example copy");
            edit.set("expectedDraft", saved.path("ref"));
            var continued = command(restarted, run, "save-edited", edit);
            assertThat(continued.path("status").textValue()).isEqualTo("SAVED");
            assertThat(continued.at("/draft/ref/contentId")).isEqualTo(saved.at("/ref/contentId"));
            assertThat(continued.at("/draft/ref/revision").longValue()).isEqualTo(2);
            assertThat(continued.has("failure")).isFalse();
            assertThat(command(restarted, run, "return", decision)).isEqualTo(returned);
            assertThat(events.stream().noneMatch(event -> event.toString().contains(reason))).isTrue();
        }

        private void manualStudioSaveRefreshAndSubmitCurrentRevision() throws Exception {
            String run = "studio-manual-draft";
            String runPath = LocalStudioWorkflowHttp.DRAFT + "/" + run;
            String approvals = LocalStudioWorkflowHttp.APPROVALS;
            var http = new LocalStudioWorkflowHttp(json, coordinator(), null);
            var input = (ObjectNode) save();
            input.put("title", "合成手工稿").put("body", "经纪人手填的首版文案");
            JsonNode first;
            try (var ignored = authorization.open(run, "manual-save-v1", draftExecutionHash(run, "manual-save-v1", input))) {
                first = http.draftCommand(run, "manual-save-v1", input);
            }
            assertThat(first.path("status").asText()).isEqualTo("SAVED");
            assertThat(first.at("/draft/ref/revision").asLong()).isEqualTo(1);
            assertThat(first.has("approvalId")).isFalse();

            // 重开同一耐久任务只能读回保存结果；不带明确送审动作，不产生领域任务或待办。
            var reopened = new LocalStudioWorkflowHttp(json, coordinator(), null);
            int afterSave = value(marketing, "verifiedTasks");
            try (var ignored = authorization.open(run, "manual-refresh", draftExecutionHash(run, "manual-refresh", input))) {
                assertThat(reopened.read(runPath, 200, true)).isEqualTo(first);
                assertThat(reopened.read(LocalStudioWorkflowHttp.DRAFT, 200, true).path("items").valueStream()
                        .filter(row -> run.equals(row.path("runId").asText())).findFirst().orElseThrow()
                        .path("revision").asLong()).isEqualTo(1);
                assertThat(reopened.read(approvals, 200, true).path("items").valueStream()
                        .noneMatch(row -> run.equals(row.path("runId").asText()))).isTrue();
            }
            assertThat(value(marketing, "verifiedTasks")).isEqualTo(afterSave);

            var edit = input.deepCopy().put("body", "经纪人手填的修订文案");
            edit.set("expectedDraft", first.at("/draft/ref"));
            JsonNode second;
            try (var ignored = authorization.open(run, "manual-save-v2", draftExecutionHash(run, "manual-save-v2", edit))) {
                second = reopened.draftCommand(run, "manual-save-v2", edit);
            }
            assertThat(second.path("status").asText()).isEqualTo("SAVED");
            assertThat(second.at("/draft/ref/contentId")).isEqualTo(first.at("/draft/ref/contentId"));
            assertThat(second.at("/draft/ref/revision").asLong()).isEqualTo(2);
            var foreign = new LocalDraftBoundAuthorization(authority, "43", SESSION,
                    List.of("marketing.draft.write.own", "marketing.draft.review.own", "listing.read"), Map.of("BROKER", 43L));
            try (var ignored = foreign.open(run, "manual-foreign-read", draftExecutionHash(run, "manual-foreign-read", edit))) {
                reopened.read(runPath, 404, true);
            }

            var oldSubmit = submit(first.path("draft"));
            int beforeSubmit = value(marketing, "verifiedTasks");
            try (var ignored = authorization.open(run, "manual-submit-old", draftExecutionHash(run, "manual-submit-old", oldSubmit))) {
                reopened.expectDraftConflict(run, "manual-submit-old", oldSubmit, "DRAFT_REVISION_CHANGED");
                assertThat(reopened.read(runPath, 200, true)).isEqualTo(second);
            }
            assertThat(store.receipt(run, "manual-submit-old")).isNull();
            assertThat(value(marketing, "verifiedTasks")).isEqualTo(beforeSubmit);

            var submitCurrent = submit(second.path("draft"));
            String request = "manual-submit-current";
            String digest = draftExecutionHash(run, request, submitCurrent);
            JsonNode waiting;
            try (var ignored = authorization.open(run, request, digest)) {
                waiting = reopened.draftCommand(run, request, submitCurrent);
            }
            assertThat(waiting.path("status").asText()).isEqualTo("WAITING_HUMAN");
            assertThat(waiting.at("/draft/ref")).isEqualTo(second.at("/draft/ref"));
            String id = waiting.path("approvalId").textValue();
            assertThat(id).isNotBlank();
            var replay = new LocalStudioWorkflowHttp(json, coordinator(), null);
            int afterSubmit = value(marketing, "verifiedTasks");
            assertThat(afterSubmit).isGreaterThan(beforeSubmit);
            try (var ignored = authorization.open(run, request, digest)) {
                assertThat(replay.read(runPath, 200, true)).isEqualTo(waiting);
                assertThat(replay.read(approvals, 200, true).path("items").valueStream()
                        .filter(row -> run.equals(row.path("runId").asText()))
                        .map(row -> row.path("approvalId").asText()).toList()).containsExactly(id);
                assertThat(replay.draftCommand(run, request, submitCurrent)).isEqualTo(waiting);
            }
            assertThat(value(marketing, "verifiedTasks")).isEqualTo(afterSubmit);
            System.out.println("SIGNED_MANUAL_DRAFT_REFRESH_AND_SUBMIT_OK");
        }

        private JsonNode save() {
            return save("21");
        }

        private JsonNode save(String id) {
            var request = json.createObjectNode().put("type", "SAVE").put("title", "Fixture draft").put("body", "Fixture marketing copy");
            request.putObject("listingRef").put("sourceSystem", "legacy-local").put("sourceId", id);
            return request;
        }

        private JsonNode submit(JsonNode draft) {
            var command = json.createObjectNode().put("type", "SUBMIT");
            command.set("draft", draft.path("ref"));
            command.putArray("selectedAssets");
            return command;
        }

        private JsonNode approvalEvidence(String approvalId) throws Exception {
            return evidence(marketing).path("approvedRevisions").valueStream()
                    .filter(record -> approvalId.equals(record.path("approvalId").asText()))
                    .findFirst().orElseThrow(() -> new AssertionError("No Marketing approval row for " + approvalId));
        }

        private JsonNode approval(SupervisedDraftCoordinator coordinator, String run, JsonNode waiting) throws Exception {
            assertThat(waiting.path("status").asText()).isEqualTo("WAITING_HUMAN");
            try (var ignored = authorization.open(run, "read-approval", canonical.hash(canonical.json("fixture approval read")))) {
                var detail = coordinator.approval(ACTOR, waiting.path("approvalId").asText());
                assertThat(detail).isNotNull();
                return detail;
            }
        }

        private void studioReconnectUsesPersistedEvents(Path bootstrap) throws Exception {
            String run = "studio-recovery-events";
            var audit = new LocalStudioEventAudit(jdbc, json, bootstrap);
            var stream = audit.stream();
            var coordinator = new SupervisedDraftCoordinator(store, canonical, json, transport, stream);
            Files.createFile(marketing.resolve("drop-save-response"));
            var unknown = command(coordinator, run, "save-lost", save());
            assertThat(unknown.path("status").asText()).isEqualTo("RECOVERY_REQUIRED");
            int storedRevisions = value(marketing, "revision");
            int outbound = value(marketing, "verifiedTasks");
            var restartedStream = audit.stream();
            var restarted = new SupervisedDraftCoordinator(store, canonical, json, transport, restartedStream);
            var http = new LocalStudioWorkflowHttp(json, restarted, null, restartedStream);
            String correlation = canonical.hash(canonical.json("fixture Studio read and reconnect"));
            String recoveryInventory = "/agent/studio/v1/marketing-draft-recovery";
            try (var ignored = authorization.open(run, "read-lost-response", correlation)) {
                for (int i = 0; i < 2; i++) {
                    var pending = http.read(recoveryInventory, 200, true).path("items");
                    assertThat(pending.valueStream().filter(item -> run.equals(item.path("runId").asText())).toList())
                            .singleElement().satisfies(item -> {
                                assertThat(item.path("status").asText()).isEqualTo("RECOVERY_REQUIRED");
                                assertThat(item.size()).isEqualTo(3);
                            });
                    var read = http.read(LocalStudioWorkflowHttp.DRAFT + "/" + run, 200, true);
                    assertThat(read.path("status").asText()).isEqualTo("RECOVERY_REQUIRED");
                    assertThat(read.path("recoveryRequestId").asText()).isEqualTo("save-lost");
                }
                try (var before = http.openStream(run, null, 200)) {
                    assertThat(before.body()).doesNotContain("supervisor.draft.saved", "supervisor.draft.approved");
                }
            }
            assertThat(auditCursor(run, "supervisor.draft.saved")).isNull();
            assertThat(value(marketing, "verifiedTasks")).isEqualTo(outbound);
            var foreign = new LocalDraftBoundAuthorization(authority, "43", SESSION,
                    List.of("marketing.draft.review.own"), Map.of("BROKER", 43L));
            try (var ignored = foreign.open(run, "read-foreign-run", correlation)) {
                http.read(LocalStudioWorkflowHttp.DRAFT + "/" + run, 404, true);
                try (var denied = http.openStream(run, null, 403)) {
                    assertThat(denied.body()).doesNotContain("recoveryRequestId", "supervisor.draft");
                }
            }

            var recovered = command(restarted, run, "save-lost", json.createObjectNode().put("type", "RECOVER"));
            assertThat(recovered.path("status").asText()).isEqualTo("SAVED");
            assertThat(value(marketing, "revision")).isEqualTo(storedRevisions);
            assertThat(value(marketing, "verifiedTasks")).isEqualTo(outbound + 1);
            try (var ignored = authorization.open(run, "read-after-recovery", correlation)) {
                var pending = http.read(recoveryInventory, 200, true).path("items");
                assertThat(pending.valueStream().noneMatch(item -> run.equals(item.path("runId").asText()))).isTrue();
            }
            String savedCursor = auditCursor(run, "supervisor.draft.saved");
            assertThat(savedCursor).isNotBlank();
            var draft = recovered.path("draft");
            try (var ignored = authorization.open(run, "stream-before-disconnect", correlation);
                 var connected = http.openStream(run, null, 200)) {
                assertThat(connected.body()).contains("event:supervisor.draft.saved", "id:" + savedCursor);
            } // Close the connection before any further event is committed.

            var waiting = command(restarted, run, "submit-while-disconnected", submit(draft));
            var approval = approval(restarted, run, waiting);
            var reconnectStream = audit.stream(); // No connection registry, events or request receipts shared in memory.
            var reconnect = new SupervisedDraftCoordinator(store, canonical, json, transport, reconnectStream);
            var reopened = new LocalStudioWorkflowHttp(json, reconnect, null, reconnectStream);
            String waitCursor = auditCursor(run, "supervisor.draft.waiting_human");
            assertThat(waitCursor).isNotBlank();
            try (var ignored = authorization.open(run, "stream-after-disconnect", correlation);
                 var replay = reopened.openStream(run, savedCursor, 200)) {
                var body = replay.body();
                assertThat(body).contains("id:" + waitCursor, "event:supervisor.draft.waiting_human", approval.path("approvalId").asText(),
                                "\"terminal\":false")
                        .doesNotContain("event:supervisor.draft.saved", "event:supervisor.draft.approved", "Fixture marketing copy");
                assertThat(reopened.read(LocalStudioWorkflowHttp.DRAFT + "/" + run, 200, true).path("status").asText())
                        .isEqualTo("WAITING_HUMAN");
            }
            assertThat(value(marketing, "revision")).isEqualTo(storedRevisions);
            int approvals = value(marketing, "approval");
            var returned = decision(approval, "RETURN_FOR_CHANGES");
            String privateReason = "Private review details must not travel in SSE.";
            ((ObjectNode) returned.path("answers")).put("reason", privateReason);
            var outcome = command(reconnect, run, "return-while-disconnected", returned);
            assertThat(outcome.path("status").asText()).isEqualTo("FAILED");
            assertThat(outcome.at("/failure/code").asText()).isEqualTo("DRAFT_RETURNED");
            assertThat(outcome.at("/failure/returnReason").asText()).isEqualTo(privateReason);
            int afterDecision = value(marketing, "verifiedTasks");
            try (var ignored = authorization.open(run, "stream-after-return", correlation);
                 var replay = reopened.openStream(run, waitCursor, 200)) {
                assertThat(replay.body()).contains("event:supervisor.draft.failed", "\"terminal\":true")
                        .doesNotContain("event:supervisor.draft.approved", "event:supervisor.draft.waiting_human", privateReason);
                var read = reopened.read(LocalStudioWorkflowHttp.DRAFT + "/" + run, 200, true);
                assertThat(read).isEqualTo(outcome);
                assertThat(reopened.read(LocalStudioWorkflowHttp.APPROVALS, 200, true).path("items")).isEmpty();
            }
            assertThat(command(reconnect, run, "return-while-disconnected", returned)).isEqualTo(outcome);
            var recovery = json.createObjectNode().put("type", "RECOVER");
            var writer = new LocalDraftBoundAuthorization(authority, ACTOR, SESSION,
                    List.of("marketing.draft.write.own", "listing.read"), Map.of("BROKER", 41L));
            try (var ignored = writer.open(run, "return-while-disconnected",
                    draftExecutionHash(run, "return-while-disconnected", recovery))) {
                // 仍可回看本人结果，但已无审核权时不能恢复原审核命令或读取该命令回执。
                assertThat(reopened.read(LocalStudioWorkflowHttp.DRAFT + "/" + run, 200, true).path("status").asText())
                        .isEqualTo("FAILED");
                reopened.expectDraftError(run, "return-while-disconnected", recovery, 403, "PERMISSION_DENIED");
            }
            assertThat(value(marketing, "verifiedTasks")).isEqualTo(afterDecision);
            assertThat(value(marketing, "approval")).isEqualTo(approvals);
            assertThat(value(marketing, "revision")).isEqualTo(storedRevisions);
            assertThat(jdbc.queryForList("SELECT event_type FROM agent_event_audit WHERE task_id=? ORDER BY id", String.class, run))
                    .containsExactly("supervisor.draft.saved", "supervisor.draft.waiting_human", "supervisor.draft.failed");
        }

        private void expiredStudioApprovalCannotRestartTheOriginalTask(Path bootstrap) throws Exception {
            String run = "studio-recovery-expiry";
            var audit = new LocalStudioEventAudit(jdbc, json, bootstrap);
            var stream = audit.stream();
            var coordinator = new SupervisedDraftCoordinator(store, canonical, json, transport, stream);
            var saved = command(coordinator, run, "save", save());
            var waiting = command(coordinator, run, "submit", submit(saved.path("draft")));
            var approval = approval(coordinator, run, waiting);
            var click = decision(approval, "APPROVE");
            String request = "late-decision";
            var draftWriter = new LocalDraftBoundAuthorization(authority, ACTOR, SESSION,
                    List.of("marketing.draft.write.own", "listing.read"), Map.of("BROKER", 41L));
            var initialHttp = new LocalStudioWorkflowHttp(json, coordinator, null);
            int before = value(marketing, "verifiedTasks");
            try (var ignored = draftWriter.open(run, request, draftExecutionHash(run, request, click))) {
                assertThat(initialHttp.read(LocalStudioWorkflowHttp.DRAFT + "/" + run, 200, true).path("status").asText())
                        .isEqualTo("WAITING_HUMAN");
                initialHttp.read(LocalStudioWorkflowHttp.APPROVALS + "/" + approval.path("approvalId").asText(), 403, true);
                initialHttp.expectDraftError(run, request, click, 403, "PERMISSION_DENIED");
            }

            // 使用同一个耐久任务，准确走到过期时点；拒绝不能改稿或产生新的终态事件。
            var expiredClock = Clock.fixed(java.time.Instant.parse(approval.path("expiresAt").asText()), java.time.ZoneOffset.UTC);
            var restartedStream = audit.stream();
            var expired = new SupervisedDraftCoordinator(store, canonical, json, transport, restartedStream, expiredClock);
            var http = new LocalStudioWorkflowHttp(json, expired, null, restartedStream);
            try (var ignored = authorization.open(run, request, draftExecutionHash(run, request, click))) {
                assertThat(http.read(LocalStudioWorkflowHttp.DRAFT + "/" + run, 200, true).path("status").asText())
                        .isEqualTo("APPROVAL_EXPIRED");
                http.read(LocalStudioWorkflowHttp.APPROVALS + "/" + approval.path("approvalId").asText(), 404, true);
                assertThat(http.read(LocalStudioWorkflowHttp.APPROVALS, 200, true).path("items").valueStream()
                        .noneMatch(row -> run.equals(row.path("runId").asText()))).isTrue();
                http.expectDraftConflict(run, request, click, "DRAFT_APPROVAL_NOT_CURRENT");
            }
            var recover = json.createObjectNode().put("type", "RECOVER");
            try (var ignored = authorization.open(run, request, draftExecutionHash(run, request, recover))) {
                http.expectDraftConflict(run, request, recover, "DRAFT_NOT_IN_FLIGHT");
            }
            assertThat(value(marketing, "verifiedTasks")).isEqualTo(before);
            assertThat(store.receipt(run, request)).isNull();
            assertThat(jdbc.queryForList("SELECT event_type FROM agent_event_audit WHERE task_id=? ORDER BY id", String.class, run))
                    .containsExactly("supervisor.draft.saved", "supervisor.draft.waiting_human");
            System.out.println("SIGNED_DRAFT_APPROVAL_GUARDS_OK");
        }

        private String auditCursor(String run, String type) {
            return jdbc.queryForList("SELECT event_id FROM agent_event_audit WHERE task_id=? AND event_type=? ORDER BY id",
                    String.class, run, type).stream().findFirst().orElse(null);
        }

        private void assertPriceWait(JsonNode review, String amount) {
            assertThat(review.path("humanAction").asText()).isEqualTo("marketing.resolve-draft-price");
            assertThat(review.at("/view/draftPrice/amount").asText()).isEqualTo("3202500.17");
            assertThat(review.at("/view/currentListingSnapshot/askingPrice/amount").asText()).isEqualTo(amount);
        }

        private JsonNode decision(JsonNode review, String decision) {
            var command = json.createObjectNode().put("type", "DECIDE")
                    .put("approvalId", review.path("approvalId").asText()).put("decision", decision);
            command.set("subject", review.path("subject"));
            command.putObject("answers");
            return command;
        }

        private String draftExecutionHash(String run, String requestId, JsonNode command) {
            return canonical.hash(canonical.json(Map.of("kind", "supervised-marketing-draft-command-v1", "actor", ACTOR,
                    "runId", run, "sessionId", SESSION, "requestId", requestId, "command", command)));
        }

        private JsonNode command(SupervisedDraftCoordinator coordinator, String run, String requestId, JsonNode command) throws Exception {
            String digest = draftExecutionHash(run, requestId, command);
            try (var ignored = authorization.open(run, requestId, digest)) {
                if (run.startsWith("registered-listing-") || run.startsWith("studio-recovery-")) {
                    return new LocalStudioWorkflowHttp(json, coordinator, null).draftCommand(run, requestId, command);
                }
                return coordinator.command(ACTOR, run, SESSION, requestId, command);
            }
        }

        private SupervisedDraftCoordinator coordinator() {
            return new SupervisedDraftCoordinator(store, canonical, json, transport, new SessionStreamService() {
                @Override public SseEmitter subscribe(String sessionId) { throw new UnsupportedOperationException(); }
                @Override public void publish(SessionStreamEvent event) { events.add(event); }
            });
        }

        private JsonNode selectionUpdate(JsonNode ref, String actor, int status) throws Exception {
            String path = "/marketing/draft-images/drafts/" + ref.path("contentId").textValue() + "/selection-update";
            String query = "revision=" + ref.path("revision").longValue() + "&contentHash=" + ref.path("contentHash").textValue();
            var target = java.net.URI.create(LocalDraftProcesses.endpoint(marketing)).resolve(path + "?" + query);
            var permissions = List.of("marketing.draft.write.own");
            var audience = "marketing-content-service";
            var token = "fixture-marketing-draft-read";
            var body = AuthzCanonicalHash.bodyHash(new byte[0]);
            var now = java.time.Instant.now().getEpochSecond();
            var nonceBytes = new byte[32];
            new java.security.SecureRandom().nextBytes(nonceBytes);
            var nonce = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes);
            var binding = new RequestBinding("gateway", audience, "GET", path, path, AuthzWireCodec.parseQuery(query),
                    java.util.UUID.randomUUID().toString(), null, null, body, body, nonce, now, now + 60);
            Map<String, Long> identities = Map.of();
            var snapshot = AuthzSignature.sign(new AuthorizationSnapshot(actor, 1, 1, false, permissions, null, identities,
                    AuthzContract.ALGORITHM, AUTH_KEY_ID, null), authority.getPrivate());
            var hash = AuthzCanonicalHash.snapshotHash(snapshot);
            var context = AuthzSignature.sign(new AuthorizationContext(actor, 1, 0, hash, permissions, audience,
                    binding.requestId(), null, null, body, AuthzCanonicalHash.resolveRequestHash(token, binding), nonce,
                    now, now + 60, now + 300, identities, AuthzContract.ALGORITHM, AUTH_KEY_ID, null), authority.getPrivate());
            var freshness = AuthzSignature.sign(new AuthzFreshness(actor, 1, 0, AuthorizationStatus.ACTIVE, hash, now, now + 30,
                    nonce, AuthzContract.ALGORITHM, AUTH_KEY_ID, null), authority.getPrivate());
            var request = java.net.http.HttpRequest.newBuilder(target).timeout(java.time.Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + token)
                    .header(AuthzTransportHeaders.REQUEST_BINDING_HEADER, AuthzWireCodec.encodeBinding(binding))
                    .header(AuthzTransportHeaders.RESPONSE_HEADER, AuthzWireCodec.encodeResponse(new AuthzResponse(snapshot, context, freshness)))
                    .GET().build();
            var response = java.net.http.HttpClient.newHttpClient().send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as("Marketing GET status: %s", response.body()).isEqualTo(status);
            if (status == 200) assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
            return json.readTree(response.body()).path("data");
        }

        private JsonNode evidence(Path provider) throws Exception {
            return json.readTree(Files.readString(provider.resolve("evidence.json")));
        }

        private int value(Path provider, String field) throws Exception {
            var value = evidence(provider).path(field);
            assertThat(value.isIntegralNumber()).isTrue();
            return value.intValue();
        }

        private void assertExchangeEvidence(String run, int count) {
            assertThat(jdbc.queryForObject("SELECT COUNT(DISTINCT sdk_task_id) FROM agent_supervised_draft_exchange WHERE run_id=?",
                    Integer.class, run)).isEqualTo(count);
            assertThat(jdbc.queryForList("SELECT result_json FROM agent_supervised_draft_exchange WHERE run_id=?", String.class, run))
                    .hasSize(count).allSatisfy(result -> assertThat(result).doesNotContain("fixture-private-address",
                            "fixture-private-certificate", AUTH_KEY_ID, CALLER_KEY_ID, "freshness", "callerProof"));
        }
    }
}
