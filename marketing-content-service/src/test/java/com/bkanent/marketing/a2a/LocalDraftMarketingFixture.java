package com.bkanent.marketing.a2a;

import com.bkanent.marketing.campaign.DepartmentPublicationAuthority;
import com.bkanent.marketing.config.MarketingAgentProperties;
import com.bkanent.marketing.draft.DraftImageLibraryService;
import com.bkanent.marketing.draft.DraftImageSelectionService;
import com.bkanent.marketing.draft.MarketingDraftWorkflowHandler;
import com.bkanent.marketing.draft.ReviewedImageArtifacts;
import com.bkanent.marketing.draft.MarketingDraftWorkflowService;
import com.bkanent.marketing.tool.MarketingTools;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import java.nio.file.Path;
import java.util.UUID;
import java.util.function.Supplier;

import static org.mockito.Mockito.mock;

/** Real Marketing official executor and transactional draft workflow, without legacy services or channels. */
@Configuration(proxyBeanMethods = false)
@EnableTransactionManagement(proxyTargetClass = true)
@Import({MarketingOfficialA2aAgent.class, MarketingDraftWorkflowService.class, MarketingDraftWorkflowHandler.class,
        DraftImageSelectionService.class, DraftImageLibraryService.class, ReviewedImageArtifacts.class,
        DepartmentPublicationAuthority.class})
@ComponentScan(basePackageClasses = MarketingDraftWorkflowService.class, useDefaultFilters = false,
        includeFilters = @ComponentScan.Filter(type = FilterType.REGEX, pattern = "com\\.bkanent\\.marketing\\.draft\\.MarketingDraftJdbcStore"))
class LocalDraftMarketingFixture {
    @Bean
    JdbcTemplate rehearsalJdbc(@Qualifier("rehearsalRoot") Path root) {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new FileSystemResource(
                root.resolve("sql/migrations/20261203_marketing_workflow_drafts.sql"))).execute(db);
        return new JdbcTemplate(db);
    }

    @Bean
    DataSourceTransactionManager transactionManager(JdbcTemplate jdbc) {
        return new DataSourceTransactionManager(jdbc.getDataSource());
    }

    @Bean
    MarketingAgentProperties rehearsalMarketingProperties() { return new MarketingAgentProperties(); }

    @Bean
    MarketingTools rehearsalMarketingTools() {
        return mock(MarketingTools.class, call -> {
            if (call.getMethod().getDeclaringClass() == Object.class) return org.mockito.Mockito.RETURNS_DEFAULTS.answer(call);
            throw new AssertionError("Structured draft used a legacy Marketing tool");
        });
    }

    @Bean
    Supplier<JsonNode> rehearsalEvidence(JdbcTemplate jdbc, ObjectMapper json) {
        return () -> {
            var evidence = json.createObjectNode();
            for (String suffix : new String[]{"task", "revision", "receipt", "approval"}) {
                evidence.put(suffix, jdbc.queryForObject("SELECT COUNT(*) FROM marketing_workflow_draft_" + suffix, Integer.class));
            }
            evidence.put("verifiedTasks", jdbc.queryForObject("SELECT COUNT(*) FROM a2a_task_owner WHERE actor_id=42", Integer.class));
            evidence.put("priceNotices", jdbc.queryForObject("SELECT COUNT(*) FROM marketing_workflow_draft_audit WHERE event_kind='PRICE_NOTICE'", Integer.class));
            var revisions = evidence.putArray("revisionViews");
            jdbc.query("SELECT draft_json FROM marketing_workflow_draft_revision ORDER BY content_id,revision_no", row -> {
                try {
                    revisions.add(json.readTree(row.getString(1)));
                } catch (java.io.IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            });
            var decisions = evidence.putArray("humanDecisions");
            jdbc.query("SELECT approval_id FROM marketing_workflow_draft_audit WHERE event_kind='HUMAN_DECISION' AND approval_id IS NOT NULL",
                    row -> { decisions.add(row.getString(1)); });
            var approvals = evidence.putArray("approvedRevisions");
            jdbc.query("SELECT approval_id, content_id, revision_no, confirmed_listing_snapshot_json FROM marketing_workflow_draft_approval", row -> {
                var approval = approvals.addObject().put("approvalId", row.getString(1)).put("contentId", row.getString(2))
                        .put("revision", row.getLong(3));
                try {
                    approval.set("listingSnapshot", json.readTree(row.getString(4)));
                } catch (java.io.IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            });
            return evidence;
        };
    }
}
