package com.bkanent.agent.client;

import com.bkanent.agent.authorization.AgentAuthorizationScope;
import com.bkanent.agent.config.AgentAuthorizationProperties;
import com.bkanent.common.a2a.A2aBeaconAuthentication;
import com.bkanent.common.a2a.BeaconA2aHttpClient;
import com.bkanent.common.authz.AuthorizationContext;
import com.bkanent.common.authz.AuthorizationSession;
import com.bkanent.common.authz.AuthorizationStatus;
import com.bkanent.common.authz.AuthzCanonicalHash;
import com.bkanent.common.authz.AuthzContract;
import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.common.authz.AuthzFreshness;
import com.bkanent.common.authz.AuthzRpcOperation;
import com.bkanent.common.authz.AuthzSignature;
import com.bkanent.common.authz.AuthzWireCodec;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.a2a.client.A2AClient;
import io.a2a.http.A2AHttpClient;
import io.a2a.http.A2AHttpResponse;
import io.a2a.spec.A2AServerException;
import io.a2a.spec.MessageSendParams;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Answers;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

class SupervisedWorkflowTransportTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String LISTING = "listing-agent";
    private static final String MARKETING = "marketing-agent";
    private static final String READ = "listing.read";
    private static final String WRITE = "marketing.draft.write.own";
    private static final String REVIEW = "marketing.draft.review.own";
    private static final String SNAPSHOT = "listing.snapshot.read";
    private static final String SUBMIT = "marketing.draft.submit";
    private static final String LISTING_URI = "https://listing.internal.invalid:8443/a2a";
    private static final String MARKETING_URI = "https://marketing.internal.invalid/a2a";
    private static final String TASK = "physical-1";
    private static final String CONTEXT = "bound-session";
    private static final String RUN = "bound-run";

    @ParameterizedTest
    @ValueSource(strings = {"http://private.invalid/a2a", "https://user@private.invalid/a2a", "/a2a",
            "https://private.invalid/a2a/", "https://private.invalid/./a2a", "https://private.invalid/%612a",
            "https://private.invalid/a2a?", "https://private.invalid/a2a#", "https:///a2a",
            "https://private.invalid:0/a2a", "https://private.invalid:/a2a", "https://private.invalid:65536/a2a"})
    void rejectsAnythingOtherThanConfiguredHttpsA2aEndpoint(String value) {
        assertThatThrownBy(() -> SupervisedWorkflowTransport.pinnedUri(value)).isInstanceOf(IllegalArgumentException.class);
        assertThat(SupervisedWorkflowTransport.pinnedUri(LISTING_URI)).isEqualTo(URI.create(LISTING_URI));
    }

    @Test
    void rejectsMissingPinsScopeAndIncorrectScopeOrDispatchBeforeMakingAnyCall() throws Exception {
        var factory = mock(SupervisedWorkflowTransport.ClientFactory.class);
        var disabled = new SupervisedWorkflowTransport(JSON, new AgentAuthorizationProperties(), "", "", factory);
        assertThat(disabled.configured()).isFalse();
        assertThatThrownBy(() -> disabled.exchange(LISTING, READ, TASK, CONTEXT, listingRequest()))
                .isInstanceOf(SupervisedWorkflowTransport.TransportException.class);
        var fixture = fixture();
        var transport = fixture.transport(factory);
        assertThatThrownBy(() -> transport.exchange(LISTING, READ, TASK, CONTEXT, listingRequest()))
                .isInstanceOf(AuthzException.class);
        try (var ignored = AgentAuthorizationScope.open(fixture.entry())) {
            assertThatThrownBy(() -> transport.exchange(LISTING, READ, TASK, "other-context", listingRequest()))
                    .isInstanceOf(AuthzException.class);
            assertThatThrownBy(() -> transport.exchange(LISTING, READ, TASK, CONTEXT, listingRequest().put("workflowId", "other-run")))
                    .isInstanceOf(AuthzException.class);
            assertThatThrownBy(() -> transport.exchange(LISTING, "listing.read.all", TASK, CONTEXT, listingRequest()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> transport.exchange(MARKETING, REVIEW, TASK, CONTEXT, submitRequest()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> transport.exchange(MARKETING, WRITE, TASK, CONTEXT, humanResume()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> transport.exchange(LISTING, READ, TASK, CONTEXT, listingRequest().put("contractVersion", "1.1")))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        verifyNoInteractions(factory);
    }

    @Test
    void exactComparisonReadDelegatesOnlyReadAndRequiresSeparateSourceScope() throws Exception {
        String op="compare.report.read.own",action="listing.comparison.read";
        var request=envelope("REQUEST",action,"supervisor",LISTING,"history-read-42").put("idempotencyKey","history-read-42");
        request.putObject("payload").put("reportId","original-report");
        var fixture=fixture(List.of(op,READ),Map.of());
        var client=mock(A2AClient.class);
        when(client.sendMessage(anyString(),any(MessageSendParams.class))).thenThrow(new A2AServerException("controlled transport boundary"));
        var transport=fixture.transport((uri,identity,timeout)->{
            assertThat(uri).isEqualTo(URI.create(LISTING_URI));
            assertThat(identity.get().operation()).isEqualTo(op);
            return client;
        });
        try(var scope=AgentAuthorizationScope.open(fixture.entry())){
            assertThatThrownBy(()->transport.exchangeListingComparisonRead(TASK,CONTEXT,request)).isInstanceOf(SupervisedWorkflowTransport.TransportException.class);
            assertThatThrownBy(()->transport.exchangeListingComparisonRead(TASK,"other-session",request)).isInstanceOf(AuthzException.class);
            assertThatThrownBy(()->transport.exchange(LISTING,READ,TASK,CONTEXT,request)).isInstanceOf(IllegalArgumentException.class);
        }
        org.mockito.Mockito.verify(client,org.mockito.Mockito.times(1)).sendMessage(anyString(),any(MessageSendParams.class));
        for(var insufficient:List.of(List.of(READ),List.of(op))){
            var denied=fixture(insufficient,Map.of());var unused=mock(SupervisedWorkflowTransport.ClientFactory.class);
            try(var scope=AgentAuthorizationScope.open(denied.entry())){
                assertThatThrownBy(()->denied.transport(unused).exchangeListingComparisonRead(TASK,CONTEXT,request)).isInstanceOf(AuthzException.class);
            }
            verifyNoInteractions(unused);
        }
    }

    @Test
    void actualFixedTransportPreservesOnlyServerHistoricalReference() throws Exception {
        var fixture=fixture(List.of("customer.match.own","listing.read"),Map.of());
        var request=envelope("REQUEST","customer.listings.match","supervisor","customer-agent","history-message").put("idempotencyKey","history-idem");
        var payload=request.putObject("payload").put("customerId","123");
        payload.putObject("runtime").put("expectedRevision",1).put("previousRunId","old-run").put("previousRuntimeRef","runtime:1:1:1:"+"a".repeat(64));
        String marker="history-demand:fb9e0bc2-1f2b-4f7b-8a8f-777777777777:2";
        payload.putObject("criteria").putArray("provenanceRefs").add(marker);
        var wire=mock(A2AClient.class);
        when(wire.sendMessage(anyString(),any(MessageSendParams.class))).thenAnswer(call->{
            var actual=JSON.valueToTree(((io.a2a.spec.DataPart)call.getArgument(1,MessageSendParams.class).message().getParts().get(0)).getData());
            assertThat(actual.at("/payload/criteria/provenanceRefs/0").textValue()).isEqualTo(marker);
            assertThat(actual.at("/payload/runtime/previousRuntimeRef").textValue()).isEqualTo("runtime:1:1:1:"+"a".repeat(64));
            assertThat(actual.at("/payload/runtime/previousCriteria").isMissingNode()).isTrue();
            throw new io.a2a.spec.A2AServerException("synthetic transport boundary");
        });
        var transport=new SupervisedWorkflowTransport(JSON,fixture.config(),"","","https://customer.internal.invalid/a2a",(uri,identity,timeout)->wire);
        try(var scope=AgentAuthorizationScope.open(fixture.entry())){
            assertThatThrownBy(()->transport.exchangeCustomerMatch(TASK,CONTEXT,request)).isInstanceOf(SupervisedWorkflowTransport.TransportException.class);
        }
        org.mockito.Mockito.verify(wire).sendMessage(anyString(),any(MessageSendParams.class));
        System.out.println("CUSTOMER44_ACTUAL_SUPERVISED_TRANSPORT_HISTORICAL_REF_NOT_STRIPPED_NO_PREVIOUS_CRITERIA_OK");
    }

    @Test
    void exactCustomerMatchUsesCurrentOwnOrAllWithoutMarketingOrListingAndRejectsWrongFacts() throws Exception {
        String customer="customer-agent", action="customer.listings.match", uriValue="https://customer.internal.invalid/a2a";
        var request=envelope("REQUEST",action,"supervisor",customer,"customer-request").put("idempotencyKey","customer-idem");
        request.putObject("payload").put("customerId","123");
        var res=envelope("RESULT",action,customer,"supervisor","customer-wait").put("inReplyTo","customer-request")
                .put("status","WAITING_HUMAN");
        var payload=res.putObject("payload").put("challengeId","confirm-criteria").put("humanAction","customer.match.confirm-criteria");
        payload.putObject("subject").put("resourceType","customer-profile").put("resourceId","123").put("revision","1");
        payload.putArray("allowedDecisions").add("CONFIRM");
        payload.putObject("view").put("customerId","123").putArray("requiredConfirmation").add("regionRefs").add("budgetUpperYuan");
        for(var permission:List.of("customer.match.own","customer.match.all")){
            var fixture=fixture(List.of(permission),Map.of());
            var client=mock(A2AClient.class);
            when(client.sendMessage(anyString(),any(MessageSendParams.class))).thenAnswer(call->
                    JSON.treeToValue(JSON.createObjectNode().put("id",call.<String>getArgument(0))
                        .set("result",task(customer,"input-required","business-wait",TASK,CONTEXT,res)),io.a2a.spec.SendMessageResponse.class));
            var transport=new SupervisedWorkflowTransport(JSON,fixture.config(),"","",uriValue,(uri,identity,timeout)->{
                assertThat(uri).isEqualTo(URI.create(uriValue));
                assertThat(identity.get().operation()).isEqualTo(permission);
                return client;
            });
            try(var scope=AgentAuthorizationScope.open(fixture.entry())){
                assertThat(transport.customerMatchingConfigured()).isTrue();
                assertThat(transport.configured()).isFalse();
                assertThat(transport.exchangeCustomerMatch(TASK,CONTEXT,request)).isEqualTo(res);
                var wrong=res.deepCopy();((ObjectNode)wrong.at("/payload/view")).put("customerId","124");
                when(client.sendMessage(anyString(),any(MessageSendParams.class))).thenAnswer(call->
                    JSON.treeToValue(JSON.createObjectNode().put("id",call.<String>getArgument(0))
                        .set("result",task(customer,"input-required","business-wait",TASK,CONTEXT,wrong)),io.a2a.spec.SendMessageResponse.class));
                assertThatThrownBy(()->transport.exchangeCustomerMatch(TASK,CONTEXT,request))
                        .isInstanceOf(SupervisedWorkflowTransport.ProtocolException.class);
            }
        }
        var noMatch=fixture(List.of("customer.read.all"),Map.of());
        var noMatchSession=noMatch.entry().session();
        doThrow(new AuthzException(AuthzErrorCode.PERMISSION_DENIED)).when(noMatchSession).requirePermission("customer.match.own");
        var clientFactory=mock(SupervisedWorkflowTransport.ClientFactory.class);
        var transport=new SupervisedWorkflowTransport(JSON,noMatch.config(),"","",uriValue,clientFactory);
        try(var scope=AgentAuthorizationScope.open(noMatch.entry())){
            assertThatThrownBy(()->transport.exchangeCustomerMatch(TASK,CONTEXT,request)).isInstanceOf(AuthzException.class);
        }
        verifyNoInteractions(clientFactory);
    }

    @Test
    void matchingExtractsOnlyOriginalBoundBuyerUserMessageAndRetainsExactProvenance() throws Exception {
        var fixture=fixture(List.of("customer.match.own"),Map.of());
        when(fixture.entry().requireActor(null)).thenReturn("7");
        var jdbc=new org.springframework.jdbc.core.JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:mem:"+java.util.UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa",""));
        jdbc.execute("CREATE TABLE agent_orchestration_run(run_id VARCHAR(128) PRIMARY KEY,user_id VARCHAR(64),request_json CLOB,lease_until_ms BIGINT)");
        var original=new com.bkanent.agent.orchestration.OrchestrationStore(jdbc,JSON);
        String spoken="天河区，总价不超过 300 万，明确三房两厅";
        original.register(RUN,new com.bkanent.agent.model.distributed.SupervisorTaskRequest(CONTEXT,"7","orig",null,spoken,Map.of("customerId","123"),"studio",false));
        var extractor=new CustomerMatchDialogueCriteria(original,JSON);
        var envelope=envelope("REQUEST","customer.listings.match","supervisor","customer-agent","msg-22").put("idempotencyKey","match-22");
        envelope.putObject("payload").put("customerId","123");
        try(var scope=AgentAuthorizationScope.open(fixture.entry())){
            var enriched=extractor.enrich(envelope);
            assertThat(enriched.at("/payload/criteria/budgetUpperYuan").textValue()).isEqualTo("3000000");
            assertThat(enriched.at("/payload/criteria/exactLayout/bedrooms").intValue()).isEqualTo(3);
            assertThat(enriched.at("/payload/regionMentions/0").textValue()).isEqualTo("天河区");
            assertThat(enriched.at("/payload/criteria/regionRefs").isMissingNode()).isTrue();
            assertThat(enriched.at("/payload/criteria/provenanceRefs/0").textValue()).isEqualTo("dialogue:"+RUN+":123:"+AuthzCanonicalHash.bodyHash(spoken.getBytes(StandardCharsets.UTF_8)));
            assertThat(enriched.toString()).doesNotContain(spoken);
            assertThat(envelope.at("/payload/criteria").isMissingNode()).isTrue();
            var client=mock(A2AClient.class);
            when(client.sendMessage(anyString(),any(MessageSendParams.class))).thenAnswer(call->{
                var actual=JSON.valueToTree(((io.a2a.spec.DataPart)call.getArgument(1,MessageSendParams.class).message().getParts().get(0)).getData());
                assertThat(actual).isEqualTo(enriched);
                var reply=envelope("RESULT","customer.listings.match","customer-agent","supervisor","result-22")
                        .put("inReplyTo","msg-22").put("status","WAITING_HUMAN");
                var p=reply.putObject("payload").put("challengeId","challenge-22").put("humanAction","customer.match.confirm-criteria");
                p.putObject("subject").put("resourceType","customer-profile").put("resourceId","123").put("revision","1");
                p.putArray("allowedDecisions").add("CONFIRM");
                var view=p.putObject("view").put("customerId","123");
                view.set("confirmedCriteria",actual.at("/payload/criteria"));view.set("regionMentions",actual.at("/payload/regionMentions"));
                view.putArray("requiredConfirmation").add("regionRefs");
                return JSON.treeToValue(JSON.createObjectNode().put("id",call.<String>getArgument(0)).set("result",
                        task("customer-agent","input-required","business-wait",TASK,CONTEXT,reply)),io.a2a.spec.SendMessageResponse.class);
            });
            var transport=new SupervisedWorkflowTransport(JSON,fixture.config(),"","","https://customer.internal.invalid/a2a",(uri,identity,timeout)->client);
            transport.bindCustomerMatchDialogue(extractor);
            var wait=transport.exchangeCustomerMatch(TASK,CONTEXT,envelope);
            assertThat(wait.at("/payload/view/confirmedCriteria/budgetUpperYuan").textValue()).isEqualTo("3000000");
            assertThat(wait.at("/payload/view/requiredConfirmation/0").textValue()).isEqualTo("regionRefs");
            var bad=wait.deepCopy();((ObjectNode)bad.at("/payload/view/confirmedCriteria")).put("budgetUpperYuan","3500000");
            when(client.sendMessage(anyString(),any(MessageSendParams.class))).thenAnswer(call->JSON.treeToValue(
                    JSON.createObjectNode().put("id",call.<String>getArgument(0)).set("result",task("customer-agent","input-required","business-wait",TASK,CONTEXT,bad)),
                    io.a2a.spec.SendMessageResponse.class));
            assertThatThrownBy(()->transport.exchangeCustomerMatch(TASK,CONTEXT,envelope)).isInstanceOf(SupervisedWorkflowTransport.ProtocolException.class);
            var wrong=envelope.deepCopy();((ObjectNode)wrong.path("payload")).put("customerId","124");
            assertThatThrownBy(()->extractor.enrich(wrong)).isInstanceOf(AuthzException.class);
            var explicit=envelope.deepCopy();((ObjectNode)explicit.path("payload")).putObject("criteria").put("budgetUpperYuan","2800000");
            assertThat(extractor.enrich(explicit).at("/payload/criteria/budgetUpperYuan").textValue()).isEqualTo("2800000");
        }
        var precise=CustomerMatchDialogueCriteria.extract("行政区代码440106，预算250-300万，三房两厅");
        assertThat(precise.region()).isEqualTo("440106");assertThat(precise.budget()).isEqualTo("3000000");
        assertThat(CustomerMatchDialogueCriteria.extract("预算350-300万").budget()).isNull();
        assertThat(CustomerMatchDialogueCriteria.extract("预算300万，预算350万").budget()).isNull();
        assertThat(CustomerMatchDialogueCriteria.extract("预算300").budget()).isNull();
        assertThat(CustomerMatchDialogueCriteria.extract("总价300万").budget()).isNull();
        assertThat(CustomerMatchDialogueCriteria.extract("预算300万").budget()).isNull();
        assertThat(CustomerMatchDialogueCriteria.extract("预算上限300万").budget()).isEqualTo("3000000");
        assertThat(CustomerMatchDialogueCriteria.extract("预算0-300万").budget()).isEqualTo("3000000");
        assertThat(CustomerMatchDialogueCriteria.extract("不要三房两厅").layout()).isNull();
        System.out.println("CUSTOMER22_ORIGINAL_H2_USER_MESSAGE_PRECISE_PROVENANCE_AND_AMBIGUOUS_REGION_WAIT_OK");
    }

    @Test
    void refreshAcceptsOnlyAWriteRequestToPinnedMarketingWithoutListing() throws Exception {
        var fixture = fixture(List.of(WRITE), Map.of());
        var client = mock(A2AClient.class);
        String action = "marketing.draft.refresh-images";
        var request = envelope("REQUEST", action, "supervisor", MARKETING, "refresh-request").put("idempotencyKey", "refresh");
        request.putObject("payload").set("draft", submitRequest().at("/payload/draft"));
        var rejected = envelope("RESULT", action, MARKETING, "supervisor", "refresh-failed")
                .put("status", "FAILED").put("inReplyTo", "refresh-request");
        rejected.putObject("payload").put("code", "DRAFT_IMAGE_REFRESH_CONFLICT").put("message", "Cannot refresh").put("recovery", "NONE");
        when(client.sendMessage(anyString(), any(MessageSendParams.class))).thenAnswer(call ->
                JSON.treeToValue(JSON.createObjectNode().put("id", call.<String>getArgument(0))
                        .set("result", task(MARKETING, "failed", "result", TASK, CONTEXT, rejected)),
                        io.a2a.spec.SendMessageResponse.class));
        var transport = new SupervisedWorkflowTransport(JSON, fixture.config(), "", MARKETING_URI, (uri, identity, timeout) -> {
            assertThat(uri).isEqualTo(URI.create(MARKETING_URI));
            assertThat(identity.get().operation()).isEqualTo(WRITE);
            return client;
        });
        try (var ignored = AgentAuthorizationScope.open(fixture.entry())) {
            assertThat(transport.configured()).isFalse();
            assertThatThrownBy(() -> transport.exchange(MARKETING, REVIEW, TASK, CONTEXT, request))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> transport.exchange(MARKETING, WRITE, TASK, CONTEXT, request.deepCopy().put("kind", "RESUME_DOMAIN")))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> transport.exchange(LISTING, WRITE, TASK, CONTEXT, request))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(transport.exchange(MARKETING, WRITE, TASK, CONTEXT, request)).isEqualTo(rejected);
        }
        org.mockito.Mockito.verify(client).sendMessage(anyString(), any(MessageSendParams.class));
    }

    @Test
    void usesOfficialSdkAndSignsOnlyTheExactWirePostWithoutCardOrBodyCredentials() throws Exception {
        var fixture = fixture();
        var wire = mock(A2AHttpClient.class);
        var post = mock(A2AHttpClient.PostBuilder.class, Answers.RETURNS_SELF);
        var response = mock(A2AHttpResponse.class);
        var headers = new java.util.HashMap<String, String>();
        var rpcBody = new AtomicReference<String>();
        when(wire.createPost()).thenReturn(post);
        when(post.addHeader(anyString(), anyString())).thenAnswer(call -> {
            headers.put(call.getArgument(0), call.getArgument(1));
            return post;
        });
        when(post.body(anyString())).thenAnswer(call -> { rpcBody.set(call.getArgument(0)); return post; });
        when(post.post()).thenReturn(response);
        when(response.success()).thenReturn(true);
        when(response.body()).thenAnswer(call -> {
            JsonNode rpc = JSON.readTree(rpcBody.get());
            var reply = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", rpc.path("id").textValue());
            reply.set("result", task(LISTING, "completed", "result", TASK, CONTEXT, listingResult()));
            return reply.toString();
        });
        var beacon = mock(A2aBeaconAuthentication.class);
        var transport = fixture.transport((uri, identity, timeout) -> {
            assertThat(uri).isEqualTo(URI.create(LISTING_URI));
            return new A2AClient(new BeaconA2aHttpClient(wire, beacon, identity), uri.toString());
        });
        try (var ignored = AgentAuthorizationScope.open(fixture.entry())) {
            assertThat(transport.exchange(LISTING, READ, TASK, CONTEXT, listingRequest())).isEqualTo(listingResult());
        }
        org.mockito.Mockito.verify(post).url(LISTING_URI);
        org.mockito.Mockito.verify(wire, org.mockito.Mockito.never()).createGet();
        verifyNoInteractions(beacon);
        var rpc = JSON.readTree(rpcBody.get());
        assertThat(rpc.path("method").asText()).isEqualTo("message/send");
        assertThat(rpc.at("/params/configuration/blocking").asBoolean()).isTrue();
        assertThat(rpc.at("/params/message/parts/0/data")).isEqualTo(listingRequest());
        assertThat(rpc.at("/params/message/parts").size()).isEqualTo(1);
        assertThat(rpcBody.get()).doesNotContain("permissionRevision", "callerProof", "keyId", "snapshotHash");
        assertThat(headers).containsKey(BeaconA2aHttpClient.AUTHORIZATION_HEADER)
                .doesNotContainKeys(BeaconA2aHttpClient.BEACON_HEADER, BeaconA2aHttpClient.BINDING_HEADER);
        var signed = AuthzWireCodec.decodeDelegatedAuthorizationRequest(headers.get(BeaconA2aHttpClient.AUTHORIZATION_HEADER));
        var binding = signed.binding();
        assertThat(binding.taskId()).isEqualTo(TASK);
        assertThat(binding.runId()).isEqualTo(RUN);
        assertThat(binding.requestId()).isEqualTo(rpc.path("id").textValue());
        assertThat(binding.operations()).containsExactly(READ);
        assertThat(binding.bodyHash()).isEqualTo(AuthzCanonicalHash.bodyHash(rpcBody.get().getBytes(StandardCharsets.UTF_8)));
        AuthzSignature.verifyCallerProof(signed.callerProof(), "agent-service", "listing-master-service",
                AuthzRpcOperation.VALIDATE_DELEGATION, binding.requestId(),
                AuthzCanonicalHash.delegationRequestHash(signed.context(), binding), binding.nonce(),
                Set.of(AuthzRpcOperation.VALIDATE_DELEGATION), Map.of("agent-test", fixture.key().getPublic()), Instant.now());
    }

    @Test
    void acceptsBusinessWaitOnlyWithMatchingInputRequiredTaskAndSingleWaitArtifact() throws Exception {
        var fixture = fixture();
        var client = mock(A2AClient.class);
        var good = task(MARKETING, "input-required", "business-wait", TASK, CONTEXT, domainWait());
        var remote = new AtomicReference<>(good);
        when(client.sendMessage(anyString(), any(MessageSendParams.class))).thenAnswer(call ->
                JSON.treeToValue(JSON.createObjectNode().put("id", call.<String>getArgument(0))
                        .set("result", remote.get()), io.a2a.spec.SendMessageResponse.class));
        var transport = fixture.transport((uri, identity, timeout) -> {
            assertThat(uri).isEqualTo(URI.create(MARKETING_URI));
            assertThat(identity.get().operation()).isEqualTo(WRITE);
            return client;
        });
        try (var ignored = AgentAuthorizationScope.open(fixture.entry())) {
            assertThat(transport.exchange(MARKETING, WRITE, TASK, CONTEXT, submitRequest())).isEqualTo(domainWait());
            var mixed = good.deepCopy();
            mixed.withArray("artifacts").add(mixed.at("/artifacts/0").deepCopy());
            var wrapper = good.deepCopy();
            ((ObjectNode) wrapper.at("/artifacts/0/parts/0")).set("data", JSON.createObjectNode().set("result", domainWait()));
            for (ObjectNode invalid : List.of(mixed, wrapper,
                    task(MARKETING, "completed", "business-wait", TASK, CONTEXT, domainWait()),
                    task(MARKETING, "input-required", "result", TASK, CONTEXT, domainWait()),
                    task(MARKETING, "input-required", "business-wait", "other-task", CONTEXT, domainWait()),
                    task(MARKETING, "input-required", "business-wait", TASK, "other-context", domainWait()),
                    task(MARKETING, "input-required", "business-wait", TASK, CONTEXT, domainWait().put("inReplyTo", "other")))) {
                remote.set(invalid);
                assertThatThrownBy(() -> transport.exchange(MARKETING, WRITE, TASK, CONTEXT, submitRequest()))
                        .isInstanceOf(SupervisedWorkflowTransport.ProtocolException.class);
            }
        }
    }

    @Test
    void mapsSdkFailuresWithoutRemoteDetailsAndRequiresExactPermissionForResume() throws Exception {
        var fixture = fixture();
        var client = mock(A2AClient.class);
        when(client.sendMessage(anyString(), any(MessageSendParams.class))).thenThrow(new A2AServerException("private remote body"));
        var usedOperation = new AtomicReference<String>();
        var transport = fixture.transport((uri, identity, timeout) -> { usedOperation.set(identity.get().operation()); return client; });
        try (var ignored = AgentAuthorizationScope.open(fixture.entry())) {
            assertThatThrownBy(() -> transport.exchange(MARKETING, REVIEW, TASK, CONTEXT, humanResume()))
                    .isInstanceOf(SupervisedWorkflowTransport.TransportException.class).hasNoCause()
                    .hasMessageNotContaining("private remote body");
            assertThat(usedOperation.get()).isEqualTo(REVIEW);
            var session = fixture.entry().session();
            doAnswer(call -> { throw new AuthzException(AuthzErrorCode.PERMISSION_DENIED); })
                    .when(session).requirePermission(eq(REVIEW));
            assertThatThrownBy(() -> transport.exchange(MARKETING, REVIEW, TASK, CONTEXT, humanResume()))
                    .isInstanceOf(AuthzException.class);
        }
        org.mockito.Mockito.verify(client).sendMessage(anyString(), any(MessageSendParams.class));
    }

    @Test
    @Timeout(5)
    void cancelsStalledBodyAndRejectsLateCompletionWithoutRetry() throws Exception {
        var fixture = fixture();
        var wire = mock(HttpClient.class);
        var stalled = new CompletableFuture<HttpResponse<String>>();
        var finishBody = new AtomicReference<Runnable>();
        when(wire.sendAsync(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenAnswer(call -> {
                    HttpRequest request = call.getArgument(0);
                    assertThat(request.uri()).isEqualTo(URI.create(LISTING_URI));
                    assertThat(request.method()).isEqualTo("POST");
                    assertThat(request.timeout()).contains(Duration.ofMillis(50));
                    assertThat(request.headers().firstValue(BeaconA2aHttpClient.AUTHORIZATION_HEADER)).isPresent();
                    var response = mock(HttpResponse.ResponseInfo.class);
                    when(response.statusCode()).thenReturn(200);
                    when(response.headers()).thenReturn(HttpHeaders.of(Map.of("Content-Type", List.of("application/json")),
                            (name, value) -> true));
                    when(response.version()).thenReturn(HttpClient.Version.HTTP_2);
                    HttpResponse.BodyHandler<String> handler = call.getArgument(1);
                    var subscriber = handler.apply(response); // 200 headers arrive; the body has not finished.
                    subscriber.onSubscribe(mock(Flow.Subscription.class));
                    subscriber.onNext(List.of(ByteBuffer.wrap("{".getBytes(StandardCharsets.UTF_8))));
                    var body = subscriber.getBody().toCompletableFuture();
                    assertThat(body.isDone()).isFalse();
                    finishBody.set(() -> {
                        subscriber.onNext(List.of(ByteBuffer.wrap("}".getBytes(StandardCharsets.UTF_8))));
                        subscriber.onComplete();
                        assertThat(body.join()).isEqualTo("{}");
                        assertThat(stalled.complete(null)).isFalse();
                    });
                    return stalled;
                });
        var official = SupervisedWorkflowTransport.officialClients(mock(A2aBeaconAuthentication.class), wire);
        var transport = fixture.transport((uri, identity, timeout) -> {
            assertThat(timeout.get()).isEqualTo(Duration.ofSeconds(10));
            return official.create(uri, identity, () -> Duration.ofMillis(50));
        });
        try (var ignored = AgentAuthorizationScope.open(fixture.entry())) {
            assertThatThrownBy(() -> transport.exchange(LISTING, READ, TASK, CONTEXT, listingRequest()))
                    .isInstanceOf(SupervisedWorkflowTransport.TransportException.class).hasNoCause();
        }
        assertThat(stalled.isCancelled()).isTrue();
        finishBody.get().run();
        org.mockito.Mockito.verify(wire).sendAsync(any(HttpRequest.class), any());
        org.mockito.Mockito.verifyNoMoreInteractions(wire);
    }

    @Test
    void clipsWireDeadlineToCurrentAuthLeaseAndFailsClosedWhenExpired() throws Exception {
        var fixture = fixture();
        var wire = mock(HttpClient.class);
        when(wire.sendAsync(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenAnswer(call -> {
                    HttpRequest request = call.getArgument(0);
                    var timeout = request.timeout().orElseThrow();
                    assertThat(timeout).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(8));
                    return CompletableFuture.failedFuture(new HttpConnectTimeoutException("private peer details"));
                });
        var transport = fixture.transport(SupervisedWorkflowTransport.officialClients(mock(A2aBeaconAuthentication.class), wire));
        var session = fixture.entry().session();
        try (var ignored = AgentAuthorizationScope.open(fixture.entry())) {
            when(session.effectiveDeadlineEpochSecond()).thenReturn(Instant.now().plusSeconds(8).getEpochSecond());
            assertThatThrownBy(() -> transport.exchange(LISTING, READ, TASK, CONTEXT, listingRequest()))
                    .isInstanceOf(SupervisedWorkflowTransport.TransportException.class).hasNoCause()
                    .hasMessageNotContaining("private peer details");
            when(session.effectiveDeadlineEpochSecond()).thenReturn(Instant.now().getEpochSecond());
            assertThatThrownBy(() -> transport.exchange(LISTING, READ, TASK, CONTEXT, listingRequest()))
                    .isInstanceOf(AuthzException.class);
        }
        org.mockito.Mockito.verify(wire).sendAsync(any(HttpRequest.class), any());
        org.mockito.Mockito.verifyNoMoreInteractions(wire);
    }

    @Test
    @Timeout(5)
    void cancelsInterruptedPostAndPreservesTheCallerInterrupt() throws Exception {
        var fixture = fixture();
        var wire = mock(HttpClient.class);
        var pending = new CompletableFuture<HttpResponse<String>>();
        when(wire.sendAsync(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenAnswer(call -> {
                    Thread.currentThread().interrupt();
                    return pending;
                });
        var transport = fixture.transport(SupervisedWorkflowTransport.officialClients(mock(A2aBeaconAuthentication.class), wire));
        try (var ignored = AgentAuthorizationScope.open(fixture.entry())) {
            assertThatThrownBy(() -> transport.exchange(LISTING, READ, TASK, CONTEXT, listingRequest()))
                    .isInstanceOf(SupervisedWorkflowTransport.TransportException.class).hasNoCause();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(pending.isCancelled()).isTrue();
        org.mockito.Mockito.verify(wire).sendAsync(any(HttpRequest.class), any());
        org.mockito.Mockito.verifyNoMoreInteractions(wire);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void publicationUsesOnlyPinnedMarketingAndOneExactSignedDepartmentOperation(boolean followUp) throws Exception {
        String prepare = SupervisedWorkflowTransport.PUBLICATION_PREPARE;
        String publish = SupervisedWorkflowTransport.PUBLICATION_PUBLISH;
        String action = SupervisedWorkflowTransport.PUBLICATION;
        var request = envelope("REQUEST", action, "supervisor", MARKETING, "prepare").put("idempotencyKey", "prepare-key");
        var payload = request.putObject("payload").put("platform", "XIAOHONGSHU");
        if (followUp) payload.put("followUpTaskId", "marketing:original-task.1");
        payload.putObject("approvedDraft").put("contentId", "draft-1").put("revision", followUp ? 2 : 1)
                .put("contentHash", "a".repeat(64));
        var resume = humanResume().put("action", action);
        ((ObjectNode) resume.get("payload")).put("decision", "PUBLISH").put("humanAction", "marketing.restore-channel-login");
        var fixture = fixture(List.of(prepare), Map.of("DEPARTMENT", 17L, "STORE", 22L));
        var client = mock(A2AClient.class);
        when(client.sendMessage(anyString(), any(MessageSendParams.class))).thenAnswer(call -> {
            var message = call.getArgument(1, MessageSendParams.class).message();
            assertThat(message.getTaskId()).isEqualTo(TASK);
            var data = (io.a2a.spec.DataPart) message.getParts().get(0);
            assertThat(JSON.<JsonNode>valueToTree(data.getData())).isEqualTo(request);
            throw new A2AServerException("controlled");
        });
        var transport = new SupervisedWorkflowTransport(JSON, fixture.config(), "", MARKETING_URI, (uri, identity, timeout) -> {
            assertThat(uri).isEqualTo(URI.create(MARKETING_URI));
            assertThat(identity.get().operation()).isEqualTo(prepare);
            return client;
        });
        assertThat(transport.publicationConfigured()).isTrue();
        assertThat(transport.configured()).isFalse();
        try (var ignored = AgentAuthorizationScope.open(fixture.entry())) {
            assertThatThrownBy(() -> transport.exchangePublication(17, prepare, TASK, CONTEXT, request))
                    .isInstanceOf(SupervisedWorkflowTransport.TransportException.class);
            assertThatThrownBy(() -> transport.exchange(MARKETING, prepare, TASK, CONTEXT, request))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> transport.exchangePublication(22, prepare, TASK, CONTEXT, request))
                    .isInstanceOf(AuthzException.class);
            assertThatThrownBy(() -> transport.exchangePublication(17, publish, TASK, CONTEXT, request))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> transport.exchangePublication(17, publish, TASK, CONTEXT, resume))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (var bad : List.of(fixture(List.of(prepare, publish), Map.of("DEPARTMENT", 17L)),
                fixture(List.of(prepare), Map.of("STORE", 17L)))) {
            try (var ignored = AgentAuthorizationScope.open(bad.entry())) {
                assertThatThrownBy(() -> transport.exchangePublication(17, prepare, TASK, CONTEXT, request))
                        .isInstanceOf(AuthzException.class);
            }
        }
        org.mockito.Mockito.verify(client).sendMessage(anyString(), any(MessageSendParams.class));
        org.mockito.Mockito.verifyNoMoreInteractions(client);
    }

    @Test
    void positiveVerificationIsRequestOnlyWithEitherExactPublicationReviewPermission() throws Exception {
        String action = SupervisedWorkflowTransport.PUBLICATION_VERIFY;
        String publish = SupervisedWorkflowTransport.PUBLICATION_PUBLISH;
        String manage = SupervisedWorkflowTransport.PUBLICATION_MANAGE;
        var request = envelope("REQUEST", action, "supervisor", MARKETING, "verify").put("idempotencyKey", "verify-key");
        request.putObject("payload").put("attemptId", "attempt-1").put("expectedAttemptVersion", 1)
                .put("reason", "Saw original post").put("externalPublishId", "post-1");
        for (String operation : List.of(publish, manage)) {
            var fixture = fixture(List.of(operation), Map.of("DEPARTMENT", 17L));
            var client = mock(A2AClient.class);
            when(client.sendMessage(anyString(), any(MessageSendParams.class))).thenThrow(new A2AServerException("controlled"));
            var transport = new SupervisedWorkflowTransport(JSON, fixture.config(), "", MARKETING_URI, (uri, identity, timeout) -> {
                assertThat(uri).isEqualTo(URI.create(MARKETING_URI));
                assertThat(identity.get().operation()).isEqualTo(operation);
                return client;
            });
            try (var ignored = AgentAuthorizationScope.open(fixture.entry())) {
                assertThatThrownBy(() -> transport.exchangePublication(17, operation, TASK, CONTEXT, request))
                        .isInstanceOf(SupervisedWorkflowTransport.TransportException.class);
                assertThatThrownBy(() -> transport.exchangePublication(17, publish.equals(operation) ? manage : publish, TASK, CONTEXT, request))
                        .isInstanceOf(AuthzException.class);
                assertThatThrownBy(() -> transport.exchangePublication(17, SupervisedWorkflowTransport.PUBLICATION_PREPARE, TASK, CONTEXT, request))
                        .isInstanceOf(IllegalArgumentException.class);
                assertThatThrownBy(() -> transport.exchangePublication(17, operation, TASK, CONTEXT, humanResume().put("action", action)))
                        .isInstanceOf(IllegalArgumentException.class);
                assertThatThrownBy(() -> transport.exchange(MARKETING, operation, TASK, CONTEXT, request))
                        .isInstanceOf(IllegalArgumentException.class);
            }
            org.mockito.Mockito.verify(client).sendMessage(anyString(), any(MessageSendParams.class));
        }
    }

    @Test
    void tradePreflightUsesFrozenSourceFromTheCurrentDraftAndRechecksAfterListing() throws Exception {
        String id = "mtd-11111111-1111-4111-8111-111111111111", digest = "a".repeat(64), basis = "signing-approval:" + "b".repeat(64);
        var fixture = fixture();
        var observed = new java.util.ArrayList<String>();
        var responseMode = new AtomicReference<>("exact");
        var wire = mock(A2AHttpClient.class);
        var post = mock(A2AHttpClient.PostBuilder.class, Answers.RETURNS_SELF);
        var response = mock(A2AHttpResponse.class);
        var rpcBody = new AtomicReference<String>();
        var headers = new java.util.HashMap<String, String>();
        when(wire.createPost()).thenReturn(post);
        when(post.body(anyString())).thenAnswer(call -> { rpcBody.set(call.getArgument(0)); return post; });
        when(post.addHeader(anyString(), anyString())).thenAnswer(call -> {
            headers.put(call.getArgument(0), call.getArgument(1)); return post;
        });
        when(post.post()).thenReturn(response);
        when(response.success()).thenReturn(true);
        when(response.body()).thenAnswer(call -> {
            var rpc = JSON.readTree(rpcBody.get());
            var message = rpc.at("/params/message");
            var request = message.at("/parts/0/data");
            var action = request.path("action").asText();
            var target = request.path("targetAgent").asText();
            observed.add(action);
            var delegated = AuthzWireCodec.decodeDelegatedAuthorizationRequest(headers.get(BeaconA2aHttpClient.AUTHORIZATION_HEADER));
            assertThat(delegated.binding().operations()).containsExactly(MARKETING.equals(target) ? WRITE : READ);
            assertThat(delegated.binding().bodyHash()).isEqualTo(AuthzCanonicalHash.bodyHash(rpcBody.get().getBytes(StandardCharsets.UTF_8)));
            var result = envelope("RESULT",action,target,"supervisor","trade-result")
                    .put("inReplyTo",request.path("messageId").asText()).put("status","SUCCEEDED");
            var payload = result.putObject("payload");
            String state = "completed";
            if (MARKETING.equals(target)) {
                assertThat(request.path("payload").size()).isEqualTo(3);
                assertThat(request.at("/payload/draftId").asText()).isEqualTo(id);
                payload.set("draft", request.path("payload").deepCopy());
                var source = payload.putObject("source").put("purpose","MARKETING_DRAFT_CONFIRM").put("marketingUse","SHOWCASE")
                        .put("expectedListingVersion","listing-v9").put("expectedBasisRef",basis);
                source.putObject("listingRef").put("sourceSystem","legacy-local").put("sourceId","31");
                if ("changed-draft".equals(responseMode.get()) && observed.size()==3) {
                    ((ObjectNode)payload.path("draft")).put("revision",4);
                }
            } else {
                assertThat(request.at("/payload/listingRef/sourceId").asText()).isEqualTo("31");
                assertThat(request.at("/payload/expectedBasisRef").asText()).isEqualTo(basis);
                switch (responseMode.get()) {
                    case "unavailable" -> payload.put("status","UNAVAILABLE");
                    case "stale" -> {
                        state="failed"; result.put("status","FAILED");
                        payload.put("code","SOURCE_VERSION_CONFLICT").put("message","Source changed").put("recovery","NONE");
                    }
                    default -> {
                        var source=payload.put("status","AVAILABLE").putObject("source");
                        source.set("listingRef",request.at("/payload/listingRef"));
                        source.put("marketingUse","SHOWCASE").put("listingVersion","listing-v9")
                                .put("basisRef","wrong-receipt".equals(responseMode.get())?"signing-approval:"+"c".repeat(64):basis)
                                .put("observedAt","2026-12-10T12:00:00Z").put("actualListingStatus","ON_SALE");
                    }
                }
            }
            return JSON.createObjectNode().put("jsonrpc","2.0").put("id",rpc.path("id").asText())
                    .set("result",task(target,state,"result",message.path("taskId").asText(),CONTEXT,result)).toString();
        });
        var transport=fixture.transport((uri,identity,timeout)->new A2AClient(
                new BeaconA2aHttpClient(wire,mock(A2aBeaconAuthentication.class),identity),uri.toString()));
        try (var ignored=AgentAuthorizationScope.open(fixture.entry())) {
            assertThat(transport.checkTradeDraftSource(id,3,digest).path("basisRef").asText()).isEqualTo(basis);
            assertThat(observed).containsExactly("marketing.trade-draft.source.read","listing.marketing.trade-source.check",
                    "marketing.trade-draft.source.read");
            for (String result : List.of("unavailable","stale","wrong-receipt","changed-draft")) {
                observed.clear();
                responseMode.set(result);
                assertThatThrownBy(()->transport.checkTradeDraftSource(id,3,digest))
                        .isInstanceOf(result.equals("wrong-receipt")||result.equals("changed-draft")
                                ? SupervisedWorkflowTransport.ProtocolException.class : AuthzException.class);
                assertThat(observed).hasSize(result.equals("changed-draft")?3:2);
            }
        }
    }

    private static Fixture fixture() throws Exception {
        return fixture(List.of(READ, REVIEW, WRITE), Map.of());
    }

    private static Fixture fixture(List<String> operations, Map<String, Long> identities) throws Exception {
        var authority = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        long now = Instant.now().getEpochSecond();
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        String hash = "d".repeat(64);
        var context = AuthzSignature.sign(new AuthorizationContext("7", 1, 1, hash,
                operations, "agent-service", "ingress-id", RUN, CONTEXT,
                hash, hash, nonce, now - 1, now + 30, now + 120, identities,
                AuthzContract.ALGORITHM, "auth-test", null), authority.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness("7", 1, 1, AuthorizationStatus.ACTIVE, hash,
                now - 1, now + 25, nonce, AuthzContract.ALGORITHM, "auth-test", null), authority.getPrivate());
        var session = mock(AuthorizationSession.class);
        when(session.context()).thenReturn(context);
        when(session.freshness()).thenReturn(freshness);
        when(session.effectiveDeadlineEpochSecond()).thenReturn(freshness.notAfterEpochSecond());
        var entry = mock(AgentAuthorizationScope.Entry.class);
        when(entry.session()).thenReturn(session);
        var config = spy(new AgentAuthorizationProperties());
        config.setEnabled(true);
        config.setKeyId("agent-test");
        org.mockito.Mockito.doReturn(key.getPrivate()).when(config).signingKey();
        return new Fixture(entry, config, key);
    }

    private record Fixture(AgentAuthorizationScope.Entry entry, AgentAuthorizationProperties config, KeyPair key) {
        SupervisedWorkflowTransport transport(SupervisedWorkflowTransport.ClientFactory factory) {
            return new SupervisedWorkflowTransport(JSON, config, LISTING_URI, MARKETING_URI, factory);
        }
    }

    private static ObjectNode envelope(String kind, String action, String source, String target, String messageId) {
        return JSON.createObjectNode().put("schemaVersion", "1.0").put("contractVersion", "1.0")
                .put("kind", kind).put("workflowId", RUN).put("sourceAgent", source).put("targetAgent", target)
                .put("action", action).put("messageId", messageId).put("sentAt", "2026-12-03T00:00:00Z");
    }

    private static ObjectNode listingRequest() {
        var request = envelope("REQUEST", SNAPSHOT, "supervisor", LISTING, "listing-request").put("idempotencyKey", "listing-idem");
        request.putObject("payload").put("purpose", "MARKETING_DRAFT_CONFIRM").putObject("listingRef")
                .put("sourceSystem", "legacy-local").put("sourceId", "21");
        return request;
    }

    private static ObjectNode listingResult() {
        var result = envelope("RESULT", SNAPSHOT, LISTING, "supervisor", "listing-result")
                .put("status", "SUCCEEDED").put("inReplyTo", "listing-request");
        result.putObject("payload").put("status", "UNAVAILABLE");
        return result;
    }

    private static ObjectNode submitRequest() {
        var request = envelope("REQUEST", SUBMIT, "supervisor", MARKETING, "submit-request").put("idempotencyKey", "submit-idem");
        var payload = request.putObject("payload");
        payload.putObject("draft").put("contentId", "draft-1").put("revision", 1).put("contentHash", "a".repeat(64));
        payload.putArray("selectedAssets");
        return request;
    }

    private static ObjectNode humanResume() {
        var resume = envelope("RESUME_HUMAN", SUBMIT, "supervisor", MARKETING, "approval-resume").put("inReplyTo", "review-wait");
        var payload = resume.putObject("payload").put("agentTaskId", "submit-request").put("challengeId", "challenge-1")
                .put("approvalId", "approval-1").put("decisionId", "decision-1").put("decision", "APPROVE")
                .put("humanAction", "marketing.review-draft");
        payload.putObject("subject").put("resourceType", "draft").put("resourceId", "draft-1").put("revision", "1");
        payload.putObject("answers");
        return resume;
    }

    private static ObjectNode domainWait() {
        var wait = envelope("RESULT", SUBMIT, MARKETING, "supervisor", "listing-wait")
                .put("status", "WAITING_DOMAIN").put("inReplyTo", "submit-request");
        wait.putObject("payload").put("dependencyId", "dependency-1").put("targetAgent", LISTING)
                .put("action", SNAPSHOT).put("contractVersion", "1.0").set("request", listingRequest().get("payload"));
        return wait;
    }

    private static ObjectNode task(String agent, String state, String artifact, String taskId, String contextId, JsonNode envelope) {
        var task = JSON.createObjectNode().put("kind", "task").put("id", taskId).put("contextId", contextId);
        task.putObject("status").put("state", state);
        var body = task.putArray("artifacts").addObject().put("artifactId", agent + ":" + taskId + ":" + artifact)
                .put("name", artifact);
        body.putObject("metadata").put("terminal", "result".equals(artifact));
        body.putArray("parts").addObject().put("kind", "data").set("data", envelope);
        return task;
    }
}
