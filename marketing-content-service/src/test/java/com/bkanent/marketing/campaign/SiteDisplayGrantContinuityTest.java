package com.bkanent.marketing.campaign;

import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static com.bkanent.marketing.campaign.SiteDisplayGrantContinuity.*;
import static org.assertj.core.api.Assertions.assertThat;

class SiteDisplayGrantContinuityTest {
    @Test
    void exactFirstLossCannotBeErasedByNextDayRegrant() {
        var from=Instant.parse("2026-12-22T15:56:00Z");
        var cutoff=Instant.parse("2026-12-22T15:57:00Z");
        var dayTwo=cutoff.plus(1,ChronoUnit.DAYS);
        var beijing=ZoneId.of("Asia/Shanghai");
        assertThat(dayTwo.atZone(beijing).toLocalDate()).isEqualTo(cutoff.atZone(beijing).toLocalDate().plusDays(1));
        var owner=new Interval("exact-approved",from.toEpochMilli(),null,cutoff.toEpochMilli());
        var regrant=new Interval("new-permission",dayTwo.toEpochMilli(),null,null);
        assertThat(firstGap(List.of(owner,regrant),owner.grant(),from.toEpochMilli(),dayTwo.toEpochMilli()))
                .contains(new Gap(owner.grant(),cutoff.toEpochMilli()));
    }

    @Test
    void exactExpiryAndIndependentCoverageDoNotDependOnThreeDaysOrOnReceipt() {
        var first=new Interval("expiring",1_000,2_000L,null);
        assertThat(firstGap(List.of(first),first.grant(),1_000,1_999)).isEmpty();
        assertThat(firstGap(List.of(first),first.grant(),1_000,2_000)).contains(new Gap(first.grant(),2_000));
        var independent=new Interval("alternative",1_800,null,null);
        assertThat(firstGap(List.of(first,independent),first.grant(),1_000,2_000)).isEmpty();
        var revokedEarlier=new Interval("earlier-ended",1_000,3_000L,1_900L);
        assertThat(firstGap(List.of(revokedEarlier),revokedEarlier.grant(),1_000,2_000))
                .contains(new Gap(revokedEarlier.grant(),1_900));
    }

    @Test
    void stationDisplayApiRemainsAbsentWithoutOptIn() {
        new ApplicationContextRunner().withUserConfiguration(AcceptedPublicationSiteDisplay.class)
            .run(ctx->assertThat(ctx).doesNotHaveBean(AcceptedPublicationSiteDisplay.class));
    }
}
