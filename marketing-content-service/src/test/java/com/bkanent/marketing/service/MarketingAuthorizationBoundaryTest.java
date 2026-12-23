package com.bkanent.marketing.service;

import com.bkanent.common.authz.AuthzErrorCode;
import com.bkanent.common.authz.AuthzException;
import com.bkanent.marketing.campaign.CampaignLifecycleService;
import com.bkanent.marketing.converter.MarketingContentConverter;
import com.bkanent.marketing.service.impl.MarketingAssetServiceImpl;
import com.bkanent.marketing.mcp.MarketingMcpTools;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class MarketingAuthorizationBoundaryTest {
    private final MarketingContentSearchService search = mock(MarketingContentSearchService.class);
    private final MarketingAssetServiceImpl assets = new MarketingAssetServiceImpl(new MarketingContentConverter(),
            search, mock(MarketingListingReadClient.class));

    @Test
    void brokerContentReadRequiresVerifiedOwnerContextBeforeQuery() {
        AuthzException failure = assertThrows(AuthzException.class, () -> assets.listByListingId(8L));
        assertEquals(AuthzErrorCode.AUTHENTICATION_REQUIRED, failure.code());
        verifyNoInteractions(search);
    }

    @Test
    void draftCreationRejectsBeforeMediaSideEffectsWithoutUserContext() {
        CampaignLifecycleService campaign = mock(CampaignLifecycleService.class);
        MarketingMcpTools tools = new MarketingMcpTools(assets, campaign, new ObjectMapper());

        AuthzException failure = assertThrows(AuthzException.class,
                () -> tools.createMarketingContentDraft(8L, "douyin", "copy"));

        assertEquals(AuthzErrorCode.AUTHENTICATION_REQUIRED, failure.code());
        verifyNoInteractions(campaign, search);
    }
}
