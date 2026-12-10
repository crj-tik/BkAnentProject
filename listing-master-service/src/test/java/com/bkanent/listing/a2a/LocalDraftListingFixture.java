package com.bkanent.listing.a2a;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.bkanent.listing.config.ListingAgentProperties;
import com.bkanent.listing.mapper.ListingMapper;
import com.bkanent.listing.service.ListingMybatisH2Fixture;
import com.bkanent.listing.source.LegacyLocalListingSourceAdapter;
import com.bkanent.listing.source.ListingBusinessSourceService;
import com.bkanent.listing.source.ListingSourceProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.mapping.Environment;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Supplier;

/** Provider-only H2 seed, exact test reprices, and real Listing official executor wiring. */
@Configuration(proxyBeanMethods = false)
@Import(ListingOfficialA2aAgent.class)
class LocalDraftListingFixture {
    @Bean
    ListingMybatisH2Fixture listingFixture(@Qualifier("rehearsalWork") Path work, @Qualifier("rehearsalRoot") Path root) {
        var fixture = new ListingMybatisH2Fixture(root);
        fixture.insertListing(21, 41, "ON_SALE", "2026-11-25 10:00:00", new BigDecimal("88.50"),
                new BigDecimal("3202500.17"), new BigDecimal("101.234567"), "310101", "Fixture estate", "2BR", 0);
        fixture.jdbc.update("UPDATE listing_info SET owner_user_id=42, version=5, address=?, certificate_no=? WHERE id=21",
                "fixture-private-address", "fixture-private-certificate");
        if (Files.exists(work.getParent().resolve("trade-preflight-only"))) {
            var jdbc = fixture.jdbc;
            String draft = "11111111-1111-4111-8111-111111111111", signing = "22222222-2222-4222-8222-222222222222",
                    hold = "33333333-3333-4333-8333-333333333333", approval = "44444444-4444-4444-8444-444444444444";
            byte[] hash = new byte[32];
            jdbc.update("UPDATE listing_info SET owner_customer_id=901 WHERE id=21");
            jdbc.update("""
                    INSERT INTO listing_signing_draft(draft_id,listing_id,listing_version,buyer_profile_id,seller_profile_id,
                      actor_user_id,broker_id,request_id,created_ms) VALUES (?,21,5,9,901,42,41,'trade-preflight-draft',1)
                    """,draft);
            jdbc.update("""
                    INSERT INTO listing_signing_registration(signing_id,draft_id,initial_hold_id,actor_user_id,request_id,
                      request_hash,signed_at_ms,declared_price_yuan,declared_evidence,buyer_attestation_id,buyer_identity_revision,
                      seller_attestation_id,seller_identity_revision,registered_ms,status,registration_revision)
                    VALUES (?,?,?,42,'trade-preflight-register',?,1,100,'内部样板测试',?,1,?,1,1,'APPROVED',2)
                    """,signing,draft,hold,hash,draft,draft);
            jdbc.update("INSERT INTO listing_signing_primary_hold(listing_id,hold_id,signing_id,held_ms) VALUES (21,?,?,1)",hold,signing);
            jdbc.update("""
                    INSERT INTO listing_signing_approval(approval_id,listing_id,signing_id,hold_id,actor_user_id,request_id,
                      request_hash,revision_before,revision_after,facts_revision,listing_version,version_digest,reason,approved_ms)
                    VALUES (?,21,?,?,775,'trade-preflight-approve',?,1,2,1,5,?,'隔离签约审核',1234)
                    """,approval,signing,hold,hash,hash);
        }
        return fixture;
    }

    @Bean
    JdbcTemplate rehearsalJdbc(ListingMybatisH2Fixture fixture) {
        return fixture.jdbc;
    }

    @Bean
    ListingSnapshotWorkflowHandler rehearsalSnapshot(JdbcTemplate jdbc, ObjectMapper json) {
        var config = new MybatisConfiguration();
        config.setEnvironment(new Environment("draft-listing-h2", new SpringManagedTransactionFactory(), jdbc.getDataSource()));
        config.addMapper(ListingMapper.class);
        var mapper = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config)).getMapper(ListingMapper.class);
        return new ListingSnapshotWorkflowHandler(new ListingBusinessSourceService(
                new LegacyLocalListingSourceAdapter(mapper, new ListingSourceProperties())), json);
    }

    @Bean
    ListingAgentProperties rehearsalListingProperties() { return new ListingAgentProperties(); }

    @Bean
    ToolCallbackProvider listingToolCallbackProvider() { return () -> new ToolCallback[0]; }

    @Bean
    Runnable rehearsalBeforeRequest(JdbcTemplate jdbc, @Qualifier("rehearsalWork") Path work) {
        // Only two fixed fixture-local mutations; never expose a database or control HTTP route.
        return () -> {
            try {
                if (Files.deleteIfExists(work.resolve("first-reprice"))) {
                    jdbc.update("UPDATE listing_info SET asking_price_yuan=?, version=6 WHERE id=21", new BigDecimal("3302500.23"));
                }
                if (Files.deleteIfExists(work.resolve("second-reprice"))) {
                    jdbc.update("UPDATE listing_info SET asking_price_yuan=?, version=7 WHERE id=21", new BigDecimal("3402500.42"));
                }
            } catch (java.io.IOException failure) {
                throw new UncheckedIOException(failure);
            }
        };
    }

    @Bean
    Supplier<JsonNode> rehearsalEvidence(JdbcTemplate jdbc, ObjectMapper json) {
        return () -> json.createObjectNode()
                .put("verifiedTasks", jdbc.queryForObject("SELECT COUNT(*) FROM a2a_task_owner WHERE actor_id=42", Integer.class))
                .put("listingVersion", jdbc.queryForObject("SELECT version FROM listing_info WHERE id=21", Integer.class));
    }
}
