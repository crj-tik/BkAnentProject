package com.bkanent.marketing.campaign;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class AcceptedPublicationLossReadTest {
    @Test
    void actualLossReverseReadIsDisabledByDefaultWithoutQueryingAnyHistory() {
        new ApplicationContextRunner().withUserConfiguration(AcceptedPublicationLossRead.class)
                .run(ctx -> assertThat(ctx).doesNotHaveBean(AcceptedPublicationLossRead.class));
    }
}
