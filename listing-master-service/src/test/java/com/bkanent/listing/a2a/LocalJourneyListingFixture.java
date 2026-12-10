package com.bkanent.listing.a2a;

import com.bkanent.listing.config.ListingAgentProperties;
import com.bkanent.listing.rag.LocalListingMarketingJourney;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Supplier;

/** Real signed registration/application/correction and the official point read on the same database. */
@Configuration(proxyBeanMethods = false)
@Import(ListingOfficialA2aAgent.class)
class LocalJourneyListingFixture {
    @Bean
    LocalListingMarketingJourney localJourney(@Qualifier("rehearsalWork") Path work,
                                               @Qualifier("rehearsalRoot") Path repositoryRoot) throws Exception {
        var journey = new LocalListingMarketingJourney(repositoryRoot);
        Files.writeString(work.resolve("listing-id"), Long.toString(journey.id()));
        Files.writeString(work.resolve("candidate-before-save.json"), journey.candidates().toString());
        return journey;
    }

    @Bean
    JdbcTemplate rehearsalJdbc(LocalListingMarketingJourney journey) { return journey.database(); }

    @Bean
    ListingSnapshotWorkflowHandler rehearsalSnapshot(JdbcTemplate jdbc, ObjectMapper json) {
        return new LocalDraftListingFixture().rehearsalSnapshot(jdbc, json);
    }

    @Bean
    ListingAgentProperties rehearsalListingProperties() { return new ListingAgentProperties(); }

    @Bean
    ToolCallbackProvider listingToolCallbackProvider() { return () -> new ToolCallback[0]; }

    @Bean
    Runnable rehearsalBeforeRequest(LocalListingMarketingJourney journey, @Qualifier("rehearsalWork") Path work) {
        return () -> {
            try {
                if (Files.deleteIfExists(work.resolve("reprice-through-http"))) journey.reprice();
                if (Files.deleteIfExists(work.resolve("register-replacements-through-http"))) {
                    Files.writeString(work.resolve("replacement-candidates.json"), journey.registerReplacementCandidates().toString());
                }
                if (Files.deleteIfExists(work.resolve("delist-through-http"))) {
                    Files.writeString(work.resolve("candidate-before-delist.json"), journey.candidates().toString());
                    journey.delistThroughHttp();
                    Files.writeString(work.resolve("candidate-after-delist.json"), journey.candidates().toString());
                }
            } catch (Exception | AssertionError failed) {
                org.slf4j.LoggerFactory.getLogger(LocalJourneyListingFixture.class)
                        .warn("Signed management action failed for the synthetic Listing fixture", failed);
                throw new IllegalStateException("Signed local Listing management action failed", failed);
            }
        };
    }

    @Bean
    Supplier<JsonNode> rehearsalEvidence(LocalListingMarketingJourney journey) {
        return () -> journey.evidence()
                .put("verifiedTasks", journey.database().queryForObject("SELECT COUNT(*) FROM a2a_task_owner WHERE actor_id=42", Integer.class));
    }
}
