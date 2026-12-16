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

class IndependentTextDraftControllerTest {
    @Test
    void onlyAnExplicitFlagRegistersThePrivateDraftRoute() {
        var runner=new ApplicationContextRunner().withUserConfiguration(IndependentTextDraftController.class)
                .withBean(JdbcTemplate.class,()->mock(JdbcTemplate.class));
        runner.run(c->assertThat(c).doesNotHaveBean(IndependentTextDraftController.class));
        runner.withPropertyValues("marketing.independent-text-draft-v1.enabled=true")
                .run(c->assertThat(c).hasSingleBean(IndependentTextDraftController.class));
    }

    @Test
    void theContractOnlyAdmitsBoundPlainTextFields() {
        assertThat(IndependentTextDraftController.parse(bytes("{\"title\":\"隔离标题\",\"text\":\"隔离正文\"}")))
                .isEqualTo(new IndependentTextDraftController.Text("隔离标题","隔离正文"));
        for (var input:List.of(
                "{\"title\":\"合成\",\"text\":\"合成\",\"listingId\":1}",
                "{\"title\":\"合成\",\"text\":\"合成\",\"authorId\":1}",
                "{\"title\":\"合成\",\"text\":null}",
                "{\"title\":\"合成\",\"title\":\"另一项\",\"text\":\"合成\"}",
                "{\"title\":\"合成\",\"text\":\"合成\"}{}",
                "{\"title\":\"合成\",\"text\":\"https://example.invalid/\"}",
                "{\"title\":\"合成\",\"text\":\"<img/>\"}")) {
            assertThatThrownBy(()->IndependentTextDraftController.parse(bytes(input))).isInstanceOf(AuthzException.class);
        }
    }
    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }
}
