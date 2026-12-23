package com.bkanent.marketing.rpc;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.marketing.campaign.CampaignDomainException;
import com.bkanent.marketing.service.MarketingAssetService;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class MarketingLegacyRpcBoundaryTest {
    @Test
    void unsignedRpcCannotReadOrBindAnExistingOrUnknownContentAndCannotWriteStatus() {
        var service = mock(MarketingAssetService.class);
        var rpc = new MarketingContentRpcServiceImpl(service);
        for (long content : List.of(42L, 123456789L)) {
            var denied = assertThrows(AuthzException.class,
                    () -> rpc.bindGeneratedAssets(content, List.of("https://example.test/image"), null, null, null));
            assertEquals(AuthzErrorCode.AUTHENTICATION_REQUIRED, denied.code());
        }
        assertThrows(CampaignDomainException.class,
                () -> rpc.updatePublishStatus(42L, "PUBLISHED", null, null, LocalDateTime.now()));
        verifyNoInteractions(service);
    }
}
