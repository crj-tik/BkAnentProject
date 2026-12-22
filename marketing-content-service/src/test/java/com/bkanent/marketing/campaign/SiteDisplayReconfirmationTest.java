package com.bkanent.marketing.campaign;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import static com.bkanent.marketing.campaign.AcceptedPublicationSiteDisplay.freshConfirmation;
import static org.assertj.core.api.Assertions.assertThat;

class SiteDisplayReconfirmationTest {
    @Test
    void newPermissionAndNewApplicationCannotReuseOldConfirmation() {
        var loss=Instant.ofEpochMilli(200);
        var renewed=Instant.ofEpochMilli(300);
        var accepted=Instant.ofEpochMilli(400);
        assertThat(freshConfirmation(Instant.ofEpochMilli(100),loss.toEpochMilli(),renewed,accepted)).isFalse();
        assertThat(freshConfirmation(Instant.ofEpochMilli(250),loss.toEpochMilli(),renewed,accepted)).isFalse();
        assertThat(freshConfirmation(loss,loss.toEpochMilli(),null,accepted)).isFalse();
        assertThat(freshConfirmation(Instant.ofEpochMilli(401),loss.toEpochMilli(),renewed,accepted)).isFalse();
        assertThat(freshConfirmation(Instant.ofEpochMilli(350),loss.toEpochMilli(),renewed,accepted)).isTrue();
    }
}
