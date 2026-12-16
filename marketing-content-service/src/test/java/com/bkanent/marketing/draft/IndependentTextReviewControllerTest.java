package com.bkanent.marketing.draft;

import com.bkanent.common.authz.AuthzException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class IndependentTextReviewControllerTest {
    @Test
    void enablingDraftDoesNotEnableReview() {
        var runner=new ApplicationContextRunner().withUserConfiguration(IndependentTextReviewController.class)
                .withBean(JdbcTemplate.class,()->mock(JdbcTemplate.class));
        runner.withPropertyValues("marketing.independent-text-draft-v1.enabled=true")
                .run(c->assertThat(c).doesNotHaveBean(IndependentTextReviewController.class));
        runner.withPropertyValues("marketing.independent-text-review-v1.enabled=true")
                .run(c->assertThat(c).hasSingleBean(IndependentTextReviewController.class));
    }

    @Test
    void approvalAndReturnAreExplicitAndRejectOtherFields() {
        assertThat(IndependentTextReviewController.readDecision(bytes("{\"decision\":\"APPROVE\"}")).kind()).isEqualTo("APPROVE");
        assertThat(IndependentTextReviewController.readDecision(bytes("{\"decision\":\"RETURN_FOR_CHANGES\",\"reason\":\"隔离\"}")).kind())
                .isEqualTo("RETURN_FOR_CHANGES");
        for (var s:List.of("{\"decision\":\"RETURN_FOR_CHANGES\"}","{\"decision\":\"APPROVE\",\"reviewerId\":123}",
                "{\"decision\":\"APPROVE\",\"decision\":\"APPROVE\"}","{\"decision\":\"APPROVE\"}{}",
                "{\"decision\":\"PUBLISH\"}","{\"decision\":\"RETURN_FOR_CHANGES\",\"reason\":\" \"}"))
            assertThatThrownBy(()->IndependentTextReviewController.readDecision(bytes(s))).isInstanceOf(AuthzException.class);
    }
    private static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }
}
