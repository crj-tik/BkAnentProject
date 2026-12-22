package com.bkanent.marketing.draft;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class DerivativeMarketingAssetsTest {
    @Test
    void derivativeMarketingBridgeIsDisabledWithoutOptIn() {
        new ApplicationContextRunner().withUserConfiguration(DerivativeMarketingAssets.class)
                .run(ctx -> assertThat(ctx).doesNotHaveBean(DerivativeMarketingAssets.class));
    }
}
