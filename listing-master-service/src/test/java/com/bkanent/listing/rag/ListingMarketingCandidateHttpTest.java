package com.bkanent.listing.rag;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.bkanent.common.security.ServiceIdentityCrypto;
import com.bkanent.common.authz.*;
import com.bkanent.common.rag.*;
import com.bkanent.listing.config.ListingRagProperties;
import com.bkanent.listing.rpc.ListingBusinessSourceRpcServiceImpl;
import com.bkanent.listing.config.ListingAuthorizationProperties;
import com.bkanent.listing.controller.ListingMarketingCandidateController;
import com.bkanent.listing.mapper.ListingMapper;
import com.bkanent.listing.source.LegacyLocalListingSourceAdapter;
import com.bkanent.listing.source.ListingBusinessSourceService;
import com.bkanent.listing.source.ListingMarketingCandidateService;
import com.bkanent.listing.source.ListingSourceProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.bkanent.listing.service.ListingMybatisH2Fixture;

import java.util.List;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ListingMarketingCandidateHttpTest extends ListingRegistrationHttpFixture {
    private static final String SEARCH = "/listings/business/v1/marketing-candidates";
    private MockMvc candidates;
    private ListingBusinessSourceRpcServiceImpl rpc;
    private static final String CALLER_SECRET = "candidate-test-only-abcdef1234567890";

    @BeforeEach void prepareCandidateApi() {
        var root = java.nio.file.Files.isDirectory(java.nio.file.Path.of("sql/migrations"))
                ? java.nio.file.Path.of(".") : java.nio.file.Path.of("..");
        ListingMybatisH2Fixture.applyTradeMarketingMigrations(jdbc.getDataSource(), root);
        var cfg = new MybatisConfiguration();
        cfg.setEnvironment(new Environment("candidate-h2", new SpringManagedTransactionFactory(), jdbc.getDataSource()));
        cfg.addMapper(ListingMapper.class);
        var sqlSession = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));
        var local = new LegacyLocalListingSourceAdapter(sqlSession.getMapper(ListingMapper.class), new ListingSourceProperties());
        var service = new ListingMarketingCandidateService(new ListingBusinessSourceService(local), "");
        var ingress = new ListingAuthorizationProperties();
        ingress.setEnabled(true);
        ingress.setAuthorityPublicKeys(Map.of(KEY_ID, ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
        var caller = new ListingRagProperties.TrustedCaller();
        caller.setCallerService("marketing-content-service");
        caller.setSecret(CALLER_SECRET);
        var rag = new ListingRagProperties();
        rag.setTrustedCallers(Map.of("candidate-test-caller", caller));
        rpc = new ListingBusinessSourceRpcServiceImpl(new ListingRagIdentity(rag,
                new org.springframework.beans.factory.support.StaticListableBeanFactory()
                        .getBeanProvider(com.bkanent.common.rpc.RagPrincipalRpcService.class)),
                ingress, new ListingBusinessSourceService(local), service, json);
        candidates = MockMvcBuilders.standaloneSetup(new ListingMarketingCandidateController(service))
                .addFilters(new ListingAuthorizationIngressFilter(ingress)).build();
        // Interleave ineligible records ahead of authorised rows to prove SQL filters precede LIMIT.
        for (long id : List.of(10L, 11L, 12L, 13L, 14L, 15L, 16L, 17L)) insert(id);
        jdbc.update("UPDATE listing_info SET status='SOLD' WHERE id=11");
        jdbc.update("UPDATE listing_info SET status='OFFLINE' WHERE id=12");
        jdbc.update("UPDATE listing_info SET owner_user_id=124 WHERE id=13");
        jdbc.update("UPDATE listing_info SET deleted=1 WHERE id=14");
        jdbc.update("UPDATE listing_info SET asking_price_yuan=0 WHERE id=15");
        jdbc.update("UPDATE listing_info SET asking_price_yuan=3202500.23 WHERE id=16");
        jdbc.update("UPDATE listing_info SET owner_user_id=NULL WHERE id=17");
    }

    @Test void candidateStatusRulesAndScopeAreAppliedBeforePaging() throws Exception {
        for (String allowed : List.of("{}", """
                {"includeStatuses":["ON_SALE"]}
                """, """
                {"excludeStatuses":["SOLD"]}
                """, """
                {"includeStatuses":["ON_SALE","SOLD"],"excludeStatuses":["SOLD"]}
                """)) {
            JsonNode data = query(allowed, "123", List.of(READ));
            assertThat(data.path("items").valueStream().map(row -> row.at("/listingRef/sourceId").textValue()))
                    .containsExactly("10", "16", "17");
            for (var row : data.path("items")) {
                assertThat(row.path("listingStatus").textValue()).isEqualTo("ON_SALE");
                assertThat(row.path("marketingUse").textValue()).isEqualTo("FOR_SALE");
                assertThat(row.path("listingVersion").textValue()).isEqualTo("listing-v5");
                assertThat(row.path("basisRef").textValue()).matches("listing-snapshot:[a-f0-9]{64}");
                assertThat(row.has("address")).isFalse();
                assertThat(row.has("certificateNo")).isFalse();
            }
        }
        for (String excluded : List.of("""
                {"includeStatuses":["SOLD"]}
                """, """
                {"excludeStatuses":["ON_SALE"]}
                """, """
                {"includeStatuses":["ON_SALE","SOLD"],"excludeStatuses":["ON_SALE"]}
                """)) {
            var result = query(excluded, "123", List.of(READ));
            assertThat(result.path("items")).isEmpty();
            assertThat(result.has("nextCursor")).isFalse();
        }
        assertThat(query("{}", "124", List.of(READ)).path("items").valueStream().map(row -> row.at("/listingRef/sourceId").textValue()))
                .containsExactly("13", "17");
        var query = json.createObjectNode().put("pageSize", 1);
        var first = query(query.toString(), "123", List.of(READ));
        assertThat(first.at("/items/0/listingRef/sourceId").textValue()).isEqualTo("10");
        query.put("cursor", first.path("nextCursor").textValue());
        var second = query(query.toString(), "123", List.of(READ));
        assertThat(second.at("/items/0/listingRef/sourceId").textValue()).isEqualTo("16");
        var secondCursor = second.path("nextCursor").textValue();
        assertThat(secondCursor).isNotBlank();
        query.put("cursor", secondCursor);
        // A new query cannot keep showing a listing which went offline after an earlier page.
        jdbc.update("UPDATE listing_info SET status='OFFLINE' WHERE id=17");
        assertThat(query(query.toString(), "123", List.of(READ)).path("items")).isEmpty();
    }

    @Test void cursorCannotBeReusedAcrossActorsQueriesOrAlteredAndFakeSoldIsNotACompletedCase() throws Exception {
        var first = query("{\"pageSize\":1}", "123", List.of(READ));
        String cursor = first.path("nextCursor").textValue();
        var body = json.createObjectNode().put("pageSize", 1).put("cursor", cursor);
        candidates.perform(request(body.toString(), "124", List.of(READ))).andExpect(status().isBadRequest());
        candidates.perform(request(body.toString(), "123", List.of("listing.read.all"))).andExpect(status().isBadRequest());
        candidates.perform(request(body.deepCopy().put("pageSize", 2).toString(), "123", List.of(READ))).andExpect(status().isBadRequest());
        ObjectNode switched = body.deepCopy();
        switched.putArray("excludeStatuses").add("SOLD");
        candidates.perform(request(switched.toString(), "123", List.of(READ))).andExpect(status().isBadRequest());
        String tampered = (cursor.startsWith("a") ? "b" : "a") + cursor.substring(1);
        candidates.perform(request(body.deepCopy().put("cursor", tampered).toString(), "123", List.of(READ))).andExpect(status().isBadRequest());

        for (String invalid : List.of("{\"includeStatuses\":[]}", "{\"excludeStatuses\":[\"SOLD\",\"SOLD\"]}",
                "{\"excludeStatuses\":[\"MISSING\"]}", "{\"actorId\":124}", "{\"pageSize\":51}")) {
            candidates.perform(request(invalid, "123", List.of(READ))).andExpect(status().isBadRequest());
        }
        candidates.perform(request("{\"marketingUse\":\"COMPLETED_CASE\",\"includeStatuses\":[\"SOLD\"]}", "123", List.of(READ)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
        candidates.perform(request("{\"marketingUse\":\"SHOWCASE\"}", "123", List.of(READ))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items").isEmpty());
        candidates.perform(request("{\"includeStatuses\":[\"SOLD\"]}", "123", List.of("listing.create"))).andExpect(status().isForbidden());
    }

    @Test void signedMarketingRpcUsesSameCandidateRowsAndRejectsReboundQuery() {
        String body = "{\"includeStatuses\":[\"ON_SALE\"],\"pageSize\":2}";
        var first = wire(body, "123", List.of(READ));
        var response = rpc.marketingCandidates(first, envelope(first, "123"));
        assertThat(response.items().stream().map(row -> row.listingRef().sourceId())).containsExactly("10", "16");
        assertThat(response.nextCursor()).isNotBlank();
        var changed = new RagContextAuthorizedMarketingCandidatesRequest(1, first.requestId(), "{}",
                first.authorizationContext(), first.freshness());
        org.junit.jupiter.api.Assertions.assertThrows(RagException.class, () ->
                rpc.marketingCandidates(changed, envelope(first, "123")));
        org.junit.jupiter.api.Assertions.assertThrows(RagException.class, () ->
                rpc.marketingCandidates(first, envelope(first, "124")));
        var readOther = wire("{\"cursor\":\"" + response.nextCursor() + "\",\"pageSize\":2,\"includeStatuses\":[\"ON_SALE\"]}", "124", List.of(READ));
        assertThat(org.junit.jupiter.api.Assertions.assertThrows(RagException.class,
                () -> rpc.marketingCandidates(readOther, envelope(readOther, "124"))).code()).isEqualTo(RagErrorCode.INVALID_ARGUMENT);
    }

    @Test void signedExactOwnForSaleRejectsOtherOwnerAndWideOnly() {
        var operations = List.of(READ, "marketing.draft.write.own");
        for (String id : List.of("10", "13", "17")) {
            String body = "{\"marketingUse\":\"FOR_SALE\",\"ownListingRef\":{\"sourceSystem\":\"legacy-local\",\"sourceId\":\"" + id + "\"}}";
            var signed = wire(body, "123", operations);
            var page = rpc.marketingCandidates(signed, envelope(signed, "123"));
            assertThat(page.nextCursor()).isNull();
            assertThat(page.items()).hasSize("10".equals(id) ? 1 : 0);
            var wide = wire(body, "123", List.of("listing.read.all","marketing.draft.write.own"));
            assertThat(org.junit.jupiter.api.Assertions.assertThrows(RagException.class,
                    () -> rpc.marketingCandidates(wide, envelope(wide,"123"))).code()).isEqualTo(RagErrorCode.FORBIDDEN);
        }
    }

    @Test void actualTradeScopeAndStatusFilteringPrecedePagingOnSignedRpc() throws Exception {
        seedApproved(10, 123);
        seedApproved(13, 124);
        seedApproved(16, 123);
        seedApproved(17, 123);
        String query = "{\"marketingUse\":\"SHOWCASE\",\"includeStatuses\":[\"ON_SALE\",\"SOLD\"],\"excludeStatuses\":[\"SOLD\"],\"pageSize\":1}";
        var first = wire(query, "123", List.of(READ));
        var response = rpc.marketingCandidates(first, envelope(first, "123"));
        assertThat(response.items()).hasSize(1);
        assertThat(response.items().get(0).listingRef().sourceId()).isEqualTo("10");
        assertThat(response.items().get(0).basisRef()).matches("signing-approval:[a-f0-9]{64}");
        assertThat(response.nextCursor()).isNotBlank();
        var page2 = json.readTree(query).deepCopy();
        ((ObjectNode)page2).put("cursor", response.nextCursor());
        assertThat(query(page2.toString(), "123", List.of(READ)).at("/items/0/listingRef/sourceId").asText()).isEqualTo("16");
        ((ObjectNode)page2).put("marketingUse", "COMPLETED_CASE");
        candidates.perform(request(page2.toString(), "123", List.of(READ))).andExpect(status().isBadRequest());
        var all = query("{\"marketingUse\":\"SHOWCASE\"}", "123", List.of("listing.read.all"));
        assertThat(all.path("items").valueStream().map(it -> it.at("/listingRef/sourceId").asText())).containsExactly("10", "16");
        for (String filters : List.of("", ",\"includeStatuses\":[\"ON_SALE\"]", ",\"excludeStatuses\":[\"SOLD\"]",
                ",\"includeStatuses\":[\"ON_SALE\",\"SOLD\"],\"excludeStatuses\":[\"SOLD\"]")) {
            assertThat(query("{\"marketingUse\":\"SHOWCASE\"" + filters + "}", "123", List.of(READ))
                    .path("items").valueStream().map(it -> it.at("/listingRef/sourceId").asText())).containsExactly("10", "16", "17");
        }
        for (String filters : List.of(",\"includeStatuses\":[\"SOLD\"]", ",\"excludeStatuses\":[\"ON_SALE\"]",
                ",\"includeStatuses\":[\"ON_SALE\",\"SOLD\"],\"excludeStatuses\":[\"ON_SALE\"]")) {
            assertThat(query("{\"marketingUse\":\"SHOWCASE\"" + filters + "}", "123", List.of(READ)).path("items")).isEmpty();
        }
        jdbc.update("UPDATE listing_info SET owner_user_id=999 WHERE id=10");
        assertThat(query("{\"marketingUse\":\"SHOWCASE\"}", "123", List.of(READ))
                .path("items").valueStream().map(it -> it.at("/listingRef/sourceId").asText())).containsExactly("16", "17");
    }

    @Test void nonLocalProviderDoesNotFallBackToLocalTransactionFacts() {
        var external = org.mockito.Mockito.mock(com.bkanent.listing.source.ListingSourceAdapter.class);
        var service = new ListingMarketingCandidateService(new ListingBusinessSourceService(external), "");
        var query = json.createObjectNode().put("marketingUse", "COMPLETED_CASE");
        var problem = org.junit.jupiter.api.Assertions.assertThrows(com.bkanent.listing.source.ListingBusinessApiException.class,
                () -> service.search(query, () -> new com.bkanent.listing.source.ListingAccessScope(123, 41L, false)));
        assertThat(problem.status().value()).isEqualTo(503);
        org.mockito.Mockito.verifyNoInteractions(external);
    }

    @Test void completedCandidatesAndSignedPointCheckRejectWrongSubmitterOrImpossibleCompletionOrder() throws Exception {
        seedApproved(10, 123);
        var origin = jdbc.queryForMap("SELECT signing_id,approval_id,hold_id FROM listing_signing_approval WHERE listing_id=10");
        String material = java.util.UUID.randomUUID().toString(), complete = java.util.UUID.randomUUID().toString();
        byte[] digest = new byte[32];
        jdbc.update("""
                INSERT INTO listing_transfer_submission(submission_id,listing_id,signing_id,approval_id,hold_id,
                  signing_revision,evidence_revision,actor_user_id,broker_id,request_id,request_hash,content_digest,
                  reported_transfer_ms,evidence_note,revision_reason,submitted_ms)
                VALUES (?,10,?,?,?,2,1,123,41,'case-material',?,?,30,'合成材料','首版',40)
                """, material, origin.get("signing_id"), origin.get("approval_id"), origin.get("hold_id"), digest, digest);
        jdbc.update("""
                INSERT INTO listing_transfer_completion(completion_id,listing_id,signing_id,approval_id,hold_id,
                  signing_revision,submission_id,evidence_revision,content_digest,actor_user_id,request_id,request_hash,
                  reason,transferred_ms,confirmed_ms)
                VALUES (?,10,?,?,?,2,?,1,?,776,'case-complete',?,'合成完成',30,50)
                """, complete, origin.get("signing_id"), origin.get("approval_id"), origin.get("hold_id"), material, digest, digest);
        String cases = "{\"marketingUse\":\"COMPLETED_CASE\"}";
        var operations = List.of(READ, "marketing.draft.write.own");
        var initial = query(cases, "123", List.of(READ)).path("items");
        assertThat(initial).hasSize(1);
        var input = checkInput(initial.get(0));
        assertThat(rpcCheck(input, "123", operations).basisRef()).isEqualTo(input.expectedBasisRef());
        var signedList = wire(cases, "123", List.of(READ));
        assertThat(rpc.marketingCandidates(signedList, envelope(signedList, "123")).items()).hasSize(1);

        jdbc.update("UPDATE listing_info SET district_code='CASE1' WHERE id IN (10,13,16,17)");
        var verifiedCase = checkInput(query(cases, "123", List.of(READ)).path("items").get(0));
        var alternative = alternatives(verifiedCase, "123", operations);
        assertThat(alternative.items().stream().map(i -> i.listingRef().sourceId())).containsExactly("16");
        assertThat(alternative.items().get(0).expectedRevision()).isEqualTo("listing-v5");
        for (var deniedOperations : List.of(List.of(READ), List.of("listing.read.all", "marketing.draft.write.own"))) {
            assertThat(org.junit.jupiter.api.Assertions.assertThrows(RagException.class,
                    () -> alternatives(verifiedCase,"123",deniedOperations)).code()).isEqualTo(RagErrorCode.FORBIDDEN);
        }
        assertThat(org.junit.jupiter.api.Assertions.assertThrows(RagException.class,
                    () -> alternatives(verifiedCase,"124",operations)).code()).isEqualTo(RagErrorCode.FORBIDDEN);
        var stale = new com.bkanent.common.listing.ListingMarketingCandidateCheckInput(
                verifiedCase.listingRef(),verifiedCase.marketingUse(),"listing-v999",verifiedCase.expectedBasisRef());
        assertThat(org.junit.jupiter.api.Assertions.assertThrows(RagException.class,
                    () -> alternatives(stale,"123",operations)).code()).isEqualTo(RagErrorCode.SOURCE_VERSION_CONFLICT);
        jdbc.update("UPDATE listing_info SET district_code='CASE2' WHERE id=16");
        assertThat(alternatives(verifiedCase,"123",operations).items()).isEmpty();

        // 保留原完成号、材料摘要和主位，仅改变本域的单个条件。
        for (var bad : List.of(
                List.of("UPDATE listing_transfer_submission SET actor_user_id=? WHERE submission_id=?", 999, 123, material),
                List.of("UPDATE listing_transfer_submission SET broker_id=? WHERE submission_id=?", 99, 41, material),
                List.of("UPDATE listing_transfer_completion SET confirmed_ms=? WHERE completion_id=?", 39, 50, complete),
                List.of("UPDATE listing_transfer_completion SET confirmed_ms=? WHERE completion_id=?", 29, 50, complete))) {
            String sql = (String) bad.get(0);
            jdbc.update(sql, bad.get(1), bad.get(3));
            assertThat(query(cases, "123", List.of(READ)).path("items")).isEmpty();
            assertPointFailure(input, "123", operations, RagErrorCode.FORBIDDEN);
            jdbc.update(sql, bad.get(2), bad.get(3));
            assertThat(rpcCheck(input, "123", operations).basisRef()).isEqualTo(input.expectedBasisRef());
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM listing_transfer_completion WHERE completion_id=?", Integer.class, complete))
                .isOne();
    }

    @Test void signedPointCheckRejectsChangedPurposeBasisOwnershipAndMissingDraftPermission() throws Exception {
        var picked = query("{}", "123", List.of(READ)).path("items").get(0);
        var input = checkInput(picked);
        assertThat(rpcCheck(input, "123", List.of(READ, "marketing.draft.write.own")).basisRef()).isEqualTo(input.expectedBasisRef());
        assertPointFailure(input, "123", List.of(READ), RagErrorCode.FORBIDDEN);
        assertPointFailure(input, "999", List.of(READ, "marketing.draft.write.own"), RagErrorCode.FORBIDDEN);
        jdbc.update("UPDATE listing_info SET asking_price_yuan=3302500.23, version=6 WHERE id=10");
        assertPointFailure(input, "123", List.of(READ,"marketing.draft.write.own"), RagErrorCode.SOURCE_VERSION_CONFLICT);

        seedApproved(10, 123);
        assertPointFailure(input, "123", List.of(READ,"marketing.draft.write.own"), RagErrorCode.FORBIDDEN);
        var sample = checkInput(query("{\"marketingUse\":\"SHOWCASE\"}", "123", List.of(READ)).path("items").get(0));
        assertThat(rpcCheck(sample, "123", List.of(READ,"marketing.draft.write.own")).marketingUse()).isEqualTo("SHOWCASE");
        var forged = new com.bkanent.common.listing.ListingMarketingCandidateCheckInput(sample.listingRef(), sample.marketingUse(),
                sample.expectedListingVersion(), "signing-approval:" + "0".repeat(64));
        var auth = wire("{}", "123", List.of(READ, "marketing.draft.write.own"));
        var signed = new RagContextAuthorizedMarketingCandidateCheckRequest(1, auth.requestId(), sample,
                auth.authorizationContext(), auth.freshness());
        var substituted = new RagContextAuthorizedMarketingCandidateCheckRequest(1, auth.requestId(), forged,
                auth.authorizationContext(), auth.freshness());
        org.junit.jupiter.api.Assertions.assertThrows(RagException.class, () -> rpc.checkMarketingCandidate(substituted,
                checkEnvelope(signed, "123")));
        assertPointFailure(forged, "123", List.of(READ,"marketing.draft.write.own"), RagErrorCode.SOURCE_VERSION_CONFLICT);
        jdbc.update("UPDATE listing_info SET status='OFFLINE' WHERE id=10");
        assertPointFailure(sample, "123", List.of(READ,"marketing.draft.write.own"), RagErrorCode.FORBIDDEN);
    }

    private static com.bkanent.common.listing.ListingMarketingCandidateCheckInput checkInput(JsonNode candidate) {
        return new com.bkanent.common.listing.ListingMarketingCandidateCheckInput(
                new com.bkanent.common.listing.ListingRef(candidate.at("/listingRef/sourceSystem").asText(), candidate.at("/listingRef/sourceId").asText()),
                candidate.path("marketingUse").asText(), candidate.path("listingVersion").asText(), candidate.path("basisRef").asText());
    }

    private com.bkanent.common.listing.ListingMarketingCandidatePage.Item rpcCheck(
            com.bkanent.common.listing.ListingMarketingCandidateCheckInput input, String actor, List<String> operations) {
        var auth = wire("{}", actor, operations);
        var request = new RagContextAuthorizedMarketingCandidateCheckRequest(1,auth.requestId(),input,auth.authorizationContext(),auth.freshness());
        return rpc.checkMarketingCandidate(request, checkEnvelope(request, actor));
    }

    private com.bkanent.common.listing.ListingMarketingCaseAlternatives alternatives(
            com.bkanent.common.listing.ListingMarketingCandidateCheckInput input, String actor, List<String> permissions) {
        var auth = wire("{}", actor, permissions);
        var request = new com.bkanent.common.rag.RagContextAuthorizedMarketingCaseAlternativesRequest(
                1,auth.requestId(),input,auth.authorizationContext(),auth.freshness());
        long now = Instant.now().getEpochSecond();
        var authorization = RagRequestSigner.sign(new RagAuthEnvelope(1, "candidate-test-caller", ListingRagIdentity.SERVICE,
                "marketing-content-service", RagOperation.READ, request.requestId(), RagCanonicalHash.requestHash(request),
                RagActorMode.USER, actor, now, now + 15, null, null),CALLER_SECRET.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return rpc.marketingCaseAlternatives(request,authorization);
    }

    private void assertPointFailure(com.bkanent.common.listing.ListingMarketingCandidateCheckInput input, String actor,
               List<String> operations, RagErrorCode code) {
        assertThat(org.junit.jupiter.api.Assertions.assertThrows(RagException.class, () -> rpcCheck(input, actor, operations)).code()).isEqualTo(code);
    }

    private RagAuthEnvelope checkEnvelope(RagContextAuthorizedMarketingCandidateCheckRequest request, String actor) {
        long now = Instant.now().getEpochSecond();
        return RagRequestSigner.sign(new RagAuthEnvelope(1, "candidate-test-caller", ListingRagIdentity.SERVICE,
                "marketing-content-service", RagOperation.READ, request.requestId(), RagCanonicalHash.requestHash(request),
                RagActorMode.USER, actor, now, now + 15, null, null),
                CALLER_SECRET.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private void seedApproved(long listing, long actor) {
        String d = java.util.UUID.randomUUID().toString(), s = java.util.UUID.randomUUID().toString(),
                h = java.util.UUID.randomUUID().toString(), a = java.util.UUID.randomUUID().toString();
        byte[] hash = new byte[32];
        jdbc.update("""
                INSERT INTO listing_signing_draft(draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,
                  actor_user_id,broker_id,request_id,created_ms) VALUES (?,?,5,9,901,?,41,?,1)
                """, d, listing, actor, "draft" + listing);
        jdbc.update("""
                INSERT INTO listing_signing_registration(signing_id,draft_id,initial_hold_id,actor_user_id,request_id,
                  request_hash,signed_at_ms,declared_price_yuan,declared_evidence,buyer_attestation_id,buyer_identity_revision,
                  seller_attestation_id,seller_identity_revision,registered_ms,status,registration_revision)
                VALUES (?,?,?,?,?,?,1,100,'synthetic',?,1,?,1,1,'APPROVED',2)
                """, s, d, h, actor, "registration" + listing, hash, d, d);
        jdbc.update("INSERT INTO listing_signing_primary_hold(listing_id,hold_id,signing_id,held_ms) VALUES (?,?,?,1)",listing,h,s);
        jdbc.update("""
                INSERT INTO listing_signing_approval(approval_id,listing_id,signing_id,hold_id,actor_user_id,request_id,
                  request_hash,revision_before,revision_after,facts_revision,listing_version,version_digest,reason,approved_ms)
                VALUES (?,?,?,?,775,?,?,1,2,1,5,?,'synthetic',2)
                """, a, listing, s, h, "approve" + listing, hash, hash);
    }

    private RagContextAuthorizedMarketingCandidatesRequest wire(String input, String actor, List<String> operations) {
        long now = Instant.now().getEpochSecond();
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
        String hash = "a".repeat(64);
        var context = AuthzSignature.sign(new AuthorizationContext(actor, 9, 3, hash, operations,
                "marketing-content-service", "user-http", null, null, hash, hash, nonce, now - 1, now + 60, now + 90,
                Map.of("BROKER", 41L), AuthzContract.ALGORITHM, KEY_ID, null), authority.getPrivate());
        var freshness = AuthzSignature.sign(new AuthzFreshness(actor, 9, 3, AuthorizationStatus.ACTIVE,
                hash, now - 1, now + 20, nonce, AuthzContract.ALGORITHM, KEY_ID, null), authority.getPrivate());
        return new RagContextAuthorizedMarketingCandidatesRequest(1, java.util.UUID.randomUUID().toString(), input, context, freshness);
    }

    private RagAuthEnvelope envelope(RagContextAuthorizedMarketingCandidatesRequest request, String actor) {
        long now = Instant.now().getEpochSecond();
        return RagRequestSigner.sign(new RagAuthEnvelope(1, "candidate-test-caller", ListingRagIdentity.SERVICE,
                "marketing-content-service", RagOperation.READ, request.requestId(), RagCanonicalHash.requestHash(request),
                RagActorMode.USER, actor, now, now + 15, null, null),
                CALLER_SECRET.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private JsonNode query(String body, String actor, List<String> permissions) throws Exception {
        return accepted(candidates.perform(request(body, actor, permissions)).andExpect(header().string("Cache-Control", "no-store")).andReturn());
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request(String body, String actor, List<String> permissions) {
        return signedAs(body.getBytes(java.nio.charset.StandardCharsets.UTF_8), permissions, Map.of("BROKER", 41L), SEARCH, false, actor, HttpMethod.POST);
    }
}
