package com.bkanent.listing.rag;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.bkanent.common.security.ServiceIdentityCrypto;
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

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ListingMarketingCandidateHttpTest extends ListingRegistrationHttpFixture {
    private static final String SEARCH = "/listings/business/v1/marketing-candidates";
    private MockMvc candidates;

    @BeforeEach void prepareCandidateApi() {
        var cfg = new MybatisConfiguration();
        cfg.setEnvironment(new Environment("candidate-h2", new SpringManagedTransactionFactory(), jdbc.getDataSource()));
        cfg.addMapper(ListingMapper.class);
        var sqlSession = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));
        var local = new LegacyLocalListingSourceAdapter(sqlSession.getMapper(ListingMapper.class), new ListingSourceProperties());
        var service = new ListingMarketingCandidateService(new ListingBusinessSourceService(local), "");
        var ingress = new ListingAuthorizationProperties();
        ingress.setEnabled(true);
        ingress.setAuthorityPublicKeys(Map.of(KEY_ID, ServiceIdentityCrypto.encodePublicKey(authority.getPublic())));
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

    @Test void cursorCannotBeReusedAcrossActorsQueriesOrAlteredAndTradeUseFailsClosed() throws Exception {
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
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.data").doesNotExist());
        candidates.perform(request("{\"marketingUse\":\"SHOWCASE\"}", "123", List.of(READ))).andExpect(status().isServiceUnavailable());
        candidates.perform(request("{\"includeStatuses\":[\"SOLD\"]}", "123", List.of("listing.create"))).andExpect(status().isForbidden());
    }

    private JsonNode query(String body, String actor, List<String> permissions) throws Exception {
        return accepted(candidates.perform(request(body, actor, permissions)).andExpect(header().string("Cache-Control", "no-store")).andReturn());
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request(String body, String actor, List<String> permissions) {
        return signedAs(body.getBytes(java.nio.charset.StandardCharsets.UTF_8), permissions, Map.of("BROKER", 41L), SEARCH, false, actor, HttpMethod.POST);
    }
}
