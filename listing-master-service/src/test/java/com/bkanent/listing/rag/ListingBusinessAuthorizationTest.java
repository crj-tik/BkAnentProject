package com.bkanent.listing.rag;

import com.bkanent.listing.mapper.ListingCorrectionRecordMapper;
import com.bkanent.common.rag.*;
import com.bkanent.listing.converter.ListingConverter;
import com.bkanent.listing.entity.ListingEntity;
import com.bkanent.listing.model.ListingQueryRequest;
import com.bkanent.listing.search.ListingKnowledgeDocumentAssembler;
import com.bkanent.listing.service.ListingDomainService;
import com.bkanent.listing.service.ListingSearchService;
import com.bkanent.listing.service.impl.ListingManagementServiceImpl;
import org.springframework.transaction.PlatformTransactionManager;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ListingBusinessAuthorizationTest {
    private AuthRagPrincipal principal(String role) {
        boolean admin = "ADMIN".equals(role);
        return new AuthRagPrincipal(7L, role, true, true, Long.MAX_VALUE,
                AuthRagPrincipal.VERSIONED_AUTHORIZATION_VERSION, 1, 1, admin, List.of(role),
                admin ? List.of("listing.read", "listing.read.all") : "BROKER".equals(role) ? List.of("listing.read") : List.of(), null);
    }
    private ListingEntity row(String status, int deleted) {
        var row = new ListingEntity(); row.setId(11L); row.setStatus(status); row.setDeleted(deleted); return row;
    }
    @Test void businessReadsOnlyOnSaleForBothAdminAndBroker() {
        for (String status : List.of("PENDING_REVIEW", "ON_SALE", "SOLD", "OFFLINE")) {
            assertEquals("ON_SALE".equals(status), ListingRagIdentity.canRead(principal("ADMIN"), row(status, 0)));
            assertEquals("ON_SALE".equals(status), ListingRagIdentity.canRead(principal("BROKER"), row(status, 0)));
            assertFalse(ListingRagIdentity.canRead(principal("ADMIN"), row(status, 1)));
        }
        assertThrows(RagException.class, () -> ListingRagIdentity.activeOnly(principal("MANAGER")));
        assertThrows(RagException.class, () -> ListingRagIdentity.activeOnly(new AuthRagPrincipal(7L,"ADMIN",false,true,Long.MAX_VALUE)));
        assertThrows(RagException.class, () -> ListingRagIdentity.activeOnly(new AuthRagPrincipal(7L,"ADMIN",true,false,Long.MAX_VALUE)));
        assertThrows(RagException.class, () -> ListingRagIdentity.activeOnly(new AuthRagPrincipal(7L,"ADMIN",true,true,1)));
    }
    @Test void detailSummaryToolsRequireRealCredentialContextAndFinalStatusPolicy() {
        var domain = mock(ListingDomainService.class); var identity = mock(ListingRagIdentity.class);
        var service = managementService(domain, identity, mock(com.bkanent.listing.service.ListingSearchService.class));
        var tools = new com.bkanent.listing.tool.ListingTools(service);
        assertThrows(RagException.class, () -> tools.getListingSummary(11L));
        verifyNoInteractions(domain, identity);
        when(domain.getById(11L)).thenReturn(row("OFFLINE", 0));
        when(identity.requireReader(any())).thenReturn(principal("BROKER"));
        try (var ignored = ListingRagCredentialContext.open(new RagCredentialContext("dedicated-access"))) {
            assertThrows(com.bkanent.common.authz.AuthzException.class, () -> tools.getListingDetail(11L));
            assertNull(tools.getListingSummary(11L), "non-prospect and missing use the same no-result contract");
            assertThrows(RagException.class, () -> service.getListingSummary(11L));
            when(identity.requireReader(any())).thenReturn(principal("ADMIN"));
            assertNull(tools.getListingSummary(11L), "admin does not bypass new prospect eligibility");
            assertThrows(RagException.class, () -> service.getListingSummary(11L));
            when(domain.findProspectListing(11L)).thenReturn(row("ON_SALE", 0));
            assertEquals("ON_SALE", tools.getListingSummary(11L).status());
        }
        assertThrows(RagException.class, ListingRagCredentialContext::current);
    }
    private ListingManagementServiceImpl managementService(ListingDomainService domain, ListingRagIdentity identity,
                                                           ListingSearchService search) {
        return new ListingManagementServiceImpl(domain, new ListingConverter(), search,
                new ListingKnowledgeDocumentAssembler(), mock(ListingRagOutbox.class), identity,
                mock(com.bkanent.listing.mapper.ListingPriceRecordMapper.class),
                mock(com.bkanent.listing.mapper.ListingStatusRecordMapper.class),
                mock(com.bkanent.listing.service.ListingCommandReceiptService.class),
                mock(com.bkanent.listing.customer.CustomerProfileVerifyClient.class),
                mock(com.bkanent.listing.service.ListingAssetService.class),
                mock(com.bkanent.listing.service.ListingPrivateInfoService.class),
                mock(PlatformTransactionManager.class), mock(ListingCorrectionRecordMapper.class));
    }
    @Test void singleSummaryRejectsTokenRevokedDuringSql() {
        var domain = mock(ListingDomainService.class); var identity = mock(ListingRagIdentity.class);
        var credentials = new RagCredentialContext("dedicated-access");
        when(identity.requireReader(credentials)).thenReturn(principal("ADMIN"));
        when(domain.getById(11L)).thenAnswer(invocation -> {
            when(identity.requireReader(credentials)).thenThrow(new RagException(RagErrorCode.AUTHENTICATION_FAILED));
            return row("OFFLINE", 0);
        });
        var service = managementService(domain, identity, mock(ListingSearchService.class));
        try (var ignored = ListingRagCredentialContext.open(credentials)) {
            assertEquals(RagErrorCode.AUTHENTICATION_FAILED,
                    assertThrows(RagException.class, () -> service.getListingSummary(11L)).code());
        }
        verify(domain).getById(11L);
        verify(identity, times(2)).requireReader(credentials);
    }
    @Test void singleSummaryRejectsOfflineAfterAdminDowngradeDuringSql() {
        var domain = mock(ListingDomainService.class); var identity = mock(ListingRagIdentity.class);
        var credentials = new RagCredentialContext("dedicated-access");
        when(identity.requireReader(credentials)).thenReturn(principal("ADMIN"));
        when(domain.getById(11L)).thenAnswer(invocation -> {
            when(identity.requireReader(credentials)).thenReturn(principal("BROKER"));
            return row("OFFLINE", 0);
        });
        var service = managementService(domain, identity, mock(ListingSearchService.class));
        try (var ignored = ListingRagCredentialContext.open(credentials)) {
            assertEquals(RagErrorCode.FORBIDDEN,
                    assertThrows(RagException.class, () -> service.getListingSummary(11L)).code());
        }
        verify(identity, times(2)).requireReader(credentials);
    }
    @Test void singleSummaryAllowsOnSaleAfterAdminDowngradeDuringSql() {
        var domain = mock(ListingDomainService.class); var identity = mock(ListingRagIdentity.class);
        var credentials = new RagCredentialContext("dedicated-access");
        when(identity.requireReader(credentials)).thenReturn(principal("ADMIN"));
        when(domain.getById(11L)).thenAnswer(invocation -> {
            when(identity.requireReader(credentials)).thenReturn(principal("BROKER"));
            return row("ON_SALE", 0);
        });
        var service = managementService(domain, identity, mock(ListingSearchService.class));
        try (var ignored = ListingRagCredentialContext.open(credentials)) {
            assertEquals("ON_SALE", service.getListingSummary(11L).status());
        }
        verify(identity, times(2)).requireReader(credentials);
    }
    @Test void singleSummaryRejectsActorDriftDuringSqlEvenForReadableRow() {
        var domain = mock(ListingDomainService.class); var identity = mock(ListingRagIdentity.class);
        var credentials = new RagCredentialContext("dedicated-access");
        when(identity.requireReader(credentials)).thenReturn(principal("ADMIN"));
        when(domain.getById(11L)).thenAnswer(invocation -> {
            when(identity.requireReader(credentials)).thenReturn(new AuthRagPrincipal(8L, "ADMIN", true, true, Long.MAX_VALUE));
            return row("ON_SALE", 0);
        });
        var service = managementService(domain, identity, mock(ListingSearchService.class));
        try (var ignored = ListingRagCredentialContext.open(credentials)) {
            assertEquals(RagErrorCode.AUTHENTICATION_FAILED,
                    assertThrows(RagException.class, () -> service.getListingSummary(11L)).code());
        }
        verify(identity, times(2)).requireReader(credentials);
    }
    @Test void adminSqlCandidateSearchIsNarrowedBeforeLimitAndRechecksReturnedRows() {
        var domain = mock(ListingDomainService.class); var identity = mock(ListingRagIdentity.class);
        when(identity.requireReader(any())).thenReturn(principal("ADMIN"));
        when(domain.search(any())).thenReturn(List.of(row("ON_SALE",0), row("SOLD",0), row("ON_SALE",1)));
        var service = managementService(domain, identity, mock(ListingSearchService.class));
        try (var ignored = ListingRagCredentialContext.open(new RagCredentialContext("dedicated-access"))) {
            assertEquals(1, service.searchListingSummaries("region").size());
            verify(domain).search(argThat(r -> "ON_SALE".equals(r.status()) && "region".equals(r.keyword())));
            assertThrows(com.bkanent.common.authz.AuthzException.class,
                    () -> service.searchListings(new ListingQueryRequest(null,"OFFLINE",null,null,null,null,null,null)));
        }
    }
}
